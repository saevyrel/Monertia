package com.monertia.core.credit

import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf

/**
 * M2 信用账本/义务/预算基础引擎。
 *
 * 原则：
 * - 信用账户净头寸（快照+分录）是 D/P 的唯一真相；账单/期次只是义务计划。
 * - 原账单/期次/计划金额不可被退款改写；退款只追加 `credit_obligation_adjustments`。
 * - P 只由完整信用消费的负记账消耗；不存在 PREPAID 非现金分配。
 * - A_unallocated = 活动 UNALLOCATED 还款分配 + 活动 UNALLOCATED_REFUND 调整。
 * - Δ 逐产品计算，不允许用 A 产品正差额抵消 B 产品负差额。
 */
object CreditEngine {

    fun evaluate(inputs: CreditInputs): CreditEngineResult {
        val accounts = inputs.accounts.filter { it.kind == AccountKind.CREDIT && !it.archived }
        val accountIds = accounts.map { it.id }.toSet()
        val txById = inputs.transactions.associateBy { it.id }
        val profileByAccount = inputs.profiles.associateBy { it.accountId }
        val billById = inputs.bills.associateBy { it.id }
        val periodById = inputs.periods.associateBy { it.id }
        val planById = inputs.plans.associateBy { it.id }

        val activePlans = inputs.plans.filter { it.status != InstallmentPlanStatus.VOIDED }
        val activePlanIds = activePlans.map { it.id }.toSet()
        val activeFeeLinks = inputs.feeLinks.filter {
            it.status == CreditRecordStatus.ACTIVE && it.planId in activePlanIds
        }
        val activeBillItems = inputs.billItems.filter {
            it.status == CreditRecordStatus.ACTIVE && billById[it.billId]?.status != CreditBillStatus.VOIDED
        }
        val linkedTxIds: Set<Long> = buildSet {
            addAll(activePlans.mapNotNull { it.purchaseTxId })
            addAll(activeFeeLinks.map { it.txId })
            addAll(activeBillItems.mapNotNull { it.txId })
        }

        val activeAdjustments = inputs.adjustments.filter { it.status == CreditRecordStatus.ACTIVE }
        val periodAdjustments = activeAdjustments
            .filter { it.periodId != null }
            .groupBy { it.periodId!! }
            .mapValues { (_, list) -> list.sumExactOf { it.amountCents } }
        // A moved refund retains its source plan for audit. Only the receiving obligation
        // changes a plan's effective amount, including for rows saved before this distinction.
        val billedPlans = inputs.periods.mapNotNull { p -> p.includedInBillId?.let { it to p.planId } }.toSet()
        val planAdjustments = activeAdjustments.mapNotNull { row ->
            val target = when (row.kind) {
                ObligationAdjustmentKind.UNALLOCATED_REFUND -> null
                ObligationAdjustmentKind.REFUND_PERIOD -> row.periodId?.let { periodById[it]?.planId }
                ObligationAdjustmentKind.REFUND_BILL -> row.planId?.takeIf { plan ->
                    row.billId != null && (row.billId to plan) in billedPlans
                }
                else -> row.planId
            }
            target?.let { it to row.amountCents }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, list) -> list.sumExactOf { it } }
        val billAdjustments = activeAdjustments
            .filter { it.billId != null }
            .groupBy { it.billId!! }
            .mapValues { (_, list) -> list.sumExactOf { it.amountCents } }
        val refundUnallocatedByProduct = activeAdjustments
            .filter { it.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND }
            .groupBy { it.creditAccountId }
            .mapValues { (_, list) -> list.sumExactOf { it.amountCents } }

        // 计算退款/已归属信息（过滤 historicalOnly 与未来交易；逐产品再过滤快照截点，保证与 balanceAt 一致）
        val refundsByOriginalRaw = inputs.transactions
            .filter {
                it.status == TxStatus.POSTED &&
                    !it.historicalOnly &&
                    it.occurredAt <= inputs.now &&
                    it.type == TxType.REFUND_CREDIT &&
                    it.refundOfTxId != null
            }
            .groupBy { it.refundOfTxId!! }

        // 按产品活跃分配
        val allocationsByProduct = mutableMapOf<Long, MutableList<CreditRepaymentAllocation>>()
        val unallocatedByProduct = mutableMapOf<Long, Long>()
        val allocationErrors = mutableListOf<String>()
        for (alloc in inputs.allocations) {
            if (alloc.status != CreditRecordStatus.ACTIVE) continue
            val tx = txById[alloc.txId]
            val productId = when (alloc.kind) {
                RepaymentAllocationKind.BILL -> alloc.billId?.let { billById[it]?.creditAccountId }
                RepaymentAllocationKind.PERIOD -> alloc.periodId?.let { periodById[it]?.creditAccountId }
                else -> tx?.postings?.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
            }
            if (productId == null || productId !in accountIds) {
                allocationErrors.add("分配 ${alloc.id} 无法归属到信用产品")
                continue
            }
            allocationsByProduct.getOrPut(productId) { mutableListOf() }.add(alloc)
            if (alloc.kind == RepaymentAllocationKind.UNALLOCATED) {
                unallocatedByProduct[productId] = SafeMoneyMath.addExact(
                    unallocatedByProduct[productId] ?: 0L,
                    alloc.amountCents
                )
            }
            if (tx == null || tx.status != TxStatus.POSTED) {
                allocationErrors.add("活动分配 ${alloc.id} 关联的交易不是 POSTED")
            }
        }

        // 按产品活动调整
        val adjustmentsByProduct = activeAdjustments.groupBy { it.creditAccountId }
        val errors = allocationErrors.toMutableList()
        val productStatesErrors = mutableListOf<String>()
        val daysToIncome = inputs.nextIncomeDateEpochDay?.let {
            if (it >= inputs.todayEpochDay) (it - inputs.todayEpochDay).toInt() else 0
        } ?: 0
        val hDays = maxOf(inputs.daysLeft, inputs.coverageDays, daysToIncome)

        val productStates = accounts.map { account ->
            val profile = profileByAccount[account.id]
            val productErrors = mutableListOf<String>()
            val net = LedgerEngine.balanceAt(account.id, inputs.snapshots, inputs.transactions, inputs.now)
            val debt = maxOf(0L, -net)
            val prepaid = maxOf(0L, net)

            val productBills = inputs.bills.filter { it.creditAccountId == account.id }
            val productPlans = inputs.plans.filter { it.creditAccountId == account.id }
            val productPeriods = inputs.periods.filter { it.creditAccountId == account.id }
            val productAllocations = allocationsByProduct[account.id].orEmpty()
            val productRefundAdjustments = adjustmentsByProduct[account.id].orEmpty()
            val productUnallocated = SafeMoneyMath.addExact(
                unallocatedByProduct[account.id] ?: 0L,
                refundUnallocatedByProduct[account.id] ?: 0L
            )

            // 未出账：未归属计划的消费净额（毛额-应用溢缴-已退款）
            val linkedToBill = activeBillItems.mapNotNull { it.txId }.toSet()
            val linkedToPlan = activePlans.mapNotNull { it.purchaseTxId }.toSet() +
                activeFeeLinks.map { it.txId }.toSet()

            val snapAfter = LedgerEngine.latestSnapshot(inputs.snapshots, account.id, inputs.now)?.asOf ?: Long.MIN_VALUE
            val unbilled = mutableListOf<CreditUnbilledState>()
            var unbilledTotal = 0L
            for (tx in inputs.transactions) {
                if (tx.status != TxStatus.POSTED || tx.historicalOnly || tx.type != TxType.EXPENSE_CREDIT) continue
                if (tx.occurredAt <= snapAfter || tx.occurredAt > inputs.now) continue
                val creditAccountId = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
                    ?: tx.fundingAccountId
                    ?: continue
                if (creditAccountId != account.id) continue
                if (tx.prepaidAppliedCents < 0 || tx.prepaidAppliedCents > tx.amountCents) {
                    productErrors.add("交易 ${tx.id} prepaidAppliedCents 超界")
                }
                if (tx.id in linkedTxIds && (tx.id in linkedToBill || tx.id in linkedToPlan)) continue
                val contribution = (tx.amountCents - tx.prepaidAppliedCents).coerceAtLeast(0)
                val rawRefunded = refundsByOriginalRaw[tx.id].orEmpty()
                    .filter { it.occurredAt > snapAfter }
                    .sumExactOf { it.amountCents }
                val refunded = rawRefunded.coerceAtMost(contribution)
                val remaining = (contribution - refunded).coerceAtLeast(0)
                if (rawRefunded > contribution) {
                    productErrors.add("交易 ${tx.id} 退款超过其净贡献")
                }
                // 净贡献为 0 且已归属的消费仍不进入 U；未归属且剩余 0 保留以展示已全额退款
                if (remaining > 0 || contribution > 0) {
                    unbilled.add(
                        CreditUnbilledState(
                            tx = tx, creditAccountId = account.id, contributionCents = contribution,
                            refundedCents = refunded, remainingCents = remaining
                        )
                    )
                    unbilledTotal = SafeMoneyMath.addExact(unbilledTotal, remaining)
                }
            }

            // 账单
            val billStates = productBills.map { bill ->
                val adj = billAdjustments[bill.id] ?: 0L
                val effective = (bill.billAmountCents - adj).coerceAtLeast(0)
                val voided = bill.status == CreditBillStatus.VOIDED
                val overdue = !voided && bill.dueDate < inputs.todayEpochDay && (effective - bill.paidCents) > 0
                val inWindow = !voided && (overdue || bill.dueDate <= inputs.todayEpochDay + hDays)
                val linkedPeriods = productPeriods.filter { it.includedInBillId == bill.id }.map { it.id }
                val linkedItems = activeBillItems.filter { it.billId == bill.id }
                val linkedTxs = linkedItems.mapNotNull { it.txId }
                val linkedItemIds = linkedItems.map { it.id }
                val activeAlloc = productAllocations.filter {
                    it.kind == RepaymentAllocationKind.BILL && it.billId == bill.id
                }.sumExactOf { it.amountCents }
                if (adj > bill.billAmountCents) productErrors.add("账单 ${bill.id} 退款调整超过原金额")
                CreditBillState(
                    bill = bill,
                    effectiveDueCents = effective,
                    paidCents = bill.paidCents,
                    outstandingCents = if (voided) 0L else (effective - bill.paidCents).coerceAtLeast(0),
                    overdue = overdue,
                    inWindow = inWindow,
                    linkedPeriodIds = linkedPeriods,
                    linkedTxIds = linkedTxs,
                    linkedBillItemIds = linkedItemIds,
                    linkedItems = linkedItems,
                    linkedTransactions = linkedTxs.mapNotNull { id -> txById[id]?.let { id to it } }.toMap(),
                    activeRefundAdjustmentsCents = adj,
                    activeAllocationCents = activeAlloc
                )
            }

            // 期次与计划
            val planStates = productPlans.map { plan ->
                val voided = plan.status == InstallmentPlanStatus.VOIDED
                val planPeriods = productPeriods.filter { it.planId == plan.id }
                val feeLinks = activeFeeLinks.filter { it.planId == plan.id }
                val planAdj = planAdjustments[plan.id] ?: 0L
                if (plan.totalDueCents != plan.principalCents + plan.feeTotalCents - plan.prepaidAppliedCents) {
                    productErrors.add("计划 ${plan.id} 原始金额公式不一致")
                }
                if (planPeriods.sumExactOf { it.totalDueCents } != plan.totalDueCents) {
                    productErrors.add("计划 ${plan.id} 期次合计不等于 totalDue")
                }
                if (planPeriods.size != plan.totalPeriods) {
                    productErrors.add("计划 ${plan.id} 期数不一致")
                }
                // M6：历史未知期次不按到期日判逾期；只有明确到期未付才计入逾期/近期应还。
                val reviewBefore = MonthlyCreditSchedule.reviewBeforeEpochDay(
                    legacy = plan.legacy, note = plan.note, startEpochDay = plan.startEpochDay
                )
                val periodStates = planPeriods.map { period ->
                    val pAdj = periodAdjustments[period.id] ?: 0L
                    val pEffective = (period.totalDueCents - pAdj).coerceAtLeast(0)
                    if (pAdj > period.totalDueCents) productErrors.add("期次 ${period.id} 退款调整超过原金额")
                    if (pEffective < period.paidCents) productErrors.add("期次 ${period.id} 有效应还低于已还")
                    val included = period.includedInBillId != null
                    val pVoided = voided || period.status == InstallmentPeriodStatus.VOIDED
                    val includedBillPaid = included && billById[period.includedInBillId]?.status == CreditBillStatus.PAID
                    val displayPaid = if (includedBillPaid) pEffective else period.paidCents
                    val unpaid = (pEffective - period.paidCents) > 0
                    val needsReview = !pVoided && !included && unpaid && reviewBefore != null &&
                        period.dueDate < reviewBefore
                    val overdue = !pVoided && !included && !needsReview && unpaid &&
                        period.dueDate < inputs.todayEpochDay
                    val inWindow = !pVoided && !included && !needsReview &&
                        (overdue || period.dueDate <= inputs.todayEpochDay + hDays)
                    CreditPeriodState(
                        period = period,
                        planTitle = plan.title,
                        effectiveDueCents = pEffective,
                        paidCents = displayPaid,
                        outstandingCents = if (pVoided || included) 0L else (pEffective - period.paidCents).coerceAtLeast(0),
                        overdue = overdue,
                        inWindow = inWindow,
                        includedInBill = included,
                        activeRefundAdjustmentsCents = pAdj,
                        needsReview = needsReview
                    )
                }
                val paid = periodStates.sumExactOf { it.paidCents }
                val outstanding = periodStates.sumExactOf {
                    if (it.period.status == InstallmentPeriodStatus.VOIDED) 0L
                    else (it.effectiveDueCents - it.paidCents).coerceAtLeast(0)
                }
                CreditPlanState(
                    plan = plan,
                    periods = periodStates,
                    grossCents = plan.principalCents + plan.feeTotalCents,
                    effectiveTotalDueCents = (plan.totalDueCents - planAdj).coerceAtLeast(0),
                    paidCents = paid,
                    outstandingCents = outstanding,
                    activeRefundAdjustmentsCents = planAdj,
                    activeFeeLinksCents = feeLinks.sumExactOf { it.amountCents },
                    activeFeeLinkTxIds = feeLinks.map { it.txId },
                    voided = voided,
                    needsReview = periodStates.any { it.needsReview },
                    historicalPeriods = MonthlyCreditSchedule.historicalPeriodsOf(plan.note)
                )
            }
            val periodStates = planStates.flatMap { it.periods }

            // O/Q
            val oBills = billStates.sumExactOf { it.outstandingCents }
            val oPeriods = periodStates.sumExactOf { it.outstandingCents }
            val qRaw = SafeMoneyMath.addExact(
                billStates.filter { it.inWindow }.sumExactOf { it.outstandingCents },
                periodStates.filter { it.inWindow }.sumExactOf { it.outstandingCents }
            )
            val overdue = SafeMoneyMath.addExact(
                billStates.sumExactOf { if (it.overdue) it.outstandingCents else 0L },
                periodStates.sumExactOf { if (it.overdue) it.outstandingCents else 0L }
            )
            val qEff = SafeMoneyMath.subExact(qRaw, productUnallocated).coerceAtLeast(0)
            val delta = SafeMoneyMath.subExact(
                SafeMoneyMath.subExact(SafeMoneyMath.addExact(debt, productUnallocated), SafeMoneyMath.addExact(oBills, oPeriods)),
                unbilledTotal
            )
            // debt 已扣除还款。待分配金额只能与扣款前的应还合计比较，不能与剩余欠款比较。
            val totalObligAndUnbilled = SafeMoneyMath.addExact(SafeMoneyMath.addExact(oBills, oPeriods), unbilledTotal)
            if (productUnallocated > totalObligAndUnbilled) productErrors.add("待分配金额超过账单、分期和未出账合计")
            if (profile == null) productErrors.add("缺少信用资料")
            if (delta != 0L) productErrors.add("待核对差额 ${Money.format(delta)}")
            val dueOk = billStates.all { it.bill.dueDate > 0 } && periodStates.all { it.period.dueDate > 0 }
            if (!dueOk) productErrors.add("存在缺少到期日的义务")
            val dataComplete = productErrors.isEmpty()
            productStatesErrors.addAll(productErrors.map { "${account.name}：$it" })

            CreditProductState(
                accountId = account.id,
                name = account.name,
                profile = profile,
                netCents = net,
                debtCents = debt,
                prepaidCents = prepaid,
                obligationBillsCents = oBills,
                obligationPeriodsCents = oPeriods,
                obligationCents = SafeMoneyMath.addExact(oBills, oPeriods),
                unbilledCents = unbilledTotal,
                unallocatedCents = productUnallocated,
                qRawCents = qRaw,
                qEffCents = qEff,
                deltaCents = delta,
                overdueCents = overdue,
                activeAllocations = productAllocations,
                refundAdjustments = productRefundAdjustments,
                bills = billStates,
                plans = planStates,
                periods = periodStates,
                unbilled = unbilled,
                dataComplete = dataComplete
            )
        }

        val cash = LedgerEngine.cashCents(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)
        val debt = productStates.sumExactOf { it.debtCents }
        val prepaid = productStates.sumExactOf { it.prepaidCents }
        val obligation = productStates.sumExactOf { it.obligationCents }
        val unbilled = productStates.sumExactOf { it.unbilledCents }
        val unallocated = productStates.sumExactOf { it.unallocatedCents }
        val qRaw = productStates.sumExactOf { it.qRawCents }
        val qEff = productStates.sumExactOf { it.qEffCents }
        val delta = productStates.sumExactOf { it.deltaCents }
        val overdue = productStates.sumExactOf { it.overdueCents }
        val hasAccounts = accounts.isNotEmpty()
        val noneEligible = debt == 0L && prepaid == 0L && obligation == 0L && unbilled == 0L && unallocated == 0L
        val allComplete = hasAccounts && productStates.all { it.dataComplete } && allocationErrors.isEmpty()
        errors.addAll(productStatesErrors)
        val state = when {
            inputs.storedCreditState == CreditState.CONFIRMED_NONE && inputs.overviewConfirmed && noneEligible ->
                CreditState.CONFIRMED_NONE
            inputs.overviewConfirmed && allComplete -> CreditState.COMPLETE
            inputs.storedCreditState == CreditState.ESTIMATED && debt > 0 -> CreditState.ESTIMATED
            inputs.storedCreditState == CreditState.LEGACY && hasAccounts -> CreditState.LEGACY
            hasAccounts -> CreditState.INCOMPLETE
            else -> CreditState.UNKNOWN
        }
        return CreditEngineResult(
            products = productStates,
            totals = CreditTotals(
                cashCents = cash,
                creditNetCents = SafeMoneyMath.subExact(prepaid, debt),
                debtCents = debt,
                prepaidCents = prepaid,
                obligationCents = obligation,
                unbilledCents = unbilled,
                unallocatedCents = unallocated,
                qRawCents = qRaw,
                qEffCents = qEff,
                deltaCents = delta,
                overdueCents = overdue,
                netWorthCents = SafeMoneyMath.netExact(cash, prepaid, debt, "信用净值")
            ),
            state = state,
            dataComplete = allComplete && delta == 0L,
            noneEligible = noneEligible,
            overviewConfirmed = inputs.overviewConfirmed,
            hasCreditAccounts = hasAccounts,
            coverageDays = inputs.coverageDays,
            hDays = hDays,
            nextIncomeDateEpochDay = inputs.nextIncomeDateEpochDay,
            bills = productStates.flatMap { it.bills },
            plans = productStates.flatMap { it.plans },
            periods = productStates.flatMap { it.periods },
            unbilled = productStates.flatMap { it.unbilled },
            errors = errors
        )
    }

}
