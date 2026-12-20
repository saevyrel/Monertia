package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.*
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

/** M4 功能闭环：固定支付撤销/更正、信用支付固定关系、先结束后开启周期承接、信用退款撤销。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M4FlowsTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now: Long = 0
    private var today: Long = 0

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 100_000, days = 10)
        repo.confirmNoCredit()
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        repo.refresh(now)
    }

    @After
    fun tearDown() { db.close() }

    private fun budget(): BudgetSnapshot = repo.dashboard.value.budget!!
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id

    @Test
    fun fixedCashPaymentCanBeReversedThenRepaidAtCorrectAmount() = runBlocking {
        val cash = cashId()
        val fixedId = repo.addFixedCost("房租", 20_000, today + 3, now = now)
        repo.refresh(now)
        assertEquals(20_000L, budget().reserveCents)

        val pay1 = repo.payFixedCostDetailed(fixedId, 8_000, cash, viaCredit = false, occurredAt = now, now = now)
        var b = budget()
        assertEquals(92_000L, b.cashCents)
        assertEquals(12_000L, b.reserveCents) // 20000-8000
        assertEquals(0L, b.spentCents) // 预留支付不算今日日常消费
        assertEquals(8_000L, b.planCents) // C=92000、R=12000 → 用于日常 80000 → 8000/天
        var f = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(8_000L, f.paidCents)
        assertEquals(FixedCostStatus.PARTIAL, f.status)

        val rev = repo.reverseFixedPayment(fixedId, "金额填错", now)
        assertFalse(rev.viaCredit)
        assertEquals(0L, rev.paidCents)
        assertEquals(FixedCostStatus.PLANNED.name, rev.status)
        assertEquals(20_000L, rev.remainingCents)
        b = budget()
        assertEquals(100_000L, b.cashCents) // 撤销后现金恢复
        assertEquals(20_000L, b.reserveCents) // 预留恢复
        assertEquals(0L, b.spentCents)
        f = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.PLANNED, f.status)
        assertEquals(0L, f.paidCents)
        val oldTx = repo.txDetail(pay1.txId)!!
        assertEquals(TxStatus.REVERSED, oldTx.tx.status)
        assertTrue(oldTx.revisions.any { it.kind == "REVERSE_FIXED_PAYMENT" })
        // 撤销后可重新按正确金额支付（支付更正）
        val pay2 = repo.payFixedCostDetailed(fixedId, 20_000, cash, viaCredit = false, occurredAt = now, now = now)
        assertTrue(pay2.txId != pay1.txId)
        b = budget()
        assertEquals(80_000L, b.cashCents)
        assertEquals(0L, b.reserveCents)
        f = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.PAID, f.status)
        assertEquals(20_000L, f.paidCents)
        assertEquals(8_000L, b.planCents) // 100000-20000 已付清 R=0 → (80000)/10 = 8000
    }

    @Test
    fun fixedCreditPaymentReleasesReserveCreatesUnbilledAndRecentDueConsistent() = runBlocking {
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        val fixedId = repo.addFixedCost("房租", 20_000, today + 3, now = now)
        repo.refresh(now)

        val pay = repo.payFixedCostDetailed(fixedId, 20_000, creditId, viaCredit = true, occurredAt = now, now = now)
        repo.refresh(now)
        var b = budget()
        var p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(100_000L, b.cashCents) // 信用支付不产生现金支出
        assertEquals(0L, b.reserveCents) // 固定预留释放
        assertEquals(0L, b.spentCents) // 今日现金额度占用 0
        assertEquals(20_000L, b.consumptionTodayCents) // 今日真实消费（含信用）全额
        assertEquals(0L, b.qBudgetCents) // 未出账尚未进入近期应还
        assertEquals(100_000L, b.aPlanCents)
        assertEquals(10_000L, b.planCents) // (100000 - 0 - 0 - 0 + 0) / 10
        assertEquals(20_000L, p.debtCents)
        assertEquals(20_000L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        val f = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.PAID, f.status)
        assertEquals(pay.txId, f.paidTxId)

        // 出账后：未出账→账单；近期应还 Q=20000；每日额度回到 (100000-20000)/10 = 8000，避免释放预留被重复放大。
        val billId = repo.createBillFromUnbilled(pay.txId, today + 2, now)
        repo.refresh(now)
        b = budget()
        p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(20_000L, b.qBudgetCents)
        assertEquals(80_000L, b.aPlanCents)
        assertEquals(8_000L, b.planCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(20_000L, p.obligationCents)
        assertEquals(20_000L, p.debtCents)
        assertEquals(0L, p.deltaCents)

        // 已出账时撤销固定支付：必须拒绝且不半改。
        try {
            repo.reverseFixedPayment(fixedId, "已出账尝试撤销", now)
            fail("已出账的固定信用支付不应允许直接撤销")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("账单"))
        }
        assertEquals(20_000L, repo.dashboard.value.fixedCosts.first { it.id == fixedId }.paidCents)
        assertEquals(TxStatus.POSTED, repo.txDetail(pay.txId)!!.tx.status)
        assertEquals(20_000L, budget().qBudgetCents)

        // 作废账单后可撤销：未出账/待还回退，固定回到待付并恢复预留。
        repo.voidBill(billId, "撤销固定信用支付前作废账单", now)
        repo.refresh(now)
        val rev = repo.reverseFixedPayment(fixedId, "撤销信用固定支付", now)
        assertTrue(rev.viaCredit)
        repo.refresh(now)
        b = budget(); p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(100_000L, b.cashCents)
        assertEquals(20_000L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(80_000L, b.aPlanCents)
        assertEquals(8_000L, b.planCents)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(FixedCostStatus.PLANNED, repo.dashboard.value.fixedCosts.first { it.id == fixedId }.status)
        assertEquals(TxStatus.REVERSED, repo.txDetail(pay.txId)!!.tx.status)
    }

    @Test
    fun endCycleThenStartCarriesUnpaidFixedIntoNewCycle() = runBlocking {
        val cash = cashId()
        val oldCycle = repo.dashboard.value.cycle!!
        val fixedId = repo.addFixedCost("房租", 20_000, today + 3, now = now)
        repo.refresh(now)
        repo.payFixedCostDetailed(fixedId, 8_000, cash, viaCredit = false, occurredAt = now, now = now)
        repo.refresh(now)
        assertEquals(12_000L, budget().reserveCents)

        repo.endCycleOnly(reason = "EARLY_ENDED", now = now)
        repo.refresh(now)
        assertEquals(BudgetStatus.CYCLE_ENDED, budget().status) // 提前结束后不再显示每日额度
        val closed = repo.dashboard.value.cycle!!
        assertEquals(BudgetCycleStatus.CLOSED, closed.status)
        assertEquals("EARLY_ENDED", closed.closeReason)
        val waiting = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.CYCLE_CLOSED, waiting.status)
        assertEquals(0L, budget().reserveCents) // 已释放预留
        assertEquals(92_000L, budget().cashCents)

        // 先结束后再开始新周期：未付固定应被承接，不丢失、不重复预留。
        val newId = repo.startNewCycle(NewCycleOptions(days = 7, carryFixed = true, emergencyTopUpCents = 0, closeReason = "ROLLED_OVER", now = now + 1_000L))
        repo.refresh(now + 1_000L)
        val newCycle = repo.dashboard.value.cycle!!
        assertEquals(newId, newCycle.id)
        assertEquals(BudgetCycleStatus.ACTIVE, newCycle.status)
        assertEquals(closed.id, newCycle.rolloverFromCycleId)
        val oldAfter = db.cycleDao().getAll().first { it.id == closed.id }
        assertEquals("EARLY_ENDED", oldAfter.closeReason)
        assertTrue(oldAfter.summaryJson.isNotBlank())
        val oldFixed = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.CARRIED, oldFixed.status)
        val newFixed = repo.dashboard.value.fixedCosts.first { it.cycleId == newId }
        assertEquals(12_000L, newFixed.plannedCents)
        assertEquals(fixedId, newFixed.carriedFromId)
        assertEquals(FixedCostStatus.PLANNED, newFixed.status)
        assertEquals(0L, newFixed.paidCents)
        val b = budget()
        assertEquals(12_000L, b.reserveCents)
        assertEquals(92_000L, b.cashCents)
        assertEquals(80_000L, b.aPlanCents)
        assertEquals(11_428L, b.planCents) // floor(80000 / 7)
        assertEquals(0L, b.spentCents)
    }

    @Test
    fun creditRefundReversalRestoresBillThenAllowsRefundAgain() = runBlocking {
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        val expenseId = repo.recordCreditExpense(creditId, 1_000, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(expenseId, today + 3, now)
        repo.refresh(now)
        assertEquals(1_000L, budget().qBudgetCents)
        assertEquals(99_000L, budget().aPlanCents)

        val refundId = repo.recordCreditRefund(expenseId, amountCents = 400, occurredAt = now, now = now)
        repo.refresh(now)
        var p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(600L, p.debtCents)
        assertEquals(600L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(1, db.creditAdjustmentDao().getActive().count { it.refundTxId == refundId })
        assertEquals(600L, budget().qBudgetCents)

        val rb = repo.reverseCreditRefund(refundId, "退款登记错", now)
        repo.refresh(now)
        assertEquals(1, rb.changes.size)
        p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(1_000L, p.debtCents)
        assertEquals(1_000L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0, db.creditAdjustmentDao().getActive().count { it.refundTxId == refundId })
        assertEquals(1_000L, budget().qBudgetCents)
        assertEquals(99_000L, budget().aPlanCents)
        val refundDetail = repo.txDetail(refundId)!!
        assertEquals(TxStatus.REVERSED, refundDetail.tx.status)
        assertTrue(refundDetail.revisions.any { it.kind == "REVERSE_REFUND" })
        // 原消费可退金额恢复：可以重新退全款 1000；再退 1 分应被拒。
        val refund2 = repo.recordCreditRefund(expenseId, amountCents = 1_000, occurredAt = now, now = now)
        repo.refresh(now)
        p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        try {
            repo.recordCreditRefund(expenseId, amountCents = 1, occurredAt = now, now = now)
            fail("全额退款后不应还能再退")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("全额退款") || e.message!!.contains("不得超过"))
        }
        try {
            repo.reverseCreditRefund(refundId, "重复撤销", now)
            fail("已撤销的退款不应重复撤销")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已撤销"))
        }
        assertTrue(refund2 > 0)
    }

    @Test
    fun creditRefundReversalOnUnbilledRestoresUnbilledAndDelta() = runBlocking {
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        val expenseId = repo.recordCreditExpense(creditId, 500, occurredAt = now, now = now)
        val refundId = repo.recordCreditRefund(expenseId, amountCents = 200, occurredAt = now, now = now)
        repo.refresh(now)
        var p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(300L, p.debtCents)
        assertEquals(300L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)

        repo.reverseCreditRefund(refundId, "撤销未出账退款", now)
        repo.refresh(now)
        p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(500L, p.debtCents)
        assertEquals(500L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(0, db.creditAdjustmentDao().getActive().count { it.refundTxId == refundId })
        assertEquals(0, budget().qBudgetCents)
        assertTrue(repo.txDetail(refundId)!!.revisions.any { it.kind == "REVERSE_REFUND" })
    }
}
