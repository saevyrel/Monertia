package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.notification.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * M6 账务纠正（0.6.1）：
 *
 * 典型场景：银行卡 → 微信零钱充值 ¥133.60 被 0.6.0 自动记成「收入 +133.60」与「现金支出 −133.60」。
 * 这里提供：
 *  1) [correctCashPairToTransfer]：把一笔误记收入 + 一笔误记现金支出，在一个 Room 事务里原子纠正为
 *     一笔内部转账（TRANSFER）：原两笔标记 REVERSED（保留修订 + 审计），来源记录/通知关联移到新转账，
 *     余额/今日已用/额度/跑道/统计由引擎自动重算；总现金不变；
 *  2) [findTransferCorrectionCandidates]：找出可自动识别的“误记对”（金额相同、时间相近、未被退款/固定/信用/
 *     待确认占用），按银行/钱包证据与时间接近程度排序，并给出建议转出/转入账户；
 *  3) [findCorrectionPairOptions]：手动选择两笔记录时的候选列表；
 *  4) [previewTransferCorrection]：不写库的 before/after 预演（总现金、今日已用、额度、今天还能花、跑道、账户变化）；
 *  5) [confirmSelfTransferReplacingTx] / [findSelfTransferReplacementCandidate] / [previewSelfTransferReplacement]：
 *     新流程中「银行先自动记了支出、随后钱包通知生成 SELF_TRANSFER 待确认」时，确认待确认的同时把已有同金额
 *     自动支出/收入撤销并合并为一笔内部转账（不重复记账）；没有可替换记录时 Inbox 仍走普通 confirmPending；
 *  6) [pendingEvidenceNotes]：收件箱展示“原始通知 + 佐证通知（银行/钱包）”的证据行。
 *
 * 口径与约束（不改变任何财务公式/表结构）：
 *  - 只处理「收入」与「现金支出」两种单账户现金记录；信用消费/退款/还款/固定支付/应急/导入历史一律拒绝；
 *  - 两笔误记必须金额相同、时间相差 ≤ 24 小时（[TRANSFER_PAIR_MAX_GAP_MS]）；用户显式操作即视为确认合并；
 *  - 转出/转入必须是两个不同的、未归档且计入可用资金的现金账户；
 *  - 旧交易不物理删除：status=REVERSED、写 [CORRECTION_REVISION_KIND] 修订与审计；新转账为唯一存续记录；
 *  - 误记对场景：纠正前后总现金不变；今日已用减少；A（可用资金）不变；收入/支出统计与跑道不再包含原两笔；
 *  - 单边替换场景：原误记支出被撤销后总现金恢复为真实值（支出场景 +金额），内部转账本身不改变总现金。
 */

/** 旧记录上的修订 kind；M5Detail 会把它显示为“已撤销记录”。 */
const val CORRECTION_REVISION_KIND = "CORRECT_TO_TRANSFER"

/** 误记对合并后的内部转账默认备注（任务约定文案）。 */
const val TRANSFER_CORRECTION_NOTE = "内部转账 · 由误记收入/支出纠正"

/** 单边替换（已有自动支出/收入 + SELF_TRANSFER 待确认）时新转账的默认备注。 */
const val SELF_TRANSFER_REPLACE_NOTE = "内部转账 · 由误记记录纠正并确认本人划转"

/** Inbox 普通确认 SELF_TRANSFER 待确认（没有可替换旧记录）时新转账的默认备注。 */
const val SELF_TRANSFER_CONFIRM_NOTE = "内部转账 · 由本人划转通知确认"

/** 误记对合并后的内部转账展示标题（M5TxRow 用 merchant/category 作标题）。 */
const val TRANSFER_CORRECTION_MERCHANT = "内部转账"

const val TRANSFER_CORRECTION_REASON = "账务纠正：已撤销原误记收入/支出并合并为内部转账"
const val SELF_TRANSFER_REPLACE_REASON = "账务纠正：已撤销原误记记录并合并为内部转账（本人划转确认）"

/** 误记对允许的最大时间差（24 小时）；超出视为“明显不相关”，拒绝合并。 */
const val TRANSFER_PAIR_MAX_GAP_MS: Long = 24L * 60 * 60 * 1000

/** 候选扫描回看窗口（90 天）；更早的误记对可用“手动选择两笔记录”。 */
private const val CANDIDATE_LOOKBACK_MS: Long = 90L * 24 * 60 * 60 * 1000

/** SELF_TRANSFER 待确认与已有自动记录视为同一笔划转的最大时间差（10 分钟）。 */
private const val SELF_TRANSFER_REPLACE_WINDOW_MS: Long = 10L * 60 * 1000

private const val MAX_OPTION_ROWS = 40

private const val SELF_TRANSFER_KIND = "SELF_TRANSFER"
private val CLOSED_PENDING_STATUSES = setOf(
    PendingStatus.CONFIRMED.name, PendingStatus.DISMISSED.name, PendingStatus.EXPIRED.name
)

// ------------------------------------------------------------------ 数据模型

/** 一笔可自动识别的误记对（收入 + 现金支出）。 */
data class TransferCorrectionCandidate(
    val incomeTxId: Long,
    val expenseTxId: Long,
    val amountCents: Long,
    /** 建议的内部转账发生时间 = min(收入时间, 支出时间)。 */
    val occurredAt: Long,
    val incomeOccurredAt: Long,
    val expenseOccurredAt: Long,
    val timeGapMs: Long,
    val score: Int,
    val incomeAccountId: Long,
    val incomeAccountName: String,
    val expenseAccountId: Long,
    val expenseAccountName: String,
    val incomeTitle: String,
    val expenseTitle: String,
    val incomeSourceLabel: String,
    val expenseSourceLabel: String,
    val incomeSourceLabels: List<String>,
    val expenseSourceLabels: List<String>,
    val suggestedFromAccountId: Long?,
    val suggestedToAccountId: Long?,
    val suggestionReason: String,
    val warning: String? = null
)

/** 手动选择两笔记录时的单笔候选。 */
data class CorrectionTxOption(
    val txId: Long,
    val type: TxType,
    val amountCents: Long,
    val occurredAt: Long,
    val title: String,
    val accountName: String,
    val sourceLabel: String,
    val sourceLabels: List<String>
)

data class CorrectionPairOptions(
    val incomes: List<CorrectionTxOption>,
    val expenses: List<CorrectionTxOption>
)

data class TransferCorrectionSuggestion(
    val incomeTxId: Long,
    val expenseTxId: Long,
    val amountCents: Long,
    val occurredAt: Long,
    val suggestedFromAccountId: Long?,
    val suggestedToAccountId: Long?,
    val suggestionReason: String
)

data class TransferCorrectionAccountDelta(
    val accountId: Long,
    val name: String,
    val beforeCents: Long,
    val afterCents: Long
)

/** before/after 预演结果（只读引擎计算，不写库）。 */
data class TransferCorrectionPreview(
    val amountCents: Long,
    val occurredAt: Long,
    val fromAccountId: Long,
    val fromAccountName: String,
    val toAccountId: Long,
    val toAccountName: String,
    /** 会被撤销的旧记录（误记对为 2 笔；单边替换为 1 笔）。 */
    val reversedTxIds: List<Long>,
    val cashBeforeCents: Long,
    val cashAfterCents: Long,
    /** 当前是否有生效的预算（ACTIVE/ESTIMATED）；否则今日已用/额度/跑道不适用。 */
    val budgetApplicable: Boolean,
    val spentBeforeCents: Long,
    val spentAfterCents: Long,
    val planBeforeCents: Long,
    val planAfterCents: Long,
    val remainingBeforeCents: Long,
    val remainingAfterCents: Long,
    val availableBeforeCents: Long,
    val availableAfterCents: Long,
    val runwayDaysBefore: Int?,
    val runwayDaysAfter: Int?,
    val trendDailyBeforeCents: Long,
    val trendDailyAfterCents: Long,
    val consumptionBeforeCents: Long,
    val consumptionAfterCents: Long,
    val accountDeltas: List<TransferCorrectionAccountDelta>,
    val warnings: List<String>
)

/** Inbox SELF_TRANSFER 待确认里可被“合并替换”的已入账自动记录。 */
data class SelfTransferReplaceCandidate(
    val txId: Long,
    val type: TxType,
    val amountCents: Long,
    val occurredAt: Long,
    val title: String,
    val accountId: Long,
    val accountName: String,
    val sourceLabel: String,
    val sourceLabels: List<String>
)

/** 收件箱证据行：原始通知 + 佐证通知（rawRef="notification:<id>"）。 */
data class PendingEvidenceNote(
    val notificationId: Long?,
    val source: String,
    val sourceLabel: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val amountCents: Long?,
    val occurredAt: Long,
    val confidence: Int
)

// ------------------------------------------------------------------ 公共入口：误记对纠正

/**
 * 把一笔误记收入 + 一笔误记现金支出，原子纠正为一笔内部转账。
 *
 * @param incomeTxId 误记为收入的交易 id（与 expenseTxId 顺序可互换，内部按类型识别）
 * @param expenseTxId 误记为现金支出的交易 id
 * @param fromAccountId 内部转账的转出账户（真实资金流出方，如银行卡）
 * @param toAccountId 内部转账的转入账户（真实资金流入方，如微信零钱）
 * @param occurredAt 新转账发生时间；null 时取两笔原记录中较早的时间
 * @param note 新转账备注；默认 [TRANSFER_CORRECTION_NOTE]
 * @param now 操作时间
 * @return 新内部转账的交易 id
 * @throws IllegalArgumentException 任一校验失败；事务整体回滚，数据库保持不变
 */
suspend fun MonertiaRepository.correctCashPairToTransfer(
    incomeTxId: Long,
    expenseTxId: Long,
    fromAccountId: Long,
    toAccountId: Long,
    occurredAt: Long? = null,
    note: String = TRANSFER_CORRECTION_NOTE,
    now: Long = System.currentTimeMillis(),
    reason: String = TRANSFER_CORRECTION_REASON
): Long {
    val resolvedNote = note.trim().ifBlank { TRANSFER_CORRECTION_NOTE }
    val transferId = db.withTransaction {
        val plan = planCashPairCorrection(
            incomeTxId = incomeTxId,
            expenseTxId = expenseTxId,
            fromAccountId = fromAccountId,
            toAccountId = toAccountId,
            occurredAt = occurredAt,
            now = now
        )
        val transfer = Transactions.transfer(
            amountCents = plan.amountCents,
            fromAccountId = plan.from.id,
            toAccountId = plan.to.id,
            occurredAt = plan.occurredAt,
            note = resolvedNote,
            source = TxSource.MANUAL
        ).copy(
            merchant = TRANSFER_CORRECTION_MERCHANT,
            category = TRANSFER_CORRECTION_MERCHANT
        )
        val newId = persistTransaction(transfer)
        val oldIncomeId = plan.incomeEntity.id
        val oldExpenseId = plan.expenseEntity.id
        val oldSources = db.txSourceDao().getAll()
            .filter { it.txId == oldIncomeId || it.txId == oldExpenseId }
        val incomeSources = oldSources.filter { it.txId == oldIncomeId }
        val expenseSources = oldSources.filter { it.txId == oldExpenseId }
        val transferDesc = "内部转账 #$newId：${plan.from.name} → ${plan.to.name} ${Money.format(plan.amountCents)}"
        val impactIncome = listOf(
            "原误记收入已撤销：收入统计、账户余额与总现金不再包含这笔收入",
            "已合并为$transferDesc；总现金不变",
            "原记录、来源与修订保留可查；新转账可在账本「转账」筛选查看"
        )
        val impactExpense = listOf(
            "原误记支出已撤销：今日已用、今日额度、今天还能花、消费统计与跑道按最新状态重算",
            "已合并为$transferDesc；总现金不变",
            "原记录、来源与修订保留可查；新转账可在账本「转账」筛选查看"
        )
        reverseTxForCorrection(
            entity = plan.incomeEntity, tx = plan.incomeTx, transferId = newId, reason = reason,
            impact = impactIncome, now = now, accountNames = plan.accountNames, oldSources = incomeSources
        )
        reverseTxForCorrection(
            entity = plan.expenseEntity, tx = plan.expenseTx, transferId = newId, reason = reason,
            impact = impactExpense, now = now, accountNames = plan.accountNames, oldSources = expenseSources
        )
        // 来源记录从两笔旧交易移到新转账；重复来源行去重。
        moveSourcesToTransfer(oldSources, newId, now)
        // 通知记录 linkedTxId 从旧交易移到新转账（保留证据状态）。
        for (oldId in listOf(oldIncomeId, oldExpenseId)) {
            for (n in db.notificationDao().getByLinkedTx(oldId)) {
                val status = if (n.status == NotificationRecordStatus.EVIDENCE_ONLY.name) {
                    NotificationRecordStatus.EVIDENCE_ONLY.name
                } else {
                    NotificationRecordStatus.LINKED.name
                }
                db.notificationDao().linkToTx(n.id, newId, status, now)
            }
        }
        // 已确认的待确认事件指向存续的新转账。
        for (p in db.pendingDao().getAll()) {
            if (p.resolvedTxId == oldIncomeId || p.resolvedTxId == oldExpenseId) {
                db.pendingDao().update(p.copy(resolvedTxId = newId))
            }
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CREATE.name, entityType = "transaction", entityId = newId,
                detail = "create transfer from correction: income #$oldIncomeId + expense #$oldExpenseId -> " +
                    "transfer #$newId ${Money.format(plan.amountCents)} ${plan.from.name}->${plan.to.name}; note=$resolvedNote"
            )
        )
        newId
    }
    refreshWithReason(reason, now)
    return transferId
}

/**
 * 不写库的纠正预演：用与 [refresh] 相同的引擎，把“两笔旧记录 REVERSED + 一笔新转账”代入当前账本，
 * 返回总现金、今日已用、额度、今天还能花、跑道、消费趋势与各账户余额的前后对比。
 * 校验与 [correctCashPairToTransfer] 完全一致；校验失败抛 IllegalArgumentException。
 */
suspend fun MonertiaRepository.previewTransferCorrection(
    incomeTxId: Long,
    expenseTxId: Long,
    fromAccountId: Long,
    toAccountId: Long,
    occurredAt: Long? = null,
    now: Long = System.currentTimeMillis()
): TransferCorrectionPreview {
    val plan = planCashPairCorrection(
        incomeTxId = incomeTxId,
        expenseTxId = expenseTxId,
        fromAccountId = fromAccountId,
        toAccountId = toAccountId,
        occurredAt = occurredAt,
        now = now
    )
    return buildTransferPreview(
        amountCents = plan.amountCents,
        occurredAt = plan.occurredAt,
        from = plan.from,
        to = plan.to,
        reversedTxIds = listOf(plan.incomeEntity.id, plan.expenseEntity.id),
        warnings = plan.warnings,
        now = now
    )
}

/**
 * 手动选择两笔记录后，给出建议转出/转入账户；同时完整校验这一对是否可纠正。
 * 校验失败抛 IllegalArgumentException。
 */
suspend fun MonertiaRepository.suggestTransferCorrectionAccounts(
    incomeTxId: Long,
    expenseTxId: Long,
    now: Long = System.currentTimeMillis()
): TransferCorrectionSuggestion {
    require(incomeTxId != expenseTxId) { "请选择两笔不同的记录：一笔收入与一笔现金支出" }
    val raw = db.transactionDao()
    val first = raw.getById(incomeTxId) ?: throw IllegalArgumentException("找不到记录 #$incomeTxId，可能已被删除")
    val second = raw.getById(expenseTxId) ?: throw IllegalArgumentException("找不到记录 #$expenseTxId，可能已被删除")
    val incomeE = when {
        first.type == TxType.INCOME.name -> first
        second.type == TxType.INCOME.name -> second
        else -> throw IllegalArgumentException(
            "账务纠正需要一笔收入记录 + 一笔现金支出记录；所选记录里没有收入（当前为「${txTypeLabel(first.type)}」与「${txTypeLabel(second.type)}」）"
        )
    }
    val expenseE = when {
        first.type == TxType.EXPENSE_CASH.name -> first
        second.type == TxType.EXPENSE_CASH.name -> second
        else -> {
            val other = if (incomeE.id == first.id) second else first
            throw IllegalArgumentException(
                "账务纠正需要一笔收入记录 + 一笔现金支出记录；另一笔是「${txTypeLabel(other.type)}」，" +
                    "不能合并为内部转账（信用消费、退款、还款、转账需在对应入口处理）"
            )
        }
    }
    require(incomeE.id != expenseE.id) { "收入与支出不能是同一笔记录" }
    val incomeTx = loadTransaction(incomeE.id) ?: throw IllegalArgumentException("收入记录加载失败")
    val expenseTx = loadTransaction(expenseE.id) ?: throw IllegalArgumentException("支出记录加载失败")
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val guard = loadCorrectionGuard()
    validateCorrectableTx(incomeTx, incomeE, accounts, guard)?.let { throw IllegalArgumentException(it) }
    validateCorrectableTx(expenseTx, expenseE, accounts, guard)?.let { throw IllegalArgumentException(it) }
    require(incomeTx.amountCents == expenseTx.amountCents) {
        "两笔金额不一致（收入 ${Money.format(incomeTx.amountCents)}，支出 ${Money.format(expenseTx.amountCents)}），不能合并为一笔内部转账"
    }
    val gap = TimeX.distanceSaturated(incomeTx.occurredAt, expenseTx.occurredAt)
    require(gap <= TRANSFER_PAIR_MAX_GAP_MS) {
        "两笔记录相隔约 ${"%.1f".format(gap / 3_600_000.0)} 小时，超过 24 小时，不像同一笔误记；请核对后分别处理（可在账本手动补记一笔内部转账并撤销原记录）"
    }
    val incomeAccount = accounts[incomeTx.postings.first { it.role == PostingRole.CASH_LEG }.accountId]
        ?: throw IllegalArgumentException("收入记录的现金账户不存在")
    val expenseAccount = accounts[expenseTx.postings.first { it.role == PostingRole.CASH_LEG }.accountId]
        ?: throw IllegalArgumentException("支出记录的现金账户不存在")
    val cashAccounts = accounts.values.filter { it.kind == AccountKind.CASH && !it.archived && it.includeInAvailable }
    val rolesByTx = db.txSourceDao().getAll().groupBy { it.txId }
    val suggestion = suggestFromTo(
        incomeAccount = incomeAccount,
        expenseAccount = expenseAccount,
        cashAccounts = cashAccounts,
        incomeRoles = rolesByTx[incomeTx.id].orEmpty().map { it.role }.toSet(),
        expenseRoles = rolesByTx[expenseTx.id].orEmpty().map { it.role }.toSet()
    )
    return TransferCorrectionSuggestion(
        incomeTxId = incomeE.id,
        expenseTxId = expenseE.id,
        amountCents = incomeTx.amountCents,
        occurredAt = minOf(incomeTx.occurredAt, expenseTx.occurredAt),
        suggestedFromAccountId = suggestion.first,
        suggestedToAccountId = suggestion.second,
        suggestionReason = suggestion.third
    )
}

// ------------------------------------------------------------------ 公共入口：候选发现

/**
 * 发现疑似“误记收入 + 误记支出”的对：金额相同、时间相差 ≤ 24 小时、两笔各自都可被纠正
 * （已入账、非历史导入、单账户现金收入/支出、未关联退款/固定/应急/信用/待确认）。
 * 回看最近 90 天；按自动记账、银行→钱包证据、时间接近程度排序。
 */
suspend fun MonertiaRepository.findTransferCorrectionCandidates(
    now: Long = System.currentTimeMillis()
): List<TransferCorrectionCandidate> {
    val since = TimeX.minusClamped(now, CANDIDATE_LOOKBACK_MS)
    val allTxs = db.transactionDao().getAll()
    val rawCandidates = allTxs.filter {
        it.occurredAt >= since && it.status == TxStatus.POSTED.name && !it.historicalOnly &&
            (it.type == TxType.INCOME.name || it.type == TxType.EXPENSE_CASH.name)
    }
    if (rawCandidates.none { it.type == TxType.INCOME.name } || rawCandidates.none { it.type == TxType.EXPENSE_CASH.name }) {
        return emptyList()
    }
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val guard = loadCorrectionGuard(allTxs)
    val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
    val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
    val sources = db.txSourceDao().getAll().groupBy { it.txId }
    val cashAccounts = accounts.values.filter { it.kind == AccountKind.CASH && !it.archived && it.includeInAvailable }

    val eligible = mutableListOf<EligibleCorrectionTx>()
    for (e in rawCandidates) {
        val tx = e.toDomain(postings[e.id].orEmpty(), allocations[e.id].orEmpty())
        if (validateCorrectableTx(tx, e, accounts, guard) != null) continue
        val account = accounts[tx.postings.first { it.role == PostingRole.CASH_LEG }.accountId] ?: continue
        val txSources = sources[e.id].orEmpty()
        eligible += EligibleCorrectionTx(
            entity = e, tx = tx, account = account,
            roleLabels = sourceRoleLabels(txSources),
            roleNames = txSources.map { it.role }.toSet()
        )
    }
    val incomes = eligible.filter { it.tx.type == TxType.INCOME }
    val expenses = eligible.filter { it.tx.type == TxType.EXPENSE_CASH }
    if (incomes.isEmpty() || expenses.isEmpty()) return emptyList()

    val out = mutableListOf<TransferCorrectionCandidate>()
    for (inc in incomes) {
        for (exp in expenses) {
            if (!TimeX.withinMillis(inc.tx.occurredAt, exp.tx.occurredAt, TRANSFER_PAIR_MAX_GAP_MS)) continue
            val gap = TimeX.distanceSaturated(inc.tx.occurredAt, exp.tx.occurredAt)
            if (inc.tx.amountCents != exp.tx.amountCents) continue
            if (inc.tx.amountCents <= 0L) continue
            val suggestion = suggestFromTo(
                incomeAccount = inc.account,
                expenseAccount = exp.account,
                cashAccounts = cashAccounts,
                incomeRoles = inc.roleNames,
                expenseRoles = exp.roleNames
            )
            val warning = if (inc.account.id == exp.account.id) {
                "两笔都记在「${inc.account.name}」；纠正后该账户净变化为 0，请确认转出/转入账户与真实资金流向一致。"
            } else null
            out += TransferCorrectionCandidate(
                incomeTxId = inc.tx.id,
                expenseTxId = exp.tx.id,
                amountCents = inc.tx.amountCents,
                occurredAt = minOf(inc.tx.occurredAt, exp.tx.occurredAt),
                incomeOccurredAt = inc.tx.occurredAt,
                expenseOccurredAt = exp.tx.occurredAt,
                timeGapMs = gap,
                score = pairScore(gap, inc.tx, exp.tx, inc.roleNames, exp.roleNames, inc.account, exp.account),
                incomeAccountId = inc.account.id,
                incomeAccountName = inc.account.name,
                expenseAccountId = exp.account.id,
                expenseAccountName = exp.account.name,
                incomeTitle = inc.tx.merchant?.takeIf { it.isNotBlank() } ?: "收入",
                expenseTitle = exp.tx.merchant?.takeIf { it.isNotBlank() } ?: "现金支出",
                incomeSourceLabel = txSourceLabel(inc.tx.source),
                expenseSourceLabel = txSourceLabel(exp.tx.source),
                incomeSourceLabels = inc.roleLabels,
                expenseSourceLabels = exp.roleLabels,
                suggestedFromAccountId = suggestion.first,
                suggestedToAccountId = suggestion.second,
                suggestionReason = suggestion.third,
                warning = warning
            )
        }
    }
    return out.sortedWith(
        compareByDescending<TransferCorrectionCandidate> { it.score }
            .thenBy { it.timeGapMs }
            .thenByDescending { it.occurredAt }
    ).take(20)
}

/** 手动选择两笔记录：最近 40 笔可纠正的收入与 40 笔可纠正的现金支出。 */
suspend fun MonertiaRepository.findCorrectionPairOptions(
    now: Long = System.currentTimeMillis()
): CorrectionPairOptions {
    val allTxs = db.transactionDao().getAll().sortedByDescending { it.occurredAt }
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val guard = loadCorrectionGuard(allTxs)
    val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
    val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
    val sources = db.txSourceDao().getAll().groupBy { it.txId }
    val incomes = mutableListOf<CorrectionTxOption>()
    val expenses = mutableListOf<CorrectionTxOption>()
    for (e in allTxs) {
        if (incomes.size >= MAX_OPTION_ROWS && expenses.size >= MAX_OPTION_ROWS) break
        if (e.status != TxStatus.POSTED.name || e.historicalOnly) continue
        if (e.type != TxType.INCOME.name && e.type != TxType.EXPENSE_CASH.name) continue
        val tx = e.toDomain(postings[e.id].orEmpty(), allocations[e.id].orEmpty())
        if (validateCorrectableTx(tx, e, accounts, guard) != null) continue
        val account = accounts[tx.postings.first { it.role == PostingRole.CASH_LEG }.accountId] ?: continue
        val option = CorrectionTxOption(
            txId = tx.id,
            type = tx.type,
            amountCents = tx.amountCents,
            occurredAt = tx.occurredAt,
            title = tx.merchant?.takeIf { it.isNotBlank() }
                ?: if (tx.type == TxType.INCOME) "收入" else "现金支出",
            accountName = account.name,
            sourceLabel = txSourceLabel(tx.source),
            sourceLabels = sourceRoleLabels(sources[e.id].orEmpty())
        )
        if (tx.type == TxType.INCOME) {
            if (incomes.size < MAX_OPTION_ROWS) incomes += option
        } else {
            if (expenses.size < MAX_OPTION_ROWS) expenses += option
        }
    }
    return CorrectionPairOptions(incomes = incomes, expenses = expenses)
}

// ------------------------------------------------------------------ 公共入口：单边替换（SELF_TRANSFER + 已自动入账记录）

/**
 * 找出 SELF_TRANSFER 待确认对应的、已自动入账的同金额支出/收入（±10 分钟内、AUTO 来源、可被纠正）。
 * 用于 Inbox 提示“已有同金额自动支出 → 将纠正为内部转账，不重复记账”。找不到返回 null。
 */
suspend fun MonertiaRepository.findSelfTransferReplacementCandidate(
    pendingId: Long,
    now: Long = System.currentTimeMillis(),
    /** 待确认本身缺金额时（WAITING_FOR_AMOUNT），用用户输入/旧记录金额再查一次，避免漏掉“银行先到”的自动支出。 */
    amountOverride: Long? = null
): SelfTransferReplaceCandidate? = selfTransferCandidates(pendingId, now, amountOverride).firstOrNull()

internal suspend fun MonertiaRepository.selfTransferCandidates(
    pendingId: Long, now: Long = System.currentTimeMillis(), amountOverride: Long? = null
): List<SelfTransferReplaceCandidate> {
    val pendingE = db.pendingDao().getById(pendingId) ?: return emptyList()
    if (pendingE.kind != SELF_TRANSFER_KIND) return emptyList()
    if (pendingE.status in CLOSED_PENDING_STATUSES || pendingE.expiresAt?.let { it <= now } == true) return emptyList()
    val evidence = db.pendingDao().evidenceFor(pendingId).map { it.toDomain() }
    val pendingAmount = amountOverride?.takeIf { it > 0L }
        ?: pendingE.knownAmountCents?.takeIf { it > 0L }
        ?: evidence.lastOrNull { it.amountCents != null }?.amountCents
        ?: return emptyList()
    val allTxs = db.transactionDao().getAll()
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val guard = loadCorrectionGuard(allTxs)
    val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
    val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
    val sources = db.txSourceDao().getAll().groupBy { it.txId }
    val found = mutableListOf<Pair<Long, SelfTransferReplaceCandidate>>()
    for (e in allTxs) {
        if (e.status != TxStatus.POSTED.name || e.historicalOnly) continue
        if (e.source != TxSource.AUTO.name) continue
        if (e.type != TxType.INCOME.name && e.type != TxType.EXPENSE_CASH.name) continue
        if (e.amountCents != pendingAmount) continue
        val gap = TimeX.distanceSaturated(e.occurredAt, pendingE.occurredAt)
        if (gap > SELF_TRANSFER_REPLACE_WINDOW_MS) continue
        val tx = e.toDomain(postings[e.id].orEmpty(), allocations[e.id].orEmpty())
        if (validateCorrectableTx(tx, e, accounts, guard) != null) continue
        val account = accounts[tx.postings.first { it.role == PostingRole.CASH_LEG }.accountId] ?: continue
        val txSources = sources[e.id].orEmpty()
        found += gap to SelfTransferReplaceCandidate(
            txId = tx.id,
            type = tx.type,
            amountCents = tx.amountCents,
            occurredAt = tx.occurredAt,
            title = tx.merchant?.takeIf { it.isNotBlank() }
                ?: if (tx.type == TxType.INCOME) "自动收入" else "自动支出",
            accountId = account.id,
            accountName = account.name,
            sourceLabel = txSourceLabel(tx.source),
            sourceLabels = sourceRoleLabels(txSources)
        )
    }
    return found.sortedWith(compareBy({ it.first }, { it.second.txId })).map { it.second }
}

/**
 * 单边替换预演：确认这条 SELF_TRANSFER 待确认并把已有自动支出/收入纠正为内部转账后的 before/after。
 * 校验与 [confirmSelfTransferReplacingTx] 一致；失败抛 IllegalArgumentException。
 */
suspend fun MonertiaRepository.previewSelfTransferReplacement(
    pendingId: Long,
    replaceTxId: Long,
    fromAccountId: Long,
    toAccountId: Long,
    amountCents: Long? = null,
    now: Long = System.currentTimeMillis()
): TransferCorrectionPreview {
    val plan = planSelfTransferReplacement(
        pendingId = pendingId,
        replaceTxId = replaceTxId,
        fromAccountId = fromAccountId,
        toAccountId = toAccountId,
        amountCents = amountCents,
        now = now
    )
    return buildTransferPreview(
        amountCents = plan.amountCents,
        occurredAt = plan.occurredAt,
        from = plan.from,
        to = plan.to,
        reversedTxIds = listOf(plan.oldEntity.id),
        warnings = plan.warnings,
        now = now
    )
}

/**
 * 确认 SELF_TRANSFER 待确认，同时把已自动入账的同金额支出/收入（[replaceTxId]）撤销并合并为 ONE 内部转账。
 * 一个事务内完成：待确认 CONFIRMED + resolvedTxId=新转账；新转账落库；旧自动记录 REVERSED + 修订 + 审计；
 * 旧记录来源/通知链接移到新转账；待确认原始通知与佐证通知关联到新转账；刷新。
 * 不重复记账：旧自动支出被撤销后，总现金恢复为真实值（支出场景 +金额）。
 *
 * @return 新内部转账的交易 id
 */
suspend fun MonertiaRepository.confirmSelfTransferReplacingTx(
    pendingId: Long,
    fromAccountId: Long,
    toAccountId: Long,
    replaceTxId: Long,
    amountCents: Long? = null,
    note: String = SELF_TRANSFER_REPLACE_NOTE,
    now: Long = System.currentTimeMillis(),
    reason: String = SELF_TRANSFER_REPLACE_REASON,
    expected: TransferCorrectionPreview? = null,
    candidates: List<SelfTransferReplaceCandidate>? = null
): Long {
    val resolvedNote = note.trim().ifBlank { SELF_TRANSFER_REPLACE_NOTE }
    val transferId = db.withTransaction {
        if (candidates != null) {
            require(candidates == selfTransferCandidates(pendingId, now, amountCents) &&
                candidates.any { it.txId == replaceTxId }) { "可合并的流水已变化，请重新核对" }
        }
        if (expected != null) {
            require(expected == previewSelfTransferReplacement(pendingId, replaceTxId, fromAccountId, toAccountId,
                amountCents, now)) { "合并后的金额已变化，请重新核对" }
        }
        val plan = planSelfTransferReplacement(
            pendingId = pendingId,
            replaceTxId = replaceTxId,
            fromAccountId = fromAccountId,
            toAccountId = toAccountId,
            amountCents = amountCents,
            now = now
        )
        val oldId = plan.oldEntity.id
        val oldSources = db.txSourceDao().getAll().filter { it.txId == oldId }
        val evidenceRows = db.pendingDao().evidenceFor(pendingId).map { it.toDomain() }
        val transfer = Transactions.transfer(
            amountCents = plan.amountCents,
            fromAccountId = plan.from.id,
            toAccountId = plan.to.id,
            occurredAt = plan.occurredAt,
            note = resolvedNote,
            source = TxSource.PENDING_CONFIRM
        ).copy(
            merchant = TRANSFER_CORRECTION_MERCHANT,
            category = TRANSFER_CORRECTION_MERCHANT
        )
        val newId = persistTransaction(transfer)
        val transferDesc = "内部转账 #$newId：${plan.from.name} → ${plan.to.name} ${Money.format(plan.amountCents)}"
        val oldTypeLabel = if (plan.oldTx.type == TxType.INCOME) "误记收入" else "误记支出"
        val impactOld = listOf(
            "原${oldTypeLabel}已撤销：原自动入账不再计入余额/今日已用/收入/支出统计",
            "已合并为$transferDesc；总现金按真实情况恢复（不再重复记账）",
            "原记录、来源与修订保留可查；新转账可在账本「转账」筛选查看"
        )
        reverseTxForCorrection(
            entity = plan.oldEntity, tx = plan.oldTx, transferId = newId, reason = reason,
            impact = impactOld, now = now, accountNames = plan.accountNames, oldSources = oldSources
        )
        // 来源记录：旧记录 → 新转账；待确认原始通知/佐证通知 → 新转账。
        val seen = mutableSetOf<Triple<String, Long?, String?>>()
        for (s in oldSources.sortedBy { it.id }) {
            val key = Triple(s.role, s.notificationId, s.importRowId)
            if (!seen.add(key)) {
                db.txSourceDao().deleteById(s.id)
                continue
            }
            db.txSourceDao().repoint(s.id, newId, now)
        }
        suspend fun addSourceOnce(role: TxSourceRole, notificationId: Long, confidence: Int) {
            val key = Triple(role.name, notificationId, null)
            if (!seen.add(key)) return
            db.txSourceDao().insert(
                TxSourceEntity(
                    txId = newId, role = role.name, notificationId = notificationId,
                    matchConfidence = confidence, linkedAt = now
                )
            )
        }
        val primaryNotificationId = plan.pendingEntity.notificationId
        primaryNotificationId?.let { nid ->
            val role = roleForNotification(db.notificationDao().getById(nid))
            addSourceOnce(role, nid, 100)
            db.notificationDao().linkToTx(nid, newId, NotificationRecordStatus.LINKED.name, now)
        }
        val evidenceNotifIds = evidenceRows.mapNotNull { ev ->
            val ref = ev.rawRef.orEmpty()
            if (!ref.startsWith("notification:")) return@mapNotNull null
            val nid = ref.removePrefix("notification:").toLongOrNull() ?: return@mapNotNull null
            nid to ev.confidence
        }
        for ((nid, conf) in evidenceNotifIds) {
            if (nid == primaryNotificationId) continue
            val role = roleForNotification(db.notificationDao().getById(nid))
            addSourceOnce(role, nid, maxOf(conf, 80))
            db.notificationDao().linkToTx(nid, newId, NotificationRecordStatus.EVIDENCE_ONLY.name, now)
        }
        // 其它曾链接到旧自动记录的通知（未被上面处理的）：改挂到新转账，保留证据状态。
        for (n in db.notificationDao().getByLinkedTx(oldId)) {
            if (n.id == primaryNotificationId || evidenceNotifIds.any { it.first == n.id }) continue
            val status = if (n.status == NotificationRecordStatus.EVIDENCE_ONLY.name) {
                NotificationRecordStatus.EVIDENCE_ONLY.name
            } else {
                NotificationRecordStatus.LINKED.name
            }
            db.notificationDao().linkToTx(n.id, newId, status, now)
        }
        // 待确认事件：补齐金额（如原本缺失）→ 分类 → 确认。
        var event = plan.event
        if (plan.pendingKnownAmountCents == null) {
            event = PendingStateMachine.applyEvidence(
                event,
                AmountEvidence(
                    pendingEventId = event.id, source = AmountEvidenceSource.MANUAL,
                    amountCents = plan.amountCents, confidence = 100, createdAt = now
                ),
                now
            )
            db.pendingDao().insertEvidence(
                AmountEvidenceEntity(
                    pendingEventId = pendingId, source = AmountEvidenceSource.MANUAL.name,
                    amountCents = plan.amountCents, confidence = 100, createdAt = now
                )
            )
        } else if ((event.knownAmountCents ?: 0L) <= 0L) {
            event = event.copy(knownAmountCents = plan.amountCents)
        }
        event = PendingStateMachine.classify(event, DirectionHint.TRANSFER, TxKindHint.TRANSFER, now)
        require(event.status == PendingStatus.READY_TO_CONFIRM) {
            "这条待确认当前状态（${pendingEStatusLabel(plan.pendingEntity.status)}）不能直接确认，请先在收件箱处理"
        }
        val confirmed = PendingStateMachine.confirm(event, newId, now)
        db.pendingDao().update(confirmed.copy(lastEvidenceAt = now).toEntity())
        // 其它已确认待确认事件若指向旧记录，一并指向存续的新转账。
        for (p in db.pendingDao().getAll()) {
            if (p.id != pendingId && p.resolvedTxId == oldId) {
                db.pendingDao().update(p.copy(resolvedTxId = newId))
            }
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.PENDING_CONFIRM.name, entityType = "pending", entityId = pendingId,
                detail = "confirmed self transfer -> tx $newId (replaced old tx #$oldId ${plan.amountCents} cents; ${plan.from.name}->${plan.to.name})"
            )
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CREATE.name, entityType = "transaction", entityId = newId,
                detail = "create transfer from self-transfer confirm: pending #$pendingId + replaced tx #$oldId -> " +
                    "transfer #$newId ${Money.format(plan.amountCents)} ${plan.from.name}->${plan.to.name}; note=$resolvedNote"
            )
        )
        newId
    }
    refreshWithReason(reason, now)
    return transferId
}

// ------------------------------------------------------------------ 公共入口：Inbox 证据行

/**
 * 读取一条待确认的展示用证据行：原始通知（pending.notificationId）+ 佐证通知（amount_evidence 的
 * rawRef="notification:<id>"），按“原始通知在前、其余按时间”排序。原文被保留期清理后 title/text 为空，
 * 但结构化金额仍保留；UI 需按空文本给出诚实文案。
 */
suspend fun MonertiaRepository.pendingEvidenceNotes(pendingId: Long): List<PendingEvidenceNote> {
    val pending = db.pendingDao().getById(pendingId) ?: return emptyList()
    val evidence = db.pendingDao().evidenceFor(pendingId).map { it.toDomain() }
    val rows = mutableListOf<PendingEvidenceNote>()
    val seen = mutableSetOf<Long>()
    suspend fun addNotification(notificationId: Long, amountCents: Long?, source: String, sourceLabel: String, confidence: Int) {
        if (!seen.add(notificationId)) return
        val n = db.notificationDao().getById(notificationId) ?: return
        rows += PendingEvidenceNote(
            notificationId = notificationId,
            source = source,
            sourceLabel = sourceLabel,
            appLabel = notificationAppLabel(n.packageName, n.parseChannel),
            title = n.title,
            text = n.text,
            amountCents = amountCents ?: n.parseAmountCents,
            occurredAt = if (n.postTime > 0L) n.postTime else n.receivedAt,
            confidence = confidence
        )
    }
    pending.notificationId?.let { addNotification(it, pending.knownAmountCents, "ORIGINAL", "原始通知", 100) }
    for (ev in evidence) {
        val ref = ev.rawRef.orEmpty()
        if (ref.startsWith("notification:")) {
            val nid = ref.removePrefix("notification:").toLongOrNull() ?: continue
            addNotification(nid, ev.amountCents, "ATTACHED", "佐证通知", ev.confidence)
        }
    }
    return rows.sortedWith(compareBy({ if (it.source == "ORIGINAL") 0 else 1 }, { it.occurredAt }))
}

// ------------------------------------------------------------------ 计划/校验（内部）

internal data class CorrectionGuard(
    val fixedPaid: Set<Long>,
    val emergency: Set<Long>,
    val refundedOriginals: Set<Long>,
    val openPendingTx: Set<Long>,
    val creditLinked: Set<Long>
)

private data class CorrectionPlan(
    val incomeEntity: TransactionEntity,
    val expenseEntity: TransactionEntity,
    val incomeTx: LedgerTransaction,
    val expenseTx: LedgerTransaction,
    val amountCents: Long,
    val occurredAt: Long,
    val from: Account,
    val to: Account,
    val accountNames: Map<Long, String>,
    val warnings: List<String>
)

private data class EligibleCorrectionTx(
    val entity: TransactionEntity,
    val tx: LedgerTransaction,
    val account: Account,
    val roleLabels: List<String>,
    val roleNames: Set<String>
)

private data class SelfTransferReplacePlan(
    val pendingEntity: PendingEventEntity,
    val event: PendingEvent,
    val oldEntity: TransactionEntity,
    val oldTx: LedgerTransaction,
    val amountCents: Long,
    val occurredAt: Long,
    val from: Account,
    val to: Account,
    val accountNames: Map<Long, String>,
    val pendingKnownAmountCents: Long?,
    val warnings: List<String>
)

internal suspend fun MonertiaRepository.loadCorrectionGuard(
    allTxs: List<TransactionEntity>? = null
): CorrectionGuard {
    val txs = allTxs ?: db.transactionDao().getAll()
    return CorrectionGuard(
        fixedPaid = db.fixedCostDao().getAll().mapNotNull { it.paidTxId }.toSet(),
        emergency = db.emergencyDao().getEvents().mapNotNull { it.txId }.toSet(),
        refundedOriginals = txs
            .filter { it.refundOfTxId != null && it.status == TxStatus.POSTED.name }
            .mapNotNull { it.refundOfTxId }
            .toSet(),
        openPendingTx = db.pendingDao().getAll()
            .filter { it.status !in CLOSED_PENDING_STATUSES }
            .flatMap { listOfNotNull(it.relatedTxId, it.resolvedTxId) }
            .toSet(),
        creditLinked = buildSet {
            addAll(db.creditPlanDao().getAll().mapNotNull { it.purchaseTxId })
            addAll(db.creditBillItemDao().getAll().filter { it.status == "ACTIVE" }.mapNotNull { it.txId })
            addAll(db.creditFeeLinkDao().getAll().filter { it.status == "ACTIVE" }.map { it.txId })
            addAll(db.creditAdjustmentDao().getActive().mapNotNull { it.refundTxId })
            addAll(db.creditAllocationDao().getActive().map { it.txId })
        }
    )
}

/**
 * 单笔交易是否可被纠正为内部转账（不含金额/时间配对校验）。
 * 返回 null 表示可纠正；否则返回给用户看的中文拒绝原因。
 */
internal fun validateCorrectableTx(
    tx: LedgerTransaction,
    entity: TransactionEntity,
    accounts: Map<Long, Account>,
    guard: CorrectionGuard
): String? {
    val isIncome = tx.type == TxType.INCOME
    val label = when {
        isIncome -> "收入记录"
        tx.type == TxType.EXPENSE_CASH -> "现金支出记录"
        else -> "「${txTypeLabel(tx.type.name)}」记录"
    }
    if (tx.type != TxType.INCOME && tx.type != TxType.EXPENSE_CASH) {
        return "只支持把「收入」或「现金支出」纠正为内部转账；${label}不能在账务纠正里合并（请在对应入口处理）"
    }
    if (entity.status != TxStatus.POSTED.name || tx.status != TxStatus.POSTED) {
        return if (isIncome) "收入记录已撤销/删除，不能重复纠正" else "支出记录已撤销/删除，不能重复纠正"
    }
    if (entity.historicalOnly || tx.historicalOnly) {
        return "${label}是历史导入记录，不参与当前余额与预算，不能改为内部转账"
    }
    if (tx.refundOfTxId != null) {
        return "${label}本身是退款/退回记录，不能改为内部转账；请用退款处理入口"
    }
    val cashLeg = tx.postings.singleOrNull()?.takeIf { it.role == PostingRole.CASH_LEG }
        ?: return "${label}的分录结构不符合直接纠正条件（只支持单账户现金收入/支出）"
    val expectedLeg = if (isIncome) tx.amountCents else -tx.amountCents
    if (cashLeg.amountCents != expectedLeg) {
        return "${label}的分录金额与交易金额不一致，数据可能异常，不能自动纠正"
    }
    if (isIncome) {
        if (tx.allocations.isEmpty() || tx.allocations.any { it.funding != Funding.NONE }) {
            return "${label}含特殊资金归属（非 NONE），不能改为内部转账"
        }
        if (tx.allocations.any { it.fixedCostId != null || it.emergencyEventId != null }) {
            return "${label}关联固定支出/应急金，请先在「计划」对应入口处理"
        }
    } else {
        if (tx.allocations.isEmpty() || tx.allocations.any { it.funding != Funding.DAILY }) {
            return "${label}含固定预留/应急金等特殊资金归属，不能直接改为内部转账；请先在「计划」对应入口处理"
        }
        if (tx.allocations.any { it.fixedCostId != null || it.emergencyEventId != null }) {
            return "${label}关联固定支出/应急金，请先在「计划」对应入口处理"
        }
    }
    if (tx.id in guard.fixedPaid) {
        return "${label}是固定支出的支付记录；请先在「计划→固定支出」中处理，不能直接改为内部转账"
    }
    if (tx.id in guard.emergency) {
        return "${label}关联应急金事件；请先在「计划→应急金」中处理，不能直接改为内部转账"
    }
    if (tx.id in guard.refundedOriginals) {
        return "${label}已有退款记录（${Money.format(tx.amountCents)} 或部分退款）；请先处理退款后再纠正"
    }
    if (tx.id in guard.creditLinked) {
        return "${label}已关联信用账单/分期/退款调整/还款；请先在信用页处理相关记录后再纠正"
    }
    if (tx.id in guard.openPendingTx) {
        return "${label}有待处理的确认事项（如扣款账户待确认）；请先在收件箱处理后再纠正"
    }
    val account = accounts[cashLeg.accountId]
        ?: return "${label}的现金账户不存在（#${cashLeg.accountId}），不能纠正"
    if (account.kind != AccountKind.CASH) {
        return "${label}不在现金账户上，不能与内部转账互换"
    }
    if (account.archived || !account.includeInAvailable) {
        return "${label}所在账户「${account.name}」已归档或未计入可用资金；请先处理账户状态，避免总现金变化"
    }
    return null
}

private fun validateTransferAccounts(
    accounts: Map<Long, Account>,
    fromAccountId: Long,
    toAccountId: Long
): Pair<Account, Account> {
    val from = accounts[fromAccountId] ?: throw IllegalArgumentException("转出账户不存在（#$fromAccountId）")
    val to = accounts[toAccountId] ?: throw IllegalArgumentException("转入账户不存在（#$toAccountId）")
    require(from.kind == AccountKind.CASH) { "转出账户必须是现金账户" }
    require(to.kind == AccountKind.CASH) { "转入账户必须是现金账户" }
    require(!from.archived && from.includeInAvailable) {
        "转出账户「${from.name}」已归档或未计入可用资金，不能用于内部转账"
    }
    require(!to.archived && to.includeInAvailable) {
        "转入账户「${to.name}」已归档或未计入可用资金，不能用于内部转账"
    }
    require(from.id != to.id) {
        "转出与转入账户不能相同；请选择两个不同的现金账户（例如「银行卡」和「微信零钱」）"
    }
    return from to to
}

private suspend fun MonertiaRepository.planCashPairCorrection(
    incomeTxId: Long,
    expenseTxId: Long,
    fromAccountId: Long,
    toAccountId: Long,
    occurredAt: Long?,
    now: Long
): CorrectionPlan {
    require(incomeTxId != expenseTxId) { "请选择两笔不同的记录：一笔收入与一笔现金支出" }
    val raw = db.transactionDao()
    val first = raw.getById(incomeTxId) ?: throw IllegalArgumentException("找不到记录 #$incomeTxId，可能已被删除")
    val second = raw.getById(expenseTxId) ?: throw IllegalArgumentException("找不到记录 #$expenseTxId，可能已被删除")
    val incomeE = when {
        first.type == TxType.INCOME.name -> first
        second.type == TxType.INCOME.name -> second
        else -> throw IllegalArgumentException(
            "账务纠正需要一笔收入记录 + 一笔现金支出记录；所选记录里没有收入（当前为「${txTypeLabel(first.type)}」与「${txTypeLabel(second.type)}」）"
        )
    }
    val expenseE = when {
        first.type == TxType.EXPENSE_CASH.name -> first
        second.type == TxType.EXPENSE_CASH.name -> second
        else -> {
            val other = if (incomeE.id == first.id) second else first
            throw IllegalArgumentException(
                "账务纠正需要一笔收入记录 + 一笔现金支出记录；另一笔是「${txTypeLabel(other.type)}」，" +
                    "不能合并为内部转账（信用消费、退款、还款、转账需在对应入口处理）"
            )
        }
    }
    require(incomeE.id != expenseE.id) { "收入与支出不能是同一笔记录" }
    val incomeTx = loadTransaction(incomeE.id) ?: throw IllegalArgumentException("收入记录加载失败")
    val expenseTx = loadTransaction(expenseE.id) ?: throw IllegalArgumentException("支出记录加载失败")
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val guard = loadCorrectionGuard()
    validateCorrectableTx(incomeTx, incomeE, accounts, guard)?.let { throw IllegalArgumentException(it) }
    validateCorrectableTx(expenseTx, expenseE, accounts, guard)?.let { throw IllegalArgumentException(it) }
    require(incomeTx.type == TxType.INCOME && expenseTx.type == TxType.EXPENSE_CASH) {
        "只能把一笔收入与一笔现金支出纠正为内部转账"
    }
    require(incomeTx.amountCents > 0L) { "金额必须大于 0" }
    require(incomeTx.amountCents == expenseTx.amountCents) {
        "两笔金额不一致（收入 ${Money.format(incomeTx.amountCents)}，支出 ${Money.format(expenseTx.amountCents)}），不能合并为一笔内部转账"
    }
    val gap = TimeX.distanceSaturated(incomeTx.occurredAt, expenseTx.occurredAt)
    require(gap <= TRANSFER_PAIR_MAX_GAP_MS) {
        "两笔记录相隔约 ${"%.1f".format(gap / 3_600_000.0)} 小时，超过 24 小时，不像同一笔误记；请核对后分别处理（可在账本手动补记一笔内部转账并撤销原记录）"
    }
    val (from, to) = validateTransferAccounts(accounts, fromAccountId, toAccountId)
    val pairMin = minOf(incomeTx.occurredAt, expenseTx.occurredAt)
    val pairMax = maxOf(incomeTx.occurredAt, expenseTx.occurredAt)
    val transferAt = occurredAt ?: pairMin
    require(transferAt <= now) { "转账时间不能晚于当前时间" }
    require(transferAt >= pairMin - TRANSFER_PAIR_MAX_GAP_MS && transferAt <= pairMax + TRANSFER_PAIR_MAX_GAP_MS) {
        "转账时间需在两笔误记记录附近（±24 小时内），请检查时间"
    }
    val incomeLegAccount = incomeTx.postings.first { it.role == PostingRole.CASH_LEG }.accountId
    val expenseLegAccount = expenseTx.postings.first { it.role == PostingRole.CASH_LEG }.accountId
    val warnings = buildList {
        if (incomeLegAccount == expenseLegAccount) {
            add(
                "两笔误记都记在「${accounts[incomeLegAccount]?.name ?: "同一账户"}」；纠正后该账户净变化为 0，" +
                    "请确认转出/转入账户与真实资金流向一致（例如银行卡 → 微信零钱）。"
            )
        }
    }
    return CorrectionPlan(
        incomeEntity = incomeE,
        expenseEntity = expenseE,
        incomeTx = incomeTx,
        expenseTx = expenseTx,
        amountCents = incomeTx.amountCents,
        occurredAt = transferAt,
        from = from,
        to = to,
        accountNames = accounts.mapValues { it.value.name },
        warnings = warnings
    )
}

private suspend fun MonertiaRepository.planSelfTransferReplacement(
    pendingId: Long,
    replaceTxId: Long,
    fromAccountId: Long,
    toAccountId: Long,
    amountCents: Long?,
    now: Long
): SelfTransferReplacePlan {
    val pendingE = db.pendingDao().getById(pendingId) ?: throw IllegalArgumentException("待确认事件不存在（#$pendingId）")
    require(pendingE.kind == SELF_TRANSFER_KIND) {
        "这条待确认不是本人内部划转（${pendingE.kind}），不能按「合并为内部转账」处理；请用普通确认或忽略"
    }
    require(pendingE.status !in CLOSED_PENDING_STATUSES) {
        "这条待确认已处理（${pendingEStatusLabel(pendingE.status)}），不能重复确认"
    }
    require(pendingE.status != PendingStatus.WAITING_FOR_CLAIM.name) {
        "这条待确认仍在等待到账确认，不能直接入账"
    }
    val evidence = db.pendingDao().evidenceFor(pendingId).map { it.toDomain() }
    val pendingKnown = pendingE.knownAmountCents?.takeIf { it > 0L }
        ?: evidence.lastOrNull { it.amountCents != null }?.amountCents
    val oldE = db.transactionDao().getById(replaceTxId)
        ?: throw IllegalArgumentException("找不到要合并的自动记录 #$replaceTxId，可能已被撤销或删除")
    val oldTx = loadTransaction(replaceTxId)
        ?: throw IllegalArgumentException("找不到要合并的自动记录 #$replaceTxId")
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val guard = loadCorrectionGuard()
    validateCorrectableTx(oldTx, oldE, accounts, guard)?.let { throw IllegalArgumentException(it) }
    require(oldE.source == TxSource.AUTO.name) {
        "只能合并自动记账生成的同金额记录；这笔 #$replaceTxId 不是自动记账记录，请核对后手动处理"
    }
    val amount = oldTx.amountCents
    require(amount > 0L) { "金额必须大于 0" }
    require(amountCents == null || amountCents == amount) {
        "输入的金额（${Money.format(amountCents ?: 0L)}）与已有自动记录金额（${Money.format(amount)}）不一致，不能合并；请核对后再处理"
    }
    require(pendingKnown == null || pendingKnown == amount) {
        "待确认金额（${Money.format(pendingKnown ?: 0L)}）与已有自动记录金额（${Money.format(amount)}）不一致，不能直接合并；请核对后分别处理"
    }
    val pendingAt = pendingE.occurredAt
    val transferAt = minOf(pendingAt, oldTx.occurredAt)
    require(transferAt <= now) { "转账时间不能晚于当前时间，请检查通知时间" }
    val gap = TimeX.distanceSaturated(oldTx.occurredAt, pendingAt)
    require(gap <= SELF_TRANSFER_REPLACE_WINDOW_MS) {
        "已有自动记录与这条待确认相隔约 ${(gap / 60_000.0).toInt()} 分钟，超过 10 分钟，不像同一笔划转；请在账本核对后再处理"
    }
    val (from, to) = validateTransferAccounts(accounts, fromAccountId, toAccountId)
    val warnings = buildList {
        if (pendingKnown == null) {
            add("这条待确认原本缺少金额；将使用已有自动记录的金额 ${Money.format(amount)}。")
        }
        add("将撤销已有自动${if (oldTx.type == TxType.INCOME) "收入" else "支出"} #${oldE.id}（${Money.format(amount)}，${accounts[oldTx.postings.first { it.role == PostingRole.CASH_LEG }.accountId]?.name ?: "原账户"}），不会重复记账。")
    }
    return SelfTransferReplacePlan(
        pendingEntity = pendingE,
        event = pendingE.toDomain(),
        oldEntity = oldE,
        oldTx = oldTx,
        amountCents = amount,
        occurredAt = transferAt,
        from = from,
        to = to,
        accountNames = accounts.mapValues { it.value.name },
        pendingKnownAmountCents = pendingKnown,
        warnings = warnings
    )
}

// ------------------------------------------------------------------ 预演构建（内部）

private suspend fun MonertiaRepository.buildTransferPreview(
    amountCents: Long,
    occurredAt: Long,
    from: Account,
    to: Account,
    reversedTxIds: List<Long>,
    warnings: List<String>,
    now: Long
): TransferCorrectionPreview {
    val data = loadAll()
    val reversedIds = reversedTxIds.toSet()
    val syntheticId = -9_000_000L - (amountCents % 1_000_000L)
    val synthetic = Transactions.transfer(
        amountCents = amountCents,
        fromAccountId = from.id,
        toAccountId = to.id,
        occurredAt = occurredAt,
        note = TRANSFER_CORRECTION_NOTE,
        source = TxSource.MANUAL
    ).copy(
        id = syntheticId,
        merchant = TRANSFER_CORRECTION_MERCHANT,
        category = TRANSFER_CORRECTION_MERCHANT
    )
    val modified = data.transactions.map { tx ->
        if (tx.id in reversedIds) tx.copy(status = TxStatus.REVERSED, reversedAt = now) else tx
    } + synthetic
    val creditInputs = loadCreditInputs(now)
    val epochDay = TimeX.epochDay(now, zone)
    val existingPlan = data.cycle?.let { db.dayPlanDao().get(it.id, epochDay)?.toDomain() }
    suspend fun evaluate(txs: List<LedgerTransaction>): BudgetSnapshot {
        val calendar = data.calendar(now,zone,txs=txs)
        return CashflowBudgetEngine.evaluate(
            CashflowBudgetEngine.Inputs(
                accounts = data.accounts,
                snapshots = data.snapshots,
                transactions = calendar.budgetTransactions().filter { !it.historicalOnly },
                emergency = data.emergency,
                fixedCosts = calendar.budgetRows(data.fixedCosts,data.cycle,zone),
                cycle = data.cycle,
                existingPlan = existingPlan,
                credit = if (data.preferences.settings == null) creditInputs else creditInputs.copy(transactions = txs),
                forward = data.preferences.context(calendar),
                tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)),
                now = now,
                zone = zone,
                recalcReason = "账务纠正预览"
            )
        )
    }
    val beforeBudget = evaluate(data.transactions)
    val afterBudget = evaluate(modified)
    val budgetApplicable = beforeBudget.status == BudgetStatus.ACTIVE || beforeBudget.status == BudgetStatus.ESTIMATED
    val cashBefore = LedgerEngine.cashCents(data.accounts, data.snapshots, data.transactions, now)
    val cashAfter = LedgerEngine.cashCents(data.accounts, data.snapshots, modified, now)
    val beforeBalances = data.accounts.associate { it.id to LedgerEngine.balanceAt(it.id, data.snapshots, data.transactions, now) }
    val afterBalances = data.accounts.associate { it.id to LedgerEngine.balanceAt(it.id, data.snapshots, modified, now) }
    val deltas = data.accounts
        .filter { beforeBalances[it.id] != afterBalances[it.id] }
        .sortedBy { it.id }
        .map {
            TransferCorrectionAccountDelta(
                accountId = it.id, name = it.name,
                beforeCents = beforeBalances[it.id] ?: 0L,
                afterCents = afterBalances[it.id] ?: 0L
            )
        }
    return TransferCorrectionPreview(
        amountCents = amountCents,
        occurredAt = occurredAt,
        fromAccountId = from.id,
        fromAccountName = from.name,
        toAccountId = to.id,
        toAccountName = to.name,
        reversedTxIds = reversedTxIds,
        cashBeforeCents = cashBefore,
        cashAfterCents = cashAfter,
        budgetApplicable = budgetApplicable,
        spentBeforeCents = if (budgetApplicable && beforeBudget.forward != null) beforeBudget.m6TodaySpentCents else if (budgetApplicable) beforeBudget.spentCents else 0L,
        spentAfterCents = if (budgetApplicable && afterBudget.forward != null) afterBudget.m6TodaySpentCents else if (budgetApplicable) afterBudget.spentCents else 0L,
        planBeforeCents = if (budgetApplicable && beforeBudget.forward != null) beforeBudget.m6ReferenceQuotaCents else if (budgetApplicable) beforeBudget.planCents else 0L,
        planAfterCents = if (budgetApplicable && afterBudget.forward != null) afterBudget.m6ReferenceQuotaCents else if (budgetApplicable) afterBudget.planCents else 0L,
        remainingBeforeCents = if (budgetApplicable && beforeBudget.forward != null) beforeBudget.m6TodayRemainingCents else if (budgetApplicable) beforeBudget.remainingCents else 0L,
        remainingAfterCents = if (budgetApplicable && afterBudget.forward != null) afterBudget.m6TodayRemainingCents else if (budgetApplicable) afterBudget.remainingCents else 0L,
        availableBeforeCents = beforeBudget.availableCents,
        availableAfterCents = afterBudget.availableCents,
        runwayDaysBefore = if (budgetApplicable) beforeBudget.runwayDays else null,
        runwayDaysAfter = if (budgetApplicable) afterBudget.runwayDays else null,
        trendDailyBeforeCents = if (budgetApplicable) beforeBudget.trendDailySpendCents else 0L,
        trendDailyAfterCents = if (budgetApplicable) afterBudget.trendDailySpendCents else 0L,
        consumptionBeforeCents = beforeBudget.consumptionTodayCents,
        consumptionAfterCents = afterBudget.consumptionTodayCents,
        accountDeltas = deltas,
        warnings = warnings
    )
}

/**
 * 建议转出/转入：
 * - 两笔分属不同账户（收入记在 I、支出记在 E）：旧分录等价于一笔 E→I 的内部转账（E 减少、I 增加），
 *   因此建议 支出账户 E → 收入账户 I；这样纠正前后各账户余额完全不变，只修正分类/统计；
 * - 两笔都记在同一账户 S：旧分录在 S 上净额为 0，无法从分录看出资金流向，按银行卡/钱包账户推断
 *   （通常 银行卡 → 微信零钱/支付宝余额；若 S 本身是钱包，则 S 为转入方；若 S 本身是银行卡，则 S 为转出方）。
 */
private fun suggestFromTo(
    incomeAccount: Account,
    expenseAccount: Account,
    cashAccounts: List<Account>,
    incomeRoles: Set<String>,
    expenseRoles: Set<String>
): Triple<Long?, Long?, String> {
    if (incomeAccount.id != expenseAccount.id && incomeAccount.kind == AccountKind.CASH && expenseAccount.kind == AccountKind.CASH) {
        return Triple(
            expenseAccount.id, incomeAccount.id,
            "支出记在「${expenseAccount.name}」、收入记在「${incomeAccount.name}」→ 建议 ${expenseAccount.name} → ${incomeAccount.name}" +
                "（钱从支出账户转出、进入收入账户；账户余额保持不变）"
        )
    }
    val s = incomeAccount
    val from: Long?
    val to: Long?
    when {
        // 误记都落在钱包账户（如微信零钱/支付宝余额）：钱包是转入方，转出方优先取银行卡。
        isWalletLike(s) && !isBankLike(s) -> {
            to = s.id
            from = cashAccounts.firstOrNull { it.id != s.id && isBankLike(it) }?.id
                ?: cashAccounts.firstOrNull { it.id != s.id }?.id
        }
        // 误记都落在银行卡：银行卡是转出方，转入方优先取钱包账户。
        isBankLike(s) && !isWalletLike(s) -> {
            from = s.id
            to = cashAccounts.firstOrNull { it.id != s.id && isWalletLike(it) }?.id
                ?: cashAccounts.firstOrNull { it.id != s.id }?.id
        }
        // 通用账户（如“我的现金”）：优先 银行→钱包；没有钱包时用另一个账户，否则用 S 作为转入。
        else -> {
            val bank = cashAccounts.firstOrNull { it.id != s.id && isBankLike(it) }
            val wallet = cashAccounts.firstOrNull { it.id != s.id && isWalletLike(it) }
            from = bank?.id ?: s.id
            to = when {
                wallet != null && wallet.id != from -> wallet.id
                s.id != from -> s.id
                else -> cashAccounts.firstOrNull { it.id != from }?.id
            }
        }
    }
    val fromName = cashAccounts.firstOrNull { it.id == from }?.name
    val toName = cashAccounts.firstOrNull { it.id == to }?.name
    val reason = when {
        from == null || to == null || from == to ->
            "两笔都记在「${s.name}」；还需要新增一个不同的${if (from == null) "转出" else "转入"}账户（如「银行卡」或「微信零钱」）才能记为内部转账"
        else -> "两笔都记在「${s.name}」；建议 ${fromName ?: "转出账户"} → ${toName ?: "转入账户"}（按银行卡/钱包账户推断）；请按真实资金流向核对"
    }
    return Triple(from, to, reason)
}

private fun isBankLike(acc: Account): Boolean =
    acc.accountType == ManageAccountType.BANK.key || acc.name.contains("银行") || acc.name.contains("卡")

private fun isWalletLike(acc: Account): Boolean =
    acc.accountType == ManageAccountType.WECHAT.key || acc.accountType == ManageAccountType.ALIPAY.key ||
        acc.name.contains("微信") || acc.name.contains("零钱") || acc.name.contains("支付宝")

private fun pairScore(
    gapMs: Long,
    income: LedgerTransaction,
    expense: LedgerTransaction,
    incomeRoles: Set<String>,
    expenseRoles: Set<String>,
    incomeAccount: Account,
    expenseAccount: Account
): Int {
    var score = when {
        gapMs <= 5L * 60_000 -> 6
        gapMs <= 30L * 60_000 -> 4
        gapMs <= 2L * 3600_000 -> 2
        else -> 1
    }
    if (income.source == TxSource.AUTO) score += 3
    if (expense.source == TxSource.AUTO) score += 3
    if (income.source == TxSource.AUTO && expense.source == TxSource.AUTO) score += 2
    val incomeBank = incomeRoles.any { it == TxSourceRole.BANK_APP.name || it == TxSourceRole.BANK_SMS.name }
    val incomeWallet = incomeRoles.any { it == TxSourceRole.WALLET.name }
    val expenseBank = expenseRoles.any { it == TxSourceRole.BANK_APP.name || it == TxSourceRole.BANK_SMS.name }
    val expenseWallet = expenseRoles.any { it == TxSourceRole.WALLET.name }
    // 典型“银行卡 → 钱包”划转：一笔银行证据 + 一笔钱包证据；两笔金额相同时间相近。
    if ((incomeBank && expenseWallet) || (incomeWallet && expenseBank)) score += 2
    if (incomeBank || expenseBank) score += 1
    if (incomeWallet || expenseWallet) score += 1
    if (incomeAccount.id != expenseAccount.id) score += 1
    return score
}

// ------------------------------------------------------------------ 执行辅助（内部）

private suspend fun MonertiaRepository.reverseTxForCorrection(
    entity: TransactionEntity,
    tx: LedgerTransaction,
    transferId: Long,
    reason: String,
    impact: List<String>,
    now: Long,
    accountNames: Map<Long, String>,
    oldSources: List<TxSourceEntity>
) {
    val before = correctionSnapshot(tx, accountNames)
    db.transactionDao().updateStatus(entity.id, TxStatus.REVERSED.name, now)
    insertCorrectionRevision(entity.id, CORRECTION_REVISION_KIND, reason, before, JSONObject(), impact, now)
    bumpCorrectionRevision(entity.id, now)
    val sourceSummary = oldSources.joinToString(",") { s -> "${s.role}#${s.notificationId ?: "-"}" }
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.REVERSE.name, entityType = "transaction", entityId = entity.id,
            detail = "correct to transfer #$transferId: reverse ${tx.type.name} ${Money.format(tx.amountCents)}; " +
                "sources=[$sourceSummary]; reason=$reason"
        )
    )
}

private suspend fun MonertiaRepository.moveSourcesToTransfer(
    oldSources: List<TxSourceEntity>,
    newTxId: Long,
    now: Long
) {
    val seen = mutableSetOf<Triple<String, Long?, String?>>()
    for (s in oldSources.sortedBy { it.id }) {
        val key = Triple(s.role, s.notificationId, s.importRowId)
        if (!seen.add(key)) {
            db.txSourceDao().deleteById(s.id)
            continue
        }
        db.txSourceDao().repoint(s.id, newTxId, now)
    }
}

private suspend fun MonertiaRepository.insertCorrectionRevision(
    txId: Long,
    kind: String,
    reason: String,
    before: JSONObject,
    after: JSONObject,
    impact: List<String>,
    at: Long
) {
    val seq = db.transactionRevisionDao().nextSeq(txId)
    db.transactionRevisionDao().insert(
        TransactionRevisionEntity(
            txId = txId, seq = seq, at = at, kind = kind, reason = reason,
            beforeJson = before.toString(), afterJson = after.toString(),
            impactJson = JSONArray(impact).toString()
        )
    )
}

private suspend fun MonertiaRepository.bumpCorrectionRevision(txId: Long, at: Long) {
    val entity = db.transactionDao().getById(txId) ?: return
    db.transactionDao().update(entity.copy(editedAt = at, revisionCount = entity.revisionCount + 1))
}

private fun correctionSnapshot(tx: LedgerTransaction, accountNames: Map<Long, String>): JSONObject {
    val obj = JSONObject()
    obj.put("type", tx.type.name)
    obj.put("amount", Money.format(tx.amountCents))
    obj.put("occurredAt", correctionDateTime(tx.occurredAt))
    obj.put("merchant", tx.merchant ?: "")
    obj.put("category", tx.category ?: "")
    obj.put("note", tx.note)
    obj.put("accountId", tx.postings.joinToString("/") { accountNames[it.accountId] ?: "#${it.accountId}" })
    obj.put("funding", tx.allocations.joinToString("/") { it.funding.name })
    return obj
}

private fun correctionDateTime(at: Long): String {
    val d = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
    return "%04d-%02d-%02d %02d:%02d".format(d.year, d.monthValue, d.dayOfMonth, d.hour, d.minute)
}

private fun txTypeLabel(type: String): String = when (type) {
    TxType.INCOME.name -> "收入"
    TxType.EXPENSE_CASH.name -> "现金支出"
    TxType.EXPENSE_CREDIT.name -> "信用消费"
    TxType.REFUND_CASH.name -> "现金退款"
    TxType.REFUND_CREDIT.name -> "信用退款"
    TxType.REPAYMENT.name -> "还款"
    TxType.TRANSFER.name -> "转账"
    else -> type
}

private fun pendingEStatusLabel(status: String): String = when (status) {
    PendingStatus.DETECTED.name -> "刚发现"
    PendingStatus.WAITING_FOR_CLAIM.name -> "待到账确认"
    PendingStatus.WAITING_FOR_AMOUNT.name -> "待补金额"
    PendingStatus.WAITING_FOR_CLASSIFICATION.name -> "待选用途"
    PendingStatus.READY_TO_CONFIRM.name -> "待确认入账"
    PendingStatus.CONFIRMED.name -> "已入账"
    PendingStatus.DISMISSED.name -> "已忽略"
    PendingStatus.EXPIRED.name -> "已过期"
    else -> status
}

private fun txSourceLabel(source: TxSource): String = when (source) {
    TxSource.AUTO -> "自动记账"
    TxSource.MANUAL -> "手动记账"
    TxSource.IMPORT -> "导入"
    TxSource.PENDING_CONFIRM -> "待确认入账"
}

private fun roleLabel(role: TxSourceRole): String = when (role) {
    TxSourceRole.WALLET -> "钱包通知"
    TxSourceRole.BANK_APP -> "银行App通知"
    TxSourceRole.BANK_SMS -> "银行短信"
    TxSourceRole.CARRIER_CONFIRMATION -> "运营商确认"
    TxSourceRole.IMPORT_ROW -> "导入记录"
    TxSourceRole.MANUAL -> "手动"
    TxSourceRole.DUPLICATE_DELIVERY -> "重复投递"
    TxSourceRole.CONTENT_UPDATE -> "通知更新"
}

private fun sourceRoleLabels(sources: List<TxSourceEntity>): List<String> =
    sources.mapNotNull { runCatching { TxSourceRole.valueOf(it.role) }.getOrNull() }
        .map { roleLabel(it) }
        .distinct()

private fun roleForNotification(n: NotificationRecordEntity?): TxSourceRole {
    if (n == null) return TxSourceRole.WALLET
    val pkg = n.packageName.lowercase()
    val channel = n.parseChannel.orEmpty()
    val evidence = n.evidenceType.uppercase()
    return when {
        pkg.contains("tencent.mm") || pkg.contains("alipay") -> TxSourceRole.WALLET
        pkg.contains("sms") || pkg.contains("mms") || pkg.contains("telephony") || channel.contains("短信") -> TxSourceRole.BANK_SMS
        evidence.contains("BANK") || channel.contains("银行") || pkg.contains("bank") ||
            listOf("icbc", "cmb", "ccb", "abc", "boc", "psbc", "cmbc", "spdb", "citic", "pab", "hxb", "ceb", "cgb", "unionpay")
                .any { pkg.contains(it) } -> TxSourceRole.BANK_APP
        else -> TxSourceRole.WALLET
    }
}

private fun notificationAppLabel(pkg: String, channel: String?): String {
    val p = pkg.lowercase()
    val ch = channel.orEmpty()
    return when {
        p.contains("tencent.mm") -> "微信支付"
        p.contains("alipay") -> "支付宝"
        p.contains("sms") || p.contains("mms") || p.contains("telephony") || ch.contains("短信") -> "银行短信"
        ch.contains("银行") || p.contains("bank") ||
            listOf("icbc", "cmb", "ccb", "abc", "boc", "psbc", "cmbc", "spdb", "citic", "pab", "hxb", "ceb", "cgb", "unionpay")
                .any { p.contains(it) } -> "银行通知"
        p.isBlank() -> "系统通知"
        else -> pkg
    }
}
