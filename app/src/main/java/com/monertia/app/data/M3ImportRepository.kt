package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.BuildConfig
import com.monertia.app.data.db.*
import com.monertia.core.credit.CreditEngine
import com.monertia.core.importing.ParsedStatement
import com.monertia.core.importing.StatementChannel
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementRow
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.notification.TxSourceRole
import java.time.ZoneId

/**
 * M4 账单导入（微信/支付宝/自导出兼容）。
 *
 * 关键契约：
 * - 渠道（微信/支付宝）不是扣款账户。零钱/余额等非银行卡行默认走“默认现金账户”；每类银行卡支付方式
 *   （如 建设银行储蓄卡(0101)、中国银行储蓄卡(0000)）可分别映射到不同现金账户，并支持逐行覆盖；
 *   多张银行卡不需要用户手工拆分原始账单。
 * - 每个涉及的现金账户都必须由用户明确填写“导入时点的实际余额”；首导为每个账户写 IMPORT_ANCHOR 快照，
 *   历史行不重复扣当前余额；当天现金行仍只计入今日已花一次（活公式统一处理）。
 * - 退款必须关联到原消费（同文件原消费或已导入原消费）；找不到原消费的退款（转账/红包/跨期等）跳过并说明，
 *   不把退款误记为收入；如原消费已在账本但不在本文件，请手动补记退款。
 * - 信用消费/信用还款作为历史记录导入（historicalOnly），不改当前待还/近期应还/现金余额/预算；信用还款的
 *   实际扣款现金账户按银行卡映射/默认账户确定，并纳入对账余额。
 * - 去重优先级：external_refs(订单号/dedupeKey) + 文件内重复 + 金额/时间/账户疑似已有手动或通知记录；
 *   重复导入不新增锚点、不重复记账；补导同文件未导入行不重复调余额。
 * - 失败整批事务回滚。
 */

private const val DEFAULT_GROUP = "__default__"

private fun isBankPayMethod(payMethod: String?): Boolean {
    val p = payMethod?.trim().orEmpty()
    if (p.isEmpty()) return false
    val bankKeywords = listOf("储蓄卡", "银行卡", "借记卡", "银行", "信用卡")
    return bankKeywords.any { p.contains(it) }
}

/** 现金扣款方式分组：银行卡类按原始支付方式分组（可分别映射账户），其余统一走默认现金账户。 */
private fun payGroupOf(row: StatementRow): String =
    if (isBankPayMethod(row.payMethod)) row.payMethod!!.trim() else DEFAULT_GROUP

private fun creditProductName(row: StatementRow): String? =
    row.productHint?.takeIf { it.isNotBlank() }
        ?: listOf("花呗", "借呗", "白条", "分付", "月付", "信用购", "先用后付", "有钱花", "分期乐", "任性付", "金条", "信用卡")
            .firstOrNull { row.payMethod.orEmpty().contains(it) || row.rawType.contains(it) }

private fun matchCreditProduct(
    row: StatementRow,
    products: List<CreditProductState>
): CreditProductState? {
    val hint = creditProductName(row)?.trim().orEmpty()
    if (hint.isEmpty()) return null
    val tokens = listOf(hint) + (row.payMethod.orEmpty().split(Regex("[()（）\\s/]")) + row.rawType.split(Regex("[()（）\\s/]"))).filter { it.length >= 2 }
    return products.firstOrNull { p ->
        tokens.any { token ->
            p.name.contains(token, ignoreCase = true) || token.contains(p.name, ignoreCase = true)
        } || when (p.profile?.productType) {
            CreditProductType.HUABEI -> hint.contains("花呗")
            CreditProductType.BAITIAO -> hint.contains("白条")
            CreditProductType.MEITUAN -> hint.contains("月付") || hint.contains("美团")
            else -> false
        }
    }
}

private fun channelLabelOf(channel: StatementChannel): String = when (channel) {
    StatementChannel.WECHAT -> "微信"
    StatementChannel.ALIPAY -> "支付宝"
    StatementChannel.UNKNOWN -> "账单导入"
}

private fun sourceSystemOf(parsed: ParsedStatement): String =
    parsed.rows.firstOrNull()?.sourceSystem?.takeIf { it.isNotBlank() }
        ?: when (parsed.channel) {
            StatementChannel.WECHAT -> "wechat"
            StatementChannel.ALIPAY -> "alipay"
            else -> "unknown"
        }

/**
 * 导入的“今天基线”与预算引擎一致 = max(当日 00:00, 当日开始的周期 createdAt)。
 * 只有落在基线之后且不超过导入时点的今天现金行才计入今日已花；更早的今天行已体现在余额锚点中，不重复计。
 */
private suspend fun MonertiaRepository.importTodayBaseline(now: Long): Long {
    val today = TimeX.epochDay(now, zone)
    val dayStart = TimeX.at(today, 0, 0, zone)
    val cycle = db.cycleDao().latestActive()?.toDomain()
    return if (cycle != null && cycle.startEpochDay == today && cycle.createdAt > dayStart) cycle.createdAt else dayStart
}

private data class EvalRow(
    val index: Int,
    val row: StatementRow,
    val action: ImportRowAction,
    val accountId: Long?,
    val accountName: String,
    val historical: Boolean,
    val reason: String,
    /** 现金侧实际账户（现金行；信用还款为实际扣款的现金账户；纯信用消费为 null）。 */
    val cashAccountId: Long? = null,
    val candidates: List<ImportCandidate> = emptyList(),
    val differences: List<StatementDifference> = emptyList(),
    val recordedId: Long? = null
)

private data class EvalResult(
    val rows: List<EvalRow>,
    val error: String? = null,
    val alreadyImportedBatchId: Long? = null,
    val hasBankRows: Boolean = false,
    val bankRowCount: Int = 0,
    val hasCreditRowsWithoutProduct: Boolean = false,
    val usedCashAccountIds: List<Long> = emptyList(),
    val alreadyAnchored: Boolean = false
)

private suspend fun MonertiaRepository.evalImportRows(
    parsed: ParsedStatement,
    config: ImportConfig,
    now: Long
): EvalResult {
    if (parsed.error != null) {
        return EvalResult(emptyList(), error = parsed.error, alreadyImportedBatchId = null)
    }
    val data = loadAll()
    val cashAccounts = data.accounts.filter { it.kind == AccountKind.CASH && !it.archived }
    val defaultAccount = cashAccounts.firstOrNull { it.id == config.defaultCashAccountId }
        ?: return EvalResult(emptyList(), error = "请选择默认现金账户")
    if (config.anchorBalances[defaultAccount.id] == null) {
        return EvalResult(emptyList(), error = "请填写默认现金账户「${defaultAccount.name}」在导入时点的实际余额")
    }
    val engine = creditEngineAt(now)
    val products = engine.products.filter { p -> data.accounts.firstOrNull { it.id == p.accountId }?.archived != true }
    val sourceSystem = sourceSystemOf(parsed)
    val batchRef = "${config.fileHash}:${config.defaultCashAccountId}"
    val existingBatch = db.importBatchDao().find(sourceSystem, batchRef)
    val existingRefs = db.externalRefDao().getAll()
    val allTx = data.transactions
    val matches = StatementMatches(allTx, db.pendingDao().getAll(),
        db.notificationDao().openPendingNotifications(), db.txSourceDao().getAll(), now, data.accounts.associate { it.id to it.name })
    val seenKeys = mutableSetOf<String>()
    val existingImportedRefs = existingRefs.filter { it.sourceSystem == sourceSystem }.associateBy { it.externalId }
    // 仅同平台的真实订单号可以排除另一笔交易。无单号时基于内容生成的指纹会随金额改变。
    val otherOrders = existingImportedRefs.values.filter {
        it.externalId.isNotBlank() && !it.externalId.startsWith("fp:")
    }.map { it.txId }.toSet()
    val conflictingKeys = parsed.rows.filter {
        it.direction in setOf(StatementDirection.INCOME, StatementDirection.EXPENSE) && it.orderId.isNotBlank()
    }.groupBy { it.dedupeKey }.filterValues { rows ->
        rows.size > 1 && rows.any { it.amountCents != rows.first().amountCents || it.direction != rows.first().direction }
    }.keys

    fun suspectedExisting(row: StatementRow, accountId: Long, historical: Boolean, isCreditRepayment: Boolean): Boolean {
        val candidates = allTx.filter { tx ->
            tx.status == TxStatus.POSTED && tx.source != TxSource.IMPORT &&
                kotlin.math.abs(tx.occurredAt - row.occurredAt) <= 120_000L &&
                tx.amountCents == row.amountCents &&
                tx.postings.any { it.accountId == accountId }
        }
        return candidates.any { tx ->
            when (row.direction) {
                StatementDirection.EXPENSE -> !historical && tx.type == TxType.EXPENSE_CASH
                StatementDirection.INCOME -> !historical && tx.type == TxType.INCOME
                StatementDirection.REFUND -> !historical && tx.type == TxType.REFUND_CASH
                StatementDirection.CREDIT -> tx.type == TxType.EXPENSE_CREDIT
                StatementDirection.REPAYMENT_CREDIT -> isCreditRepayment && tx.type == TxType.REPAYMENT
                else -> false
            }
        }
    }

    fun checkDuplicate(
        row: StatementRow,
        accountId: Long,
        type: String,
        isCreditRepayment: Boolean = false
    ): String? {
        val refKey = row.dedupeKey
        if (refKey in existingImportedRefs) {
            return "订单号已导入过"
        }
        if (!seenKeys.add(refKey)) return "文件内同一订单重复"
        if (row.direction !in setOf(StatementDirection.INCOME, StatementDirection.EXPENSE) &&
            suspectedExisting(row, accountId, type != "cash", isCreditRepayment)) {
            return "已有一笔金额/时间/账户相同的记录，按疑似重复跳过"
        }
        return null
    }

    val evaluated = mutableListOf<EvalRow>()
    var hasBankRows = false
    var bankRowCount = 0
    var hasCreditRowsWithoutProduct = false
    val usedAccounts = linkedSetOf<Long>()
    usedAccounts.add(defaultAccount.id)

    fun resolveCashAccount(row: StatementRow, index: Int): Pair<Long?, String> {
        val bankLike = isBankPayMethod(row.payMethod)
        val override = config.rowAccountOverrides[index]
        val mapped = if (bankLike) config.payMethodAccountMap[row.payMethod!!.trim()] else null
        val targetId = override ?: mapped ?: if (bankLike) null else defaultAccount.id
        val account = targetId?.let { id -> cashAccounts.firstOrNull { it.id == id } }
        if (override != null && account == null) return null to "逐行指定的现金账户不可用，请重新选择"
        if (bankLike && override == null && mapped == null) {
            return null to "这笔由「${row.payMethod}」扣款：请为这个支付方式选择实际扣款账户（可批量映射或逐行调整）"
        }
        if (account == null) return null to "请选择实际扣款账户"
        return account.id to ""
    }

    parsed.rows.forEachIndexed { index, row ->
        when (row.direction) {
            StatementDirection.IGNORE -> {
                evaluated.add(EvalRow(index, row, ImportRowAction.SKIP, null, "", false, "未成功/不记账/无法识别的行"))
            }
            StatementDirection.TRANSFER -> {
                evaluated.add(EvalRow(index, row, ImportRowAction.SKIP, null, "", false, "转账/资金划转未导入；如需记录请手动补记"))
            }
            StatementDirection.REPAYMENT -> {
                evaluated.add(EvalRow(index, row, ImportRowAction.SKIP, null, "", false, "还款记录未导入；当前待还请在信用页确认"))
            }
            StatementDirection.EXPENSE, StatementDirection.INCOME, StatementDirection.REFUND -> {
                val bankLike = isBankPayMethod(row.payMethod)
                if (bankLike) {
                    hasBankRows = true
                    bankRowCount++
                }
                // 退款先确认是否能关联到原消费：无法关联的（转账/红包/跨期等）跳过，避免误记成收入。
                if (row.direction == StatementDirection.REFUND) {
                    val key = row.refundOfOrderId
                    if (key == null) {
                        evaluated.add(
                            EvalRow(
                                index, row, ImportRowAction.SKIP, null, "", false,
                                "未找到对应原消费（可能是转账/红包/跨期退款），未导入，避免误记成收入；如原消费已在账本，请手动补记退款"
                            )
                        )
                        return@forEachIndexed
                    }
                }
                val (acctId, issue) = resolveCashAccount(row, index)
                val account = acctId?.let { id -> cashAccounts.firstOrNull { it.id == id } }
                if (account == null) {
                    evaluated.add(EvalRow(index, row, ImportRowAction.NEED_ACCOUNT, null, "", false, issue))
                    return@forEachIndexed
                }
                if (config.anchorBalances[account.id] == null) {
                    evaluated.add(
                        EvalRow(
                            index, row, ImportRowAction.NEED_ACCOUNT, account.id, account.name, false,
                            "请填写「${account.name}」在导入时点的实际余额"
                        )
                    )
                    return@forEachIndexed
                }
                if (row.direction == StatementDirection.REFUND) {
                    val key = row.refundOfOrderId!!
                    val linkedInFile = parsed.rows.any {
                        it.orderId == key && (it.direction == StatementDirection.EXPENSE || it.direction == StatementDirection.INCOME)
                    }
                    val linkedExisting = existingRefs.any { ref ->
                        ref.sourceSystem == sourceSystem && ref.accountId == account.id && ref.externalId == key &&
                            allTx.firstOrNull { it.id == ref.txId }?.type == TxType.EXPENSE_CASH
                    }
                    if (!linkedInFile && !linkedExisting) {
                        evaluated.add(
                            EvalRow(
                                index, row, ImportRowAction.SKIP, null, "", false,
                                "找不到已导入/本文件中的原消费，退款未导入；请先导入原消费，或手动补记退款"
                            )
                        )
                        return@forEachIndexed
                    }
                }
                if (row.dedupeKey in conflictingKeys) {
                    evaluated.add(EvalRow(index, row, ImportRowAction.SKIP, account.id, account.name, false,
                        "文件内同一订单金额或方向冲突，已跳过，请核实原账单", account.id))
                    return@forEachIndexed
                }
                val dup = checkDuplicate(row, account.id, "cash")
                if (dup != null) {
                    val linked = existingImportedRefs[row.dedupeKey]?.txId?.takeIf {
                        row.direction == StatementDirection.EXPENSE || row.direction == StatementDirection.INCOME
                    }
                    evaluated.add(EvalRow(index, row, ImportRowAction.DUPLICATE, account.id, account.name, false,
                        dup, account.id, differences = linked?.let { matches.orderDifference(row, account.id, it) }.orEmpty(),
                        recordedId = linked))
                } else {
                    usedAccounts.add(account.id)
                    evaluated.add(EvalRow(index, row, ImportRowAction.IMPORT, account.id, account.name, false, "", account.id,
                        matches.find(row, account.id), matches.differences(row, account.id).filterNot {
                            !it.pending && it.id in otherOrders && row.orderId.isNotBlank() && !row.orderId.startsWith("fp:")
                        }))
                }
            }
            StatementDirection.CREDIT, StatementDirection.REPAYMENT_CREDIT -> {
                val product = matchCreditProduct(row, products)
                if (product == null) {
                    if (row.direction == StatementDirection.CREDIT) hasCreditRowsWithoutProduct = true
                    evaluated.add(
                        EvalRow(
                            index, row, ImportRowAction.SKIP, null, "", false,
                            "未找到对应的信用产品（${creditProductName(row) ?: "未写明产品"}）；未导入，当前待还请以信用页为准"
                        )
                    )
                    return@forEachIndexed
                }
                if (!config.importCreditHistory) {
                    evaluated.add(
                        EvalRow(index, row, ImportRowAction.SKIP, product.accountId, product.name, true, "信用记录按跳过处理")
                    )
                    return@forEachIndexed
                }
                var cashAcctId: Long? = null
                if (row.direction == StatementDirection.REPAYMENT_CREDIT) {
                    val bankLike = isBankPayMethod(row.payMethod)
                    if (bankLike) {
                        hasBankRows = true
                        bankRowCount++
                    }
                    val (acctId, issue) = resolveCashAccount(row, index)
                    val acct = acctId?.let { id -> cashAccounts.firstOrNull { it.id == id } }
                    if (acct == null) {
                        evaluated.add(
                            EvalRow(index, row, ImportRowAction.NEED_ACCOUNT, product.accountId, product.name, true, issue)
                        )
                        return@forEachIndexed
                    }
                    if (config.anchorBalances[acct.id] == null) {
                        evaluated.add(
                            EvalRow(
                                index, row, ImportRowAction.NEED_ACCOUNT, product.accountId, product.name, true,
                                "信用还款由「${acct.name}」扣款：请填写该账户在导入时点的实际余额"
                            )
                        )
                        return@forEachIndexed
                    }
                    cashAcctId = acct.id
                    usedAccounts.add(acct.id)
                }
                val dup = checkDuplicate(
                    row, product.accountId, "credit",
                    isCreditRepayment = row.direction == StatementDirection.REPAYMENT_CREDIT
                )
                if (dup != null) {
                    evaluated.add(EvalRow(index, row, ImportRowAction.DUPLICATE, product.accountId, product.name, true, dup, cashAcctId))
                } else {
                    evaluated.add(
                        EvalRow(
                            index, row, ImportRowAction.CREDIT_HISTORY, product.accountId, product.name, true,
                            if (row.direction == StatementDirection.CREDIT) "仅作历史记录，不改变当前待还" else "仅作历史还款记录，不改变当前待还",
                            cashAcctId
                        )
                    )
                }
            }
        }
    }
    // 预览与提交共用校验；涉及退款、信用、固定支出、应急金和特殊分录时仅提示。
    val checked = if (evaluated.none { it.differences.isNotEmpty() }) evaluated else {
        val accounts = data.accounts.associateBy { it.id }
        val entities = data.transactionEntities.associateBy { it.id }
        val transactions = allTx.associateBy { it.id }
        val guard = loadCorrectionGuard(data.transactionEntities)
        val snapshots = data.snapshots.filter { it.asOf <= now }.groupBy { it.accountId }
            .mapValues { (_, list) -> list.maxOf { it.asOf } }
        val refs = existingRefs.groupBy { it.txId }
        fun option(e: EvalRow, d: StatementDifference): StatementCorrection? {
            if (d.pending || e.row.amountCents <= 0) return null
            val tx = transactions[d.id] ?: return null
            val expected = if (e.row.direction == StatementDirection.INCOME) TxType.INCOME else TxType.EXPENSE_CASH
            if (tx.type != expected || tx.reversalOfTxId != null || tx.currency != "CNY" ||
                tx.allocations.size != 1 || tx.allocations.single().amountCents != tx.amountCents ||
                validateCorrectableTx(tx, entities.getValue(tx.id), accounts, guard) != null) return null
            val old = accounts.getValue(tx.postings.single().accountId)
            val target = accounts[e.cashAccountId] ?: return null
            if (target.kind != AccountKind.CASH || target.archived || !target.includeInAvailable) return null
            if (tx.amountCents == e.row.amountCents && old.id == target.id) return null
            val bound = refs[tx.id].orEmpty()
            if (bound.size > 1 || bound.any { it.sourceSystem == sourceSystem && it.externalId != e.row.dedupeKey }) return null
            return StatementCorrection(old.name, target.name, old.id != target.id,
                tx.occurredAt <= (snapshots[old.id] ?: Long.MIN_VALUE),
                tx.occurredAt <= (snapshots[target.id] ?: Long.MIN_VALUE))
        }
        evaluated.map { e -> e.copy(differences = e.differences.map { it.copy(correction = option(e, it)) }) }
    }
    return EvalResult(
        rows = checked,
        alreadyImportedBatchId = existingBatch?.id,
        alreadyAnchored = existingBatch?.anchorAt != null,
        hasBankRows = hasBankRows,
        bankRowCount = bankRowCount,
        hasCreditRowsWithoutProduct = hasCreditRowsWithoutProduct,
        usedCashAccountIds = usedAccounts.toList()
    )
}

private fun rowLabel(action: ImportRowAction, accountName: String, row: StatementRow, historical: Boolean): String = when (action) {
    ImportRowAction.IMPORT -> if (row.direction == StatementDirection.EXPENSE && row.payMethod?.isNotBlank() == true) "导入 · $accountName（${row.payMethod}）" else "导入 · $accountName"
    ImportRowAction.CREDIT_HISTORY -> "历史 · $accountName"
    ImportRowAction.DUPLICATE -> "重复 · 跳过"
    ImportRowAction.SKIP -> "跳过"
    ImportRowAction.NEED_ACCOUNT -> "待选账户"
}

suspend fun MonertiaRepository.previewStatementImport(
    parsed: ParsedStatement,
    config: ImportConfig,
    now: Long = System.currentTimeMillis()
): ImportPreview = db.withTransaction {
    val label = channelLabelOf(parsed.channel)
    val sourceSystem = sourceSystemOf(parsed)
    val result = evalImportRows(parsed, config, now)
    if (result.error != null) {
        return@withTransaction ImportPreview(
            fileName = config.fileName, channel = parsed.channel, sourceSystem = sourceSystem,
            channelLabel = label, rows = emptyList(), error = result.error, warnings = parsed.warnings,
            anchorAt = config.anchorAt, anchorBalanceCents = config.anchorBalances[config.defaultCashAccountId] ?: 0L,
            defaultCashAccountId = config.defaultCashAccountId, anchorBalances = config.anchorBalances
        )
    }
    val todayStart = importTodayBaseline(now)
    val rows = result.rows.map { e ->
        ImportPreviewRow(
            index = e.index, row = e.row, action = e.action, accountId = e.accountId, cashAccountId = e.cashAccountId,
            accountName = e.accountName, historical = e.historical, reason = e.reason,
            candidates = e.candidates, differences = e.differences, recordedId = e.recordedId,
            label = when {
                e.differences.isNotEmpty() -> "有差异 · ${e.accountName}"
                e.recordedId != null -> "已入账 #${e.recordedId}"
                e.candidates.isNotEmpty() -> "同额待核对 · ${e.accountName}"
                e.action == ImportRowAction.IMPORT && e.row.direction in setOf(StatementDirection.EXPENSE, StatementDirection.INCOME) ->
                    "疑似漏记 · ${e.accountName}"
                else -> rowLabel(e.action, e.accountName, e.row, e.historical)
            }
        )
    }
    val importable = rows.count { it.action == ImportRowAction.IMPORT || it.action == ImportRowAction.CREDIT_HISTORY }
    val todayCash = rows.count {
        !it.needsReview && it.action == ImportRowAction.IMPORT && !it.historical && it.row.direction in setOf(
            StatementDirection.EXPENSE, StatementDirection.INCOME, StatementDirection.REFUND
        ) && it.row.occurredAt > todayStart && it.row.occurredAt <= now
    }
    return@withTransaction ImportPreview(
        fileName = config.fileName,
        channel = parsed.channel,
        sourceSystem = sourceSystem,
        channelLabel = label,
        rows = rows, revision = db.statementRevision(),
        warnings = parsed.warnings,
        alreadyImported = result.alreadyImportedBatchId != null,
        alreadyImportedBatchId = result.alreadyImportedBatchId,
        importableCount = importable,
        duplicateCount = rows.count { it.action == ImportRowAction.DUPLICATE },
        skipCount = rows.count { it.action == ImportRowAction.SKIP },
        needAccountCount = rows.count { it.action == ImportRowAction.NEED_ACCOUNT },
        historicalCount = rows.count { it.action == ImportRowAction.CREDIT_HISTORY },
        todayCashCount = todayCash,
        bankRowCount = result.bankRowCount,
        hasBankRows = result.hasBankRows,
        anchorAt = config.anchorAt,
        anchorBalanceCents = config.anchorBalances[config.defaultCashAccountId] ?: 0L,
        defaultCashAccountId = config.defaultCashAccountId,
        anchorBalances = config.anchorBalances,
        usedCashAccountIds = result.usedCashAccountIds,
        alreadyAnchored = result.alreadyAnchored,
        hasCreditRowsWithoutProduct = result.hasCreditRowsWithoutProduct,
        existingBatchMessage = if (result.alreadyImportedBatchId != null) {
            "这个文件此前已导入过（同一默认账户）：只补导尚未导入的行，已有对账余额的批次不会重复调整余额。"
        } else ""
    )
}

suspend fun MonertiaRepository.applyStatementImport(
    parsed: ParsedStatement,
    config: ImportConfig,
    selectedIndexes: Set<Int>,
    now: Long = System.currentTimeMillis(),
    preview: ImportPreview? = null,
    resolutions: Map<Int, ImportResolution> = emptyMap()
): ImportApplyResult {
    require(selectedIndexes.isNotEmpty()) { "请至少选择一笔要导入的记录" }
    val result = db.withTransaction {
        val eval = evalImportRows(parsed, config, now)
        if (eval.error != null) throw IllegalArgumentException(eval.error)
        val selected = eval.rows.filter {
            it.index in selectedIndexes && (it.action == ImportRowAction.IMPORT || it.action == ImportRowAction.CREDIT_HISTORY ||
                (it.recordedId != null && resolutions[it.index]?.correct == true))
        }
        require(selected.isNotEmpty()) { "所选记录中没有可导入的行；请重新生成预览或选择可导入项" }
        val stale = "账本、待确认或导入内容已变化，请重新预览"
        if (preview != null) {
            require(preview.revision == db.statementRevision() && preview.channel == parsed.channel &&
                preview.sourceSystem == sourceSystemOf(parsed) && preview.alreadyImportedBatchId == eval.alreadyImportedBatchId &&
                preview.defaultCashAccountId == config.defaultCashAccountId && preview.anchorAt == config.anchorAt &&
                preview.anchorBalances == config.anchorBalances && preview.alreadyAnchored == eval.alreadyAnchored && selected.size == selectedIndexes.size) { stale }
        }
        val used = mutableSetOf<Pair<Boolean, Long>>()
        for (e in selected) {
            if (preview != null) {
                val old = preview.rows.getOrNull(e.index)
                require(old?.row == e.row && old.accountId == e.accountId && old.cashAccountId == e.cashAccountId && old.action == e.action &&
                    old.candidates == e.candidates && old.differences == e.differences && old.recordedId == e.recordedId) { stale }
            }
            val choice = resolutions[e.index]
            val needsReview = e.candidates.isNotEmpty() || e.differences.isNotEmpty()
            if (choice == null && !needsReview) continue
            require(preview != null && choice != null && needsReview) { "请先核对第 ${e.index + 1} 行" }
            if (choice.correct) {
                val id = requireNotNull(choice.transactionId) { stale }
                require(choice.pendingIds.isEmpty() && (e.recordedId == null || e.recordedId == id) &&
                    e.differences.any { it.id == id && !it.pending && it.correction != null }) { stale }
                require(used.add(false to id)) { "同一笔流水不能重复修正或关联" }
                continue
            }
            fun claim(pending: Boolean, id: Long) {
                require(e.candidates.any { it.pending == pending && it.id == id }) { stale }
                require(used.add(pending to id)) { "多行选择了同一条记录，请分别核对" }
            }
            choice.transactionId?.let { claim(false, it) }
            choice.pendingIds.forEach { claim(true, it) }
        }
        val changes = StatementChanges()
        val added = selected.filter { resolutions[it.index]?.transactionId == null }
        val corrected = selected.count { resolutions[it.index]?.correct == true }
        val linked = selected.size - added.size - corrected
        val duplicates = eval.rows.count { it.action == ImportRowAction.DUPLICATE && it.index !in selectedIndexes }
        val accounts = db.accountDao().getAll()
        val sourceSystem = sourceSystemOf(parsed)
        val batchRef = "${config.fileHash}:${config.defaultCashAccountId}"
        val existingBatch = db.importBatchDao().find(sourceSystem, batchRef)
        val batchId: Long
        val anchorAt = config.anchorAt
        val selectedCashAccounts = added.mapNotNull { it.cashAccountId }.toSet()
        val writeAnchors = existingBatch?.anchorAt == null && selectedCashAccounts.isNotEmpty()
        val defaultBalance = config.anchorBalances[config.defaultCashAccountId].takeIf {
            writeAnchors && config.defaultCashAccountId in selectedCashAccounts
        }
        // 任何被本次导入行使用的现金账户都必须有用户确认的实际余额；不能默认账面=真实。
        for (acctId in selectedCashAccounts) {
            requireNotNull(config.anchorBalances[acctId]) {
                "缺少现金账户「${accounts.firstOrNull { it.id == acctId }?.name ?: acctId }」在导入时点的实际余额；请返回上一步填写"
            }
        }
        if (writeAnchors) {
            for (acctId in selectedCashAccounts) {
                val acct = accounts.firstOrNull { it.id == acctId } ?: error("现金账户不存在")
                val isDefault = acctId == config.defaultCashAccountId
                changes.snapshots.put(db.snapshotDao().insert(
                    BalanceSnapshotEntity(
                        accountId = acctId, asOf = anchorAt,
                        balanceCents = config.anchorBalances[acctId]!!,
                        reason = SnapshotReason.IMPORT_ANCHOR.name,
                        note = "账单导入对账余额${if (isDefault) "" else "（${acct.name}）"} ${config.fileName}",
                        createdAt = now
                    )
                ))
            }
        }
        if (existingBatch == null) {
            batchId = db.importBatchDao().insert(
                ImportBatchEntity(
                    sourceSystem = sourceSystem, batchRef = batchRef, rowCount = parsed.rows.size,
                    importedCount = added.size, duplicateCount = duplicates,
                    createdAt = now, fileName = config.fileName, channel = parsed.channel.name,
                    anchorAt = anchorAt.takeIf { writeAnchors },
                    anchorBalanceCents = defaultBalance,
                    skippedCount = eval.rows.count { it.action == ImportRowAction.SKIP || it.action == ImportRowAction.NEED_ACCOUNT },
                    historicalCount = selected.count { it.historical },
                    status = "DONE", appVersion = BuildConfig.VERSION_NAME
                )
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.IMPORT_BATCH.name, entityType = "import_batch", entityId = batchId,
                    detail = "import ${config.fileName} rows=${parsed.rows.size} imported=${added.size} linked=$linked anchors=${selectedCashAccounts.joinToString(",")}"
                )
            )
        } else {
            batchId = existingBatch.id
            db.importBatchDao().update(
                existingBatch.copy(
                    importedCount = existingBatch.importedCount + added.size,
                    anchorAt = existingBatch.anchorAt ?: anchorAt.takeIf { writeAnchors },
                    anchorBalanceCents = existingBatch.anchorBalanceCents ?: defaultBalance,
                    historicalCount = existingBatch.historicalCount + selected.count { it.historical },
                    skippedCount = existingBatch.skippedCount + eval.rows.count { it.action == ImportRowAction.SKIP || it.action == ImportRowAction.NEED_ACCOUNT },
                    duplicateCount = existingBatch.duplicateCount + duplicates
                )
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.IMPORT_BATCH.name, entityType = "import_batch", entityId = batchId,
                    detail = "supplement import ${config.fileName} extra=${added.size} linked=$linked anchors=$writeAnchors"
                )
            )
        }
        val channelLabel = channelLabelOf(parsed.channel)
        val baselineAt = importTodayBaseline(now)
        val orderToCashTx = mutableMapOf<String, Long>()
        var imported = 0
        var historical = 0
        var todayCash = 0
        var skipped = 0
        val txSourceRole = TxSourceRole.IMPORT_ROW.name

        suspend fun insertRefAndSource(txId: Long, row: StatementRow, refAccountId: Long) {
            val ref = db.externalRefDao().insert(
                ExternalRefEntity(
                    txId = txId, sourceSystem = sourceSystem, accountId = refAccountId,
                    externalId = row.dedupeKey, createdAt = now
                )
            )
            check(ref > 0) { "订单已存在" }
            changes.refs.put(ref)
            changes.sources.put(db.txSourceDao().insert(
                TxSourceEntity(
                    txId = txId, role = txSourceRole, importRowId = row.dedupeKey,
                    matchConfidence = 100, linkedAt = now
                )
            ))
        }

        suspend fun importCashRow(e: EvalRow): Long {
            val row = e.row
            val accountId = e.cashAccountId ?: error("缺少实际扣款现金账户")
            val merchant = row.counterparty?.takeIf { it.isNotBlank() } ?: row.merchant
            val note = "导入 ${sourceSystem} ${row.dedupeKey}" + (row.payMethod?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            return when (row.direction) {
                StatementDirection.EXPENSE -> {
                    val tx = Transactions.expenseCash(
                        amountCents = row.amountCents, cashAccountId = accountId,
                        allocations = listOf(Transactions.dailyAllocation(row.amountCents)),
                        occurredAt = row.occurredAt, merchant = merchant, channel = channelLabel,
                        note = note, source = TxSource.IMPORT
                    )
                    persistTransaction(tx)
                }
                StatementDirection.INCOME -> {
                    val tx = Transactions.income(
                        amountCents = row.amountCents, cashAccountId = accountId,
                        occurredAt = row.occurredAt, merchant = merchant, note = note, source = TxSource.IMPORT
                    )
                    persistTransaction(tx)
                }
                StatementDirection.REFUND -> {
                    val originalKey = row.refundOfOrderId
                        ?: error("退款缺少原消费单号，不能安全导入")
                    val originalTxId = orderToCashTx["${accountId}:$originalKey"]
                        ?: db.externalRefDao().find(sourceSystem, accountId, originalKey)?.txId
                    val original = originalTxId?.let { loadTransaction(it) }
                    if (original == null || original.type != TxType.EXPENSE_CASH || original.status != TxStatus.POSTED) {
                        error("找不到已导入的原消费（单号 $originalKey）；请同时勾选原消费行，或先导入原消费后再导入退款")
                    }
                    val tx = Transactions.refund(
                        original = original, amountCents = row.amountCents,
                        occurredAt = row.occurredAt, merchant = merchant, channel = channelLabel,
                        note = note, source = TxSource.IMPORT
                    )
                    val errors = LedgerEngine.validate(tx)
                    require(errors.isEmpty()) { "导入退款校验失败：${errors.joinToString("；")}" }
                    persistTransaction(tx)
                }
                else -> error("不支持的现金导入方向")
            }
        }

        // 先导入非退款行（便于配对同文件原消费），再导入退款行。
        val ordered = selected.sortedBy { if (it.row.direction == StatementDirection.REFUND) 1 else 0 }
        for (e in ordered) {
            val row = e.row
            val refAccountId = e.accountId ?: continue
            try {
                when (e.action) {
                    ImportRowAction.IMPORT, ImportRowAction.DUPLICATE -> {
                        val decision = resolutions[e.index]
                        if (decision?.correct == true) {
                            correctStatementCash(requireNotNull(decision.transactionId), row.amountCents, refAccountId, now, changes)
                        }
                        val id = decision?.transactionId ?: importCashRow(e).also {
                            changes.transactions.put(it)
                            imported++
                            if (row.occurredAt > baselineAt && row.occurredAt <= now) todayCash++
                        }
                        if (row.direction == StatementDirection.EXPENSE) orderToCashTx["$refAccountId:${row.orderId}"] = id
                        if (e.recordedId == null) insertRefAndSource(id, row, refAccountId)
                        for (pendingId in decision?.pendingIds.orEmpty()) {
                            changes.resolve(this@applyStatementImport, pendingId, id, now)
                        }
                    }
                    ImportRowAction.CREDIT_HISTORY -> {
                        val creditAccountId = e.accountId ?: error("缺少信用账户")
                        val merchant = row.counterparty?.takeIf { it.isNotBlank() } ?: row.merchant
                        val note = "导入历史 ${sourceSystem} ${row.dedupeKey}（不计入当前待还/预算）"
                        val id: Long
                        when (row.direction) {
                            StatementDirection.CREDIT -> {
                                val tx = Transactions.creditExpense(
                                    amountCents = row.amountCents, creditAccountId = creditAccountId,
                                    prepaidAppliedCents = 0L, occurredAt = row.occurredAt,
                                    merchant = merchant, channel = channelLabel, category = row.rawType.takeIf { it.isNotBlank() },
                                    note = note, source = TxSource.IMPORT
                                ).copy(historicalOnly = true)
                                id = persistTransaction(tx)
                            }
                            StatementDirection.REPAYMENT_CREDIT -> {
                                val cashId = e.cashAccountId ?: error("信用还款缺少实际扣款现金账户")
                                val tx = Transactions.repayment(
                                    amountCents = row.amountCents, cashAccountId = cashId,
                                    creditAccountId = creditAccountId, occurredAt = row.occurredAt,
                                    note = note, source = TxSource.IMPORT
                                ).copy(historicalOnly = true)
                                id = persistTransaction(tx)
                            }
                            else -> error("不支持的信用历史导入方向")
                        }
                        changes.transactions.put(id)
                        insertRefAndSource(id, row, creditAccountId)
                        imported++
                        historical++
                    }
                    else -> skipped++
                }
            } catch (ex: Exception) {
                throw IllegalArgumentException("导入第 ${e.index + 1} 行失败：${ex.message ?: "账务校验未通过"}；本次导入已整体回滚，没有写入任何数据")
            }
        }
        changes.save(db, batchId, existingBatch)
        val resolved = changes.pending.length()
        ImportApplyResult(
            linked = linked, corrected = corrected, resolved = resolved, undoToken = changes.token,
            batchId = batchId, imported = imported, duplicates = duplicates, skipped = skipped,
            historical = historical, todayCash = todayCash,
            anchorAt = anchorAt.takeIf { writeAnchors },
            anchorBalanceCents = defaultBalance,
            alreadyImported = existingBatch != null,
            message = "新增 $imported 笔，关联已有 $linked 笔，修正 $corrected 笔，处理待确认 $resolved 条。" +
                if (writeAnchors) "已记录 ${selectedCashAccounts.size} 个账户的对账余额。" else "未调整对账余额。"
        )
    }
    refreshWithReason("导入账单", now)
    return result
}

suspend fun MonertiaRepository.importRecords(): List<ImportRecordView> {
    val last = db.lastStatementImport()
    return db.importBatchDao().getAll().sortedByDescending { it.createdAt }.map { b ->
        ImportRecordView(
            undoToken = last?.takeIf { it.getLong("batch") == b.id }?.getString("token"),
            id = b.id, sourceSystem = b.sourceSystem, batchRef = b.batchRef, fileName = b.fileName,
            channel = b.channel, rowCount = b.rowCount, importedCount = b.importedCount,
            duplicateCount = b.duplicateCount, skippedCount = b.skippedCount,
            historicalCount = b.historicalCount, anchorAt = b.anchorAt,
            anchorBalanceCents = b.anchorBalanceCents, status = b.status, createdAt = b.createdAt
        )
    }
}
