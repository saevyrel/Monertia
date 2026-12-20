package com.monertia.core.insights

import com.monertia.core.model.*
import java.time.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class M12Test {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026,12,19)
    private fun stamp(d: LocalDate) = d.atTime(12,0).atZone(zone).toInstant().toEpochMilli()
    private val now = stamp(today)
    private val rows = (1L..168L).map { i ->
        val d = today.minusDays(i)
        LedgerTransaction(i,TxType.EXPENSE_CASH,if (d.dayOfWeek.value>=6) 9000 else 3000,
            occurredAt=stamp(d),createdAt=stamp(d),merchant="Bistro",category="餐饮",historicalOnly=true)
    }
    private fun profile(list: List<LedgerTransaction>) = Habits.profile(facts(list,now,zone),today,zone)

    @Test fun coverageLateImportAndFallback() {
        val p = profile(rows)
        assertTrue(p.useWeights)
        assertTrue(p.model.weekend>p.model.weekday)
        assertEquals(16,p.weeks)
        assertNull(profile(rows.take(34)).model.normal)
        assertFalse(profile(rows.drop(7)).useWeights)
        assertFalse(profile(rows.filter { it.amountCents==3000L }).useWeights)
        assertFalse(profile(rows.map { it.copy(amountCents=4000) }).useWeights)
        assertEquals(0,profile(rows.map { it.copy(createdAt=now-86400000) }).weeks)
        assertEquals(profile(emptyList()),profile(rows.map { it.copy(createdAt=now) }))
        assertEquals(p,profile(rows+rows.first().copy(id=999,createdAt=now,amountCents=900000)))
        assertFalse(profile(rows.map { if (it.id<=14) it.copy(amountCents=3000) else it }).useWeights)
    }

    @Test fun robustEstimatorAndRefund() {
        val flat = rows.map { it.copy(amountCents=3000) }
        val spike = flat.first().copy(amountCents=900000)
        val p = profile(listOf(spike)+flat.drop(1))
        assertTrue(p.model.normal!! in 3000L..3200L)
        assertEquals(900000L,spike.amountCents)
        val refund = spike.copy(id=999,type=TxType.REFUND_CASH,refundOfTxId=spike.id)
        assertEquals(55,profile(listOf(spike,refund)+flat.drop(1)).model.samples)
        assertNull(profile(flat.map { it.copy(type=TxType.REPAYMENT) }).model.normal)
    }

    @Test fun allocationConservesCentsAndStableOrder() {
        val dates = List(7) { today.plusDays(it.toLong()) }
        assertEquals(listOf(1L,1L,0L,0L,0L,0L,0L),Habits.allocate(2,dates,null))
        val r = Random(5512)
        repeat(3000) { i ->
            val range = if (i==0) List(3660) { today.plusDays(it.toLong()) } else dates.take(r.nextInt(1,8))
            val amount = if (i==0) Long.MAX_VALUE else r.nextLong(0,Long.MAX_VALUE)
            val floor = r.nextLong(0,30000)
            val m = Habits.Model(56,1000,r.nextInt(550,1651),r.nextInt(550,1651))
            val result = Habits.allocate(amount,range,m,floor)
            assertEquals(amount.toBigInteger(),result.sumOf { it.toBigInteger() })
            assertTrue(result.all { it>=minOf(floor,amount/range.size) })
        }
    }

    @Test fun labelsNeedSeparateDaysAndAgreeWithMostRecent() {
        fun guess(list: List<LedgerTransaction>,income: Boolean=false) =
            Habits.guess(facts(list,now,zone),"  Ｂistro ",income,null,now)
        assertEquals("餐饮",guess(rows)!!.label)
        val mixed = guess(rows.mapIndexed { i, row -> if (i in 5..8) row.copy(category = "交通") else row })!!
        assertEquals(20, mixed.total)
        assertEquals(16, mixed.votes)
        assertEquals(16, mixed.days)
        assertEquals((0..19).map { it !in 5..8 }, mixed.support)
        assertNull(guess(rows,true))
        assertNull(guess(rows.take(2)))
        assertNull(guess(rows.map { it.copy(occurredAt=now) }))
        assertNull(guess(listOf(rows.first().copy(category="交通"))+rows.drop(1)))
        assertNull(guess(rows.map { it.copy(createdAt=now+1) }))
        assertNull(guess(rows.take(8).mapIndexed { i,t -> if (i>4) t.copy(category="其他类") else t }))
    }

    @Test fun endOfMonthAndExistingRules() {
        val dates = listOf("2024-01-31","2024-02-29","2024-03-31").map(LocalDate::parse)
        val input = facts(dates.mapIndexed { i,d -> rows[i].copy(occurredAt=stamp(d),createdAt=stamp(d),amountCents=4500) },now,zone)
        val d = dates.last()
        val candidate = Habits.monthly(input.reversed(), d, emptySet()).single()
        assertEquals(LocalDate.of(2024,4,30),candidate.next)
        assertEquals(dates.zip(listOf(1L, 2L, 3L)), candidate.evidence)
        assertTrue(Habits.monthly(input,d,setOf("bistro")).isEmpty())
        assertTrue(Habits.monthly(input,d.plusMonths(2),emptySet()).isEmpty())
        assertTrue(Habits.monthly(input.drop(1),d,emptySet()).isEmpty())
    }
}
