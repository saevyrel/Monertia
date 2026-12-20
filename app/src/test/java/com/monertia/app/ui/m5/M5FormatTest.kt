package com.monertia.app.ui.m5

import com.monertia.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class M5FormatTest {
    @Test fun yuanGroupsThousandsAndKeepsCents() {
        assertEquals("¥0.00", M5Format.yuan(0))
        assertEquals("¥40.50", M5Format.yuan(4050))
        assertEquals("¥1,040.00", M5Format.yuan(104000))
        assertEquals("¥12,000.00", M5Format.yuan(1200000))
        assertEquals("¥1,234,567.89", M5Format.yuan(123456789))
    }

    @Test fun signedMoneyUsesUnicodeMinus() {
        assertEquals("−¥40.50", M5Format.signedMoney(-4050))
        assertEquals("¥40.50", M5Format.signedMoney(4050))
        assertEquals("¥1,040", M5Format.yuanNoDecimals(104000))
    }

    @Test fun txSignedFollowsType() {
        assertEquals("−¥40.50", M5Format.txSigned(TxType.EXPENSE_CASH, 4050))
        assertEquals("−¥40.50", M5Format.txSigned(TxType.EXPENSE_CREDIT, 4050))
        assertEquals("+¥40.50", M5Format.txSigned(TxType.INCOME, 4050))
        assertEquals("+¥40.50", M5Format.txSigned(TxType.REFUND_CASH, 4050))
        assertEquals("+¥40.50", M5Format.txSigned(TxType.REFUND_CREDIT, 4050))
        assertEquals("¥40.50", M5Format.txSigned(TxType.TRANSFER, 4050))
    }

    @Test fun parseYuanRejectsMalformedAndRoundsTwoDecimals() {
        assertEquals(1200000L, M5Format.parseYuan("12,000"))
        assertEquals(4050L, M5Format.parseYuan("40.5"))
        assertEquals(4050L, M5Format.parseYuan("40.50"))
        assertNull(M5Format.parseYuan(""))
        assertNull(M5Format.parseYuan("-1"))
        assertNull(M5Format.parseYuan("40.555"))
        assertNull(M5Format.parseYuan("abc"))
    }

    @Test fun runDateUsesTodayPlusDaysMinusOne() {
        // 2026-12-16 = epoch day 20773; 67 days -> 2027-02-20
        val today = java.time.LocalDate.of(2026, 12, 16).toEpochDay()
        assertEquals("2月20日", M5Format.runEndDate(67, today))
        assertEquals("12月16日", M5Format.runEndDate(1, today))
        assertEquals("今天", M5Format.runEndDate(0, today))
    }

    @Test fun observedWindowUsesEngineNoteOrCycleBounds() {
        val cycle = com.monertia.core.model.BudgetCycle(id = 1, startEpochDay = 100, endEpochDay = 130)
        val today = 110L
        val snapshot = com.monertia.core.model.BudgetSnapshot(
            status = com.monertia.core.model.BudgetStatus.ACTIVE, cycleId = 1, epochDay = today,
            daysLeft = 21, cashCents = 0, creditNetCents = 0, availableCents = 0,
            emergencyCents = 0, reserveCents = 0, freeCents = 0, planCents = 0, spentCents = 0,
            remainingCents = 0, plan = null, planIsNew = false, recalcRequired = false,
            creditAccounts = emptyList(), runwayDays = 3, runwayNote = "按最近 5 天现金日常消耗（5 天有消费）估算"
        )
        assertEquals(5, m5ObservedDays(snapshot, cycle, today))
        // No note → full 7-day window bounded by today (cycle started 10 days ago), not cycle length.
        assertEquals(7, m5ObservedDays(snapshot.copy(runwayNote = ""), cycle, today))
        assertEquals(7, m5ObservedDays(snapshot.copy(runwayNote = ""), cycle, 400L))
        assertEquals("按近 5 天现金消费估算", m5RunwayShortNote(snapshot, cycle, today))
        assertEquals("观察数据不足", m5RunwayShortNote(snapshot.copy(runwayDays = null), cycle, today))
    }
}
