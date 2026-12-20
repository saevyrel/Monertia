package com.monertia.app.ui.m5.screens

import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import com.monertia.app.ui.m5.M5Route
import java.time.LocalDate
import java.time.YearMonth

/** Unbilled installment periods only. A billed period is still visible in the
 * plan history, but is already accounted for on its bill. */
internal data class InstallmentDue(
    val productId: Long, val productName: String, val planId: Long,
    val title: String, val number: Int, val part: CreditPeriodState
) {
    val date: LocalDate get() = LocalDate.ofEpochDay(part.period.dueDate)
    val month: YearMonth get() = YearMonth.from(date)
    val destination get() = M5Route.InstallmentDetail(productId, planId, part.period.id)
}

internal fun CreditPlanState.numberOf(part: CreditPeriodState): Int =
    historicalPeriods.takeIf { it in 0..(120 - periods.size) }?.plus(part.period.periodIndex)
        ?: part.period.periodIndex

internal fun CreditPeriodState.separateDue() =
    !includedInBill && period.includedInBillId == null && period.status != InstallmentPeriodStatus.VOIDED &&
        outstandingCents > 0L

internal fun CreditPlanState.separateBalance(): Long =
    if (voided) 0L else periods.filter { it.separateDue() }.sumExactOf { it.outstandingCents }

internal fun installmentDues(products: List<CreditProductState>): List<InstallmentDue> =
    products.flatMap { product ->
        product.plans.filterNot { it.voided }.flatMap { plan ->
            plan.periods.filter { it.separateDue() }.map { part ->
                InstallmentDue(product.accountId, product.name, plan.plan.id, plan.plan.title,
                    plan.numberOf(part), part)
            }
        }
    }.sortedWith(compareBy({ it.part.period.dueDate }, { it.productId }, { it.planId }, { it.number }))

internal fun CreditProductState.voidBlock(plan: CreditPlanState): String? {
    val ids = plan.periods.map { it.period.id }.toSet()
    return when {
        plan.voided -> "计划已作废"
        plan.periods.any { it.includedInBill } -> "已有期次并入账单，请先拆出"
        plan.paidCents > 0L || activeAllocations.any { it.periodId in ids } -> "已有还款分配"
        plan.activeFeeLinksCents > 0L -> "已追加手续费"
        refundAdjustments.any { it.planId == plan.plan.id || it.periodId in ids } -> "已有退款或纠正记录"
        else -> null
    }
}

internal fun CreditPlanState.lastFeeTarget() = if (voided) null else periods.filter {
    !it.includedInBill && it.period.status != InstallmentPeriodStatus.VOIDED
}.maxByOrNull { it.period.periodIndex }

internal fun CreditPlanState.stateLabel() = when {
    voided -> "已作废"
    periods.any { it.overdue && it.separateDue() } -> "有逾期"
    needsReview -> "历史待核"
    periods.any { it.includedInBill } && separateBalance() == 0L -> "已并入账单"
    separateBalance() == 0L -> "已结清"
    else -> "进行中"
}

internal fun CreditProductState.planNumber(part: CreditPeriodState): Int =
    plans.firstOrNull { it.plan.id == part.period.planId }?.numberOf(part) ?: part.period.periodIndex

