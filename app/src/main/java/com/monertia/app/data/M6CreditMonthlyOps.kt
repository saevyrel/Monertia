package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.credit.MonthlyScheduleItem
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.YearMonth

internal const val M6_OPENING_DUE_PREFIX = "M6_OPENING_DUE"
internal const val M6_SKIP_BUDGET = "m6_skip_budget"
internal const val M6_BACKFILL_TAG = "M6_BACKFILL"
internal const val M6_REVIEW_BEFORE_TAG = "M6_REVIEW_BEFORE="
internal const val M6_AGGREGATE_TAG = "M6_AGGREGATE=1"
internal const val M6_SCHEDULE_HASH_TAG = "M6_SCHEDULE_HASH="
internal const val M6_SCHEDULE_META_PREFIX = "m6_schedule_import:"
internal const val M6_FIX_TAG = "M6_FIX="
internal const val M6_LEGACY_KEEP_PREFIX = "m6_legacy_keep:"

data class MonthlyCreditOverview(
    val productId: Long,
    val name: String,
    val rule: CreditRepaymentRule,
    val statementDay: Int?,
    val repaymentDay: Int?,
    val debtCents: Long,
    val unbilledCents: Long,
    val obligationCents: Long,
    val currentDueCents: Long,
    val currentDueEpochDay: Long?,
    val expectedDueEpochDay: Long?,
    val predicted: List<MonthlyScheduleItem>,
    val nextDueEpochDay: Long?,
    val nextDueCents: Long,
    val deltaCents: Long,
    val dataComplete: Boolean,
    val note: String,
    /** 期初本期应还对应的账单 id（存在时）。 */
    val openingBillId: Long? = null,
    /** 期初本期应还账单当前未还金额。 */
    val openingDueCents: Long = 0L,
    /** 当前“本期应还”来自哪张账单（期初或最早未还账单）。 */
    val currentDueBillId: Long? = null
)

data class ScheduleImportRow(
    val periodKey: String,
    val amountCents: Long
)

data class ScheduleImportResult(
    val planId: Long?,
    val importedMonths: Int,
    val scheduleCents: Long,
    val unsplitCents: Long,
    val duplicate: Boolean,
    val message: String,
    /** 与已有分期/账单/期初解释冲突，未写入任何数据。 */
    val conflict: Boolean = false,
    val conflictReason: String? = null,
    /** 被本次导入替换掉的旧聚合排期计划。 */
    val replacedPlanId: Long? = null,
    /** 本次导入冲减的期初本期应还金额。 */
    val absorbedOpeningCents: Long = 0L,
    /** M6.1：本次为 NEW 月新建的聚合行数（= importedMonths）。 */
    val newMonths: Int = 0,
    /** M6.1：与现有账单/分期完全一致（零写入）的月数。 */
    val matchedMonths: Int = 0,
    /** M6.1：DIFF 但按用户选择保留现有（零写入）的月数。 */
    val keptMonths: Int = 0,
    /** M6.1：原地校正已有账单/分期的月数。 */
    val correctedMonths: Int = 0,
    /** M6.1：DIFF 月数（= keptMonths + correctedMonths）。 */
    val diffMonths: Int = 0,
    /** M6.1：本次零写入（全部一致/保留/重复）。 */
    val noWrite: Boolean = false,
    /** M6.1：当前是否存在可撤销的导入改动（本次写入或之前未撤销的批次）。 */
    val undoable: Boolean = false,
    /** M6.1：撤销令牌：`plan:<planId>` 或 `product:<productId>`。 */
    val undoToken: String? = null,
    /** M6.1：逐月匹配明细（MATCHED / DIFF / NEW、canCorrect 与原因）。 */
    val monthMatches: List<ScheduleMonthMatch> = emptyList()
)

/** In-memory review only. Never persisted in an import record or in a saved UI state. */
data class ScheduleImportBasis(
    val product: com.monertia.core.model.CreditProductState,
    val day: Long, val scheduleHash: String, val title: String, val actions: Map<String, ScanDiffAction>
)

data class ScheduleImportPreview(
    val allowed: Boolean,
    val duplicate: Boolean = false,
    val conflict: Boolean = false,
    val blockers: List<String> = emptyList(),
    val conflictReason: String? = null,
    val existingPlanId: Long? = null,
    val replacedPlanId: Long? = null,
    val importMonths: Int = 0,
    val scheduleCents: Long = 0L,
    val unsplitCents: Long = 0L,
    val absorbedOpeningCents: Long = 0L,
    val openingBeforeCents: Long = 0L,
    val openingAfterCents: Long = 0L,
    val aggregateBeforeCents: Long = 0L,
    val aggregateAfterCents: Long = 0L,
    val debtBeforeCents: Long = 0L,
    val debtAfterCents: Long = 0L,
    val obligationBeforeCents: Long = 0L,
    val obligationAfterCents: Long = 0L,
    val currentDueBeforeCents: Long = 0L,
    val currentDueAfterCents: Long = 0L,
    val nextDueBeforeEpochDay: Long? = null,
    val nextDueAfterEpochDay: Long? = null,
    val nextDueBeforeCents: Long = 0L,
    val nextDueAfterCents: Long = 0L,
    val monthlyBefore: List<MonthlyScheduleItem> = emptyList(),
    val monthlyAfter: List<MonthlyScheduleItem> = emptyList(),
    val predictedAfter: List<MonthlyScheduleItem> = emptyList(),
    val deltaBeforeCents: Long = 0L,
    val deltaAfterCents: Long = 0L,
    val message: String = "",
    val blocked: Boolean = false,
    val newMonths: Int = 0,
    val matchedMonths: Int = 0,
    val keptMonths: Int = 0,
    val correctedMonths: Int = 0,
    val diffMonths: Int = 0,
    val noWrite: Boolean = false,
    val undoable: Boolean = false,
    val undoToken: String? = null,
    val monthMatches: List<ScheduleMonthMatch> = emptyList(),
    val basis: ScheduleImportBasis? = null
)

data class LegacyBackfillPreview(
    val allowed: Boolean,
    val blockers: List<String> = emptyList(),
    val totalDueCents: Long = 0L,
    val absorbedUnknownCents: Long = 0L,
    val absorbedAggregateCents: Long = 0L,
    val absorbedOpeningCents: Long = 0L,
    val debtBeforeCents: Long = 0L,
    val debtAfterCents: Long = 0L,
    val unbilledBeforeCents: Long = 0L,
    val unbilledAfterCents: Long = 0L,
    val obligationBeforeCents: Long = 0L,
    val obligationAfterCents: Long = 0L,
    val openingBeforeCents: Long = 0L,
    val openingAfterCents: Long = 0L,
    val aggregateBeforeCents: Long = 0L,
    val aggregateAfterCents: Long = 0L,
    val currentDueBeforeCents: Long = 0L,
    val currentDueAfterCents: Long = 0L,
    val nextDueBeforeEpochDay: Long? = null,
    val nextDueAfterEpochDay: Long? = null,
    val nextDueBeforeCents: Long = 0L,
    val nextDueAfterCents: Long = 0L,
    val monthlyBefore: List<MonthlyScheduleItem> = emptyList(),
    val monthlyAfter: List<MonthlyScheduleItem> = emptyList(),
    val predictedAfter: List<MonthlyScheduleItem> = emptyList(),
    val deltaBeforeCents: Long = 0L,
    val deltaAfterCents: Long = 0L,
    val message: String = ""
)

data class InstallmentPeriodOverview(
    val periodId: Long,
    val periodIndex: Int,
    val dueEpochDay: Long,
    val amountCents: Long,
    val paidCents: Long,
    val outstandingCents: Long,
    val overdue: Boolean,
    val needsReview: Boolean,
    val includedInBill: Boolean,
    val status: InstallmentPeriodStatus
)

data class InstallmentPlanOverview(
    val planId: Long,
    val productId: Long,
    val title: String,
    val legacy: Boolean,
    val active: Boolean,
    val status: InstallmentPlanStatus,
    /** 原始总期数（补录/导入备注里的 total，否则 totalPeriods）。 */
    val originalPeriods: Int,
    /** 剩余未还期数（未还且不属于历史待核的期次数量）。 */
    val remainingPeriods: Int,
    /** 已过期/未物化历史期数（备注 past + 历史待核期次数），不推定逾期。 */
    val historicalPeriods: Int,
    val totalDueCents: Long,
    val paidCents: Long,
    val outstandingCents: Long,
    val nextDueEpochDay: Long? = null,
    val nextDueCents: Long = 0L,
    val needsReview: Boolean = false,
    val purchaseTxId: Long? = null,
    val periods: List<InstallmentPeriodOverview> = emptyList()
)

internal fun m6NowDay(zone: java.time.ZoneId, now: Long): Long =
    TimeX.epochDay(now, zone)

internal fun profileRule(profile: CreditProfile?): CreditRepaymentRule =
    CreditRepaymentRule.fromKey(profile?.repaymentRule)

/** 解析 M6 备注：`;` 分隔的 key=value 片段（如 `M6_FIX=...`、`absorbedOpening=...`）。 */
internal fun m6NoteMap(note: String): Map<String, String> =
    note.split(';').mapNotNull { token ->
        val i = token.indexOf('=')
        if (i <= 0) null else token.substring(0, i).trim() to token.substring(i + 1).trim()
    }.toMap()

internal fun m6NoteValue(note: String, key: String): String? = m6NoteMap(note)[key]

internal fun m6AppendNote(note: String, marker: String): String =
    if (note.isBlank()) marker else if (note.contains(marker)) note else "$note;$marker"

internal fun m6FixActionOf(note: String): String? = m6NoteValue(note, "M6_FIX")

/** 最新一张未作废的期初本期应还账单（含已还清的历史一张，用于展示/修正）。 */
internal fun m6OpeningBillOf(bills: List<CreditBillEntity>): CreditBillEntity? =
    bills.filter { it.note.startsWith(M6_OPENING_DUE_PREFIX) && it.status != CreditBillStatus.VOIDED.name }
        .maxByOrNull { it.id }

internal fun m6ScheduleMetaKey(productId: Long, hash: String): String =
    "$M6_SCHEDULE_META_PREFIX$productId:$hash"

internal fun m6IsAggregatePlan(note: String): Boolean =
    note.contains(M6_AGGREGATE_TAG) || note.contains(M6_SCHEDULE_HASH_TAG)

internal class M6PreviewRollback(val payload: Any) : RuntimeException()

/** 跳过预算初始化，但仍建立一个 0 元默认现金账户，保证可以直接记账。 */
suspend fun MonertiaRepository.m6SkipOnboarding(
    now: Long = System.currentTimeMillis(),
    initialBudget: com.monertia.core.budget.ForwardBudget.Settings? = null,
    allowFirstRunCredit: Boolean = false
) {
    db.withTransaction {
        val accounts = db.accountDao().getAll()
        require(accounts.isEmpty() || (allowFirstRunCredit &&
            db.appMetaDao().get(MonertiaRepository.META_ONBOARDING) != "true" &&
            accounts.all { it.kind == AccountKind.CREDIT.name })) { "已存在账户，不能重复初始化" }
        val id = db.accountDao().insert(
            AccountEntity(
                name = MonertiaRepository.DEFAULT_CASH_NAME, kind = AccountKind.CASH.name,
                accountType = ManageAccountType.CASH.key, createdAt = now
            )
        )
        db.snapshotDao().insert(
            BalanceSnapshotEntity(
                accountId = id, asOf = now, balanceCents = 0L,
                reason = SnapshotReason.INITIAL.name, note = "跳过初始化，先记账", createdAt = now
            )
        )
        setMeta(MonertiaRepository.META_DEFAULT_ACCOUNT, id.toString())
        if (initialBudget != null) initializeBudget(initialBudget)
        setMeta(MonertiaRepository.META_ONBOARDING, "true")
        if (db.appMetaDao().get(MonertiaRepository.META_CREDIT_COMPLETENESS) == null) {
            setMeta(MonertiaRepository.META_CREDIT_COMPLETENESS, CreditCompleteness.UNKNOWN.name)
        }
        setMeta(M6_SKIP_BUDGET, "true")
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "onboarding",
                entityId = id, detail = "M6 skip onboarding; default cash account created for direct entries"
            )
        )
    }
    refresh(now)
}

/** 重新设置参考资金与天数（已有账户时按总现金重新对齐默认账户）。 */
suspend fun MonertiaRepository.setReferenceBudget(
    cashCents: Long,
    days: Int,
    now: Long = System.currentTimeMillis(),
    reviewed: ReferenceBudgetPreview? = null
) {
    require(cashCents >= 0) { "初始资金不能为负" }
    SafeMoneyMath.requireWithinCeiling(cashCents, "参考资金")
    require(days in 1..3660) { "使用天数需为 1–3660 天" }
    db.withTransaction {
        if (reviewed != null) require(previewReferenceBudget(cashCents, days, now) == reviewed) {
            "账户、周期或预算已变化，请重新核对预览"
        }
        val accounts = db.accountDao().getAll().map { it.toDomain() }
        val cashAccounts = accounts.filter { it.kind == AccountKind.CASH && it.includeInAvailable && !it.archived }
        val metaDefault = db.appMetaDao().get(MonertiaRepository.META_DEFAULT_ACCOUNT)?.toLongOrNull()
        val defaultId = metaDefault?.takeIf { id -> cashAccounts.any { it.id == id } }
            ?: cashAccounts.firstOrNull()?.id
            ?: db.accountDao().insert(
                AccountEntity(
                    name = MonertiaRepository.DEFAULT_CASH_NAME, kind = AccountKind.CASH.name,
                    accountType = ManageAccountType.CASH.key, createdAt = now
                )
            )
        if (metaDefault != defaultId) {
            setMeta(MonertiaRepository.META_DEFAULT_ACCOUNT, defaultId.toString())
        }
        val data = loadAll()
        // 其他现金账户可能包含默认账户之外的余额；用总目标减去其他现金，得到默认账户应校准值。
        val balances = cashAccounts.associate {
            it.id to LedgerEngine.balanceAt(it.id, data.snapshots, data.transactions, now)
        }
        val defaultTarget = referenceAccountTarget(cashCents, balances, defaultId)
        db.snapshotDao().insert(
            BalanceSnapshotEntity(
                accountId = defaultId, asOf = now, balanceCents = defaultTarget,
                reason = SnapshotReason.CALIBRATION.name, note = "参考预算：手头可用资金", createdAt = now
            )
        )
        val day = TimeX.epochDay(now, zone)
        val end = day + days - 1
        val active = db.cycleDao().latestActive()
        if (active == null) {
            db.cycleDao().insert(BudgetCycleEntity(startEpochDay = day, endEpochDay = end, createdAt = now))
        } else {
            db.cycleDao().update(active.copy(endEpochDay = end))
        }
        // Publish onboarding only with the completed budget. Publishing a temporary
        // skipped state would dispose the first-run UI before its refresh finishes.
        if (db.appMetaDao().get(MonertiaRepository.META_ONBOARDING) != "true") {
            initializeBudget()
            if (db.appMetaDao().get(MonertiaRepository.META_CREDIT_COMPLETENESS) == null) {
                setMeta(MonertiaRepository.META_CREDIT_COMPLETENESS, CreditCompleteness.UNKNOWN.name)
            }
            setMeta(MonertiaRepository.META_ONBOARDING, "true")
        }
        setMeta(M6_SKIP_BUDGET, "false")
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "budget_cycle",
                entityId = active?.id, detail = "M6 set reference budget cash=$cashCents days=$days"
            )
        )
    }
    refreshWithReason("重新设置资金与天数", now)
}

/** 编辑信用产品基础资料（名称/类型）；不改余额、账单与规则。 */
suspend fun MonertiaRepository.updateCreditProductBasics(
    productId: Long,
    name: String,
    productType: CreditProductType,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
) {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "信用产品名称不能为空" }
    db.withTransaction {
        val account = db.accountDao().getById(productId) ?: error("信用账户不存在")
        require(account.kind == AccountKind.CREDIT.name) { "只能编辑信用账户" }
        checkInstallmentReview(reviewed, productId, now)
        val others = db.accountDao().getAll().filter { it.id != productId }
        require(others.none { it.name.trim() == trimmed }) { "已有同名账户" }
        val profile = db.creditProfileDao().getByAccount(productId) ?: error("信用资料不存在")
        db.accountDao().update(account.copy(name = trimmed))
        db.creditProfileDao().update(
            profile.copy(displayName = trimmed, productType = productType.name, updatedAt = now)
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                entityId = productId, detail = "edit credit product name=$trimmed type=${productType.name}"
            )
        )
    }
    refresh(now)
}

/**
 * 保存普通月付规则与期初本期应还。
 *
 * 规则：只改信用产品资料与“期初本期应还”账单；**不新增消费、不改写任何历史/已确认账单**
 * （除期初应还账单本身，且已有还款/调整时拒绝直接改）。规则变更只影响后续预测。
 *
 * 本期应还上限：不得超过“尚未被账单/计划/未出账消费解释的欠款”。
 * 即 delta + 期初应还当前未还；这样快照之后的新消费（未出账）不会被误算进本期应还。
 */
suspend fun MonertiaRepository.setMonthlyCreditRule(
    productId: Long,
    rule: CreditRepaymentRule,
    statementDay: Int?,
    repaymentDay: Int?,
    currentDueCents: Long?,
    currentDueEpochDay: Long?,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
): Long? {
    val openingBillId = db.withTransaction {
        checkInstallmentReview(reviewed, productId, now)
        setMonthlyCreditRuleInTx(
            productId, rule, statementDay, repaymentDay, currentDueCents, currentDueEpochDay, now
        )
    }
    refreshWithReason("更新普通月付设置", now)
    return openingBillId
}

internal suspend fun MonertiaRepository.setMonthlyCreditRuleInTx(
    productId: Long,
    rule: CreditRepaymentRule,
    statementDay: Int?,
    repaymentDay: Int?,
    currentDueCents: Long?,
    currentDueEpochDay: Long?,
    now: Long = System.currentTimeMillis()
): Long? {
    if (rule != CreditRepaymentRule.UNSET) {
        require(repaymentDay != null && repaymentDay in 1..31) { "还款日需为 1–31 日" }
    }
    if (rule == CreditRepaymentRule.STATEMENT_CYCLE) {
        require(statementDay != null && statementDay in 1..31) { "账单日需为 1–31 日" }
    }
    if (currentDueCents != null) require(currentDueCents >= 0L) { "本期应还不能为负" }
    if (currentDueEpochDay != null) require(currentDueEpochDay > 0L) { "到期日不正确" }
    val dueCents = currentDueCents?.takeIf { it > 0L }
    dueCents?.let { SafeMoneyMath.requireWithinCeiling(it,"本期应还") }
    if (dueCents != null) {
        require(currentDueEpochDay != null && currentDueEpochDay > 0L) { "填写本期应还时请同时选择到期日" }
    }
    var openingBillId: Long? = null
    run {
        val account = db.accountDao().getById(productId) ?: error("信用账户不存在")
        require(account.kind == AccountKind.CREDIT.name) { "只能设置信用产品月付规则" }
        val profile = db.creditProfileDao().getByAccount(productId) ?: error("信用资料不存在")
        val engine = creditEngineAt(now)
        val product = engine.products.firstOrNull { it.accountId == productId } ?: error("信用产品不存在")
        val bills = db.creditBillDao().getByAccount(productId)
        val opening = m6OpeningBillOf(bills)
        val openingState = opening?.let { b -> product.bills.firstOrNull { it.bill.id == b.id } }
        val openingOutstanding = openingState?.outstandingCents ?: 0L
        if (dueCents != null) {
            // 期初应还替换掉当前期初应还后，Δ = delta + 当前期初未还 − 新应还，必须 ≥ 0。
            val maxAllowed = SafeMoneyMath.addExact(product.deltaCents, openingOutstanding)
            require(dueCents <= maxAllowed) {
                "本期应还 ${Money.format(dueCents)} 超过可指定的未解释欠款 ${Money.format(maxOf(0L, maxAllowed))}；" +
                    "快照之后的新消费先进入下期预计账单，不直接算本期应还"
            }
        }
        db.creditProfileDao().update(
            profile.copy(
                repaymentRule = rule.key,
                statementDay = if (rule == CreditRepaymentRule.STATEMENT_CYCLE) statementDay else profile.statementDay,
                repaymentDay = if (rule == CreditRepaymentRule.UNSET) null else repaymentDay,
                currentDueCents = dueCents,
                currentDueEpochDay = if (dueCents == null) null else currentDueEpochDay,
                updatedAt = now
            )
        )
        if (dueCents != null && currentDueEpochDay != null) {
            val clean = opening != null && opening.paidCents == 0L && openingState != null &&
                openingState.activeAllocationCents == 0L && openingState.activeRefundAdjustmentsCents == 0L
            val fullyPaid = opening != null && opening.paidCents > 0L && openingOutstanding == 0L
            when {
                opening == null -> {
                    openingBillId = db.creditBillDao().insert(
                        CreditBillEntity(
                            creditAccountId = productId, dueDate = currentDueEpochDay,
                            billAmountCents = dueCents, paidCents = 0, status = CreditBillStatus.OPEN.name,
                            note = "$M6_OPENING_DUE_PREFIX 期初余额中本期应还",
                            createdAt = now, updatedAt = now
                        )
                    )
                }
                clean -> {
                    openingBillId = opening.id
                    db.creditBillDao().update(
                        opening.copy(
                            dueDate = currentDueEpochDay,
                            billAmountCents = dueCents,
                            status = CreditBillStatus.OPEN.name,
                            updatedAt = now
                        )
                    )
                }
                fullyPaid -> {
                    // 上一期期初应还已还清：保留历史账单，另建本期应还。
                    openingBillId = db.creditBillDao().insert(
                        CreditBillEntity(
                            creditAccountId = productId, dueDate = currentDueEpochDay,
                            billAmountCents = dueCents, paidCents = 0, status = CreditBillStatus.OPEN.name,
                            note = "$M6_OPENING_DUE_PREFIX 期初余额中本期应还",
                            createdAt = now, updatedAt = now
                        )
                    )
                }
                else -> throw IllegalArgumentException("本期应还账单已有部分还款或退款调整，不能直接改金额/日期；请先处理相关记录")
            }
        } else if (opening != null) {
            val clean = opening.paidCents == 0L && openingState != null &&
                openingState.activeAllocationCents == 0L && openingState.activeRefundAdjustmentsCents == 0L
            // 只有完全未动过的期初应还才随“清空本期应还”作废；已有还款/调整的保留原账。
            if (clean) {
                openingBillId = opening.id
                db.creditBillDao().update(
                    opening.copy(
                        status = CreditBillStatus.VOIDED.name, voidedAt = now,
                        voidReason = "清除期初本期应还", updatedAt = now
                    )
                )
            }
        }
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                entityId = productId,
                detail = "set monthly rule=${rule.key} statement=$statementDay repayment=$repaymentDay " +
                    "currentDue=$dueCents dueDate=$currentDueEpochDay openingBill=$openingBillId"
            )
        )
    }
    return openingBillId
}

/**
 * 单独修正一张已有账单（到期日/金额/备注）。用于“规则变更不覆盖历史、已有账单可单独修正”。
 * 只允许：未作废、未还款（paidCents=0 且无活动 BILL 分配）、无退款/纠错调整的账单；
 * 修正后该产品 Δ 不得为负（不允许把账做成“解释超过欠款”）。
 */
suspend fun MonertiaRepository.correctCreditBill(
    billId: Long,
    dueEpochDay: Long? = null,
    amountCents: Long? = null,
    note: String? = null,
    reason: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: CreditProductState? = null,
    reviewedItemsCents: Long? = null
): Long {
    require(dueEpochDay != null || amountCents != null || note != null) { "请填写要修正的账单内容" }
    if (dueEpochDay != null) require(dueEpochDay > 0L) { "到期日不正确" }
    if (amountCents != null) require(amountCents > 0L) { "账单金额必须大于 0" }
    db.withTransaction {
        val bill = db.creditBillDao().getById(billId) ?: error("账单不存在")
        require(bill.status != CreditBillStatus.VOIDED.name) { "已作废账单不能修正" }
        require(bill.paidCents == 0L) { "已有还款的账单不能直接修正；请先撤销还款或走退款/调整" }
        require(db.creditAllocationDao().getActive().none {
            it.kind == RepaymentAllocationKind.BILL.name && it.billId == billId
        }) { "账单存在活动还款分配，不能直接修正" }
        require(db.creditAdjustmentDao().getActive().none { it.billId == billId }) {
            "账单已有退款/纠错调整，不能直接修正"
        }
        val newAmount = amountCents ?: bill.billAmountCents
        val oldEffective = maxOf(0L, bill.billAmountCents)
        val newEffective = maxOf(0L, newAmount)
        val engine = creditEngineAt(now)
        val product = engine.products.firstOrNull { it.accountId == bill.creditAccountId } ?: error("信用产品不存在")
        require(reviewed == null || product == reviewed) { "账单或欠款已变化，请重新核对" }
        SafeMoneyMath.requireWithinCeiling(newAmount,"账单金额")
        if (reviewedItemsCents != null) {
            val currentBill = product.bills.single { it.bill.id == billId }
            val total = product.billDetailCents(currentBill)
            require(total == reviewedItemsCents && newAmount >= total) { "账单应还不能低于已关联明细，请重新核对" }
        }
        val deltaAfter = Math.addExact(product.deltaCents, oldEffective - newEffective)
        require(deltaAfter >= 0L) {
            "修正后的账单金额会让欠款解释超过当前欠款（待核差额 ${Money.format(deltaAfter)}）；" +
                "请核对金额，或先用期初本期应还/补录明细说明差额"
        }
        // 期初本期应还账单的 note 里带 `M6_OPENING_DUE` 标记：单独修正备注时保留标记，
        // 否则后续 monthlyCreditOverview/期初冲减/撤销导入会认不出这是期初应还账单。
        val trimmedNote = note?.trim()?.takeIf { it.isNotEmpty() }
        val mergedNote = if (bill.note.startsWith(M6_OPENING_DUE_PREFIX)) {
            if (trimmedNote == null) bill.note else "$M6_OPENING_DUE_PREFIX $trimmedNote"
        } else {
            trimmedNote ?: bill.note
        }
        db.creditBillDao().update(
            bill.copy(
                dueDate = dueEpochDay ?: bill.dueDate,
                billAmountCents = newAmount,
                note = mergedNote,
                updatedAt = now
            )
        )
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_bill",
                entityId = billId,
                detail = "correct bill before(amount=${bill.billAmountCents},due=${bill.dueDate}) " +
                    "after(amount=$newAmount,due=${dueEpochDay ?: bill.dueDate}) reason=$reason"
            )
        )
    }
    refreshWithReason("修正账单", now)
    return billId
}

/** 读取普通月付的真实预测/本期应还/下一到期日（只读，不写库）。 */
suspend fun MonertiaRepository.monthlyCreditOverview(
    productId: Long,
    now: Long = System.currentTimeMillis()
): MonthlyCreditOverview? {
    val engine = CreditEngine.evaluate(loadCreditInputs(now))
    val product = engine.products.firstOrNull { it.accountId == productId } ?: return null
    val profile = product.profile ?: db.creditProfileDao().getByAccount(productId)?.toDomain()
    val rule = profileRule(profile)
    val today = m6NowDay(zone, now)
    val activeBills = product.bills.filter {
        it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0L
    }.sortedBy { it.bill.dueDate }
    // 最新一张未作废的期初应还账单（即使已还清，也能告诉调用方“本期已还 0”）。
    val openingState = product.bills
        .filter { it.bill.note.startsWith(M6_OPENING_DUE_PREFIX) && it.bill.status != CreditBillStatus.VOIDED }
        .maxByOrNull { it.bill.id }
    val openingOutstanding = openingState?.outstandingCents ?: 0L
    val predicted = m6Predicted(product, rule, profile?.statementDay, profile?.repaymentDay, zone)
    val nextBill = activeBills.firstOrNull()
    val nextPeriod = product.periods.filter {
        !it.includedInBill && it.outstandingCents > 0L && !it.needsReview
    }.minByOrNull { it.period.dueDate }

    val currentDueCents: Long
    val currentDueDay: Long?
    val currentDueBillId: Long?
    when {
        openingState != null -> {
            currentDueCents = openingState.outstandingCents
            currentDueDay = openingState.bill.dueDate
            currentDueBillId = openingState.bill.id
        }
        nextBill != null -> {
            currentDueCents = nextBill.outstandingCents
            currentDueDay = nextBill.bill.dueDate
            currentDueBillId = nextBill.bill.id
        }
        else -> {
            currentDueCents = (profile?.currentDueCents ?: 0L).coerceAtLeast(0L)
            currentDueDay = profile?.currentDueEpochDay
            currentDueBillId = null
        }
    }

    // 下一到期日：把账单/期次/预计未出账按到期日合并；同一到期日金额相加。
    val dueMap = sortedMapOf<Long, Long>()
    for (b in activeBills) dueMap[b.bill.dueDate] = SafeMoneyMath.addExact(dueMap[b.bill.dueDate] ?: 0L, b.outstandingCents)
    for (p in product.periods) {
        if (p.includedInBill || p.outstandingCents <= 0L || p.needsReview) continue
        dueMap[p.period.dueDate] = SafeMoneyMath.addExact(dueMap[p.period.dueDate] ?: 0L, p.outstandingCents)
    }
    for (item in predicted) dueMap[item.dueEpochDay] = SafeMoneyMath.addExact(dueMap[item.dueEpochDay] ?: 0L, item.amountCents)
    val fallbackDue = if (rule != CreditRepaymentRule.UNSET && product.debtCents > 0L) {
        MonthlyCreditSchedule.dueDateFor(rule, profile?.statementDay, profile?.repaymentDay, today)
    } else null
    val nextDueDay = dueMap.keys.minOrNull() ?: fallbackDue
    val nextDueCents = nextDueDay?.let { dueMap[it] } ?: 0L
    val expected = if (currentDueCents > 0L && currentDueDay != null) currentDueDay
    else nextDueDay ?: fallbackDue
    return MonthlyCreditOverview(
        productId = productId,
        name = product.name,
        rule = rule,
        statementDay = profile?.statementDay,
        repaymentDay = profile?.repaymentDay,
        debtCents = product.debtCents,
        unbilledCents = product.unbilledCents,
        obligationCents = product.obligationCents,
        currentDueCents = currentDueCents,
        currentDueEpochDay = currentDueDay,
        expectedDueEpochDay = expected,
        predicted = predicted,
        nextDueEpochDay = nextDueDay,
        nextDueCents = nextDueCents,
        deltaCents = product.deltaCents,
        dataComplete = product.dataComplete,
        note = MonthlyCreditSchedule.describeRule(rule, profile?.statementDay, profile?.repaymentDay, today),
        openingBillId = openingState?.bill?.id,
        openingDueCents = openingOutstanding,
        currentDueBillId = currentDueBillId
    )
}

// ------------------------------------------------------------------ M6 内部：期初/聚合/月度快照

internal suspend fun MonertiaRepository.m6AggregatePlans(productId: Long): List<CreditInstallmentPlanEntity> =
    db.creditPlanDao().getByAccount(productId).filter {
        it.status == InstallmentPlanStatus.ACTIVE.name && m6IsAggregatePlan(it.note)
    }

internal suspend fun MonertiaRepository.m6OpeningOutstanding(productId: Long): Long {
    val bill = m6OpeningBillOf(db.creditBillDao().getByAccount(productId)) ?: return 0L
    val adj = activeBillAdjustment(bill.id)
    return maxOf(0L, bill.billAmountCents - adj - bill.paidCents)
}

internal suspend fun MonertiaRepository.m6AggregateOutstanding(productId: Long): Long {
    var total = 0L
    for (plan in m6AggregatePlans(productId)) {
        val periods = db.creditPeriodDao().getByPlan(plan.id)
            .filter { it.status != InstallmentPeriodStatus.VOIDED.name && it.includedInBillId == null }
        total = SafeMoneyMath.addExact(total, periods.sumExactOf { p ->
            val effective = maxOf(0L, p.totalDueCents - activePeriodAdjustment(p.id))
            maxOf(0L, effective - p.paidCents)
        })
    }
    return total
}

/**
 * 从期初应还账单中冲减指定金额（只减未还部分，不破坏已还/调整）。
 * 返回实际冲减额；若账单被减到 0 则作废（无还款/调整时）。
 */
internal suspend fun MonertiaRepository.m6ReduceOpeningBillBy(productId: Long, take: Long, now: Long): Long {
    if (take <= 0L) return 0L
    val bill = m6OpeningBillOf(db.creditBillDao().getByAccount(productId)) ?: return 0L
    val adj = activeBillAdjustment(bill.id)
    val outstanding = maxOf(0L, bill.billAmountCents - adj - bill.paidCents)
    val actual = minOf(take, outstanding)
    if (actual <= 0L) return 0L
    val newAmount = bill.billAmountCents - actual
    val newEffective = maxOf(0L, newAmount - adj)
    val voided = newAmount <= 0L && bill.paidCents == 0L && adj == 0L
    // 若只剩已还/调整部分，保留账单并让 reconcileObligations 重算为 PAID；否则保持原状态由 reconcile 重算。
    val status = if (voided) CreditBillStatus.VOIDED.name else bill.status
    db.creditBillDao().update(
        bill.copy(
            billAmountCents = newAmount,
            status = status,
            voidedAt = if (voided) now else bill.voidedAt,
            voidReason = if (voided) "期初本期应还已拆分为明细/排期" else bill.voidReason,
            updatedAt = now
        )
    )
    if (!voided && newEffective <= 0L && bill.paidCents == 0L) {
        // 只剩退款调整、无实际应还：直接作废，避免留下 0 元账单占用展示。
        db.creditBillDao().update(
            bill.copy(
                billAmountCents = newAmount, status = CreditBillStatus.VOIDED.name,
                voidedAt = now, voidReason = "期初本期应还已拆分为明细/排期", updatedAt = now
            )
        )
    }
    return actual
}

/** 撤销导入排期时恢复被冲减的期初应还。 */
internal suspend fun MonertiaRepository.m6RestoreOpeningBill(
    productId: Long,
    cents: Long,
    billId: Long?,
    dueEpochDay: Long?,
    now: Long
) {
    if (cents <= 0L) return
    val bills = db.creditBillDao().getByAccount(productId)
    val byId = billId?.let { id -> bills.firstOrNull { it.id == id } }
    val opening = if (byId != null && byId.status != CreditBillStatus.VOIDED.name) byId else m6OpeningBillOf(bills)
    if (opening != null) {
        db.creditBillDao().update(opening.copy(billAmountCents = SafeMoneyMath.addExact(opening.billAmountCents, cents), updatedAt = now))
    } else if (dueEpochDay != null && dueEpochDay > 0L) {
        db.creditBillDao().insert(
            CreditBillEntity(
                creditAccountId = productId, dueDate = dueEpochDay, billAmountCents = cents,
                paidCents = 0, status = CreditBillStatus.OPEN.name,
                note = "$M6_OPENING_DUE_PREFIX 期初余额中本期应还", createdAt = now, updatedAt = now
            )
        )
    }
}

/**
 * 从已导入的聚合排期（M6_AGGREGATE）中冲减 amount（从最后一期往前减；全额冲完则作废该计划）。
 * 返回实际冲减额。调用方需先确认容量（[m6AggregateOutstanding]）。
 */
internal suspend fun MonertiaRepository.m6AbsorbAggregate(productId: Long, amount: Long, now: Long): Long {
    if (amount <= 0L) return 0L
    var remaining = amount
    var absorbed = 0L
    for (plan in m6AggregatePlans(productId).sortedByDescending { it.id }) {
        if (remaining <= 0L) break
        val periods = db.creditPeriodDao().getByPlan(plan.id)
            .filter { it.status != InstallmentPeriodStatus.VOIDED.name && it.includedInBillId == null }
            .sortedByDescending { it.periodIndex }
        var planTake = 0L
        for (p in periods) {
            if (remaining <= 0L) break
            val adj = activePeriodAdjustment(p.id)
            val effective = maxOf(0L, p.totalDueCents - adj)
            val outstanding = maxOf(0L, effective - p.paidCents)
            if (outstanding <= 0L) continue
            val take = minOf(remaining, outstanding)
            val newTotalDue = p.totalDueCents - take
            val newEffective = maxOf(0L, newTotalDue - adj)
            val voidPeriod = newEffective <= 0L && p.paidCents == 0L
            db.creditPeriodDao().update(
                p.copy(
                    totalDueCents = newTotalDue,
                    status = if (voidPeriod) InstallmentPeriodStatus.VOIDED.name else p.status,
                    voidedAt = if (voidPeriod) now else p.voidedAt,
                    updatedAt = now
                )
            )
            remaining -= take
            absorbed += take
            planTake += take
        }
        if (planTake > 0L) {
            val all = db.creditPeriodDao().getByPlan(plan.id)
            val newTotal = all.sumExactOf { it.totalDueCents }
            if (newTotal <= 0L) {
                for (p in all) {
                    if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                        db.creditPeriodDao().update(
                            p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                        )
                    }
                }
                // 保留“已吸收为空”的聚合计划壳（ACTIVE、0 元），不直接作废：
                // 这样“重复导入”仍可由 app_meta hash 判重，且“撤销一次导入”仍可撤销该壳并恢复期初应还；
                // 补录明细本身继续解释欠款。
                db.creditPlanDao().update(
                    plan.copy(
                        principalCents = 0L, totalDueCents = 0L,
                        note = m6AppendNote(plan.note, "M6_ABSORBED_BY_BACKFILL=1"),
                        updatedAt = now
                    )
                )
            } else {
                db.creditPlanDao().update(
                    plan.copy(principalCents = newTotal, totalDueCents = newTotal, updatedAt = now)
                )
            }
        }
    }
    return absorbed
}

/**
 * 为“只拆明细”的新 legacy 计划寻找可吸收的解释来源，顺序固定：
 * 1) 未解释欠款（Δ>0，即账户欠款尚未被账单/计划/未出账消费解释的部分）；
 * 2) 已导入的聚合排期（补录明细替代截图月度排期）；
 * 3) 期初本期应还（仅当上面两项都不够、新明细确实是在拆分期初应还时才冲减，避免误清本期应还）。
 *
 * 超过三项合计会抛 IllegalArgumentException（避免重复计入造成负 Δ）。
 */
internal data class M6AbsorbResult(
    val unknownCents: Long,
    val aggregateCents: Long,
    val openingCents: Long
) {
    val totalCents: Long get() = SafeMoneyMath.addExact(
        SafeMoneyMath.addExact(unknownCents, aggregateCents), openingCents
    )
}

internal suspend fun MonertiaRepository.m6AbsorbForNewLegacyPlan(
    productId: Long,
    amountCents: Long,
    deltaBeforeForUnknown: Long,
    label: String,
    now: Long
): M6AbsorbResult {
    val unexplained = maxOf(0L, deltaBeforeForUnknown)
    val unknown = minOf(amountCents, unexplained)
    var rem = amountCents - unknown
    val aggOut = m6AggregateOutstanding(productId)
    val aggCap = minOf(rem, aggOut)
    rem -= aggCap
    val openOut = m6OpeningOutstanding(productId)
    val openCap = minOf(rem, openOut)
    rem -= openCap
    if (rem > 0L) {
        throw IllegalArgumentException(
            "$label ${Money.format(amountCents)} 超过可拆分的欠款解释：未解释欠款 ${Money.format(unexplained)} + " +
                "已导入排期 ${Money.format(aggOut)} + 期初本期应还 ${Money.format(openOut)}；" +
                "还差 ${Money.format(rem)} 无法只拆明细，请先核对总额，避免重复计入"
        )
    }
    val actualAgg = if (aggCap > 0L) m6AbsorbAggregate(productId, aggCap, now) else 0L
    val actualOpen = if (openCap > 0L) m6ReduceOpeningBillBy(productId, openCap, now) else 0L
    check(actualAgg == aggCap) {
        "已导入排期冲减金额不一致：计划 ${Money.format(aggCap)} / 实际 ${Money.format(actualAgg)}"
    }
    check(actualOpen == openCap) {
        "期初本期应还冲减金额不一致：计划 ${Money.format(openCap)} / 实际 ${Money.format(actualOpen)}"
    }
    return M6AbsorbResult(unknown, actualAgg, actualOpen)
}

internal fun m6Predicted(
    product: CreditProductState,
    rule: CreditRepaymentRule,
    statementDay: Int?,
    repaymentDay: Int?,
    zone: java.time.ZoneId
): List<MonthlyScheduleItem> {
    val raw = MonthlyCreditSchedule.groupUnbilled(
        rule = rule,
        statementDay = statementDay,
        repaymentDay = repaymentDay,
        items = product.unbilled.filter { it.remainingCents > 0L }.map {
            Triple(it.tx.id, TimeX.epochDay(it.tx.occurredAt, zone), it.remainingCents)
        }
    )
    // M6.1：未分配还款/退款信用 A 先覆盖已确认义务（qRaw），超出部分（excessA）会归集到接下来到期的
    // 预计账单上；因此“预计应还”只展示尚未被还款覆盖的部分（从最早到期项起递减），已还不重复显示。
    val excessA = maxOf(0L, product.unallocatedCents - product.qRawCents)
    if (excessA <= 0L || raw.isEmpty()) return raw
    var remaining = excessA
    val out = mutableListOf<MonthlyScheduleItem>()
    for (item in raw.sortedBy { it.dueEpochDay }) {
        if (remaining <= 0L) {
            out.add(item); continue
        }
        val take = minOf(remaining, item.amountCents)
        remaining -= take
        val left = item.amountCents - take
        if (left > 0L) out.add(item.copy(amountCents = left))
    }
    return out
}

/** 已确认的月度应还（账单 + 未并入账单的期次，排除历史待核），按到期月合并。 */
internal fun m6MonthlyRows(product: CreditProductState): List<MonthlyScheduleItem> {
    val rows = mutableListOf<Pair<Long, Long>>()
    for (b in product.bills) {
        if (b.bill.status == CreditBillStatus.VOIDED || b.outstandingCents <= 0L) continue
        rows += b.bill.dueDate to b.outstandingCents
    }
    for (p in product.periods) {
        if (p.includedInBill || p.outstandingCents <= 0L || p.needsReview) continue
        rows += p.period.dueDate to p.outstandingCents
    }
    return rows.groupBy { it.first }.toSortedMap().map { (due, list) ->
        MonthlyScheduleItem(
            periodKey = MonthlyCreditSchedule.periodKey(due), dueEpochDay = due,
            amountCents = list.sumExactOf { it.second }
        )
    }
}

internal data class M6MonthlySnapshot(
    val product: CreditProductState?,
    val cashCents: Long,
    val openingCents: Long,
    val aggregateCents: Long,
    val monthly: List<MonthlyScheduleItem>,
    val predicted: List<MonthlyScheduleItem>,
    val nextDueEpochDay: Long?,
    val nextDueCents: Long,
    val currentDueCents: Long,
    val deltaCents: Long,
    val calendarMonthDueCents: Long
)

internal suspend fun MonertiaRepository.m6Snapshot(productId: Long, now: Long): M6MonthlySnapshot {
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId }
    val profile = product?.profile
    val rule = profileRule(profile)
    val predicted = if (product == null) emptyList()
    else m6Predicted(product, rule, profile?.statementDay, profile?.repaymentDay, zone)
    val monthly = if (product == null) emptyList() else m6MonthlyRows(product)
    val next = monthly.firstOrNull() ?: predicted.firstOrNull()
    return M6MonthlySnapshot(
        product = product,
        cashCents = engine.totals.cashCents,
        openingCents = m6OpeningOutstanding(productId),
        aggregateCents = m6AggregateOutstanding(productId),
        monthly = monthly,
        predicted = predicted,
        nextDueEpochDay = next?.dueEpochDay,
        nextDueCents = next?.amountCents ?: 0L,
        currentDueCents = product?.qRawCents ?: 0L,
        calendarMonthDueCents = monthly.filter {
            it.periodKey == MonthlyCreditSchedule.periodKey(m6NowDay(zone, now))
        }.sumExactOf { it.amountCents },
        deltaCents = product?.deltaCents ?: 0L
    )
}

// ------------------------------------------------------------------ 历史分期补录 / 纠正

/**
 * 补录预览：只拆明细，不新增消费、不改现金/总欠款；展示吸收来源（未解释/已导入排期/期初应还）
 * 以及本月/下月应还变化。允许被拒绝（如超过可拆分欠款）并返回原因。
 */
suspend fun MonertiaRepository.previewLegacyPlanBackfill(
    creditAccountId: Long,
    title: String,
    totalPeriods: Int,
    remainingPeriods: Int,
    totalDueCents: Long,
    firstDueEpochDay: Long,
    amounts: List<Long>? = null,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null,
    correctingPlanId: Long? = null,
    simpleHistory: Boolean = false
): LegacyBackfillPreview {
    val before = m6Snapshot(creditAccountId, now)
    val beforeProduct = before.product
    fun blocked(message: String): LegacyBackfillPreview = LegacyBackfillPreview(
        allowed = false, blockers = listOf(message), totalDueCents = totalDueCents,
        debtBeforeCents = beforeProduct?.debtCents ?: 0L, debtAfterCents = beforeProduct?.debtCents ?: 0L,
        unbilledBeforeCents = beforeProduct?.unbilledCents ?: 0L,
        unbilledAfterCents = beforeProduct?.unbilledCents ?: 0L,
        obligationBeforeCents = beforeProduct?.obligationCents ?: 0L,
        obligationAfterCents = beforeProduct?.obligationCents ?: 0L,
        openingBeforeCents = before.openingCents, openingAfterCents = before.openingCents,
        aggregateBeforeCents = before.aggregateCents, aggregateAfterCents = before.aggregateCents,
        currentDueBeforeCents = before.currentDueCents, currentDueAfterCents = before.currentDueCents,
        nextDueBeforeEpochDay = before.nextDueEpochDay, nextDueAfterEpochDay = before.nextDueEpochDay,
        nextDueBeforeCents = before.nextDueCents, nextDueAfterCents = before.nextDueCents,
        monthlyBefore = before.monthly, monthlyAfter = before.monthly, predictedAfter = before.predicted,
        deltaBeforeCents = before.deltaCents, deltaAfterCents = before.deltaCents, message = message
    )
    if (beforeProduct == null) return blocked("信用账户不存在")
    try {
        db.withTransaction {
            checkInstallmentReview(reviewed, creditAccountId, now)
            require(before.product == creditEngineAt(now).products.singleOrNull { it.accountId == creditAccountId }) {
                "信用产品已变化，请重新预览"
            }
            val planId = when {
                correctingPlanId != null -> {
                    require(!simpleHistory && beforeProduct.plans.any { it.plan.id == correctingPlanId }) {
                        "分期与信用产品不匹配"
                    }
                    correctLegacyInTx(correctingPlanId, title, totalPeriods, remainingPeriods, totalDueCents,
                        firstDueEpochDay, amounts, "按已核对排期修正", now, reviewed)
                }
                simpleHistory -> {
                    require(totalPeriods == remainingPeriods && amounts == null) { "历史分期需按全部期次拆分" }
                    recordSimpleLegacyInTx(creditAccountId, totalDueCents, totalPeriods, firstDueEpochDay, title, now, reviewed)
                }
                else -> recordLegacyPlanDetailedInTx(
                    creditAccountId, title, totalPeriods, remainingPeriods, totalDueCents,
                    firstDueEpochDay, amounts, now
                )
            }
            val after = m6Snapshot(creditAccountId, now)
            val note = db.creditPlanDao().getById(planId)?.note.orEmpty()
            val absorbedUnknown = m6NoteValue(note, "absorbedUnknown")?.toLongOrNull() ?: 0L
            val absorbedAggregate = m6NoteValue(note, "absorbedAggregate")?.toLongOrNull() ?: 0L
            val absorbedOpening = m6NoteValue(note, "absorbedOpening")?.toLongOrNull() ?: 0L
            val afterProduct = after.product
            val preview = LegacyBackfillPreview(
                allowed = true,
                totalDueCents = totalDueCents,
                absorbedUnknownCents = absorbedUnknown,
                absorbedAggregateCents = absorbedAggregate,
                absorbedOpeningCents = absorbedOpening,
                debtBeforeCents = beforeProduct.debtCents,
                debtAfterCents = afterProduct?.debtCents ?: 0L,
                unbilledBeforeCents = beforeProduct.unbilledCents,
                unbilledAfterCents = afterProduct?.unbilledCents ?: 0L,
                obligationBeforeCents = beforeProduct.obligationCents,
                obligationAfterCents = afterProduct?.obligationCents ?: 0L,
                openingBeforeCents = before.openingCents, openingAfterCents = after.openingCents,
                aggregateBeforeCents = before.aggregateCents, aggregateAfterCents = after.aggregateCents,
                currentDueBeforeCents = before.currentDueCents, currentDueAfterCents = after.currentDueCents,
                nextDueBeforeEpochDay = before.nextDueEpochDay, nextDueAfterEpochDay = after.nextDueEpochDay,
                nextDueBeforeCents = before.nextDueCents, nextDueAfterCents = after.nextDueCents,
                monthlyBefore = before.monthly, monthlyAfter = after.monthly,
                predictedAfter = after.predicted,
                deltaBeforeCents = before.deltaCents, deltaAfterCents = after.deltaCents,
                message = "只拆分明细：欠款与现金不变；未解释 ${Money.format(absorbedUnknown)}、" +
                    "已导入排期 ${Money.format(absorbedAggregate)}、期初应还 ${Money.format(absorbedOpening)} 被本次补录替代"
            )
            throw M6PreviewRollback(preview)
        }
    } catch (e: M6PreviewRollback) {
        return e.payload as LegacyBackfillPreview
    } catch (e: IllegalArgumentException) {
        return blocked(e.message ?: "补录参数不正确")
    } catch (e: IllegalStateException) {
        return blocked(e.message ?: "补录无法完成")
    }
    @Suppress("UNREACHABLE_CODE")
    return blocked("补录无法完成")
}

/**
 * 补录中途加入/已有分期：只拆分明细，不新增消费、不改变现金/欠款总额。
 * totalPeriods 为原始总期数，remainingPeriods 为剩余期数；已过期数只记录在备注，不推定逾期。
 * 会按固定顺序吸收“未解释欠款 → 已导入聚合排期 → 期初本期应还”，超过可拆分范围会拒绝（避免重复计入）。
 */
suspend fun MonertiaRepository.recordLegacyPlanDetailed(
    creditAccountId: Long,
    title: String,
    totalPeriods: Int,
    remainingPeriods: Int,
    totalDueCents: Long,
    firstDueEpochDay: Long,
    amounts: List<Long>? = null,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
): Long {
    val planId = db.withTransaction {
        checkInstallmentReview(reviewed, creditAccountId, now)
        recordLegacyPlanDetailedInTx(
            creditAccountId, title, totalPeriods, remainingPeriods, totalDueCents,
            firstDueEpochDay, amounts, now
        )
    }
    refreshWithReason("补录已有分期", now)
    return planId
}

private suspend fun MonertiaRepository.recordLegacyPlanDetailedInTx(
    creditAccountId: Long,
    title: String,
    totalPeriods: Int,
    remainingPeriods: Int,
    totalDueCents: Long,
    firstDueEpochDay: Long,
    amounts: List<Long>?,
    now: Long
): Long {
    require(title.trim().isNotEmpty()) { "请填写商品/分期名称" }
    require(totalDueCents > 0L) { "剩余待还必须大于 0" }
    require(totalPeriods in 1..120) { "总期数需为 1–120" }
    require(remainingPeriods in 1..totalPeriods) { "剩余期数需在 1–总期数之间" }
    require(firstDueEpochDay > 0L) { "请选择下次还款日" }
    val split = amounts ?: MonthlyCreditSchedule.splitRemaining(totalDueCents, remainingPeriods)
    require(split.size == remainingPeriods) { "逐月金额数量需等于剩余期数" }
    require(split.all { it > 0L }) { "每期金额必须大于 0" }
    SafeMoneyMath.requireWithinCeiling(totalDueCents, "剩余待还")
    val sum = split.sumExactOf { it }
    require(sum == totalDueCents) {
        "逐月金额合计 ${Money.format(sum)} 与剩余待还 ${Money.format(totalDueCents)} 不一致"
    }
    val account = db.accountDao().getById(creditAccountId) ?: error("信用账户不存在")
    require(account.kind == AccountKind.CREDIT.name) { "只能补录到信用账户" }
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == creditAccountId } ?: error("信用产品不存在")
    val absorb = m6AbsorbForNewLegacyPlan(
        productId = creditAccountId, amountCents = totalDueCents,
        deltaBeforeForUnknown = product.deltaCents, label = "补录金额", now = now
    )
    val deltaAfter = SafeMoneyMath.subExact(
        SafeMoneyMath.addExact(product.deltaCents, absorb.totalCents), totalDueCents
    )
    check(deltaAfter >= minOf(product.deltaCents, 0L)) {
        "补录后待核差额异常（${Money.format(deltaAfter)}），已取消"
    }
    val dueDates = MonthlyCreditSchedule.monthlyDueDates(firstDueEpochDay, remainingPeriods)
    val past = totalPeriods - remainingPeriods
    val note = "$M6_BACKFILL_TAG:total=$totalPeriods;remain=$remainingPeriods;past=$past;" +
        "absorbedUnknown=${absorb.unknownCents};absorbedAggregate=${absorb.aggregateCents};" +
        "absorbedOpening=${absorb.openingCents}"
    val id = db.creditPlanDao().insert(
        CreditInstallmentPlanEntity(
            creditAccountId = creditAccountId, purchaseTxId = null, title = title.trim(),
            principalCents = totalDueCents, feeTotalCents = 0, prepaidAppliedCents = 0,
            totalDueCents = totalDueCents, totalPeriods = remainingPeriods,
            startEpochDay = dueDates.first(), legacy = true,
            status = InstallmentPlanStatus.ACTIVE.name,
            note = note,
            createdAt = now, updatedAt = now
        )
    )
    db.creditPeriodDao().insertAll(
        split.mapIndexed { index, amount ->
            CreditInstallmentPeriodEntity(
                planId = id, creditAccountId = creditAccountId, periodIndex = index + 1,
                dueDate = dueDates[index], totalDueCents = amount, paidCents = 0,
                status = InstallmentPeriodStatus.PENDING.name, createdAt = now, updatedAt = now
            )
        }
    )
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.CREATE.name, entityType = "credit_installment_plan",
            entityId = id,
            detail = "legacy plan backfill totalPeriods=$totalPeriods remaining=$remainingPeriods " +
                "totalDue=$totalDueCents (no new consumption) absorbedUnknown=${absorb.unknownCents} " +
                "absorbedAggregate=${absorb.aggregateCents} absorbedOpening=${absorb.openingCents}"
        )
    )
    return id
}

/** 逐月编辑分期金额（总额不变、只允许未发生还款/退款/并入账单的旧补录计划）。 */
suspend fun MonertiaRepository.updatePlanPeriodAmounts(
    planId: Long,
    amounts: List<Long>,
    reason: String,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
) {
    db.withTransaction {
        val plan = db.creditPlanDao().getById(planId) ?: error("分期计划不存在")
        checkInstallmentReview(reviewed, plan.creditAccountId, now)
        require(plan.status != InstallmentPlanStatus.VOIDED.name) { "已作废计划不能编辑" }
        require(plan.legacy) { "只有补录的历史分期可以逐月编辑；新购分期请走退款/提前还款" }
        val periods = db.creditPeriodDao().getByPlan(planId)
        require(periods.isNotEmpty()) { "计划没有可编辑期次" }
        require(amounts.size == periods.size) { "逐月金额数量需等于期数" }
        require(amounts.all { it > 0L }) { "每期金额必须大于 0" }
        require(amounts.sumExactOf { it } == plan.totalDueCents) {
            "逐月金额合计需保持 ${Money.format(plan.totalDueCents)} 不变"
        }
        require(periods.none { it.paidCents > 0L || it.includedInBillId != null }) {
            "已有还款或并入账单的期次不能直接编辑"
        }
        val activeAlloc = db.creditAllocationDao().getActive()
        require(activeAlloc.none { it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId } }) {
            "存在活动还款分配，不能编辑期次金额"
        }
        require(db.creditFeeLinkDao().getAll().none { it.planId == planId && it.status == CreditRecordStatus.ACTIVE.name }) {
            "存在手续费链接，不能逐月编辑"
        }
        require(db.creditAdjustmentDao().getActive().none { it.planId == planId || periods.any { p -> p.id == it.periodId } }) {
            "存在退款/纠错调整，不能逐月编辑"
        }
        val before = periods.map { it.totalDueCents }
        periods.forEachIndexed { index, period ->
            db.creditPeriodDao().update(period.copy(totalDueCents = amounts[index], updatedAt = now))
        }
        db.creditPlanDao().update(plan.copy(updatedAt = now))
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
                entityId = planId, detail = "edit period amounts before=$before after=$amounts reason=$reason"
            )
        )
    }
    refreshWithReason("修改逐月金额", now)
}

/**
 * 安全纠错旧补录分期（如 24 期误录为全部未还）：作废旧计划并生成剩余期数的新计划，
 * 保留旧记录；不新增消费、不改负债、不补造历史还款流水。返回新计划 id。
 *
 * 新计划同样会吸收“未解释欠款 → 已导入聚合排期 → 期初本期应还”；修正后 Δ 不得为负。
 */
suspend fun MonertiaRepository.correctLegacyPlan(
    planId: Long,
    title: String,
    totalPeriods: Int,
    remainingPeriods: Int,
    totalDueCents: Long,
    firstDueEpochDay: Long,
    amounts: List<Long>? = null,
    reason: String = "纠正旧分期排期",
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
): Long {
    val newId = db.withTransaction {
        correctLegacyInTx(planId, title, totalPeriods, remainingPeriods, totalDueCents, firstDueEpochDay,
            amounts, reason, now, reviewed)
    }
    refreshWithReason("纠正旧分期排期", now)
    return newId
}

private suspend fun MonertiaRepository.correctLegacyInTx(
    planId: Long, title: String, totalPeriods: Int, remainingPeriods: Int,
    totalDueCents: Long, firstDueEpochDay: Long, amounts: List<Long>?,
    reason: String, now: Long, reviewed: InstallmentReviewBasis?
): Long {
    require(totalPeriods in 1..120 && remainingPeriods in 1..totalPeriods) { "期数范围不正确" }
    require(totalDueCents > 0L) { "剩余待还必须大于 0" }
    require(firstDueEpochDay > 0L) { "请选择下次还款日" }
    val split = amounts ?: MonthlyCreditSchedule.splitRemaining(totalDueCents, remainingPeriods)
    SafeMoneyMath.requireWithinCeiling(totalDueCents, "剩余待还")
    require(split.size == remainingPeriods && split.all { it > 0L } && split.sumExactOf { it } == totalDueCents) {
        "逐月金额需覆盖全部剩余期数且合计等于 ${Money.format(totalDueCents)}"
    }
    val old = db.creditPlanDao().getById(planId) ?: error("原分期计划不存在")
    checkInstallmentReview(reviewed, old.creditAccountId, now)
    require(old.status != InstallmentPlanStatus.VOIDED.name) { "原计划已作废" }
    require(old.legacy) { "只有补录的旧分期可这样纠正" }
    require(!m6IsAggregatePlan(old.note)) { "导入的月度排期请用撤销/重新导入或逐月编辑，不走补录纠正" }
    require(old.purchaseTxId == null) { "原计划含主消费，不属于补录计划" }
    val oldPeriods = db.creditPeriodDao().getByPlan(planId)
    require(oldPeriods.none { it.paidCents > 0L || it.includedInBillId != null }) {
        "原计划已有还款或并入账单，不能直接纠正；请先处理相关记录"
    }
    require(db.creditAdjustmentDao().getActive().none { it.planId == planId || oldPeriods.any { p -> p.id == it.periodId } }) {
        "原计划存在退款/纠错调整，不能重复纠正"
    }
    require(db.creditFeeLinkDao().getAll().none { it.planId == planId && it.status == CreditRecordStatus.ACTIVE.name }) {
        "原计划存在手续费链接，不能直接纠正"
    }
    val allocs = db.creditAllocationDao().getActive()
    require(allocs.none { it.kind == RepaymentAllocationKind.PERIOD.name && oldPeriods.any { p -> p.id == it.periodId } }) {
        "原计划存在活动还款分配，不能直接纠正"
    }
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == old.creditAccountId } ?: error("信用产品不存在")
    val oldOutstanding = product.plans.firstOrNull { it.plan.id == planId }?.outstandingCents ?: 0L
    val deltaBefore = product.deltaCents
    // 先作废旧计划（其未还额回到“未解释欠款”），再为新计划吸收来源。
    oldPeriods.forEach { p ->
        db.creditPeriodDao().update(
            p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
        )
    }
    db.creditPlanDao().update(
        old.copy(
            status = InstallmentPlanStatus.VOIDED.name, voidedAt = now,
            voidReason = "$reason（由新计划替代）", updatedAt = now
        )
    )
    val deltaAfterVoid = SafeMoneyMath.addExact(deltaBefore, oldOutstanding)
    val absorb = m6AbsorbForNewLegacyPlan(
        productId = old.creditAccountId, amountCents = totalDueCents,
        deltaBeforeForUnknown = deltaAfterVoid, label = "修正金额", now = now
    )
    val deltaAfter = SafeMoneyMath.subExact(
        SafeMoneyMath.addExact(deltaAfterVoid, absorb.totalCents), totalDueCents
    )
    require(deltaAfter >= 0L) {
        "修正后欠款解释仍超过当前欠款（待核差额 ${Money.format(deltaAfter)}）；请先核对其他计划/账单"
    }
    val dueDates = MonthlyCreditSchedule.monthlyDueDates(firstDueEpochDay, remainingPeriods)
    val past = totalPeriods - remainingPeriods
    val id = db.creditPlanDao().insert(
        CreditInstallmentPlanEntity(
            creditAccountId = old.creditAccountId, purchaseTxId = null,
            title = title.trim().ifBlank { old.title.trim() },
            principalCents = totalDueCents, feeTotalCents = 0, prepaidAppliedCents = 0,
            totalDueCents = totalDueCents, totalPeriods = remainingPeriods,
            startEpochDay = dueDates.first(), legacy = true,
            status = InstallmentPlanStatus.ACTIVE.name,
            note = "$M6_BACKFILL_TAG:total=$totalPeriods;remain=$remainingPeriods;past=$past;" +
                "absorbedUnknown=${absorb.unknownCents};absorbedAggregate=${absorb.aggregateCents};" +
                "absorbedOpening=${absorb.openingCents};correctedFrom=$planId",
            createdAt = now, updatedAt = now
        )
    )
    db.creditPeriodDao().insertAll(
        split.mapIndexed { index, amount ->
            CreditInstallmentPeriodEntity(
                planId = id, creditAccountId = old.creditAccountId, periodIndex = index + 1,
                dueDate = dueDates[index], totalDueCents = amount, paidCents = 0,
                status = InstallmentPeriodStatus.PENDING.name, createdAt = now, updatedAt = now
            )
        }
    )
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
            entityId = id,
            detail = "correct legacy plan old=$planId new=$id remaining=$remainingPeriods/$totalPeriods " +
                "totalDue=$totalDueCents deltaBefore=$deltaBefore deltaAfter=$deltaAfter " +
                "absorbedUnknown=${absorb.unknownCents} absorbedAggregate=${absorb.aggregateCents} " +
                "absorbedOpening=${absorb.openingCents} reason=$reason"
        )
    )
    return id
}

/** 只读：按产品列出非作废计划的期数/已还进度/剩余待还/下一到期/历史待核（供“正在还的分期”与“已还进度”）。 */
suspend fun MonertiaRepository.installmentPlansOverview(
    productId: Long,
    now: Long = System.currentTimeMillis()
): List<InstallmentPlanOverview> {
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId } ?: return emptyList()
    return product.plans
        .filter { !it.voided && it.plan.status != InstallmentPlanStatus.VOIDED }
        // 已被补录明细吸收为 0 的导入排期壳不展示（保留在库中供重复导入判重/撤销恢复）。
        .filter { !(m6IsAggregatePlan(it.plan.note) && it.outstandingCents <= 0L && it.paidCents <= 0L) }
        .sortedBy { it.plan.id }
        .map { ps ->
            val plan = ps.plan
            val periodStates = ps.periods
            val periods = periodStates.map { p ->
                InstallmentPeriodOverview(
                    periodId = p.period.id, periodIndex = p.period.periodIndex,
                    dueEpochDay = p.period.dueDate, amountCents = p.effectiveDueCents,
                    paidCents = p.paidCents, outstandingCents = p.outstandingCents,
                    overdue = p.overdue, needsReview = p.needsReview,
                    includedInBill = p.includedInBill, status = p.period.status
                )
            }
            val reviewCount = periods.count { it.needsReview }
            val historical = MonthlyCreditSchedule.historicalPeriodsOf(plan.note) + reviewCount
            val remaining = periods.count { it.outstandingCents > 0L && !it.needsReview && !it.includedInBill }
            val next = periods.filter { it.outstandingCents > 0L && !it.needsReview && !it.includedInBill }
                .minByOrNull { it.dueEpochDay }
            InstallmentPlanOverview(
                planId = plan.id,
                productId = productId,
                title = plan.title,
                legacy = plan.legacy,
                active = plan.status == InstallmentPlanStatus.ACTIVE,
                status = plan.status,
                originalPeriods = MonthlyCreditSchedule.originalPeriodsOf(plan.note, plan.totalPeriods),
                remainingPeriods = remaining,
                historicalPeriods = historical,
                totalDueCents = plan.totalDueCents,
                paidCents = ps.paidCents,
                outstandingCents = ps.outstandingCents,
                nextDueEpochDay = next?.dueEpochDay,
                nextDueCents = next?.outstandingCents ?: 0L,
                needsReview = ps.needsReview,
                purchaseTxId = plan.purchaseTxId,
                periods = periods
            )
        }
}

/** “记重了，撤销整笔”：作废分期计划并同时撤销主消费交易（保留历史与修订）。新代码请优先用 [applyCreditCorrection]。 */
suspend fun MonertiaRepository.voidPlanAndReversePurchase(
    planId: Long,
    reason: String,
    now: Long = System.currentTimeMillis()
): Long? {
    val plan = db.creditPlanDao().getById(planId) ?: error("分期计划不存在")
    require(plan.status != InstallmentPlanStatus.VOIDED.name) { "计划已作废" }
    val result = applyCreditCorrection(
        action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
        planId = planId, reason = reason.ifBlank { "撤销重复分期" }, now = now
    )
    return result.reversedPurchaseTxId
}

// ------------------------------------------------------------------ 月度排期导入

private fun scheduleHash(productId: Long, dueDay: Int, totalCents: Long, rows: List<ScheduleImportRow>): String {
    val payload = buildString {
        append(productId).append('|').append(dueDay).append('|').append(totalCents)
        rows.sortedBy { it.periodKey }.forEach { append('|').append(it.periodKey).append('=').append(it.amountCents) }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString("") { "%02x".format(it) }
}

internal fun m6MergeScheduleRows(rows: List<ScheduleImportRow>): List<ScheduleImportRow> {
    val merged = rows.groupBy { it.periodKey.trim() }
        .map { (key, list) -> ScheduleImportRow(key, list.sumExactOf { it.amountCents }) }
        .filter { it.amountCents > 0L }
        .sortedBy { it.periodKey }
    for (row in merged) {
        runCatching { YearMonth.parse(row.periodKey) }.getOrElse {
            throw IllegalArgumentException("月份格式应为 YYYY-MM，例如 2027-01")
        }
    }
    return merged
}

internal data class M6ScheduleValidated(
    val title: String,
    val dueDay: Int,
    val merged: List<ScheduleImportRow>,
    val scheduleSum: Long,
    val unsplit: Long,
    val hash: String
)

internal fun m6ValidateSchedule(
    productId: Long, totalCents: Long, rows: List<ScheduleImportRow>, title: String, dueDay: Int
): M6ScheduleValidated {
    require(dueDay in 1..31) { "到期日需为 1–31 日" }
    val merged = m6MergeScheduleRows(rows)
    require(merged.isNotEmpty()) { "请至少填写一个有效月份与金额" }
    val scheduleSum = merged.sumExactOf { it.amountCents }
    require(totalCents >= scheduleSum) {
        "月份合计 ${Money.format(scheduleSum)} 超过总待还 ${Money.format(totalCents)}"
    }
    return M6ScheduleValidated(
        title = title.trim().ifBlank { "账单月度排期" }, dueDay = dueDay, merged = merged,
        scheduleSum = scheduleSum, unsplit = totalCents - scheduleSum,
        hash = scheduleHash(productId, dueDay, totalCents, merged)
    )
}

private suspend fun MonertiaRepository.importScheduleInTxLegacy(
    productId: Long, totalCents: Long, v: M6ScheduleValidated, now: Long
): ScheduleImportResult {
    val account = db.accountDao().getById(productId) ?: error("信用账户不存在")
    require(account.kind == AccountKind.CREDIT.name) { "只能导入到信用账户" }
    val metaKey = m6ScheduleMetaKey(productId, v.hash)
    // 撤销导入时会把 meta 置为 "0"；只有正数 planId 才算“仍已导入”。
    val metaPlanId = db.appMetaDao().get(metaKey)?.toLongOrNull()?.takeIf { it > 0L }
    val hashPlans = db.creditPlanDao().getByAccount(productId).filter { it.note.contains("$M6_SCHEDULE_HASH_TAG${v.hash}") }
    val activeHashPlan = hashPlans.firstOrNull { it.status == InstallmentPlanStatus.ACTIVE.name }
    if (metaPlanId != null || activeHashPlan != null) {
        val planId = metaPlanId ?: activeHashPlan?.id ?: hashPlans.firstOrNull()?.id
        return ScheduleImportResult(
            planId = planId, importedMonths = 0, scheduleCents = v.scheduleSum, unsplitCents = v.unsplit,
            duplicate = true, message = "相同月份与金额已导入，未重复添加"
        )
    }
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId } ?: error("信用产品不存在")
    // 旧聚合排期：先校验可替换（不能有已还/并入账单/活动分配），再整体作废后重建。
    val oldAggPlans = m6AggregatePlans(productId)
    for (plan in oldAggPlans) {
        val periods = db.creditPeriodDao().getByPlan(plan.id)
        val blockedByPaid = periods.any { it.paidCents > 0L || it.includedInBillId != null }
        val blockedByAlloc = db.creditAllocationDao().getActive().any {
            it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId }
        }
        if (blockedByPaid || blockedByAlloc) {
            val msg = "上次导入的排期已有还款或并入账单，不能替换；请先撤销还款或拆出账单"
            return ScheduleImportResult(
                planId = null, importedMonths = 0, scheduleCents = v.scheduleSum, unsplitCents = v.unsplit,
                duplicate = false, message = msg, conflict = true, conflictReason = msg
            )
        }
    }
    val oldAgg = m6AggregateOutstanding(productId)
    val openOut = m6OpeningOutstanding(productId)
    val deltaBefore = product.deltaCents
    val room = SafeMoneyMath.addExact(
        SafeMoneyMath.addExact(maxOf(0L, deltaBefore), oldAgg), openOut
    )
    if (v.scheduleSum > room) {
        val msg = "冲突：当前欠款已被其他账单/分期解释（未解释 ${Money.format(maxOf(0L, deltaBefore))}、" +
            "上次导入排期 ${Money.format(oldAgg)}、期初本期应还 ${Money.format(openOut)}），" +
            "无法再叠加 ${Money.format(v.scheduleSum)} 的月度排期；请先撤销或更正对应明细，或只导入缺失月份"
        return ScheduleImportResult(
            planId = null, importedMonths = 0, scheduleCents = v.scheduleSum, unsplitCents = v.unsplit,
            duplicate = false, message = msg, conflict = true, conflictReason = msg,
            absorbedOpeningCents = 0L
        )
    }
    val freeRoom = SafeMoneyMath.addExact(maxOf(0L, deltaBefore), oldAgg)
    val openCap = minOf(openOut, maxOf(0L, v.scheduleSum - freeRoom))
    // 记录被冲减的期初应还账单（供撤销导入时恢复）。
    val opening = m6OpeningBillOf(db.creditBillDao().getByAccount(productId))
    val openingBillId = opening?.id
    val openingDueDay = opening?.dueDate
    // 替换：作废旧聚合排期及其期次。
    for (plan in oldAggPlans) {
        val periods = db.creditPeriodDao().getByPlan(plan.id)
        periods.forEach { p ->
            if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                db.creditPeriodDao().update(
                    p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                )
            }
        }
        db.creditPlanDao().update(
            plan.copy(
                status = InstallmentPlanStatus.VOIDED.name, voidedAt = now,
                voidReason = "被新的月度排期导入替换", updatedAt = now
            )
        )
    }
    val actualOpen = if (openCap > 0L) m6ReduceOpeningBillBy(productId, openCap, now) else 0L
    check(actualOpen == openCap) {
        "期初本期应还冲减金额不一致：计划 ${Money.format(openCap)} / 实际 ${Money.format(actualOpen)}"
    }
    val dueDates = v.merged.map { row ->
        val ym = YearMonth.parse(row.periodKey)
        MonthlyCreditSchedule.clampDay(ym.year, ym.monthValue, v.dueDay).toEpochDay()
    }
    val planNote = "$M6_BACKFILL_TAG:total=${v.merged.size};remain=${v.merged.size};$M6_AGGREGATE_TAG;" +
        "$M6_SCHEDULE_HASH_TAG${v.hash};dueDay=${v.dueDay};absorbedOpening=$actualOpen;" +
        "openingBillId=${openingBillId ?: 0L};openingDueDay=${openingDueDay ?: 0L}"
    val planId = db.creditPlanDao().insert(
        CreditInstallmentPlanEntity(
            creditAccountId = productId, purchaseTxId = null, title = v.title,
            principalCents = v.scheduleSum, feeTotalCents = 0, prepaidAppliedCents = 0,
            totalDueCents = v.scheduleSum, totalPeriods = v.merged.size,
            startEpochDay = dueDates.first(), legacy = true,
            status = InstallmentPlanStatus.ACTIVE.name, note = planNote,
            createdAt = now, updatedAt = now
        )
    )
    db.creditPeriodDao().insertAll(
        v.merged.mapIndexed { index, row ->
            CreditInstallmentPeriodEntity(
                planId = planId, creditAccountId = productId, periodIndex = index + 1,
                dueDate = dueDates[index], totalDueCents = row.amountCents, paidCents = 0,
                status = InstallmentPeriodStatus.PENDING.name, createdAt = now, updatedAt = now
            )
        }
    )
    db.appMetaDao().upsert(AppMetaEntity(metaKey, planId.toString()))
    reconcileObligations(now)
    val deltaAfter = SafeMoneyMath.subExact(
        SafeMoneyMath.addExact(SafeMoneyMath.addExact(deltaBefore, oldAgg), actualOpen), v.scheduleSum
    )
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.CREATE.name, entityType = "credit_installment_plan",
            entityId = planId,
            detail = "schedule import months=${v.merged.size} schedule=${v.scheduleSum} total=$totalCents " +
                "unsplit=${v.unsplit} hash=${v.hash} replaced=${oldAggPlans.lastOrNull()?.id} " +
                "absorbedOpening=$actualOpen deltaBefore=$deltaBefore deltaAfter=$deltaAfter"
        )
    )
    return ScheduleImportResult(
        planId = planId, importedMonths = v.merged.size, scheduleCents = v.scheduleSum,
        unsplitCents = v.unsplit, duplicate = false,
        message = "已按 ${v.merged.size} 个非零月份合并导入" +
            (if (oldAggPlans.isNotEmpty()) "（替换上次导入排期）" else "") +
            (if (actualOpen > 0L) "，冲减期初应还 ${Money.format(actualOpen)}" else ""),
        replacedPlanId = oldAggPlans.lastOrNull()?.id,
        absorbedOpeningCents = actualOpen
    )
}

/**
 * 导入预览：与真实导入共用同一事务逻辑（执行后回滚，不留下任何账单/审计/快照/文件副作用），
 * 展示重复/冲突/替换/冲减期初应还与本月/下月应还变化。
 */
private suspend fun MonertiaRepository.previewScheduleImportLegacy(
    productId: Long,
    totalCents: Long,
    rows: List<ScheduleImportRow>,
    title: String = "账单月度排期",
    dueDay: Int = 22,
    now: Long = System.currentTimeMillis()
): ScheduleImportPreview {
    val before = m6Snapshot(productId, now)
    val beforeProduct = before.product
    fun blocked(message: String, conflict: Boolean = false): ScheduleImportPreview = ScheduleImportPreview(
        allowed = false, conflict = conflict, blockers = if (conflict) emptyList() else listOf(message),
        conflictReason = if (conflict) message else null,
        debtBeforeCents = beforeProduct?.debtCents ?: 0L, debtAfterCents = beforeProduct?.debtCents ?: 0L,
        obligationBeforeCents = beforeProduct?.obligationCents ?: 0L,
        obligationAfterCents = beforeProduct?.obligationCents ?: 0L,
        openingBeforeCents = before.openingCents, openingAfterCents = before.openingCents,
        aggregateBeforeCents = before.aggregateCents, aggregateAfterCents = before.aggregateCents,
        currentDueBeforeCents = before.currentDueCents, currentDueAfterCents = before.currentDueCents,
        nextDueBeforeEpochDay = before.nextDueEpochDay, nextDueAfterEpochDay = before.nextDueEpochDay,
        nextDueBeforeCents = before.nextDueCents, nextDueAfterCents = before.nextDueCents,
        monthlyBefore = before.monthly, monthlyAfter = before.monthly, predictedAfter = before.predicted,
        deltaBeforeCents = before.deltaCents, deltaAfterCents = before.deltaCents, message = message
    )
    if (beforeProduct == null) return blocked("信用账户不存在")
    val validated = try {
        m6ValidateSchedule(productId, totalCents, rows, title, dueDay)
    } catch (e: IllegalArgumentException) {
        return blocked(e.message ?: "导入参数不正确")
    }
    val beforeResult = ScheduleImportPreview(
        allowed = true, importMonths = validated.merged.size, scheduleCents = validated.scheduleSum,
        unsplitCents = validated.unsplit,
        debtBeforeCents = beforeProduct.debtCents,
        obligationBeforeCents = beforeProduct.obligationCents,
        openingBeforeCents = before.openingCents, aggregateBeforeCents = before.aggregateCents,
        currentDueBeforeCents = before.currentDueCents,
        nextDueBeforeEpochDay = before.nextDueEpochDay, nextDueBeforeCents = before.nextDueCents,
        monthlyBefore = before.monthly, deltaBeforeCents = before.deltaCents
    )
    return try {
        db.withTransaction {
            val result = importScheduleInTxLegacy(productId, totalCents, validated, now)
            val after = m6Snapshot(productId, now)
            val afterProduct = after.product
            val preview = beforeResult.copy(
                allowed = !result.conflict,
                duplicate = result.duplicate,
                conflict = result.conflict,
                conflictReason = result.conflictReason,
                blockers = if (result.conflict) emptyList() else if (result.duplicate) listOf(result.message) else emptyList(),
                existingPlanId = if (result.duplicate) result.planId else null,
                replacedPlanId = result.replacedPlanId,
                importMonths = if (result.duplicate || result.conflict) 0 else validated.merged.size,
                absorbedOpeningCents = result.absorbedOpeningCents,
                debtAfterCents = afterProduct?.debtCents ?: 0L,
                obligationAfterCents = afterProduct?.obligationCents ?: 0L,
                openingAfterCents = after.openingCents,
                aggregateAfterCents = after.aggregateCents,
                currentDueAfterCents = after.currentDueCents,
                nextDueAfterEpochDay = after.nextDueEpochDay,
                nextDueAfterCents = after.nextDueCents,
                monthlyAfter = after.monthly,
                predictedAfter = after.predicted,
                deltaAfterCents = after.deltaCents,
                message = result.message
            )
            throw M6PreviewRollback(preview)
        }
        @Suppress("UNREACHABLE_CODE")
        blocked("导入无法完成")
    } catch (e: M6PreviewRollback) {
        e.payload as ScheduleImportPreview
    } catch (e: IllegalArgumentException) {
        blocked(e.message ?: "导入参数不正确")
    } catch (e: IllegalStateException) {
        blocked(e.message ?: "导入无法完成")
    }
}

/**
 * M6.1 导入预览：逐月匹配现有账单/分期（MATCHED / DIFF / NEW），支持 `diffActions` 选择
 * CORRECT（原地校正）或 KEEP（保留现有）；与真实导入共用同一事务逻辑并回滚，无任何副作用。
 */
suspend fun MonertiaRepository.previewCreditScheduleImport(
    productId: Long,
    totalCents: Long,
    rows: List<ScheduleImportRow>,
    title: String = "账单月度排期",
    dueDay: Int = 22,
    diffActions: Map<String, ScanDiffAction> = emptyMap(),
    now: Long = System.currentTimeMillis()
): ScheduleImportPreview = previewScheduleImportV2(productId, totalCents, rows, title, dueDay, diffActions, now)

/**
 * 导入/手填的账单月度排期（按年月合并去重）。只建立补录计划解释已知欠款，不新增消费；
 * 若月份合计小于总待还，差额保留为未拆余额（不编造缺失月份）。重复导入幂等返回 duplicate=true。
 *
 * 规则（M6.1）：
 * - 逐月匹配现有非导入账单/分期：一致 → MATCHED（零写）；有义务但金额或到期日不同 → DIFF，
 *   按 `diffActions` 缺省 KEEP（不写），选 CORRECT 才原地校正已有来源（保留 planId/purchaseTxId/期次 id/还款历史）；
 * - 无现有义务 → NEW，仅 NEW 月新建聚合导入行并替换旧聚合排期；全部 MATCHED/KEEP → 零写入；
 * - 校正+新增合计超过可解释欠款（未解释+旧聚合+期初应还）或校正不可安全执行 → conflict=true 且不写库；
 * - 任何写入都记录批次元数据，可由 `undoImportedSchedule` 校验后整体回退。
 */
suspend fun MonertiaRepository.importCreditSchedule(
    productId: Long,
    totalCents: Long,
    rows: List<ScheduleImportRow>,
    title: String = "账单月度排期",
    dueDay: Int = 22,
    diffActions: Map<String, ScanDiffAction> = emptyMap(),
    now: Long = System.currentTimeMillis(),
    expected: ScheduleImportPreview? = null
): ScheduleImportResult {
    val validated = m6ValidateSchedule(productId, totalCents, rows, title, dueDay)
    val actions = diffActions.toMap()
    val result = db.withTransaction {
        if (expected != null) {
            val product = m6Snapshot(productId, now).product
            require(product != null && expected.allowed && !expected.blocked && !expected.noWrite &&
                !expected.conflict && !expected.duplicate && expected.basis == ScheduleImportBasis(
                    product, java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay(),
                    validated.hash, validated.title, actions
                )) { "月表或信用账户已变化，请重新核对" }
        }
        importScheduleV2InTx(productId, totalCents, validated, actions, now)
    }
    if (!result.duplicate && !result.conflict && !result.noWrite) {
        refreshWithReason("导入月度排期", now)
    }
    return result
}

/** 撤销一次截图/手填排期导入（作废导入的补录计划，恢复被冲减的期初应还，保留审计，不删除历史）。 */
suspend fun MonertiaRepository.undoImportedSchedule(
    planId: Long? = null,
    now: Long = System.currentTimeMillis(),
    productId: Long? = null
): ScheduleUndoResult = undoScheduleImportV2(planId, now, productId)

/** 旧格式（无批次元数据）撤销实现：仅作废导入计划/期次并按备注恢复期初。 */
private suspend fun MonertiaRepository.undoImportedSchedulePlanLegacy(
    planId: Long,
    now: Long
) {
    db.withTransaction {
        val plan = db.creditPlanDao().getById(planId) ?: error("导入的分期计划不存在")
        require(plan.note.contains(M6_SCHEDULE_HASH_TAG)) { "只有排期导入计划支持此撤销" }
        require(plan.status != InstallmentPlanStatus.VOIDED.name) {
            "该排期已作废或已被后续补录明细替换，不能单独撤销；请先撤销对应补录"
        }
        val periods = db.creditPeriodDao().getByPlan(planId)
        require(periods.none { it.paidCents > 0L }) { "排期已有还款，不能撤销；请先撤销还款" }
        require(periods.none { it.includedInBillId != null }) { "排期已并入账单，请先拆出/作废账单" }
        require(db.creditAllocationDao().getActive().none {
            it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId }
        }) { "排期存在活动还款分配，不能撤销" }
        require(db.creditFeeLinkDao().getAll().none {
            it.planId == planId && it.status == CreditRecordStatus.ACTIVE.name
        }) { "排期存在手续费链接，不能撤销" }
        require(db.creditAdjustmentDao().getActive().none {
            it.planId == planId || periods.any { p -> p.id == it.periodId }
        }) { "排期存在退款/纠错调整，不能撤销" }
        val note = m6NoteMap(plan.note)
        val hash = note["M6_SCHEDULE_HASH"]
        val absorbedOpening = note["absorbedOpening"]?.toLongOrNull() ?: 0L
        val openingBillId = note["openingBillId"]?.toLongOrNull()?.takeIf { it > 0L }
        val openingDueDay = note["openingDueDay"]?.toLongOrNull()?.takeIf { it > 0L }
        // 撤销导入恢复期初应还的金额：不能超过“当前仍由本聚合排期解释的未还额”。
        // 若聚合排期已被补录明细吸收了一部分（含被吸收为 0 元壳），被吸收部分已由明细解释，
        // 恢复金额 = min(导入时冲减的期初额, 当前聚合剩余未还额)，保证撤销后 Δ 仍为 0 / 不产生重复计入。
        val currentAggregateOutstanding = periods.sumExactOf { p ->
            if (p.status == InstallmentPeriodStatus.VOIDED.name) 0L
            else {
                val adj = activePeriodAdjustment(p.id)
                maxOf(0L, maxOf(0L, p.totalDueCents - adj) - p.paidCents)
            }
        }
        val restoreOpening = minOf(absorbedOpening, currentAggregateOutstanding)
        periods.forEach { p ->
            if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                db.creditPeriodDao().update(
                    p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                )
            }
        }
        db.creditPlanDao().update(
            plan.copy(
                status = InstallmentPlanStatus.VOIDED.name, voidedAt = now,
                voidReason = "撤销排期导入", updatedAt = now
            )
        )
        m6RestoreOpeningBill(plan.creditAccountId, restoreOpening, openingBillId, openingDueDay, now)
        if (hash != null) {
            db.appMetaDao().upsert(AppMetaEntity(m6ScheduleMetaKey(plan.creditAccountId, hash), "0"))
        }
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
                entityId = planId,
                detail = "UNDO imported schedule plan=$planId restoreOpening=$restoreOpening " +
                    "(absorbedOpening=$absorbedOpening aggregateOutstanding=$currentAggregateOutstanding) hash=$hash"
            )
        )
    }
    refreshWithReason("撤销月度排期导入", now)
}

/** 解析备注中的原始总期数，用于展示“剩余 6 / 6 期”“剩余 21 / 24 期”。 */
fun originalPeriodsOf(note: String, fallback: Int): Int =
    MonthlyCreditSchedule.originalPeriodsOf(note, fallback)

fun remainingPeriodsOf(note: String, fallback: Int): Int =
    MonthlyCreditSchedule.remainingPeriodsOf(note, fallback)

/** Already linked expenses and periods must remain covered by a reviewed bill. */
internal fun CreditProductState.billDetailCents(b: CreditBillState): Long {
    require(b.bill.creditAccountId == accountId)
    val items = b.linkedItems.sumExactOf { it.amountCents }
    val parts = periods.filter { it.period.includedInBillId == b.bill.id &&
        it.period.status != InstallmentPeriodStatus.VOIDED }.sumExactOf { it.effectiveDueCents }
    return SafeMoneyMath.addExact(items,parts)
}
