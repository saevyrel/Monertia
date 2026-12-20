package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.ui.m5.screens.parseBalanceInput
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M13AccountFlowTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private var a = 0L
    private var b = 0L

    @Before fun open() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, ZoneId.of("Asia/Shanghai"))
        repo.setReferenceBudget(160000L, 30, System.currentTimeMillis() - 86400000L)
        a = repo.dashboard.value.defaultAccountId!!
        b = repo.addAccount("B", ManageAccountType.BANK, 300000L, AddAccountSource.EXTERNAL)
        repo.confirmNoCredit()
        repo.refresh()
    }

    @After fun close() = db.close()

    private fun balances() = repo.dashboard.value.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
        .associate { it.id to it.balanceCents }

    private suspend fun createProductWithPeriod(): Long {
        val product = repo.addCreditProduct("月付", CreditProductType.CUSTOM, 0, 0)
        repo.confirmCreditOverview()
        val purchase = repo.recordCreditExpense(product, 60_000)
        repo.convertUnbilledToInstallment(purchase, 3,
            firstDueEpochDay = java.time.LocalDate.now(repo.zone).toEpochDay() + 2)
        repo.refresh()
        return product
    }

    private fun review(id: Long) = RepaymentReview(
        repo.dashboard.value.credit!!.products.single { it.accountId == id },
        repo.dashboard.value.accountViews.single { it.id == a }
    )

    @Test fun reviewedRepaymentHonorsExplicitPeriodAndRollsBackWithoutSpending() = runBlocking {
        val id = createProductWithPeriod()
        val initial = review(id)
        val period = initial.product.periods.maxBy { it.period.periodIndex }
        val todaySpent = repo.dashboard.value.budget!!.m6TodaySpentCents
        val tx = repo.recordCreditRepayment(id, a, 1200, autoAllocate = false, allocations = listOf(
            RepaymentAllocationRequest(periodId = period.period.id, kind = RepaymentAllocationKind.PERIOD, amountCents = 1200)
        ), reviewed = initial)
        assertEquals(158800L, balances()[a])
        assertEquals(todaySpent, repo.dashboard.value.budget!!.m6TodaySpentCents)
        val paid = review(id).product
        assertEquals(58800L, paid.debtCents)
        assertEquals(18800L, paid.periods.single { it.period.id == period.period.id }.outstandingCents)
        assertEquals(20000L, paid.periods.minBy { it.period.periodIndex }.outstandingCents)
        assertTrue(runCatching { repo.recordCreditRepayment(id, a, 1200, reviewed = initial) }.isFailure)
        repo.reverseRepayment(tx, "合成撤销")
        assertEquals(160000L, balances()[a])
        assertEquals(initial.product.debtCents, review(id).product.debtCents)
        assertTrue(repo.checkLedgerHealth().healthy)
    }

    @Test fun reviewedRepaymentRejectsChangedProductOrCashWithNoOrphanPosting() = runBlocking {
        val id = createProductWithPeriod()
        val stale = review(id)
        repo.recordCreditExpense(id, 1000)
        val after = review(id)
        val before = db.transactionDao().getAll()
        assertTrue(runCatching { repo.recordCreditRepayment(id, a, 1000, reviewed = stale) }.isFailure)
        assertTrue(runCatching { repo.recordCreditRepayment(id, b, 1000, reviewed = after) }.isFailure)
        assertTrue(runCatching { repo.recordCreditRepayment(id, a, 160001, reviewed = after) }.isFailure)
        assertEquals(before, db.transactionDao().getAll())
        assertEquals(0, db.creditAllocationDao().getActive().size)
        repo.recordCreditRepayment(id, a, 63000, reviewed = after)
        val paid = review(id).product
        assertEquals(0L, paid.debtCents)
        assertEquals(2000L, paid.prepaidCents)
        assertEquals(97000L, balances()[a])
    }

    @Test fun latestRepaymentListAndAtomicReplacementCheckOriginalAndNewPayer() = runBlocking {
        val id = createProductWithPeriod()
        val first = repo.recordCreditRepayment(id, a, 1200, reviewed = review(id))
        val old = review(id)
        val header = repo.activeRepayments(id, 1).single()
        assertEquals(first, header.id)
        assertEquals(a, header.cashAccountId)
        assertTrue(repo.activeRepayments(id + 20L, 12).isEmpty())
        repo.addManualExpense(500, a)
        val tx = db.transactionDao().getAll()
        assertTrue(runCatching { repo.reverseAndRebookRepayment(first, id, a, 1000, reviewed = old) }.isFailure)
        assertTrue(runCatching { repo.reverseAndRebookRepayment(first, id, b, 1000, reviewed = review(id)) }.isFailure)
        assertTrue(runCatching { repo.reverseAndRebookRepayment(first, id, a, 159501, reviewed = review(id)) }.isFailure)
        assertEquals(tx, db.transactionDao().getAll())
        assertEquals(listOf(header), repo.activeRepayments(id, 1))
        val reviewed = review(id).copy(account = repo.dashboard.value.accountViews.single { it.id == b })
        val new = repo.reverseAndRebookRepayment(first, id, b, 800, reviewed = reviewed)
        assertEquals(listOf(new), repo.activeRepayments(id, 12).map { it.id })
        assertEquals(b, repo.activeRepayments(id, 12).single().cashAccountId)
        assertEquals(mapOf(a to 159500L, b to 299200L), balances())
        assertEquals(59200L, review(id).product.debtCents)
        repo.reverseRepayment(new, "synthetic")
        assertTrue(repo.activeRepayments(id, 1).isEmpty())
        assertEquals(mapOf(a to 159500L, b to 300000L), balances())
        assertTrue(repo.checkLedgerHealth().healthy)
    }

    @Test fun reviewedReallocationRejectsStaleOrOverfilledTargetsAndNeverTouchesCash() = runBlocking {
        val id = createProductWithPeriod()
        val first = repo.recordCreditRepayment(id, a, 25000, reviewed = review(id))
        val after = review(id).product
        val previous = balances()
        val beforeRows = db.creditAllocationDao().getActive()
        val last = after.periods.maxBy { it.period.periodIndex }.period.id
        fun target(cents: Long) = RepaymentAllocationRequest(periodId = last, kind = RepaymentAllocationKind.PERIOD, amountCents = cents)
        val over = listOf(target(25000))
        assertTrue(runCatching { repo.reallocateRepayment(first, over, reviewed = after) }.isFailure)
        assertEquals(beforeRows, db.creditAllocationDao().getActive())
        val splits = listOf(target(18000), RepaymentAllocationRequest(kind = RepaymentAllocationKind.UNALLOCATED, amountCents = 7000))
        repo.reallocateRepayment(first, splits, reviewed = after)
        val current = db.creditAllocationDao().getActive()
        assertEquals(2000L, review(id).product.periods.single { it.period.id == last }.outstandingCents)
        assertTrue(runCatching { repo.reallocateRepayment(first, splits, reviewed = after) }.isFailure)
        assertEquals(current, db.creditAllocationDao().getActive())
        assertEquals(previous, balances())
    }

    @Test fun combinedBillCountsOnlyOnceAndReviewedCorrectionPreservesTotalDebt() = runBlocking {
        val id = createProductWithPeriod()
        val period = review(id).product.periods.first().period.id
        val tx = repo.recordCreditExpense(id, 42000)
        val initial = review(id).product
        val today = java.time.LocalDate.now(repo.zone).toEpochDay()
        val bill = repo.createBill(id, today + 3, linkTxIds = listOf(tx, tx), linkPeriodIds = listOf(period),
            reviewed = initial)
        val ready = review(id).product
        assertEquals(62000L, ready.obligationBillsCents)
        assertEquals(40000L, ready.obligationPeriodsCents)
        assertEquals(0L, ready.unbilledCents)
        assertEquals(0L, ready.deltaCents)
        assertTrue(runCatching { repo.createBill(id, today + 4, linkTxIds = listOf(tx), reviewed = initial) }.isFailure)
        assertTrue(runCatching { repo.correctCreditBill(bill, amountCents = 62001, reviewed = ready) }.isFailure)
        repo.correctCreditBill(bill, amountCents = 61000, reviewed = ready)
        assertEquals(1000L, review(id).product.deltaCents)
        assertTrue(runCatching { repo.correctCreditBill(bill, amountCents = 62000, reviewed = ready) }.isFailure)
        repo.correctCreditBill(bill, amountCents = 62000, reviewed = review(id).product)
        val after = review(id).product
        assertEquals(initial.debtCents, after.debtCents)
        assertEquals(0L, after.deltaCents)
        assertEquals(mapOf(a to 160000L, b to 300000L), balances())
        assertTrue(repo.checkLedgerHealth().healthy)
    }

    @Test fun oppositeAdjustmentsPreviewThenCommitTogether() = runBlocking {
        val book = balances()
        val next = mapOf(a to -500L, b to 460500L)
        val old = db.snapshotDao().getAll()
        val beforeCount = db.transactionDao().getAll().size
        val preview = repo.previewReconciliation(next)
        assertNotNull(preview)
        assertEquals(old, db.snapshotDao().getAll())
        repo.reconcileCash(book, next)
        assertEquals(next, balances())
        val result = repo.dashboard.value.budget!!
        assertEquals(preview, if (result.forward != null) result.m6TodayRemainingCents else result.remainingCents)
        assertEquals(460000L, result.cashCents)
        assertEquals(beforeCount, db.transactionDao().getAll().size)
        assertEquals(1, db.snapshotDao().getAll().takeLast(2).map { it.asOf }.distinct().size)
        repo = MonertiaRepository(db, repo.zone)
        repo.refresh()
        assertEquals(next, balances())
    }

    @Test fun failedSecondAccountRollsBackEntireGroup() = runBlocking {
        val book = balances()
        val old = db.snapshotDao().getAll()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_second BEFORE INSERT ON balance_snapshots WHEN NEW.accountId=$b BEGIN SELECT RAISE(ABORT, 'test'); END"
        )
        val failed = runCatching { repo.reconcileCash(book, linkedMapOf(a to 100L, b to 200L)) }
        assertTrue(failed.isFailure)
        assertEquals(old, db.snapshotDao().getAll())
        repo.refresh()
        assertEquals(book, balances())
    }

    @Test fun staleOrInvalidPreviewCannotReplaceAnIncomingPayment() = runBlocking {
        val book = balances()
        val old = db.snapshotDao().getAll()
        repo.addManualIncome(500L, a)
        assertTrue(runCatching { repo.reconcileCash(book, book) }.isFailure)
        assertTrue(runCatching { repo.reconcileCash(balances(), mapOf(a to 0L)) }.isFailure)
        assertTrue(runCatching { repo.reconcileCash(balances(), book + (b to Long.MAX_VALUE)) }.isFailure)
        assertEquals(old, db.snapshotDao().getAll())
        assertEquals(160500L, balances()[a])
    }

    @Test fun checkedTransferAndReversalKeepCashConstant() = runBlocking {
        val book = balances()
        val id = repo.addManualTransfer(5000L, a, b, checkCashAccounts = true)
        assertEquals(mapOf(a to 155000L, b to 305000L), balances())
        assertEquals(460000L, repo.dashboard.value.budget!!.cashCents)
        repo.reverseTransaction(id, "test")
        assertEquals(book, balances())
        val n = db.transactionDao().getAll().size
        assertTrue(runCatching { repo.addManualTransfer(1, a, a, checkCashAccounts = true) }.isFailure)
        assertTrue(runCatching { repo.addManualTransfer(160001, a, b, checkCashAccounts = true) }.isFailure)
        assertTrue(runCatching { repo.addManualTransfer(1, a, b, Long.MAX_VALUE, checkCashAccounts = true) }.isFailure)
        assertEquals(n, db.transactionDao().getAll().size)
    }

    @Test fun datedTransferRequiresExplicitReviewForCoveredLeg() = runBlocking {
        val at = db.snapshotDao().latestForAccount(b)!!.asOf
        val book = balances()
        val n = db.transactionDao().getAll().size
        val failed = runCatching { repo.addManualTransfer(100, a, b, at, checkCashAccounts = true) }
        val review = (failed.exceptionOrNull() as MonertiaRepository.ReviewTransfer).review
        assertNull(review.fromAsOf)
        assertEquals(at, review.toAsOf)
        assertEquals(book, balances())
        assertTrue(runCatching { repo.addManualTransfer(200, a, b, at, checkCashAccounts = true, reviewed = review) }.isFailure)
        assertEquals(n, db.transactionDao().getAll().size)
        repo.addManualTransfer(100, a, b, at, checkCashAccounts = true, reviewed = review)
        assertEquals(mapOf(a to 159900L, b to 300000L), balances())
    }

    @Test fun signedBalanceNeverDropsDigits() {
        assertEquals(-149L, parseBalanceInput("−1.49"))
        assertEquals(100L, parseBalanceInput("1.0"))
        listOf("-", "", "1.009", "98..34", "014-5", "1,9", "10000000000000000000000").forEach {
            assertNull(it, parseBalanceInput(it))
        }
    }
}
