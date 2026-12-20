package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.*
import com.monertia.core.model.*
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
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

/**
 * M8.13 生产代码缺陷最小复现与永久回归测试集：
 * 覆盖 L7、DEFECT-M813-01..08（含模糊测试新发现的 C16/C18 信用守恒缺陷与 SQLite 事务原子性故障注入）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M813DefectReproAndRegressionTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now = 0L
    private var today = 0L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun execSql(sql: String) {
        db.openHelper.writableDatabase.execSQL(sql)
    }

    // --------------------------------------------------------- L7: 同刻快照冲突可达性

    @Test
    fun l7_skipOnboardingThenSetReferenceBudgetSameTimestamp_usesNewSnapshot() = runBlocking {
        val t = now
        repo.m6SkipOnboarding(now = t)
        repo.setReferenceBudget(cashCents = 150_000L, days = 15, now = t)
        repo.refresh(t)

        val cashAcc = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }
        assertEquals("L7: 同刻新校准快照 150000 必须生效，不能回退到 0 元 INITIAL 快照", 150_000L, cashAcc.balanceCents)
        assertEquals("L7: 预算现金必须反映新快照 150000", 150_000L, repo.dashboard.value.budget?.cashCents)
    }

    // --------------------------------------------------------- DEFECT-M813-01 (T1/T2): 固定支出撤销预留丢失

    @Test
    fun defect01_reverseFixedCostPayment_restoresPaidCentsStatusAndReserve() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        repo.confirmNoCredit()
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val fcId = repo.addFixedCost("房租", 30_000L, dueAt = now + 86_400_000L)
        assertEquals(30_000L, repo.dashboard.value.budget?.reserveCents)

        val txId = repo.payFixedCost(fcId, 30_000L, cashId)
        assertEquals(0L, repo.dashboard.value.budget?.reserveCents)

        repo.reverseTransaction(txId, "误记撤销")
        val fcAfter = db.fixedCostDao().getAll().single { it.id == fcId }
        assertEquals("撤销固定支出支付后 paidCents 必须归零", 0L, fcAfter.paidCents)
        assertEquals("撤销固定支出支付后状态必须恢复为 PLANNED", FixedCostStatus.PLANNED.name, fcAfter.status)
        assertEquals("撤销固定支出支付后预留必须恢复为 30000", 30_000L, repo.dashboard.value.budget?.reserveCents)
    }

    // --------------------------------------------------------- DEFECT-M813-02 (C11/C12): 复活已撤销还款

    @Test
    fun defect02_reallocateAlreadyReversedRepayment_mustRejectAndPreserveDelta() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        val expId = repo.recordCreditExpense(creditId, 10_000L, occurredAt = now, now = now)
        val billId = repo.createBillFromUnbilled(expId, dueDate = today + 5, now = now)
        val payId = repo.recordCreditRepayment(creditId, cashId, 10_000L, occurredAt = now, now = now)
        val revId = repo.reverseRepayment(payId, "撤销重来", now = now)

        // 1. 对已被撤销的原还款执行 reallocateRepayment 必须拒绝
        try {
            repo.reallocateRepayment(
                payId,
                listOf(RepaymentAllocationRequest(billId = billId, kind = RepaymentAllocationKind.BILL, amountCents = 10_000L)),
                now = now
            )
            fail("C11: 对已撤销的还款调用 reallocateRepayment 必须被拒绝")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        // 2. 对冲销交易本身调用 reallocateRepayment 必须拒绝
        try {
            repo.reallocateRepayment(
                revId,
                listOf(RepaymentAllocationRequest(billId = billId, kind = RepaymentAllocationKind.BILL, amountCents = 10_000L)),
                now = now
            )
            fail("C11: 对冲销交易调用 reallocateRepayment 必须被拒绝")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        val p = repo.dashboard.value.credit!!.products.single { it.accountId == creditId }
        assertEquals("拒绝后信用 Δ 必须仍为 0", 0L, p.deltaCents)
        assertTrue(
            "原还款和冲销交易都不应有活动分配",
            db.creditAllocationDao().getAll().none { it.status == CreditRecordStatus.ACTIVE.name }
        )
    }

    // --------------------------------------------------------- DEFECT-M813-03 (T3-T6): 多事务原子性故障注入

    @Test
    fun defect03a_confirmCreditDiscovery_abortOnTxInsertLeavesNoOrphanAccount() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val t0 = now
        val out = repo.recordCapturedNotification(
            CapturedNotification(
                packageName = "com.sankuai.meituan",
                notificationKey = "mt:$t0",
                postTime = t0,
                receivedAt = t0,
                title = "美团支付",
                text = "您已使用美团月付支付36.00元",
                source = CaptureSource.NOTIFICATION
            )
        )
        val pendingId = out.pendingId!!
        val statusBefore = db.pendingDao().getById(pendingId)!!.status
        val accountsBefore = db.accountDao().getAll().size

        // 注入故障：transactions 表插入时触发 ABORT，模拟第二步事务失败
        execSql(
            "CREATE TEMP TRIGGER fail_tx_insert BEFORE INSERT ON transactions " +
                "BEGIN SELECT RAISE(ABORT, 'injected tx insert failure'); END;"
        )
        try {
            repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = t0 + 1000L))
            fail("故障注入应当导致 confirmCreditDiscovery 抛出异常")
        } catch (_: Exception) {
            // expected
        } finally {
            execSql("DROP TRIGGER IF EXISTS fail_tx_insert;")
        }

        assertEquals("T3/T4: confirmCreditDiscovery 失败后不得遗留孤立信用账户", accountsBefore, db.accountDao().getAll().size)
        assertEquals("信用规则表不得遗留孤立规则", 0, db.creditProfileDao().getAll().size)
        assertEquals("待确认状态不得被提前修改", statusBefore, db.pendingDao().getById(pendingId)!!.status)
    }

    @Test
    fun defect03b_undoCreditDiscovery_atomicAndHandlesPartialPriorRefund() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val t0 = now
        val out = repo.recordCapturedNotification(
            CapturedNotification(
                packageName = "com.sankuai.meituan",
                notificationKey = "mt2:$t0",
                postTime = t0,
                receivedAt = t0,
                title = "美团支付",
                text = "您已使用美团月付支付50.00元",
                source = CaptureSource.NOTIFICATION
            )
        )
        val pendingId = out.pendingId!!
        val res = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = t0 + 1000L))

        // 先手动部分退款 2000 分
        repo.recordCreditRefund(res.txId, amountCents = 2000L, occurredAt = t0 + 2000L, now = t0 + 2000L)

        // 故障注入：pending_events 更新失败时，退款必须一并回滚
        execSql(
            "CREATE TEMP TRIGGER fail_pending_update BEFORE UPDATE ON pending_events " +
                "BEGIN SELECT RAISE(ABORT, 'injected pending update failure'); END;"
        )
        val txCountBefore = db.transactionDao().getAll().size
        try {
            repo.undoCreditDiscovery(pendingId, now = t0 + 3000L)
            fail("故障注入应当导致 undoCreditDiscovery 抛出异常")
        } catch (_: Exception) {
            // expected
        } finally {
            execSql("DROP TRIGGER IF EXISTS fail_pending_update;")
        }
        assertEquals("undoCreditDiscovery 失败后退款必须整体回滚", txCountBefore, db.transactionDao().getAll().size)

        // 移除故障后重试：应只退剩余 3000 分，不应因全额 5000 超限崩溃
        val undoRes = repo.undoCreditDiscovery(pendingId, now = t0 + 4000L)
        assertTrue(undoRes.refunded)
        val p = repo.dashboard.value.credit!!.products.single { it.accountId == res.accountId }
        assertEquals("部分退款后再撤销自动发现，债务应归零", 0L, p.debtCents)
        assertEquals("部分退款后再撤销自动发现，Δ 应为 0", 0L, p.deltaCents)
    }

    @Test
    fun defect03c_confirmFundingReclass_abortOnPendingUpdateRollsBackReclass() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cash1 = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val cash2 = repo.addAccount("招行储蓄卡", ManageAccountType.BANK, 50_000L, AddAccountSource.EXTERNAL)
        val txId = repo.addManualExpense(3000L, cash1, occurredAt = now)
        val pendingId = db.pendingDao().insert(
            PendingEventEntity(
                kind = PendingKind.FUNDING_RECLASS.name,
                status = PendingStatus.READY_TO_CONFIRM.name,
                directionHint = DirectionHint.EXPENSE.name,
                title = "扣款账户调整",
                text = "银行短信证据",
                sourcePackage = "sms",
                occurredAt = now,
                discoveredAt = now,
                knownAmountCents = 3000L,
                suggestedAccountId = cash2,
                relatedTxId = txId,
                note = "银行短信证据"
            )
        )

        execSql(
            "CREATE TEMP TRIGGER fail_reclass_pending BEFORE UPDATE ON pending_events " +
                "BEGIN SELECT RAISE(ABORT, 'injected pending update failure'); END;"
        )
        try {
            repo.confirmFundingReclass(pendingId, now = now + 1000L)
            fail("故障注入应当导致 confirmFundingReclass 抛出异常")
        } catch (_: Exception) {
            // expected
        } finally {
            execSql("DROP TRIGGER IF EXISTS fail_reclass_pending;")
        }

        val postingAccount = db.transactionDao().postingsFor(txId).single().accountId
        assertEquals("T5/T6: confirmFundingReclass 失败后原分录账户必须保持不变（不能半提交）", cash1, postingAccount)
        assertEquals(PendingStatus.READY_TO_CONFIRM.name, db.pendingDao().getById(pendingId)!!.status)
    }

    @Test
    fun defect03d_deleteTransaction_repaymentAtomicityAndCreditFeeLinkGuard() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = now)
        val expId = repo.recordCreditExpense(creditId, 12_000L, occurredAt = now, now = now)
        val planId = repo.convertUnbilledToInstallment(expId, totalPeriods = 3, firstDueEpochDay = today + 10, now = now)
        val feeTxId = repo.addPlanFeeTransaction(planId, feeCents = 300L, occurredAt = now + 1000L, now = now + 1000L)

        // 1. 删除关联分期手续费链接的信用消费必须被拒绝
        try {
            repo.deleteTransaction(feeTxId, "尝试删手续费", now = now + 2000L)
            fail("绑定了 CreditFeeLink 的信用消费不得通过 deleteTransaction 直接删除")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(feeTxId)!!.status)

        // 2. 删除还款时若 revision/audit 阶段失败，还款撤销本身也必须整体回滚
        val payId = repo.recordCreditRepayment(creditId, cashId, 4000L, occurredAt = now + 3000L, now = now + 3000L)
        val txCountBefore = db.transactionDao().getAll().size
        execSql(
            "CREATE TEMP TRIGGER fail_rev_insert BEFORE INSERT ON transaction_revisions " +
                "BEGIN SELECT RAISE(ABORT, 'injected revision failure'); END;"
        )
        try {
            repo.deleteTransaction(payId, "尝试删还款", now = now + 4000L)
            fail("故障注入应当导致 deleteTransaction(REPAYMENT) 抛出异常")
        } catch (_: Exception) {
            // expected
        } finally {
            execSql("DROP TRIGGER IF EXISTS fail_rev_insert;")
        }
        assertEquals("deleteTransaction(REPAYMENT) 失败后不得留下反向冲销交易", txCountBefore, db.transactionDao().getAll().size)
        assertTrue(
            "原还款的活动分配必须仍为 ACTIVE",
            db.creditAllocationDao().getByTx(payId).any { it.status == CreditRecordStatus.ACTIVE.name }
        )
    }

    @Test
    fun defect03e_reconcileMissingTransaction_abortOnAuditRollsBackTx() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val txCountBefore = db.transactionDao().getAll().size

        execSql(
            "CREATE TEMP TRIGGER fail_audit_recon BEFORE INSERT ON audit_events " +
                "WHEN NEW.detail LIKE 'reconcile missing%' " +
                "BEGIN SELECT RAISE(ABORT, 'injected reconcile audit failure'); END;"
        )
        try {
            repo.reconcileMissingTransaction(cashId, actualBalanceCents = 90_000L, occurredAt = now + 1000L, now = now + 1000L)
            fail("故障注入应当导致 reconcileMissingTransaction 抛出异常")
        } catch (_: Exception) {
            // expected
        } finally {
            execSql("DROP TRIGGER IF EXISTS fail_audit_recon;")
        }
        assertEquals("reconcileMissingTransaction 失败后补记交易必须回滚", txCountBefore, db.transactionDao().getAll().size)
    }

    // --------------------------------------------------------- DEFECT-M813-05 (R11 + 编辑缺口)

    @Test
    fun defect05_editTransactionGuards_cashAccountWithRefund_mixedRefundBucket_repaymentTime() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cash1 = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val cash2 = repo.addAccount("二号卡", ManageAccountType.BANK, 50_000L, AddAccountSource.EXTERNAL)

        // 5a. 有活动退款的现金支出不得更换扣款账户
        val exp1 = repo.addManualExpense(5000L, cash1, occurredAt = now)
        repo.refundTransaction(exp1, 2000L)
        try {
            repo.editTransaction(exp1, TxEditRequest(accountId = cash2), now = now + 1000L)
            fail("有活动退款的原现金支出不得允许修改账户")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        // 5b (R11). 混合资金支出 (DAILY=500, EMERGENCY=500) 的纯 DAILY 退款不得编辑为 800 透支 DAILY 桶
        repo.topUpEmergency(500L)
        val mixedExp = repo.payEmergencyExpense(1000L, cash1) // EMERGENCY=500, DAILY=500
        val mixedRef = repo.refundTransaction(mixedExp, 300L) // 按 LIFO 先退 DAILY 300
        try {
            repo.editTransaction(mixedRef, TxEditRequest(amountCents = 800L), now = now + 2000L)
            fail("R11: 编辑混合支出的纯 DAILY 退款至 800 超过原 DAILY 桶 500，必须被拒绝")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        // 5c. 编辑还款仅改时间（同账户）必须生效，且不得编辑已撤销/冲销还款
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.recordCreditExpense(creditId, 3000L, occurredAt = now, now = now)
        val payId = repo.recordCreditRepayment(creditId, cash1, 1000L, occurredAt = now + 100L, now = now + 100L)
        val newTime = now + 5000L
        repo.editTransaction(payId, TxEditRequest(occurredAt = newTime, accountId = cash1), now = newTime)
        assertEquals("编辑还款时间（同账户）必须落库，不能静默丢弃", newTime, db.transactionDao().getById(payId)!!.occurredAt)

        val revId = repo.reverseRepayment(payId, "撤销", now = newTime + 1000L)
        try {
            repo.editTransaction(revId, TxEditRequest(accountId = cash2), now = newTime + 2000L)
            fail("冲销还款交易不得允许通过 editTransaction 修改账户/时间")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // --------------------------------------------------------- DEFECT-M813-06 (R12, B9, C15, 6g, 6i, 6j)

    @Test
    fun defect06a_reverseEmergencyRefundAfterDraw_mustNotDriveEmergencyNegative() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        repo.topUpEmergency(1000L)
        val expId = repo.payEmergencyExpense(1000L, cashId) // E: 1000 -> 0
        val refId = repo.refundTransaction(expId, 600L)      // E: 0 -> 600
        repo.drawEmergency(500L)                             // E: 600 -> 100

        try {
            repo.reverseTransaction(refId, "撤销应急退款")
            fail("R12: 应急金已被支取至 100，撤销曾恢复 600 的退款会导致 E=-500，必须被拒绝")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertTrue("应急金不得为负", (repo.dashboard.value.emergency?.balanceAt(System.currentTimeMillis()) ?: 0L) >= 0L)
    }

    @Test
    fun defect06b_startNewCycle_doesNotDoubleCountCreditDebtInFreeCash() = runBlocking {
        repo.quickStart(cashCents = 10_000L, days = 10)
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        val expId = repo.recordCreditExpense(creditId, 2000L, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expId, dueDate = today + 3, now = now)
        repo.confirmCreditOverview(now)

        // 现金=10000，应急=0，固定=0，信用Q=2000，真实可用结余=8000；若错误双重扣减债务会被算成 6000 而拒绝 7000！
        val newCycleId = repo.startNewCycle(
            NewCycleOptions(days = 30, carryFixed = true, emergencyTopUpCents = 7000L, now = now + 1000L)
        )
        assertTrue("B9: 现金10000 - Q2000 = 8000，转入应急金7000必须成功", newCycleId > 0)
        assertEquals(7000L, repo.dashboard.value.emergency?.balanceAt(now + 1000L))
    }

    @Test
    fun defect06c_addPlanFeeOnAllBilledPeriods_mustNotBreakDelta() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val creditId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = now)
        val expId = repo.recordCreditExpense(creditId, 3000L, occurredAt = now, now = now)
        val planId = repo.convertUnbilledToInstallment(expId, totalPeriods = 1, firstDueEpochDay = today + 10, now = now)
        val periodId = db.creditPeriodDao().getByPlan(planId).single().id
        repo.createBill(creditId, dueDate = today + 10, linkPeriodIds = listOf(periodId), now = now + 100L)

        // 唯一期次已并入账单：若再往该期次加手续费，会导致 D 增加但 O 不变（Δ != 0）！
        try {
            repo.addPlanFeeTransaction(planId, feeCents = 100L, occurredAt = now + 200L, now = now + 200L)
            fail("C15: 所有期次均已并入账单时，不得把手续费挂到已入账期次导致 Δ!=0")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        val p = repo.dashboard.value.credit!!.products.single { it.accountId == creditId }
        assertEquals(0L, p.deltaCents)
    }

    @Test
    fun defect06d_multiStepPartialCreditRefundOnBilledItem_capsAtItemAmount() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        val exp1 = repo.recordCreditExpense(creditId, 1000L, occurredAt = now, now = now)
        val exp2 = repo.recordCreditExpense(creditId, 5000L, occurredAt = now + 10L, now = now + 10L)
        val billId = repo.createBill(creditId, dueDate = today + 10, linkTxIds = listOf(exp1, exp2), now = now + 20L)

        // 对 exp1 分两次退款 600 + 400 = 1000；该明细入账额为 1000，若不过滤先前的账单调整，第二次会被按 1000 误算（这里用 prepaidApplied 构造 item < amount）
        // 更直接：先有 400 溢缴 -> exp3(1000) 的入账额只有 600！对 exp3 分两次退 400 + 400，总计只能减账单 600，剩下 200 转 UNALLOCATED_REFUND！
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val credit2 = repo.addCreditProduct("京东白条", CreditProductType.BAITIAO, 0, 400L, now = now)
        val exp3 = repo.recordCreditExpense(credit2, 1000L, occurredAt = now + 30L, now = now + 30L) // prepaid=400, contrib=600
        val exp4 = repo.recordCreditExpense(credit2, 5000L, occurredAt = now + 40L, now = now + 40L) // contrib=5000
        val bill2 = repo.createBill(credit2, dueDate = today + 10, linkTxIds = listOf(exp3, exp4), now = now + 50L) // bill=5600

        repo.recordCreditRefund(exp3, amountCents = 400L, occurredAt = now + 60L, now = now + 60L)
        repo.recordCreditRefund(exp3, amountCents = 400L, occurredAt = now + 70L, now = now + 70L)

        val billAdjs = db.creditAdjustmentDao().getAll()
            .filter { it.status == CreditRecordStatus.ACTIVE.name && it.billId == bill2 && it.kind == ObligationAdjustmentKind.REFUND_BILL.name }
            .sumOf { it.amountCents }
        assertEquals("同一账单明细多次部分退款，冲减账单合计不得超过该明细入账额 600", 600L, billAdjs)
        val p2 = repo.dashboard.value.credit!!.products.single { it.accountId == credit2 }
        assertEquals("Δ 必须守恒为 0", 0L, p2.deltaCents)
        assertTrue(billId > 0 && cashId > 0)
    }

    @Test
    fun defect06e_addManualRepaymentWithNonCreditTarget_mustReject_andMaskMinValueSafe() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cash1 = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val cash2 = repo.addAccount("备用现金", ManageAccountType.CASH, 20_000L, AddAccountSource.EXTERNAL)

        try {
            repo.addManualRepayment(1000L, cashAccountId = cash1, creditAccountId = cash2, occurredAt = now)
            fail("addManualRepayment 目标不是 CREDIT 账户时必须拒绝")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        val masked = maskCaptureAmount(Long.MIN_VALUE)
        assertEquals("maskCaptureAmount(Long.MIN_VALUE) 必须正确处理 MIN_VALUE 边界", "¥-*****************.**", masked)
    }

    // --------------------------------------------------------- DEFECT-M813-07 (C16/C17): 模糊测试发现！

    @Test
    fun defect07_c16_unbilledCreditRefundAfterUnallocatedRepayment_preservesDeltaAndAllowsReversal() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)

        // 1. 未出账信用消费 1000
        val expId = repo.recordCreditExpense(creditId, 1000L, occurredAt = now, now = now)
        // 2. 提前还款 600（形成 UNALLOCATED = 600，D = 400, U = 1000, A = 600, Δ = 0）
        val payId = repo.recordCreditRepayment(creditId, cashId, 600L, occurredAt = now + 100L, now = now + 100L)
        // 3. 原消费全额退款 1000（D 降 400 -> 0，P 升至 600，U 降 1000 -> 0）
        repo.recordCreditRefund(expId, amountCents = 1000L, occurredAt = now + 200L, now = now + 200L)

        val pAfterRefund = repo.dashboard.value.credit!!.products.single { it.accountId == creditId }
        assertEquals("C16/C17: 退款后 Δ 必须守恒为 0", 0L, pAfterRefund.deltaCents)
        assertEquals("C16/C17: 原 UNALLOCATED 600 已转化为溢缴 P，A 必须归零", 0L, pAfterRefund.unallocatedCents)
        assertEquals("溢缴 P 必须为 600", 600L, pAfterRefund.prepaidCents)

        // 4. 随后撤销那笔 600 还款：由于它已转为 EXTRA=600 且 P=600，应可干净撤销并恢复全零状态！
        repo.reverseRepayment(payId, "撤销多余还款", now = now + 300L)
        val pAfterRev = repo.dashboard.value.credit!!.products.single { it.accountId == creditId }
        assertEquals(0L, pAfterRev.debtCents)
        assertEquals(0L, pAfterRev.prepaidCents)
        assertEquals(0L, pAfterRev.deltaCents)
    }

    // --------------------------------------------------------- DEFECT-M813-08 (C18/C19): 模糊测试发现！

    @Test
    fun defect08_c18_reverseDebtReducingRepaymentWhileOtherPrepaidExists_mustReject() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)

        val expId = repo.recordCreditExpense(creditId, 1000L, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expId, dueDate = today + 10, now = now + 10L)
        val payId = repo.recordCreditRepayment(creditId, cashId, 1000L, occurredAt = now + 20L, now = now + 20L)
        // 还款后再退全款，形成 P = 1000（此时该还款本身 EXTRA = 0，但账户存在其它来源的溢缴 P = 1000）
        repo.recordCreditRefund(expId, amountCents = 1000L, occurredAt = now + 30L, now = now + 30L)

        try {
            repo.reverseRepayment(payId, "尝试在存在其他溢缴时撤销还债交易", now = now + 40L)
            fail("C18/C19: debtPart>0 且 prepaid != extra 时撤销还款会吞掉溢缴并使 Δ=-1000，必须被拒绝")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        val p = repo.dashboard.value.credit!!.products.single { it.accountId == creditId }
        assertEquals("拒绝后信用 Δ 必须保持为 0", 0L, p.deltaCents)
    }
}
