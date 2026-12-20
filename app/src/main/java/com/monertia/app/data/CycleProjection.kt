package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.credit.CreditEngine
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject

/** Only facts that affect the decision. A wall clock tick must not invalidate a review. */
data class CycleProjection(
    val closing: CycleClosingPreview?,
    val today: Long, val end: Long, val newCycle: Boolean, val carry: Boolean,
    val cash: Long, val emergency: Long, val topUp: Long, val topUpLimit: Long,
    val available: Long, val remaining: Long, val credit: Long,
    val fixed: Long, val partialCredit: Boolean, val preferences: BudgetPreferences
)

internal fun FixedCost.outstandingAtClose(): Long = Math.subtractExact(plannedCents, paidCents).coerceAtLeast(0)

internal suspend fun MonertiaRepository.closingFacts(
    data: MonertiaRepository.LoadedData, now: Long
): CycleClosingPreview? {
    val cycle = data.cycle ?: return null
    val day = TimeX.epochDay(now, zone)
    val previous = cycle.rolloverFromCycleId?.let { id ->
        db.cycleDao().getAll().firstOrNull { it.id == id && it.closedAt == cycle.createdAt }
            ?.let { runCatching { JSONObject(it.summaryJson) }.getOrNull() }
    }
    val lower = maxOf(TimeX.at(cycle.startEpochDay, 0, 0, zone), cycle.createdAt)
    val upper = minOf(now, cycle.closedAt ?: now, TimeX.at(cycle.endEpochDay + 1, 0, 0, zone) - 1)
    val lastId = previous?.optLong("lastTransactionId", Long.MAX_VALUE)
    val posted = data.transactions.filter {
        it.status == TxStatus.POSTED && !it.historicalOnly && it.occurredAt in lower..upper &&
            !(lastId != null && it.occurredAt == cycle.createdAt && it.id <= lastId)
    }
    val consumption = posted.sumExactOf {
        when (it.type) {
            TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT -> it.amountCents
            TxType.REFUND_CASH, TxType.REFUND_CREDIT -> -it.amountCents
            else -> 0L
        }
    }
    // Both entries remain POSTED. A reversal in a later cycle is negative in that cycle.
    val repaid = posted.filter { it.type == TxType.REPAYMENT }
        .sumExactOf { if (it.reversalOfTxId == null) it.amountCents else -it.amountCents }
    val fixed = data.fixedCosts.filter { it.cycleId == cycle.id }
    val unpaid = fixed.filter {
        (if (cycle.status == BudgetCycleStatus.ACTIVE)
            it.status == FixedCostStatus.PLANNED || it.status == FixedCostStatus.PARTIAL
        else it.status == FixedCostStatus.CYCLE_CLOSED) && it.outstandingAtClose() > 0
    }.sortedBy { it.id }
    val reserve = LedgerEngine.reserveCents(data.calendar(now, zone).budgetRows(data.fixedCosts, cycle, zone), now)
    val totals = CreditEngine.evaluate(loadCreditInputs(now)).totals
    val cash = LedgerEngine.cashCents(data.accounts, data.snapshots, data.transactions, now)
    val opening = if (previous?.has("cashCents") == true) previous.getLong("cashCents") else {
        // Do not manufacture an opening balance for old ledgers without a usable anchor.
        val eligible = db.accountDao().getAll().filter {
            it.kind == AccountKind.CASH.name && it.createdAt <= lower && it.includeInAvailable &&
                (!it.archived || (it.archivedAt ?: 0) > lower)
        }
        if (eligible.isEmpty() || eligible.any { LedgerEngine.latestSnapshot(data.snapshots, it.id, lower) == null }) null
        else eligible.sumExactOf { LedgerEngine.balanceAt(it.id, data.snapshots, data.transactions, lower) }
    }
    return CycleClosingPreview(
        cycle, day, cash, data.emergency.balanceAt(now), reserve, totals.qEffCents, totals.debtCents,
        totals.unbilledCents, unpaid, fixed.sumExactOf { it.paidCents }, consumption, repaid,
        unpaid.sumExactOf { it.outstandingAtClose() }, null,
        if (cycle.status == BudgetCycleStatus.CLOSED) cycle.closeReason else if (day > cycle.endEpochDay) "ENDED" else "ACTIVE",
        opening, (TimeX.epochDay(upper, zone) - cycle.startEpochDay + 1).coerceAtLeast(1L),
        data.transactions.maxOfOrNull { it.id } ?: 0
    )
}

suspend fun MonertiaRepository.cycleClosingPreview(now: Long = System.currentTimeMillis()): CycleClosingPreview? =
    db.withTransaction { closingFacts(loadAll(), now) }

/** Capture an immutable statement before changing any fixed row. Pending is distinct from carried. */
internal fun CycleClosingPreview.statement(now: Long, reason: String, carry: Boolean?): JSONObject {
    val c = requireNotNull(cycle)
    return JSONObject().apply {
        put("cycleId", c.id)
        put("startEpochDay", c.startEpochDay)
        put("endEpochDay", c.endEpochDay)
        put("closeReason", reason)
        put("closedAt", now)
        put("lastTransactionId", lastTransactionId)
        openingCashCents?.let { opening ->
            put("openingCashCents", opening)
            runCatching { Math.subtractExact(cashCents, opening) }.getOrNull()?.let { put("cashChangeCents", it) }
        }
        put("cashCents", cashCents)
        put("carryCashCents", cashCents)
        put("emergencyCents", emergencyCents)
        put("reserveCents", reserveCents)
        put("qEffCents", qEffCents)
        put("creditDebtCents", debtCents)
        put("unbilledCents", unbilledCents)
        put("consumptionCents", periodConsumptionCents)
        put("creditRepaidCents", creditRepaidCents)
        put("fixedPaidCents", fixedPaidInCycleCents)
        put("unpaidFixedCents", carriedFixedCents)
        put("carriedFixedCents", if (carry == true) carriedFixedCents else 0L)
        put("fixedDecision", when (carry) { true -> "CARRIED"; false -> "CANCELLED"; null -> "PENDING" })
        put("unpaidItems", JSONArray().apply {
            for (item in unpaidFixed) put(JSONObject().put("id", item.id).put("name", item.name)
                .put("amount", item.outstandingAtClose()))
        })
        put("elapsedDays", elapsedDays)
        put("dailyAvgCents", Math.floorDiv(periodConsumptionCents, elapsedDays))
    }
}

internal suspend fun MonertiaRepository.previewNewCycle(options: NewCycleOptions): CycleProjection =
    db.withTransaction { projectCycle(loadAll(), options.now, options) }

internal suspend fun MonertiaRepository.previewCycleTarget(end: Long, now: Long = System.currentTimeMillis()): CycleProjection =
    db.withTransaction { projectCycle(loadAll(), now, target = end) }

/** Use the real calendar, same credit inputs and policy as refresh. Never insert a scratch plan. */
internal suspend fun MonertiaRepository.projectCycle(
    data: MonertiaRepository.LoadedData, now: Long, options: NewCycleOptions? = null, target: Long? = null
): CycleProjection {
    val day = TimeX.epochDay(now, zone)
    val add = options?.emergencyTopUpCents ?: 0
    require(add >= 0) { "转入金额不能为负" }
    SafeMoneyMath.requireWithinCeiling(add, "应急金")
    val preview = closingFacts(data, now)
    val cycle = if (options == null) {
        val active = data.cycle?.takeIf { it.status == BudgetCycleStatus.ACTIVE } ?: error("当前没有进行中的周期")
        require(target != null && target in day..(day + 3659)) { "剩余天数应为 1 至 3660 天" }
        active.copy(endEpochDay = target)
    } else {
        require(options.days in 1..365) { "新周期应为 1 至 365 天" }
        BudgetCycle(-1, day, day + options.days - 1, createdAt = now, rolloverFromCycleId = data.cycle?.id)
    }
    require(cycle.startEpochDay <= day) { "周期还未开始，请核对日期" }
    val fixed = when {
        options == null -> data.fixedCosts
        !options.carryFixed -> data.fixedCosts.filter { it.paidTxId != null }.map {
            it.copy(status = FixedCostStatus.CARRIED)
        }
        else -> data.fixedCosts.filter { it.paidTxId != null }.map {
            it.copy(status = FixedCostStatus.CARRIED)
        } + preview?.unpaidFixed.orEmpty().map {
            FixedCost(it.id, cycle.id, it.name, it.outstandingAtClose(), it.dueAt, carriedFromId = it.id, note = it.note)
        }
    }
    val projected = data.copy(cycle = cycle, fixedCosts = fixed)
    val calendar = projected.calendar(now, zone)
    require(!calendar.damaged && !data.preferences.damaged) { "计划或预算设置异常，请先检查账本" }
    val credit = loadCreditInputs(now).copy(daysLeft = Math.toIntExact(cycle.endEpochDay - day + 1))
    val inputs = CashflowBudgetEngine.Inputs(
        accounts = data.accounts, snapshots = data.snapshots,
        transactions = calendar.budgetTransactions().filter { !it.historicalOnly },
        emergency = data.emergency, fixedCosts = calendar.budgetRows(fixed, cycle, zone),
        cycle = cycle, existingPlan = if (options == null) db.dayPlanDao().get(cycle.id, day)?.toDomain() else null,
        credit = credit, now = now, zone = zone,
        tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)),
        previousTrace = db.appMetaDao().get(META_BUDGET_TRACE)?.let { BudgetTrace.decode(it) },
        forward = data.preferences.context(calendar)
    )
    val before = CashflowBudgetEngine.evaluate(inputs)
    // B9 uses cash, not net worth. Honor the existing cap and the current budget's additional commitments.
    val free = before.cashCents.toBigInteger() - before.emergencyCents.toBigInteger() -
        before.reserveCents.toBigInteger() - CreditEngine.evaluate(credit).totals.qEffCents.toBigInteger()
    val limit = minOf(free, before.m6AvailableCents.toBigInteger()).max(java.math.BigInteger.ZERO).toLong()
    require(add <= limit) { "最多可转入 ${Money.format(limit)}" }
    val result = if (add == 0L) before else {
        require(data.emergency.initialAt <= now) { "请核对应急金起始时间" }
        val event = EmergencyEvent(at = now, type = EmergencyEventType.TOPUP, amountCents = add)
        CashflowBudgetEngine.evaluate(inputs.copy(emergency = data.emergency.copy(events = data.emergency.events + event)))
    }
    require(result.status in setOf(BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED)) { "无法计算新期限的预算" }
    return CycleProjection(preview, day, cycle.endEpochDay, options != null, options?.carryFixed == true,
        result.cashCents, result.emergencyCents, add, limit, result.m6AvailableCents,
        result.m6TodayRemainingCents, Math.addExact(result.m6CreditReservedCents, result.m6UnbilledReservedCents),
        result.m6FixedReservedCents, result.m6CoveragePartial, data.preferences)
}

