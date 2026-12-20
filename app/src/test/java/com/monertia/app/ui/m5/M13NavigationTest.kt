package com.monertia.app.ui.m5

import com.monertia.app.ui.m5.screens.StatsView
import com.monertia.app.ui.m5.screens.StatsPane
import com.monertia.app.ui.m5.screens.SliceFilter
import com.monertia.app.ui.m5.screens.SliceKind
import org.junit.Assert.*
import org.junit.Test

class M13NavigationTest {
    @Test fun scanningCanReturnToListsWithoutLosingTheCandidateBackPath() {
        val scan = M5Route.RecoverNotifications
        val history = listOf(M5Route.Import, M5Route.Inbox, scan)
        assertEquals(1, recoveryReturnIndex(history, M5Route.Inbox))
        assertEquals(0, recoveryReturnIndex(history, M5Route.Import))
        assertEquals(-1, recoveryReturnIndex(history, M5Route.TxDetail(7)))
        assertEquals(-1, recoveryReturnIndex(history, M5Route.InboxItem(7)))
        assertEquals(-1, recoveryReturnIndex(history, M5Route.Diagnostics))
        assertEquals(2, recoveryReturnIndex(history + M5Route.Import, scan))
        assertEquals(-1, recoveryReturnIndex(history.take(2), M5Route.Import))
    }

    @Test fun restoreDestinations() {
        val pages = listOf(
            M5Route.Inbox, M5Route.InboxItem(11),
            M5Route.RecoverNotifications,
            M5Route.Accounts,
            M5Route.Reconcile,
            M5Route.Habits,
            M5Route.Import,
            M5Route.Cycles,
            M5Route.Installments, M5Route.InstallmentMonths(4), M5Route.InstallmentDetail(4, 21),
            M5Route.InstallmentDetail(4, 21, 3),
            M5Route.Capture, M5Route.Sources, M5Route.Sms,
            M5Route.Diagnostics,
            M5Route.LedgerHealth,
            M5Route.Backup,
            M5Route.Appearance,
            M5Route.About,
            M5Route.Runway,
            M5Route.Credit,
            M5Route.Start,
            M5Route.RepayTrial,
            M5Route.Scan,
            M5Route.SystemSurfaces,
            M5Route.LegacyReview(), M5Route.LegacyReview(9), M5Route.LegacyReview(9,31),
            M5Route.Receipt,
            M5Route.Calendar, M5Route.Rules, M5Route.Product(3, billId = 8), M5Route.Product(3, periodId = 8),
            M5Route.ScheduleItem("应付/每月 +1", java.time.LocalDate.of(2028, 2, 29)),
            M5Route.Traces,
            M5Route.Shortcuts,
            M5Route.FixedCosts,
            M5Route.Reserve,
            M5Route.Temporary,
            M5Route.Bills(113), M5Route.Bills(113, 42), M5Route.Unbilled(13), M5Route.Payments(5), M5Route.ProductMore(22),
            M5Route.Product(3), M5Route.MonthlyPay(4), M5Route.AccountDetail(5),
            M5Route.CreditInstallments(6), M5Route.TxDetail(7), M5Route.FixErrors(8), M5Route.FixErrors(null)
        )
        assertEquals(52, pages.map { it.encode() }.distinct().size)
        pages.forEach { assertEquals(it, restoreRoute(it.encode())) }
        val stats = M5Route.Stats(StatsView(null,true))
        val key = stats.encode()
        assertEquals(key,restoreRoute(key)?.encode())
        val drilledView = StatsView(null, false).also {
            it.push(StatsPane.HEAT)
            it.drill(SliceFilter(SliceKind.CATEGORY, index = 2, facets = listOf(com.monertia.core.insights.Axis.CATEGORY to "咖啡")))
        }
        val drilledKey = M5Route.Stats(drilledView).encode()
        val restoredDrill = restoreRoute(drilledKey) as M5Route.Stats
        assertEquals(3, restoredDrill.view.steps.size)
        assertEquals(StatsPane.HEAT, restoredDrill.view.steps[1].pane)
        assertEquals("咖啡", restoredDrill.view.steps[2].filter.facets.single().second)
        assertNotEquals(M5Route.TxDetail(2).pageKey(1), M5Route.TxDetail(1).pageKey(1))
        assertNotEquals(stats.pageKey(2),stats.pageKey(1))
        listOf("months/0","months/1/2","installment/1","installment/0/2","installment/1/-1","installment/3/2/0",
            "installment/2/3/","installment/1/2/3/4","bad","occurrence/2026-02-29/abc","occurrence/2028-02-29/","occurrence/2028-02-29/abc/z","legacy/0","legacy/5/tx/-1","legacy/2/bill/1","legacy/2/tx/3/x","bills/4/3","bills/4/focus/0","bills/-4/focus/3","bills/1/focus/2/x","unbilled/0","payments/-1","productmore/","pending/0","pending/1/2","tx/-1","product/0","product/1/bill/-1","product/0/period/2","product/1/no/8","fix/x","stats/","account/12/3", "$key/true").forEach { assertNull(restoreRoute(it)) }
    }
}
