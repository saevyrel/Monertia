package com.monertia.core.budget

import com.monertia.core.budget.BudgetTrial.Day
import com.monertia.core.budget.BudgetTrial.Due
import com.monertia.core.budget.BudgetTrial.Input
import com.monertia.core.budget.BudgetTrial.Purchase
import com.monertia.core.budget.BudgetTrial.compare
import org.junit.Assert.*
import org.junit.Test

class BudgetTrialTest {
    private val base = Input(150000,10000,40000,30,10,
        List(10) { if (it == 0) Day(120000,true) else Day() },
        listOf(Due("rent",6,90000)),7000,50)

    @Test fun threeModesAndRepayment() {
        val rows = compare(base)
        assertEquals(listOf(10000L,8000L,1000L),rows.map { it.remaining })
        assertEquals(rows,compare(base.copy(cashNow=130000,currentDue=20000)))
        assertEquals(rows,compare(base.copy(future=base.future+base.future)))
        assertEquals(40000L,rows[1].gap)
        assertEquals(8,rows[1].firstShortDay)
    }

    @Test fun lateIncomeAndNoIncome() {
        for (next in listOf(base.next.reversed(),List(10) { Day(120000,false) })) {
            val rows = compare(base.copy(next=next))
            assertEquals(30000L,rows[1].extra)
            assertEquals(7000L,rows[1].remaining)
            assertEquals(1000L,rows[2].remaining)
        }
        val same = compare(base.copy(future=listOf(Due("rent",1,90000))))[1]
        assertEquals(90000L,same.beforeIncome)
        assertEquals(1,same.firstShortDay)
    }

    @Test fun dayFifteenAndRefund() {
        val x = base.copy(left=16,cashNow=144000,purchases=listOf(Purchase(6000,true,true)))
        val rows = compare(x)
        assertEquals(listOf(6000L,200L,6000L),rows.map { it.chargedToday })
        assertEquals(2800L,rows[1].past)
        assertEquals(3000L,rows[1].later)
        assertEquals(5875L,rows[1].remaining)
        assertEquals(200L,compare(x,true)[2].chargedToday)
        assertEquals(100L,compare(x.copy(cashNow=147000,purchases=listOf(Purchase(3000,true,true))))[1].chargedToday)
        assertEquals(0L,compare(x.copy(purchases=listOf(Purchase(6000,true,true,true))))[1].chargedToday)
        assertEquals(6000L,compare(x.copy(purchases=listOf(Purchase(6000,false,true))))[1].chargedToday)
        assertEquals(0L,compare(x.copy(purchases=emptyList()))[1].chargedToday)
    }

    @Test fun noDoubleCountAndNoIncomeWindfall() {
        val designated = base.copy(earmarked=20000)
        val rows = compare(designated)
        assertEquals(70000L,rows[2].extra)
        assertEquals(compare(base)[2].free,rows[2].free)
        assertEquals(20000L,rows[1].gap)
        assertEquals(10000L,rows[1].extra)
        val short = compare(base.copy(cashNow=40000))
        assertEquals(-10000L,short.first().free)
        assertEquals(-1000L,short.first().remaining)
        assertThrows(IllegalArgumentException::class.java) {
            compare(base.copy(future=base.future+Due("rent",7,90000)))
        }
        val noWages = base.copy(next=List(10) { Day() })
        assertEquals(compare(noWages),compare(noWages.copy(next=List(10) { Day(999999,false) })))
    }

    @Test fun dailyLedgerDifferential() {
        val rng = java.util.Random(1001)
        repeat(1000) {
            val count = 1+rng.nextInt(31)
            val incomeDay = rng.nextInt(count+1)
            val income = rng.nextInt(250000).toLong()
            val daily = rng.nextInt(10000).toLong()
            val due = List(12) { Due("item$it",rng.nextInt(count)+1,rng.nextInt(15000).toLong()) }
            val earmarked = rng.nextInt(30000).toLong()
            val x = base.copy(future=due,floor=daily,earmarked=earmarked,
                next=List(count) { Day(if (it+1 == incomeDay) income else 0,true) })
            val rows = compare(x)
            val peaks = (1..count).map { d ->
                val necessary = due.filter { it.day <= d }.sumOf { it.cents } - earmarked
                maxOf(necessary + (d-1)*daily - (if (incomeDay in 1 until d) income else 0L),
                    necessary + d*daily - (if (incomeDay in 1..d) income else 0L))
            }
            for (row in rows) {
                assertEquals(peaks.max().coerceAtLeast(0),row.gap)
                assertEquals(peaks.indexOfFirst { it > row.extra }+1,row.firstShortDay ?: 0)
                assertEquals(100000L,row.free+row.extra+earmarked)
            }
            assertTrue(rows[1].extra <= (100000-earmarked-daily*10).coerceAtLeast(0))
        }
    }

    @Test fun oddCentsAndCashCap() {
        for (length in 1..366) for (amount in listOf(1L,5999L,6001L,99999999999L)) {
            var sum = 0L
            for (day in 1..length) {
                val part = BudgetTrial.cumulative(amount,day,length)-BudgetTrial.cumulative(amount,day-1,length)
                assertTrue(part in amount/length..amount/length+1)
                sum += part
            }
            assertEquals(amount,sum)
        }
        val zero = compare(base.copy(cashNow=50000,purchases=listOf(Purchase(6000,true,true))))
        assertTrue(zero.all { it.remaining <= 0 })
        assertThrows(IllegalArgumentException::class.java) { compare(base.copy(left=0)) }
        assertThrows(ArithmeticException::class.java) { compare(base.copy(cashNow=Long.MIN_VALUE)) }
    }
}
