package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.app.data.MonertiaRepository.Companion.META_COVERAGE_DAYS
import com.monertia.app.data.MonertiaRepository.Companion.META_CREDIT_COMPLETENESS
import com.monertia.app.data.MonertiaRepository.Companion.META_NEXT_INCOME_DATE
import com.monertia.app.data.MonertiaRepository.Companion.META_OVERVIEW_CONFIRMED
import com.monertia.core.credit.CreditEngine
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.time.LocalDate

/**
 * M2 信用业务写路径。所有方法在 Room 事务内执行；账务结果统一由 CreditEngine 重算。
 * 约束：不物理删除；原金额不被退款改写；P 只由完整信用消费的负记账消耗；
 * A = 活动 UNALLOCATED 还款分配 + 活动 UNALLOCATED_REFUND 调整。
 */

internal const val AUDIT_CREDIT = "credit"
internal const val AUDIT_CREDIT_SCOPE = "credit"

internal suspend fun MonertiaRepository.creditEngineAt(now: Long): CreditEngineResult =
    CreditEngine.evaluate(loadCreditInputs(now))

// ------------------------------------------------------------- 产品/完整性/设置

suspend fun MonertiaRepository.addCreditProduct(
    name: String,
    productType: CreditProductType = CreditProductType.CUSTOM,
    debtCents: Long = 0,
    prepaidCents: Long = 0,
    statementDay: Int? = null,
    repaymentDay: Int? = null,
    now: Long = System.currentTimeMillis()
): Long {
    val id = db.withTransaction {
        insertCreditProduct(name, productType, debtCents, prepaidCents, statementDay, repaymentDay, now)
    }
    refresh(now)
    return id
}

/** 新产品和它的首份排期必须共同提交。写入失败时外层事务同时回滚欠款和确认状态。 */
internal suspend fun MonertiaRepository.createScheduledProduct(
    name: String, type: CreditProductType, total: Long, dueDay: Int, rows: List<ScheduleImportRow>,
    title: String, actions: Map<String, ScanDiffAction>, now: Long
): Pair<Long, ScheduleImportResult> {
    val created = db.withTransaction {
        val id = insertCreditProduct(name, type, total, 0L, null, dueDay, now)
        val validated = m6ValidateSchedule(id, total, rows, title, dueDay)
        val result = importScheduleV2InTx(id, total, validated, actions, now)
        check(!result.conflict && !result.duplicate && !result.noWrite) {
            "排期未能写入，未新增信用账户或欠款。请重新核对。"
        }
        id to result
    }
    refreshWithReason("导入月度排期", now)
    return created
}

internal suspend fun MonertiaRepository.creditHeadTime(now: Long): Long {
    val maxTx = db.transactionDao().getAll().maxOfOrNull { it.occurredAt } ?: 0L
    val maxSnap = db.snapshotDao().getAll().maxOfOrNull { it.asOf } ?: 0L
    return maxOf(now, maxTx, maxSnap)
}

internal suspend fun MonertiaRepository.insertCreditProduct(
    name: String, productType: CreditProductType, debtCents: Long, prepaidCents: Long,
    statementDay: Int?, repaymentDay: Int?, now: Long
): Long {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "信用产品名称不能为空" }
    require(debtCents >= 0 && prepaidCents >= 0) { "金额不能为负" }
    SafeMoneyMath.requireWithinCeiling(debtCents, "初始信用欠款")
    SafeMoneyMath.requireWithinCeiling(prepaidCents, "初始信用溢缴")
    require(debtCents == 0L || prepaidCents == 0L) { "欠款与溢缴不能同时大于 0" }
    val existing = db.accountDao().getAll()
    require(existing.none { it.name == trimmed }) { "已有同名账户" }
    val accountId = db.accountDao().insert(
        AccountEntity(
            name = trimmed, kind = AccountKind.CREDIT.name, accountType = "CREDIT", createdAt = now
        )
    )
    db.creditProfileDao().insert(
        CreditProfileEntity(
            accountId = accountId, productType = productType.name, displayName = trimmed,
            statementDay = statementDay, repaymentDay = repaymentDay, legacy = false,
            createdAt = now, updatedAt = now
        )
    )
    db.snapshotDao().insert(
        BalanceSnapshotEntity(
            // 初始快照早于同毫秒创建的首笔消费；否则同日操作会被余额重建跳过。
            accountId = accountId, asOf = maxOf(0L, now - 1), balanceCents = prepaidCents - debtCents,
            reason = SnapshotReason.INITIAL.name,
            note = "信用产品初始：欠款 $debtCents / 溢缴 $prepaidCents", createdAt = now
        )
    )
    // 新增产品重置确认；有欠款/溢缴/零余额均需重新确认。
    setMeta(META_OVERVIEW_CONFIRMED, "false")
    setMeta(META_CREDIT_COMPLETENESS, CreditState.INCOMPLETE.name)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
            entityId = accountId,
            detail = "add credit product $trimmed type=${productType.name} debt=$debtCents prepaid=$prepaidCents"
        )
    )
    return accountId
}

suspend fun MonertiaRepository.confirmCreditOverview(now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val engine = creditEngineAt(now)
        require(engine.hasCreditAccounts) { "还没有信用产品；如无信用负债请使用“我没有信用负债”" }
        setMeta(META_OVERVIEW_CONFIRMED, "true")
        if (engine.dataComplete) {
            setMeta(META_CREDIT_COMPLETENESS, CreditState.COMPLETE.name)
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                    detail = "confirm credit overview complete (all products delta=0)"
                )
            )
        } else {
            // 确认不能覆盖 Δ≠0/缺 profile/缺到期日；状态仍由引擎推导为 INCOMPLETE/LEGACY。
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                    detail = "confirm overview attempted; data still incomplete; delta=${engine.totals.deltaCents}"
                )
            )
        }
    }
    refreshWithReason("修改近期还款范围", now)
}

suspend fun MonertiaRepository.setCoverageDays(days: Int, now: Long = System.currentTimeMillis()) {
    // 30/60/90 为界面可选项；保留 7 天以兼容旧接口/旧测试。
    require(days in setOf(7, 30, 60, 90)) { "应还预留范围只支持 7/30/60/90 天" }
    db.withTransaction {
        setMeta(META_COVERAGE_DAYS, days.toString())
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                detail = "应还预留范围=${days}天；重算今日参考额度"
            )
        )
    }
    refreshWithReason("修改应还预留范围", now)
}

suspend fun MonertiaRepository.setNextIncomeDate(epochDay: Long?, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        if (epochDay == null) {
            db.appMetaDao().upsert(AppMetaEntity(META_NEXT_INCOME_DATE, ""))
        } else {
            setMeta(META_NEXT_INCOME_DATE, epochDay.toString())
        }
        recreatePlan(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                detail = "nextIncomeDate=$epochDay; recalculated today"
            )
        )
    }
    refresh(now)
}

// ------------------------------------------------------------- 信用消费

internal suspend fun MonertiaRepository.prepaidAt(creditAccountId: Long, at: Long): Long {
    val accounts = db.accountDao().getAll().map { it.toDomain() }
    val snapshots = db.snapshotDao().getAll().map { it.toDomain() }
    val txEntities = db.transactionDao().getAll()
    val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
    val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
    val txs = txEntities.map { it.toDomain(postings[it.id].orEmpty(), allocations[it.id].orEmpty()) }
    val net = LedgerEngine.balanceAt(creditAccountId, snapshots, txs, at)
    return maxOf(0L, net)
}

suspend fun MonertiaRepository.recordCreditExpense(
    creditAccountId: Long,
    amountCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    merchant: String? = null,
    channel: String? = null,
    category: String? = null,
    note: String = "",
    now: Long = System.currentTimeMillis(),
    necessary: Boolean = false
): Long {
    require(amountCents > 0) { "金额必须大于 0" }
    val txId = db.withTransaction {
        val account = db.accountDao().getById(creditAccountId) ?: error("信用账户不存在")
        require(account.kind == AccountKind.CREDIT.name) { "只能记到信用账户" }
        applyUnallocatedAuto(creditAccountId, now)
        val prepaid = minOf(amountCents, prepaidAt(creditAccountId, occurredAt))
        val tx = Transactions.creditExpense(
            amountCents = amountCents, creditAccountId = creditAccountId,
            prepaidAppliedCents = prepaid, occurredAt = occurredAt,
            merchant = merchant, channel = channel, category = category,
            note = note, source = TxSource.MANUAL
        )
        val id = persistTransaction(tx)
        if (necessary) markNecessary(id)
        auditCreate(id, "credit expense amount=$amountCents prepaid=$prepaid", occurredAt)
        id
    }
    refresh(now)
    return txId
}

suspend fun MonertiaRepository.recordCreditExpenseWithPlan(
    creditAccountId: Long,
    principalCents: Long,
    feeCents: Long = 0,
    totalPeriods: Int,
    firstDueEpochDay: Long,
    occurredAt: Long = System.currentTimeMillis(),
    title: String = "分期消费",
    merchant: String? = null,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
): Long {
    require(principalCents > 0) { "本金必须大于 0" }
    require(feeCents >= 0) { "手续费不能为负" }
    SafeMoneyMath.requireWithinCeiling(principalCents, "分期本金")
    SafeMoneyMath.requireWithinCeiling(feeCents, "分期手续费")
    SafeMoneyMath.requireWithinCeiling(SafeMoneyMath.addExact(principalCents, feeCents), "分期总金额")
    require(totalPeriods in 1..120) { "期数需为 1–120" }
    val txId = db.withTransaction {
        checkInstallmentReview(reviewed, creditAccountId, now, occurredAt)
        createInstallmentPurchaseTx(
            creditAccountId, principalCents, feeCents, totalPeriods, firstDueEpochDay,
            occurredAt, title, merchant, now, reviewed
        )
    }
    refresh(now)
    return txId
}

/** 新购分期（本金+手续费一笔消费交易）；若溢缴全额覆盖则只记消费不建 plan。 */
private suspend fun MonertiaRepository.createInstallmentPurchaseTx(
    creditAccountId: Long,
    principalCents: Long,
    feeCents: Long,
    totalPeriods: Int,
    firstDueEpochDay: Long,
    occurredAt: Long,
    title: String,
    merchant: String?,
    now: Long,
    reviewed: InstallmentReviewBasis?
): Long {
    val account = db.accountDao().getById(creditAccountId) ?: error("信用账户不存在")
    require(account.kind == AccountKind.CREDIT.name && !account.archived) { "请选择在用信用账户" }
    applyUnallocatedAuto(creditAccountId, now)
    val gross = principalCents + feeCents
    val prepaid = minOf(gross, prepaidAt(creditAccountId, occurredAt))
    require(reviewed == null || prepaid == minOf(gross, reviewed.product.prepaidCents)) {
        "溢缴抵扣已变化，请重新预览"
    }
    require(gross == prepaid || gross - prepaid >= totalPeriods) { "抵扣后每期至少需要 0.01 元" }
    val tx = Transactions.creditExpense(
        amountCents = gross, creditAccountId = creditAccountId, prepaidAppliedCents = prepaid,
        occurredAt = occurredAt, merchant = merchant, note = "分期：$title",
        source = TxSource.MANUAL
    )
    val txId = persistTransaction(tx)
    val totalDue = gross - prepaid
    if (totalDue > 0) {
        val planId = db.creditPlanDao().insert(
            CreditInstallmentPlanEntity(
                creditAccountId = creditAccountId, purchaseTxId = txId, title = title,
                principalCents = principalCents, feeTotalCents = feeCents,
                prepaidAppliedCents = prepaid, totalDueCents = totalDue,
                totalPeriods = totalPeriods, startEpochDay = TimeX.epochDay(occurredAt, zone),
                legacy = false, status = InstallmentPlanStatus.ACTIVE.name,
                createdAt = now, updatedAt = now
            )
        )
        val amounts = splitEven(totalDue, totalPeriods)
        val periods = amounts.mapIndexed { index, amount ->
            CreditInstallmentPeriodEntity(
                planId = planId, creditAccountId = creditAccountId, periodIndex = index + 1,
                dueDate = LocalDate.ofEpochDay(firstDueEpochDay).plusMonths(index.toLong()).toEpochDay(),
                totalDueCents = amount, paidCents = 0, status = InstallmentPeriodStatus.PENDING.name,
                createdAt = now, updatedAt = now
            )
        }
        db.creditPeriodDao().insertAll(periods)
    }
    auditCreate(txId, "credit installment principal=$principalCents fee=$feeCents prepaid=$prepaid periods=$totalPeriods", occurredAt)
    return txId
}

internal fun splitEven(total: Long, count: Int): List<Long> {
    require(count >= 1 && total >= 0)
    val base = total / count
    val remainder = total % count
    return List(count) { index -> base + if (index == count - 1) remainder else 0L }
}

// ------------------------------------------------------------- 还款

data class RepaymentAllocationRequest(
    val billId: Long? = null,
    val periodId: Long? = null,
    val kind: RepaymentAllocationKind,
    val amountCents: Long
)

data class RepaymentReview(val product: CreditProductState, val account: AccountView)

/** Form previews are bound to one local day and one live credit product. */
data class InstallmentReviewBasis(val product: CreditProductState, val day: Long)

internal suspend fun MonertiaRepository.checkInstallmentReview(
    reviewed: InstallmentReviewBasis?, productId: Long, now: Long, occurredAt: Long? = null
) {
    if (reviewed == null) return
    val input = loadCreditInputs(now)
    if (occurredAt != null) require(occurredAt <= now && input.snapshots.none {
        it.accountId == productId && it.asOf >= occurredAt
    }) { "消费时间已被余额核对覆盖，请重新记录" }
    require(input.todayEpochDay == reviewed.day && input.accounts.any {
        it.id == productId && it.kind == AccountKind.CREDIT && !it.archived
    } && CreditEngine.evaluate(input).products.singleOrNull { it.accountId == productId } == reviewed.product) {
        "分期或产品已变化，请重新核对"
    }
    require(input.snapshots.none { it.accountId == productId && it.asOf > now } &&
        input.transactions.none { tx -> tx.status == TxStatus.POSTED && tx.occurredAt > now &&
            tx.postings.any { it.accountId == productId } }) { "该产品有未来记录，请先核对日期" }
}

/** 校验交互预览。只对会影响这笔还款的产品或付款账户执行未来时间检查。 */
internal suspend fun MonertiaRepository.reviewRepayment(
    creditId: Long, cashId: Long, amount: Long, occurredAt: Long, now: Long,
    reviewed: RepaymentReview, returning: Long = 0L
): CreditProductState {
    val input = loadCreditInputs(now)
    val account = input.accounts.firstOrNull { it.id == cashId && it.kind == AccountKind.CASH && !it.archived }
    val balance = LedgerEngine.balanceAt(cashId, input.snapshots, input.transactions, now)
    require(account != null && account.id == reviewed.account.id && account.name == reviewed.account.name &&
        balance == reviewed.account.balanceCents && SafeMoneyMath.addExact(balance, returning) >= amount) {
        "付款账户已变化，请重新核对余额"
    }
    require(occurredAt <= now && input.snapshots.none { it.accountId == cashId && it.asOf >= occurredAt }) {
        "还款时间已被余额核对覆盖，请重新记录"
    }
    val product = CreditEngine.evaluate(input).products.firstOrNull { it.accountId == creditId }
    require(product != null && product == reviewed.product) { "信用产品或应还已变化，请重新核对" }
    // 分配引擎会看到最新记账时点，不能拿将来才发生的本产品债务冲减本次还款。
    require(input.snapshots.none { it.accountId == creditId && it.asOf > now } &&
        input.transactions.none { tx -> tx.status == TxStatus.POSTED && tx.occurredAt > now &&
            tx.postings.any { it.accountId == creditId } }) { "该产品有未来记录，请先核对日期" }
    require(input.snapshots.none { it.accountId == creditId && it.asOf >= occurredAt }) {
        "还款时间已被信用余额核对覆盖，请重新记录"
    }
    return product
}

suspend fun MonertiaRepository.recordCreditRepayment(
    creditAccountId: Long,
    cashAccountId: Long,
    amountCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    autoAllocate: Boolean = true,
    allocations: List<RepaymentAllocationRequest>? = null,
    note: String = "",
    /** M3：默认只自动分配到逾期 + 近期还款范围；提前还到未来必须显式开启。 */
    includeFuture: Boolean = false,
    now: Long = System.currentTimeMillis(),
    reviewed: RepaymentReview? = null
): Long {
    return try {
        recordCreditRepaymentInternal(
            creditAccountId, cashAccountId, amountCents, occurredAt, autoAllocate, allocations, note, includeFuture, now, reviewed
        )
    } catch (e: Exception) {
        // 失败不产生分录/分配/预算变化；只追加失败审计（CR-35）。
        runCatching {
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.REPAY.name, entityType = "credit_repayment_failed",
                    entityId = 0L,
                    detail = "failed repayment product=$creditAccountId amount=$amountCents reason=${e.message ?: e::class.simpleName}"
                )
            )
        }
        throw e
    }
}

private suspend fun MonertiaRepository.recordCreditRepaymentInternal(
    creditAccountId: Long,
    cashAccountId: Long,
    amountCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    autoAllocate: Boolean = true,
    allocations: List<RepaymentAllocationRequest>? = null,
    note: String = "",
    includeFuture: Boolean = false,
    now: Long = System.currentTimeMillis(),
    reviewed: RepaymentReview? = null
): Long {
    val txId = db.withTransaction {
        // Interactive repayment must still match the displayed account, credit product and obligations.
        // Historical posting and atomic replacement use their existing cut-off rules.
        if (reviewed != null) {
            val product = reviewRepayment(creditAccountId, cashAccountId, amountCents, occurredAt, now, reviewed)
            if (allocations != null) require(amountCents <= product.debtCents) { "还款金额超过当前待还" }
        }
        recordCreditRepaymentInTx(
            creditAccountId, cashAccountId, amountCents, occurredAt, autoAllocate, allocations, note, includeFuture, now
        )
    }
    refresh(now)
    return txId
}

/**
 * 还款写入事务体：不自行开启事务，也不调用 refresh。
 * 供 [recordCreditRepayment] 与「撤销并重记」原子操作在同一事务内复用，保证两条路径的成功结果一致。
 */
internal suspend fun MonertiaRepository.recordCreditRepaymentInTx(
    creditAccountId: Long,
    cashAccountId: Long,
    amountCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    autoAllocate: Boolean = true,
    allocations: List<RepaymentAllocationRequest>? = null,
    note: String = "",
    includeFuture: Boolean = false,
    now: Long = System.currentTimeMillis()
): Long {
    require(amountCents > 0) { "还款金额必须大于 0" }
    val cash = db.accountDao().getById(cashAccountId) ?: error("现金账户不存在")
    require(cash.kind == AccountKind.CASH.name) { "扣款账户必须是现金账户" }
    val credit = db.accountDao().getById(creditAccountId) ?: error("信用账户不存在")
    require(credit.kind == AccountKind.CREDIT.name) { "还款目标必须是信用账户" }
    // 先自动应用已有 A（还款/退款未分配信用），避免叠加失衡。
    val evalAt = creditHeadTime(now)
    applyUnallocatedAuto(creditAccountId, evalAt)
    val engine = creditEngineAt(evalAt)
    val debtBefore = engine.products.firstOrNull { it.accountId == creditAccountId }?.debtCents ?: 0L
    val debtReduction = minOf(amountCents, debtBefore)
    val extra = amountCents - debtReduction
    val tx = Transactions.repayment(amountCents, cashAccountId, creditAccountId, occurredAt, note)
        .copy(fundingStatus = FundingStatus.NOT_APPLICABLE)
    val id = persistTransaction(tx)
    val allocs = mutableListOf<CreditRepaymentAllocationEntity>()
    var allocated = 0L
    if (allocations != null) {
        var remaining = debtReduction
        for (request in allocations) {
            require(request.amountCents > 0) { "分配合计必须为正" }
            require(request.kind != RepaymentAllocationKind.EXTRA) { "EXTRA 由系统按超出债务自动生成，不能手工指定" }
            val take = minOf(request.amountCents, remaining)
            require(take > 0 || request.amountCents == 0L) { "分配合计超过可分配金额（债务减少 $debtReduction）" }
            if (take > 0) {
                applyRepaymentAllocationRow(
                    id, creditAccountId, request.kind, request.billId, request.periodId, take, now, allocs
                )
                remaining -= take
                allocated += take
            }
        }
        require(remaining == 0L) { "手工分配合计不足：还有 ${Money.format(remaining)} 需分配或归为未分配" }
    } else if (autoAllocate) {
        allocated = autoAllocateRepayment(id, creditAccountId, debtReduction, now, allocs, includeFuture)
    }
    val unallocated = debtReduction - allocated
    if (unallocated > 0) {
        allocs.add(
            CreditRepaymentAllocationEntity(
                txId = id, amountCents = unallocated, kind = RepaymentAllocationKind.UNALLOCATED.name,
                status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
            )
        )
    }
    if (extra > 0) {
        allocs.add(
            CreditRepaymentAllocationEntity(
                txId = id, amountCents = extra, kind = RepaymentAllocationKind.EXTRA.name,
                status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
            )
        )
    }
    if (allocs.isNotEmpty()) db.creditAllocationDao().insertAll(allocs)
    require(allocs.sumExactOf { it.amountCents } == amountCents) {
        "还款分配不完整：${allocs.sumExactOf { it.amountCents }} != $amountCents"
    }
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.REPAY.name, entityType = "credit_repayment",
            entityId = id, detail = "amount=$amountCents debtReduction=$debtReduction extra=$extra allocated=$allocated unallocated=$unallocated"
        )
    )
    return id
}

internal suspend fun MonertiaRepository.applyRepaymentAllocationRow(
    txId: Long,
    productId: Long,
    kind: RepaymentAllocationKind,
    billId: Long?,
    periodId: Long?,
    amountCents: Long,
    now: Long,
    out: MutableList<CreditRepaymentAllocationEntity>
) {
    when (kind) {
        RepaymentAllocationKind.BILL -> {
            val bill = billId?.let { db.creditBillDao().getById(it) } ?: error("账单不存在")
            require(bill.creditAccountId == productId) { "账单不属于该信用产品" }
            require(bill.status != CreditBillStatus.VOIDED.name) { "已作废账单不能分配" }
            val adjustment = activeBillAdjustment(bill.id)
            val effective = maxOf(0L, bill.billAmountCents - adjustment)
            require(SafeMoneyMath.addExact(bill.paidCents, amountCents) <= effective) { "还款分配超过账单未还金额" }
            db.creditBillDao().update(
                bill.copy(
                    paidCents = SafeMoneyMath.addExact(bill.paidCents, amountCents), paidAt = now, updatedAt = now
                )
            )
            out.add(
                CreditRepaymentAllocationEntity(
                    txId = txId, billId = bill.id, amountCents = amountCents,
                    kind = RepaymentAllocationKind.BILL.name, status = CreditRecordStatus.ACTIVE.name,
                    allocatedAt = now, createdAt = now
                )
            )
        }
        RepaymentAllocationKind.PERIOD -> {
            val period = periodId?.let { db.creditPeriodDao().getById(it) } ?: error("期次不存在")
            require(period.creditAccountId == productId) { "期次不属于该信用产品" }
            require(period.includedInBillId == null) { "已并入账单的期次不能直接分配还款" }
            val plan = db.creditPlanDao().getById(period.planId)
            require(plan?.status != InstallmentPlanStatus.VOIDED.name) { "已作废计划的期次不能分配" }
            val adjustment = activePeriodAdjustment(period.id)
            val effective = maxOf(0L, period.totalDueCents - adjustment)
            require(SafeMoneyMath.addExact(period.paidCents, amountCents) <= effective) { "还款分配超过期次未还金额" }
            db.creditPeriodDao().update(
                period.copy(paidCents = SafeMoneyMath.addExact(period.paidCents, amountCents), paidAt = now, updatedAt = now)
            )
            out.add(
                CreditRepaymentAllocationEntity(
                    txId = txId, periodId = period.id, amountCents = amountCents,
                    kind = RepaymentAllocationKind.PERIOD.name, status = CreditRecordStatus.ACTIVE.name,
                    allocatedAt = now, createdAt = now
                )
            )
        }
        RepaymentAllocationKind.UNALLOCATED -> {
            out.add(
                CreditRepaymentAllocationEntity(
                    txId = txId, amountCents = amountCents, kind = RepaymentAllocationKind.UNALLOCATED.name,
                    status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
                )
            )
        }
        RepaymentAllocationKind.EXTRA -> {
            out.add(
                CreditRepaymentAllocationEntity(
                    txId = txId, amountCents = amountCents, kind = RepaymentAllocationKind.EXTRA.name,
                    status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
                )
            )
        }
    }
}

internal data class OpenTarget(
    val billId: Long?,
    val periodId: Long?,
    val dueDate: Long,
    var outstanding: Long,
    val overdue: Boolean,
    val inWindow: Boolean
)

internal suspend fun MonertiaRepository.openTargets(
    productId: Long,
    now: Long,
    includeFuture: Boolean = false
): List<OpenTarget> {
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId } ?: return emptyList()
    return product.openTargets(includeFuture)
}

/** Shared by allocation, the confirmation preview and the individual refund picker. */
internal fun CreditProductState.openTargets(includeFuture: Boolean): List<OpenTarget> {
    val bills = bills.filter { it.outstandingCents > 0 && it.bill.status != CreditBillStatus.VOIDED }
        .map { OpenTarget(it.bill.id,null,it.bill.dueDate,it.outstandingCents,it.overdue,it.inWindow) }
    val parts = periods.filter {
        it.outstandingCents > 0 && !it.includedInBill && !it.needsReview &&
            it.period.status != InstallmentPeriodStatus.VOIDED
    }.map { OpenTarget(null,it.period.id,it.period.dueDate,it.outstandingCents,it.overdue,it.inWindow) }
    // 逾期账单、逾期期次、近期账单、近期期次、窗口外账单和期次。各组按原到期日排序。
    return (bills + parts).filter { includeFuture || it.inWindow }.sortedWith(compareBy<OpenTarget>(
        { if (it.overdue) 0 else if (it.inWindow) 1 else 2 }, { it.billId == null }, { it.dueDate }
    ))
}

private suspend fun MonertiaRepository.autoAllocateRepayment(
    txId: Long,
    productId: Long,
    amountCents: Long,
    now: Long,
    out: MutableList<CreditRepaymentAllocationEntity>,
    includeFuture: Boolean = false
): Long {
    var remaining = amountCents
    var allocated = 0L
    for (target in openTargets(productId, now, includeFuture)) {
        if (remaining <= 0) break
        val take = minOf(remaining, target.outstanding)
        if (take <= 0) continue
        applyRepaymentAllocationRow(
            txId, productId,
            if (target.billId != null) RepaymentAllocationKind.BILL else RepaymentAllocationKind.PERIOD,
            target.billId, target.periodId, take, now, out
        )
        remaining -= take
        allocated += take
    }
    return allocated
}

/** 自动应用 A（还款 UNALLOCATED + 退款 UNALLOCATED_REFUND）到当前未清义务。 */
internal suspend fun MonertiaRepository.applyUnallocatedAuto(productId: Long, now: Long, includeFuture: Boolean = false) {
    while (true) {
        val inputs = loadCreditInputs(now)
        val engine = CreditEngine.evaluate(inputs)
        val product = engine.products.firstOrNull { it.accountId == productId } ?: return
        val targets = openTargets(productId, now, includeFuture)
        if (targets.isEmpty()) return
        val repaymentRows = db.creditAllocationDao().getActive().filter {
            it.kind == RepaymentAllocationKind.UNALLOCATED.name &&
                allocationProductId(it) == productId
        }
        val refundRows = db.creditAdjustmentDao().getActive().filter {
            it.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND.name && it.creditAccountId == productId
        }
        if (repaymentRows.isEmpty() && refundRows.isEmpty()) return
        var changed = false
        val mutableTargets = targets.toMutableList()
        for (row in repaymentRows) {
            val target = mutableTargets.firstOrNull { it.outstanding > 0 } ?: break
            val take = minOf(row.amountCents, target.outstanding)
            if (take <= 0) continue
            val rowDomain = row.toDomain()
            db.creditAllocationDao().update(
                row.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now)
            )
            val out = mutableListOf<CreditRepaymentAllocationEntity>()
            applyRepaymentAllocationRow(
                row.txId, productId,
                if (target.billId != null) RepaymentAllocationKind.BILL else RepaymentAllocationKind.PERIOD,
                target.billId, target.periodId, take, now, out
            )
            out.forEach { db.creditAllocationDao().insert(it) }
            val rest = row.amountCents - take
            if (rest > 0) {
                db.creditAllocationDao().insert(
                    CreditRepaymentAllocationEntity(
                        txId = row.txId, amountCents = rest,
                        kind = RepaymentAllocationKind.UNALLOCATED.name,
                        status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
                    )
                )
            }
            target.outstanding -= take
            changed = true
        }
        for (row in refundRows) {
            val target = mutableTargets.firstOrNull { it.outstanding > 0 } ?: break
            val take = minOf(row.amountCents, target.outstanding)
            if (take <= 0) continue
            db.creditAdjustmentDao().update(row.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now))
            db.creditAdjustmentDao().insert(
                CreditObligationAdjustmentEntity(
                    creditAccountId = productId, planId = row.planId,
                    billId = target.billId, periodId = target.periodId,
                    kind = if (target.billId != null) ObligationAdjustmentKind.REFUND_BILL.name
                    else ObligationAdjustmentKind.REFUND_PERIOD.name,
                    amountCents = take, refundTxId = row.refundTxId,
                    status = CreditRecordStatus.ACTIVE.name,
                    note = "auto apply unallocated refund credit", createdAt = now
                )
            )
            target.outstanding -= take
            val rest = row.amountCents - take
            if (rest > 0) {
                db.creditAdjustmentDao().insert(
                    CreditObligationAdjustmentEntity(
                        creditAccountId = productId, planId = row.planId,
                        kind = ObligationAdjustmentKind.UNALLOCATED_REFUND.name,
                        amountCents = rest, refundTxId = row.refundTxId,
                        status = CreditRecordStatus.ACTIVE.name, note = row.note, createdAt = now
                    )
                )
            }
            changed = true
        }
        reconcileObligations(now)
        if (!changed) return
        if (mutableTargets.none { it.outstanding > 0 }) return
    }
}

/** UI 显式触发：将 A_unallocated 自动应用到当前未清义务。 */
suspend fun MonertiaRepository.applyUnallocatedNow(productId: Long, now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null) {
    db.withTransaction {
        checkInstallmentReview(reviewed,productId,now)
        applyUnallocatedAuto(productId, now)
    }
    refresh(now)
}

/** M3：显式把待分配款提前应用到未来义务（覆盖窗口外）；不改变默认自动分配规则。 */
suspend fun MonertiaRepository.applyUnallocatedToFutureNow(productId: Long, now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null) {
    db.withTransaction {
        checkInstallmentReview(reviewed,productId,now)
        applyUnallocatedAuto(productId, now, includeFuture = true)
    }
    refresh(now)
}

internal suspend fun MonertiaRepository.allocationProductId(allocation: CreditRepaymentAllocationEntity): Long? {
    return when (allocation.kind) {
        RepaymentAllocationKind.BILL.name -> allocation.billId?.let { db.creditBillDao().getById(it)?.creditAccountId }
        RepaymentAllocationKind.PERIOD.name -> allocation.periodId?.let { db.creditPeriodDao().getById(it)?.creditAccountId }
        else -> db.transactionDao().getById(allocation.txId)?.let { tx ->
            val postings = db.transactionDao().postingsFor(tx.id)
            postings.firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId
        }
    }
}

internal suspend fun MonertiaRepository.activeBillAdjustment(billId: Long): Long =
    db.creditAdjustmentDao().getActive().filter { it.billId == billId }.sumExactOf { it.amountCents }

internal suspend fun MonertiaRepository.activePeriodAdjustment(periodId: Long): Long =
    db.creditAdjustmentDao().getActive().filter { it.periodId == periodId }.sumExactOf { it.amountCents }

/** 从活动分配重算账单/期次 paidCents 与状态；用于撤销/重分配/重分配后保持一致性。 */
internal suspend fun MonertiaRepository.reconcileObligations(now: Long) {
    val active = db.creditAllocationDao().getActive()
    val activeByBill = active.filter { it.kind == RepaymentAllocationKind.BILL.name && it.billId != null }
        .groupBy { it.billId!! }
    val activeByPeriod = active.filter { it.kind == RepaymentAllocationKind.PERIOD.name && it.periodId != null }
        .groupBy { it.periodId!! }
    for (billEntity in db.creditBillDao().getAll()) {
        if (billEntity.status == CreditBillStatus.VOIDED.name) continue
        val rows = activeByBill[billEntity.id].orEmpty()
        val paid = rows.sumExactOf { it.amountCents }
        val effective = maxOf(0L, billEntity.billAmountCents - activeBillAdjustment(billEntity.id))
        check(paid <= effective) { "账单 ${billEntity.id} 已还金额超过有效应还" }
        val status = when {
            paid >= effective -> CreditBillStatus.PAID.name
            paid > 0 -> CreditBillStatus.PARTIAL.name
            else -> CreditBillStatus.OPEN.name
        }
        val paidAt = rows.maxOfOrNull { it.allocatedAt }
        db.creditBillDao().update(
            billEntity.copy(
                paidCents = paid, paidAt = paidAt, status = status, updatedAt = now
            )
        )
    }
    for (periodEntity in db.creditPeriodDao().getAll()) {
        if (periodEntity.status == InstallmentPeriodStatus.VOIDED.name) continue
        val rows = activeByPeriod[periodEntity.id].orEmpty()
        val paid = rows.sumExactOf { it.amountCents }
        val effective = maxOf(0L, periodEntity.totalDueCents - activePeriodAdjustment(periodEntity.id))
        check(paid <= effective) { "期次 ${periodEntity.id} 已还金额超过有效应还" }
        val status = when {
            paid >= effective -> InstallmentPeriodStatus.PAID.name
            paid > 0 -> InstallmentPeriodStatus.PARTIAL.name
            else -> InstallmentPeriodStatus.PENDING.name
        }
        val paidAt = rows.maxOfOrNull { it.allocatedAt }
        db.creditPeriodDao().update(
            periodEntity.copy(
                paidCents = paid, paidAt = paidAt, status = status, updatedAt = now
            )
        )
    }
}

/**
 * 为已经持久化的还款交易（通知/待确认路径）建立自动分配；
 * 必须在调用方事务内、且 tx 尚未有 credit_repayment_allocations。
 */
internal suspend fun MonertiaRepository.allocateExistingRepayment(
    txId: Long,
    creditAccountId: Long,
    amountCents: Long,
    now: Long
) {
    val existing = db.creditAllocationDao().getByTx(txId)
    if (existing.isNotEmpty()) return
    applyUnallocatedAuto(creditAccountId, now)
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == creditAccountId }
    // M6.1：tx 已在本事务中持久化；若它计入当前时点（occurredAt <= now），引擎净额已含该笔还款的
    // 信用腿，先还原“还款前净额”再算债务减少额。否则全额/超额还款会把债务减少额算成 0，
    // 还款全部落成 EXTRA、账单仍未还（Codex 缺口 5）。未计入时（未来发生）直接用当前净额。
    val tx = db.transactionDao().getById(txId)
    val counted = tx != null && tx.occurredAt <= now
    val netAfter = product?.netCents ?: 0L
    val netBefore = if (counted) netAfter - amountCents else netAfter
    val debtBefore = maxOf(0L, -netBefore)
    val debtReduction = minOf(amountCents, debtBefore)
    val extra = amountCents - debtReduction
    val rows = mutableListOf<CreditRepaymentAllocationEntity>()
    val allocated = autoAllocateRepayment(txId, creditAccountId, debtReduction, now, rows, false)
    val unallocated = debtReduction - allocated
    if (unallocated > 0) {
        rows.add(
            CreditRepaymentAllocationEntity(
                txId = txId, amountCents = unallocated, kind = RepaymentAllocationKind.UNALLOCATED.name,
                status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
            )
        )
    }
    if (extra > 0) {
        rows.add(
            CreditRepaymentAllocationEntity(
                txId = txId, amountCents = extra, kind = RepaymentAllocationKind.EXTRA.name,
                status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
            )
        )
    }
    if (rows.isNotEmpty()) db.creditAllocationDao().insertAll(rows)
    require(rows.sumExactOf { it.amountCents } == amountCents) {
        "通知还款分配不完整：${rows.sumExactOf { it.amountCents }} != $amountCents"
    }
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.REPAY.name, entityType = "credit_repayment",
            entityId = txId,
            detail = "notification/pending repayment allocation debtReduction=$debtReduction extra=$extra allocated=$allocated unallocated=$unallocated"
        )
    )
}
