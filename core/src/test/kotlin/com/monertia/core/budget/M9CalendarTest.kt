package com.monertia.core.budget

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class M9CalendarTest {
    private val start = LocalDate.of(2028, 1, 1)
    private fun rule(day: Int, amount: Long) = Recurrence("$day", "项目$day", amount > 0,
        start.withDayOfMonth(day), Frequency.MONTHLY, kotlin.math.abs(amount))

    @Test fun firstGapAndPartialPayment() {
        val rules = listOf(rule(5,-120000),rule(10,300000),rule(15,50000),rule(20,-30000))
        val rows = rules.flatMap { it.expand(start.plusDays(30)) }
        for (paid in listOf(0L,40000L)) {
            val path = forecast(100000-paid,start,rows.mapIndexed { i,r ->
                r.copy(paid = if (i == 0) paid else 0).event()
            })
            assertEquals(start.plusDays(4), path.first { it.balance < 0 }.event.date)
            assertEquals(-20000L,path.first().balance)
            assertEquals(300000L,path.last().balance)
        }
    }

    @Test fun anchoredDatesAndExceptions() {
        for (day in 29..31) {
            val r = rule(day, 1)
            val dates = r.expand(start.plusMonths(3)).map { it.original }
            assertEquals(listOf(day,29,day), dates.map { it.dayOfMonth })
            val annual = r.copy(first = dates[1], frequency = Frequency.YEARLY)
            assertEquals(listOf(29,28,28,28,29),annual.expand(start.plusYears(5)).map { it.original.dayOfMonth })
            val changed = r.copy(exceptions = mapOf(dates[0] to Adjustment(dates[2]), dates[1] to Adjustment(skip=true)))
            assertEquals(2,changed.expand(dates[2]).count { !it.skip && it.date == dates[2] })
        }
    }

    @Test fun sameDayOutflowsFirstAndOverflowRejected() {
        val events = listOf(CashEvent(start,"收入",300),CashEvent(start,"支出",-200))
        assertEquals(listOf(-100L,200L),forecast(100,start,events).map { it.balance })
        assertThrows(ArithmeticException::class.java) { forecast(Long.MAX_VALUE,start,events) }
        val weekly = rule(1,100).copy(frequency=Frequency.WEEKLY,end=start.plusWeeks(3),
            pauses=mapOf(start.plusWeeks(1) to start.plusWeeks(3)))
        assertEquals(listOf(start,start.plusWeeks(3)),weekly.expand(start.plusYears(1)).map { it.date })
    }

    @Test fun differentialWeeklyCash() {
        val random = java.util.Random(915)
        repeat(100) {
            val rules = (1..12).map { rule(it,random.nextInt(5000)+1L).copy(
                income=random.nextBoolean(),frequency=Frequency.WEEKLY) }
            val end = start.plusDays(89)
            val path = forecast(50000,start,rules.flatMap { it.expand(end) }.map { it.event() })
            var cash = 50000L
            var index = 0
            for (offset in 0L..89) {
                val date = start.plusDays(offset)
                for (income in listOf(false,true)) for (r in rules) {
                    if (date < r.first || r.first.dayOfWeek != date.dayOfWeek || income != r.income) continue
                    cash += if (income) r.amount else -r.amount
                    assertEquals(cash,path[index++].balance)
                }
            }
            assertEquals(index,path.size)
        }
    }
}
