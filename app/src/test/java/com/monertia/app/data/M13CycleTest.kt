package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.budget.*
import com.monertia.core.model.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M13CycleTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository

    @Before fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, ZoneId.of("Asia/Shanghai"))
    }
    @After fun close() = db.close()

    private val now get() = System.currentTimeMillis()

    private suspend fun prepare(cents: Long = 100000L): Long {
        val start = TimeX.startOfDay(now, repo.zone) - 86_400_000L
        repo.setReferenceBudget(cents, 31, now = start)
        repo.confirmNoCredit()
        val id = repo.addFixedCost("水电", 18000L, null)
        repo.payFixedCostDetailed(id, 10000L, repo.dashboard.value.defaultAccountId!!, false)
        return id
    }

    @Test fun pendingThenCarryDoesNotDropOutstandingOrDoubleChargeCash() = runBlocking {
        val id = prepare()
        val facts = repo.cycleClosingPreview()!!
        assertEquals(90000, facts.cashCents)
        assertEquals(8000, facts.carriedFixedCents)
        assertEquals(10000, facts.fixedPaidInCycleCents)
        repo.endCycleOnly(reviewed = facts)
        val closed = db.cycleDao().latest()!!
        val json = JSONObject(closed.summaryJson)
        assertEquals("PENDING", json.getString("fixedDecision"))
        assertEquals(0, json.getLong("carriedFixedCents"))
        assertEquals(8000, json.getLong("unpaidFixedCents"))
        assertEquals(8000, json.getLong("reserveCents"))
        assertEquals(5000, json.getLong("dailyAvgCents"))
        assertEquals("水电", json.getJSONArray("unpaidItems").getJSONObject(0).getString("name"))
        assertTrue(runCatching { repo.endCycleOnly(reviewed = facts) }.isFailure)
        val params = NewCycleOptions(7, true, 5000L)
        val review = repo.previewNewCycle(params)
        assertEquals(77000, review.available)
        assertEquals(1, db.cycleDao().getAll().size)
        val next = repo.startNewCycle(params.copy(now = now), review)
        assertEquals(2, db.cycleDao().getAll().size)
        assertEquals(closed, db.cycleDao().getAll().single { it.id == closed.id })
        val newItem = repo.dashboard.value.fixedCosts.single { it.cycleId == next }
        assertEquals(id, newItem.carriedFromId)
        assertEquals(8000, newItem.plannedCents)
        assertEquals(0, newItem.paidCents)
        assertEquals(90000, repo.dashboard.value.budget!!.cashCents)
        assertEquals(review.remaining, repo.dashboard.value.budget!!.m6TodayRemainingCents)
        assertEquals(5000, repo.dashboard.value.budget!!.emergencyCents)
        assertTrue(runCatching { repo.startNewCycle(params.copy(now = now), review) }.isFailure)
        assertEquals(2, db.cycleDao().getAll().size)
    }

    @Test fun noCarryRetainsClosingAmountAndNoPhantomSpend() = runBlocking {
        val id = prepare()
        val opts = NewCycleOptions(30, false)
        val plan = repo.previewNewCycle(opts)
        assertEquals(90000, plan.available)
        assertEquals(8000, plan.closing!!.carriedFixedCents)
        assertEquals("PARTIAL", db.fixedCostDao().getById(id)!!.status)
        repo.startNewCycle(opts, plan)
        val json = JSONObject(db.cycleDao().getAll().single { it.status == "CLOSED" }.summaryJson)
        assertEquals(8000, json.getLong("unpaidFixedCents"))
        assertEquals(0, json.getLong("carriedFixedCents"))
        assertEquals("CANCELLED", json.getString("fixedDecision"))
        assertEquals("CANCELLED", db.fixedCostDao().getById(id)!!.status)
        assertEquals(0, repo.dashboard.value.budget!!.m6FixedReservedCents)
        assertEquals(0, repo.cycleClosingPreview()!!.periodConsumptionCents)
        assertEquals(90000L, repo.cycleClosingPreview()!!.openingCashCents)
    }

    @Test fun sameDayRepaymentAndReversalAreSignedAndSeparatedAtHandover() = runBlocking {
        prepare()
        val cash = repo.dashboard.value.defaultAccountId!!
        val credit = repo.addCreditProduct("月付", debtCents = 20000)
        val first = repo.recordCreditRepayment(credit, cash, 10000)
        repo.reverseRepayment(first, "修正")
        assertEquals(0, repo.cycleClosingPreview()!!.creditRepaidCents)
        val second = repo.recordCreditRepayment(credit, cash, 7000)
        val split = now
        repo.startNewCycle(NewCycleOptions(10, now = split))
        assertEquals(0, repo.cycleClosingPreview(split)!!.creditRepaidCents)
        repo.reverseRepayment(second, "跨期", split + 200)
        assertEquals(-7000, repo.cycleClosingPreview(split + 400)!!.creditRepaidCents)
        val json = JSONObject(db.cycleDao().getAll().single { it.status == "CLOSED" }.summaryJson)
        assertEquals(7000, json.getLong("creditRepaidCents"))
        assertEquals(90000, repo.dashboard.value.budget!!.cashCents)
    }

    @Test fun cancelFutureAndStaleReviewsHaveNoSideEffects() = runBlocking {
        prepare()
        val live = db.cycleDao().latest()!!
        val t = now
        val opts = NewCycleOptions(30, now = t)
        val review = repo.previewNewCycle(opts)
        val adjusted = repo.previewCycleTarget(live.endEpochDay + 7, t)
        val facts = review.closing!!
        assertEquals(10000, facts.periodConsumptionCents)
        assertEquals(live, db.cycleDao().latest())
        repo.addManualExpense(455, repo.dashboard.value.defaultAccountId!!, t + 1000)
        assertEquals(10000, repo.cycleClosingPreview(t)!!.periodConsumptionCents)
        assertEquals(10455, repo.cycleClosingPreview(t + 1200)!!.periodConsumptionCents)
        assertTrue(runCatching { repo.startNewCycle(opts.copy(now = t + 1200), review) }.isFailure)
        assertTrue(runCatching { repo.endCycleOnly(now = t + 1200, reviewed = facts) }.isFailure)
        assertTrue(runCatching { repo.updateCycleTargetDate(adjusted.end, t + 1200, adjusted) }.isFailure)
        assertEquals(live, db.cycleDao().latest())
        val fresh = repo.previewCycleTarget(adjusted.end, t + 1200)
        repo.updateCycleTargetDate(fresh.end, t + 1200, fresh)
        assertEquals(fresh.remaining, repo.dashboard.value.budget!!.m6TodayRemainingCents)
        assertEquals(live.id, db.cycleDao().latest()!!.id)
        assertEquals(37, repo.dashboard.value.budget!!.daysLeft)
    }

    @Test fun insufficientCashAndInvalidDayLimitsNeverPartiallyWrite() = runBlocking {
        prepare(15000)
        val old = db.cycleDao().latest()
        val before = db.fixedCostDao().getAll()
        val opts = NewCycleOptions(365)
        val review = repo.previewNewCycle(opts)
        assertTrue(review.available < 0)
        assertEquals(0, review.topUpLimit)
        assertTrue(runCatching { repo.startNewCycle(opts.copy(emergencyTopUpCents = 1)) }.isFailure)
        for (invalid in listOf(0, 366)) assertTrue(runCatching { repo.startNewCycle(opts.copy(days = invalid)) }.isFailure)
        assertTrue(runCatching { repo.updateCycleTargetDate(review.today + 3660) }.isFailure)
        assertTrue(runCatching { repo.updateCycleTargetDate(review.today - 1) }.isFailure)
        assertEquals(old, db.cycleDao().latest())
        assertEquals(before, db.fixedCostDao().getAll())
        assertTrue(db.emergencyDao().getEvents().isEmpty())
    }

    @Test fun twoConfirmationsAndAnInjectedWriteFailureCannotSplitACycle() = runBlocking {
        prepare()
        val opts = NewCycleOptions(30, true, 1000)
        val reviewed = repo.previewNewCycle(opts)
        val before = db.cycleDao().latest()
        val fixed = db.fixedCostDao().getAll()
        val conn = db.openHelper.writableDatabase
        conn.execSQL("CREATE TRIGGER stop_handover BEFORE INSERT ON fixed_costs BEGIN SELECT RAISE(ABORT, 'stop_handover'); END")
        val failure = runCatching { repo.startNewCycle(opts, reviewed) }.exceptionOrNull()
        assertTrue(failure.toString(), failure.toString().contains("stop_handover"))
        assertEquals(before, db.cycleDao().latest())
        assertEquals(fixed, db.fixedCostDao().getAll())
        conn.execSQL("DROP TRIGGER stop_handover")
        val outcomes = List(2) { async(Dispatchers.IO) {
            runCatching { repo.startNewCycle(opts, reviewed) }.isSuccess
        }}.awaitAll()
        assertEquals(1, outcomes.count { it })
        assertEquals(2, db.cycleDao().getAll().size)
        assertEquals(1, db.emergencyDao().getEvents().size)
        assertEquals(2, db.fixedCostDao().getAll().size)
    }
}
