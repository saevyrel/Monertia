package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.*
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

/**
 * 0.6.1 信用管理恢复 + 原子「撤销并重记」测试：
 * - reverseAndRebookRepayment 成功路径（旧还款撤销、新还款按原规则自动分配、余额/债务/Q/分配守恒）；
 * - 失败回滚（撤销先写入、重记失败 / 原还款不可撤销 / 新金额非法 / 非还款交易）后账本、分配、审计、仪表盘完全不变；
 * - 恢复入口依赖的仓库操作：applyUnallocatedToFutureNow、voidPlan 手续费链接拒绝等。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6CreditAtomicTest {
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
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        repo.refresh(now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun credit(): CreditEngineResult = repo.dashboard.value.credit!!
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
    private suspend fun newProduct(name: String = "白条"): Long =
        repo.addCreditProduct(name, CreditProductType.BAITIAO, debtCents = 0, prepaidCents = 0, now = now)

    /**
     * 账本、分配、账单、期次、计划、审计与仪表盘关键数字的完整指纹；失败回滚时调用前后必须逐字一致。
     * 注意：审计表也纳入——失败不应留下“已撤销”审计或半截记录。
     */
    private suspend fun stateFingerprint(productId: Long): String = buildString {
        append("tx|")
        db.transactionDao().getAll().sortedBy { it.id }.forEach {
            append("${it.id}:${it.type}:${it.status}:${it.amountCents}:${it.occurredAt}:${it.reversalOfTxId}:${it.refundOfTxId}:${it.note};")
        }
        append("alloc|")
        db.creditAllocationDao().getAll().sortedBy { it.id }.forEach {
            append("${it.id}:${it.txId}:${it.kind}:${it.amountCents}:${it.status}:${it.billId}:${it.periodId}:${it.reversedAt};")
        }
        append("bill|")
        db.creditBillDao().getAll().sortedBy { it.id }.forEach {
            append("${it.id}:${it.billAmountCents}:${it.paidCents}:${it.status}:${it.voidedAt};")
        }
        append("period|")
        db.creditPeriodDao().getAll().sortedBy { it.id }.forEach {
            append("${it.id}:${it.totalDueCents}:${it.paidCents}:${it.status}:${it.includedInBillId};")
        }
        append("plan|")
        db.creditPlanDao().getAll().sortedBy { it.id }.forEach {
            append("${it.id}:${it.status}:${it.totalDueCents}:${it.feeTotalCents}:${it.purchaseTxId};")
        }
        append("audit|")
        db.auditDao().getRecent(1000).sortedBy { it.id }.forEach {
            append("${it.id}:${it.action}:${it.entityType}:${it.entityId}:${it.detail};")
        }
        append("dash|")
        val p = repo.dashboard.value.credit?.products?.firstOrNull { it.accountId == productId }
        append("${p?.debtCents}:${p?.prepaidCents}:${p?.unallocatedCents}:${p?.obligationCents}:${p?.deltaCents}:${p?.qEffCents}|")
        append("budget|${repo.dashboard.value.budget?.cashCents}:${repo.dashboard.value.budget?.qBudgetCents}")
    }

    private suspend fun expectRejectedAndUnchanged(productId: Long, messageContains: String, block: suspend () -> Unit) {
        val before = stateFingerprint(productId)
        try {
            block()
            fail("应被拒绝，但操作成功了")
        } catch (e: Exception) {
            assertTrue("错误信息应包含「$messageContains」，实际：${e.message}", e.message.orEmpty().contains(messageContains))
        }
        assertEquals("失败后状态必须与调用前完全一致", before, stateFingerprint(productId))
    }

    // ------------------------------------------------------------ 原子「撤销并重记」成功路径

    @Test
    fun reverseAndRebookRepayment_chain200To100To250ToOverpay600_conservesLedgerAndObligations() = runBlocking {
        val account = newProduct("白条")
        val expenseId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(expenseId, dueDate = today + 5, now = now)
        repo.confirmCreditOverview(now)
        val cash = cashId()
        assertEquals(100_000L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(500L, repo.dashboard.value.budget!!.qBudgetCents)

        // 先记录一笔 200 的还款：自动分配到账单。
        val pay1 = repo.recordCreditRepayment(account, cash, 200, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(300L, p.debtCents)
        assertEquals(200L, p.bills.single().bill.paidCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(300L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(300L, repo.dashboard.value.budget!!.qBudgetCents)

        // 200 → 100：旧还款撤销、新还款 100 分配到账单。
        val pay2 = repo.reverseAndRebookRepayment(pay1, account, cash, 100, occurredAt = now, now = now)
        assertTrue("重记应生成新交易", pay2 != pay1)
        p = credit().products.first { it.accountId == account }
        assertEquals(400L, p.debtCents)
        assertEquals(100L, p.bills.single().bill.paidCents)
        assertEquals(CreditBillStatus.PARTIAL, p.bills.single().bill.status)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(400L, p.obligationCents)
        assertEquals(400L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(99_900L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(400L, repo.dashboard.value.budget!!.qBudgetCents)
        // 旧交易保留为 POSTED 历史行，由反向交易冲销；活动分配全部 REVERSED；新交易活动分配合计=100。
        val old1 = db.transactionDao().getById(pay1)!!
        assertEquals(TxStatus.POSTED.name, old1.status)
        val reversal1 = db.transactionDao().getAll().single { it.reversalOfTxId == pay1 }
        assertEquals(TxType.REPAYMENT.name, reversal1.type)
        assertEquals(200L, reversal1.amountCents)
        assertTrue(reversal1.note.contains("撤销还款"))
        assertEquals(200L, reversal1.amountCents)
        assertTrue(db.creditAllocationDao().getByTx(pay1).all { it.status == CreditRecordStatus.REVERSED.name })
        assertEquals(100L, db.creditAllocationDao().getByTx(pay2).filter { it.status == CreditRecordStatus.ACTIVE.name }.sumOf { it.amountCents })
        val new2 = db.transactionDao().getById(pay2)!!
        assertEquals(TxStatus.POSTED.name, new2.status)
        assertEquals(100L, new2.amountCents)
        assertTrue(db.auditDao().getRecent(500).any { it.detail.contains("reverse-and-rebook old=$pay1 new=$pay2") })

        // 100 → 250：新还款 250 分配到账单。
        val pay3 = repo.reverseAndRebookRepayment(pay2, account, cash, 250, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(250L, p.debtCents)
        assertEquals(250L, p.bills.single().bill.paidCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(250L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(99_750L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(250L, repo.dashboard.value.budget!!.qBudgetCents)
        assertTrue(db.transactionDao().getAll().any { it.reversalOfTxId == pay2 })
        assertTrue(db.creditAllocationDao().getByTx(pay2).all { it.status == CreditRecordStatus.REVERSED.name })
        assertEquals(250L, db.creditAllocationDao().getByTx(pay3).filter { it.status == CreditRecordStatus.ACTIVE.name }.sumOf { it.amountCents })
        assertTrue(db.auditDao().getRecent(500).any { it.detail.contains("reverse-and-rebook old=$pay2 new=$pay3") })

        // 250 → 600（超出债务 500）：账单 500 还清，超出 100 成为溢缴（EXTRA）。
        val pay4 = repo.reverseAndRebookRepayment(pay3, account, cash, 600, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0L, p.debtCents)
        assertEquals(100L, p.prepaidCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(CreditBillStatus.PAID, p.bills.single().bill.status)
        assertEquals(500L, p.bills.single().bill.paidCents)
        assertEquals(99_400L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(0L, repo.dashboard.value.budget!!.qBudgetCents)
        assertTrue(db.transactionDao().getAll().any { it.reversalOfTxId == pay3 })
        assertTrue(db.creditAllocationDao().getByTx(pay3).all { it.status == CreditRecordStatus.REVERSED.name })
        val newAlloc = db.creditAllocationDao().getByTx(pay4).filter { it.status == CreditRecordStatus.ACTIVE.name }
        assertEquals(600L, newAlloc.sumOf { it.amountCents })
        assertEquals(500L, newAlloc.single { it.kind == RepaymentAllocationKind.BILL.name && it.billId == billId }.amountCents)
        assertEquals(100L, newAlloc.single { it.kind == RepaymentAllocationKind.EXTRA.name }.amountCents)
        // 一笔消费 + 四笔还款（pay1..pay4）+ 三次撤销并重记产生的反向交易 = 8 笔交易，全部 POSTED；原还款均保留历史。
        val allTx = db.transactionDao().getAll()
        assertEquals(8, allTx.size)
        assertTrue(allTx.all { it.status == TxStatus.POSTED.name })
        assertEquals(3, allTx.count { it.reversalOfTxId != null })
        assertEquals(4, allTx.count { it.type == TxType.REPAYMENT.name && it.reversalOfTxId == null })
        // 所有新还款的活动分配合计均等于其金额；历史还款无活动分配。
        for (id in listOf(pay1, pay2, pay3)) {
            assertTrue(db.creditAllocationDao().getByTx(id).none { it.status == CreditRecordStatus.ACTIVE.name })
        }
        assertEquals(600L, db.creditAllocationDao().getByTx(pay4).filter { it.status == CreditRecordStatus.ACTIVE.name }.sumOf { it.amountCents })
        // 每笔重记均留下关联审计。
        assertTrue(db.auditDao().getRecent(500).any { it.detail.contains("reverse-and-rebook old=$pay3 new=$pay4") })
    }

    @Test
    fun reverseAndRebookRepayment_rebook250OverOld200_allocatesToBillAsDefaultRule() = runBlocking {
        // 旧还款 200 在账单 500；重记为 250：仍只自动分配到逾期与近期账单（不产生待分配/溢缴）。
        val account = newProduct("白条")
        val expenseId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expenseId, dueDate = today + 5, now = now)
        repo.confirmCreditOverview(now)
        val cash = cashId()
        val pay1 = repo.recordCreditRepayment(account, cash, 200, occurredAt = now, now = now)

        val pay2 = repo.reverseAndRebookRepayment(pay1, account, cash, 250, occurredAt = now, now = now)
        val p = credit().products.first { it.accountId == account }
        assertEquals(250L, p.debtCents)
        assertEquals(250L, p.bills.single().bill.paidCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(250L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(99_750L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(250L, repo.dashboard.value.budget!!.qBudgetCents)
        val active = db.creditAllocationDao().getByTx(pay2).filter { it.status == CreditRecordStatus.ACTIVE.name }
        assertEquals(250L, active.sumOf { it.amountCents })
        assertEquals(RepaymentAllocationKind.BILL.name, active.single().kind)
        assertNotNull(db.transactionDao().getAll().singleOrNull { it.reversalOfTxId == pay1 })
    }

    @Test
    fun reverseAndRebookRepayment_planPeriodAllocation_restoresPeriodsAndRebooksByDueOrder() = runBlocking {
        // 分期计划 3 期各 100，首期到期日设为 today-25（已逾期），则第 2 期约 today+5 在近期窗口内、第 3 期在窗口外：
        // 旧还款 100 自动分配到逾期的第 1 期；撤销并重记为 150 时，第 1 期恢复未还后按优先级重新分配为
        // 第1期 100（逾期优先）+ 第2期 50（近期窗口），债务/Q/现金/Δ 保持一致。
        val account = newProduct("白条")
        repo.recordCreditExpenseWithPlan(
            account, principalCents = 300, feeCents = 0, totalPeriods = 3,
            firstDueEpochDay = today - 25, occurredAt = now, title = "三期计划", now = now
        )
        repo.confirmCreditOverview(now)
        val cash = cashId()
        val pay1 = repo.recordCreditRepayment(account, cash, 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(200L, p.debtCents)
        assertEquals(100L, p.plans.single().periods.first { it.period.periodIndex == 1 }.paidCents)
        assertEquals(0L, p.plans.single().periods.first { it.period.periodIndex == 2 }.paidCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(100L, p.qEffCents) // 第1期已还清；第2期 100 仍在近期窗口；第3期在窗口外
        assertEquals(0L, p.deltaCents)
        assertEquals(99_900L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(100L, repo.dashboard.value.budget!!.qBudgetCents)

        val pay2 = repo.reverseAndRebookRepayment(pay1, account, cash, 150, occurredAt = now, now = now)
        assertTrue(pay2 != pay1)
        p = credit().products.first { it.accountId == account }
        assertEquals(150L, p.debtCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.prepaidCents)
        val period1 = p.plans.single().periods.first { it.period.periodIndex == 1 }
        val period2 = p.plans.single().periods.first { it.period.periodIndex == 2 }
        val period3 = p.plans.single().periods.first { it.period.periodIndex == 3 }
        assertEquals(100L, period1.paidCents)
        assertEquals(50L, period2.paidCents)
        assertEquals(0L, period3.paidCents)
        assertEquals(50L, p.qEffCents) // 第2期剩余 50；第3期在窗口外
        assertEquals(99_850L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(50L, repo.dashboard.value.budget!!.qBudgetCents)
        // 旧分配行保留且 REVERSED；新还款活动分配 = 第1期 100 + 第2期 50，合计 150。
        val oldRows = db.creditAllocationDao().getByTx(pay1)
        assertEquals(1, oldRows.size)
        assertEquals(CreditRecordStatus.REVERSED.name, oldRows.single().status)
        assertEquals(100L, oldRows.single().amountCents)
        assertEquals(RepaymentAllocationKind.PERIOD.name, oldRows.single().kind)
        val newRows = db.creditAllocationDao().getByTx(pay2).filter { it.status == CreditRecordStatus.ACTIVE.name }
        assertEquals(150L, newRows.sumOf { it.amountCents })
        assertEquals(2, newRows.size)
        assertEquals(100L, newRows.single { it.periodId == period1.period.id }.amountCents)
        assertEquals(50L, newRows.single { it.periodId == period2.period.id }.amountCents)
        assertNotNull(db.transactionDao().getAll().singleOrNull { it.reversalOfTxId == pay1 })
        assertTrue(db.auditDao().getRecent(500).any { it.detail.contains("reverse-and-rebook old=$pay1 new=$pay2") })
    }

    // ------------------------------------------------------------ 失败回滚

    @Test
    fun reverseAndRebookRepayment_rollsBackReversalWhenRebookAccountInvalid() = runBlocking {
        val account = newProduct("白条")
        val expenseId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expenseId, dueDate = today + 5, now = now)
        repo.confirmCreditOverview(now)
        val cash = cashId()
        val payId = repo.recordCreditRepayment(account, cash, 200, occurredAt = now, now = now)
        assertEquals(300L, credit().products.first { it.accountId == account }.debtCents)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)

        // 用信用账户充当“现金账户”：撤销步骤会先成功写入，重记步骤因“扣款账户必须是现金账户”失败；
        // 必须整体回滚，不能留下“原还款已撤销但新还款未记录”的半成品。
        expectRejectedAndUnchanged(account, "现金账户") {
            repo.reverseAndRebookRepayment(payId, account, account, 150, occurredAt = now, now = now)
        }
        // 明确验证撤销写入已回滚：没有反向交易、原活动分配仍 ACTIVE、没有新还款交易。
        assertTrue("反向交易必须被回滚", db.transactionDao().getAll().none { it.reversalOfTxId == payId })
        assertEquals(1, db.creditAllocationDao().getByTx(payId).count { it.status == CreditRecordStatus.ACTIVE.name })
        assertTrue("不得残留新还款分配", db.creditAllocationDao().getAll().all { it.txId == payId })
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.REPAYMENT.name })
        val p = credit().products.first { it.accountId == account }
        assertEquals(300L, p.debtCents)
        assertEquals(200L, p.bills.single().bill.paidCents)
        assertEquals(CreditBillStatus.PARTIAL, p.bills.single().bill.status)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(300L, repo.dashboard.value.budget!!.qBudgetCents)
        // 失败不产生新的“已撤销/重记”审计（事务内审计随回滚消失）。
        assertTrue(db.auditDao().getRecent(500).none { it.detail.contains("reverse-and-rebook") })
        assertTrue(db.auditDao().getRecent(500).none { it.action == "REVERSE" })
    }

    @Test
    fun reverseAndRebookRepayment_rollsBackReversalWhenRebookProductInvalid() = runBlocking {
        val account = newProduct("白条")
        val expenseId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expenseId, dueDate = today + 5, now = now)
        repo.confirmCreditOverview(now)
        val cash = cashId()
        val payId = repo.recordCreditRepayment(account, cash, 200, occurredAt = now, now = now)

        // 用现金账户充当“信用产品”：撤销成功后重记失败（“还款目标必须是信用账户”），整体回滚。
        expectRejectedAndUnchanged(account, "信用账户") {
            repo.reverseAndRebookRepayment(payId, cash, cash, 150, occurredAt = now, now = now)
        }
        assertTrue(db.transactionDao().getAll().none { it.reversalOfTxId == payId })
        assertEquals(1, db.creditAllocationDao().getByTx(payId).count { it.status == CreditRecordStatus.ACTIVE.name })
        assertEquals(200L, credit().products.first { it.accountId == account }.bills.single().bill.paidCents)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)
    }

    @Test
    fun reverseAndRebookRepayment_rejectsInvalidNewAmountAndNonRepaymentWithoutTouchingState() = runBlocking {
        val account = newProduct("白条")
        val expenseId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expenseId, dueDate = today + 5, now = now)
        repo.confirmCreditOverview(now)
        val cash = cashId()
        val payId = repo.recordCreditRepayment(account, cash, 200, occurredAt = now, now = now)

        // 新金额 ≤ 0：在开启事务前即拒绝。
        expectRejectedAndUnchanged(account, "新还款金额必须大于 0") {
            repo.reverseAndRebookRepayment(payId, account, cash, 0, occurredAt = now, now = now)
        }
        expectRejectedAndUnchanged(account, "新还款金额必须大于 0") {
            repo.reverseAndRebookRepayment(payId, account, cash, -100, occurredAt = now, now = now)
        }
        // 原交易不是还款：拒绝且不撤销、不新增。
        expectRejectedAndUnchanged(account, "只有还款交易") {
            repo.reverseAndRebookRepayment(expenseId, account, cash, 100, occurredAt = now, now = now)
        }
        // 原交易不存在：拒绝且不变。
        expectRejectedAndUnchanged(account, "交易不存在") {
            repo.reverseAndRebookRepayment(999_999L, account, cash, 100, occurredAt = now, now = now)
        }
        // 原还款仍完整有效。
        assertTrue(db.creditAllocationDao().getByTx(payId).all { it.status == CreditRecordStatus.ACTIVE.name })
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.REPAYMENT.name })
        assertEquals(300L, credit().products.first { it.accountId == account }.debtCents)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)
    }

    @Test
    fun reverseAndRebookRepayment_rejectedWhenOldRepaymentExtraWasConsumed_rollsBackWholeOperation() = runBlocking {
        val account = newProduct("白条")
        val cash = cashId()
        // 无欠款时还 100 → 全部为溢缴（EXTRA 100）……但需先有可还款目标？无账单时仍可还，形成溢缴。
        val payId = repo.recordCreditRepayment(account, cash, 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(100L, p.prepaidCents)
        assertEquals(0L, p.debtCents)
        // 后续消费 150 用掉溢缴并形成 50 欠款：此时撤销原还款会破坏守恒，按既有规则拒绝。
        repo.recordCreditExpense(account, 150, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0L, p.prepaidCents)
        assertEquals(50L, p.debtCents)

        // 新金额合法（80），但如果先撤销原还款，溢缴校验会拒绝；整笔操作失败且不改任何状态。
        expectRejectedAndUnchanged(account, "溢缴") {
            repo.reverseAndRebookRepayment(payId, account, cash, 80, occurredAt = now, now = now)
        }
        // 旧分配仍 ACTIVE，没有新还款、没有反向交易，债务/现金不变。
        assertTrue(db.creditAllocationDao().getByTx(payId).all { it.status == CreditRecordStatus.ACTIVE.name })
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.REPAYMENT.name })
        assertTrue(db.transactionDao().getAll().none { it.reversalOfTxId == payId })
        p = credit().products.first { it.accountId == account }
        assertEquals(50L, p.debtCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(99_900L, repo.dashboard.value.budget!!.cashCents)
    }

    // ------------------------------------------------------------ 恢复入口依赖的仓库操作

    @Test
    fun applyUnallocatedNowKeepsFutureOnlyBillUntouched_applyFutureMovesIt() = runBlocking {
        val account = newProduct("白条")
        val expenseId = repo.recordCreditExpense(account, 500, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(expenseId, dueDate = today + 40, now = now)
        repo.confirmCreditOverview(now)
        val cash = cashId()
        // 账单在近期窗口（覆盖 30 天）之外：还款 200 只能先记为待分配。
        val payId = repo.recordCreditRepayment(account, cash, 200, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(300L, p.debtCents)
        assertEquals(200L, p.unallocatedCents)
        assertEquals(0L, p.qEffCents)
        assertEquals(0L, p.bills.single().bill.paidCents)
        assertEquals(0L, repo.dashboard.value.budget!!.qBudgetCents)

        // 「应用到近期」：窗口内没有未清义务，保持原状（不能假装应用成功）。
        repo.applyUnallocatedNow(account, now)
        p = credit().products.first { it.accountId == account }
        assertEquals(200L, p.unallocatedCents)
        assertEquals(0L, p.bills.single().bill.paidCents)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)

        // 「提前还到未来」：显式把待分配款分配到未来账单；账单仍在窗口外，Q 仍为 0，Δ=0。
        repo.applyUnallocatedToFutureNow(account, now)
        p = credit().products.first { it.accountId == account }
        assertEquals(0L, p.unallocatedCents)
        assertEquals(200L, p.bills.single().bill.paidCents)
        assertEquals(300L, p.bills.single().outstandingCents)
        assertEquals(300L, p.debtCents)
        assertEquals(300L, p.obligationCents)
        assertEquals(0L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, repo.dashboard.value.budget!!.qBudgetCents)
        assertEquals(99_800L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(1, db.creditAllocationDao().getByTx(payId).count { it.kind == RepaymentAllocationKind.BILL.name && it.billId == billId && it.status == CreditRecordStatus.ACTIVE.name })
        assertEquals(0, db.creditAllocationDao().getByTx(payId).count { it.kind == RepaymentAllocationKind.UNALLOCATED.name && it.status == CreditRecordStatus.ACTIVE.name })
    }

    @Test
    fun voidPlanRejectedWhileFeeLinkActive_planStaysActiveAndFeeCanStillBeAdded() = runBlocking {
        val account = newProduct("白条")
        repo.recordCreditExpenseWithPlan(
            account, principalCents = 1000, feeCents = 0, totalPeriods = 10,
            firstDueEpochDay = today + 5, occurredAt = now, title = "带手续费计划", now = now
        )
        val planId = credit().products.first { it.accountId == account }.plans.single().plan.id
        repo.addPlanFeeTransaction(planId, 100, occurredAt = now, now = now)
        var p = credit().products.first { it.accountId == account }
        assertEquals(1100L, p.debtCents)
        assertEquals(100L, p.plans.single().activeFeeLinksCents)

        // 存在活动手续费链接时作废计划必须被拒绝（M4 界面同样只在无手续费链接时显示作废）。
        expectRejectedAndUnchanged(account, "手续费") {
            repo.voidPlan(planId, "不应作废", now)
        }
        assertEquals(InstallmentPlanStatus.ACTIVE.name, db.creditPlanDao().getById(planId)!!.status)
        assertTrue(db.creditPeriodDao().getByPlan(planId).all { it.status != InstallmentPeriodStatus.VOIDED.name })
        // 计划仍可继续追加手续费。
        repo.addPlanFeeTransaction(planId, 50, occurredAt = now, now = now)
        p = credit().products.first { it.accountId == account }
        assertEquals(1150L, p.debtCents)
        assertEquals(150L, p.plans.single().activeFeeLinksCents)
        assertEquals(1150L, p.plans.single().plan.totalDueCents)
        assertEquals(0L, p.deltaCents)
        assertFalse(p.plans.single().voided)
    }
}
