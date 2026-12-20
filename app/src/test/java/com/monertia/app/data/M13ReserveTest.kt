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
class M13ReserveTest {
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

    @Test fun byProductCoverageAndPreviewNetOnlyExcessAndUnlinkedRows() = runBlocking {
        start()
        val credit = repo.addCreditProduct("月付", debtCents = 0, now = now - 1000)
        repo.recordCreditExpense(credit, 10000)
        repo.confirmCreditOverview()
        val first = repo.addTempReserve(7000, creditAccountId = credit)
        val second = repo.addTempReserve(5000, creditAccountId = credit, autoSettle = false)
        repo.addTempReserve(3500, "交通")
        val b = repo.dashboard.value.budget!!
        assertEquals(10000L, b.creditCoveredByAccount.getValue(credit))
        assertEquals(5500L, b.m6TempReservedCents)
        assertEquals(10000L, b.m6TempOverlapCents)
        val rows = repo.dashboard.value.storedReserves
        val proposed = rows.map { if (it.id == second) it.copy(amountCents = 1000) else it }
        val trial = CashflowBudgetEngine.tempReserveCalc(proposed, b.creditCoveredByAccount, b.epochDay)
        assertEquals(3500L, trial.counted)
        repo.replaceTempReserve(second, 1000, creditAccountId = credit, autoSettle = false, reviewed = rows.single { it.id == second })
        assertEquals(trial.counted, repo.dashboard.value.budget!!.m6TempReservedCents)
        assertEquals(trial.overlap, repo.dashboard.value.budget!!.m6TempOverlapCents)
        assertTrue(runCatching { repo.releaseTempReserve(second, reviewed = rows.single { it.id == second }) }.isFailure)
        assertTrue(repo.releaseTempReserve(first))
    }

    @Test fun backdatedRepaymentAndExpiredRowsDoNotConsumeNewReserves() = runBlocking {
        val cash = start()
        val credit = repo.addCreditProduct("月付", debtCents = 30000, now = now - 3000)
        val t = now
        val id = repo.addTempReserve(12000, creditAccountId = credit, now = t)
        val old = repo.dashboard.value.storedReserves.single()
        repo.recordCreditRepayment(credit, cash, 5000, occurredAt = t - 1000, now = t + 1)
        assertEquals(old, repo.dashboard.value.storedReserves.single())
        val tx = repo.recordCreditRepayment(credit, cash, 4000, occurredAt = t + 100, now = t + 100)
        assertEquals(8000L, repo.dashboard.value.storedReserves.single().effectiveCents)
        assertTrue(runCatching { repo.replaceTempReserve(id, 7000, reviewed = old) }.isFailure)
        repo.reverseRepayment(tx, "测试", t + 200)
        assertEquals(old, repo.dashboard.value.storedReserves.single())
        val day = TimeX.epochDay(now, repo.zone)
        val past = repo.addTempReserve(500, expiresAtEpochDay = day - 1)
        repeat(19) { repo.addTempReserve(100) }
        assertEquals(20, repo.dashboard.value.budget!!.m6TempReserves.size)
        assertTrue(runCatching { repo.addTempReserve(200) }.isFailure)
        assertTrue(runCatching { repo.replaceTempReserve(past, 900) }.isFailure)
    }

    @Test fun movingCashIntoEmergencyDoesNotCreateTransactionsOrSpendPrepaidCredit() = runBlocking {
        start()
        repo.addCreditProduct("溢缴", debtCents = 0, prepaidCents = 3000)
        repo.addFixedCost("水电", 5000, null)
        assertTrue(runCatching { repo.topUpEmergency(95001) }.isFailure)
        repo.topUpEmergency(10000, reviewedBalance = 0L)
        assertEquals(10000, repo.emergencyView().balanceCents)
        assertTrue(runCatching { repo.topUpEmergency(10000, reviewedBalance = 0L) }.isFailure)
        assertTrue(runCatching { repo.drawEmergency(10001) }.isFailure)
        repo.setEmergencyTarget(20000)
        assertEquals(10000L, repo.emergencyView().gapCents)
        repo.drawEmergency(3000, reviewedBalance = 10000)
        assertEquals(7000L, repo.dashboard.value.budget!!.emergencyCents)
        assertEquals(100000L, repo.dashboard.value.budget!!.cashCents)
        assertTrue(db.transactionDao().getAll().isEmpty())
    }
}
