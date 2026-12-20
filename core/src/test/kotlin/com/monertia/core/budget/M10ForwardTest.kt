package com.monertia.core.budget

import com.monertia.core.budget.ForwardBudget.Mode
import com.monertia.core.budget.ForwardBudget.Settings
import com.monertia.core.budget.ForwardBudget.Charge
import kotlin.random.Random
import org.junit.Test
import org.junit.Assert.*
import java.time.LocalDate

class M10ForwardTest {
    private val end = LocalDate.of(2024,2,28).toEpochDay()

    @Test fun sameDayDebtBeforeSalaryAndNoAdvance() {
        val events = listOf(end+1 to 100L,end+2 to -70000L,end+2 to 100000L)
        val cycle = ForwardBudget.plan(Settings(Mode.CYCLE),end,30,5,100000,null,Charge(0),events)
        assertEquals(20000L,cycle.remaining)
        assertEquals(69900L,cycle.hard.gap)
        assertEquals(end+2,cycle.hard.firstDay)
        assertEquals(100000L,cycle.available)
        val late = ForwardBudget.plan(Settings(target=0),end,30,5,100000,null,Charge(0),
            listOf(end+1 to 70000L,end+2 to -70000L))
        assertEquals(0L,late.hard.gap)
        assertEquals(70000L,late.late3.gap)
        assertEquals(70000L,late.missing.gap)
    }

    @Test fun fullExcludesFutureIncomeAndUsesOutsideCapOnce() {
        val events = listOf(end+1 to 200000L,end+20 to -49000L,end+45 to -7000L)
        val full = ForwardBudget.plan(Settings(Mode.FULL,protection=10000),end,30,10,100000,60000,Charge(0),events)
        assertEquals(30000L,full.outsideLimit)
        assertEquals(26000L,full.extra)
        assertEquals(34000L,full.available)
        assertEquals(3400L,full.remaining)
        assertEquals(0L,full.hard.gap)
    }

    @Test fun creditRefundCannotReleaseNonexistentCash() {
        // M8 differential trace 20361228, step 55. Cash -222.84, reservations 829.35.
        for (mode in Mode.entries) {
            val r = ForwardBudget.plan(Settings(mode),end,600,585,-105219,null,Charge(-2539),emptyList())
            assertEquals(0L,r.remaining)
            assertEquals(-105219L,r.available)
            assertEquals(r.quota,r.remaining+r.charge.today)
        }
    }

    @Test fun floorAndInsufficientFundsStayVisible() {
        val events = listOf(end+1 to -140000L)
        val result = ForwardBudget.plan(Settings(floor=7000),end,30,10,100000,null,Charge(0),events)
        assertEquals(30000L,result.extra)
        assertEquals(7000L,result.remaining)
        assertEquals(110000L,result.hard.gap)
        val full = ForwardBudget.plan(Settings(Mode.FULL),end,30,10,100000,null,Charge(0),events)
        assertEquals(-40000L,full.available)
        assertEquals(40000L,full.hard.gap)
        assertThrows(ArithmeticException::class.java) {
            ForwardBudget.plan(Settings(protection=1),end,30,10,Long.MIN_VALUE,null,Charge(0),events)
        }
    }

    @Test fun threeThousandCalendarsAgainstIndependentDailyReplay() {
        val random = Random(102024)
        repeat(3000) {
            val n = random.nextInt(1,65)
            val left = random.nextInt(1,n+1)
            val events = List(23) { end+random.nextInt(1,n+5) to random.nextLong(-7000,8000) }
            val net = random.nextLong(-500,80000)
            val cap = random.nextLong(80000)
            val rate = random.nextLong(3000)
            val settings = Settings(Mode.entries[it%3],protection=500,floor=rate,target=rate)
            val result = ForwardBudget.plan(settings,end,n,left,net,cap,Charge(0),events)
            assertEquals(net,result.available+result.reserve)
            assertTrue(result.remaining <= result.available.coerceAtLeast(0))
            if (settings.mode == Mode.BALANCED) {
                val base = minOf(cap,(net-500).coerceAtLeast(0))
                assertTrue(result.extra <= (base-left*rate).coerceAtLeast(0))
            }
            for ((delay,actual) in listOf(0 to result.living,3 to result.late3,7 to result.late7,n to result.missing)) {
                var money = minOf((net-500).coerceAtLeast(0),result.reserve-500)
                var low = 0L
                var first: Long? = null
                for (day in end+1..end+n) {
                    money += events.filter { it.first == day && it.second < 0 }.sumOf { it.second }
                    low = minOf(low,money)
                    money += events.filter { it.first+delay == day && it.second > 0 }.sumOf { it.second }
                    money -= rate
                    low = minOf(low,money)
                    if (low < 0 && first == null) first = day
                }
                assertEquals(-low,actual.gap)
                assertEquals(first,actual.firstDay)
            }
        }
    }
}
