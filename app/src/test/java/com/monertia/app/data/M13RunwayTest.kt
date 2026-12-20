package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.budget.*
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M13RunwayTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository

    @Before fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, ZoneId.of("Asia/Shanghai"))
    }
    @After fun close() = db.close()

    private suspend fun start(): Long {
        val date = LocalDate.now(repo.zone)
        fun whenAt(day: Long) = date.minusDays(day).atStartOfDay(repo.zone).toInstant().toEpochMilli()
        repo.setReferenceBudget(100000, 36, now = whenAt(6))
        val cash = repo.dashboard.value.defaultAccountId!!
        repo.confirmNoCredit()
        repo.addManualExpense(2000, cash, whenAt(5))
        repo.addManualExpense(1000, cash, whenAt(4))
        assertNull(repo.dashboard.value.budget!!.runwayDays)
        repo.addManualExpense(4000, cash, whenAt(1))
        return cash
    }

    @Test fun unbilledOverlapProtectionAndDailyScenarioAllUseOneAvailableAmount() = runBlocking {
        val cash = start()
        val initial = repo.dashboard.value.budget!!
        assertEquals(listOf(0L,2000L,1000L,0L,0L,4000L,0L), initial.runwayDailyCents)
        assertEquals(1000L, initial.runwayBurnDailyCents)
        assertEquals(93, initial.runwayDays)
        val id = repo.addCreditProduct("月付", debtCents = 0)
        repo.recordCreditExpense(id, 15000)
        repo.confirmCreditOverview()
        val defaults = repo.dashboard.value.preferences.settings!!
        repo.saveBudgetSettings(defaults.copy(mode = ForwardBudget.Mode.CYCLE, protection = 10000), defaults)
        val buffer = repo.addTempReserve(12000, creditAccountId = id)
        val b = repo.dashboard.value.budget!!
        assertEquals(93000L, b.cashCents)
        assertEquals(15000L, b.m6UnbilledReservedCents)
        assertEquals(12000L, b.m6TempOverlapCents)
        assertEquals(68000L, b.runwayFundsCents)
        assertEquals(68, b.runwayDays)
        assertEquals(34, repo.previewRunwayPace(1000)!!.runwayDays)
        assertNull(repo.previewRunwayPace(-1000))
        val preview = repo.previewQuickAdd("EXPENSE",1000,cash)!!
        assertEquals(68, preview.runwayBeforeDays)
        assertEquals(58, preview.runwayAfterDays)
        assertEquals(b, repo.dashboard.value.budget)
        repo.releaseTempReserve(buffer)
        assertEquals(68, repo.dashboard.value.budget!!.runwayDays)
        val advance = repo.recordCreditRepayment(id,cash,5000)
        assertEquals(68, repo.dashboard.value.budget!!.runwayDays)
        repo.reverseRepayment(advance, "synthetic")
        assertEquals(68, repo.dashboard.value.budget!!.runwayDays)
        assertEquals(93000L, repo.dashboard.value.budget!!.cashCents)
    }

    @Test fun calendarSettlementAndReopenMoveTheSameDailyBarWithoutPostingTwice() = runBlocking {
        val cash = start()
        val today = LocalDate.now(repo.zone)
        repo.createRule(Recurrence("rent","房租",false,today,Frequency.MONTHLY,8000))
        val before = repo.dashboard.value.budget!!
        val item = repo.dashboard.value.calendar!!.rows.first()
        val tx = repo.settleItem(item, 8000, cash)
        val settled = repo.dashboard.value.budget!!
        assertEquals(before.runwayDailyCents, settled.runwayDailyCents)
        assertEquals(settled.runwayDailyCents, repo.dailyCashSeries(7))
        assertEquals(1000L, settled.runwayBurnDailyCents)
        val balance = settled.cashCents
        repo.unlinkPayment(repo.dashboard.value.calendar!!.rows.first(), tx)
        val unlinked = repo.dashboard.value.budget!!
        assertEquals(8000L, unlinked.runwayDailyCents.last())
        assertEquals(balance, unlinked.cashCents)
        repo.settleItem(repo.dashboard.value.calendar!!.rows.first(), 8000, existingId = tx)
        assertEquals(settled.runwayDailyCents, repo.dailyCashSeries(7))
        assertEquals(4, db.transactionDao().getAll().size)
        assertEquals(balance, repo.dashboard.value.budget!!.cashCents)
    }

    @Test fun sampleWindowNeverIncludesFutureRecordsOrPlansAsCashIncome() = runBlocking {
        start()
        val now = System.currentTimeMillis()
        val txs = repo.dashboard.value.calendar!!.transactions
        val rows = listOf(txs.first().copy(occurredAt = now + 10000), txs.first().copy(historicalOnly = true))
        assertEquals(List(7) { 0L }, CashflowBudgetEngine.cashSeries(rows, 7, now, repo.zone))
        val before = repo.dashboard.value.budget!!
        repo.createRule(Recurrence("salary", "工资", true, LocalDate.now(repo.zone).plusDays(2), Frequency.MONTHLY, 500000))
        val after = repo.dashboard.value.budget!!
        assertEquals(before.cashCents, after.cashCents)
        assertEquals(before.runwayDailyCents, after.runwayDailyCents)
        assertTrue(after.runwayFundsCents <= after.cashCents)
    }
}
