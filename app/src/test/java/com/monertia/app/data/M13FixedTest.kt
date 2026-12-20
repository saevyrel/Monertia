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
class M13FixedTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository

    @Before fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, ZoneId.of("Asia/Shanghai"))
    }
    @After fun close() = db.close()

    private val now get() = System.currentTimeMillis()

    private suspend fun start(): Long {
        repo.setReferenceBudget(100000, 30, now = now - 10000)
        repo.confirmNoCredit()
        return requireNotNull(repo.dashboard.value.defaultAccountId)
    }

    @Test fun oneAndTenAreIndependentEvenAfterNotesChange() = runBlocking {
        val cash = start()
        val ids = List(10) { repo.addFixedCost("项目$it", 10000L, null) }
        assertEquals(1L, ids.first())
        assertEquals(10L, ids.last())
        val one = repo.payFixedCostDetailed(ids.first(), 4000L, cash, false)
        val ten = repo.payFixedCostDetailed(ids.last(), 3000L, cash, false)
        repo.editTransaction(one.txId, TxEditRequest(note = "用户的补充说明"))
        repo.reverseFixedPayment(ids.first())
        assertEquals(0L, db.fixedCostDao().getById(ids.first())!!.paidCents)
        assertEquals(3000L, db.fixedCostDao().getById(ids.last())!!.paidCents)
        assertEquals("REVERSED", db.transactionDao().getById(one.txId)!!.status)
        assertEquals("POSTED", db.transactionDao().getById(ten.txId)!!.status)
        assertEquals(97000L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(97000L, repo.dashboard.value.budget!!.reserveCents)
    }

    @Test fun reversingSecondPaymentDuringGapKeepsItPendingForNextCycle() = runBlocking {
        val cash = start()
        val id = repo.addFixedCost("水电", 20000, null)
        val first = repo.payFixedCostDetailed(id, 3000, cash, false)
        repo.payFixedCostDetailed(id, 8000, cash, false)
        repo.endCycleOnly()
        repo.reverseFixedPayment(id)
        val after = db.fixedCostDao().getById(id)!!
        assertEquals("CYCLE_CLOSED", after.status)
        assertEquals(first.txId, after.paidTxId)
        assertEquals(3000, after.paidCents)
        assertEquals(17000, repo.cycleClosingPreview()!!.carriedFixedCents)
        val next = repo.startNewCycle(NewCycleOptions(19))
        assertEquals(17000L, repo.dashboard.value.fixedCosts.single { it.cycleId == next }.plannedCents)
        assertEquals(97000L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(80000L, repo.dashboard.value.budget!!.m6AvailableCents)
    }
    @Test fun bothCreditPartsStayLinkedAfterMemoEditReloadAndRollover() = runBlocking {
        start()
        val credit = repo.addCreditProduct("月付", debtCents = 0, now = now - 1000)
        repo.confirmCreditOverview()
        val fixed = repo.addFixedCost("水电", 18000, null)
        val first = repo.payFixedCostDetailed(fixed, 7000, credit, true)
        repo.editTransaction(first.txId, TxEditRequest(note = "保留这条备注"))
        // Simulate a v7 row that predates the credit allocation link.
        db.openHelper.writableDatabase.execSQL("UPDATE allocations SET fixedCostId = NULL WHERE txId = ?", arrayOf(first.txId))
        repo.refresh()
        val partial = repo.dashboard.value.fixedCosts.single()
        val second = repo.payFixedCostDetailed(fixed, 11000, credit, true, reviewed = partial)
        val s = repo.dashboard.value
        assertEquals(0L, s.budget!!.m6TodaySpentCents)
        assertEquals(100000L, s.budget!!.cashCents)
        assertEquals(82000L, s.budget!!.m6AvailableCents)
        assertEquals(listOf(second.txId, first.txId), db.fixedCostDao().payments(fixed).map { it.id })
        assertTrue(runCatching { repo.reverseFixedPayment(fixed, reviewed = partial) }.isFailure)
        assertTrue(runCatching { repo.deleteTransaction(first.txId) }.isFailure)
        val planCheck = repo.previewCreditCorrection(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
            purchaseTxId = first.txId)
        assertFalse(planCheck.allowed)
        assertTrue(planCheck.relatedRefs.any { it.kind == "FIXED_COST" && it.refId == fixed })
        assertTrue(repo.m6FindingsFor(credit,System.currentTimeMillis(),includeManual = true)
            .none { it.txId == first.txId || it.txId == second.txId })
        assertTrue(runCatching { repo.editTransaction(first.txId, TxEditRequest(amountCents = 12000)) }.isFailure)
        val fake = repo.recordCreditExpense(credit, 2000, note = "fixed cost #$fixed")
        assertNull(db.fixedCostDao().forPayment(fake))
        assertEquals(2000L, repo.dashboard.value.budget!!.m6TodaySpentCents)
        repo.reverseFixedPayment(fixed)
        assertEquals(first.txId, db.fixedCostDao().getById(fixed)!!.paidTxId)
        assertEquals(2000L, repo.dashboard.value.budget!!.m6TodaySpentCents)
        val opt = NewCycleOptions(10)
        val projected = repo.previewNewCycle(opt)
        repo.startNewCycle(opt, projected)
        assertEquals(2000L, repo.dashboard.value.budget!!.m6TodaySpentCents)
        assertEquals(projected.remaining, repo.dashboard.value.budget!!.m6TodayRemainingCents)
        assertTrue(runCatching { repo.reverseFixedPayment(fixed) }.isFailure)
    }

    @Test fun reviewRejectsAlreadyPaidSecondPartAndCloseAtPaidAmountIsSettled() = runBlocking {
        val cash = start()
        val id = repo.addFixedCost("物业", 5000, null)
        val cost = repo.dashboard.value.fixedCosts.single()
        repo.payFixedCostDetailed(id, 1000, cash, false, reviewed = cost)
        assertTrue(runCatching { repo.payFixedCostDetailed(id, 1000, cash, false, reviewed = cost) }.isFailure)
        assertTrue(runCatching { repo.cancelFixedCost(id, reviewed = cost) }.isFailure)
        assertTrue(runCatching { repo.updateFixedCost(id, "物业", 1000, null, reviewed = cost) }.isFailure)
        assertEquals(99000, repo.dashboard.value.budget!!.cashCents)
        repo.updateFixedCost(id, "物业", 1000, null)
        assertEquals("PAID", db.fixedCostDao().getById(id)!!.status)
        repo.reverseFixedPayment(id)
        assertEquals(100000, repo.dashboard.value.budget!!.cashCents)
        assertEquals(1000, repo.dashboard.value.budget!!.m6FixedReservedCents)
    }
}
