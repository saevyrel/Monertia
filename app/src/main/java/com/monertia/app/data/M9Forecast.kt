package com.monertia.app.data

import com.monertia.core.budget.*
import com.monertia.core.model.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class FundsCalendar(
    val rules: List<Recurrence>, val rows: List<Occurrence>,
    val valid: Set<Long>, val claimed: Set<Long>, val damaged: Boolean,
    val today: LocalDate, val until: LocalDate, val transactions: List<LedgerTransaction>
) {
    val stale = claimed - valid

    fun budgetRows(fixed: List<FixedCost>, cycle: BudgetCycle?, zone: ZoneId): List<FixedCost> {
        if (cycle == null || cycle.status != BudgetCycleStatus.ACTIVE) return fixed
        return fixed + rows.filter {
            !it.rule.income && it.remaining > 0 && it.date.toEpochDay() <= cycle.endEpochDay
        }.mapIndexed { i,r ->
            FixedCost(-1L-i,cycle.id,r.rule.name,r.remaining,r.date.atStartOfDay(zone).toInstant().toEpochMilli())
        }
    }

    /** Preview only. A wider visible month must never extend the reservation window. */
    internal fun throughMonth(end: LocalDate): FundsCalendar {
        if (end <= until) return this
        require(end.year <= 2200)
        val linked = rows.filter { it.paid != 0L }.associateBy { it.rule.id to it.original }
        return copy(until = end, rows = rules.flatMap { rule ->
            rule.expand(end).map { row -> linked[rule.id to row.original] ?: row }
        })
    }

    // A linked cash expense consumes its reserve. Leave persisted postings and refund buckets intact.
    fun budgetTransactions(): List<LedgerTransaction> = if (valid.isEmpty()) transactions else transactions.map {
        if (it.id in valid || it.refundOfTxId in valid) it.copy(allocations=emptyList()) else it
    }

    fun path(state: DashboardState, zone: ZoneId): List<BalancePoint> {
        val events = rows.map { it.event() }.toMutableList()
        for (cost in state.fixedCosts) {
            if (cost.status !in listOf(FixedCostStatus.PLANNED,FixedCostStatus.PARTIAL)) continue
            val day = cost.dueAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: today
            events += CashEvent(day,"已预留 · " + cost.name,-(cost.plannedCents-cost.paidCents).coerceAtLeast(0),
                origin = CashOrigin.Fixed(cost.id))
        }
        state.credit?.let { credit ->
            for (bill in credit.bills) if (bill.outstandingCents > 0) {
                events += CashEvent(LocalDate.ofEpochDay(bill.bill.dueDate),"信用账单 #" + bill.bill.id,-bill.outstandingCents,
                    origin = CashOrigin.Bill(bill.bill.creditAccountId, bill.bill.id))
            }
            for (p in credit.periods) if (!p.includedInBill && !p.needsReview && p.outstandingCents > 0) {
                events += CashEvent(LocalDate.ofEpochDay(p.period.dueDate),"分期 · " + p.planTitle,-p.outstandingCents,
                    origin = CashOrigin.Installment(p.period.creditAccountId, p.period.id))
            }
        }
        return forecast(requireNotNull(state.budget).cashCents,today,events.filter { it.date <= until })
    }
}

internal fun MonertiaRepository.LoadedData.calendar(now: Long, zone: ZoneId,
    through: LocalDate? = null, txs: List<LedgerTransaction> = transactions): FundsCalendar {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val until = today.plusYears(1).minusDays(1)
    val budgetEnd = cycle?.takeIf { preferences.settings != null && it.status == BudgetCycleStatus.ACTIVE }?.let {
        val end = LocalDate.ofEpochDay(it.endEpochDay)
        maxOf(end.plusYears(1),end.plusDays((it.endEpochDay-it.startEpochDay+1).coerceIn(1,36600)))
    } ?: today
    val valid = mutableSetOf<Long>()
    val byId = if (book.claimed.isEmpty()) emptyMap() else txs.associateBy { it.id }
    val rows = book.rules.flatMap { rule ->
        val limit = maxOf(through ?: until,budgetEnd,LocalDate.ofEpochDay(cycle?.endEpochDay ?: today.toEpochDay()),
            rule.exceptions.keys.maxOrNull() ?: today)
        rule.expand(limit).map { row ->
            var paid = 0L
            rule.exceptions[row.original]?.links?.forEach { (id,value) ->
                if (id in book.unique && !row.skip && value <= row.amount - paid &&
                    byId[id]?.eligible(rule,value,now) == true) {
                    paid += value
                    valid.add(id)
                }
            }
            row.copy(paid=paid)
        }
    }
    return FundsCalendar(book.rules,rows,valid,book.claimed.toSet(),book.damaged,today,until,txs)
}
