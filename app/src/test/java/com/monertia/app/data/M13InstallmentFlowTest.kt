package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.ui.m5.screens.*
import com.monertia.app.ui.m5.homeDueRows
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.model.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** All fixtures are local, synthetic and use a fixed clock at the turn of a leap year. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M13InstallmentFlowTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val date = LocalDate.of(2027,12,20)
    private val today = date.toEpochDay()
    private val first = LocalDate.of(2027,12,31).toEpochDay()
    private val now = date.atTime(10,0).atZone(zone).toInstant().toEpochMilli()
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository

    @Before fun create() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.m6SkipOnboarding(now - 60_000)
        repo.setReferenceBudget(460_000, 30, now - 10_000)
        Unit
    }
    @After fun close() = db.close()
    private val credit get() = requireNotNull(repo.dashboard.value.credit)
    private fun product(id: Long) = credit.products.single { it.accountId == id }
    private fun review(id: Long) = InstallmentReviewBasis(product(id), today)
    private suspend fun newProduct(debt: Long = 0, name: String = "月付", prepaid: Long = 0) =
        repo.addCreditProduct(name, debtCents = debt, prepaidCents = prepaid, now = now - 1200)

    @Test fun exactHistoryNumbersAndDatesAndBilledAmounts() = runBlocking {
        val id = newProduct(240_000)
        val other = newProduct(240_000, "另一产品")
        val before = review(id)
        val audit = db.auditDao().getRecent(100)
        val trial = repo.previewLegacyPlanBackfill(id, "电脑",12,6,240_000,first,now = now, reviewed = before)
        assertTrue(trial.blockers.toString(), trial.allowed)
        assertEquals(240_000L, trial.absorbedUnknownCents)
        assertEquals(audit,db.auditDao().getRecent(100))
        assertTrue(db.creditPlanDao().getAll().isEmpty())
        val planId = repo.recordLegacyPlanDetailed(id, "电脑",12,6,240_000,first,now = now, reviewed = before)
        repo.recordLegacyPlanDetailed(other, "电脑",12,6,240_000,first,now = now)
        val dues = installmentDues(credit.products)
        assertEquals(12,dues.size)
        assertEquals(12,dues.map { it.destination }.distinct().size)
        val productRows = dues.filter { it.productId == id }
        assertEquals((7..12).toList(),productRows.map { it.number })
        assertEquals(listOf("2027-12-31","2028-01-31","2028-02-29","2028-03-31","2028-04-30","2028-05-31"),
            productRows.map { it.date.toString() })
        assertTrue(productRows.all { it.planId == planId && it.destination.periodId == it.part.period.id })
        assertEquals(trial.monthlyAfter, m6MonthlyRows(product(id)))
        val partIds = productRows.map { it.part.period.id }
        val bill = repo.createBill(id, first, linkPeriodIds = partIds.take(2), now = now)
        val current = product(id)
        val plan = current.plans.single()
        assertEquals(160_000L, plan.separateBalance())
        assertEquals(240_000L, current.obligationCents)
        assertEquals(0L,current.deltaCents)
        assertNotNull(current.voidBlock(plan))
        assertEquals(listOf(9,10,11,12), installmentDues(listOf(current)).map { it.number })
        assertEquals(400_000L,installmentDues(credit.products).sumOf { it.part.outstandingCents })
        val bill2 = repo.createBill(id,first+31,linkPeriodIds = partIds.drop(2),now = now)
        assertTrue(installmentDues(listOf(product(id))).isEmpty())
        assertNull(product(id).plans.single().lastFeeTarget())
        assertTrue(runCatching { repo.addPlanFeeTransaction(planId, 100, now, now = now, reviewed = review(id)) }.isFailure)
        assertEquals(240_000L,product(id).debtCents)
        repo.voidBill(bill2,"撤销第二张账单",now)
        repo.voidBill(bill,"撤销第一张账单",now)
        assertEquals(240_000L,product(id).plans.single().separateBalance())
        assertEquals(0L,product(id).deltaCents)
    }

    @Test fun targetedPartialPaymentReversalAndStalePeriodEdits() = runBlocking {
        val id = newProduct(240_000)
        val plan = repo.recordLegacyPlanDetailed(id,"电脑",12,6,240_000,first,now = now)
        val before = review(id)
        val row = installmentDues(listOf(product(id)))[2]
        val account = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }
        val cash = credit.totals.cashCents
        val tx = repo.recordCreditRepayment(id,account.id,13_001,occurredAt = now,now = now,
            reviewed = RepaymentReview(product(id),account), autoAllocate = false,
            allocations = listOf(RepaymentAllocationRequest(periodId = row.part.period.id,
                kind = RepaymentAllocationKind.PERIOD,amountCents = 13_001)))
        val dues = installmentDues(listOf(product(id)))
        assertEquals(26_999L, dues.single { it.number == 9 }.part.outstandingCents)
        assertEquals(40_000L,dues.first().part.outstandingCents)
        assertEquals(226_999L,product(id).plans.single().separateBalance())
        assertEquals(cash - 13_001,credit.totals.cashCents)
        assertTrue(runCatching { repo.updatePlanPeriodAmounts(plan,List(6){40_000},"旧预览",now,before) }.isFailure)
        assertTrue(runCatching { repo.voidPlan(plan,"不允许",now,review(id)) }.isFailure)
        repo.reverseRepayment(tx,"撤销指定期次还款",now)
        assertEquals(cash,credit.totals.cashCents)
        assertEquals(240_000L,product(id).plans.single().separateBalance())
        val fresh = review(id)
        repo.updatePlanPeriodAmounts(plan,listOf(42_000,38_000,40_000,40_000,40_000,40_000),"按账单",now,fresh)
        assertEquals(42_000L,installmentDues(listOf(product(id))).first().part.outstandingCents)
        assertEquals(0L,product(id).deltaCents)
        assertTrue(runCatching { repo.updatePlanPeriodAmounts(plan,List(6){40_000},"旧预览",now,fresh) }.isFailure)
    }

    @Test fun purchaseAndFeeAndVoidAreBoundToReviewedAmounts() = runBlocking {
        val id = newProduct(prepaid = 1_000)
        val before = review(id)
        val cash = credit.totals.cashCents
        val schedule = purchaseSchedule("相机",10_000,101,"3",first,before.product.prepaidCents)
        assertEquals(listOf(3033L,3033L,3035L),schedule.splitCents)
        val tx = repo.recordCreditExpenseWithPlan(id,10_000,101,3,first,now,"相机",now = now, reviewed = before)
        val plan = product(id).plans.single()
        assertEquals(tx,plan.plan.purchaseTxId)
        assertEquals(schedule.splitCents,plan.periods.map { it.outstandingCents })
        assertEquals(9_101L,product(id).debtCents)
        assertEquals(cash,credit.totals.cashCents)
        val late = review(id)
        repo.createBill(id,first,linkPeriodIds = listOf(plan.periods.last().period.id),now = now)
        assertTrue(runCatching { repo.addPlanFeeTransaction(plan.plan.id,1200,now,now = now,reviewed = late) }.isFailure)
        val valid = review(id)
        assertEquals(2, valid.product.plans.single().lastFeeTarget()?.period?.periodIndex)
        repo.addPlanFeeTransaction(plan.plan.id,1200,now,now = now,reviewed = valid)
        assertEquals(listOf(3033L,4233L), installmentDues(listOf(product(id))).map { it.part.outstandingCents })
        assertEquals(10_301L,product(id).debtCents)
        assertEquals(0L,product(id).deltaCents)
        assertTrue(runCatching { repo.addPlanFeeTransaction(plan.plan.id,1200,now,now = now,reviewed = valid) }.isFailure)
        val other = newProduct(name = "另一产品")
        repo.recordCreditExpenseWithPlan(other,10_000,0,2,first,now,now = now,reviewed = review(other))
        repo.voidPlan(product(other).plans.first().plan.id,"保留消费",now,review(other))
        assertEquals(10_000L,product(other).unbilledCents)
        assertEquals(10_000L,product(other).debtCents)
        assertTrue(installmentDues(listOf(product(other))).isEmpty())
        assertEquals(cash,credit.totals.cashCents)
    }

    @Test fun fullyCoveredAndTinyRemainderAndWrongDay() = runBlocking {
        val id = newProduct(prepaid = 1_000)
        val before = review(id)
        assertFalse(purchaseSchedule("",1001,0,"3",first,1000).valid)
        assertFalse(purchaseSchedule("",SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS,1,"3",first,1000).valid)
        assertFalse(m6ValidateBackfill("A","3","3","0.02",first,null,null).valid)
        val error = m6ValidateBackfill("A","12","6","60",first,List(6) { "0" },null).error.orEmpty()
        assertTrue(error.contains("第 7 期") && error.contains("剩余第 1 期"))
        assertTrue(runCatching { repo.recordCreditExpenseWithPlan(id,1_001,0,3,first,now,now = now,reviewed = before) }.isFailure)
        assertTrue(runCatching { repo.recordCreditExpenseWithPlan(id,999,0,3,first,now,now = now,
            reviewed = before.copy(day = today - 1)) }.isFailure)
        assertTrue(purchaseSchedule("",999,0,"3",first,1000).splitCents.isEmpty())
        repo.recordCreditExpenseWithPlan(id,999,0,3,first,now,now = now,reviewed = before)
        assertEquals(1L,product(id).prepaidCents)
        assertTrue(product(id).plans.isEmpty())
    }

    @Test fun purchaseAndRepaymentCannotDisappearBehindAccountBaseline() = runBlocking {
        val id = newProduct(20000)
        val reviewed = review(id)
        val baseline = db.snapshotDao().getAll().single { it.accountId == id }.asOf
        val account = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }
        val count = db.transactionDao().getAll().size
        assertTrue(runCatching {
            repo.recordCreditExpenseWithPlan(id,300,0,3,first,baseline,now = now, reviewed = reviewed)
        }.isFailure)
        assertTrue(runCatching {
            repo.recordCreditRepayment(id,account.id,300,occurredAt = baseline,now = now,
                reviewed = RepaymentReview(product(id),account))
        }.isFailure)
        assertEquals(count,db.transactionDao().getAll().size)
        assertEquals(reviewed.product,repo.creditEngineAt(now).products.single())
    }

    @Test fun reviewedConfirmationIsAtomicEvenIfTwoRequestsRace() = runBlocking {
        val id = newProduct(60_000)
        val old = review(id)
        val results = List(2) { async {
            runCatching { repo.recordLegacyPlanDetailed(id,"相同草稿",6,3,20_000,first,now = now,reviewed = old) }
        } }.awaitAll()
        assertEquals(1,results.count { it.isSuccess })
        assertEquals(1,db.creditPlanDao().getAll().size)
        assertEquals(40_000L,product(id).deltaCents)
        assertEquals(60_000L,product(id).debtCents)
        assertFalse(repo.previewLegacyPlanBackfill(id,"相同草稿",6,3,20_000,first,now = now,reviewed = old).allowed)
    }

    @Test fun historyAndReplacementUseTheActualTransactionButPreviewsRollBack() = runBlocking {
        val id = newProduct(12_000)
        val old = review(id)
        val earlier = today - 15
        val trial = repo.previewLegacyPlanBackfill(id,"历史",3,3,12_000,earlier,now = now,
            reviewed = old, simpleHistory = true)
        assertTrue(trial.allowed)
        assertTrue(db.creditPlanDao().getAll().isEmpty())
        val plan = repo.recordLegacyPlan(id,12_000,3,earlier,"历史",now,old)
        assertTrue(product(id).plans.single().needsReview)
        assertEquals(0L,product(id).overdueCents)
        assertEquals(trial.monthlyAfter,m6MonthlyRows(product(id)))
        val change = review(id)
        val amounts = listOf(4002L,4000L,3998L)
        val audit = db.auditDao().getRecent(100)
        val correction = repo.previewLegacyPlanBackfill(id,"核对",12,3,12_000,first,amounts,now,
            reviewed = change, correctingPlanId = plan)
        assertTrue(correction.blockers.toString(),correction.allowed)
        assertEquals(audit,db.auditDao().getRecent(100))
        assertEquals(listOf(plan),db.creditPlanDao().getAll().map { it.id })
        assertEquals(change.product,repo.creditEngineAt(now).products.single())
        val replacement = repo.correctLegacyPlan(plan,"核对",12,3,12_000,first,amounts,"核对",now,change)
        assertEquals(correction.monthlyAfter,m6MonthlyRows(product(id)))
        assertEquals(correction.deltaAfterCents,product(id).deltaCents)
        assertEquals(replacement,product(id).plans.single { !it.voided }.plan.id)
        assertEquals(listOf(10,11,12),installmentDues(listOf(product(id))).map { it.number })
        assertTrue(runCatching { repo.correctLegacyPlan(plan,"核对",12,3,12_000,first,amounts,"旧预览",now,change) }.isFailure)
    }

    @Test fun absorbOpeningWithoutInflatingDebtAndRejectWrappedAmounts() = runBlocking {
        val id = newProduct(18_000)
        repo.setMonthlyCreditRule(id,CreditRepaymentRule.NATURAL_MONTH,null,10,18_000,first,now)
        val old = review(id)
        val trial = repo.previewLegacyPlanBackfill(id,"商品",3,3,12_000,first,now = now,reviewed = old)
        assertTrue(trial.allowed)
        assertEquals(12_000L,trial.absorbedOpeningCents)
        assertEquals(6_000L,trial.openingAfterCents)
        assertEquals(18_000L,repo.m6OpeningOutstanding(id))
        val over = listOf(Long.MAX_VALUE, Long.MAX_VALUE, 12_002L)
        assertTrue(runCatching { repo.recordLegacyPlanDetailed(id,"异常",3,3,12_000,first,over,now,old) }.isFailure)
        assertEquals(18_000L,repo.m6OpeningOutstanding(id))
        val plan = repo.recordLegacyPlanDetailed(id,"商品",3,3,12_000,first,now = now,reviewed = old)
        assertEquals(trial.openingAfterCents,repo.m6OpeningOutstanding(id))
        assertEquals(18_000L,product(id).obligationCents)
        assertEquals(0L,product(id).deltaCents)
        assertTrue(runCatching { repo.updatePlanPeriodAmounts(plan,over,"异常",now,review(id)) }.isFailure)
        assertEquals(listOf(4000L,4000L,4000L),product(id).periods.map { it.outstandingCents })
    }

    @Test fun homeDistinguishesRealSpendingAndBudgetAndDatedBills() = runBlocking {
        val cash = repo.dashboard.value.defaultAccountId!!
        repo.addManualExpense(3800,cash,now - 4400,"地铁")
        val cost = repo.addFixedCost("水电",18000,null,now = now - 3900)
        repo.payFixedCostDetailed(cost,10000,cash,false,now - 3700,true,now = now - 3600)
        repo.addManualExpense(2800,cash,now - 3500,"咖啡")
        val id = newProduct(240_000)
        repo.recordLegacyPlanDetailed(id,"电脑",12,6,240_000,first,now = now)
        val bill = repo.createBill(id,today+4,linkPeriodIds = listOf(product(id).periods.first().period.id),now = now)
        val rows = homeDueRows(credit,today,first+31)
        assertEquals(16600L,repo.dashboard.value.todayNetExpenseCents)
        assertEquals(6600L,repo.dashboard.value.budget!!.m6TodaySpentCents)
        assertEquals(2,rows.size)
        assertTrue(rows.first().subtitle.contains("账单 #$bill"))
        assertTrue(rows.last().subtitle.contains("第 8 期"))
        assertEquals(listOf(today+4,first+31),rows.map { it.dueEpochDay })
        assertEquals(1,homeDueRows(credit,today,first+30).size)
        assertTrue(homeDueRows(credit,today,today+3).isEmpty())
    }

    @Test fun correctionPreviewChecksCashAndRollsBackTheEntireCommit() = runBlocking {
        val id = newProduct()
        val due = today + 16 // next calendar month, inside the 30-day window
        val tx = repo.recordCreditExpenseWithPlan(id,6_000,0,3,due,now,"相机",now = now)
        val plan = product(id).plans.single().plan.id
        val action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE
        val basis = review(id)
        val trial = repo.previewCreditCorrection(action,planId = plan,now = now)
        assertTrue(trial.allowed)
        assertEquals(0L,trial.monthBeforeCents)
        assertEquals(2000L,trial.currentDueBeforeCents)
        assertEquals(0L,trial.debtAfterCents)
        assertEquals(6000L,product(id).debtCents)
        val events = db.auditDao().getRecent(100)
        val bad = runCatching { repo.applyCreditCorrection(action,planId = plan,now = now,
            reviewed = trial.copy(debtAfterCents = 100), basis = basis) }
        assertTrue(bad.exceptionOrNull()?.message.orEmpty().contains("重新预览"))
        assertEquals(events,db.auditDao().getRecent(100))
        assertEquals(tx,db.creditPlanDao().getById(plan)?.purchaseTxId)
        assertEquals(TxStatus.POSTED.name,db.transactionDao().getById(tx)?.status)
        assertEquals(basis.product,repo.creditEngineAt(now).products.single())
        val applied = repo.applyCreditCorrection(action,planId = plan,now = now,reviewed = trial, basis = basis)
        assertEquals(trial,applied.after)
        assertEquals(0L,product(id).debtCents)
        assertEquals(TxStatus.REVERSED.name,db.transactionDao().getById(tx)?.status)
    }

    @Test fun appliedCorrectionsRejectChangedCashAndExplainOriginalPeriodNumbers() = runBlocking {
        val id = newProduct(240_000)
        val plan = repo.recordLegacyPlanDetailed(id,"电脑",12,6,240_000,first,now = now)
        val action = CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE
        val trial = repo.previewCreditCorrection(action,planId = plan,now = now)
        val before = review(id)
        repo.addManualExpense(2800,repo.dashboard.value.defaultAccountId!!,now - 1,"咖啡")
        repo.refresh(now)
        val changed = runCatching { repo.applyCreditCorrection(action,planId = plan,now = now,
            reviewed = trial,basis = before) }
        assertTrue(changed.isFailure)
        assertFalse(product(id).plans.single().voided)
        repo.createBill(id,first,linkPeriodIds = listOf(product(id).periods.first().period.id),now = now)
        val blocked = repo.previewCreditCorrection(action,planId = plan,now = now)
        assertFalse(blocked.allowed)
        assertTrue(blocked.relatedRefs.any { it.kind == "BILL_INCLUSION" && it.label.contains("第 7 期") })
    }

    @Test fun monthlyRulesKeepPartialOpeningAndLetUsersClearOnlyUntouchedBills() = runBlocking {
        val id = newProduct(80_000)
        val draft = review(id)
        val daily = CreditRepaymentRule.NATURAL_MONTH
        val cycle = CreditRepaymentRule.STATEMENT_CYCLE
        assertEquals(80_000L, openingDue(product(id)).ceiling)
        val bill = repo.setMonthlyCreditRule(id,daily,null,31,64_000,first,now,draft)!!
        val edited = review(id)
        assertTrue(runCatching { repo.setMonthlyCreditRule(id,daily,null,28,null,null,now,draft) }.isFailure)
        assertEquals(64_000L,openingDue(product(id)).defaultCents)
        val acc = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }
        val tx = repo.recordCreditRepayment(id,acc.id,16_000,occurredAt = now,now = now)
        val partial = openingDue(product(id))
        assertTrue(partial.locked)
        assertEquals(0L,partial.ceiling)
        assertEquals(48_000L,partial.bill!!.outstandingCents)
        assertTrue(runCatching { repo.setMonthlyCreditRule(id,cycle,31,24,48_000,first,now,edited) }.isFailure)
        assertTrue(runCatching { repo.correctCreditBill(bill,first+1,48_000,now = now,reviewed = product(id)) }.isFailure)
        val updated = review(id)
        repo.setMonthlyCreditRule(id,cycle,31,24,null,null,now,updated)
        assertEquals(48_000L,openingDue(product(id)).bill!!.outstandingCents)
        assertEquals(64_000L,product(id).debtCents)
        assertEquals(16_000L,product(id).deltaCents)
        assertEquals(31,product(id).profile!!.statementDay)
        repo.reverseRepayment(tx,"重新核对",now)
        assertFalse(openingDue(product(id)).locked)
        repo.setMonthlyCreditRule(id,cycle,31,24,null,null,now,review(id))
        assertNull(openingDue(product(id)).bill)
        assertEquals(80_000L,product(id).deltaCents)
        assertEquals(80_000L,product(id).debtCents)
    }

    @Test fun accountIdentityAndCalendarBoundariesInvalidateOldEdits() = runBlocking {
        val id = newProduct(42_000)
        newProduct(0,"第二张卡")
        val basis = review(id)
        val type = CreditProductType.MEITUAN
        assertTrue(runCatching { repo.updateCreditProductBasics(id," 第二张卡 ",type,now,basis) }.isFailure)
        assertTrue(runCatching { repo.updateCreditProductBasics(id,"次日",type,now+86_400_000,basis) }.isFailure)
        repo.updateCreditProductBasics(id," 美团 ",type,now,basis)
        assertEquals("美团",product(id).name)
        assertEquals(type,product(id).profile!!.productType)
        assertTrue(runCatching { repo.updateCreditProductBasics(id,"旧名称",type,now,basis) }.isFailure)
        assertEquals(42_000L,product(id).debtCents)
        val next = review(id)
        val rule = CreditRepaymentRule.STATEMENT_CYCLE
        assertTrue(runCatching { repo.setMonthlyCreditRule(id,rule,31,24,42_001,first,now,next) }.isFailure)
        repo.setMonthlyCreditRule(id,rule,31,24,42_000,first,now,next)
        assertEquals(0L,product(id).deltaCents)
        assertEquals("美团",product(id).name)
    }

    @Test fun correctedBillMustCoverEveryLinkedItemAndPeriodAndUseLatestReview() = runBlocking {
        val id = newProduct(80_000)
        repo.recordLegacyPlanDetailed(id,"电脑",2,2,60_000,first,now = now)
        val part = installmentDues(listOf(product(id))).first().part.period.id
        val tx = repo.recordCreditExpense(id,12_000,now,"书店",now = now)
        val bill = repo.createBill(id,first,linkTxIds = listOf(tx),linkPeriodIds = listOf(part),now = now)
        val before = product(id)
        val details = before.bills.single()
        assertEquals(42_000L,before.billDetailCents(details))
        assertEquals(12_000L,details.linkedItems.single().amountCents)
        suspend fun change(amount: Long,rows: Long) = repo.correctCreditBill(bill,first+31,amount,
            now = now,reviewed = before,reviewedItemsCents = rows)
        assertTrue(runCatching { change(41_999,42_000) }.isFailure)
        assertTrue(runCatching { change(42_001,12_000) }.isFailure)
        assertTrue(runCatching { change(62_001,42_000) }.isFailure)
        assertEquals(before,product(id))
        change(62_000,42_000)
        assertTrue(runCatching { change(58_000,42_000) }.isFailure)
        assertEquals(0L,product(id).deltaCents)
        assertEquals(92_000L,product(id).debtCents)
        assertEquals(first+31,product(id).bills.single().bill.dueDate)
    }

    @Test fun billActionsKeepTheSelectedBillAndDoNotFollowMovedPeriods() = runBlocking {
        val id = newProduct(80_000)
        repo.recordLegacyPlanDetailed(id,"电脑",2,2,80_000,first,now = now)
        val part = installmentDues(listOf(product(id))).first().part.period.id
        val tx = repo.recordCreditExpense(id,14_000,now,"书店",now = now)
        val one = repo.createBill(id,first,linkTxIds = listOf(tx),linkPeriodIds = listOf(part),now = now)
        val basis = review(id)
        val bill = product(id).bills.single()
        val item = bill.linkedItems.single()
        assertEquals("书店",bill.linkedTransactions.getValue(tx).merchant)
        repo.removePeriodFromBill(part,"重新归属",now,basis)
        val two = repo.createBill(id,first+31,linkPeriodIds = listOf(part),now = now)
        val current = review(id)
        assertTrue(runCatching { repo.removePeriodFromBill(part,"旧页面",now,basis) }.isFailure)
        assertTrue(runCatching { repo.unlinkBillItem(item.id,"旧页面",now,basis) }.isFailure)
        assertTrue(runCatching { repo.voidBill(one,"旧页面",now,basis) }.isFailure)
        assertEquals(current,review(id))
        assertEquals(two,product(id).periods.first { it.period.id == part }.period.includedInBillId)
        repo.unlinkBillItem(item.id,"退回未出账",now,current)
        assertEquals(14_000L,product(id).unbilledCents)
        repo.voidBill(two,"解除关联",now,review(id))
        assertEquals(80_000L,product(id).obligationPeriodsCents)
        assertEquals(94_000L,product(id).debtCents)
        assertEquals(0L,product(id).deltaCents)
    }

    @Test fun reassignedRefundBelongsToTheTargetWithoutChargingTheSourcePlanTwice() = runBlocking {
        val id = newProduct(prepaid = 30_000)
        val source = repo.recordCreditExpenseWithPlan(id,100_000,0,20,first,now,"原分期",now = now)
        repo.recordCreditExpenseWithPlan(id,20_000,0,2,first,now,"接收方",now = now)
        val tx = repo.recordCreditExpense(id,15_000,now,"图书",now = now)
        val bill = repo.createBill(id,first,linkTxIds = listOf(tx),now = now)
        val cash = credit.totals.cashCents
        repo.recordCreditRefund(source,80_000,occurredAt = now,now = now)
        fun spare() = product(id).refundAdjustments.single { it.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND }
        fun receiver() = product(id).plans.single { it.plan.title == "接收方" }
        fun original() = product(id).plans.single { it.plan.title == "原分期" }
        val pending = spare()
        assertEquals(10_000L,pending.amountCents)
        val reviewed = review(id)
        val period = receiver().periods.first()
        val debt = product(id).debtCents
        repo.reallocateRefundCredit(pending.id,targetPeriodId = period.period.id,amountCents = 6_100,now = now,reviewed = reviewed)
        assertEquals(3_900L,spare().amountCents)
        assertEquals(3_900L,receiver().periods.first().outstandingCents)
        assertEquals(13_900L,receiver().effectiveTotalDueCents)
        assertEquals(70_000L,original().activeRefundAdjustmentsCents)
        assertTrue(runCatching { repo.reallocateRefundCredit(spare().id,bill,now = now,reviewed = reviewed) }.isFailure)
        assertTrue(runCatching { repo.reallocateRefundCredit(pending.id,bill,now = now,reviewed = review(id)) }.isFailure)
        repo.reallocateRefundCredit(spare().id,bill,now = now,reviewed = review(id))
        assertEquals(11_100L,product(id).bills.single().outstandingCents)
        assertEquals(0L,product(id).unallocatedCents)
        assertEquals(70_000L,original().activeRefundAdjustmentsCents)
        assertEquals(0L,product(id).deltaCents)
        assertEquals(debt,product(id).debtCents)
        assertEquals(cash,credit.totals.cashCents)
    }

    @Test fun automaticDistributionUsesReviewedTargetsAndRespectsTheWindow() = runBlocking {
        val id = newProduct(96_000)
        repo.recordLegacyPlanDetailed(id,"电脑",3,3,96_000,first,now = now)
        val account = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }
        val transaction = repo.recordCreditRepayment(id,account.id,45_000,occurredAt = now,now = now,
            autoAllocate = false,allocations = listOf(RepaymentAllocationRequest(
                kind = RepaymentAllocationKind.UNALLOCATED,amountCents = 45_000)))
        val cash = credit.totals.cashCents
        val basis = review(id)
        val near = product(id).distributionPreview(false)
        val future = product(id).distributionPreview(true)
        assertEquals(listOf(32_000L),near.map { it.second })
        assertEquals(listOf(32_000L,13_000L),future.map { it.second })
        repo.applyUnallocatedNow(id,now,basis)
        assertEquals(13_000L,product(id).unallocatedCents)
        assertTrue(runCatching { repo.applyUnallocatedToFutureNow(id,now,basis) }.isFailure)
        repo.applyUnallocatedToFutureNow(id,now,review(id))
        val applied = product(id).activeAllocations.filter { it.txId == transaction }
        future.forEach { (target,cents) ->
            assertEquals(cents,applied.filter { it.periodId == target.periodId }.sumOf { it.amountCents })
        }
        assertEquals(0L,product(id).unallocatedCents)
        assertEquals(0L,product(id).deltaCents)
        assertEquals(cash,credit.totals.cashCents)
        repo.reverseRepayment(transaction,"撤销",now)
        assertEquals(cash+45_000L,credit.totals.cashCents)
        assertEquals(96_000L,product(id).obligationCents)
    }

    @Test fun aggregateCannotBeAbsorbedAgainOnceBilled() = runBlocking {
        val id = newProduct(20_000)
        val rows = listOf(ScheduleImportRow("2028-01",10_000),ScheduleImportRow("2028-02",10_000))
        repo.importCreditSchedule(id,20_000,rows,"月度排期",22,now = now)
        val part = product(id).periods.last().period
        val billId = repo.createBill(id,part.dueDate,linkPeriodIds = listOf(part.id),now = now)
        val old = review(id)
        assertEquals(10_000L,repo.m6AggregateOutstanding(id))
        val bad = repo.previewLegacyPlanBackfill(id,"超出",1,1,10_001,first,now = now,reviewed = old)
        assertFalse(bad.allowed)
        val trial = repo.previewLegacyPlanBackfill(id,"商品",1,1,10_000,first,now = now,reviewed = old)
        assertTrue(trial.blockers.toString(),trial.allowed)
        assertEquals(10_000L,trial.absorbedAggregateCents)
        assertEquals(10_000L,repo.m6AggregateOutstanding(id))
        repo.recordLegacyPlanDetailed(id,"商品",1,1,10_000,first,now = now,reviewed = old)
        assertEquals(0L,repo.m6AggregateOutstanding(id))
        assertEquals(10_000L,product(id).bills.single().outstandingCents)
        assertEquals(part.copy(includedInBillId = billId),product(id).periods.single { it.period.id == part.id }.period)
        assertEquals(20_000L,product(id).obligationCents)
        assertEquals(0L,product(id).deltaCents)
        assertEquals(trial.monthlyAfter,m6MonthlyRows(product(id)))
    }
}
