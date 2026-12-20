package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.*
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingClassification
import com.monertia.core.notification.PendingStatus
import com.monertia.core.notification.TxKindHint
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CreditM2RepositoryTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now: Long = 0
    private var today: Long = 0

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 100_000, days = 10)
        // 取快照之后的时刻，避免 setUp 跨毫秒时 refresh 早于初始快照导致 C=0 的测试抖动。
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        repo.refresh(now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun credit(): CreditEngineResult = repo.dashboard.value.credit!!
    private suspend fun productId(name: String = "白条"): Long = repo.dashboard.value.credit!!.products.first { it.name == name }.accountId
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id

    private suspend fun newProduct(name: String = "白条", debt: Long = 0, prepaid: Long = 0): Long =
        repo.addCreditProduct(name, CreditProductType.BAITIAO, debtCents = debt, prepaidCents = prepaid, now = now)

    @Test
    fun p300Expense1000RecordsFullAmountAndPrepaidApplication() = runBlocking {
        val account = newProduct("白条", 0, 300)
        repo.recordCreditExpense(account, 1000, occurredAt = now, now = now)
        repo.confirmCreditOverview(now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(700, p.debtCents)
        assertEquals(0, p.prepaidCents)
        assertEquals(700, p.unbilledCents)
        assertEquals(0, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(CreditState.COMPLETE, c.state)
        val tx = db.transactionDao().getAll().first { it.type == TxType.EXPENSE_CREDIT.name }
        assertEquals(1000, tx.amountCents)
        assertEquals(300, tx.prepaidAppliedCents)
        assertEquals("CREDIT_DEFERRED", db.transactionDao().allocationsFor(tx.id).single().funding)
    }

    @Test
    fun p300Installment1000TotalDue700AndQ35() = runBlocking {
        val account = newProduct("白条", 0, 300)
        repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 1000, feeCents = 0,
            totalPeriods = 20, firstDueEpochDay = today + 5, occurredAt = now, title = "测试分期", now = now
        )
        repo.confirmCreditOverview(now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(700, p.debtCents)
        assertEquals(0, p.prepaidCents)
        assertEquals(700, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        assertEquals(1, p.plans.size)
        assertEquals(700, p.plans.first().plan.totalDueCents)
        assertEquals(300, p.plans.first().plan.prepaidAppliedCents)
        assertEquals(20, p.plans.first().periods.size)
        assertEquals(35, p.plans.first().periods.first().period.totalDueCents)
        assertEquals(35, p.qRawCents)
        assertEquals(35, p.qEffCents)
        assertFalse(p.plans.first().periods.first().overdue)
    }

    @Test
    fun unbilledRefund800WithP300LeavesD0P100U0Delta0() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val txId = repo.recordCreditExpense(account, 1000, occurredAt = now, now = now)
        repo.recordCreditRefund(txId, 800, occurredAt = now, now = now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(0, p.debtCents)
        assertEquals(100, p.prepaidCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.unallocatedCents)
        assertEquals(0, p.deltaCents)
        assertEquals(100, c.totals.prepaidCents)
    }

    @Test
    fun billFromUnbilledLinksNetAndShowsQ() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val txId = repo.recordCreditExpense(account, 1000, occurredAt = now, now = now)
        repo.createBillFromUnbilled(txId, dueDate = today + 10, now = now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(700, p.debtCents)
        assertEquals(700, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(700, p.qRawCents)
        assertEquals(0, p.deltaCents)
        val bill = p.bills.single()
        assertEquals(700, bill.bill.billAmountCents)
        assertEquals(1, bill.linkedTxIds.size)
    }

    @Test
    fun installmentRefundKeepsOriginalFormulaAndAdjustsEffectiveObligation() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val txId = repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 1000, feeCents = 0,
            totalPeriods = 20, firstDueEpochDay = today + 5, occurredAt = now, title = "分期", now = now
        )
        repo.recordCreditRefund(txId, 100, occurredAt = now, now = now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        val plan = p.plans.single()
        assertEquals(700, plan.plan.totalDueCents)
        assertEquals(300, plan.plan.prepaidAppliedCents)
        assertEquals(600, plan.effectiveTotalDueCents)
        assertEquals(600, p.debtCents)
        assertEquals(600, p.obligationCents)
        assertEquals(0, p.prepaidCents)
        assertEquals(0, p.deltaCents)
        assertEquals(600, plan.periods.sumOf { it.effectiveDueCents })
        assertEquals(100, plan.activeRefundAdjustmentsCents)
    }

    @Test
    fun refundAfterPartialPaidOnlyReducesUnpaidAndExcessBecomesP() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val txId = repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 1000, feeCents = 0,
            totalPeriods = 20, firstDueEpochDay = today + 2, occurredAt = now, title = "分期", now = now
        )
        repo.recordCreditRepayment(account, cashId(), 200, occurredAt = now, now = now, includeFuture = true)
        repo.recordCreditRefund(txId, 600, occurredAt = now, now = now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(0, p.debtCents)
        assertEquals(100, p.prepaidCents)
        assertEquals(0, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(700, p.plans.single().plan.totalDueCents)
        assertEquals(200, p.plans.single().effectiveTotalDueCents)
        assertEquals(200, p.plans.single().periods.sumOf { it.effectiveDueCents })
        assertEquals(500, p.plans.single().activeRefundAdjustmentsCents)
    }

    @Test
    fun unallocatedBeyondQEffDoesNotBecomeP() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val billedId = repo.recordCreditExpense(account, 200, occurredAt = now, now = now)
        repo.recordCreditExpense(account, 800, occurredAt = now, now = now)
        repo.createBill(account, dueDate = today + 5, linkTxIds = listOf(billedId), now = now)
        // 账单 200 + 未出账 800，D=1000；Q_raw=200
        repo.recordCreditRepayment(account, cashId(), 500, occurredAt = now, now = now, autoAllocate = true)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(500, p.debtCents)
        assertEquals(0, p.prepaidCents)
        assertEquals(300, p.unallocatedCents)
        assertEquals(0, p.qEffCents)
        assertEquals(0, p.deltaCents)
        assertEquals(800, p.unbilledCents)
    }

    @Test
    fun reverseUnallocatedRepaymentRestoresDAndClearsA() = runBlocking {
        val account = newProduct("白条", 1000, 0)
        val payId = repo.recordCreditRepayment(account, cashId(), 200, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(800, p.debtCents)
        assertEquals(200, p.unallocatedCents)
        repo.reverseRepayment(payId, "测试撤销", now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(1000, p.debtCents)
        assertEquals(0, p.unallocatedCents)
        assertTrue(db.creditAllocationDao().getByTx(payId).all { it.status == "REVERSED" })
        assertTrue(db.creditAllocationDao().getByTx(payId).none { it.status == "ACTIVE" })
    }

    @Test
    fun reverseRepaymentIsRejectedWhenExtraPWasConsumed() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val payId = repo.recordCreditRepayment(account, cashId(), 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(100, p.prepaidCents)
        repo.recordCreditExpense(account, 150, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0, p.prepaidCents)
        assertEquals(50, p.debtCents)
        try {
            repo.reverseRepayment(payId, "不应成功", now = now)
            fail("应当拒绝撤销已消耗的溢缴依赖")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("溢缴"))
        }
        // 拒绝后 D/A 不变
        p = credit().products.first { it.accountId == account }
        assertEquals(50, p.debtCents)
    }

    @Test
    fun convertUnbilledWithPriorRefundInheritsEffectiveObligation() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val txId = repo.recordCreditExpense(account, 1000, occurredAt = now, now = now)
        repo.recordCreditRefund(txId, 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(600, p.debtCents)
        assertEquals(600, p.unbilledCents)
        val planId = repo.convertUnbilledToInstallment(
            txId = txId, totalPeriods = 20, feeCents = 0,
            firstDueEpochDay = today + 3, title = "转分期", now = now
        )
        val c = credit()
        p = c.products.first { it.accountId == account }
        assertEquals(600, p.debtCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(600, p.obligationCents)
        assertEquals(0, p.deltaCents)
        val plan = p.plans.first { it.plan.id == planId }
        assertEquals(700, plan.plan.totalDueCents)
        assertEquals(600, plan.effectiveTotalDueCents)
        assertEquals(100, plan.activeRefundAdjustmentsCents)
        assertEquals(20, plan.periods.size)
    }

    @Test
    fun adjustedStandalonePeriodIncludedInBillKeepsEffectiveAmount() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val txId = repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 1000, feeCents = 0,
            totalPeriods = 20, firstDueEpochDay = today + 2, occurredAt = now, title = "分期", now = now
        )
        repo.recordCreditRefund(txId, 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        val periodIds = p.plans.single().periods.map { it.period.id }
        assertEquals(600, p.obligationCents)
        repo.createBill(account, dueDate = today + 5, linkPeriodIds = periodIds, now = now)
        val c = credit()
        p = c.products.first { it.accountId == account }
        assertEquals(600, p.debtCents)
        assertEquals(600, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        assertEquals(600, p.bills.single().bill.billAmountCents)
        assertEquals(600, p.qRawCents)
    }

    @Test
    fun billRefundAdjustsEffectiveBillWithoutRewritingOriginal() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val txId = repo.recordCreditExpense(account, 700, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(txId, dueDate = today + 5, now = now)
        repo.recordCreditRefund(txId, 100, occurredAt = now, now = now)
        val c = credit()
        val p = c.products.first { it.accountId == account }
        val bill = p.bills.single { it.bill.id == billId }
        assertEquals(700, bill.bill.billAmountCents)
        assertEquals(600, bill.effectiveDueCents)
        assertEquals(600, bill.outstandingCents)
        assertEquals(600, p.debtCents)
        assertEquals(600, p.obligationCents)
        assertEquals(0, p.deltaCents)
    }

    @Test
    fun budgetUsesPlanCAndDualMetrics() = runBlocking {
        val account = newProduct("白条", 0, 300)
        repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 1000, feeCents = 0,
            totalPeriods = 20, firstDueEpochDay = today + 5, occurredAt = now, now = now
        )
        repo.confirmCreditOverview(now)
        val b = repo.dashboard.value.budget!!
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(35, b.qBudgetCents)
        assertEquals(1000, b.consumptionTodayCents)
        assertEquals(0, b.budgetUsedTodayCents)
        assertEquals(100_000L - 35, b.aPlanCents)
        assertEquals(Math.floorDiv(100_000L - 35, 10L), b.planCents)
        assertEquals(0, b.remainingCents - b.planCents)
    }

    @Test
    fun coverageWindowAndNextIncomeExtendQ() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val a = repo.recordCreditExpense(account, 200, occurredAt = now, now = now)
        val b = repo.recordCreditExpense(account, 300, occurredAt = now, now = now)
        val c = repo.recordCreditExpense(account, 100, occurredAt = now, now = now)
        repo.createBillFromUnbilled(a, dueDate = today + 15, now = now)
        repo.createBillFromUnbilled(b, dueDate = today + 45, now = now)
        repo.createBillFromUnbilled(c, dueDate = today + 35, now = now)
        repo.confirmCreditOverview(now)
        var credit = credit()
        assertEquals(200, credit.totals.qEffCents)
        repo.setNextIncomeDate(today + 40, now)
        credit = credit()
        assertEquals(300, credit.totals.qEffCents) // 15 + 35 天纳入；45 天不纳入
        repo.setCoverageDays(60, now)
        credit = credit()
        assertEquals(600, credit.totals.qEffCents)
        assertEquals(0, credit.totals.deltaCents)
    }

    @Test
    fun confirmNoCreditRequiresAllZeroIncludingPrepaidAndOutstandingBill() = runBlocking {
        val account = newProduct("白条", 0, 100)
        try {
            repo.confirmNoCredit(now)
            fail("有溢缴时不能确认没有信用负债")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不能确认"))
        }
    }

    @Test
    fun confirmNoCreditRequiresNoOutstandingObligation() = runBlocking {
        val account = newProduct("白条", 0, 0)
        repo.createBill(account, dueDate = today + 5, amountCents = 100, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(0, p.prepaidCents)
        assertTrue(p.obligationCents > 0)
        try {
            repo.confirmNoCredit(now)
            fail("有未清义务时不能确认没有信用负债")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不能确认"))
        }
    }

    @Test
    fun noCreditConfirmedAfterQuickStart() = runBlocking {
        repo.confirmNoCredit(now)
        val c = credit()
        assertEquals(CreditState.CONFIRMED_NONE, c.state)
        val b = repo.dashboard.value.budget!!
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(0, b.qBudgetCents)
    }

    @Test
    fun installmentWithFeeAndAdditionalFeeLinks() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val txId = repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 4000, feeCents = 200,
            totalPeriods = 20, firstDueEpochDay = today + 5, occurredAt = now, title = "含手续费分期", now = now
        )
        var p = credit().products.first { it.accountId == account }
        assertEquals(4200, p.debtCents)
        assertEquals(4200, p.obligationCents)
        assertEquals(20, p.plans.single().periods.size)
        assertEquals(210, p.plans.single().periods.first().period.totalDueCents)
        assertEquals(210, p.qRawCents)
        assertEquals(-4200, credit().totals.creditNetCents)
        assertEquals(4200, repo.dashboard.value.budget!!.consumptionTodayCents)
        assertEquals(0, repo.dashboard.value.budget!!.budgetUsedTodayCents)
        val planId = p.plans.single().plan.id
        val feeTx = repo.addPlanFeeTransaction(planId, 100, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(4300, p.debtCents)
        assertEquals(4300, p.obligationCents)
        assertEquals(100, p.plans.single().plan.feeTotalCents - 200)
        assertEquals(4300, p.plans.single().plan.totalDueCents)
        assertEquals(310, p.plans.single().periods.last().period.totalDueCents)
        assertTrue(db.creditFeeLinkDao().getAll().any { it.txId == feeTx && it.planId == planId })
    }

    @Test
    fun multiplePlansEarlyRepaymentAllocatesByPriorityAndMarksRecalc() = runBlocking {
        val account = newProduct("白条", 0, 0)
        repo.recordCreditExpenseWithPlan(account, 1000, 0, 10, today + 5, occurredAt = now, title = "A", now = now)
        repo.recordCreditExpenseWithPlan(account, 2000, 0, 10, today + 5, occurredAt = now, title = "B", now = now)
        repo.confirmCreditOverview(now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(3000, p.debtCents)
        assertEquals(300, p.qRawCents)
        val beforePlan = repo.dashboard.value.budget!!.planCents
        // 显式提前还到未来：覆盖近期还款范围外的期次；默认不越界的行为由 M3PlanTest 覆盖。
        repo.recordCreditRepayment(account, cashId(), 500, occurredAt = now, now = now, autoAllocate = true, includeFuture = true)
        p = credit().products.first { it.accountId == account }
        assertEquals(2500, p.debtCents)
        assertEquals(0, p.qRawCents) // 两笔首期 100+200 已还，剩余 200 提前还未来期
        assertEquals(2500, p.obligationCents)
        assertEquals(0, p.deltaCents)
        val alloc = db.creditAllocationDao().getActive().filter { it.kind in setOf("BILL", "PERIOD") }
        assertEquals(500, alloc.sumOf { it.amountCents })
        // M3 活公式：C 减少 500、Q 从 300 降到 0（原应还首期 300 已还）→ A=C−Q 减少 200，
        // 10 天周期下每天额度从 9970 实时变成 9950，不需要“重算”按钮。
        assertFalse(repo.dashboard.value.budget!!.recalcRequired)
        assertEquals(9950L, repo.dashboard.value.budget!!.planCents)
        assertTrue(p.plans.all { it.periods.first().paidCents > 0 || it.periods.first().includedInBill })
    }

    @Test
    fun voidBillAndPlanReturnItemsToUnbilledWithoutDeletingHistory() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val txId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(txId, dueDate = today + 5, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(500, p.obligationCents)
        repo.voidBill(billId, "测试作废", now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0, p.obligationCents)
        assertEquals(500, p.unbilledCents)
        assertEquals(500, p.debtCents)
        assertEquals(0, p.deltaCents)
        assertEquals("VOIDED", db.creditBillDao().getById(billId)!!.status)
        assertEquals("REMOVED", db.creditBillItemDao().getAll().single().status)
        // 再建账单并还款后，不能作废
        val bill2 = repo.createBillFromUnbilled(txId, dueDate = today + 6, now = now)
        repo.recordCreditRepayment(account, cashId(), 100, occurredAt = now, now = now)
        try {
            repo.voidBill(bill2, "已还", now = now)
            fail("已还款账单不能作废")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已还款"))
        }
    }

    @Test
    fun reclassifyFundingMovesPostingWithoutNewTransaction() = runBlocking {
        val secondCash = repo.addAccount("银行卡", ManageAccountType.BANK, 50_000, AddAccountSource.EXTERNAL)
        val cash = cashId()
        repo.recalculateToday()
        val beforeC = repo.dashboard.value.budget!!.cashCents
        val beforePlan = repo.dashboard.value.budget!!.planCents
        val txCountBefore = db.transactionDao().getAll().size
        val txId = repo.addManualExpense(5_000, cash, merchant = "测试")
        val txAfter = db.transactionDao().getById(txId)!!
        assertEquals(cash, txAfter.fundingAccountId)
        repo.reclassifyFunding(txId, secondCash)
        val moved = db.transactionDao().getById(txId)!!
        assertEquals(secondCash, moved.fundingAccountId)
        assertEquals("CONFIRMED", moved.fundingStatus)
        assertEquals(txCountBefore + 1, db.transactionDao().getAll().size)
        assertEquals(beforeC - 5_000, repo.dashboard.value.budget!!.cashCents)
        assertEquals(beforePlan, repo.dashboard.value.budget!!.planCents)
        assertEquals(secondCash, db.transactionDao().postingsFor(txId).first { it.role == "CASH_LEG" }.accountId)
    }

    @Test
    fun refundBeforeBillingDoesNotResurrectAmount() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val txId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        repo.recordCreditRefund(txId, 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(400, p.unbilledCents)
        repo.createBillFromUnbilled(txId, dueDate = today + 5, now = now)
        val c = credit()
        p = c.products.first { it.accountId == account }
        assertEquals(400, p.debtCents)
        assertEquals(400, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        assertEquals(400, p.bills.single().bill.billAmountCents)
    }

    @Test
    fun unallocatedRefundCreditAppliesToOtherBill() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val planTx = repo.recordCreditExpenseWithPlan(
            account, 1000, 0, 20, today + 5, occurredAt = now, title = "计划", now = now
        )
        val other = repo.recordCreditExpense(account, 200, occurredAt = now, now = now)
        repo.createBillFromUnbilled(other, dueDate = today + 5, now = now)
        repo.recordCreditRefund(planTx, 800, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(100, p.debtCents)
        assertEquals(100, p.unallocatedCents)
        assertEquals(200, p.obligationCents)
        assertEquals(100, p.qEffCents)
        assertEquals(0, p.prepaidCents)
        assertEquals(0, p.deltaCents)
        repo.applyUnallocatedNow(account, now)
        p = credit().products.first { it.accountId == account }
        assertEquals(100, p.debtCents)
        assertEquals(0, p.unallocatedCents)
        assertEquals(100, p.obligationCents)
        assertEquals(100, p.qEffCents)
        assertEquals(0, p.deltaCents)
        assertEquals(100, p.bills.single().effectiveDueCents)
    }

    @Test
    fun reverseRepaymentWithBillAllocationRestoresBillAndDebt() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val txId = repo.recordCreditExpense(account, 300, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(txId, dueDate = today + 5, now = now)
        val payId = repo.recordCreditRepayment(account, cashId(), 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(200, p.debtCents)
        assertEquals(200, p.obligationCents)
        assertEquals(200, p.qRawCents)
        repo.reverseRepayment(payId, "测试", now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(300, p.debtCents)
        assertEquals(300, p.obligationCents)
        assertEquals(300, p.qRawCents)
        assertEquals(0, p.bills.single().bill.paidCents)
        assertEquals(CreditBillStatus.OPEN, p.bills.single().bill.status)
        assertEquals(0, p.unallocatedCents)
        assertEquals(0, p.deltaCents)
        assertTrue(db.creditAllocationDao().getByTx(payId).all { it.status == "REVERSED" })
        // 重复撤销必须拒绝且不改数据
        try {
            repo.reverseRepayment(payId, "重复撤销", now = now)
            fail("重复撤销必须拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("活动分配"))
        }
        p = credit().products.first { it.accountId == account }
        assertEquals(300, p.debtCents)
        assertEquals(300, p.obligationCents)
    }

    @Test
    fun estimateAndBackfillLeadToComplete() = runBlocking {
        val account = newProduct("白条", 1000, 0)
        var c = credit()
        assertEquals(CreditState.INCOMPLETE, c.state)
        repo.estimateCreditFromLegacy(now)
        c = credit()
        assertEquals(CreditState.ESTIMATED, c.state)
        assertEquals(1000, repo.dashboard.value.budget!!.qBudgetCents)
        // 补录历史分期覆盖欠款；确认后 COMPLETE，预算按 Q 计算
        repo.recordLegacyPlan(account, 1000, 10, today + 5, "历史分期", now = now)
        repo.confirmCreditOverview(now)
        c = credit()
        assertEquals(CreditState.COMPLETE, c.state)
        assertEquals(0, c.totals.deltaCents)
        assertEquals(100, c.totals.qEffCents)
        assertEquals(100, repo.dashboard.value.budget!!.qBudgetCents)
    }

    @Test
    fun voidPlanReturnsPurchaseToUnbilledAndRejectsAfterPayment() = runBlocking {
        val account = newProduct("白条", 0, 0)
        repo.recordCreditExpenseWithPlan(account, 1000, 0, 10, today + 5, occurredAt = now, title = "待作废", now = now)
        val planId = credit().products.first { it.accountId == account }.plans.single().plan.id
        repo.voidPlan(planId, "测试作废", now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(1000, p.debtCents)
        assertEquals(0, p.obligationCents)
        assertEquals(1000, p.unbilledCents)
        assertEquals(0, p.qRawCents)
        assertEquals(0, p.deltaCents)
        assertEquals("VOIDED", db.creditPlanDao().getById(planId)!!.status)
        assertTrue(db.creditPeriodDao().getByPlan(planId).all { it.status == "VOIDED" })
        assertEquals(1, db.transactionDao().getAll().size) // 原消费交易保留
        try {
            repo.voidPlan(planId, "重复作废", now = now)
            fail("已作废计划不能重复作废")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已作废"))
        }
        // 新计划已有还款时不能作废
        repo.recordCreditExpenseWithPlan(account, 500, 0, 10, today + 5, occurredAt = now, title = "已还", now = now)
        val paidPlanId = credit().products.first { it.accountId == account }.plans
            .first { it.plan.status == InstallmentPlanStatus.ACTIVE }.plan.id
        repo.recordCreditRepayment(account, cashId(), 50, occurredAt = now, now = now)
        try {
            repo.voidPlan(paidPlanId, "已还", now = now)
            fail("已有期次还款不能作废")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已有期次还款"))
        }
    }

    @Test
    fun reallocateRepaymentMovesActiveRowsAndKeepsOldRowsReversed() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val tx1 = repo.recordCreditExpense(account, 300, occurredAt = now, now = now)
        val tx2 = repo.recordCreditExpense(account, 200, occurredAt = now, now = now)
        val bill1 = repo.createBillFromUnbilled(tx1, dueDate = today + 5, now = now)
        val bill2 = repo.createBillFromUnbilled(tx2, dueDate = today + 10, now = now)
        val payId = repo.recordCreditRepayment(account, cashId(), 100, occurredAt = now, now = now)
        var c = credit()
        assertEquals(100, c.products.first { it.accountId == account }.bills.first { it.bill.id == bill1 }.bill.paidCents)
        assertEquals(0, c.products.first { it.accountId == account }.bills.first { it.bill.id == bill2 }.bill.paidCents)
        repo.reallocateRepayment(
            payId,
            listOf(RepaymentAllocationRequest(kind = RepaymentAllocationKind.BILL, amountCents = 100, billId = bill2)),
            now = now
        )
        c = credit()
        val p = c.products.first { it.accountId == account }
        assertEquals(0, p.bills.first { it.bill.id == bill1 }.bill.paidCents)
        assertEquals(100, p.bills.first { it.bill.id == bill2 }.bill.paidCents)
        assertEquals(400, p.debtCents)
        assertEquals(400, p.obligationCents)
        assertEquals(0, p.deltaCents)
        val rows = db.creditAllocationDao().getByTx(payId)
        assertEquals(1, rows.count { it.status == "ACTIVE" && it.billId == bill2 && it.amountCents == 100L })
        assertEquals(1, rows.count { it.status == "REVERSED" && it.billId == bill1 && it.amountCents == 100L })
        assertEquals(100, rows.filter { it.status == "ACTIVE" }.sumOf { it.amountCents })
        // EXTRA 还款拒绝重分配
        val extraPay = repo.recordCreditRepayment(account, cashId(), 600, occurredAt = now, now = now)
        try {
            repo.reallocateRepayment(
                extraPay,
                listOf(RepaymentAllocationRequest(kind = RepaymentAllocationKind.UNALLOCATED, amountCents = 600)),
                now = now
            )
            fail("含 EXTRA 的还款不能重分配")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("溢缴"))
        }
    }

    @Test
    fun reallocateRefundCreditMovesUnallocatedToBill() = runBlocking {
        val account = newProduct("白条", 0, 300)
        val planTx = repo.recordCreditExpenseWithPlan(
            account, 1000, 0, 20, today + 5, occurredAt = now, title = "计划", now = now
        )
        val other = repo.recordCreditExpense(account, 200, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(other, dueDate = today + 5, now = now)
        repo.recordCreditRefund(planTx, 800, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(100, p.unallocatedCents)
        assertEquals(100, p.debtCents)
        assertEquals(200, p.obligationCents)
        val unalloc = db.creditAdjustmentDao().getAll().single {
            it.kind == "UNALLOCATED_REFUND" && it.status == "ACTIVE"
        }
        repo.reallocateRefundCredit(unalloc.id, targetBillId = billId, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0, p.unallocatedCents)
        assertEquals(100, p.debtCents)
        assertEquals(100, p.obligationCents)
        assertEquals(100, p.qEffCents)
        assertEquals(0, p.deltaCents)
        assertEquals(100, p.bills.single().effectiveDueCents)
        val adjs = db.creditAdjustmentDao().getAll()
        assertEquals(1, adjs.count { it.kind == "UNALLOCATED_REFUND" && it.status == "REVERSED" })
        assertEquals(1, adjs.count { it.kind == "REFUND_BILL" && it.status == "ACTIVE" && it.billId == billId && it.amountCents == 100L })
    }

    @Test
    fun bankEvidenceCreatesFundingReclassPendingAndConfirmMovesPosting() = runBlocking {
        val wallet = repo.addAccount("我的微信", ManageAccountType.WECHAT, 100_000, AddAccountSource.EXTERNAL)
        val bank = repo.addAccount("我的银行卡", ManageAccountType.BANK, 100_000, AddAccountSource.EXTERNAL)
        val t = System.currentTimeMillis()
        fun n(pkg: String, key: String, title: String, text: String, at: Long) =
            CapturedNotification(pkg, key, at, at, title, text, source = CaptureSource.NOTIFICATION)
        repo.recordCapturedNotification(n("com.tencent.mm", "wx-20", "微信支付", "微信支付：已支付¥20.00", t))
        var tx = db.transactionDao().getAll().single()
        assertEquals(wallet, tx.fundingAccountId)
        assertEquals("PROVISIONAL", tx.fundingStatus)
        val beforeC = repo.dashboard.value.budget!!.cashCents
        val beforePlan = repo.dashboard.value.budget!!.planCents
        val out = repo.recordCapturedNotification(n("com.icbc", "bank-20", "工商银行", "【工商银行】尾号1234卡支出20.00元", t + 100))
        assertEquals("reclass_pending", out.kind)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(2, db.txSourceDao().getForTx(tx.id).size)
        val pending = repo.dashboard.value.pending.single { it.kind == PendingKind.FUNDING_RECLASS }
        assertEquals(tx.id, pending.relatedTxId)
        assertEquals(bank, pending.suggestedAccountId)
        assertEquals(PendingStatus.READY_TO_CONFIRM, pending.status)
        repo.confirmFundingReclass(pending.id)
        tx = db.transactionDao().getById(tx.id)!!
        assertEquals(bank, tx.fundingAccountId)
        assertEquals("CONFIRMED", tx.fundingStatus)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(2_000, tx.amountCents)
        assertEquals(t, tx.occurredAt)
        assertEquals(bank, db.transactionDao().postingsFor(tx.id).first { it.role == "CASH_LEG" }.accountId)
        assertEquals(beforeC, repo.dashboard.value.budget!!.cashCents)
        assertEquals(beforePlan, repo.dashboard.value.budget!!.planCents)
        assertTrue(repo.dashboard.value.pending.none { it.kind == PendingKind.FUNDING_RECLASS })
        assertTrue(db.auditDao().getRecent(200).any { it.detail.contains("funding reclass") })
        // 忽略/保持原账户：交易仍为 PROVISIONAL，账户不变
        repo.recordCapturedNotification(n("com.tencent.mm", "wx-30", "微信支付", "微信支付：已支付¥30.00", t + 500))
        val tx2 = db.transactionDao().getAll().first { it.amountCents == 3_000L }
        assertEquals(wallet, tx2.fundingAccountId)
        assertEquals("PROVISIONAL", tx2.fundingStatus)
        val outDismiss = repo.recordCapturedNotification(n("com.icbc", "bank-30", "工商银行", "【工商银行】尾号1234卡支出30.00元", t + 600))
        assertEquals("reclass_pending", outDismiss.kind)
        val pending2 = repo.dashboard.value.pending.single { it.kind == PendingKind.FUNDING_RECLASS }
        repo.dismissPending(pending2.id)
        val tx2After = db.transactionDao().getById(tx2.id)!!
        assertEquals(wallet, tx2After.fundingAccountId)
        assertEquals("PROVISIONAL", tx2After.fundingStatus)
        assertEquals(2, db.transactionDao().getAll().size)
        assertEquals(2, db.txSourceDao().getForTx(tx2.id).size)
    }

    @Test
    fun unlinkBillItemAndRemovePeriodKeepLedgerBalanced() = runBlocking {
        val account = newProduct("白条", 0, 300)
        repo.recordCreditExpenseWithPlan(account, 1000, 0, 20, today + 5, occurredAt = now, title = "计划", now = now)
        val expense = repo.recordCreditExpense(account, 200, occurredAt = now, now = now)
        val periodId = db.creditPeriodDao().getAll().first { it.periodIndex == 1 }.id
        val billId = repo.createBill(
            creditAccountId = account, dueDate = today + 5,
            linkTxIds = listOf(expense), linkPeriodIds = listOf(periodId),
            note = "混合账单", now = now
        )
        var c = credit()
        var p = c.products.first { it.accountId == account }
        val billState = p.bills.single()
        assertEquals(235, billState.effectiveDueCents)
        assertEquals(setOf(expense), billState.linkedTxIds.toSet())
        assertEquals(listOf(periodId), billState.linkedPeriodIds)
        assertEquals(1, billState.linkedBillItemIds.size)
        assertEquals(900, p.debtCents)
        assertEquals(900, p.obligationCents)
        assertEquals(0, p.deltaCents)
        // 移出消费明细：账单回到仅含期次，消费退回未出账
        repo.unlinkBillItem(billState.linkedBillItemIds.single(), "测试调整", now = now)
        c = credit()
        p = c.products.first { it.accountId == account }
        assertEquals(35, p.bills.single().effectiveDueCents)
        assertEquals(200, p.unbilledCents)
        assertEquals(900, p.debtCents)
        assertEquals(700, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals("REMOVED", db.creditBillItemDao().getAll().single().status)
        // 拆出期次：账单归零、期次恢复独立
        repo.removePeriodFromBill(periodId, "测试拆出", now = now)
        c = credit()
        p = c.products.first { it.accountId == account }
        assertEquals(0, p.bills.single().effectiveDueCents)
        assertTrue(p.periods.first { it.period.id == periodId }.includedInBill == false)
        assertEquals(700, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(200, p.unbilledCents)
        assertEquals(35, p.qRawCents)
        assertEquals(35, p.qEffCents)
    }

    @Test
    fun failedRepaymentLeavesNoLedgerOrAllocationButAudits() = runBlocking {
        val account = newProduct("白条", 1000, 0)
        val txBefore = db.transactionDao().getAll().size
        val auditBefore = db.auditDao().getRecent(500).size
        try {
            repo.recordCreditRepayment(
                account, cashId(), 100, occurredAt = now, now = now, autoAllocate = false,
                allocations = listOf(RepaymentAllocationRequest(kind = RepaymentAllocationKind.UNALLOCATED, amountCents = 50))
            )
            fail("手工分配不足必须拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不足"))
        }
        assertEquals(txBefore, db.transactionDao().getAll().size)
        assertTrue(db.creditAllocationDao().getAll().isEmpty())
        val p = credit().products.first { it.accountId == account }
        assertEquals(1000, p.debtCents)
        assertEquals(0, p.obligationCents)
        assertEquals(0, p.unallocatedCents)
        assertEquals(1000, p.deltaCents)
        val audit = db.auditDao().getRecent(500)
        assertTrue(audit.size > auditBefore)
        assertTrue(audit.any { it.entityType == "credit_repayment_failed" && it.detail.contains("failed repayment") })
    }

    @Test
    fun cr26_inWindowRepaymentKeepsCapacityButCashIncomeTriggersRecalc() = runBlocking {
        val account = newProduct("白条", 0, 0)
        repo.recordCreditExpenseWithPlan(account, 1000, 0, 10, today + 5, occurredAt = now, title = "计划", now = now)
        repo.confirmCreditOverview(now)
        var b = repo.dashboard.value.budget!!
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(100, b.qBudgetCents)
        val planBefore = b.planCents
        assertEquals(Math.floorDiv(100_000L - 100L, 10L), planBefore)
        assertEquals(false, b.recalcRequired)
        // H 内还款：C 与 Q 同减，capacity 不变 → M3 活公式下每天额度不变
        repo.recordCreditRepayment(account, cashId(), 100, occurredAt = now, now = now)
        b = repo.dashboard.value.budget!!
        assertEquals(0, b.qBudgetCents)
        assertEquals(99_900, b.cashCents)
        assertEquals(false, b.recalcRequired)
        assertEquals(planBefore, b.planCents)
        // 现金收入增加 capacity → M3 活公式立即重算每日额度，不冻结旧值
        val planBeforeIncome = b.planCents
        repo.addManualIncome(5_000, cashId(), occurredAt = now, merchant = "兼职")
        repo.refresh(now)
        b = repo.dashboard.value.budget!!
        assertEquals(104_900, b.cashCents)
        assertFalse(b.recalcRequired)
        assertTrue(b.planCents > planBeforeIncome)
    }

    @Test
    fun cr27_coverageChangeExplicitlyRecalculatesQAndPlan() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val tx = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        repo.createBillFromUnbilled(tx, dueDate = today + 15, now = now)
        repo.confirmCreditOverview(now)
        var b = repo.dashboard.value.budget!!
        assertEquals(500, b.qBudgetCents)
        val plan30 = b.planCents
        assertEquals(Math.floorDiv(100_000L - 500L, 10L), plan30)
        repo.setCoverageDays(7, now)
        b = repo.dashboard.value.budget!!
        assertEquals(0, b.qBudgetCents) // 15 天后到期，7 天窗口不纳入
        assertTrue(b.planCents > plan30)
        assertEquals(Math.floorDiv(100_000L, 10L), b.planCents)
        assertEquals(false, b.recalcRequired)
        // 改回 30 天：Q 与 plan 再次显式重算
        repo.setCoverageDays(30, now)
        b = repo.dashboard.value.budget!!
        assertEquals(500, b.qBudgetCents)
        assertEquals(plan30, b.planCents)
    }

    @Test
    fun refundBeyondPlanWithinTotalDebtCreatesAInsteadOfBeingRejected() = runBlocking {
        // P=300 + 1000/20 分期，先还 100 降期次，再记其它消费 100，最后对计划退 800：
        // 计划剩余有效义务 600，退款 800 = 计划 600 + 待分配信用 100 + 溢缴 100；
        // 此时 A=100 > D=0，但仍有未出账 100 支撑 Δ=0，旧校验会误拒。
        val account = newProduct("白条", 0, 300)
        val planTx = repo.recordCreditExpenseWithPlan(
            account, 1000, 0, 20, today + 5, occurredAt = now, title = "计划", now = now
        )
        repo.recordCreditRepayment(account, cashId(), 100, occurredAt = now, now = now)
        val other = repo.recordCreditExpense(account, 100, occurredAt = now, now = now)
        repo.recordCreditRefund(planTx, 800, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(0, p.debtCents)
        assertEquals(100, p.prepaidCents)
        assertEquals(0, p.obligationCents)
        assertEquals(100, p.unbilledCents)
        assertEquals(100, p.unallocatedCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.qRawCents)
        assertEquals(0, p.qEffCents)
        // 出账后 A 可自动应用到账单，Δ 保持 0
        repo.createBillFromUnbilled(other, dueDate = today + 5, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(100, p.obligationCents)
        assertEquals(0, p.qEffCents) // A=100 抵减 Q_raw=100
        assertEquals(0, p.deltaCents)
        repo.applyUnallocatedNow(account, now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0, p.unallocatedCents)
        assertEquals(0, p.obligationCents)
        assertEquals(0, p.qRawCents)
        assertEquals(0, p.qEffCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.debtCents)
        assertEquals(100, p.prepaidCents)
    }

    @Test
    fun invalidFundingReclassIsRejectedWithoutChangingLedger() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val creditTx = repo.recordCreditExpense(account, 100, occurredAt = now, now = now)
        try {
            repo.reclassifyFunding(creditTx, cashId(), now = now)
            fail("信用交易不能按现金扣款账户重分类")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("现金类交易"))
        }
        val cashTx = repo.addManualExpense(1_000, cashId(), occurredAt = now, merchant = "测试")
        val before = db.transactionDao().getById(cashTx)!!
        val postingBefore = db.transactionDao().postingsFor(cashTx).single()
        try {
            repo.reclassifyFunding(cashTx, account, now = now)
            fail("目标必须是现金账户")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("现金账户"))
        }
        val after = db.transactionDao().getById(cashTx)!!
        assertEquals(before.fundingAccountId, after.fundingAccountId)
        assertEquals(before.fundingStatus, after.fundingStatus)
        assertEquals(postingBefore.accountId, db.transactionDao().postingsFor(cashTx).single().accountId)
        assertEquals(2, db.transactionDao().getAll().size)
    }

    @Test
    fun unknownCreditProductNotificationDoesNotAutoAssignToFirstCreditAccount() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val t = System.currentTimeMillis()
        val out = repo.recordCapturedNotification(
            CapturedNotification(
                packageName = "com.sankuai", notificationKey = "mt-20",
                postTime = t, receivedAt = t,
                title = "美团", text = "美团月付：已支付¥20.00",
                source = CaptureSource.NOTIFICATION
            )
        )
        // M6 自动发现：未知信用产品通知进入“自动发现待确认”（不自动分配到首个信用账户）；
        // 仍兼容旧的 confirmPending 路径（下方继续用 PendingConfirmRequest 选择目标信用账户确认入账）。
        assertEquals("discovery_pending", out.kind)
        assertTrue(db.transactionDao().getAll().isEmpty())
        val pending = repo.dashboard.value.pending.single()
        assertEquals(PendingKind.CREDIT_PRODUCT_DISCOVERY, pending.kind)
        val txId = repo.confirmPending(
            pending.id,
            PendingConfirmRequest(
                amountCents = 2_000,
                classification = PendingClassification.EXPENSE,
                txKind = TxKindHint.CREDIT_EXPENSE,
                creditAccountId = account
            )
        )
        val tx = db.transactionDao().getById(txId)!!
        assertEquals(TxType.EXPENSE_CREDIT.name, tx.type)
        assertEquals(2_000, tx.amountCents)
        val p = credit().products.first { it.accountId == account }
        assertEquals(2_000, p.debtCents)
        assertEquals(2_000, p.unbilledCents)
        assertEquals(0, p.deltaCents)
    }

    @Test
    fun reverseRepaymentAfterRefundStaysBalanced() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val tx = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(tx, dueDate = today + 5, now = now)
        val payId = repo.recordCreditRepayment(account, cashId(), 200, occurredAt = now, now = now)
        repo.recordCreditRefund(tx, 300, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(0, p.debtCents)
        assertEquals(200, p.bills.single().effectiveDueCents)
        assertEquals(200, p.bills.single().bill.paidCents)
        assertEquals(0, p.obligationCents)
        assertEquals(0, p.deltaCents)
        // 退款后有效额仍覆盖已还，撤销还款应合法：账单回到有效 200/未还 200，D 回到 200
        repo.reverseRepayment(payId, "退款后撤销", now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(200, p.debtCents)
        assertEquals(200, p.obligationCents)
        assertEquals(0, p.bills.single().bill.paidCents)
        assertEquals(200, p.qRawCents)
        assertEquals(0, p.unallocatedCents)
        assertEquals(0, p.deltaCents)
        assertTrue(db.creditAllocationDao().getByTx(payId).all { it.status == "REVERSED" })
    }

    @Test
    fun refundAfterPlanFullyPaidBecomesPrepaidWithoutReopeningDebt() = runBlocking {
        val account = newProduct("白条", 0, 0)
        val planTx = repo.recordCreditExpenseWithPlan(
            account, 300, 0, 3, today + 5, occurredAt = now, title = "三期", now = now
        )
        repo.recordCreditRepayment(account, cashId(), 300, occurredAt = now, now = now, includeFuture = true)
        var p = credit().products.first { it.accountId == account }
        assertEquals(0, p.debtCents)
        assertEquals(0, p.obligationCents)
        assertEquals(300, p.plans.single().paidCents)
        assertEquals(0, p.deltaCents)
        // 全额已还后再退 100：不重开债务/计划，按超出债务形成溢缴 P=100
        repo.recordCreditRefund(planTx, 100, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(100, p.prepaidCents)
        assertEquals(0, p.debtCents)
        assertEquals(0, p.obligationCents)
        assertEquals(300, p.plans.single().plan.totalDueCents) // 原计划金额不变
        assertEquals(300, p.plans.single().paidCents)
        assertEquals(0, p.unallocatedCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.qRawCents)
        assertEquals(0, p.qEffCents)
    }
}
