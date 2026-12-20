package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.budget.*
import com.monertia.core.model.*
import com.monertia.core.budget.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M13CalendarTest {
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

    private val today get() = LocalDate.now(repo.zone)
    private val state get() = repo.dashboard.value
    private val book get() = requireNotNull(state.calendar)
    private val total get() = requireNotNull(state.budget).cashCents

    private suspend fun rent() {
        repo.createRule(Recurrence("r", "租金", false, today, Frequency.MONTHLY, 40000L))
    }

    @Test fun observingFarMonthDoesNotReserveOrAccrueCashAndPreservesOriginalLinks() = runBlocking {
        val account = start()
        val leap = LocalDate.of(2032, 2, 29)
        repo.createRule(Recurrence("far", "年费", false, leap, Frequency.YEARLY, 17000))
        val before = state.budget!!
        val expanded = book.throughMonth(leap.plusYears(4))
        assertEquals(listOf(29, 28, 28, 28, 29), expanded.rows.map { it.original.dayOfMonth })
        assertEquals(15000L, expanded.path(state, repo.zone).last().balance)
        assertEquals(before, state.budget)
        assertTrue(book.path(state, repo.zone).isEmpty())
        repo.settleItem(expanded.rows.first(), 4000, account, reviewedBalance = 100000)
        val again = book.throughMonth(leap.plusYears(4))
        assertEquals(96000, total)
        assertEquals(13000, again.rows.first().remaining)
        assertEquals(15000L, again.path(state, repo.zone).last().balance)
        assertTrue(book.stale.isEmpty())
        assertEquals(0L, state.budget!!.reserveCents)
    }

    @Test fun sameAmountEditedAfterPreviewMustNotBind() = runBlocking {
        val account = start()
        rent()
        val id = repo.addManualExpense(7500, account, merchant = "房租")
        val item = book.rows.first()
        val reviewed = book.transactions.single { it.id == id }
        repo.editTransaction(id, TxEditRequest(note = "不是本期房租"))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repo.settleItem(item, 7500, existingId = id, reviewedTx = reviewed) }
        }
        assertTrue(book.claimed.isEmpty())
        assertEquals(40000L, book.rows.first().remaining)
        assertEquals(92500L, total)
        val current = book.transactions.single { it.id == id }
        repo.settleItem(item, 7500, existingId = id, reviewedTx = current)
        assertEquals(92500L, total)
        assertEquals(32500L, book.rows.first().remaining)
        repo.unlinkPayment(book.rows.first(), id)
        assertEquals(92500L, total)
        assertEquals(40000L, book.rows.first().remaining)
    }

    @Test fun reviewedAccountBalanceChangeCancelsManualAndPartialSettlementIsAtomic() = runBlocking {
        val account = start()
        rent()
        val item = book.rows.first()
        val balance = total
        repo.addManualExpense(500, account)
        assertTrue(runCatching { repo.settleItem(item, 20000, account, reviewedBalance = balance) }
            .exceptionOrNull() is IllegalArgumentException)
        assertEquals(99500L, total)
        assertTrue(book.claimed.isEmpty())
        val id = repo.settleItem(item, 20000, account, reviewedBalance = total)
        assertEquals(79500L, total)
        assertEquals(20000L, book.rows.first().remaining)
        assertTrue(runCatching { repo.settleItem(item, 20000, account, reviewedBalance = total) }.isFailure)
        repo.reverseTransaction(id, "撤销部分付款")
        assertEquals(99500L, total)
        assertEquals(40000L, book.rows.first().remaining)
        assertTrue(book.valid.isEmpty())
    }

    @Test fun sameInstantAsCalibrationRejectsPostingAndDoesNotClaimPeriod() = runBlocking {
        val stamp = now - 1000
        repo.setReferenceBudget(100000L, 30, now = stamp)
        repo.confirmNoCredit()
        val account = state.defaultAccountId!!
        rent()
        val result = runCatching { repo.settleItem(book.rows.first(), 5000, account, now = stamp) }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals(0, db.transactionDao().getAll().size)
        assertTrue(book.claimed.isEmpty())
        assertEquals(100000, total)
    }

    @Test fun invalidatedRuleWriteRollsBackManualPosting() = runBlocking {
        val account = start()
        rent()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_link BEFORE INSERT ON app_meta WHEN NEW.key LIKE 'calendar.%' BEGIN SELECT RAISE(ABORT,'synthetic link failure'); END"
        )
        val err = runCatching { repo.settleItem(book.rows.first(), 2400, account, reviewedBalance = total) }.exceptionOrNull()
        assertTrue(err?.message.orEmpty(), err?.message?.contains("synthetic link failure") == true)
        repo.refresh()
        assertEquals(0, db.transactionDao().getAll().size)
        assertTrue(book.claimed.isEmpty())
        assertEquals(100000, total)
    }
}
