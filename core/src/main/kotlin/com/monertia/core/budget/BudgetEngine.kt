package com.monertia.core.budget

import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import java.time.ZoneId

/**
 * 预算 v0.3：日初基准 + 资金分配。
 *
 * baseline = max(当天 00:00, 当天首个余额快照时刻, 当天显式重算时刻)
 * U_b = A_b - E_b - R_b
 * plan = floorDiv(U_b, daysLeft)
 * spent = Σ (baseline, now] 内 DAILY allocation 净额
 * remaining = plan - spent
 */
object BudgetEngine {

    data class Inputs(
        val accounts: List<Account>,
        val snapshots: List<BalanceSnapshot>,
        val transactions: List<LedgerTransaction>,
        val emergency: EmergencyState,
        val fixedCosts: List<FixedCost>,
        val cycle: BudgetCycle?,
        val existingPlan: DayPlan? = null,
        /** 用户/校准触发的显式重算时刻；非空时忽略 existingPlan，重建当天计划。 */
        val forcedResetAt: Long? = null,
        val now: Long,
        val zone: ZoneId
    )

    fun evaluate(inputs: Inputs): BudgetSnapshot {
        val epochDay = TimeX.epochDay(inputs.now, inputs.zone)
        val available = LedgerEngine.availableCents(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)
        val cash = LedgerEngine.cashCents(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)
        val creditNet = LedgerEngine.creditNetCents(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)
        val emergencyCents = inputs.emergency.balanceAt(inputs.now)
        val reserveCents = LedgerEngine.reserveCents(inputs.fixedCosts, inputs.now)
        val creditViews = LedgerEngine.creditViews(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)
        val cycle = inputs.cycle

        if (cycle == null) {
            return BudgetSnapshot(
                status = BudgetStatus.NOT_STARTED, cycleId = null, epochDay = epochDay, daysLeft = 0,
                cashCents = cash, creditNetCents = creditNet, availableCents = available,
                emergencyCents = emergencyCents, reserveCents = reserveCents,
                freeCents = LedgerEngine.freeCents(available, emergencyCents, reserveCents),
                planCents = 0, spentCents = 0, remainingCents = 0, plan = null, planIsNew = false,
                recalcRequired = false, creditAccounts = creditViews,
                message = "尚未设置资金周期"
            )
        }
        if (epochDay < cycle.startEpochDay) {
            return BudgetSnapshot(
                status = BudgetStatus.NOT_STARTED, cycleId = cycle.id, epochDay = epochDay, daysLeft = 0,
                cashCents = cash, creditNetCents = creditNet, availableCents = available,
                emergencyCents = emergencyCents, reserveCents = reserveCents,
                freeCents = LedgerEngine.freeCents(available, emergencyCents, reserveCents),
                planCents = 0, spentCents = 0, remainingCents = 0, plan = null, planIsNew = false,
                recalcRequired = false, creditAccounts = creditViews,
                message = "周期尚未开始"
            )
        }
        if (epochDay > cycle.endEpochDay) {
            return BudgetSnapshot(
                status = BudgetStatus.CYCLE_ENDED, cycleId = cycle.id, epochDay = epochDay, daysLeft = 0,
                cashCents = cash, creditNetCents = creditNet, availableCents = available,
                emergencyCents = emergencyCents, reserveCents = reserveCents,
                freeCents = LedgerEngine.freeCents(available, emergencyCents, reserveCents),
                planCents = 0, spentCents = 0, remainingCents = 0, plan = null, planIsNew = false,
                recalcRequired = false, creditAccounts = creditViews,
                message = "周期已结束，请开启新周期"
            )
        }

        val daysLeft = (cycle.endEpochDay - epochDay + 1).toInt()
        val baseline = baselineAt(epochDay, inputs, forcedResetAt = inputs.forcedResetAt)
        val availableAtBaseline = LedgerEngine.availableCents(inputs.accounts, inputs.snapshots, inputs.transactions, baseline)
        val emergencyAtBaseline = inputs.emergency.balanceAt(baseline)
        val reserveAtBaseline = LedgerEngine.reserveCents(inputs.fixedCosts, baseline)
        val freeAtBaseline = LedgerEngine.freeCents(availableAtBaseline, emergencyAtBaseline, reserveAtBaseline)
        val planCents = Math.floorDiv(freeAtBaseline, daysLeft.toLong())

        val resetting = inputs.forcedResetAt != null
        val plan = if (resetting) {
            DayPlan(
                id = 0, cycleId = cycle.id, epochDay = epochDay, baselineAt = baseline, daysLeft = daysLeft,
                availableAtBaseline = availableAtBaseline, emergencyAtBaseline = emergencyAtBaseline,
                reserveAtBaseline = reserveAtBaseline, freeAtBaseline = freeAtBaseline, planCents = planCents,
                wasReset = true
            )
        } else {
            inputs.existingPlan ?: DayPlan(
                id = 0, cycleId = cycle.id, epochDay = epochDay, baselineAt = baseline, daysLeft = daysLeft,
                availableAtBaseline = availableAtBaseline, emergencyAtBaseline = emergencyAtBaseline,
                reserveAtBaseline = reserveAtBaseline, freeAtBaseline = freeAtBaseline, planCents = planCents
            )
        }

        val spent = LedgerEngine.dailySpentBetween(inputs.transactions, plan.baselineAt, inputs.now)
        val recalcRequired = inputs.transactions.any { tx ->
            tx.status == TxStatus.POSTED &&
                tx.occurredAt < plan.baselineAt &&
                tx.createdAt > plan.createdAt
        }
        return BudgetSnapshot(
            status = BudgetStatus.ACTIVE,
            cycleId = cycle.id,
            epochDay = epochDay,
            daysLeft = daysLeft,
            cashCents = cash,
            creditNetCents = creditNet,
            availableCents = available,
            emergencyCents = emergencyCents,
            reserveCents = reserveCents,
            freeCents = LedgerEngine.freeCents(available, emergencyCents, reserveCents),
            planCents = plan.planCents,
            spentCents = spent,
            remainingCents = plan.planCents - spent,
            plan = plan,
            planIsNew = resetting || inputs.existingPlan == null,
            recalcRequired = recalcRequired,
            creditAccounts = creditViews
        )
    }

    fun baselineAt(epochDay: Long, inputs: Inputs, forcedResetAt: Long? = null): Long {
        val dayStart = TimeX.at(epochDay, 0, 0, inputs.zone)
        var baseline = dayStart
        // 当天没有更早的余额快照时，日初基准退到当天首个快照，避免用不可信历史余额算预算。
        val hasSnapshotBeforeDay = inputs.snapshots.any { it.asOf < dayStart }
        if (!hasSnapshotBeforeDay) {
            val firstToday = inputs.snapshots
                .filter { TimeX.epochDay(it.asOf, inputs.zone) == epochDay }
                .minOfOrNull { it.asOf }
            if (firstToday != null && firstToday > baseline) baseline = firstToday
        }
        if (forcedResetAt != null && forcedResetAt > baseline) baseline = forcedResetAt
        return baseline
    }
}
