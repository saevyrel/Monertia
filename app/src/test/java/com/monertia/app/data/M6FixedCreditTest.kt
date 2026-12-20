package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.ui.m5.screens.fixedCreditPolicyNotice
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

/**
 * M6：固定支出信用支付的溢缴应用与估算态资金守恒。
 *
 * 口径（A = C − E − R − Q，Q 在 ESTIMATED = 总欠款含未出账，在 COMPLETE = 近期应还）：
 * - 固定预留事件：新增固定支出 → R↑、A↓（本周期可用于日常减少），与支付方式无关。
 * - 信用支付事件：R 释放 released；信用消费完整负记账 actual，其中 prepaid 由溢缴抵扣，
 *   计入未出账/欠款的是 actual − prepaid。
 *   · ESTIMATED：估算欠款（qBudget=debt）增加 actual − prepaid → ΔA = released − (actual − prepaid)；
 *     标准支付（actual=remaining、无溢缴）ΔA=0，不是“额度下降”，也没有重复扣减；
 *     超付（actual>remaining）ΔA=−overage（无溢缴时）；部分不再付 ΔA=remaining−actual。
 *   · COMPLETE：未出账不进 Q → 支付时 ΔA = +released；出账并进入近期还款范围后 Q↑(actual−prepaid)、
 *     ΔA = −(actual−prepaid)。
 * - 溢缴只由信用消费的完整负记账消耗；使用溢缴的固定支付可撤销（恢复溢缴/R），
 *   但若溢缴已被后续信用消费占用，撤销会被信用账目守恒校验拒绝并整体回滚。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6FixedCreditTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now: Long = 0
    private var today: Long = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun start(cashCents: Long) {
        repo.quickStart(cashCents = cashCents, days = 10)
        repo.confirmNoCredit()
        // 取快照之后的时刻，避免与初始快照同毫秒导致余额重建跳过交易。
        now = System.currentTimeMillis() + 1_000L
        today = repo.dashboard.value.cycle!!.startEpochDay
        repo.refresh(now)
    }

    private suspend fun budget(): BudgetSnapshot = repo.dashboard.value.budget!!
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
    private suspend fun product(id: Long): CreditProductState =
        repo.dashboard.value.credit!!.products.first { it.accountId == id }
    private suspend fun fixed(id: Long): FixedCost = repo.dashboard.value.fixedCosts.first { it.id == id }
    private suspend fun credit(): CreditEngineResult = repo.dashboard.value.credit!!

    /** COMPLETE：无负债产品，确认后 qBudget = qEff = 0。 */
    private suspend fun startComplete(cashCents: Long = 1_000L): Long {
        start(cashCents)
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 0, now = now)
        repo.confirmCreditOverview(now)
        return creditId
    }

    /** ESTIMATED：产品已知欠款 debt（无账单/分期）→ 按欠款估算，qBudget = 总欠款。 */
    private suspend fun startEstimated(cashCents: Long = 1_000L, debtCents: Long = 500L): Long {
        start(cashCents)
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, debtCents = debtCents, now = now)
        repo.estimateCreditFromLegacy(now)
        return creditId
    }

    /**
     * COMPLETE + 真实溢缴：先有 500 账单，再还款 500+overpay（超出债务部分成为 EXTRA → 溢缴 P），
     * 账单结清、D=0、P=overpay、Δ=0；再添加 200 元固定支出待付。
     * 返回 creditId；调用后：cash = 100000 − (500+overpay)，qBudget = 0，R = 200。
     */
    private suspend fun seedOverpaidPrepaidWithFixed(overpayCents: Long): Pair<Long, Long> {
        start(100_000L)
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 500, now = now)
        repo.createBill(creditId, dueDate = today + 2, amountCents = 500, now = now)
        repo.confirmCreditOverview(now)
        repo.recordCreditRepayment(creditId, cashId(), 500 + overpayCents, occurredAt = now, now = now)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        return creditId to fixedId
    }

    // ============================================================ ESTIMATED 守恒

    @Test
    fun estimatedFixedCreditNormalPaymentConservesAvailableAndBillingDoesNotDropAgain() = runBlocking {
        // C=1000, D0=500, R 由 0→200（预留事件），Q_budget=debt。
        val creditId = startEstimated(cashCents = 1_000, debtCents = 500)
        var b = budget()
        assertEquals(BudgetStatus.ESTIMATED, b.status)
        assertEquals(1_000L, b.cashCents)
        assertEquals(500L, b.qBudgetCents)
        assertEquals(500L, b.aPlanCents)
        assertEquals(50L, b.planCents)

        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        b = budget()
        // 预留事件：R 0→200，A 500→300；此时还没有支付。
        assertEquals(200L, b.reserveCents)
        assertEquals(500L, b.qBudgetCents)
        assertEquals(300L, b.aPlanCents)
        assertEquals(30L, b.planCents)

        // 支付事件：标准信用支付 200（actual == remaining，无溢缴）。
        val pay = repo.payFixedCostDetailed(fixedId, 200, creditId, viaCredit = true, occurredAt = now, now = now)
        b = budget()
        val p = product(creditId)
        assertEquals(0L, pay.overageCents)
        assertEquals("PAID", pay.status)
        assertEquals(200L, pay.paidCents)
        // 现金不变；预留释放 200；估算欠款 500→700（+200）；两者相抵 A 不变（300），额度/今天还能花不变（30）。
        assertEquals(1_000L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(700L, b.qBudgetCents)
        assertEquals(300L, b.aPlanCents)
        assertEquals(30L, b.planCents)
        assertEquals(30L, b.remainingCents)
        assertEquals(0L, b.spentCents)
        assertEquals(200L, b.consumptionTodayCents)
        assertEquals(700L, p.debtCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(200L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.qEffCents)
        assertEquals(500L, p.deltaCents) // 估算态：无账单覆盖的欠款即 Δ（初始已知欠款 500）
        assertEquals(CreditState.ESTIMATED, credit().state)
        assertEquals(BudgetStatus.ESTIMATED, b.status)
        // 支付的交易是完整信用消费：金额=200、未用溢缴、资金归属 CREDIT_DEFERRED；不再使用历史 DAILY。
        val tx = repo.txDetail(pay.txId)!!.tx
        assertEquals(200L, tx.amountCents)
        assertEquals(0L, tx.prepaidAppliedCents)
        assertEquals(Funding.CREDIT_DEFERRED, tx.allocations.single().funding)
        assertEquals(TxStatus.POSTED, tx.status)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(pay.txId, fixed(fixedId).paidTxId)

        // 出账：未出账→账单，估算欠款总额不变（qBudget 仍=700），A/额度不再变化。
        val billId = repo.createBillFromUnbilled(pay.txId, today + 2, now)
        b = budget()
        val p2 = product(creditId)
        assertEquals(700L, b.qBudgetCents)
        assertEquals(200L, b.qEffCents)
        assertEquals(200L, b.qRawCents)
        assertEquals(300L, b.aPlanCents)
        assertEquals(30L, b.planCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(700L, p2.debtCents)
        assertEquals(0L, p2.unbilledCents)
        assertEquals(200L, p2.obligationCents)
        assertEquals(500L, p2.deltaCents) // 与初始未对账欠款 500 相同：出账只把 U 转 O，不改变 Δ
        assertEquals(500L, b.deltaCents)
        assertEquals(CreditState.ESTIMATED, credit().state)
        assertEquals(1, product(creditId).bills.count { it.bill.id == billId })
    }

    @Test
    fun estimatedFixedCreditPartialContinueKeepsReserveAndAvailable() = runBlocking {
        val creditId = startEstimated(cashCents = 1_000, debtCents = 500)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(300L, budget().aPlanCents)

        val pay = repo.payFixedCostDetailed(
            fixedId, 100, creditId, viaCredit = true, occurredAt = now, continueRemaining = true, now = now
        )
        val b = budget()
        val p = product(creditId)
        // R 释放 100（200→100 保留剩余）；估算欠款 +100；ΔA = 100−100 = 0。
        assertEquals("PARTIAL", pay.status)
        assertEquals(100L, pay.paidCents)
        assertEquals(0L, pay.overageCents)
        assertEquals(1_000L, b.cashCents)
        assertEquals(100L, b.reserveCents)
        assertEquals(600L, b.qBudgetCents)
        assertEquals(300L, b.aPlanCents)
        assertEquals(30L, b.planCents)
        assertEquals(0L, b.spentCents)
        assertEquals(100L, b.consumptionTodayCents)
        assertEquals(600L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(500L, p.deltaCents)
        assertEquals(FixedCostStatus.PARTIAL, fixed(fixedId).status)
        assertEquals(100L, fixed(fixedId).paidCents)
    }

    @Test
    fun estimatedFixedCreditPartialStopReleasesRestAndRaisesAvailable() = runBlocking {
        val creditId = startEstimated(cashCents = 1_000, debtCents = 500)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(300L, budget().aPlanCents)

        val pay = repo.payFixedCostDetailed(
            fixedId, 100, creditId, viaCredit = true, occurredAt = now, continueRemaining = false, now = now
        )
        val b = budget()
        val p = product(creditId)
        // 实付 100；剩余 100 不再支付 → 预留 200 全部释放；估算欠款 +100；ΔA = 200−100 = +100（300→400）。
        assertEquals("PAID", pay.status)
        assertEquals(100L, pay.paidCents)
        assertEquals(1_000L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(600L, b.qBudgetCents)
        assertEquals(400L, b.aPlanCents)
        assertEquals(40L, b.planCents)
        assertEquals(40L, b.remainingCents)
        assertEquals(600L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(500L, p.deltaCents)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(100L, fixed(fixedId).paidCents)
    }

    @Test
    fun estimatedFixedCreditOverpayReducesAvailableByOverage() = runBlocking {
        val creditId = startEstimated(cashCents = 1_000, debtCents = 500)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(300L, budget().aPlanCents)

        val pay = repo.payFixedCostDetailed(fixedId, 300, creditId, viaCredit = true, occurredAt = now, now = now)
        var b = budget()
        var p = product(creditId)
        // 预留释放 200；估算欠款 500→800（+300）；ΔA = 200−300 = −100 = −overage（300→200）。
        assertEquals("PAID", pay.status)
        assertEquals(200L, pay.paidCents)
        assertEquals(100L, pay.overageCents)
        assertEquals(1_000L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(800L, b.qBudgetCents)
        assertEquals(200L, b.aPlanCents)
        assertEquals(20L, b.planCents)
        assertEquals(20L, b.remainingCents)
        assertEquals(300L, b.consumptionTodayCents)
        assertEquals(800L, p.debtCents)
        assertEquals(300L, p.unbilledCents)
        assertEquals(500L, p.deltaCents)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(200L, fixed(fixedId).paidCents)

        // 出账后估算欠款仍=800，A 仍=200（不再二次下降）；qEff 显示 300。
        repo.createBillFromUnbilled(pay.txId, today + 2, now)
        b = budget()
        p = product(creditId)
        assertEquals(800L, b.qBudgetCents)
        assertEquals(300L, b.qEffCents)
        assertEquals(200L, b.aPlanCents)
        assertEquals(20L, b.planCents)
        assertEquals(800L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(300L, p.obligationCents)
        assertEquals(500L, p.deltaCents)
    }

    @Test
    fun estimatedFixedCreditPaymentReversalRestoresReserveAndDebt() = runBlocking {
        val creditId = startEstimated(cashCents = 1_000, debtCents = 500)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        val pay = repo.payFixedCostDetailed(fixedId, 200, creditId, viaCredit = true, occurredAt = now, now = now)
        assertEquals(700L, budget().qBudgetCents)
        assertEquals(30L, budget().planCents)

        val rev = repo.reverseFixedPayment(fixedId, "金额填错", now)
        val b = budget()
        val p = product(creditId)
        assertTrue(rev.viaCredit)
        assertEquals(0L, rev.paidCents)
        assertEquals("PLANNED", rev.status)
        assertEquals(200L, rev.remainingCents)
        // 撤销：固定回待付并恢复预留 200；未出账/欠款回到 500；A 仍 300（=1000−200−500）。
        assertEquals(1_000L, b.cashCents)
        assertEquals(200L, b.reserveCents)
        assertEquals(500L, b.qBudgetCents)
        assertEquals(300L, b.aPlanCents)
        assertEquals(30L, b.planCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(500L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(500L, p.deltaCents)
        assertEquals(FixedCostStatus.PLANNED, fixed(fixedId).status)
        assertEquals(0L, fixed(fixedId).paidCents)
        assertNull(fixed(fixedId).paidTxId)
        assertEquals(TxStatus.REVERSED, repo.txDetail(pay.txId)!!.tx.status)
        assertTrue(repo.txDetail(pay.txId)!!.revisions.any { it.kind == "REVERSE_FIXED_PAYMENT" })
        assertEquals(CreditState.ESTIMATED, credit().state)
        assertEquals(500L, b.deltaCents)
    }

    @Test
    fun estimatedFixedCashPaymentLeavesAvailableUnchanged() = runBlocking {
        startEstimated(cashCents = 1_000, debtCents = 500)
        val cash = cashId()
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(300L, budget().aPlanCents)

        repo.payFixedCostDetailed(fixedId, 200, cash, viaCredit = false, occurredAt = now, now = now)
        val b = budget()
        // 现金支付：C 1000→800，R 200→0，Q/debt 仍 500 → A 仍 300；现金日常已用 0（固定预留分摊不计 DAILY）。
        assertEquals(800L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(500L, b.qBudgetCents)
        assertEquals(300L, b.aPlanCents)
        assertEquals(30L, b.planCents)
        assertEquals(0L, b.spentCents)
        assertEquals(200L, b.consumptionTodayCents)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(Funding.FIXED_RESERVE, repo.txDetail(fixed(fixedId).paidTxId!!)!!.tx.allocations.single().funding)
    }

    // ============================================================ COMPLETE 口径

    @Test
    fun completeFixedCreditNormalPaymentRaisesAvailableThenBillingRestores() = runBlocking {
        // C=1000, R=200, Q=0。
        val creditId = startComplete(cashCents = 1_000)
        var b = budget()
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(1_000L, b.cashCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(1_000L, b.aPlanCents)
        assertEquals(100L, b.planCents)

        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        b = budget()
        assertEquals(200L, b.reserveCents)
        assertEquals(800L, b.aPlanCents)
        assertEquals(80L, b.planCents)

        val pay = repo.payFixedCostDetailed(fixedId, 200, creditId, viaCredit = true, occurredAt = now, now = now)
        b = budget()
        var p = product(creditId)
        // 完整口径：未出账不进 Q；R 释放 200 → A 800→1000；Q 仍 0。
        assertEquals(1_000L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(1_000L, b.aPlanCents)
        assertEquals(100L, b.planCents)
        assertEquals(0L, b.spentCents)
        assertEquals(200L, b.consumptionTodayCents)
        assertEquals(200L, p.debtCents)
        assertEquals(200L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(pay.txId, fixed(fixedId).paidTxId)

        // 出账：Q 0→200，A 1000→800，回到支付前水平（不重复扣减）。
        val billId = repo.createBillFromUnbilled(pay.txId, today + 2, now)
        b = budget()
        p = product(creditId)
        assertEquals(200L, b.qBudgetCents)
        assertEquals(200L, b.qEffCents)
        assertEquals(800L, b.aPlanCents)
        assertEquals(80L, b.planCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(200L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(200L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)
        assertTrue(product(creditId).bills.any { it.bill.id == billId })
    }

    @Test
    fun completeFixedCreditPartialContinueRaisesAvailableByReleased() = runBlocking {
        val creditId = startComplete(cashCents = 1_000)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(800L, budget().aPlanCents)

        val pay = repo.payFixedCostDetailed(
            fixedId, 100, creditId, viaCredit = true, occurredAt = now, continueRemaining = true, now = now
        )
        val b = budget()
        val p = product(creditId)
        // R 释放 100（200→100 保留）；Q 不变 0；A 800→900。
        assertEquals("PARTIAL", pay.status)
        assertEquals(100L, pay.paidCents)
        assertEquals(1_000L, b.cashCents)
        assertEquals(100L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(900L, b.aPlanCents)
        assertEquals(90L, b.planCents)
        assertEquals(100L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(FixedCostStatus.PARTIAL, fixed(fixedId).status)
        assertEquals(100L, fixed(fixedId).paidCents)
    }

    @Test
    fun completeFixedCreditPartialStopReleasesRemainingReserve() = runBlocking {
        val creditId = startComplete(cashCents = 1_000)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(800L, budget().aPlanCents)

        val pay = repo.payFixedCostDetailed(
            fixedId, 100, creditId, viaCredit = true, occurredAt = now, continueRemaining = false, now = now
        )
        val b = budget()
        val p = product(creditId)
        // 实付 100，剩余 100 不再付：R 200 全释放 → A 800→1000；Q 仍 0；欠款/未出账仅 100。
        assertEquals("PAID", pay.status)
        assertEquals(100L, pay.paidCents)
        assertEquals(1_000L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(1_000L, b.aPlanCents)
        assertEquals(100L, b.planCents)
        assertEquals(100L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(100L, fixed(fixedId).paidCents)
    }

    @Test
    fun completeFixedCreditOverpayRaisesAvailableBeforeBillingThenNetReducesAfterBilling() = runBlocking {
        val creditId = startComplete(cashCents = 1_000)
        val fixedId = repo.addFixedCost("房租", 200, today + 3, now = now)
        assertEquals(800L, budget().aPlanCents)

        val pay = repo.payFixedCostDetailed(fixedId, 300, creditId, viaCredit = true, occurredAt = now, now = now)
        var b = budget()
        var p = product(creditId)
        // 支付时：R 释放 200 → A 800→1000；Q 仍 0；未出账 300（全额进未出账）。
        assertEquals("PAID", pay.status)
        assertEquals(200L, pay.paidCents)
        assertEquals(100L, pay.overageCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(1_000L, b.aPlanCents)
        assertEquals(100L, b.planCents)
        assertEquals(300L, b.consumptionTodayCents)
        assertEquals(300L, p.debtCents)
        assertEquals(300L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)

        // 出账：Q 0→300，A 1000→700（较支付前 800 净减少 100 = overage）；未出账 300→0。
        repo.createBillFromUnbilled(pay.txId, today + 2, now)
        b = budget()
        p = product(creditId)
        assertEquals(300L, b.qBudgetCents)
        assertEquals(300L, b.qEffCents)
        assertEquals(700L, b.aPlanCents)
        assertEquals(70L, b.planCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(300L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(300L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)
    }

    // ============================================================ 溢缴应用 / 撤销

    @Test
    fun completeFixedCreditPaymentAppliesPrepaidAndReverseRestores() = runBlocking {
        // 溢缴 P=200（还款 700：500 结清账单 + 200 超额→溢缴），固定支出 200 待付。
        val (creditId, fixedId) = seedOverpaidPrepaidWithFixed(overpayCents = 200)
        var b = budget()
        var p = product(creditId)
        assertEquals(99_300L, b.cashCents) // 100000 − 700
        assertEquals(200L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(99_100L, b.aPlanCents)
        assertEquals(9_910L, b.planCents)
        assertEquals(200L, p.prepaidCents)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)

        val pay = repo.payFixedCostDetailed(fixedId, 200, creditId, viaCredit = true, occurredAt = now, now = now)
        b = budget()
        p = product(creditId)
        val tx = repo.txDetail(pay.txId)!!.tx
        // 溢缴 200 全部抵扣：prepaid 200→0；未出账贡献 = 200−200 = 0；欠款仍 0；现金不变。
        assertEquals(200L, tx.prepaidAppliedCents)
        assertEquals(200L, tx.amountCents)
        assertEquals(TxType.EXPENSE_CREDIT, tx.type)
        assertEquals(Funding.CREDIT_DEFERRED, tx.allocations.single().funding)
        assertEquals(200L, tx.allocations.single().amountCents)
        assertEquals(creditId, tx.fundingAccountId)
        assertEquals(FundingStatus.CONFIRMED, tx.fundingStatus)
        assertEquals(200L, db.transactionDao().getById(pay.txId)!!.prepaidAppliedCents)
        assertEquals("PAID", pay.status)
        assertEquals(0L, pay.overageCents)
        assertEquals(99_300L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(99_300L, b.aPlanCents) // 预留释放 200 且未新增欠款/未出账
        assertEquals(9_930L, b.planCents)
        assertEquals(0L, b.spentCents)
        assertEquals(200L, b.consumptionTodayCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)
        assertTrue(credit().unbilled.none { it.tx.id == pay.txId })
        assertEquals(CreditState.COMPLETE, credit().state)
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(200L, fixed(fixedId).paidCents)
        assertEquals(pay.txId, fixed(fixedId).paidTxId)

        // 撤销：未出账/欠款不变，溢缴 200 恢复，R 200 恢复，A 回到支付前的 99100。
        val rev = repo.reverseFixedPayment(fixedId, "更正支付方式", now)
        b = budget()
        p = product(creditId)
        assertTrue(rev.viaCredit)
        assertEquals(0L, rev.paidCents)
        assertEquals("PLANNED", rev.status)
        assertEquals(200L, rev.remainingCents)
        assertEquals(99_300L, b.cashCents)
        assertEquals(200L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(99_100L, b.aPlanCents)
        assertEquals(9_910L, b.planCents)
        assertEquals(0L, b.spentCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(200L, p.prepaidCents)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)
        assertEquals(FixedCostStatus.PLANNED, fixed(fixedId).status)
        assertEquals(0L, fixed(fixedId).paidCents)
        assertNull(fixed(fixedId).paidTxId)
        assertEquals(TxStatus.REVERSED, repo.txDetail(pay.txId)!!.tx.status)
    }

    @Test
    fun completeFixedCreditPartialPrepaidBillsNetAndReverseAfterVoidRestoresPrepaid() = runBlocking {
        // 溢缴 P=100；固定支出 200，信用支付 200 → 100 溢缴抵扣 + 100 新欠款/未出账。
        val (creditId, fixedId) = seedOverpaidPrepaidWithFixed(overpayCents = 100)
        var b = budget()
        assertEquals(99_400L, b.cashCents) // 100000 − 600
        assertEquals(100L, product(creditId).prepaidCents)
        assertEquals(99_200L, b.aPlanCents) // 99400 − 200

        val pay = repo.payFixedCostDetailed(fixedId, 200, creditId, viaCredit = true, occurredAt = now, now = now)
        b = budget()
        var p = product(creditId)
        val tx = repo.txDetail(pay.txId)!!.tx
        // 溢缴 100 抵扣；未出账贡献 = 200−100 = 100；net = 100−200 = −100 → 欠款 100；Δ=0。
        assertEquals(100L, tx.prepaidAppliedCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(100L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.qEffCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)
        assertEquals(99_400L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents) // 未出账不进 Q
        assertEquals(99_400L, b.aPlanCents) // 完整口径：R 释放 200 → A 增加 200
        assertEquals(9_940L, b.planCents)
        assertEquals(200L, b.consumptionTodayCents)
        assertEquals(0L, b.deltaCents)

        // 出账：只有净未出账 100 进入账单；Q=100，A 99400→99300（=支付前 99200 + 溢缴抵扣 100）。
        val billId = repo.createBillFromUnbilled(pay.txId, today + 2, now)
        b = budget()
        p = product(creditId)
        assertEquals(100L, p.bills.single { it.bill.id == billId }.bill.billAmountCents)
        assertEquals(100L, b.qBudgetCents)
        assertEquals(100L, b.qEffCents)
        assertEquals(99_300L, b.aPlanCents)
        assertEquals(9_930L, b.planCents)
        assertEquals(100L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(100L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)

        // 已出账时撤销被拒且不半改。
        try {
            repo.reverseFixedPayment(fixedId, "已出账尝试撤销", now)
            fail("已出账的固定信用支付不应允许直接撤销")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("账单"))
        }
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(200L, fixed(fixedId).paidCents)
        assertEquals(TxStatus.POSTED, repo.txDetail(pay.txId)!!.tx.status)
        assertEquals(100L, budget().qBudgetCents)
        assertEquals(100L, product(creditId).debtCents)

        // 作废账单 → 交易回未出账；再撤销 → 溢缴 100 恢复、欠款 100 清零、R 200 恢复。
        repo.voidBill(billId, "撤销固定支付前作废账单", now)
        b = budget()
        p = product(creditId)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(99_400L, b.aPlanCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(100L, p.debtCents)
        assertEquals(0L, p.deltaCents)

        val rev = repo.reverseFixedPayment(fixedId, "更正支付方式", now)
        b = budget()
        p = product(creditId)
        assertTrue(rev.viaCredit)
        assertEquals(200L, rev.remainingCents)
        assertEquals(99_400L, b.cashCents)
        assertEquals(200L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(99_200L, b.aPlanCents)
        assertEquals(9_920L, b.planCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(100L, p.prepaidCents)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)
        assertEquals(FixedCostStatus.PLANNED, fixed(fixedId).status)
        assertEquals(0L, fixed(fixedId).paidCents)
        assertNull(fixed(fixedId).paidTxId)
        assertEquals(TxStatus.REVERSED, repo.txDetail(pay.txId)!!.tx.status)
    }

    @Test
    fun fixedCreditReversalRejectedWhenConsumedPrepaidWouldBreakConservation() = runBlocking {
        // 溢缴 P=200；固定信用支付 200 用掉全部溢缴；随后又有一笔 100 信用消费形成欠款/未出账。
        val (creditId, fixedId) = seedOverpaidPrepaidWithFixed(overpayCents = 200)
        val pay = repo.payFixedCostDetailed(fixedId, 200, creditId, viaCredit = true, occurredAt = now, now = now)
        assertEquals(200L, repo.txDetail(pay.txId)!!.tx.prepaidAppliedCents)
        assertEquals(0L, product(creditId).prepaidCents)
        assertEquals(0L, product(creditId).debtCents)

        val otherTx = repo.recordCreditExpense(creditId, 100, occurredAt = now, now = now)
        var b = budget()
        var p = product(creditId)
        assertEquals(0L, repo.txDetail(otherTx)!!.tx.prepaidAppliedCents) // 溢缴已被固定支付用完
        assertEquals(100L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(99_300L, b.aPlanCents) // 完整口径未出账不进 Q
        assertEquals(9_930L, b.planCents)

        // 撤销固定支付会把 200 退回净头寸 → 溢缴 100、欠款清零，但另一笔 100 未出账仍存在 → Δ=−100。
        // 必须在事务内被守恒校验拒绝并整体回滚，不能半改。
        try {
            repo.reverseFixedPayment(fixedId, "尝试撤销", now)
            fail("溢缴已被后续消费占用时撤销会破坏信用账目守恒，必须拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue("error should explain prepaid dependency: ${e.message}", e.message!!.contains("溢缴"))
            assertTrue("error should state rollback: ${e.message}", e.message!!.contains("整体回滚"))
        }
        b = budget()
        p = product(creditId)
        // 整体回滚：固定仍已付、原交易仍 POSTED、信用与预算状态不变。
        assertEquals(FixedCostStatus.PAID, fixed(fixedId).status)
        assertEquals(200L, fixed(fixedId).paidCents)
        assertEquals(pay.txId, fixed(fixedId).paidTxId)
        assertEquals(TxStatus.POSTED, repo.txDetail(pay.txId)!!.tx.status)
        assertEquals(200L, repo.txDetail(pay.txId)!!.tx.prepaidAppliedCents)
        assertEquals(99_300L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(99_300L, b.aPlanCents)
        assertEquals(9_930L, b.planCents)
        assertEquals(0L, p.prepaidCents)
        assertEquals(100L, p.debtCents)
        assertEquals(100L, p.unbilledCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0L, b.deltaCents)
        assertEquals(CreditState.COMPLETE, credit().state)
        assertEquals(1, credit().unbilled.count { it.tx.id == otherTx })
    }

    // ============================================================ 文案（M5Plan 动态政策）

    @Test
    fun fixedCreditPolicyCopyIsTruthfulForEstimatedAndComplete() {
        // 估算态标准支付（无溢缴）：A/今日额度/今天还能花不变，不再写“通常下降”。
        val estNormal = fixedCreditPolicyNotice(200, 200, true, 0, estimated = true)
        assertTrue(estNormal.contains("固定预留释放 ¥2.00 与估算欠款增加 ¥2.00 相抵"))
        assertTrue(estNormal.contains("本周期可用于日常、今日额度与今天还能花不变"))
        assertFalse(estNormal.contains("通常下降"))
        assertTrue(estNormal.contains("不会再次下降"))

        // 估算态超付：超出部分使可用于日常减少 overage。
        val estOverpay = fixedCreditPolicyNotice(300, 200, true, 0, estimated = true)
        assertTrue(estOverpay.contains("本周期可用于日常减少 ¥1.00"))
        assertTrue(estOverpay.contains("实付超出剩余的 ¥1.00"))

        // 估算态部分不再付：释放剩余预留 → 可用于日常增加 remaining−actual。
        val estStop = fixedCreditPolicyNotice(100, 200, false, 0, estimated = true)
        assertTrue(estStop.contains("本周期可用于日常增加 ¥1.00"))
        assertTrue(estStop.contains("剩余 ¥1.00 不再支付，对应预留一并释放"))

        // 估算态溢缴抵扣：欠款不增，释放的预留使可用于日常增加（=溢缴抵扣额）。
        val estPrepaid = fixedCreditPolicyNotice(200, 200, true, 200, estimated = true)
        assertTrue(estPrepaid.contains("全部由溢缴抵扣"))
        assertTrue(estPrepaid.contains("本周期可用于日常增加 ¥2.00"))
        assertTrue(estPrepaid.contains("仅 ¥0.00 计入未出账与欠款"))
        val estPartialPrepaid = fixedCreditPolicyNotice(200, 200, true, 50, estimated = true)
        assertTrue(estPartialPrepaid.contains("仅 ¥1.50 计入未出账与欠款"))
        assertTrue(estPartialPrepaid.contains("本周期可用于日常增加 ¥0.50"))

        // 完整态标准支付：A 增加 released，Q 暂不变；出账后 Q 上升、A 下降同额。
        val completeNormal = fixedCreditPolicyNotice(200, 200, true, 0, estimated = false)
        assertTrue(completeNormal.contains("完整口径下近期应还（Q）暂不变"))
        assertTrue(completeNormal.contains("本周期可用于日常增加 ¥2.00"))
        assertTrue(completeNormal.contains("今日额度与今天还能花随之上升或不变"))
        assertTrue(completeNormal.contains("近期应还（Q）上升 ¥2.00"))
        assertTrue(completeNormal.contains("本周期可用于日常与今天还能花随之下降 ¥2.00"))

        // 完整态超付：支付时 A 升 released，出账后较支付前净减少 overage。
        val completeOverpay = fixedCreditPolicyNotice(300, 200, true, 0, estimated = false)
        assertTrue(completeOverpay.contains("本周期可用于日常增加 ¥2.00"))
        assertTrue(completeOverpay.contains("Q）上升 ¥3.00"))
        assertTrue(completeOverpay.contains("出账后较支付前本周期可用于日常净减少 ¥1.00"))

        // 完整态全部溢缴抵扣：不增加未出账/欠款，出账后不会增加 Q。
        val completePrepaid = fixedCreditPolicyNotice(200, 200, true, 200, estimated = false)
        assertTrue(completePrepaid.contains("全部由信用溢缴抵扣"))
        assertTrue(completePrepaid.contains("不增加欠款与未出账"))
        assertFalse(completePrepaid.contains("Q）上升"))

        // 部分继续待付的尾句。
        val completeContinue = fixedCreditPolicyNotice(100, 200, true, 0, estimated = false)
        assertTrue(completeContinue.contains("剩余 ¥1.00 继续保留待付"))
        // 空输入不生成误导性说明。
        assertEquals("", fixedCreditPolicyNotice(0, 200, true, 0, estimated = true))
    }
}
