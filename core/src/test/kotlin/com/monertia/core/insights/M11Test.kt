package com.monertia.core.insights

import com.monertia.core.model.*
import com.monertia.core.model.TxType.*
import java.time.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class M11Test {
    private val day = LocalDate.of(2024,2,29)
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = day.atTime(19,30)
    private fun stamp(time: LocalDateTime) = time.atZone(zone).toInstant().toEpochMilli()
    private fun tx(id: Long,type: TxType = EXPENSE_CASH,n: Long = 100,time: LocalDateTime = now) =
        LedgerTransaction(id,type,n,occurredAt=stamp(time))
    private fun report(vararg tx: LedgerTransaction) = Insights(Window.at(Span.DAY,day),Metric.NET,
        facts(tx.toList(),stamp(now),zone,necessary=setOf(1),fixed=setOf(1),fees=setOf(2)),now)

    @Test fun homeAndDayOutUseTheSameTransactionsButNotTheDailyBudget() {
        val rows = listOf(tx(1,n=2800), tx(2,n=3800), tx(3,n=10000),
            tx(4,REPAYMENT,64000), tx(5,TRANSFER), tx(6,time=now.plusSeconds(1)),
            tx(7,n=1255), tx(8,n=1255).copy(reversalOfTxId=7),
            tx(9,n=300).copy(historicalOnly=true), tx(10,REFUND_CREDIT,300).copy(refundOfTxId=11),
            tx(11,EXPENSE_CREDIT,500,time=now.minusDays(1)), tx(12).copy(status=TxStatus.REVERSED))
        assertEquals(16600L,todayNetExpense(rows,stamp(now),zone))
        val random = Random(1303)
        repeat(240) {
            val sample = List(100) { i ->
                tx(i.toLong(),TxType.entries.random(random),random.nextLong(1,120000),
                    now.minusSeconds(random.nextLong(-100,95000))).copy(
                    historicalOnly=random.nextBoolean(), reversalOfTxId=if (i%8 == 3) i-1L else null)
            }
            val s = Insights(Window.at(Span.DAY,day), Metric.OUT,facts(sample,stamp(now),zone),now)
            assertEquals(s.total.amount,todayNetExpense(sample,stamp(now),zone))
        }
        assertThrows(ArithmeticException::class.java) {
            todayNetExpense(listOf(tx(1,n=Long.MAX_VALUE),tx(2)),stamp(now),zone)
        }
    }

    @Test fun linkedRefundCrossPeriodAndFee() {
        val s = report(tx(1,time=now.minusDays(1)).copy(merchant="甲",category="电器"),
            tx(2,EXPENSE_CREDIT,20),tx(3,REFUND_CASH,40).copy(refundOfTxId=1))
        assertEquals("电器" to 140L,s.mainShift)
        assertEquals(-100L,s.previous.amount)
        assertEquals(20L,s.total.amount)
        assertEquals(20L,s.fees.amount)
        assertEquals("甲",s.ranks(Axis.STORE).first().label)
        assertTrue(s.refunds.rows.single().run { fixed && necessary && category=="电器" })
    }

    @Test fun historicalConfirmedReversedFutureAndPrincipal() {
        val s = report(tx(1,TRANSFER),tx(2,REPAYMENT),tx(3).copy(status=TxStatus.REVERSED),
            tx(4).copy(historicalOnly=true),tx(5,INCOME).copy(source=TxSource.PENDING_CONFIRM),
            tx(6,time=now.plusSeconds(1)),tx(7),tx(8).copy(reversalOfTxId=7))
        assertEquals(0L,s.total.amount)
        assertEquals(2,s.cells[19].rows.size)
        assertTrue(s.cells[18].rows.isEmpty())
        assertTrue(s.cells[20].future)
    }

    @Test fun rangeAndComparisonBoundaries() {
        assertEquals(29L,Window.at(Span.MONTH,day).days)
        assertEquals(28L,Window.at(Span.MONTH,day.minusYears(1)).days)
        assertEquals(366L,Window.at(Span.YEAR,day).days)
        assertEquals(day,Window.at(Span.SEVEN,day).end)
        assertEquals(LocalDate.of(2025,1,5),Window.at(Span.WEEK,LocalDate.of(2024,12,31)).end)
        val s = report(tx(1,time=now.minusDays(1)),tx(2,time=now.minusDays(1).plusMinutes(1)))
        assertEquals(-100L,s.previous.amount)
        assertThrows(IllegalArgumentException::class.java) { Window(Span.CUSTOM,day,day.plusDays(366)) }
        assertThrows(ArithmeticException::class.java) { report(tx(1,n=Long.MAX_VALUE),tx(2)) }
    }

    @Test fun repeatedLocalHourAndDistinctEqualTransactions() {
        val east = ZoneId.of("America/New_York")
        val rows = facts(listOf("05","06").mapIndexed { i,h ->
            tx(i.toLong()).copy(occurredAt=Instant.parse("2024-11-03T"+h+":15:00Z").toEpochMilli())
        },Long.MAX_VALUE,east)
        val d = LocalDate.of(2024,11,3)
        val s = Insights(Window.at(Span.DAY,d),Metric.OUT,rows,d.atTime(23,59),true)
        assertEquals(200L,s.cells[1].amount)
        assertEquals(200L,s.bars.first().amount)
        assertEquals(24,s.cells.size)
    }

    @Test fun independentSignedLedgerAndDrilldown() {
        val rng = Random(11054)
        repeat(200) {
            val rows = (1L..160L).map { id ->
                tx(id,TxType.entries.random(rng),rng.nextLong(1,20000),now.minusHours(rng.nextLong(-30,1300)))
                    .copy(status=if (rng.nextInt(6)==0) TxStatus.REVERSED else TxStatus.POSTED)
            }
            val input = facts(rows,stamp(now),zone)
            for (span in Span.entries) for (metric in Metric.entries) {
                val w = Window.at(span,day)
                val s = Insights(w,metric,input,now)
                val truth = rows.filter { it.status==TxStatus.POSTED && it.occurredAt in stamp(w.start.atStartOfDay())..stamp(now) }
                    .sumOf { row -> when (row.type) {
                        INCOME -> if (metric==Metric.OUT) 0L else row.amountCents
                        TRANSFER,REPAYMENT -> 0L
                        else -> row.amountCents * (if (row.type.name.startsWith("REFUND")) -1 else 1) *
                            (if (metric==Metric.IN) 0 else if (metric==Metric.NET) -1 else 1)
                    } }
                assertEquals(truth,s.total.amount)
                assertEquals(truth,s.cells.sumOf { it.amount })
                for (axis in Axis.entries) assertEquals(truth,s.ranks(axis).sumOf { it.amount })
                assertEquals(s.total.rows.map { it.tx.id }.sorted(),s.bars.flatMap { it.rows }.map { it.tx.id }.sorted())
            }
        }
    }
}
