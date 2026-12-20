package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.budget.ForwardBudget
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
class M13ReferenceBudgetTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository

    @Before fun open() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, ZoneId.of("Asia/Shanghai"))
    }
    @After fun close() = db.close()

    @Test fun freshPreviewIsReadOnlyAndMatchesFirstSavedBudget() = runBlocking {
        val preview = repo.previewReferenceBudget(150000, 15)
        assertEquals(10000L, preview.remaining)
        assertEquals(ForwardBudget.Mode.BALANCED, preview.settings?.mode)
        assertNull(db.cycleDao().latest())
        assertTrue(db.accountDao().getAll().isEmpty())
        assertTrue(db.snapshotDao().getAll().isEmpty())
        assertNull(db.appMetaDao().get(MonertiaRepository.META_ONBOARDING))
        repo.setReferenceBudget(150000, 15, reviewed = preview)
        val state = repo.dashboard.value
        assertTrue(state.onboarded)
        assertEquals(preview.end, state.cycle!!.endEpochDay)
        assertEquals(preview.remaining, state.budget!!.m6TodayRemainingCents)
        assertEquals(preview.settings, state.preferences.settings)
    }

    @Test fun setupPreservesConfirmedNoDebtAndNotificationChoicesWhenSkipping() = runBlocking {
        repo.confirmNoCredit()
        repo.setMeta(MonertiaRepository.META_RECEIPT_ENABLED, "false")
        repo.setMeta(MonertiaRepository.META_HIDE_AMOUNTS, "true")
        repo.refresh()
        assertFalse(repo.dashboard.value.onboarded)
        assertFalse(repo.dashboard.value.receiptEnabled)
        assertTrue(repo.dashboard.value.hideAmounts)
        assertEquals(CreditState.CONFIRMED_NONE, repo.dashboard.value.credit?.state)
        repo.m6SkipOnboarding(initialBudget = ForwardBudget.Settings(), allowFirstRunCredit = true)
        assertEquals(CreditState.CONFIRMED_NONE, repo.dashboard.value.credit?.state)
        assertFalse(repo.dashboard.value.receiptEnabled)
        assertTrue(repo.dashboard.value.hideAmounts)
    }

    @Test fun creditFirstCanSkipAtomicallyAndOnlyOnce() = runBlocking {
        val product = repo.addCreditProduct("月付", debtCents = 6800)
        val initial = ForwardBudget.Settings()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_setup BEFORE INSERT ON balance_snapshots BEGIN SELECT RAISE(ABORT, 'stop'); END"
        )
        assertTrue(runCatching { repo.m6SkipOnboarding(initialBudget = initial, allowFirstRunCredit = true) }.isFailure)
        assertEquals(listOf(product), db.accountDao().getAll().map { it.id })
        assertNotEquals("true", db.appMetaDao().get(MonertiaRepository.META_ONBOARDING))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_setup")
        repo.m6SkipOnboarding(initialBudget = initial, allowFirstRunCredit = true)
        assertEquals(0L, repo.dashboard.value.accountViews.single { it.kind == AccountKind.CASH }.balanceCents)
        assertNull(repo.dashboard.value.cycle)
        assertTrue(repo.dashboard.value.onboarded)
        assertEquals(6800L, repo.dashboard.value.credit!!.products.single().debtCents)
        assertTrue(runCatching { repo.m6SkipOnboarding(initialBudget = initial, allowFirstRunCredit = true) }.isFailure)
        assertEquals(2, db.accountDao().getAll().size)
    }

    @Test fun changingDefaultAccountOrInterveningIncomeRejectsOldPreview() = runBlocking {
        repo.setReferenceBudget(160000, 15)
        val a = repo.dashboard.value.defaultAccountId!!
        val b = repo.addAccount("银行卡", ManageAccountType.BANK, 300000, AddAccountSource.EXTERNAL)
        val stale = repo.previewReferenceBudget(460000, 30)
        repo.setDefaultAccount(b)
        assertTrue(runCatching { repo.setReferenceBudget(460000, 30, reviewed = stale) }.isFailure)
        val next = repo.previewReferenceBudget(460000, 30)
        repo.addManualIncome(500, a)
        val old = db.snapshotDao().getAll()
        assertTrue(runCatching { repo.setReferenceBudget(460000, 30, reviewed = next) }.isFailure)
        assertEquals(old, db.snapshotDao().getAll())
        assertEquals(460500L, repo.dashboard.value.budget!!.cashCents)
        val latest = repo.previewReferenceBudget(460000, 30)
        assertEquals(299500L, latest.target)
        repo.setReferenceBudget(460000, 30, reviewed = latest)
        assertEquals(299500L, repo.dashboard.value.accountViews.single { it.id == b }.balanceCents)
        assertEquals(160500L, repo.dashboard.value.accountViews.single { it.id == a }.balanceCents)
    }

    @Test fun actualModeAndCoverageIncludedInEveryPreview() = runBlocking {
        repo.setReferenceBudget(160000, 10)
        val cash = repo.dashboard.value.defaultAccountId!!
        val product = repo.addCreditProduct("账单", debtCents = 24000)
        val today = LocalDate.now(repo.zone).toEpochDay()
        repo.createBill(product, today + 12, amountCents = 24000)
        repo.confirmCreditOverview()
        repo.addManualExpense(9000, cash, necessary = true)
        for (mode in ForwardBudget.Mode.entries) {
            val settings = repo.dashboard.value.preferences.settings!!
            repo.saveBudgetSettings(settings.copy(mode = mode, protection = 8000), settings)
            val preview = repo.previewReferenceBudget(150000, 30)
            assertEquals(8000L, preview.settings?.protection)
            assertEquals(24000L, preview.due)
            assertEquals(mode, preview.settings?.mode)
            assertTrue(preview.remaining < 5000L)
            repo.setReferenceBudget(150000, 30, reviewed = preview)
            assertEquals(preview.remaining, repo.dashboard.value.budget!!.m6TodayRemainingCents)
            assertEquals(preview.quota, repo.dashboard.value.budget!!.m6ReferenceQuotaCents)
        }
    }

    @Test fun enteredAmountsCannotTruncateOrWrap() {
        fun parse(s: String) = com.monertia.app.ui.m5.M5Format.parseYuan(s)
        assertEquals(460020L, parse("4,600.20"))
        assertEquals(3500L, parse("35"))
        listOf("4,60", "-3", "1.123", "123 0", "184467440737095516.17", "10000000000000.01").forEach {
            assertNull(it, parse(it))
        }
    }

    @Test fun invalidCalibrationCannotWrap() {
        assertTrue(runCatching { referenceAccountTarget(4000, mapOf(1L to Long.MIN_VALUE), null) }.isFailure)
        assertTrue(runCatching { referenceAccountTarget(0, mapOf(1L to Long.MAX_VALUE, 2L to Long.MAX_VALUE), null) }.isFailure)
        assertEquals(-1000L, referenceAccountTarget(0, mapOf(1L to 1000), null))
    }
}
