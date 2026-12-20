package com.monertia.app.data

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import java.math.BigInteger
import java.time.LocalDate

// ------------------------------------------------------------- 还款撤销 / 重分配

/**
 * 撤销还款：
 * - 原交易/原分录/原分配保留；当前活动分配全部 REVERSED；追加反向交易；
 * - 形成 P 的 EXTRA 若已被后续消费使用（当前 P < 该笔 EXTRA），拒绝撤销；
 * - 目标义务不可回退（作废/缺失/已还不足）时拒绝；不产生半撤销。
 */
suspend fun MonertiaRepository.reverseRepayment(
    txId: Long,
    reason: String,
    now: Long = System.currentTimeMillis()
): Long {
    val reversalId = db.withTransaction { reverseRepaymentInTx(txId, reason, now) }
    refresh(now)
    return reversalId
}

/**
 * 撤销还款的事务体：不自行开启事务，也不调用 refresh。
 * 供 [reverseRepayment] 与「撤销并重记」原子操作在同一事务内复用，保证校验与回退规则一致。
 */
internal suspend fun MonertiaRepository.reverseRepaymentInTx(
    txId: Long,
    reason: String,
    now: Long
): Long {
    val entity = db.transactionDao().getById(txId) ?: error("交易不存在")
    require(entity.type == TxType.REPAYMENT.name) { "只有还款交易可以按还款撤销规则撤销" }
    require(entity.status == TxStatus.POSTED.name) { "交易已撤销或不可撤销" }
    require(entity.reversalOfTxId == null) { "冲销交易不能再次撤销" }
    val activeRows = db.creditAllocationDao().getByTx(txId)
        .filter { it.status == CreditRecordStatus.ACTIVE.name }
    require(activeRows.isNotEmpty()) { "该还款没有活动分配，无法安全撤销" }
    val productId = db.transactionDao().postingsFor(txId)
        .firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId
        ?: error("还款缺少信用分录")
    val engine = creditEngineAt(creditHeadTime(now))
    val product = engine.products.firstOrNull { it.accountId == productId }
        ?: error("信用产品不存在")
    val extraActive = activeRows.filter { it.kind == RepaymentAllocationKind.EXTRA.name }
        .sumExactOf { it.amountCents }
    val debtPartActive = activeRows.filter { it.kind != RepaymentAllocationKind.EXTRA.name }
        .sumExactOf { it.amountCents }
    if (extraActive > 0 && product.prepaidCents < extraActive) {
        throw IllegalArgumentException(
            "该还款形成的溢缴已被后续消费使用，撤销会导致债务与义务不一致，无法安全撤销；" +
                "请先处理相关消费/退款或调整后再试"
        )
    }
    if (debtPartActive > 0 && product.prepaidCents != extraActive) {
        throw IllegalArgumentException(
            "账户当前存在其他溢缴余额，撤销该笔还债交易会抵消溢缴并导致债务与义务不一致，无法安全撤销；" +
                "请先处理相关退款或溢缴后再试"
        )
    }
    // 校验目标可回退
    for (row in activeRows) {
        when (row.kind) {
            RepaymentAllocationKind.BILL.name -> {
                val bill = row.billId?.let { db.creditBillDao().getById(it) } ?: error("目标账单缺失")
                require(bill.status != CreditBillStatus.VOIDED.name) { "目标账单已作废，无法撤销" }
                val effective = maxOf(0L, bill.billAmountCents - activeBillAdjustment(bill.id))
                require(bill.paidCents - row.amountCents >= 0) { "目标账单已还金额不足，无法撤销" }
                require(bill.paidCents - row.amountCents <= effective) { "目标账单有效应还不足，无法撤销" }
            }
            RepaymentAllocationKind.PERIOD.name -> {
                val period = row.periodId?.let { db.creditPeriodDao().getById(it) } ?: error("目标期次缺失")
                val plan = db.creditPlanDao().getById(period.planId)
                require(plan?.status != InstallmentPlanStatus.VOIDED.name) { "目标计划已作废，无法撤销" }
                require(period.includedInBillId == null) { "目标期次已并入账单，无法直接撤销" }
                val effective = maxOf(0L, period.totalDueCents - activePeriodAdjustment(period.id))
                require(period.paidCents - row.amountCents >= 0) { "目标期次已还金额不足，无法撤销" }
                require(period.paidCents - row.amountCents <= effective) { "目标期次有效应还不足，无法撤销" }
            }
            else -> Unit
        }
    }
    val originalPostings = db.transactionDao().postingsFor(txId)
    val cashLeg = originalPostings.firstOrNull { it.role == PostingRole.CASH_LEG.name }
        ?: error("还款缺少现金分录")
    val creditLeg = originalPostings.firstOrNull { it.role == PostingRole.CREDIT_LEG.name }
        ?: error("还款缺少信用分录")
    val nowAt = now
    // 活动分配全部软撤销
    for (row in activeRows) {
        db.creditAllocationDao().update(
            row.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = nowAt)
        )
    }
    // 原交易保留为历史行（POSTED），由反向交易冲销；原活动分配 REVERSED。
    // 不把原交易标成 REVERSED 再追加反向分录，否则余额会被双重冲销。
    val reversal = LedgerTransaction(
        type = TxType.REPAYMENT,
        amountCents = entity.amountCents,
        occurredAt = now,
        note = "撤销还款：$reason",
        reversalOfTxId = txId,
        fundingStatus = FundingStatus.NOT_APPLICABLE,
        postings = listOf(
            Posting(accountId = cashLeg.accountId, amountCents = entity.amountCents, role = PostingRole.CASH_LEG),
            Posting(accountId = creditLeg.accountId, amountCents = -entity.amountCents, role = PostingRole.CREDIT_LEG)
        ),
        allocations = listOf(Allocation(funding = Funding.NONE, amountCents = entity.amountCents))
    )
    val id = persistTransaction(reversal)
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.REVERSE.name, entityType = "credit_repayment",
            entityId = txId,
            detail = "reverse repayment tx=$txId reversal=$id extra=$extraActive reason=$reason"
        )
    )
    return id
}

/** 重分配还款：只改归属，保留原交易；旧活动行 REVERSED、插入新活动行；活动合计必须等于原还款额。 */
suspend fun MonertiaRepository.reallocateRepayment(
    txId: Long,
    allocations: List<RepaymentAllocationRequest>,
    now: Long = System.currentTimeMillis(),
    reviewed: CreditProductState? = null
) {
    db.withTransaction {
        val entity = db.transactionDao().getById(txId) ?: error("交易不存在")
        require(entity.type == TxType.REPAYMENT.name && entity.status == TxStatus.POSTED.name) {
            "只有活动还款交易可以重分配"
        }
        require(entity.reversalOfTxId == null) { "冲销交易不能重分配" }
        require(db.transactionDao().getReversalOf(txId) == null) { "已撤销的还款不能重分配" }
        val activeRows = db.creditAllocationDao().getByTx(txId)
            .filter { it.status == CreditRecordStatus.ACTIVE.name }
        require(activeRows.isNotEmpty()) { "该还款没有活动分配，不能重分配" }
        require(activeRows.none { it.kind == RepaymentAllocationKind.EXTRA.name }) {
            "含溢缴（EXTRA）的还款不参与重分配；请撤销后重新录入"
        }
        require(allocations.isNotEmpty()) { "重分配不能为空" }
        require(allocations.all { it.amountCents > 0 }) { "分配金额必须为正" }
        val allocBigSum = allocations.fold(BigInteger.ZERO) { acc, r -> acc + BigInteger.valueOf(r.amountCents) }
        require(allocBigSum == BigInteger.valueOf(entity.amountCents)) {
            "重分配合计必须等于原还款金额 ${Money.format(entity.amountCents)}"
        }
        require(allocations.all { it.kind != RepaymentAllocationKind.EXTRA }) { "EXTRA 不能手工重分配" }
        val productId = db.transactionDao().postingsFor(txId)
            .firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId
            ?: error("还款缺少信用分录")
        if (reviewed != null) {
            require(reviewed.accountId == productId && creditEngineAt(now).products.firstOrNull { it.accountId == productId } == reviewed) {
                "还款或目标应还已变化，请重新核对"
            }
        }
        // 校验目标归属与余额
        for (req in allocations) {
            when (req.kind) {
                RepaymentAllocationKind.BILL -> {
                    val bill = req.billId?.let { db.creditBillDao().getById(it) } ?: error("账单不存在")
                    require(bill.creditAccountId == productId) { "账单不属于该还款的信用产品" }
                    require(bill.status != CreditBillStatus.VOIDED.name) { "已作废账单不能分配" }
                }
                RepaymentAllocationKind.PERIOD -> {
                    val period = req.periodId?.let { db.creditPeriodDao().getById(it) } ?: error("期次不存在")
                    require(period.creditAccountId == productId) { "期次不属于该还款的信用产品" }
                    if (reviewed?.periods?.any { it.period.id == period.id && it.needsReview } == true) {
                        val original = activeRows.filter { it.periodId == period.id }.sumExactOf { it.amountCents }
                        require(allocations.filter { it.periodId == period.id }.sumExactOf { it.amountCents } <= original) {
                            "请先核对历史期次"
                        }
                    }
                    val plan = db.creditPlanDao().getById(period.planId)
                    require(plan?.status != InstallmentPlanStatus.VOIDED.name) { "已作废分期计划不能分配" }
                    require(period.status != InstallmentPeriodStatus.VOIDED.name) { "已作废期次不能分配" }
                    require(period.includedInBillId == null) { "已并入账单的期次不能直接分配" }
                }
                RepaymentAllocationKind.UNALLOCATED -> Unit
                RepaymentAllocationKind.EXTRA -> error("EXTRA 不能手工重分配")
            }
        }
        for (row in activeRows) {
            db.creditAllocationDao().update(
                row.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now)
            )
        }
        val newRows = allocations.map { req ->
            CreditRepaymentAllocationEntity(
                txId = txId, billId = req.billId, periodId = req.periodId,
                amountCents = req.amountCents, kind = req.kind.name,
                status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
            )
        }
        db.creditAllocationDao().insertAll(newRows)
        reconcileObligations(now)
        check(db.creditAllocationDao().getByTx(txId).filter { it.status == CreditRecordStatus.ACTIVE.name }
            .sumExactOf { it.amountCents } == entity.amountCents) { "重分配后活动合计不等于原还款金额" }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_repayment",
                entityId = txId, detail = "reallocate repayment; old rows reversed; new total=${entity.amountCents}"
            )
        )
    }
    refresh(now)
}

// ------------------------------------------------------------- 退款（追加调整）

private data class RefundTarget(
    val billId: Long?,
    val periodId: Long?,
    val dueDate: Long,
    var available: Long,
    val planId: Long?
)

private suspend fun MonertiaRepository.postedRefundsOf(originalTxId: Long): List<TransactionEntity> =
    db.transactionDao().getAll().filter {
        it.type == TxType.REFUND_CREDIT.name && it.status == TxStatus.POSTED.name && it.refundOfTxId == originalTxId
    }

private suspend fun MonertiaRepository.remainingUnbilledContribution(tx: LedgerTransaction): Long {
    val contribution = maxOf(0L, tx.amountCents - tx.prepaidAppliedCents)
    val refunded = postedRefundsOf(tx.id).sumExactOf { it.amountCents }
    return maxOf(0L, contribution - refunded)
}

private suspend fun MonertiaRepository.planRefundTargets(productId: Long, planId: Long, now: Long): List<RefundTarget> {
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId } ?: return emptyList()
    val planState = product.plans.firstOrNull { it.plan.id == planId } ?: return emptyList()
    if (planState.voided) return emptyList()
    val targets = mutableListOf<RefundTarget>()
    for (periodState in planState.periods) {
        val period = periodState.period
        if (period.status == InstallmentPeriodStatus.VOIDED || periodState.includedInBill) continue
        val available = periodState.outstandingCents
        if (available > 0) {
            targets.add(RefundTarget(null, period.id, period.dueDate, available, planId))
        }
    }
    val bills = product.bills.filter { billState ->
        billState.bill.status != CreditBillStatus.VOIDED &&
            billState.linkedPeriodIds.any { pid -> planState.periods.any { it.period.id == pid } }
    }
    for (billState in bills) {
        val includedDue = billState.linkedPeriodIds.sumExactOf { pid ->
            planState.periods.firstOrNull { it.period.id == pid }?.effectiveDueCents ?: 0L
        }
        val available = minOf(billState.outstandingCents, includedDue)
        if (available > 0) {
            targets.add(RefundTarget(billState.bill.id, null, billState.bill.dueDate, available, planId))
        }
    }
    // 从后往前（到期日降序）
    return targets.sortedByDescending { it.dueDate }
}

internal suspend fun MonertiaRepository.recordCreditRefund(
    originalTxId: Long,
    amountCents: Long = -1,
    occurredAt: Long = System.currentTimeMillis(),
    note: String = "",
    now: Long = System.currentTimeMillis()
): Long {
    val refundId = db.withTransaction {
        recordCreditRefundInTx(originalTxId, amountCents, occurredAt, note, now)
    }
    refresh(now)
    return refundId
}

internal suspend fun MonertiaRepository.recordCreditRefundInTx(
    originalTxId: Long,
    amountCents: Long = -1,
    occurredAt: Long = System.currentTimeMillis(),
    note: String = "",
    now: Long = System.currentTimeMillis()
): Long {
    val originalEntity = db.transactionDao().getById(originalTxId) ?: error("原交易不存在")
    require(originalEntity.type == TxType.EXPENSE_CREDIT.name) { "只有信用消费可以信用退款" }
    require(originalEntity.status == TxStatus.POSTED.name) { "原交易已撤销/不可退款" }
    val original = loadTransaction(originalTxId) ?: error("原交易不存在")
    val priorRefundEntities = postedRefundsOf(originalTxId)
    val priorRefunds = priorRefundEntities.sumExactOf { it.amountCents }
    val remainingRefundable = original.amountCents - priorRefunds
    require(remainingRefundable > 0) { "该消费已累计全额退款" }
    val amount = if (amountCents > 0) amountCents else remainingRefundable
    require(amount in 1..remainingRefundable) {
        "退款金额必须在 1..${Money.format(remainingRefundable)}（累计退款不得超过原交易金额）"
    }
    val productId = original.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
        ?: original.fundingAccountId ?: error("原交易缺少信用分录")
    // 退款前先应用已有 A；按账本最新时间评估债务，避免时间错序导致 A/P 失衡
    val evalAt = creditHeadTime(now)
    applyUnallocatedAuto(productId, evalAt)
    val engineBefore = creditEngineAt(evalAt)
    val productBefore = engineBefore.products.firstOrNull { it.accountId == productId }
        ?: error("信用产品不存在")
    val debtBefore = productBefore.debtCents
    val debtReduction = minOf(amount, debtBefore)
    val extraToP = amount - debtReduction

    val refund = Transactions.creditRefund(
        original = original, amountCents = amount, occurredAt = occurredAt,
        note = if (note.isBlank()) "退款：${original.merchant.orEmpty()}" else note,
        source = TxSource.MANUAL
    )
    val id = persistTransaction(refund)

    // 判定原消费归属（计划 > 账单 > 未出账）
    val feeLink = db.creditFeeLinkDao().getByTx(originalTxId)
    val purchasePlan = db.creditPlanDao().getByPurchaseTx(originalTxId)
    val planId = (purchasePlan?.id ?: feeLink?.planId)?.let { pid ->
        db.creditPlanDao().getById(pid)?.takeIf { it.status != InstallmentPlanStatus.VOIDED.name }?.id
    }
    val billItem = db.creditBillItemDao().getActiveByTx(originalTxId)
    val billId = billItem?.billId?.let { bid ->
        db.creditBillDao().getById(bid)?.takeIf { it.status != CreditBillStatus.VOIDED.name }?.id
    }
    var remainingDebtReduction = debtReduction
    var aAdd = 0L
    if (planId != null) {
        val targets = planRefundTargets(productId, planId, now)
        for (target in targets) {
            if (remainingDebtReduction <= 0) break
            val take = minOf(remainingDebtReduction, target.available)
            if (take <= 0) continue
            db.creditAdjustmentDao().insert(
                CreditObligationAdjustmentEntity(
                    creditAccountId = productId, planId = planId,
                    billId = target.billId, periodId = target.periodId,
                    kind = if (target.billId != null) ObligationAdjustmentKind.REFUND_BILL.name
                    else ObligationAdjustmentKind.REFUND_PERIOD.name,
                    amountCents = take, refundTxId = id,
                    status = CreditRecordStatus.ACTIVE.name,
                    note = "refund against installment plan $planId", createdAt = now
                )
            )
            target.available -= take
            remainingDebtReduction -= take
        }
        aAdd = remainingDebtReduction
    } else if (billId != null && billItem != null) {
        val bill = db.creditBillDao().getById(billId)!!
        val billOutstanding = maxOf(0L, bill.billAmountCents - activeBillAdjustment(billId) - bill.paidCents)
        val priorRefundIds = priorRefundEntities.map { it.id }.toSet()
        val priorItemBillAdj = db.creditAdjustmentDao().getAll()
            .filter {
                it.status == CreditRecordStatus.ACTIVE.name &&
                    it.billId == billId &&
                    it.kind == ObligationAdjustmentKind.REFUND_BILL.name &&
                    it.refundTxId in priorRefundIds
            }
            .sumExactOf { it.amountCents }
        val itemRemaining = maxOf(0L, billItem.amountCents - priorItemBillAdj)
        val cap = minOf(remainingDebtReduction, billOutstanding, itemRemaining)
        if (cap > 0) {
            db.creditAdjustmentDao().insert(
                CreditObligationAdjustmentEntity(
                    creditAccountId = productId, billId = billId,
                    kind = ObligationAdjustmentKind.REFUND_BILL.name,
                    amountCents = cap, refundTxId = id,
                    status = CreditRecordStatus.ACTIVE.name,
                    note = "refund against bill $billId item ${billItem.id}", createdAt = now
                )
            )
            remainingDebtReduction -= cap
        }
        aAdd = remainingDebtReduction
    } else {
        // 未出账：U 由引擎按“净贡献 - 累计退款”自动减少；
        // 若 debtReduction >= uReduction，差额转 A；
        // 若 uReduction > debtReduction，说明原覆盖未出账的未分配信用 A 已转化为溢缴 P，必须同步核销 excess（C16/C17）。
        val contribution = maxOf(0L, original.amountCents - original.prepaidAppliedCents)
        val prior = priorRefunds
        val remainingContributionBefore = maxOf(0L, contribution - prior)
        val uReduction = minOf(amount, remainingContributionBefore)
        if (debtReduction >= uReduction) {
            aAdd = debtReduction - uReduction
        } else {
            aAdd = 0L
            var excess = uReduction - debtReduction
            // 1. 优先把活动 UNALLOCATED 还款分配转为 EXTRA（保持该还款活动分配合计 == 原还款金额）
            val allPostings = db.transactionDao().getAllPostings().groupBy { it.txId }
            val unallocRepayRows = db.creditAllocationDao().getAll().filter { row ->
                row.status == CreditRecordStatus.ACTIVE.name &&
                    row.kind == RepaymentAllocationKind.UNALLOCATED.name &&
                    allPostings[row.txId]?.firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId == productId
            }
            for (row in unallocRepayRows) {
                if (excess <= 0L) break
                val take = minOf(excess, row.amountCents)
                if (take <= 0L) continue
                db.creditAllocationDao().update(row.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now))
                db.creditAllocationDao().insert(
                    CreditRepaymentAllocationEntity(
                        txId = row.txId, amountCents = take, kind = RepaymentAllocationKind.EXTRA.name,
                        status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
                    )
                )
                val rest = row.amountCents - take
                if (rest > 0L) {
                    db.creditAllocationDao().insert(
                        CreditRepaymentAllocationEntity(
                            txId = row.txId, amountCents = rest, kind = RepaymentAllocationKind.UNALLOCATED.name,
                            status = CreditRecordStatus.ACTIVE.name, allocatedAt = now, createdAt = now
                        )
                    )
                }
                excess -= take
            }
            // 2. 剩余部分从活动 UNALLOCATED_REFUND 调整中核销
            if (excess > 0L) {
                val unallocRefRows = db.creditAdjustmentDao().getAll().filter { row ->
                    row.status == CreditRecordStatus.ACTIVE.name &&
                        row.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND.name &&
                        row.creditAccountId == productId
                }
                for (row in unallocRefRows) {
                    if (excess <= 0L) break
                    val take = minOf(excess, row.amountCents)
                    if (take <= 0L) continue
                    db.creditAdjustmentDao().update(row.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now))
                    val rest = row.amountCents - take
                    if (rest > 0L) {
                        db.creditAdjustmentDao().insert(
                            row.copy(
                                id = 0L, amountCents = rest,
                                status = CreditRecordStatus.ACTIVE.name,
                                reversedAt = null, createdAt = now
                            )
                        )
                    }
                    excess -= take
                }
            }
        }
        remainingDebtReduction = 0
    }
    if (aAdd > 0) {
        db.creditAdjustmentDao().insert(
            CreditObligationAdjustmentEntity(
                creditAccountId = productId, planId = planId,
                kind = ObligationAdjustmentKind.UNALLOCATED_REFUND.name,
                amountCents = aAdd, refundTxId = id,
                status = CreditRecordStatus.ACTIVE.name,
                note = "unallocated refund credit (not P)", createdAt = now
            )
        )
    }
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.REFUND.name, entityType = "credit_refund",
            entityId = id,
            detail = "refund of $originalTxId amount=$amount debtReduction=$debtReduction extra=$extraToP " +
                "A_add=$aAdd plan=${planId ?: "-"} bill=${billId ?: "-"}"
        )
    )
    return id
}

// ------------------------------------------------------------- 账单

/**
 * 新建账单：可关联未出账消费与未还独立期次。
 * - 未出账消费按“净贡献 - 已退款”的剩余额入账，不能恢复已退款金额；
 * - 已退款调整的独立期次按有效应还并入，原调整保留在期次；不再单独计入 Q/O；
 * - 账单金额默认=明细合计；若手填更大/更小，保留 Δ 待核对。
 */
suspend fun MonertiaRepository.createBill(
    creditAccountId: Long,
    dueDate: Long,
    billDate: Long? = null,
    linkTxIds: List<Long> = emptyList(),
    linkPeriodIds: List<Long> = emptyList(),
    amountCents: Long? = null,
    note: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: CreditProductState? = null
): Long {
    require(dueDate > 0) { "请填写账单到期日" }
    val billId = db.withTransaction {
        val account = db.accountDao().getById(creditAccountId) ?: error("信用账户不存在")
        require(account.kind == AccountKind.CREDIT.name) { "账单只能属于信用账户" }
        val engine = creditEngineAt(now)
        val product = engine.products.firstOrNull { it.accountId == creditAccountId }
            ?: error("信用产品不存在")
        require(reviewed == null || reviewed == product) { "出账明细已变化，请重新核对" }
        val txIds = linkTxIds.distinct()
        val periodIds = linkPeriodIds.distinct()
        // 校验未出账消费
        var itemsTotal = 0L
        val itemDrafts = mutableListOf<Pair<Long, Long>>()
        for (txId in txIds) {
            val tx = db.transactionDao().getById(txId) ?: error("交易 $txId 不存在")
            require(tx.type == TxType.EXPENSE_CREDIT.name && tx.status == TxStatus.POSTED.name) {
                "账单只能关联活动信用消费"
            }
            val creditAccount = db.transactionDao().postingsFor(txId)
                .firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId
            require(creditAccount == creditAccountId) { "账单不能跨信用产品关联消费" }
            require(db.creditPlanDao().getByPurchaseTx(txId) == null) { "已转分期的消费不能再入账单" }
            require(db.creditFeeLinkDao().getByTx(txId) == null) { "已关联分期手续费的交易不能再入账单" }
            require(db.creditBillItemDao().getActiveByTx(txId) == null) { "消费 $txId 已关联其他账单" }
            val domain = loadTransaction(txId) ?: error("交易不存在")
            val remaining = remainingUnbilledContribution(domain)
            require(remaining > 0) { "消费 $txId 已无未出账余额（可能已退款）" }
            itemDrafts.add(txId to remaining)
            itemsTotal += remaining
        }
        // 校验期次
        var periodsTotal = 0L
        val periodDrafts = mutableListOf<Pair<CreditInstallmentPeriodEntity, Long>>()
        for (periodId in periodIds) {
            val period = db.creditPeriodDao().getById(periodId) ?: error("期次 $periodId 不存在")
            require(period.creditAccountId == creditAccountId) { "账单不能跨信用产品关联期次" }
            require(period.includedInBillId == null) { "期次 $periodId 已并入其他账单或不是独立期次" }
            require(period.status != InstallmentPeriodStatus.VOIDED.name) { "已作废期次不能并入账单" }
            val plan = db.creditPlanDao().getById(period.planId)
            require(plan?.status != InstallmentPlanStatus.VOIDED.name) { "已作废计划的期次不能并入账单" }
            require(period.paidCents == 0L) { "已还期次不能再并入新账单" }
            require(db.creditAllocationDao().getActive().none { it.kind == RepaymentAllocationKind.PERIOD.name && it.periodId == periodId }) {
                "已有还款分配的期次不能并入新账单"
            }
            val effective = maxOf(0L, period.totalDueCents - activePeriodAdjustment(periodId))
            // 已被退款全额抵减的期次没有有效应还，无需并入；保持独立且不产生 Q/O。
            if (effective <= 0L) continue
            periodDrafts.add(period to effective)
            periodsTotal += effective
        }
        val detailTotal = itemsTotal + periodsTotal
        require(detailTotal > 0 || amountCents != null) { "账单至少关联一笔消费/期次，或填写金额" }
        val billAmount = amountCents ?: detailTotal
        require(billAmount > 0) { "账单金额必须大于 0" }
        val id = db.creditBillDao().insert(
            CreditBillEntity(
                creditAccountId = creditAccountId, billDate = billDate, dueDate = dueDate,
                billAmountCents = billAmount, paidCents = 0, status = CreditBillStatus.OPEN.name,
                note = note, createdAt = now, updatedAt = now
            )
        )
        if (itemDrafts.isNotEmpty()) {
            db.creditBillItemDao().insertAll(
                itemDrafts.map { (txId, amount) ->
                    CreditBillItemEntity(
                        billId = id, txId = txId, amountCents = amount,
                        status = CreditRecordStatus.ACTIVE.name, createdAt = now
                    )
                }
            )
        }
        for ((period, effective) in periodDrafts) {
            db.creditPeriodDao().update(
                period.copy(includedInBillId = id, updatedAt = now)
            )
        }
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CREATE.name, entityType = "credit_bill",
                entityId = id,
                detail = "create bill amount=$billAmount detail=$detailTotal items=${itemDrafts.size} periods=${periodDrafts.size}"
            )
        )
        id
    }
    refresh(now)
    return billId
}

suspend fun MonertiaRepository.createBillFromUnbilled(
    txId: Long, dueDate: Long, now: Long = System.currentTimeMillis()
): Long {
    val tx = db.transactionDao().getById(txId) ?: error("交易不存在")
    val productId = db.transactionDao().postingsFor(txId)
        .firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId ?: error("缺少信用分录")
    return createBill(productId, dueDate, linkTxIds = listOf(txId), now = now)
}

suspend fun MonertiaRepository.voidBill(billId: Long, reason: String, now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null) {
    db.withTransaction {
        val bill = db.creditBillDao().getById(billId) ?: error("账单不存在")
        checkInstallmentReview(reviewed, bill.creditAccountId, now)
        require(bill.status != CreditBillStatus.VOIDED.name) { "账单已作废" }
        require(bill.paidCents == 0L) { "已还款的账单不能作废；请走退款/调整/提前结清" }
        val activeAlloc = db.creditAllocationDao().getActive().filter {
            it.kind == RepaymentAllocationKind.BILL.name && it.billId == billId
        }
        require(activeAlloc.isEmpty()) { "存在活动还款分配，不能作废账单" }
        val activeAdj = db.creditAdjustmentDao().getActive().filter { it.billId == billId }
        require(activeAdj.isEmpty()) { "账单已有退款调整，不能直接作废；请先处理退款" }
        for (item in db.creditBillItemDao().getByBill(billId).filter { it.status == CreditRecordStatus.ACTIVE.name }) {
            db.creditBillItemDao().update(item.copy(status = CreditRecordStatus.REMOVED.name, removedAt = now))
        }
        for (period in db.creditPeriodDao().getByBill(billId)) {
            db.creditPeriodDao().update(period.copy(includedInBillId = null, updatedAt = now))
        }
        db.creditBillDao().update(
            bill.copy(
                status = CreditBillStatus.VOIDED.name, voidedAt = now, voidReason = reason, updatedAt = now
            )
        )
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_bill",
                entityId = billId, detail = "VOID bill reason=$reason"
            )
        )
    }
    refresh(now)
}

suspend fun MonertiaRepository.unlinkBillItem(itemId: Long, reason: String, now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null) {
    db.withTransaction {
        val item = db.creditBillItemDao().getById(itemId) ?: error("账单项不存在")
        require(item.status == CreditRecordStatus.ACTIVE.name) { "账单项已解除" }
        val bill = db.creditBillDao().getById(item.billId) ?: error("账单不存在")
        checkInstallmentReview(reviewed, bill.creditAccountId, now)
        require(bill.status != CreditBillStatus.VOIDED.name) { "账单已作废" }
        require(bill.paidCents == 0L) { "账单已有还款，不能解除明细" }
        require(db.creditAllocationDao().getActive().none { it.billId == bill.id }) { "账单存在活动分配，不能解除明细" }
        require(db.creditAdjustmentDao().getActive().none { it.billId == bill.id }) {
            "账单已有退款调整，不能直接解除明细；请先处理退款"
        }
        require(bill.billAmountCents >= item.amountCents) { "账单金额小于明细金额，无法直接解除" }
        db.creditBillItemDao().update(item.copy(status = CreditRecordStatus.REMOVED.name, removedAt = now))
        db.creditBillDao().update(
            bill.copy(billAmountCents = bill.billAmountCents - item.amountCents, updatedAt = now)
        )
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_bill_item",
                entityId = itemId, detail = "unlink bill item from ${bill.id}; returned to U; reason=$reason"
            )
        )
    }
    refresh(now)
}

suspend fun MonertiaRepository.removePeriodFromBill(periodId: Long, reason: String, now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null) {
    db.withTransaction {
        val period = db.creditPeriodDao().getById(periodId) ?: error("期次不存在")
        val billId = period.includedInBillId ?: error("期次未并入账单")
        val bill = db.creditBillDao().getById(billId) ?: error("账单不存在")
        checkInstallmentReview(reviewed, bill.creditAccountId, now)
        require(bill.status != CreditBillStatus.VOIDED.name) { "账单已作废" }
        require(bill.paidCents == 0L && db.creditAllocationDao().getActive().none { it.billId == billId }) {
            "账单已有还款，不能拆出期次"
        }
        require(db.creditAdjustmentDao().getActive().none { it.billId == billId }) {
            "账单已有退款调整，不能直接拆出期次"
        }
        val effective = maxOf(0L, period.totalDueCents - activePeriodAdjustment(periodId))
        require(bill.billAmountCents >= effective) { "账单金额小于期次有效应还，无法拆出" }
        db.creditPeriodDao().update(period.copy(includedInBillId = null, updatedAt = now))
        db.creditBillDao().update(
            bill.copy(billAmountCents = bill.billAmountCents - effective, updatedAt = now)
        )
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_period",
                entityId = periodId, detail = "remove period from bill ${bill.id} (effective=$effective); reason=$reason"
            )
        )
    }
    refresh(now)
}

// ------------------------------------------------------------- 计划/期次/费用/补录/转分期

suspend fun MonertiaRepository.voidPlan(planId: Long, reason: String, now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null) {
    db.withTransaction {
        val plan = db.creditPlanDao().getById(planId) ?: error("分期计划不存在")
        checkInstallmentReview(reviewed, plan.creditAccountId, now)
        require(plan.status != InstallmentPlanStatus.VOIDED.name) { "计划已作废" }
        val periods = db.creditPeriodDao().getByPlan(planId)
        require(periods.none { it.paidCents > 0L }) { "已有期次还款，不能作废计划；请走提前结清/退款" }
        require(periods.none { it.includedInBillId != null }) { "期次已并入账单，请先拆出/作废账单" }
        require(db.creditAllocationDao().getActive().none {
            it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId }
        }) { "存在活动期次还款分配，不能作废计划" }
        require(db.creditFeeLinkDao().getAll().none { it.planId == planId && it.status == CreditRecordStatus.ACTIVE.name }) {
            "存在活动手续费链接，不能作废计划"
        }
        require(db.creditAdjustmentDao().getActive().none {
            it.planId == planId || periods.any { p -> p.id == it.periodId }
        }) { "存在活动退款/纠错调整，不能作废计划" }
        val origTx = plan.purchaseTxId
        for (period in periods) {
            db.creditPeriodDao().update(
                period.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
            )
        }
        db.creditPlanDao().update(
            plan.copy(
                status = InstallmentPlanStatus.VOIDED.name, voidedAt = now, voidReason = reason,
                purchaseTxId = null,
                // M6：记录原主消费，供旧账核对发现“已作废但遗留消费”（主消费本身仍保留并退回未出账）。
                note = m6AppendNote(
                    plan.note,
                    "${M6_FIX_TAG}${CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE.key};origTx=${origTx ?: 0L}"
                ),
                updatedAt = now
            )
        )
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
                entityId = planId, detail = "VOID plan reason=$reason; purchase tx returned to U"
            )
        )
    }
    refresh(now)
}

suspend fun MonertiaRepository.addPlanFeeTransaction(
    planId: Long,
    feeCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    note: String = "分期手续费",
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
): Long {
    require(feeCents > 0) { "手续费必须大于 0" }
    val txId = db.withTransaction {
        val plan = db.creditPlanDao().getById(planId) ?: error("分期计划不存在")
        checkInstallmentReview(reviewed, plan.creditAccountId, now, occurredAt)
        SafeMoneyMath.requireWithinCeiling(SafeMoneyMath.addExact(plan.feeTotalCents, feeCents), "手续费合计")
        require(plan.status != InstallmentPlanStatus.VOIDED.name) { "已作废计划不能追加手续费" }
        val periods = db.creditPeriodDao().getByPlan(planId)
        require(periods.isNotEmpty()) { "计划没有期次" }
        applyUnallocatedAuto(plan.creditAccountId, now)
        val prepaid = minOf(feeCents, prepaidAt(plan.creditAccountId, occurredAt))
        require(reviewed == null || prepaid == minOf(feeCents, reviewed.product.prepaidCents)) {
            "溢缴抵扣已变化，请重新核对"
        }
        val tx = Transactions.creditExpense(
            amountCents = feeCents, creditAccountId = plan.creditAccountId,
            prepaidAppliedCents = prepaid, occurredAt = occurredAt,
            note = note, source = TxSource.MANUAL
        )
        val id = persistTransaction(tx)
        db.creditFeeLinkDao().insert(
            CreditPlanFeeLinkEntity(
                planId = planId, txId = id, amountCents = feeCents,
                status = CreditRecordStatus.ACTIVE.name, createdAt = now
            )
        )
        val net = feeCents - prepaid
        val eligiblePeriod = periods
            .filter { it.status != InstallmentPeriodStatus.VOIDED.name && it.includedInBillId == null }
            .maxByOrNull { it.periodIndex }
            ?: throw IllegalArgumentException("该分期所有期次均已并入账单或作废，无法直接追加手续费到分期期次")
        val newDue = SafeMoneyMath.addExact(plan.totalDueCents, net)
        SafeMoneyMath.requireWithinCeiling(newDue, "分期应还")
        db.creditPeriodDao().update(eligiblePeriod.copy(totalDueCents = SafeMoneyMath.addExact(eligiblePeriod.totalDueCents, net), updatedAt = now))
        db.creditPlanDao().update(
            plan.copy(
                feeTotalCents = plan.feeTotalCents + feeCents,
                prepaidAppliedCents = plan.prepaidAppliedCents + prepaid,
                totalDueCents = newDue,
                updatedAt = now
            )
        )
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CREATE.name, entityType = "credit_plan_fee_link",
                entityId = id, detail = "plan=$planId fee=$feeCents prepaid=$prepaid net=$net"
            )
        )
        id
    }
    refresh(now)
    return txId
}

/**
 * 未出账消费转分期：
 * - 保留原消费交易为主消费，不新建第二笔消费；新手续费通过费用链接；
 * - 原消费已有退款先追加为 plan 期次调整（继承有效义务，不重复应用）；
 * - 期次合计=原 totalDue；有效义务=totalDue-活动退款调整。
 */
suspend fun MonertiaRepository.convertUnbilledToInstallment(
    txId: Long,
    totalPeriods: Int,
    feeCents: Long = 0,
    firstDueEpochDay: Long,
    title: String = "未出账转分期",
    now: Long = System.currentTimeMillis()
): Long {
    require(totalPeriods >= 1) { "期数必须 >= 1" }
    require(feeCents >= 0) { "手续费不能为负" }
    val planId = db.withTransaction {
        val originalEntity = db.transactionDao().getById(txId) ?: error("交易不存在")
        require(originalEntity.type == TxType.EXPENSE_CREDIT.name && originalEntity.status == TxStatus.POSTED.name) {
            "只有活动信用消费可以转分期"
        }
        require(db.creditPlanDao().getByPurchaseTx(txId) == null) { "该消费已关联分期计划" }
        require(db.creditFeeLinkDao().getByTx(txId) == null) { "该消费已关联手续费链接" }
        require(db.creditBillItemDao().getActiveByTx(txId) == null) { "已出账消费不能直接转分期；请先解除账单关联" }
        val original = loadTransaction(txId) ?: error("交易不存在")
        val productId = original.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
            ?: original.fundingAccountId ?: error("原交易缺少信用分录")
        val product = db.accountDao().getById(productId) ?: error("信用账户不存在")
        applyUnallocatedAuto(productId, now)
        val contribution = maxOf(0L, original.amountCents - original.prepaidAppliedCents)
        val priorRefunds = postedRefundsOf(txId)
        val priorRefundTotal = priorRefunds.sumExactOf { it.amountCents }
        var feeTxId: Long? = null
        var feePrepaid = 0L
        if (feeCents > 0) {
            val prepaid = minOf(feeCents, prepaidAt(productId, now))
            val feeTx = Transactions.creditExpense(
                amountCents = feeCents, creditAccountId = productId,
                prepaidAppliedCents = prepaid, occurredAt = now,
                note = "转分期手续费：$title", source = TxSource.MANUAL
            )
            feeTxId = persistTransaction(feeTx)
            feePrepaid = prepaid
        }
        val gross = original.amountCents + feeCents
        val prepaidTotal = original.prepaidAppliedCents + feePrepaid
        val totalDue = gross - prepaidTotal
        require(totalDue > 0) { "溢缴已全额覆盖，没有需要分期的有效义务" }
        val id = db.creditPlanDao().insert(
            CreditInstallmentPlanEntity(
                creditAccountId = productId, purchaseTxId = txId, title = title,
                principalCents = original.amountCents, feeTotalCents = feeCents,
                prepaidAppliedCents = prepaidTotal, totalDueCents = totalDue,
                totalPeriods = totalPeriods, startEpochDay = TimeX.epochDay(now, zone),
                legacy = false, status = InstallmentPlanStatus.ACTIVE.name,
                createdAt = now, updatedAt = now
            )
        )
        if (feeTxId != null) {
            db.creditFeeLinkDao().insert(
                CreditPlanFeeLinkEntity(
                    planId = id, txId = feeTxId, amountCents = feeCents,
                    status = CreditRecordStatus.ACTIVE.name, createdAt = now
                )
            )
        }
        val amounts = splitEven(totalDue, totalPeriods)
        var periods = amounts.mapIndexed { index, amount ->
            CreditInstallmentPeriodEntity(
                planId = id, creditAccountId = productId, periodIndex = index + 1,
                dueDate = LocalDate.ofEpochDay(firstDueEpochDay).plusMonths(index.toLong()).toEpochDay(),
                totalDueCents = amount, paidCents = 0, status = InstallmentPeriodStatus.PENDING.name,
                createdAt = now, updatedAt = now
            )
        }.toMutableList()
        val insertedIds = db.creditPeriodDao().insertAll(periods)
        periods = periods.mapIndexed { i, p -> p.copy(id = insertedIds[i]) }.toMutableList()
        // 继承既有退款：仅将已实际抵减未出账净额的部分（min(totalRefunds, contribution)）追加到期次
        var carry = minOf(priorRefundTotal, contribution)
        if (carry > 0) {
            val ordered = periods.sortedByDescending { it.dueDate }
            for (p in ordered) {
                if (carry <= 0) break
                val take = minOf(carry, p.totalDueCents)
                if (take <= 0) continue
                db.creditAdjustmentDao().insert(
                    CreditObligationAdjustmentEntity(
                        creditAccountId = productId, planId = id, periodId = p.id,
                        kind = ObligationAdjustmentKind.REFUND_PERIOD.name,
                        amountCents = take, refundTxId = priorRefunds.firstOrNull()?.id,
                        status = CreditRecordStatus.ACTIVE.name,
                        note = "inherit refunds before conversion", createdAt = now
                    )
                )
                carry -= take
            }
        }
        reconcileObligations(now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CREATE.name, entityType = "credit_installment_plan",
                entityId = id,
                detail = "convert tx=$txId to plan; principal=${original.amountCents} fee=$feeCents prepaid=$prepaidTotal " +
                    "totalDue=$totalDue priorRefunds=$priorRefundTotal"
            )
        )
        id
    }
    refresh(now)
    return planId
}

// ------------------------------------------------------------- 扣款账户重分类

/**
 * 现金类交易的扣款账户重分类：不新建交易、不改金额/发生时间；
 * 只移动现金分录，C 与预算不变；写审计；目标必须是另一现金账户。
 */
suspend fun MonertiaRepository.reclassifyFunding(
    txId: Long,
    newCashAccountId: Long,
    reason: String = "用户确认实际扣款账户",
    now: Long = System.currentTimeMillis()
) {
    db.withTransaction {
        reclassifyFundingInTx(txId, newCashAccountId, reason, now)
    }
    refresh(now)
}

internal suspend fun MonertiaRepository.reclassifyFundingInTx(
    txId: Long,
    newCashAccountId: Long,
    reason: String = "用户确认实际扣款账户",
    now: Long = System.currentTimeMillis()
) {
    val entity = db.transactionDao().getById(txId) ?: error("交易不存在")
    require(entity.type in setOf(TxType.EXPENSE_CASH.name, TxType.REFUND_CASH.name, TxType.INCOME.name)) {
        "只有现金类交易支持扣款账户重分类"
    }
    require(entity.status == TxStatus.POSTED.name) { "已撤销交易不能重分类" }
    val target = db.accountDao().getById(newCashAccountId) ?: error("目标账户不存在")
    require(target.kind == AccountKind.CASH.name && !target.archived) { "目标账户必须是可用现金账户" }
    val postings = db.transactionDao().postingsFor(txId)
    val cashPosting = postings.firstOrNull { it.role == PostingRole.CASH_LEG.name }
        ?: error("交易缺少现金分录")
    if (cashPosting.accountId == newCashAccountId) {
        throw IllegalArgumentException("交易已经使用该扣款账户")
    }
    val original = db.accountDao().getById(cashPosting.accountId)
    require(original != null && original.kind == AccountKind.CASH.name &&
        original.currency == entity.currency && target.currency == entity.currency) {
        "只能在相同币种的现金账户间更改扣款账户"
    }
    if (!entity.historicalOnly) {
        // Moving a posting across a balance snapshot would create or erase money.
        val snapshots = db.snapshotDao().getAll()
        fun counted(id: Long) = snapshots.none { it.accountId == id && it.asOf in entity.occurredAt..now }
        require(counted(original.id) == counted(newCashAccountId)) {
            "两账户校准时间不同，变更会影响现金总额。请先核对账户余额。"
        }
    }
    // 不加新交易：直接移动现金分录；预算/日计划不因 C 总额不变而改变。
    db.openHelper.writableDatabase.execSQL(
        "UPDATE `postings` SET `accountId` = ? WHERE `id` = ?",
        arrayOf<Any>(newCashAccountId, cashPosting.id)
    )
    db.openHelper.writableDatabase.execSQL(
        "UPDATE `transactions` SET `fundingAccountId` = ?, `fundingStatus` = 'CONFIRMED' WHERE `id` = ?",
        arrayOf<Any>(newCashAccountId, txId)
    )
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.UPDATE.name, entityType = "transaction",
            entityId = txId,
            detail = "funding reclass ${cashPosting.accountId} -> $newCashAccountId; $reason; C unchanged"
        )
    )
}

/**
 * 将一笔活动 UNALLOCATED_REFUND 重分配到指定账单/独立期次；旧行 REVERSED，
 * 追加 REFUND_BILL/REFUND_PERIOD，剩余仍为 UNALLOCATED_REFUND；A 减少、O 减少、Δ 不变。
 */
suspend fun MonertiaRepository.reallocateRefundCredit(
    adjustmentId: Long,
    targetBillId: Long? = null,
    targetPeriodId: Long? = null,
    amountCents: Long? = null,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
) {
    db.withTransaction {
        val adj = db.creditAdjustmentDao().getById(adjustmentId) ?: error("退款调整不存在")
        require(adj.status == CreditRecordStatus.ACTIVE.name) { "只有活动退款调整可以重分配" }
        require(adj.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND.name) {
            "只有未分配的退款调整可以重分配"
        }
        require((targetBillId == null) != (targetPeriodId == null)) { "必须且只能指定一个目标（账单或期次）" }
        val productId = adj.creditAccountId
        checkInstallmentReview(reviewed,productId,now)
        val amount = amountCents ?: adj.amountCents
        require(amount > 0 && amount <= adj.amountCents) { "重分配金额必须大于 0 且不超过原未分配金额" }
        val targetKind: ObligationAdjustmentKind
        val targetName: String
        if (targetBillId != null) {
            val bill = db.creditBillDao().getById(targetBillId) ?: error("账单不存在")
            require(bill.creditAccountId == productId) { "账单不属于该退款的产品" }
            require(bill.status != CreditBillStatus.VOIDED.name) { "已作废账单不能接收退款调整" }
            val adjExisting = activeBillAdjustment(bill.id)
            val effective = bill.billAmountCents - adjExisting
            require(effective - bill.paidCents >= amount) {
                "目标账单剩余有效应还不足：可分配 ${effective - bill.paidCents}"
            }
            targetKind = ObligationAdjustmentKind.REFUND_BILL
            targetName = "bill#${bill.id}"
        } else {
            val period = db.creditPeriodDao().getById(targetPeriodId!!) ?: error("期次不存在")
            require(period.creditAccountId == productId) { "期次不属于该退款的产品" }
            require(db.creditPlanDao().getById(period.planId)?.status == InstallmentPlanStatus.ACTIVE.name) { "分期计划已变化" }
            if (reviewed != null) require(reviewed.product.periods.any { it.period.id == period.id && !it.needsReview }) {
                "请先核对历史期次"
            }
            require(period.includedInBillId == null) { "已并入账单的期次不能直接接收退款调整，请调整账单" }
            require(period.status != InstallmentPeriodStatus.VOIDED.name) { "已作废期次不能接收退款调整" }
            val adjExisting = activePeriodAdjustment(period.id)
            val effective = period.totalDueCents - adjExisting
            require(effective - period.paidCents >= amount) {
                "目标期次剩余有效应还不足：可分配 ${effective - period.paidCents}"
            }
            targetKind = ObligationAdjustmentKind.REFUND_PERIOD
            targetName = "period#${period.id}"
        }
        val rows = com.monertia.app.data.db.CreditObligationAdjustmentEntity(
            creditAccountId = productId,
            billId = targetBillId,
            periodId = targetPeriodId,
            planId = adj.planId,
            refundTxId = adj.refundTxId,
            kind = targetKind.name,
            amountCents = amount,
            status = CreditRecordStatus.ACTIVE.name, createdAt = now
        )
        // 旧行软置 REVERSED；如为部分重分配，追加剩余 UNALLOCATED_REFUND。
        db.creditAdjustmentDao().update(adj.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now))
        if (amount < adj.amountCents) {
            db.creditAdjustmentDao().insert(
                adj.copy(
                    id = 0L, amountCents = adj.amountCents - amount,
                    status = CreditRecordStatus.ACTIVE.name,
                    createdAt = now
                )
            )
        }
        db.creditAdjustmentDao().insert(rows)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_obligation_adjustment",
                entityId = adjustmentId,
                detail = "reallocate UNALLOCATED_REFUND ${amount} -> $targetName; old row REVERSED"
            )
        )
        reconcileObligations(now)
    }
    refresh(now)
}

/**
 * 确认银行证据给出的扣款账户重分类：移动现金分录并标记待确认已处理。
 * 忽略则调用既有 dismissPending，交易保持 PROVISIONAL。
 */
suspend fun MonertiaRepository.confirmFundingReclass(
    pendingId: Long,
    now: Long = System.currentTimeMillis(),
    targetId: Long? = null,
    expected: FundingReview? = null
): Long {
    val txId = db.withTransaction {
        val live = db.fundingReview(pendingId, now)
        require(expected == null || expected == live) { "原交易或扣款账户已变化，请重新核对" }
        val resolvedTxId = live.transaction.id
        val target = targetId ?: live.event.suggestedAccountId ?: error("缺少建议扣款账户")
        if (target != live.originalId) {
            reclassifyFundingInTx(resolvedTxId, target, reason = "用户核对银行凭证", now = now)
        } else {
            db.transactionDao().update(live.transaction.copy(fundingAccountId = target, fundingStatus = FundingStatus.CONFIRMED.name))
        }
        val current = db.pendingDao().getById(pendingId) ?: error("待确认事件不存在")
        db.pendingDao().update(
            current.copy(
                status = PendingStatus.CONFIRMED.name,
                resolvedTxId = resolvedTxId,
                lastEvidenceAt = now,
                note = (current.note + if (target == live.originalId) " 已保留原账户" else " 已确认改扣款账户").trim()
            )
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.PENDING_CONFIRM.name, entityType = "pending",
                entityId = pendingId, detail = "funding reclass confirmed -> tx $resolvedTxId account $target"
            )
        )
        resolvedTxId
    }
    refresh(now)
    return txId
}

/**
 * 补录已有分期（旧入口，保留兼容）：不产生消费交易，只新增义务；用于 LEGACY 旧欠款对账。
 *
 * M6 修复：
 * - 首期拿余数（[MonthlyCreditSchedule.splitRemaining]），不再把尾差留到末期；
 * - 历史未知不按日期判逾期：`M6_REVIEW_BEFORE=<创建日>` 之前的未还期次由引擎标 needsReview；
 * - 只拆明细：优先吸收未解释欠款 / 已导入聚合排期 / 期初本期应还，超过可拆分范围会拒绝；
 * - 不补造历史还款流水（已过期次仍为 PENDING/待核，不生成 REPAID 记录）。
 */
suspend fun MonertiaRepository.recordLegacyPlan(
    creditAccountId: Long,
    totalDueCents: Long,
    totalPeriods: Int,
    firstDueEpochDay: Long,
    title: String,
    now: Long = System.currentTimeMillis(),
    reviewed: InstallmentReviewBasis? = null
): Long {
    val planId = db.withTransaction {
        recordSimpleLegacyInTx(creditAccountId, totalDueCents, totalPeriods, firstDueEpochDay, title, now, reviewed)
    }
    refresh(now)
    return planId
}

internal suspend fun MonertiaRepository.recordSimpleLegacyInTx(
    creditAccountId: Long, totalDueCents: Long, totalPeriods: Int, firstDueEpochDay: Long, title: String,
    now: Long, reviewed: InstallmentReviewBasis?
): Long {
    SafeMoneyMath.requireWithinCeiling(totalDueCents, "分期总额")
    require(totalDueCents >= totalPeriods) { "每期至少需要 0.01 元" }
    require(totalPeriods in 1..120) { "期数必须为 1–120" }
    require(firstDueEpochDay > 0L) { "请选择下次还款日" }
    checkInstallmentReview(reviewed, creditAccountId, now)
    val account = db.accountDao().getById(creditAccountId) ?: error("信用账户不存在")
    require(account.kind == AccountKind.CREDIT.name) { "信用账户不存在" }
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == creditAccountId } ?: error("信用产品不存在")
    val absorb = m6AbsorbForNewLegacyPlan(
        productId = creditAccountId, amountCents = totalDueCents,
        deltaBeforeForUnknown = product.deltaCents, label = "补录金额", now = now
    )
    val deltaAfter = product.deltaCents + absorb.totalCents - totalDueCents
    check(deltaAfter >= minOf(product.deltaCents, 0L)) {
        "补录后待核差额异常（${Money.format(deltaAfter)}），已取消"
    }
    val today = m6NowDay(zone, now)
    val dueDates = MonthlyCreditSchedule.monthlyDueDates(firstDueEpochDay, totalPeriods)
    val amounts = MonthlyCreditSchedule.splitRemaining(totalDueCents, totalPeriods)
    val id = db.creditPlanDao().insert(
        CreditInstallmentPlanEntity(
            creditAccountId = creditAccountId, purchaseTxId = null, title = title,
            principalCents = totalDueCents, feeTotalCents = 0, prepaidAppliedCents = 0,
            totalDueCents = totalDueCents, totalPeriods = totalPeriods,
            startEpochDay = today, legacy = true,
            status = InstallmentPlanStatus.ACTIVE.name,
            note = "${M6_BACKFILL_TAG}:total=$totalPeriods;remain=$totalPeriods;past=0;" +
                "${M6_REVIEW_BEFORE_TAG}$today;absorbedUnknown=${absorb.unknownCents};" +
                "absorbedAggregate=${absorb.aggregateCents};absorbedOpening=${absorb.openingCents}",
            createdAt = now, updatedAt = now
        )
    )
    db.creditPeriodDao().insertAll(
        amounts.mapIndexed { index, amount ->
            CreditInstallmentPeriodEntity(
                planId = id, creditAccountId = creditAccountId, periodIndex = index + 1,
                dueDate = dueDates[index],
                totalDueCents = amount, paidCents = 0, status = InstallmentPeriodStatus.PENDING.name,
                createdAt = now, updatedAt = now
            )
        }
    )
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.CREATE.name, entityType = "credit_installment_plan",
            entityId = id, detail = "legacy plan backfill totalDue=$totalDueCents periods=$totalPeriods " +
                "reviewBefore=$today (no new consumption, history unknown not overdue) " +
                "absorbedUnknown=${absorb.unknownCents} absorbedAggregate=${absorb.aggregateCents} " +
                "absorbedOpening=${absorb.openingCents}"
        )
    )
    return id
}
