package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.budget.*
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M10FlowTest {
    private val cycle = ForwardBudget.Mode.CYCLE
    private val balanced = ForwardBudget.Mode.BALANCED
    private val full = ForwardBudget.Mode.FULL
    private fun testBook(block: suspend (MonertiaRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context,MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MonertiaRepository(db)
            repo.setReferenceBudget(300000,30)
            assertEquals(balanced,repo.dashboard.value.preferences.settings?.mode)
            block(repo)
        } finally { db.close() }
    }

    @Test fun previewSwitchRefundEditAndUndo() = testBook { repo ->
        fun state() = repo.dashboard.value
        fun budget() = state().budget!!
        val cash = state().defaultAccountId!!
        val preview = repo.previewQuickAdd("EXPENSE",6000,cash,necessary=true)!!
        val id = repo.addManualExpense(6000,cash,necessary=true)
        assertEquals(294000L,budget().cashCents)
        assertEquals(6000L,budget().m6TodaySpentCents)
        assertEquals(200L,budget().forward!!.charge.today)
        assertEquals(9800L,budget().m6TodayRemainingCents)
        assertEquals(preview.remainingAfterCents,budget().m6TodayRemainingCents)
        val home = com.monertia.app.ui.m5.m6HomeVisual(state(),budget().epochDay)
        val live = com.monertia.app.service.M6LiveCopy.visual(state())
        val widget = com.monertia.app.service.M6WidgetRenderer.todaySpec(state(),budget().epochDay)
        assertEquals(9800L,home.remainingCents)
        assertEquals(home.remainingCents,live.todayRemainingCents)
        assertEquals(200L,live.todaySpentCents)
        assertTrue(live.distributed)
        assertEquals("98.00",widget.amount)
        assertTrue(widget.used.orEmpty().contains("承担"))
        assertFalse(com.monertia.app.service.M6WidgetRenderer.todaySpec(state().copy(hideAmounts=true)).description.contains("98.00"))
        val saved = state().preferences.settings!!
        val rows = repo.previewModes(saved)
        assertEquals(listOf(4000L,9800L,4000L),rows.map { it.remaining })
        assertEquals(saved,state().preferences.settings)
        repo.switchBudgetMode(cycle,saved)
        assertEquals(4000L,budget().m6TodayRemainingCents)
        assertTrue(runCatching { repo.switchBudgetMode(full,saved) }.isFailure)
        repo.saveBudgetSettings(saved.copy(mode=full,spreadFull=true),state().preferences.settings)
        assertEquals(9800L,budget().m6TodayRemainingCents)
        repo.editTransaction(id,TxEditRequest(amountCents=9001))
        assertEquals(290999L,budget().cashCents)
        assertEquals(300L,budget().forward!!.charge.today)
        val refund = repo.refundTransaction(id,3001)
        assertEquals(200L,budget().forward!!.charge.today)
        assertEquals(294000L,budget().cashCents)
        assertFalse(repo.checkLedgerHealth().findings.any { it.code == "BUDGET_REMAINING_CONSERVATION" })
        repo.setNecessary(id,false)
        assertEquals(6000L,budget().forward!!.charge.today)
        repo.setNecessary(id,true)
        repo.reverseTransaction(refund,"undo")
        assertEquals(300L,budget().forward!!.charge.today)
        repo.reverseTransaction(id,"undo")
        assertEquals(300000L,budget().cashCents)
        assertEquals(0L,budget().forward!!.charge.today)
        assertTrue(runCatching { repo.setNecessary(id,true) }.isFailure)
    }

    @Test fun limitsForecastAndPartialSettlement() = testBook { repo ->
        fun state() = repo.dashboard.value
        fun budget() = state().budget!!
        val today = LocalDate.now()
        val cash = state().defaultAccountId!!
        val original = state().preferences.settings!!
        val setting = original.copy(mode=cycle,cycleLimit=120000,limitCycle=state().cycle!!.id,protection=40000)
        repo.saveBudgetSettings(setting,original)
        repo.createRule(Recurrence("water","水费",false,today,Frequency.ONCE,30000))
        repo.createRule(Recurrence("salary","工资",true,today.plusDays(32),Frequency.ONCE,90000))
        repo.createRule(Recurrence("later","下期租金",false,today.plusDays(30),Frequency.ONCE,200000))
        assertEquals(3000L,budget().m6TodayRemainingCents)
        assertEquals(300000L,budget().cashCents)
        val tx = repo.settleItem(state().calendar!!.rows.single { it.rule.id=="water" },12000,cash)
        repo.setNecessary(tx,true)
        assertEquals(288000L,budget().cashCents)
        assertEquals(18000L,budget().m6FixedReservedCents)
        assertEquals(0L,budget().forward!!.charge.today)
        assertEquals(3000L,budget().m6TodayRemainingCents)
        assertEquals(60000L,budget().forward!!.hard.gap)
        repo.switchBudgetMode(full,setting)
        assertEquals(60000L,budget().forward!!.extra)
        assertEquals(1000L,budget().m6TodayRemainingCents)
        assertEquals(0L,budget().forward!!.hard.gap)
        assertEquals(90000L,budget().forward!!.expectedIncome)
        assertEquals(288000L,budget().cashCents)
        assertEquals(120000L,state().preferences.settings!!.cycleLimit)
    }

    @Test fun futureCreditExistingReservesPaymentAndReversal() = testBook { repo ->
        fun state() = repo.dashboard.value
        fun b() = state().budget!!
        val today = LocalDate.now().toEpochDay()
        val card = repo.addCreditProduct("信用")
        val cash = state().defaultAccountId!!
        val id = repo.recordCreditExpense(card,12000)
        repo.createBill(card,today+30,linkTxIds=listOf(id))
        repo.addTempReserve(5000,creditAccountId=card)
        repo.switchBudgetMode(full,state().preferences.settings)
        assertEquals(0L,b().m6CreditReservedCents)
        assertEquals(7000L,b().forward!!.extra)
        assertEquals(12000L,b().m6ReservedCents)
        val paid = repo.recordCreditRepayment(card,cash,5000,includeFuture=true)
        assertEquals(295000L,b().cashCents)
        assertEquals(288000L,b().m6AvailableCents)
        assertEquals(7000L,b().m6ReservedCents)
        repo.reverseRepayment(paid,"撤销")
        assertEquals(288000L,b().m6AvailableCents)
        assertEquals(12000L,b().m6ReservedCents)
        repo.updateCycleTargetDate(today+30)
        assertEquals(12000L,b().m6CreditReservedCents)
        assertEquals(0L,b().forward!!.extra)
        assertEquals(12000L,b().m6ReservedCents)
        assertEquals(5000L,b().m6TempOverlapCents)
    }

    @Test fun laterFixedAndModeIndependentDayAdjustment() = testBook { repo ->
        fun state() = repo.dashboard.value
        val today = LocalDate.now().toEpochDay()
        val due = TimeX.at(today+21,0,0,repo.zone)
        repo.addFixedCost("旧版预留",14000,due)
        val old = state().preferences.settings!!
        val next = old.copy(mode=full,cycleLimit=90000, limitCycle=state().cycle!!.id)
        val trial = repo.previewModes(next,end=today+14).last()
        assertEquals(14000L,trial.nextBills)
        assertEquals(0L,trial.extra)
        assertEquals(30,state().budget!!.daysLeft)
        repo.saveBudgetSettings(next,old,state().cycle,today+14)
        assertEquals(trial,state().budget!!.forward)
        assertEquals(15,state().budget!!.daysLeft)
        assertEquals(300000L,state().budget!!.cashCents)
        assertEquals(6000L,state().budget!!.m6TodayRemainingCents)
    }

    @Test fun creditAndCrossPeriodRefund() = testBook { repo ->
        fun state() = repo.dashboard.value
        val card = repo.addCreditProduct("合成信用")
        val id = repo.recordCreditExpense(card,6000,necessary=true)
        val b = state().budget!!
        assertEquals(300000L,b.cashCents)
        assertEquals(6000L,b.m6UnbilledReservedCents)
        assertEquals(200L,b.forward!!.charge.today)
        repo.refundTransaction(id,3000)
        assertEquals(100L,state().budget!!.forward!!.charge.today)
        assertEquals(3000L,state().budget!!.m6UnbilledReservedCents)
        val cash = state().defaultAccountId!!
        val yesterday = System.currentTimeMillis()-86400000
        val old = repo.addManualExpense(2000,cash,occurredAt=yesterday,necessary=true)
        repo.refundTransaction(old,1000)
        assertEquals(-900L,state().budget!!.forward!!.charge.today)
    }

    @Test fun midCyclePurchaseSpreadsWithoutRestoringSpentCash() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context,MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MonertiaRepository(db)
            val now = System.currentTimeMillis()
            val day = TimeX.epochDay(now,repo.zone)
            repo.setReferenceBudget(300000,30,TimeX.at(day-14,8,0,repo.zone))
            val id = repo.addManualExpense(6001,repo.dashboard.value.defaultAccountId!!,occurredAt=now,necessary=true)
            var charged = 0L
            for (offset in 0..15) {
                repo.refresh(if (offset == 0) now else TimeX.at(day+offset,9,0,repo.zone))
                val b = repo.dashboard.value.budget!!
                val share = b.forward!!.charge
                assertEquals(293999L,b.cashCents)
                assertEquals(6001L,share.past+share.today+share.later)
                assertEquals(2800L+charged,share.past)
                assertEquals(if (offset == 15) 201L else 200L,share.today)
                assertEquals(if (offset == 0) 6001L else 0L,b.m6TodaySpentCents)
                charged += share.today
            }
            assertEquals(3201L,charged)
            assertTrue(id in repo.dashboard.value.preferences.necessary)
        } finally { db.close() }
    }

    @Test fun skippedStartThenBudgetRetainsMode() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context,MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MonertiaRepository(db)
            repo.m6SkipOnboarding(initialBudget = ForwardBudget.Settings())
            val cash = repo.dashboard.value.defaultAccountId!!
            repo.addManualExpense(3800,cash)
            repo.setReferenceBudget(150000,15)
            val b = repo.dashboard.value.budget!!
            assertEquals(balanced,b.forward!!.settings.mode)
            assertEquals(10253L,b.m6ReferenceQuotaCents)
            assertEquals(6453L,b.m6TodayRemainingCents)
            assertTrue(b.m6CoverageNote.contains("尚未确认信用情况"))
        } finally { db.close() }
    }

    @Test fun legacySettingsReopenRestoreAndCorruption() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "m10-" + System.nanoTime() + ".db"
        fun open() = Room.databaseBuilder(context,MonertiaDatabase::class.java,name).allowMainThreadQueries().build()
        var db = open()
        try {
            var repo = MonertiaRepository(db)
            repo.quickStart(100000,10)
            assertNull(repo.dashboard.value.budget!!.forward)
            repo.switchBudgetMode(balanced,null)
            val id = repo.addManualExpense(2000,repo.dashboard.value.defaultAccountId!!,necessary=true)
            val snap = BackupManager.createLocalSnapshot(context,db,"manual")
            db.close()
            db = open()
            repo = MonertiaRepository(db)
            repo.refresh()
            assertEquals(200L,repo.dashboard.value.budget!!.forward!!.charge.today)
            repo.setNecessary(id,false)
            repo.switchBudgetMode(full,repo.dashboard.value.preferences.settings)
            BackupManager.restoreFromLocalSnapshot(context,db,context.getDatabasePath(name),snap)
            db = open()
            repo = MonertiaRepository(db)
            repo.refresh()
            assertTrue(id in repo.dashboard.value.preferences.necessary)
            assertEquals(balanced,repo.dashboard.value.preferences.settings?.mode)
            assertEquals(98000L,repo.dashboard.value.budget!!.cashCents)
            repo.setMeta("budget.v1.policy","damaged")
            repo.refresh()
            assertTrue(repo.dashboard.value.preferences.damaged)
            assertNull(repo.dashboard.value.budget)
            assertTrue(repo.checkLedgerHealth().findings.any { it.code=="BUDGET_SETTINGS" })
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
