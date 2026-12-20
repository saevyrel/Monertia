package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.AccountKind
import com.monertia.core.model.TxSource
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.NotificationRecordStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarrierBillRepositoryTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private var now: Long = 0L

    @Before
    fun setUp() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, MonertiaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MonertiaRepository(db)
        now = 1_735_000_000_000L
        repo.onboard(
            OnboardingConfig(
                cashBalances = mapOf(MonertiaRepository.CASH_WECHAT to 100_000L),
                creditOutstanding = emptyMap(),
                supportDays = 30,
                now = now
            )
        )
        repo.refresh(now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun carrierMonthlyBillsCreateZeroPendingZeroTxAndKeepLedgerUnchanged() = runBlocking {
        val beforeBalance = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents
        val beforeAvailable = repo.dashboard.value.budget!!.availableCents
        val beforeTxCount = db.transactionDao().getAll().size
        val beforePendingCount = db.pendingDao().getAll().size

        val bills = listOf(
            CapturedNotification(
                packageName = "10086", notificationKey = "cb-1", postTime = now + 1000, receivedAt = now + 1050,
                title = "中国移动", text = "【中国移动】本月账单已出，当月消费汇总128.50元，应缴128.50元，请及时缴费。",
                source = CaptureSource.SMS
            ),
            CapturedNotification(
                packageName = "10010", notificationKey = "cb-2", postTime = now + 2000, receivedAt = now + 2050,
                title = "中国联通", text = "【中国联通】您的11月月度账单已出，套餐费89.00元，月租19.00元，待缴108.00元。",
                source = CaptureSource.SMS
            ),
            CapturedNotification(
                packageName = "10000", notificationKey = "cb-3", postTime = now + 3000, receivedAt = now + 3050,
                title = "中国电信", text = "【中国电信】您本账期通信费76.40元，费用明细及账户账单金额请登录App核对。",
                source = CaptureSource.SMS
            )
        )

        for (b in bills) {
            val outcome = repo.recordCapturedNotification(b)
            assertEquals("ignored", outcome.kind)
            assertNull(outcome.txId)
            assertNull(outcome.pendingId)
            assertNotNull(outcome.notificationId)
            val saved = db.notificationDao().getById(outcome.notificationId!!)
            assertNotNull(saved)
            assertEquals(NotificationRecordStatus.IGNORED.name, saved!!.status)
        }

        repo.refresh(now + 4000)
        assertEquals(beforeTxCount, db.transactionDao().getAll().size)
        assertEquals(beforePendingCount, db.pendingDao().getAll().size)
        assertEquals(beforeBalance, repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents)
        assertEquals(beforeAvailable, repo.dashboard.value.budget!!.availableCents)
    }

    @Test
    fun carrierTopupDoesNotCreateIncomeOrExpenseAndRealWechatPaymentStillAutoPosts() = runBlocking {
        val beforeBalance = repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents

        // 运营商充值成功单独到达：仅作为 EVIDENCE_ONLY 保留，不增加收入/支出
        val topup = CapturedNotification(
            packageName = "10086", notificationKey = "top-1", postTime = now + 1000, receivedAt = now + 1050,
            title = "中国移动", text = "【中国移动】尊敬的用户，您的话费充值成功，交费金额50.00元已到账。",
            source = CaptureSource.SMS
        )
        val topupOutcome = repo.recordCapturedNotification(topup)
        assertEquals("ignored", topupOutcome.kind)
        assertNull(topupOutcome.txId)
        assertNull(topupOutcome.pendingId)
        assertEquals(NotificationRecordStatus.EVIDENCE_ONLY.name, db.notificationDao().getById(topupOutcome.notificationId!!)!!.status)
        repo.refresh(now + 1500)
        assertEquals(beforeBalance, repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents)

        // 混合场景（先单独到达）：强完成态带描述性词（通信费/费用明细）仍保留为 EVIDENCE_ONLY，不误忽略也不独立入账
        val mixedTopup = CapturedNotification(
            packageName = "10086", notificationKey = "top-mix-1", postTime = now + 1200, receivedAt = now + 1250,
            title = "中国移动", text = "【中国移动】通信费充值成功，费用明细如下：充值金额50.00元。",
            source = CaptureSource.SMS
        )
        val mixedStandalone = repo.recordCapturedNotification(mixedTopup)
        assertEquals("ignored", mixedStandalone.kind)
        assertNull(mixedStandalone.txId)
        assertNull(mixedStandalone.pendingId)
        assertEquals(
            NotificationRecordStatus.EVIDENCE_ONLY.name,
            db.notificationDao().getById(mixedStandalone.notificationId!!)!!.status
        )
        repo.refresh(now + 1600)
        assertEquals(beforeBalance, repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents)

        // 真实微信支付（收款方含“中国移动话费账单”）：仍应自动入账
        val wxPay = CapturedNotification(
            packageName = "com.tencent.mm", notificationKey = "wx-carrier-1", postTime = now + 2000, receivedAt = now + 2050,
            title = "微信支付", text = "已支付¥50.00，收款方：中国移动话费账单",
            source = CaptureSource.NOTIFICATION
        )
        val wxOutcome = repo.recordCapturedNotification(wxPay)
        assertEquals("created", wxOutcome.kind)
        assertNotNull(wxOutcome.txId)
        val tx = db.transactionDao().getById(wxOutcome.txId!!)
        assertNotNull(tx)
        assertEquals(TxSource.AUTO.name, tx!!.source)
        assertEquals(5000L, tx.amountCents)
        repo.refresh(now + 2500)
        assertEquals(beforeBalance - 5000L, repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents)
        assertTrue(db.pendingDao().getAll().isEmpty())

        // 混合场景（真实微信支付后到达）：可作为中性证据关联到既有交易，不产生第二笔交易或额外扣款
        val mixedAfter = CapturedNotification(
            packageName = "10086", notificationKey = "top-mix-2", postTime = now + 3000, receivedAt = now + 3050,
            title = "中国移动", text = "【中国移动】通信费充值成功，费用明细如下：充值金额50.00元。",
            source = CaptureSource.SMS
        )
        val linkedOutcome = repo.recordCapturedNotification(mixedAfter)
        assertEquals("linked", linkedOutcome.kind)
        assertEquals(wxOutcome.txId, linkedOutcome.txId)
        assertNull(linkedOutcome.pendingId)
        assertEquals(1, db.transactionDao().getAll().size)
        repo.refresh(now + 3500)
        assertEquals(beforeBalance - 5000L, repo.dashboard.value.accountViews.first { it.kind == AccountKind.CASH }.balanceCents)
        assertTrue(db.pendingDao().getAll().isEmpty())
    }
}
