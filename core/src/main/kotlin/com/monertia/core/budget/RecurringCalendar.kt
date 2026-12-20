package com.monertia.core.budget

import java.time.LocalDate

enum class Frequency(val label: String) {
    ONCE("一次"), WEEKLY("每周"), MONTHLY("每月"), YEARLY("每年")
}

data class Adjustment(
    val due: LocalDate? = null,
    val skip: Boolean = false,
    val amount: Long? = null,
    val links: Map<Long, Long> = emptyMap()
)

/** Identity remains (rule id, original date) even when collection is deferred. */
data class Recurrence(
    val id: String,
    val name: String,
    val income: Boolean,
    val first: LocalDate,
    val frequency: Frequency,
    val amount: Long,
    val end: LocalDate? = null,
    val exceptions: Map<LocalDate, Adjustment> = emptyMap(),
    val prices: Map<LocalDate, Long> = emptyMap(),
    val pauses: Map<LocalDate, LocalDate?> = emptyMap(),
    val revision: Long = 0
) {
    init {
        require(name.isNotBlank() && name.length <= 50) { "名称需为 1 至 50 字" }
        require(first.year in 1900..2200 && (end == null || end >= first && end.year <= 2200)) { "请核对起止日期" }
        require((prices.values + amount + exceptions.values.mapNotNull { it.amount }).all { it in 1..99999999999L }) {
            "金额须大于零且低于十亿元"
        }
        require(pauses.values.count { it == null } <= 1)
        require(pauses.all { (start,stop) -> stop == null || stop >= start })
        for ((day,change) in exceptions) {
            require(day >= first && day.year <= 2200 && (end == null || day <= end))
            val scheduled = when (frequency) {
                Frequency.ONCE -> first
                Frequency.WEEKLY -> first.plusWeeks(java.time.temporal.ChronoUnit.WEEKS.between(first,day))
                Frequency.MONTHLY -> first.plusMonths((day.year-first.year)*12L + day.monthValue-first.monthValue)
                Frequency.YEARLY -> first.plusYears((day.year-first.year).toLong())
            }
            require(day == scheduled)
            require(change.due == null || change.due >= day && change.due.year <= 2200) { "请核对延期日期" }
            require(!change.skip || change.links.isEmpty())
            require(change.links.all { it.key > 0 && it.value > 0 })
            require(change.links.values.fold(0L,Math::addExact) <= (change.amount ?: amount))
        }
    }

    fun expand(until: LocalDate): List<Occurrence> = buildList {
        var i = 0L
        while (true) {
            // Always step from the anchor. Feb 28 must not change March 31.
            val day = when (frequency) {
                Frequency.ONCE -> if (i == 0L) first else break
                Frequency.WEEKLY -> first.plusWeeks(i)
                Frequency.MONTHLY -> first.plusMonths(i)
                Frequency.YEARLY -> first.plusYears(i)
            }
            if (day > until || end != null && day > end) break
            i++
            val change = exceptions[day]
            val paused = change == null && pauses.any { (from,to) -> day >= from && (to == null || day < to) }
            if (paused) continue
            val price = change?.amount ?: prices.filterKeys { it <= day }.maxByOrNull { it.key }?.value ?: amount
            add(Occurrence(this@Recurrence,day,change?.due ?: day,price,change?.skip == true))
        }
    }
}

data class Occurrence(
    val rule: Recurrence, val original: LocalDate, val date: LocalDate,
    val amount: Long, val skip: Boolean, val paid: Long = 0
) {
    val remaining get() = if (skip) 0L else amount - paid
    fun event() = CashEvent(date,rule.name,if (rule.income) remaining else -remaining,this)
}

/** Stable identity for a forecast row. Never resolve a payable by matching a title or amount. */
sealed interface CashOrigin {
    data class Bill(val accountId: Long, val billId: Long) : CashOrigin
    data class Installment(val accountId: Long, val periodId: Long) : CashOrigin
    data class Fixed(val costId: Long) : CashOrigin
}

data class CashEvent(
    val date: LocalDate, val title: String, val delta: Long, val item: Occurrence? = null,
    val origin: CashOrigin? = null
)
data class BalancePoint(val event: CashEvent, val balance: Long)

/** Opening cash already reflects settlements. Pending outflows precede receipts on the same day. */
fun forecast(cash: Long, today: LocalDate, events: List<CashEvent>): List<BalancePoint> {
    var balance = cash
    return events.sortedWith(compareBy({ maxOf(it.date,today) }, { it.delta > 0 }, { it.date })).map {
        balance = Math.addExact(balance,it.delta)
        BalancePoint(it,balance)
    }
}
