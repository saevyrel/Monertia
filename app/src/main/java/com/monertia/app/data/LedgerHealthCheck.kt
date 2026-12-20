package com.monertia.app.data

import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.credit.CreditEngine
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactBigOf
import com.monertia.core.notification.PendingStatus
import org.json.JSONArray
import java.math.BigInteger

enum class HealthSeverity { CRITICAL, WARNING }

enum class HealthCheckStatus { PASSED, WARNING, CRITICAL }

data class HealthCheckCategory(
    val id: String,
    val title: String,
    val description: String,
    val status: HealthCheckStatus,
    val issueCount: Int
)

data class HealthFinding(
    val code: String,
    val severity: HealthSeverity,
    val summary: String,
    val entityType: String? = null,
    val entityId: Long? = null,
    val categoryId: String = "GENERAL",
    val manualAdvice: String = defaultManualAdvice(code)
)

data class LedgerHealthReport(
    val checkedAt: Long,
    val accountCount: Int,
    val transactionCount: Int,
    val findings: List<HealthFinding>,
    val categories: List<HealthCheckCategory> = emptyList()
) {
    val criticalCount: Int get() = findings.count { it.severity == HealthSeverity.CRITICAL }
    val warningCount: Int get() = findings.count { it.severity == HealthSeverity.WARNING }
    val healthy: Boolean get() = criticalCount == 0
}

internal fun defaultManualAdvice(code: String): String = when (code) {
    "SNAPSHOT_SAME_TIMESTAMP" ->
        "系统已按最新记录 ID 自动消歧；建议先在「备份与隐私」创建本地快照，再前往「现金账户与对账」核对当前余额是否准确。"
    "TX_VALIDATION_FAILED", "POSTING_DANGLING_ACCOUNT", "ACCOUNT_BALANCE_OVERFLOW", "LEDGER_ARITHMETIC_OVERFLOW" ->
        "请先创建本地备份，再在「账本」或「现金账户与对账」中定位异常大额记录或历史快照，必要时从「备份与隐私」恢复正常快照后人工重记。"
    "TX_FUTURE_TIMESTAMP" ->
        "请核对设备系统时间与该笔交易发生日期；如属误填未来日期，可在交易详情中手动修改时间。"
    "REVERSED_CASH_HAS_ACTIVE_REFUND", "CASH_OVER_REFUNDED", "CASH_BUCKET_OVER_REFUNDED" ->
        "请前往「账本」检索原支出及其全部退款记录，核对累计退款与应急/日常分摊是否超出原交易，先备份后再手动撤销多余退款。"
    "EMERGENCY_NEGATIVE", "EMERGENCY_HISTORICAL_NEGATIVE" ->
        "请前往「计划 → 应急金」核对补充、支取与应急退款明细；确认真实应急余额后再手动补充或纠正错误记录。"
    "FIXED_COST_NEGATIVE_PAID", "FIXED_COST_STALE_PAID_STATUS" ->
        "请前往「计划 → 固定支出」查看对应项目的已付金额与关联流水，确认实际支付状态后再手工更正。"
    "CREDIT_DELTA_NONZERO", "CREDIT_DEBT_AND_PREPAID_BOTH_POSITIVE",
    "CREDIT_UNALLOCATED_EXCEEDS_OBLIGATIONS", "CREDIT_BILL_PAID_OUT_OF_BOUNDS",
    "CREDIT_PERIOD_NON_POSITIVE_DUE", "CREDIT_PERIOD_PAID_OUT_OF_BOUNDS",
    "REVERSED_REPAYMENT_HAS_ACTIVE_ALLOCS", "REPAYMENT_ALLOC_SUM_MISMATCH" ->
        "请先创建本地快照，再前往「信用」页核对该产品的总欠款、未出账消费、账单/分期应还与还款分配，通过「纠正错账」或人工对账对齐。"
    "TEMP_RESERVE_OUT_OF_BOUNDS", "TEMP_RESERVE_CORRUPT_JSON" ->
        "请前往「今天 / 预算」查看临时预留条目，核对已核销金额与剩余预留，必要时手动释放并重新建立。"
    "EXTERNAL_REF_DANGLING_TX", "PENDING_DANGLING_RESOLVED_TX" ->
        "该引用指向已不存在的交易记录（多见于历史导入或旧版迁移残留），不影响资金余额；建议核对近期导入与收件箱记录即可。"
    "BUDGET_AVAILABLE_CONSERVATION", "BUDGET_REMAINING_CONSERVATION" ->
        "请先创建本地备份并核对当前周期起止日期、各账户余额快照与信用应还，必要时在「周期记录」中核查周期配置。"
    else ->
        "建议先在「备份与隐私」创建本地安全快照，再对照上述关联记录人工核实；本检查严格只读，不会自动改动历史账本。"
}

/**
 * M8.13 / M8.14 只读历史账本健康检查。
 *
 * 严格只读：仅查询数据库并在内存中做跨表不变量与账务守恒检查，绝不自动修改、删除、合并或修复任何用户历史账本数据。
 */
suspend fun MonertiaRepository.checkLedgerHealth(
    now: Long = System.currentTimeMillis()
): LedgerHealthReport {
    val findings = mutableListOf<HealthFinding>()
    val data = loadAll()
    val accountIds = data.accounts.map { it.id }.toSet()
    val txById = data.transactions.associateBy { it.id }

    fun addFinding(
        categoryId: String,
        code: String,
        severity: HealthSeverity,
        summary: String,
        entityType: String? = null,
        entityId: Long? = null
    ) {
        findings += HealthFinding(
            code = code,
            severity = severity,
            summary = summary,
            entityType = entityType,
            entityId = entityId,
            categoryId = categoryId,
            manualAdvice = defaultManualAdvice(code)
        )
    }

    val calendar = data.calendar(now,zone)
    if (data.preferences.damaged) {
        addFinding("BUDGET","BUDGET_SETTINGS",HealthSeverity.CRITICAL,"预算设置损坏，计算已暂停，请核对备份")
    }
    if (calendar.damaged || calendar.stale.isNotEmpty()) {
        addFinding("BUDGET","CALENDAR_LINK",if (calendar.damaged) HealthSeverity.CRITICAL else HealthSeverity.WARNING,
            "周期计划或关联流水已变化，请到资金日历核对，失效关联不计入已收付")
    }

    // 1. 快照同刻检查 (L7 历史隐患识别)
    data.snapshots.groupBy { it.accountId to it.asOf }.forEach { (key, list) ->
        if (list.size > 1) {
            addFinding(
                categoryId = "SNAPSHOTS",
                code = "SNAPSHOT_SAME_TIMESTAMP",
                severity = HealthSeverity.WARNING,
                summary = "账户 #${key.first} 在时间戳 ${key.second} 存在 ${list.size} 条同刻快照（已按最新 ID 消歧）",
                entityType = "account",
                entityId = key.first
            )
        }
    }

    // 2. 交易结构、分录精确求和与孤立账户引用检查 (L1/L13/L14)
    val futureHorizon = now + 24L * 3600L * 1000L
    for (tx in data.transactions) {
        if (tx.status != TxStatus.POSTED) continue
        val errs = LedgerEngine.validate(tx)
        if (errs.isNotEmpty()) {
            addFinding(
                categoryId = "TX_STRUCTURE",
                code = "TX_VALIDATION_FAILED",
                severity = HealthSeverity.CRITICAL,
                summary = "交易 #${tx.id} (${tx.type}) 结构校验失败：${errs.joinToString("; ")}",
                entityType = "transaction",
                entityId = tx.id
            )
        }
        val missingAcc = tx.postings.firstOrNull { it.accountId !in accountIds }
        if (missingAcc != null) {
            addFinding(
                categoryId = "TX_STRUCTURE",
                code = "POSTING_DANGLING_ACCOUNT",
                severity = HealthSeverity.CRITICAL,
                summary = "交易 #${tx.id} 的分录引用了不存在的账户 #${missingAcc.accountId}",
                entityType = "transaction",
                entityId = tx.id
            )
        }
        if (tx.occurredAt > futureHorizon) {
            addFinding(
                categoryId = "TX_STRUCTURE",
                code = "TX_FUTURE_TIMESTAMP",
                severity = HealthSeverity.WARNING,
                summary = "交易 #${tx.id} 发生时间晚于当前时间超过 24 小时",
                entityType = "transaction",
                entityId = tx.id
            )
        }
    }

    // 3. 现金退款累计上限与分桶守恒 (R1/R10/R11)
    val refundsByOrig = data.transactions
        .filter { it.status == TxStatus.POSTED && it.type == TxType.REFUND_CASH && it.refundOfTxId != null }
        .groupBy { it.refundOfTxId!! }
    for (orig in data.transactions) {
        if (orig.type != TxType.EXPENSE_CASH) continue
        val refs = refundsByOrig[orig.id].orEmpty()
        if (orig.status == TxStatus.REVERSED && refs.isNotEmpty()) {
            addFinding(
                categoryId = "CASH_REFUND",
                code = "REVERSED_CASH_HAS_ACTIVE_REFUND",
                severity = HealthSeverity.CRITICAL,
                summary = "已撤销现金支出 #${orig.id} 仍存在 ${refs.size} 笔活动退款",
                entityType = "transaction",
                entityId = orig.id
            )
        }
        val refSum = refs.fold(BigInteger.ZERO) { acc, r -> acc + BigInteger.valueOf(r.amountCents) }
        if (refSum > BigInteger.valueOf(orig.amountCents)) {
            addFinding(
                categoryId = "CASH_REFUND",
                code = "CASH_OVER_REFUNDED",
                severity = HealthSeverity.CRITICAL,
                summary = "现金支出 #${orig.id} 累计退款 $refSum 超过原金额 ${orig.amountCents}",
                entityType = "transaction",
                entityId = orig.id
            )
        }
        val origBuckets = orig.allocations.groupBy { it.funding to it.fixedCostId }
            .mapValues { (_, list) -> list.sumExactBigOf { it.amountCents } }
        val refBuckets = refs.flatMap { it.allocations }.groupBy { it.funding to it.fixedCostId }
            .mapValues { (_, list) -> list.sumExactBigOf { it.amountCents } }
        for ((bucket, amt) in refBuckets) {
            val origAmt = origBuckets[bucket] ?: BigInteger.ZERO
            if (amt > origAmt) {
                addFinding(
                    categoryId = "CASH_REFUND",
                    code = "CASH_BUCKET_OVER_REFUNDED",
                    severity = HealthSeverity.CRITICAL,
                    summary = "现金支出 #${orig.id} 桶 ${bucket.first} 累计退款 $amt 超过原分摊 $origAmt",
                    entityType = "transaction",
                    entityId = orig.id
                )
            }
        }
    }

    // 2b. 账户余额 64 位溢出边界检查 (L16/L17)
    for (acc in data.accounts) {
        val balBig = LedgerEngine.balanceBigAt(acc.id, data.snapshots, data.transactions, now)
        if (!SafeMoneyMath.isWithinLongRange(balBig)) {
            addFinding(
                categoryId = "TX_STRUCTURE",
                code = "ACCOUNT_BALANCE_OVERFLOW",
                severity = HealthSeverity.CRITICAL,
                summary = "账户 #${acc.id} (${acc.name}) 累计余额超出 64 位整数范围 ($balBig 分)",
                entityType = "account",
                entityId = acc.id
            )
        }
    }

    // 4. 应急金非负与溢出检查 (R6/R12)
    val emgBig = data.emergency.balanceBigAt(now)
    if (!SafeMoneyMath.isWithinLongRange(emgBig)) {
        addFinding(
            categoryId = "EMERGENCY",
            code = "EMERGENCY_BALANCE_OVERFLOW",
            severity = HealthSeverity.CRITICAL,
            summary = "当前应急金累计余额超出 64 位整数范围 ($emgBig 分)",
            entityType = "emergency"
        )
    } else if (emgBig < BigInteger.ZERO) {
        addFinding(
            categoryId = "EMERGENCY",
            code = "EMERGENCY_NEGATIVE",
            severity = HealthSeverity.CRITICAL,
            summary = "当前应急金余额为负 ($emgBig 分)",
            entityType = "emergency"
        )
    }
    var runningEmg = BigInteger.valueOf(data.emergency.initialBalanceCents)
    for (ev in data.emergency.events.filter { it.at >= data.emergency.initialAt }.sortedBy { it.at }) {
        runningEmg = runningEmg.add(BigInteger.valueOf(ev.amountCents))
        if (runningEmg < BigInteger.ZERO) {
            addFinding(
                categoryId = "EMERGENCY",
                code = "EMERGENCY_HISTORICAL_NEGATIVE",
                severity = HealthSeverity.WARNING,
                summary = "应急金在历史事件 #${ev.id} (${ev.type}) 后一度为负 ($runningEmg 分)",
                entityType = "emergency_event",
                entityId = ev.id
            )
            break
        }
    }

    // 5. 固定支出一致性 (T1/T2)
    for (fc in data.fixedCosts) {
        if (fc.paidCents < 0L) {
            addFinding(
                categoryId = "FIXED_COST",
                code = "FIXED_COST_NEGATIVE_PAID",
                severity = HealthSeverity.CRITICAL,
                summary = "固定支出 #${fc.id} (${fc.name}) paidCents 为负 (${fc.paidCents})",
                entityType = "fixed_cost",
                entityId = fc.id
            )
        }
        if (fc.status == FixedCostStatus.PAID && fc.paidAt == null && fc.paidTxId == null && fc.paidCents > 0L) {
            addFinding(
                categoryId = "FIXED_COST",
                code = "FIXED_COST_STALE_PAID_STATUS",
                severity = HealthSeverity.CRITICAL,
                summary = "固定支出 #${fc.id} (${fc.name}) 支付链接已清空但状态仍为 PAID 且 paidCents=${fc.paidCents}",
                entityType = "fixed_cost",
                entityId = fc.id
            )
        }
    }

    // 6. 信用账本守恒、义务边界与还款分配一致性 (C1-C19)
    val creditInputs = loadCreditInputs(now)
    val creditResult = try {
        CreditEngine.evaluate(creditInputs)
    } catch (e: ArithmeticException) {
        addFinding(
            categoryId = "CREDIT",
            code = "LEDGER_ARITHMETIC_OVERFLOW",
            severity = HealthSeverity.CRITICAL,
            summary = "信用汇总计算超出 64 位安全范围：${e.message ?: "数值溢出"}",
            entityType = "account"
        )
        null
    }
    for (p in creditResult?.products.orEmpty()) {
        if (p.deltaCents != 0L) {
            addFinding(
                categoryId = "CREDIT",
                code = "CREDIT_DELTA_NONZERO",
                severity = if (p.dataComplete) HealthSeverity.CRITICAL else HealthSeverity.WARNING,
                summary = "信用账户 #${p.accountId} (${p.name}) 差额 Δ=${p.deltaCents} 分 (D=${p.debtCents}, A=${p.unallocatedCents}, O=${p.obligationCents}, U=${p.unbilledCents})",
                entityType = "account",
                entityId = p.accountId
            )
        }
        if (p.debtCents > 0L && p.prepaidCents > 0L) {
            addFinding(
                categoryId = "CREDIT",
                code = "CREDIT_DEBT_AND_PREPAID_BOTH_POSITIVE",
                severity = HealthSeverity.CRITICAL,
                summary = "信用账户 #${p.accountId} (${p.name}) 同时存在正欠款与正溢缴",
                entityType = "account",
                entityId = p.accountId
            )
        }
        if (p.unallocatedCents > p.obligationCents + p.unbilledCents) {
            addFinding(
                categoryId = "CREDIT",
                code = "CREDIT_UNALLOCATED_EXCEEDS_OBLIGATIONS",
                severity = HealthSeverity.CRITICAL,
                summary = "信用账户 #${p.accountId} (${p.name}) 未分配信用 A=${p.unallocatedCents} 超过 O+U=${p.obligationCents + p.unbilledCents}",
                entityType = "account",
                entityId = p.accountId
            )
        }
    }
    for (bs in creditResult?.bills.orEmpty()) {
        if (bs.bill.status != CreditBillStatus.VOIDED) {
            if (bs.bill.paidCents < 0L || bs.bill.paidCents > bs.effectiveDueCents) {
                addFinding(
                    categoryId = "CREDIT",
                    code = "CREDIT_BILL_PAID_OUT_OF_BOUNDS",
                    severity = HealthSeverity.CRITICAL,
                    summary = "账单 #${bs.bill.id} 已还 ${bs.bill.paidCents} 超出有效应还 ${bs.effectiveDueCents}",
                    entityType = "credit_bill",
                    entityId = bs.bill.id
                )
            }
        }
    }
    for (ps in creditResult?.periods.orEmpty()) {
        if (ps.period.status != InstallmentPeriodStatus.VOIDED) {
            if (ps.period.totalDueCents <= 0L) {
                addFinding(
                    categoryId = "CREDIT",
                    code = "CREDIT_PERIOD_NON_POSITIVE_DUE",
                    severity = HealthSeverity.WARNING,
                    summary = "分期期次 #${ps.period.id} 应还金额为 ${ps.period.totalDueCents}",
                    entityType = "credit_period",
                    entityId = ps.period.id
                )
            }
            if (ps.period.paidCents < 0L || ps.period.paidCents > ps.effectiveDueCents) {
                addFinding(
                    categoryId = "CREDIT",
                    code = "CREDIT_PERIOD_PAID_OUT_OF_BOUNDS",
                    severity = HealthSeverity.CRITICAL,
                    summary = "分期期次 #${ps.period.id} 已还 ${ps.period.paidCents} 超出有效应还 ${ps.effectiveDueCents}",
                    entityType = "credit_period",
                    entityId = ps.period.id
                )
            }
        }
    }
    val creditAccountIds = data.accounts.filter { it.kind == AccountKind.CREDIT }.map { it.id }.toSet()
    val reversedRepaymentIds = data.transactions
        .filter { it.status == TxStatus.POSTED && it.reversalOfTxId != null }
        .mapNotNull { it.reversalOfTxId }
        .toSet()
    val activeAllocsByTx = creditInputs.allocations
        .filter { it.status == CreditRecordStatus.ACTIVE }
        .groupBy { it.txId }
    for (tx in data.transactions) {
        if (tx.type != TxType.REPAYMENT || tx.status != TxStatus.POSTED || tx.historicalOnly) continue
        val creditLeg = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }
        if (creditLeg == null || creditLeg.accountId !in creditAccountIds) continue
        val activeSum = activeAllocsByTx[tx.id].orEmpty().sumExactBigOf { it.amountCents }
        if (tx.reversalOfTxId != null || tx.id in reversedRepaymentIds) {
            if (activeSum != BigInteger.ZERO) {
                addFinding(
                    categoryId = "CREDIT",
                    code = "REVERSED_REPAYMENT_HAS_ACTIVE_ALLOCS",
                    severity = HealthSeverity.CRITICAL,
                    summary = "已撤销或冲销还款 #${tx.id} 存在活动分配合计 $activeSum 分",
                    entityType = "transaction",
                    entityId = tx.id
                )
            }
        } else if (activeSum != BigInteger.valueOf(tx.amountCents)) {
            addFinding(
                categoryId = "CREDIT",
                code = "REPAYMENT_ALLOC_SUM_MISMATCH",
                severity = HealthSeverity.CRITICAL,
                summary = "还款 #${tx.id} 活动分配合计 $activeSum 与还款金额 ${tx.amountCents} 不一致",
                entityType = "transaction",
                entityId = tx.id
            )
        }
    }

    // 7. 临时预留边界检查 (B7)
    val rawTemp = db.appMetaDao().get(META_TEMP_RESERVES)
    if (!rawTemp.isNullOrBlank()) {
        runCatching {
            val arr = JSONArray(rawTemp)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optLong("id", 0L)
                val amt = o.optLong("amountCents", 0L)
                val settled = o.optLong("settledCents", 0L)
                if (amt <= 0L || settled < 0L || settled > amt) {
                    addFinding(
                        categoryId = "TEMP_RESERVE",
                        code = "TEMP_RESERVE_OUT_OF_BOUNDS",
                        severity = HealthSeverity.CRITICAL,
                        summary = "临时预留 #$id 已核销 $settled 超出总额 $amt",
                        entityType = "temp_reserve",
                        entityId = id
                    )
                }
            }
        }.onFailure {
            addFinding(
                categoryId = "TEMP_RESERVE",
                code = "TEMP_RESERVE_CORRUPT_JSON",
                severity = HealthSeverity.WARNING,
                summary = "临时预留元数据 JSON 格式异常",
                entityType = "app_meta"
            )
        }
    }

    // 8. 跨表引用完整性 (external_refs, pending_events)
    for (ref in db.externalRefDao().getAll()) {
        if (ref.txId !in txById) {
            addFinding(
                categoryId = "REFERENCES",
                code = "EXTERNAL_REF_DANGLING_TX",
                severity = HealthSeverity.WARNING,
                summary = "外部引用 #${ref.id} (${ref.sourceSystem}) 指向不存在的交易 #${ref.txId}",
                entityType = "external_ref",
                entityId = ref.id
            )
        }
    }
    for (p in db.pendingDao().getAll()) {
        if (p.status == PendingStatus.CONFIRMED.name && p.resolvedTxId != null && p.resolvedTxId !in txById) {
            addFinding(
                categoryId = "REFERENCES",
                code = "PENDING_DANGLING_RESOLVED_TX",
                severity = HealthSeverity.WARNING,
                summary = "已确认待办 #${p.id} 指向不存在的交易 #${p.resolvedTxId}",
                entityType = "pending_event",
                entityId = p.id
            )
        }
    }

    // 9. 预算引擎守恒验证 (B1-B5；仅在活动周期 ACTIVE / ESTIMATED 下校核，避免周期已结束 CYCLE_ENDED 误报)
    val activeCycle = db.cycleDao().latestActive()?.toDomain()
    if (activeCycle != null) {
        val snap = try {
            CashflowBudgetEngine.evaluate(
                CashflowBudgetEngine.Inputs(
                    accounts = data.accounts,
                    snapshots = data.snapshots,
                    transactions = calendar.budgetTransactions(),
                    emergency = data.emergency,
                    fixedCosts = calendar.budgetRows(data.fixedCosts,activeCycle,zone),
                    cycle = activeCycle,
                    credit = creditInputs,
                    forward = data.preferences.context(calendar),
                    tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)),
                    now = now,
                    zone = zone
                )
            )
        } catch (e: ArithmeticException) {
            addFinding(
                categoryId = "BUDGET",
                code = "LEDGER_ARITHMETIC_OVERFLOW",
                severity = HealthSeverity.CRITICAL,
                summary = "预算汇总计算超出 64 位安全范围：${e.message ?: "数值溢出"}",
                entityType = "budget_cycle",
                entityId = activeCycle.id
            )
            null
        }
        if (snap != null && (snap.status == BudgetStatus.ACTIVE || snap.status == BudgetStatus.ESTIMATED)) {
            if (snap.m6AvailableCents != snap.cashCents - snap.m6ReservedCents) {
                addFinding(
                    categoryId = "BUDGET",
                    code = "BUDGET_AVAILABLE_CONSERVATION",
                    severity = HealthSeverity.CRITICAL,
                    summary = "预算可用资金不守恒：m6Available=${snap.m6AvailableCents} != cash(${snap.cashCents}) - reserved(${snap.m6ReservedCents})",
                    entityType = "budget_cycle",
                    entityId = activeCycle.id
                )
            }
            if (snap.daysLeft > 0 && snap.m6TodayRemainingCents != snap.m6ReferenceQuotaCents - (snap.forward?.charge?.today ?: snap.m6TodaySpentCents)) {
                addFinding(
                    categoryId = "BUDGET",
                    code = "BUDGET_REMAINING_CONSERVATION",
                    severity = HealthSeverity.CRITICAL,
                    summary = "今日剩余不守恒：${snap.m6TodayRemainingCents} != ${snap.m6ReferenceQuotaCents} - ${(snap.forward?.charge?.today ?: snap.m6TodaySpentCents)}",
                    entityType = "budget_cycle",
                    entityId = activeCycle.id
                )
            }
        }
    }

    val categoryDefs = listOf(
        Triple("SNAPSHOTS", "余额快照消歧", "检查各账户同时间戳快照冲突与最新快照口径"),
        Triple("TX_STRUCTURE", "交易分录与金额边界", "核验分录借贷平衡、大数精确求和、账户引用与时间异常"),
        Triple("CASH_REFUND", "现金退款与分桶守恒", "核验累计退款上限及日常/应急/固定分摊桶不透支"),
        Triple("EMERGENCY", "应急金余额与轨迹", "核验当前与历史应急金余额非负"),
        Triple("FIXED_COST", "固定支出与预留状态", "核验固定支出已付金额、支付链接与预留状态一致"),
        Triple("CREDIT", "信用 Δ、账单、分期与还款", "逐产品核验 Δ=0、欠款/溢缴互斥、账单期次边界与还款分配"),
        Triple("TEMP_RESERVE", "临时预留边界", "核验临时预留已核销金额未超出预留总额"),
        Triple("REFERENCES", "外部导入与待办引用", "核验导入外部引用与已确认待办关联交易存在"),
        Triple("BUDGET", "预算参考池守恒", "核验活动周期可用资金、预留与今日参考额度守恒")
    )
    val findingsByCat = findings.groupBy { it.categoryId }
    val categories = categoryDefs.map { (id, title, desc) ->
        val list = findingsByCat[id].orEmpty()
        val status = when {
            list.any { it.severity == HealthSeverity.CRITICAL } -> HealthCheckStatus.CRITICAL
            list.isNotEmpty() -> HealthCheckStatus.WARNING
            else -> HealthCheckStatus.PASSED
        }
        HealthCheckCategory(id = id, title = title, description = desc, status = status, issueCount = list.size)
    }

    return LedgerHealthReport(
        checkedAt = now,
        accountCount = data.accounts.size,
        transactionCount = data.transactions.size,
        findings = findings,
        categories = categories
    )
}
