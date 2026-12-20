package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.BalanceSnapshotEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.model.AccountKind
import com.monertia.core.model.CreditBillStatus
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.RepaymentAllocationKind
import com.monertia.core.model.SnapshotReason
import com.monertia.core.model.TxType
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * M6.1 普通月付完整自动化闭环（合成通知/短信 + 真实 Repository；固定观察日 2026-12-16 起）：
 * 自动识别普通消费 → 未出账/预计 → 跨月到到期日自动出账（无需手动“生成账单”）→ 还款成功自动分配
 * → 归属清零、已还金额不再出现在预计应还；并覆盖“还款成功先于账单”与短月/跨年、重启幂等。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6MonthlyLoopTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var base: Long = 0L
    private var t0: Long = 0L
    private var bankId: Long = 0L

    private fun at(y: Int, m: Int, d: Int, h: Int = 9, min: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(LocalTime.of(h, min)).atZone(zone).toInstant().toEpochMilli()

    private fun epoch(y: Int, m: Int, d: Int): Long = LocalDate.of(y, m, d).toEpochDay()

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        base = at(2026, 12, 16, 11, 0)
        t0 = at(2026, 12, 16, 12, 0)
        repo.m6SkipOnboarding(base)
        val cashSeeds = listOf(
            MonertiaRepository.CASH_WECHAT to 100_000L,
            MonertiaRepository.CASH_ALIPAY to 50_000L,
            MonertiaRepository.CASH_BANK to 500_000L,
            MonertiaRepository.CASH_CASH to 10_000L
        )
        for ((name, cents) in cashSeeds) {
            val id = db.accountDao().insert(
                AccountEntity(name = name, kind = AccountKind.CASH.name, createdAt = base)
            )
            db.snapshotDao().insert(
                BalanceSnapshotEntity(
                    accountId = id, asOf = base, balanceCents = cents,
                    reason = SnapshotReason.INITIAL.name, note = "合成测试初始资金", createdAt = base
                )
            )
        }
        repo.refresh(base)
        bankId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_BANK }.id
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun n(pkg: String, key: String, title: String, text: String, postTime: Long): CapturedNotification =
        CapturedNotification(
            packageName = pkg, notificationKey = key, postTime = postTime,
            receivedAt = postTime + 20, title = title, text = text, source = CaptureSource.NOTIFICATION
        )

    private fun sms(sender: String, text: String, postTime: Long): CapturedNotification = CapturedNotification(
        packageName = "sms", notificationKey = "sms:$sender:$postTime", postTime = postTime,
        receivedAt = postTime + 20, title = "银行/运营商短信 $sender", text = text, source = CaptureSource.SMS
    )

    private suspend fun product(id: Long) = repo.dashboard.value.credit!!.products.first { it.accountId == id }

    private suspend fun creditAccounts(): List<com.monertia.core.model.Account> =
        repo.dashboard.value.accounts.filter { it.kind == AccountKind.CREDIT && !it.archived }

    private suspend fun createProduct(name: String, type: CreditProductType, repaymentDay: Int, at: Long): Long {
        val id = repo.addCreditProduct(name = name, productType = type, debtCents = 0L, now = at)
        repo.setMonthlyCreditRule(
            productId = id, rule = CreditRepaymentRule.NATURAL_MONTH, statementDay = null,
            repaymentDay = repaymentDay, currentDueCents = null, currentDueEpochDay = null, now = at
        )
        return id
    }

    @Test
    fun paymentDec16AutoBillOnDueThenRepaymentSuccessClearsEverythingAndIsIdempotent() = runBlocking {
        val hua = createProduct("花呗", CreditProductType.HUABEI, 10, base)

        // 1) Dec 16 支付通知 → 自动识别入账（未出账 38、预计 2027-01-10 38、债务 38、今日消费含 38）。
        val pay = n(
            "com.eg.android.AlipayGphone", "ali-hb-loop-1", "支付宝",
            "花呗消费提醒：您已使用花呗支付¥38.00", t0
        )
        val oPay = repo.recordCapturedNotification(pay)
        assertEquals("created", oPay.kind)
        assertNotNull(oPay.txId)
        val payTx = db.transactionDao().getById(oPay.txId!!)!!
        assertEquals(TxType.EXPENSE_CREDIT.name, payTx.type)
        assertEquals(3800L, payTx.amountCents)
        assertEquals(hua, payTx.fundingAccountId)
        var p = product(hua)
        assertEquals(3800L, p.debtCents)
        assertEquals(3800L, p.unbilledCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        var ov = repo.monthlyCreditOverview(hua, t0)!!
        assertEquals(1, ov.predicted.size)
        assertEquals(3800L, ov.predicted.single().amountCents)
        assertEquals(epoch(2027, 1, 10), ov.predicted.single().dueEpochDay)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertTrue("未到到期日不自动出账", db.creditBillDao().getByAccount(hua).isEmpty())
        assertEquals(0L, p.qRawCents) // 未出账消费不计入已确认的当期应还 Q

        // 2) 未到期前再次 refresh（Jan 9）：不误出账，预计仍显示 38。
        repo.refresh(at(2027, 1, 9, 9, 0))
        assertEquals(0, db.creditBillDao().getByAccount(hua).size)
        assertTrue(repo.monthlyCreditOverview(hua, at(2027, 1, 9, 9, 0))!!.predicted.isNotEmpty())

        // 3) 跨月到到期日：refresh（Jan 10 09:00）自动出账（无需手动生成账单）。
        val jan10Morning = at(2027, 1, 10, 9, 0)
        repo.refresh(jan10Morning)
        val bills = db.creditBillDao().getByAccount(hua)
        assertEquals(1, bills.size)
        val bill = bills.single()
        assertEquals(epoch(2027, 1, 10), bill.dueDate)
        assertEquals(3800L, bill.billAmountCents)
        assertEquals(0L, bill.paidCents)
        assertEquals(CreditBillStatus.OPEN.name, bill.status)
        assertTrue(bill.note.contains("自动出账"))
        // 关联消费明细；未出账清零、预计为空、账单未还即本期应还。
        assertEquals(1, db.creditBillItemDao().getByBill(bill.id).size)
        assertEquals(oPay.txId, db.creditBillItemDao().getByBill(bill.id).single().txId)
        p = product(hua)
        assertEquals(3800L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(3800L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(3800L, p.qRawCents)
        ov = repo.monthlyCreditOverview(hua, jan10Morning)!!
        assertTrue(ov.predicted.isEmpty())
        assertEquals(3800L, ov.currentDueCents)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertEquals(3800L, ov.nextDueCents)
        assertEquals(1, db.auditDao().getRecent(500).count { it.detail.contains("自动出账") })

        // 4) Jan 10 10:00 还款成功短信 → 自动还款/扣现并分配至该账单，归属清零、已还不再出现在预计。
        val cashBefore = repo.dashboard.value.credit!!.totals.cashCents
        val repay = sms("工商银行", "【工商银行】您的花呗还款成功，金额38.00元。", at(2027, 1, 10, 10, 0))
        val oRepay = repo.recordCapturedNotification(repay)
        assertEquals("created", oRepay.kind)
        // 注意：recordCapturedNotification 内部用系统当前时间 refresh；合成短信时间在 2027-01-10（未来），
        // 需用该观察时刻再 refresh 一次，才能看到“截至 1/10 10:00”的账本（生产环境 receivedAt≈当前时间，无此差异）。
        repo.refresh(at(2027, 1, 10, 10, 0))
        val repayTx = db.transactionDao().getById(oRepay.txId!!)!!
        assertEquals(TxType.REPAYMENT.name, repayTx.type)
        assertEquals(3800L, repayTx.amountCents)
        val billAfter = db.creditBillDao().getById(bill.id)!!
        assertEquals(CreditBillStatus.PAID.name, billAfter.status)
        assertEquals(3800L, billAfter.paidCents)
        p = product(hua)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.deltaCents)
        assertTrue(p.dataComplete)
        ov = repo.monthlyCreditOverview(hua, at(2027, 1, 10, 10, 0))!!
        assertTrue("已还不应再出现在预计应还里", ov.predicted.isEmpty())
        assertEquals(0L, ov.currentDueCents)
        assertEquals(0L, ov.nextDueCents)
        assertEquals(0L, ov.deltaCents)
        assertEquals(cashBefore - 3800L, repo.dashboard.value.credit!!.totals.cashCents)
        assertTrue(db.creditAllocationDao().getActive().filter { it.kind == RepaymentAllocationKind.UNALLOCATED.name }.isEmpty())
        assertEquals(1, db.creditAllocationDao().getActive().count { it.kind == RepaymentAllocationKind.BILL.name && it.billId == bill.id })
        // 不重复出账、不重复还款：再次 refresh 幂等。
        val txCount = db.transactionDao().getAll().size
        repo.refresh(at(2027, 1, 10, 11, 0))
        repo.refresh(at(2027, 1, 10, 12, 0))
        assertEquals(1, db.creditBillDao().getByAccount(hua).size)
        assertEquals(txCount, db.transactionDao().getAll().size)
        assertEquals(0L, product(hua).debtCents)
        assertEquals(3800L, db.creditBillDao().getById(bill.id)!!.paidCents)

        // 5) 重启（新 Repository 实例同一 DB）+ refresh：不重复出账/还款，状态一致。
        val repo2 = MonertiaRepository(db, zone)
        repo2.refresh(at(2027, 1, 11, 8, 0))
        assertEquals(1, db.creditBillDao().getByAccount(hua).size)
        assertEquals(txCount, db.transactionDao().getAll().size)
        val p2 = repo2.dashboard.value.credit!!.products.first { it.accountId == hua }
        assertEquals(0L, p2.debtCents)
        assertEquals(0L, p2.obligationCents)
        assertEquals(0L, p2.unbilledCents)
        assertEquals(0L, p2.unallocatedCents)
        assertEquals(0L, p2.deltaCents)
        assertTrue(repo2.monthlyCreditOverview(hua, at(2027, 1, 11, 8, 0))!!.predicted.isEmpty())
    }

    @Test
    fun repaymentSuccessBeforeDueZeroesPredictedThenAutoBillCollectsUnallocated() = runBlocking {
        val hua = createProduct("花呗", CreditProductType.HUABEI, 10, base)
        val pay = n(
            "com.eg.android.AlipayGphone", "ali-hb-loop-2", "支付宝",
            "花呗消费提醒：您已使用花呗支付¥38.00", t0
        )
        assertEquals("created", repo.recordCapturedNotification(pay).kind)
        assertEquals(3800L, product(hua).unbilledCents)

        // Jan 5 还款成功先于到期日/实际账单：预计立即归零（已还 38 不再显示在预计应还里）。
        val repay = sms("工商银行", "【工商银行】您的花呗还款成功，金额38.00元。", at(2027, 1, 5, 10, 0))
        val oRepay = repo.recordCapturedNotification(repay)
        assertEquals("created", oRepay.kind)
        // 合成短信时间 2027-01-05 在未来；用该观察时刻 refresh 后再断言（见上）。
        repo.refresh(at(2027, 1, 5, 10, 0))
        var p = product(hua)
        assertEquals("提前还款后债务归零", 0L, p.debtCents)
        assertEquals(0L, p.obligationCents)
        assertEquals("消费仍未出账", 3800L, p.unbilledCents)
        assertEquals("还款形成未分配信用 A，待新账单归集", 3800L, p.unallocatedCents)
        assertEquals(0L, p.deltaCents)
        var ov = repo.monthlyCreditOverview(hua, at(2027, 1, 5, 10, 0))!!
        assertTrue("还款成功先于账单：预计应还立即归零", ov.predicted.isEmpty())
        assertEquals(0L, ov.currentDueCents)
        assertEquals(0L, ov.nextDueCents)
        assertNull("已还清且无实际账单时没有下一到期日", ov.nextDueEpochDay)
        assertTrue("未到到期日不自动出账", db.creditBillDao().getByAccount(hua).isEmpty())

        // Jan 10 到期：自动出账，并把 A 自动归集到新账单 → 最终债务/义务/预计均 0、bill paid 38。
        repo.refresh(at(2027, 1, 10, 9, 0))
        val bills = db.creditBillDao().getByAccount(hua)
        assertEquals(1, bills.size)
        val bill = bills.single()
        assertEquals(3800L, bill.billAmountCents)
        assertEquals(3800L, bill.paidCents)
        assertEquals(CreditBillStatus.PAID.name, bill.status)
        p = product(hua)
        assertEquals(0L, p.debtCents)
        assertEquals(0L, p.obligationCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(0L, p.unallocatedCents)
        assertEquals(0L, p.deltaCents)
        assertTrue(p.dataComplete)
        assertTrue(db.creditAllocationDao().getActive().filter { it.kind == RepaymentAllocationKind.UNALLOCATED.name }.isEmpty())
        assertTrue(db.creditAllocationDao().getActive().any { it.kind == RepaymentAllocationKind.BILL.name && it.billId == bill.id && it.amountCents == 3800L })
        ov = repo.monthlyCreditOverview(hua, at(2027, 1, 10, 9, 0))!!
        assertTrue(ov.predicted.isEmpty())
        assertEquals(0L, ov.currentDueCents)
        assertEquals(0L, ov.nextDueCents)
        // 再次 refresh 幂等。
        val txCount = db.transactionDao().getAll().size
        repo.refresh(at(2027, 1, 10, 10, 0))
        assertEquals(1, db.creditBillDao().getByAccount(hua).size)
        assertEquals(txCount, db.transactionDao().getAll().size)
    }

    @Test
    fun shortMonthAndCrossYearAutoIssueDatesAndRestartIdempotent() = runBlocking {
        // 跨年：12 月消费、还款日 10 → 1 月 10 日；短月：1 月消费、还款日 31 → 2 月 28 日。
        val mt = createProduct("美团月付", CreditProductType.MEITUAN, 31, base)
        // 2027-01 消费 → 预测 2027-02-28（短月取月末）。
        val pay = n(
            "com.sankuai.meituan", "mt-pay-loop-1", "美团",
            "您已使用美团月付支付¥20.00", at(2027, 1, 15, 12, 0)
        )
        assertEquals("created", repo.recordCapturedNotification(pay).kind)
        var ov = repo.monthlyCreditOverview(mt, at(2027, 1, 15, 12, 0))!!
        assertEquals(1, ov.predicted.size)
        assertEquals(epoch(2027, 2, 28), ov.predicted.single().dueEpochDay)
        assertEquals(2000L, ov.predicted.single().amountCents)
        assertEquals(epoch(2027, 2, 28), ov.nextDueEpochDay)

        // 2/27 未到期：不出账、仍显示预计。
        repo.refresh(at(2027, 2, 27, 9, 0))
        assertTrue(db.creditBillDao().getByAccount(mt).isEmpty())
        assertTrue(repo.monthlyCreditOverview(mt, at(2027, 2, 27, 9, 0))!!.predicted.isNotEmpty())

        // 2/28 到期：自动出账到 2/28。
        repo.refresh(at(2027, 2, 28, 9, 0))
        val bills = db.creditBillDao().getByAccount(mt)
        assertEquals(1, bills.size)
        assertEquals(epoch(2027, 2, 28), bills.single().dueDate)
        assertEquals(2000L, bills.single().billAmountCents)
        assertEquals(0L, bills.single().paidCents)
        val p = product(mt)
        assertEquals(2000L, p.debtCents)
        assertEquals(0L, p.unbilledCents)
        assertEquals(2000L, p.obligationCents)
        assertTrue(repo.monthlyCreditOverview(mt, at(2027, 2, 28, 9, 0))!!.predicted.isEmpty())
        // 再次 refresh/重启不重复出账。
        val repo2 = MonertiaRepository(db, zone)
        repo2.refresh(at(2027, 2, 28, 10, 0))
        assertEquals(1, db.creditBillDao().getByAccount(mt).size)
        assertEquals(2000L, db.creditBillDao().getByAccount(mt).single().billAmountCents)
    }

    @Test
    fun futureSmsPostTimeIsClampedSoRepaymentIsVisibleImmediatelyWithoutFalseDelta() = runBlocking {
        // discovery F5 实测场景：短信时间戳(postTime) 比 receivedAt 晚 ~0.6s。
        // 修复前：还款被记在 receivedAt 之后，紧随的 refresh(receivedAt) 不计该笔 → debt=36、A=20、
        // 未出账=36 → Δ=+20，首页首帧弹出“待核账户：花呗（待核差额 ¥20.00）”且参考额度按 INCOMPLETE 口径抖动。
        // 修复后：takenAt=min(postTime, receivedAt)，还款在首帧即计入，Δ=0、无待核。
        val hua = createProduct("花呗", CreditProductType.HUABEI, 8, base)
        val pay = n(
            "com.eg.android.AlipayGphone", "ali-hb-future-post", "支付宝",
            "花呗消费提醒：您已使用花呗支付¥36.00", t0
        )
        assertEquals("created", repo.recordCapturedNotification(pay).kind)
        assertEquals(3600L, product(hua).unbilledCents)

        val post = at(2026, 12, 16, 12, 1) + 400L
        val received = post - 600L
        val repay = CapturedNotification(
            packageName = "sms", notificationKey = "sms:future-post:$post",
            postTime = post, receivedAt = received,
            title = "银行/运营商短信 工商银行",
            text = "【工商银行】您的花呗还款成功，金额20.00元。",
            source = CaptureSource.SMS
        )
        val o = repo.recordCapturedNotification(repay)
        assertEquals("created", o.kind)
        val tx = db.transactionDao().getById(o.txId!!)!!
        assertEquals(TxType.REPAYMENT.name, tx.type)
        assertEquals("未来时间戳夹紧到收到时刻", received, tx.occurredAt)

        val p = product(hua)
        assertEquals("还款后债务=36-20", 1600L, p.debtCents)
        assertEquals("未出账仍为 36", 3600L, p.unbilledCents)
        assertEquals("多还的 20 形成未分配信用 A", 2000L, p.unallocatedCents)
        assertEquals("首帧即无待核差额", 0L, p.deltaCents)
        assertTrue("首帧资料完整、不触发待核提示", p.dataComplete)
        // 不重复记账、不生成账单（尚未到还款日）。
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.REPAYMENT.name })
        assertTrue(db.creditBillDao().getByAccount(hua).isEmpty())
        // 后续正常刷新（真实时钟）仍一致。
        repo.refresh(at(2026, 12, 17, 9, 0))
        val p2 = product(hua)
        assertEquals(1600L, p2.debtCents)
        assertEquals(0L, p2.deltaCents)
        assertTrue(p2.dataComplete)
    }
}
