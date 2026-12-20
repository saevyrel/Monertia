package com.monertia.app.data

import kotlinx.coroutines.flow.first
import com.monertia.app.data.scan.*

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.PendingEventEntity
import com.monertia.app.service.CaptureListenerService
import com.monertia.core.model.AccountKind
import com.monertia.core.model.FundingStatus
import com.monertia.core.model.TxType
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.NotificationPlatform
import com.monertia.core.notification.PlatformGroup
import com.monertia.app.service.buildSmsCaptured
import com.monertia.core.notification.NotificationParser
import com.monertia.core.notification.NotificationPayload
import com.monertia.core.notification.NotificationRecordStatus
import com.monertia.core.notification.ParsedKind
import com.monertia.core.notification.PendingClassification
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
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
import java.time.ZoneId

/**
 * M6 真机反馈场景的仓库级（Robolectric + Room）回归测试：
 * - 场景 A：银行卡 → 微信零钱充值 ¥133.60：钱包“零钱充值成功，已到账”不再记收入，只建 SELF_TRANSFER 待确认；
 *   随后银行“财付通快捷支付转出”只作为佐证附加到同一待确认，不自动记支出；用户确认后生成一笔内部转账；
 * - 场景 B：OpenCode 自动续费 ¥67.49（扣费凭证/自动续费/零钱）：金额在正文或只在 BIG_TEXT 都只记一次支出；
 *   缺金额时进入待确认并在通知内容更新后补金额；重复投递不重复入账；
 * - 普通微信支付仍自动入账；银行先到/钱包后到时只保留原自动支出 + 内部划转待确认（由账本「账务纠正」合并）；
 * - 采集诊断 captureDiagnostics：脱敏、pending/tx 归属、结果说明；
 * - 采集 payload：EXTRA_TITLE_BIG/BIG_TEXT/SUB_TEXT/SUMMARY_TEXT/TEXT_LINES/MESSAGES 全部提取并合并。
 *
 * 注意：所有通知文本均为**根据用户截图/OCR 字段结构构造成的模拟样例**，不是用户真机原始通知全文。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6CaptureFlowTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var base: Long = 0L
    private var wechatId: Long = 0L
    private var bankId: Long = 0L

    /** 模拟微信支付“扣费凭证”详情被折叠进大文本后的字段形状（构造样例，非真实原文）。 */
    private val openCodeReceiptDetail =
        "扣费凭证 扣费金额 67.49 标价 10.00美元 汇率 1美元=6.749935人民币 " +
            "扣费服务 OpenCode Go/Go Plus 微信自动续费 扣费内容 OpenCode-online-STRIPE " +
            "支付方式 零钱 扣费时间 2026-12-16 11:59:26 备注 你的扣费服务已扣费成功，轻触本消息可查看账单详情"

    /** 模拟银行“向财付通快捷支付转出”的扣款腿短信（构造样例，非真实短信原文）。 */
    private val bankTenpayDebitText =
        "【招商银行】您尾号1234的储蓄卡12月16日11:57向财付通快捷支付转出133.60元，余额5,000.00元。"

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MonertiaRepository(db, zone)
        // 初始快照放在 5 分钟前，通知/交易发生在快照之后、当前时间之前（保证计入“今天”且被账本统计）
        base = System.currentTimeMillis() - 300_000L
        repo.onboard(
            OnboardingConfig(
                cashBalances = mapOf(
                    MonertiaRepository.CASH_WECHAT to 100_000L,
                    MonertiaRepository.CASH_ALIPAY to 50_000L,
                    MonertiaRepository.CASH_BANK to 500_000L,
                    MonertiaRepository.CASH_CASH to 10_000L
                ),
                creditOutstanding = emptyMap(),
                supportDays = 10,
                now = base
            )
        )
        repo.refresh()
        wechatId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }.id
        bankId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_BANK }.id
    }

    @Test fun ignoredIncomingTransferStillNeedsClaimButOutgoingNeverDoes() = runBlocking {
        val incoming = n("com.tencent.mm", "in", "微信支付", "测试账户向你转账36.23元请收款", base + 2000)
        val outgoing = n("com.tencent.mm", "out", "微信支付", "已向测试账户转账18.00元", base + 5000)
        val id = requireNotNull(repo.recordCapturedNotification(incoming).pendingId)
        val sent = requireNotNull(repo.recordCapturedNotification(outgoing).pendingId)
        val initial = budget().cashCents
        val command = PendingConfirmRequest(3623, PendingClassification.INCOME, cashAccountId = wechatId)
        repo.dismissPending(id)
        repo.dismissPending(sent)
        repo.reopenPending(id)
        repo.reopenPending(sent)
        assertEquals("WAITING_FOR_CLAIM", db.pendingDao().getById(id)?.status)
        assertEquals("WAITING_FOR_CLASSIFICATION", db.pendingDao().getById(sent)?.status)
        assertTrue(runCatching { repo.reopenPending(id) }.isFailure)
        assertTrue(runCatching { repo.confirmPending(id, command) }.isFailure)
        assertEquals(initial, budget().cashCents)
        assertTrue(db.transactionDao().getAll().isEmpty())
        repo.markPendingClaimed(id)
        assertNotNull(db.pendingDao().getById(id)?.claimedAt)
        assertEquals(initial, budget().cashCents)
        repo.dismissPending(id)
        // Old databases retained the claim audit but did not populate claimedAt.
        db.pendingDao().update(db.pendingDao().getById(id)!!.copy(claimedAt = null))
        repo.reopenPending(id)
        assertEquals("WAITING_FOR_CLASSIFICATION", db.pendingDao().getById(id)?.status)
        assertEquals(repo.confirmPending(id, command), repo.confirmPending(id, command))
        assertEquals(initial + 3623L, budget().cashCents)
        assertTrue(runCatching { repo.reopenPending(id) }.isFailure)
    }

    @Test fun missingAmountMustReviewTheTypedValueAndCanLinkWithoutNewSpending() = runBlocking {
        val notice = n("com.tencent.mm", "no-amount", "微信支付",
            "你的扣费服务已扣费成功，轻触本消息可查看账单详情", base + 60000)
        val id = requireNotNull(repo.recordCapturedNotification(notice).pendingId)
        val original = repo.addManualExpense(2800, wechatId, notice.postTime)
        val initial = budget().cashCents
        val blank = repo.previewPendingReview(id)
        val draft = PendingConfirmRequest(2800, PendingClassification.EXPENSE, cashAccountId = wechatId)
        assertTrue(runCatching { repo.confirmPending(id, draft, blank) }.isFailure)
        val check = repo.previewPendingReview(id, 2800)
        assertEquals(original, check.candidates.single().id)
        assertTrue(check.canLink)
        repo.linkPendingReview(check, original)
        assertEquals(2800L, db.pendingDao().getById(id)?.knownAmountCents)
        assertEquals(original, db.pendingDao().getById(id)?.resolvedTxId)
        assertEquals(initial, budget().cashCents)
        assertEquals(1, db.transactionDao().getAll().size)
        assertTrue(runCatching { repo.linkPendingReview(check, original) }.isFailure)
    }

    @Test fun changedAmountMustNotAttachContradictoryEvidenceOrUseAnArchivedAccount() = runBlocking {
        val id = openReviewNotice()
        val other = repo.addManualExpense(700, bankId, missed().postTime)
        val snapshot = repo.previewPendingReview(id, 700)
        assertFalse(snapshot.canLink)
        assertEquals(other, snapshot.candidates.single().id)
        assertTrue(runCatching { repo.linkPendingReview(snapshot, other) }.isFailure)
        val original = repo.previewPendingReview(id)
        val request = PendingConfirmRequest(700, PendingClassification.EXPENSE, cashAccountId = wechatId)
        assertTrue(runCatching { repo.confirmPending(id, request, original) }.isFailure)
        db.accountDao().update(db.accountDao().getById(wechatId)!!.copy(archived = true))
        assertTrue(runCatching { repo.confirmPending(id, request, snapshot) }.isFailure)
        assertNull(db.pendingDao().getById(id)?.resolvedTxId)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    private suspend fun reviewEntry(kind: PendingKind, direction: DirectionHint, amount: Long,
        tx: Long? = null) = db.pendingDao().insert(PendingEventEntity(
        kind = kind.name, directionHint = direction.name, status = "READY_TO_CONFIRM",
        title = "核对", text = "", sourcePackage = "test", knownAmountCents = amount,
        relatedTxId = tx, suggestedAccountId = bankId, occurredAt = base + 140000, discoveredAt = base + 140000
    ))

    @Test fun refundSelectsOneOriginalAndRechecksTheRemainingLimit() = runBlocking {
        val first = repo.addManualExpense(2800, wechatId, base + 1000)
        val second = repo.addManualExpense(2800, bankId, base + 6000)
        repo.addManualExpense(1600, bankId, base + 150000)
        val id = reviewEntry(PendingKind.AMBIGUOUS_MATCH, DirectionHint.REFUND, 1600)
        val options = repo.pendingRefundOptions(id)
        assertEquals(listOf(second, first), options.map { it.id })
        val selected = options.last()
        val command = PendingConfirmRequest(1600, PendingClassification.REFUND, refundTarget = selected)
        val snap = repo.previewPendingReview(id)
        repo.refundTransaction(first, 600, base + 8000, now = System.currentTimeMillis())
        assertEquals(653400L, budget().cashCents)
        assertTrue(runCatching { repo.confirmPending(id, command, snap) }.isFailure)
        assertNull(db.pendingDao().getById(id)?.resolvedTxId)
        val fresh = repo.pendingRefundOptions(id).last()
        assertEquals(2200L, fresh.remainingCents)
        val before = budget().cashCents
        val refund = repo.confirmPending(id, command.copy(refundTarget = fresh), snap)
        assertEquals(wechatId, db.transactionDao().getById(refund)?.fundingAccountId)
        assertEquals(first, db.transactionDao().getById(refund)?.refundOfTxId)
        assertEquals(before + 1600, budget().cashCents)
        assertEquals(600, repo.m5RefundableCents(first))
        assertEquals(2800, repo.m5RefundableCents(second))
        repo.reverseTransaction(refund, "撤销核对退款")
        assertEquals(before, budget().cashCents)
        assertEquals(2200, repo.m5RefundableCents(first))
    }

    @Test fun fundingReviewCannotCreateAnotherExpenseOrMoveAcrossACalibration() = runBlocking {
        val tx = repo.addManualExpense(3800, wechatId, base + 5000)
        val id = reviewEntry(PendingKind.FUNDING_RECLASS, DirectionHint.EXPENSE, 3800, tx)
        val view = repo.previewFundingReview(id)
        val request = PendingConfirmRequest(3800, PendingClassification.EXPENSE, cashAccountId = bankId)
        assertTrue(runCatching { repo.confirmPending(id, request) }.isFailure)
        val initial = budget().cashCents
        val bank = db.snapshotDao().getAll().first { it.accountId == bankId }
        db.snapshotDao().insert(bank.copy(id = 0, asOf = base + 9000))
        assertTrue(runCatching { repo.confirmFundingReclass(id, targetId = bankId, expected = view) }.isFailure)
        assertEquals(wechatId, db.transactionDao().postingsFor(tx).single().accountId)
        assertEquals("READY_TO_CONFIRM", db.pendingDao().getById(id)?.status)
        repo.confirmFundingReclass(id, targetId = wechatId, expected = view)
        assertEquals(tx, db.pendingDao().getById(id)?.resolvedTxId)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(initial, budget().cashCents)
        assertTrue(runCatching { repo.confirmFundingReclass(id) }.isFailure)
    }

    @Test fun fundingReviewMovesExactlyOnePostingAndRejectsAStaleOrDismissedTarget() = runBlocking {
        val tx = repo.addManualExpense(3800, wechatId, base + 5000)
        val id = reviewEntry(PendingKind.FUNDING_RECLASS, DirectionHint.EXPENSE, 3800, tx)
        val original = repo.previewFundingReview(id)
        val before = budget().cashCents
        db.transactionDao().update(original.transaction.copy(merchant = "测试"))
        assertTrue(runCatching { repo.confirmFundingReclass(id, expected = original) }.isFailure)
        val current = repo.previewFundingReview(id)
        repo.dismissPending(id)
        assertTrue(runCatching { repo.confirmFundingReclass(id, expected = current) }.isFailure)
        repo.reopenPending(id)
        repo.confirmFundingReclass(id, expected = repo.previewFundingReview(id))
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(bankId, db.transactionDao().postingsFor(tx).single().accountId)
        assertEquals(before, budget().cashCents)
    }

    @Test fun platformHistorySurvivesMoreThanSixtyNewerNotifications() = runBlocking {
        val captured = n("com.jd.jrapp", "one", "京东金融", "已支付¥14.21", base + 1)
        val original = repo.recordCapturedNotification(captured)
        val row = db.notificationDao().getById(original.notificationId!!)!!
        for (i in 1..61) {
            db.notificationDao().insert(row.copy(id = 0, packageName = "com.xunmeng.pinduoduo",
                receivedAt = base + 100, fingerprint = "p$i", deliveryKey = "d$i",
                status = if (i == 61) "PENDING" else "IGNORED"))
        }
        val history = repo.platformHistory().first()
        assertEquals(captured.receivedAt, history[com.monertia.core.notification.NotificationPlatform.JD_FINANCE]?.first)
        assertEquals("PENDING", history[com.monertia.core.notification.NotificationPlatform.PDD]?.second?.name)
        assertEquals(2, history.size)
    }

    @Test
    fun sameKeyOppositeTransfersRemainSeparateAndNeverAutoPost() = runBlocking {
        val sent = n("com.tencent.mm", "shared", "微信支付", "已向测试账户转账36.23元", base + 1000)
        val received = n("com.tencent.mm", "shared", "微信支付", "测试账户向你转账36.23元请收款", base + 2000)
        repo.recordCapturedNotification(sent)
        repo.recordCapturedNotification(received)
        repo.recordCapturedNotification(sent)
        val pending = db.pendingDao().getAll()
        assertEquals(2, pending.size)
        val outgoing = pending.single { it.text.contains("已向") }
        val incoming = pending.single { it.text.contains("请收款") }
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION.name, outgoing.status)
        assertEquals(PendingStatus.WAITING_FOR_CLAIM.name, incoming.status)
        assertTrue(pending.all { it.knownAmountCents == 3623L })
        assertTrue(db.transactionDao().getAll().isEmpty())
    }

    @Test
    fun sentAmountUpdateSkipsClaimButDoesNotCreateSecondPending() = runBlocking {
        repo.recordCapturedNotification(n("com.tencent.mm", "sender", "微信支付", "已向测试商家转账", base + 1000))
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT.name, db.pendingDao().getAll().single().status)
        val update = n("com.tencent.mm", "sender", "微信支付", "已向测试商家转账12.34元", base + 2000)
        repo.recordCapturedNotification(update)
        repo.recordCapturedNotification(update)
        val only = db.pendingDao().getAll().single()
        assertEquals(1234L, only.knownAmountCents)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION.name, only.status)
        assertTrue(db.transactionDao().getAll().isEmpty())
    }

    @Test
    fun genericTransferCanBeClarifiedAsOutgoingWithoutAClaim() = runBlocking {
        repo.recordCapturedNotification(n("com.tencent.mm", "expand", "微信支付", "微信转账", base + 1000))
        assertEquals(PendingStatus.WAITING_FOR_CLAIM.name, db.pendingDao().getAll().single().status)
        repo.recordCapturedNotification(n("com.tencent.mm", "expand", "微信支付", "微信转账", base + 2000,
            bigText = "已向测试账户转账18.00元"))
        val event = db.pendingDao().getAll().single()
        assertEquals(1800L, event.knownAmountCents)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION.name, event.status)
        assertTrue(event.text.contains("已向"))
        assertNull(event.claimedAt)
    }

    @Test
    fun reverseOrderAndSameTimestampKeepTwoDirectionsAndOneInternalTransfer() = runBlocking {
        val stamp = base + 2000
        repo.recordCapturedNotification(n("com.tencent.mm", "both", "微信支付", "测试账户已向你转账9.80元请收款", stamp))
        repo.recordCapturedNotification(n("com.tencent.mm", "both", "微信支付", "已向测试账户转账9.80元", stamp))
        val events = db.pendingDao().getAll()
        assertEquals(2, events.size)
        val from = events.single { it.status == PendingStatus.WAITING_FOR_CLASSIFICATION.name }
        val cash = budget().cashCents
        val spent = budget().m6TodaySpentCents
        repo.confirmPending(from.id, PendingConfirmRequest(classification = PendingClassification.INTERNAL_TRANSFER,
            fromCashAccountId = wechatId, toCashAccountId = bankId))
        assertEquals(TxType.TRANSFER.name, db.transactionDao().getAll().single().type)
        assertEquals(cash, budget().cashCents)
        assertEquals(spent, budget().m6TodaySpentCents)
        assertEquals(1, db.pendingDao().getAll().count { it.status == PendingStatus.WAITING_FOR_CLAIM.name })
    }

    @Test
    fun wechatContactTemplatesAndReusedChatSlot() = runBlocking {
        fun msg(key: String, body: String, time: Long) = n("com.tencent.mm", key, "测试联系人", body, base + time)
        repo.recordCapturedNotification(msg("chat", "晚上好", 1000))
        val red = msg("chat", "[微信红包]恭喜发财", 2000)
        repo.recordCapturedNotification(red)
        repo.recordCapturedNotification(red)
        val chat = repo.recordCapturedNotification(msg("chat", "晚饭花了96元", 2100))
        assertEquals("ignored", chat.kind)
        val last = db.notificationDao().findByNotificationKey("chat", "com.tencent.mm")!!
        assertEquals(PendingKind.WECHAT_RED_PACKET.name, last.pendingKind)
        assertTrue(last.text.contains("恭喜发财"))
        repo.recordCapturedNotification(msg("plain", "微信红包", 3000))
        repo.recordCapturedNotification(msg("plain", "测试联系人向你转账29.50元请收款", 4000))
        repo.recordCapturedNotification(msg("plain", "[微信红包]恭喜发财", 5000))
        val events = db.pendingDao().getAll()
        assertEquals(4, events.size)
        assertEquals(3, events.count { it.kind == PendingKind.WECHAT_RED_PACKET.name })
        assertEquals(2950L, events.single { it.kind == PendingKind.WECHAT_TRANSFER_PENDING.name }.knownAmountCents)
        assertTrue(events.all { it.status == PendingStatus.WAITING_FOR_CLAIM.name })
        assertTrue(db.transactionDao().getAll().isEmpty())
    }

    @Test
    fun chatAndMarketingAreNotPaymentCards() = runBlocking {
        listOf("周末给你转账", "怎么发微信红包", "双十二红包雨，满减优惠", "我晚点给你转账20元").forEachIndexed { i, body ->
            val item = n("com.tencent.mm", "talk$i", "同学", body, base + i)
            assertEquals(ParsedKind.IGNORED, NotificationParser().parse(item).kind)
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun n(
        pkg: String,
        key: String,
        title: String,
        text: String,
        postTime: Long,
        source: CaptureSource = CaptureSource.NOTIFICATION,
        subText: String? = null,
        titleBig: String? = null,
        bigText: String? = null,
        summaryText: String? = null,
        textLines: List<String> = emptyList()
    ): CapturedNotification = CapturedNotification(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        receivedAt = postTime + 20,
        title = title,
        text = text,
        subText = subText,
        source = source,
        titleBig = titleBig,
        bigText = bigText,
        summaryText = summaryText,
        textLines = textLines
    )

    private fun budget() = repo.dashboard.value.budget!!

    // ============================================================ 场景 A：零钱充值 + 银行快捷支付

    @Test
    fun topupWalletNoticeCreatesPendingThenBankNoticeAttachesThenUserConfirmsTransfer() = runBlocking {
        val before = budget()
        val walletPost = base + 60_000L
        val wallet = n("com.tencent.mm", "wx-topup-1", "微信支付", "零钱充值成功，已到账¥133.60", walletPost)

        // 1) 钱包“零钱充值成功，已到账”：旧逻辑因“到账”自动记收入；现在只建内部划转待确认
        val outWallet = repo.recordCapturedNotification(wallet)
        assertEquals("pending", outWallet.kind)
        assertNotNull(outWallet.pendingId)
        assertNull("不得自动创建收入/支出交易", outWallet.txId)
        assertEquals("账本不得新增交易", 0, db.transactionDao().getAll().size)

        val pending = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, pending.status)
        assertEquals(13360L, pending.amountCents)
        assertEquals(1, pending.evidenceCount)
        assertEquals(DirectionHint.TRANSFER, pending.directionHint)
        assertEquals("微信零钱", pending.counterparty)
        assertTrue("待确认说明应提示内部划转/不计收支: ${pending.note}", pending.note.contains("内部划转"))
        assertTrue(pending.note.contains("账务纠正"))

        val afterWallet = budget()
        assertEquals(before.cashCents, afterWallet.cashCents)
        assertEquals(before.availableCents, afterWallet.availableCents)
        assertEquals(before.spentCents, afterWallet.spentCents)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.INCOME.name })

        // 2) 约 1 分钟后银行“财付通快捷支付转出”到达：只作佐证附加，不自动记支出
        val bankPost = base + 120_000L
        val bank = n(
            "sms", "sms-bank-topup-1", "银行/运营商短信 95555", bankTenpayDebitText,
            bankPost, source = CaptureSource.SMS
        )
        val outBank = repo.recordCapturedNotification(bank)
        assertEquals("attached_evidence", outBank.kind)
        assertEquals(outWallet.pendingId, outBank.pendingId)
        assertNull(outBank.txId)
        assertEquals("银行通知不得自动生成支出交易", 0, db.transactionDao().getAll().size)

        val pending2 = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals(2, pending2.evidenceCount)
        assertEquals(13360L, pending2.amountCents)
        assertTrue("应记录关联的佐证通知: ${pending2.note}", pending2.note.contains("已关联佐证通知"))
        assertTrue(pending2.note.contains("银行短信"))
        assertTrue(pending2.note.contains("#${outBank.notificationId}"))

        val bankRecord = db.notificationDao().getById(outBank.notificationId!!)!!
        assertEquals(NotificationRecordStatus.EVIDENCE_ONLY.name, bankRecord.status)
        assertNull("佐证通知在确认前不挂交易", bankRecord.linkedTxId)

        // 3) 用户确认：内部转账（银行卡 → 微信零钱），现金总额/今日已用/可用不变
        val txId = repo.confirmPending(
            pending2.id,
            PendingConfirmRequest(
                classification = PendingClassification.INTERNAL_TRANSFER,
                fromCashAccountId = bankId,
                toCashAccountId = wechatId,
                note = "零钱充值"
            )
        )
        val txs = db.transactionDao().getAll()
        assertEquals("只应有一笔内部转账交易", 1, txs.size)
        val tx = txs.single()
        assertEquals(txId, tx.id)
        assertEquals(TxType.TRANSFER.name, tx.type)
        assertEquals(13360L, tx.amountCents)
        assertEquals(walletPost, tx.occurredAt)
        val postings = db.transactionDao().postingsFor(txId).associate { it.accountId to it.amountCents }
        assertEquals(-13360L, postings[bankId])
        assertEquals(13360L, postings[wechatId])

        val afterConfirm = budget()
        assertEquals("内部转账不改变现金总额", before.cashCents, afterConfirm.cashCents)
        assertEquals("内部转账不改变可用资金", before.availableCents, afterConfirm.availableCents)
        assertEquals("内部转账不计入今日支出", before.spentCents, afterConfirm.spentCents)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.INCOME.name || it.type == TxType.EXPENSE_CASH.name || it.type == TxType.EXPENSE_CREDIT.name })

        // 4) 证据链：原始钱包通知 LINKED；银行佐证通知 EVIDENCE_ONLY 但挂到同一交易；tx_sources 两条
        val notifs = db.notificationDao().getAll()
        val walletRecord = notifs.first { it.notificationKey == "wx-topup-1" }
        val bankRecordAfter = notifs.first { it.notificationKey == "sms-bank-topup-1" }
        assertEquals(NotificationRecordStatus.LINKED.name, walletRecord.status)
        assertEquals(txId, walletRecord.linkedTxId)
        assertEquals(NotificationRecordStatus.EVIDENCE_ONLY.name, bankRecordAfter.status)
        assertEquals(txId, bankRecordAfter.linkedTxId)
        val sources = db.txSourceDao().getForTx(txId)
        assertEquals(2, sources.size)
        // 原始钱包通知由用户确认入账（MANUAL）；附加的银行佐证通知按渠道补 BANK_SMS 来源
        assertEquals(setOf("MANUAL", "BANK_SMS"), sources.map { it.role }.toSet())
        assertEquals(
            setOf(outWallet.notificationId, outBank.notificationId),
            sources.mapNotNull { it.notificationId }.toSet()
        )

        // 5) 待确认关闭，历史可见
        assertTrue(repo.dashboard.value.pending.none { it.kind == PendingKind.SELF_TRANSFER })
        val hist = repo.dashboard.value.pendingHistory.single { it.id == pending2.id }
        assertEquals(PendingStatus.CONFIRMED, hist.status)
        // PendingView 不含 resolvedTxId，直接核对持久化行上的 resolvedTxId（确认交易 id）
        assertEquals(txId, db.pendingDao().getById(pending2.id)!!.resolvedTxId)
        assertNull("不自动创建任何收入", txs.firstOrNull { it.type == TxType.INCOME.name })

        // 6) 采集诊断：两条通知都归属同一 pending / 最终 tx；原文脱敏
        val diag = repo.captureDiagnostics(10)
        assertEquals(2, diag.size)
        val dw = diag.first { it.notificationId == outWallet.notificationId }
        val dbk = diag.first { it.notificationId == outBank.notificationId }
        assertEquals(pending2.id, dw.pendingId)
        assertEquals(txId, dw.txId)
        assertEquals("SELF_TRANSFER", dw.pendingKind)
        assertEquals(13360L, dw.amountCents)
        assertTrue(dw.outcome.contains("已入账") || dw.outcome.contains("关联交易"))
        assertEquals(pending2.id, dbk.pendingId)
        assertEquals(txId, dbk.txId)
        assertEquals("EXPENSE", dbk.directionHint)
        assertEquals("BANK_SMS", dbk.evidenceType)
        assertTrue("佐证通知结果应体现关联: ${dbk.outcome}", dbk.outcome.contains("证据") || dbk.outcome.contains("佐证"))
        assertTrue("应保留支付通道语义便于诊断: ${dbk.textMasked}", dbk.textMasked.contains("财付通"))
        assertFalse("金额必须脱敏: ${dbk.textMasked}", dbk.textMasked.contains("133.60"))
        assertFalse("卡号尾号必须脱敏: ${dbk.textMasked}", dbk.textMasked.contains("1234"))
        assertFalse("余额数字必须脱敏: ${dbk.textMasked}", dbk.textMasked.contains("5,000.00"))
    }

    @Test
    fun bankNoticeArrivesFirstThenWalletTopupKeepsSingleExpenseAndPendingHintOnly() = runBlocking {
        // 银行通知先到：没有内部划转待确认时保持旧行为自动记支出
        val bank = n(
            "sms", "sms-first-1", "银行/运营商短信 95555", bankTenpayDebitText,
            base + 60_000L, source = CaptureSource.SMS
        )
        val outBank = repo.recordCapturedNotification(bank)
        assertEquals("created", outBank.kind)
        assertNotNull(outBank.txId)
        val expense = db.transactionDao().getById(outBank.txId!!)!!
        assertEquals(TxType.EXPENSE_CASH.name, expense.type)
        assertEquals(13360L, expense.amountCents)
        assertEquals("银行卡", repo.dashboard.value.accounts.first { it.id == expense.fundingAccountId }.name)

        // 随后钱包“零钱充值成功”：只建 SELF_TRANSFER 待确认，不再记收入/支出；不自动改已有支出
        val wallet = n("com.tencent.mm", "wx-after-bank-1", "微信支付", "零钱充值成功，已到账¥133.60", base + 120_000L)
        val outWallet = repo.recordCapturedNotification(wallet)
        assertEquals("pending", outWallet.kind)
        assertNull(outWallet.txId)
        assertEquals("不新增第二笔交易", 1, db.transactionDao().getAll().size)
        val pending = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals(13360L, pending.amountCents)
        assertNull("不自动关联/合并已有交易，交由账本「账务纠正」或 Inbox 确认处理", pending.relatedTxId)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.INCOME.name })
    }

    @Test
    fun bankExpenseWithSpecificMerchantIsNotMergedIntoTopupPending() = runBlocking {
        // 同金额、同时间的普通银行卡消费（带具体商户，无通道语义）：不能仅凭金额+时间并入内部划转
        val before = budget()
        val wallet = n("com.tencent.mm", "wx-topup-m1", "微信支付", "零钱充值成功，已到账¥133.60", base + 60_000L)
        val outWallet = repo.recordCapturedNotification(wallet)
        assertEquals("pending", outWallet.kind)

        val bank = n(
            "sms", "sms-merchant-1", "工商银行",
            "【工商银行】您尾号1234账户向财付通快捷支付转出133.60元，商户名称:瑞幸咖啡。",
            base + 80_000L, source = CaptureSource.SMS
        )
        val outBank = repo.recordCapturedNotification(bank)
        assertEquals("带具体商户的银行消费应正常入账支出", "created", outBank.kind)
        assertNotNull(outBank.txId)
        val tx = db.transactionDao().getById(outBank.txId!!)!!
        assertEquals(TxType.EXPENSE_CASH.name, tx.type)
        assertEquals("瑞幸咖啡", tx.merchant)
        assertEquals(13360L, tx.amountCents)

        val pending = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals("不应把该银行通知附加到内部划转待确认", 1, pending.evidenceCount)
        val after = budget()
        assertEquals(before.spentCents + 13360L, after.spentCents)
    }

    @Test
    fun twoBankNoticesForSameTopupAttachAsEvidenceWithoutDoublePosting() = runBlocking {
        val outW = repo.recordCapturedNotification(
            n("com.tencent.mm", "wx-topup-2", "微信支付", "零钱充值成功，已到账¥133.60", base + 60_000L)
        )
        assertEquals("pending", outW.kind)
        val bank1 = repo.recordCapturedNotification(
            n("sms", "sms-topup-2a", "银行/运营商短信 95555", bankTenpayDebitText, base + 70_000L, source = CaptureSource.SMS)
        )
        val bank2 = repo.recordCapturedNotification(
            n("sms", "sms-topup-2b", "银行/运营商短信 95555", bankTenpayDebitText, base + 75_000L, source = CaptureSource.SMS)
        )
        assertEquals("attached_evidence", bank1.kind)
        assertEquals("attached_evidence", bank2.kind)
        assertEquals(outW.pendingId, bank1.pendingId)
        assertEquals(outW.pendingId, bank2.pendingId)
        assertEquals(0, db.transactionDao().getAll().size)
        val pending = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals(3, pending.evidenceCount)
    }

    // ============================================================ 场景 B：OpenCode 自动续费

    @Test
    fun openCodeAutoRenewalWithAmountInTextIsRecordedOnceAndDuplicateIsIgnored() = runBlocking {
        val before = budget()
        val text = "你的扣费服务已扣费成功，扣费金额 67.49，扣费服务 OpenCode Go/Go Plus 微信自动续费，扣费内容 OpenCode-online-STRIPE，支付方式 零钱"
        val c = n("com.tencent.mm", "wx-opencode-text-1", "微信支付", text, base + 60_000L)

        val out = repo.recordCapturedNotification(c)
        assertEquals("created", out.kind)
        assertNotNull(out.txId)
        val tx = db.transactionDao().getById(out.txId!!)!!
        assertEquals(TxType.EXPENSE_CASH.name, tx.type)
        assertEquals(6749L, tx.amountCents)
        assertEquals(wechatId, tx.fundingAccountId)
        assertEquals(FundingStatus.PROVISIONAL.name, tx.fundingStatus)
        assertTrue("商户应识别为 OpenCode 扣费服务: ${tx.merchant}", tx.merchant!!.contains("OpenCode"))
        assertEquals("自动记账来源", "AUTO", tx.source)

        val after = budget()
        assertEquals(before.cashCents - 6749L, after.cashCents)
        assertEquals(before.availableCents - 6749L, after.availableCents)
        assertEquals(before.spentCents + 6749L, after.spentCents)

        // 同一通知重复回调（同 key/postTime/内容，仅 receivedAt 不同）：不重复入账
        val dup = repo.recordCapturedNotification(c.copy(receivedAt = c.receivedAt + 800L))
        assertEquals("duplicate", dup.kind)
        assertNull(dup.txId)
        assertEquals(1, db.transactionDao().getAll().size)
        val notif = db.notificationDao().getAll().single()
        assertEquals(2, notif.deliveryCount)

        val diag = repo.captureDiagnostics(10)
        val d = diag.single { it.notificationId == out.notificationId }
        assertEquals("EXPENSE", d.directionHint)
        assertEquals(6749L, d.amountCents)
        assertTrue(d.outcome.contains("已入账"))
        assertTrue("应保留扣费语义供诊断: ${d.textMasked}", d.textMasked.contains("扣费"))
        assertFalse("金额应脱敏: ${d.textMasked}", d.textMasked.contains("67.49"))
        assertFalse("商户英文名应脱敏: ${d.textMasked}", d.textMasked.contains("OpenCode"))
        assertEquals(2, d.deliveryCount)
    }

    @Test
    fun openCodeAutoRenewalWithAmountOnlyInBigTextIsRecordedOnce() = runBlocking {
        val before = budget()
        // 旧采集缺陷：TEXT 只有“扣费凭证”，金额/扣费服务只存在于 BIG_TEXT
        val c = n(
            "com.tencent.mm", "wx-opencode-big-1", "微信支付", "扣费凭证",
            base + 60_000L, bigText = openCodeReceiptDetail
        )
        val out = repo.recordCapturedNotification(c)
        assertEquals("amount only in bigText should still be recorded", "created", out.kind)
        val tx = db.transactionDao().getById(out.txId!!)!!
        assertEquals(TxType.EXPENSE_CASH.name, tx.type)
        assertEquals("扣费金额 67.49（不是标价 10.00 美元/汇率）", 6749L, tx.amountCents)
        assertEquals(wechatId, tx.fundingAccountId)
        assertTrue(tx.merchant!!.contains("OpenCode"))
        assertEquals(before.spentCents + 6749L, budget().spentCents)
        assertEquals("只记一笔", 1, db.transactionDao().getAll().size)

        // 持久化的是合并后的完整文本（含 BIG_TEXT），诊断/追踪可见金额字段
        val notif = db.notificationDao().getById(out.notificationId!!)!!
        assertTrue(notif.text.contains("扣费金额 67.49"))
        assertTrue(notif.text.contains("OpenCode Go/Go Plus 微信自动续费"))
        assertEquals("EXPENSE", notif.directionHint)
        assertTrue(notif.parseReasons.contains("扣费"))

        // 采集诊断：金额/商户脱敏，但保留“扣费金额/扣费服务/自动续费/零钱”等中文语义
        val diag = repo.captureDiagnostics(10).single { it.notificationId == out.notificationId }
        assertTrue(diag.hasRawText)
        assertTrue("应保留扣费金额字段名: ${diag.textMasked}", diag.textMasked.contains("扣费金额"))
        assertTrue("应保留自动续费语义: ${diag.textMasked}", diag.textMasked.contains("微信自动续费"))
        assertTrue("应保留零钱语义: ${diag.textMasked}", diag.textMasked.contains("零钱"))
        assertFalse("金额必须脱敏: ${diag.textMasked}", diag.textMasked.contains("67.49"))
        assertFalse("标价/汇率数字也必须脱敏: ${diag.textMasked}", diag.textMasked.contains("10.00") || diag.textMasked.contains("6.749935"))
        assertFalse("商户英文名必须脱敏: ${diag.textMasked}", diag.textMasked.contains("OpenCode"))
        assertFalse("扣费内容英文标识必须脱敏: ${diag.textMasked}", diag.textMasked.contains("STRIPE"))
        assertEquals("微信支付", diag.titleMasked)
        assertEquals("¥**.**", diag.amountMasked)
        assertEquals(6749L, diag.amountCents)
    }

    @Test
    fun openCodeAutoRenewalMissingAmountBecomesPendingThenUpdateFillsAmountAndUserConfirms() = runBlocking {
        // 通知只有“已扣费成功”，金额在展开详情/后续更新中：先待确认（清晰原因），不猜测金额
        val c1 = n(
            "com.tencent.mm", "wx-opencode-pending-1", "微信支付",
            "你的扣费服务已扣费成功，轻触本消息可查看账单详情", base + 60_000L
        )
        val out1 = repo.recordCapturedNotification(c1)
        assertEquals("pending", out1.kind)
        assertNull(out1.txId)
        assertNotNull(out1.pendingId)
        assertEquals(0, db.transactionDao().getAll().size)
        val pending1 = repo.dashboard.value.pending.single()
        assertEquals(PendingKind.AMOUNT_MISSING_PAYMENT, pending1.kind)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, pending1.status)
        assertNull(pending1.amountCents)
        assertEquals(DirectionHint.EXPENSE, pending1.directionHint)
        val notif1 = db.notificationDao().getById(out1.notificationId!!)!!
        assertTrue("解析原因应说明是扣费回执缺金额: ${notif1.parseReasons}", notif1.parseReasons.contains("扣费回执") && notif1.parseReasons.contains("未包含金额"))

        // 同一 notificationKey 内容更新（多了 BIG_TEXT 金额）：更新原通知并按 LATER_NOTIFICATION 给待确认补金额，不自动入账
        val c2 = c1.copy(text = "扣费凭证", bigText = openCodeReceiptDetail, receivedAt = c1.receivedAt + 2_000L)
        val out2 = repo.recordCapturedNotification(c2)
        assertEquals("updated", out2.kind)
        assertEquals(out1.notificationId, out2.notificationId)
        assertNull("内容更新不自动入账", out2.txId)
        assertEquals("不新建第二笔", 0, db.transactionDao().getAll().size)
        assertEquals(1, db.notificationDao().getAll().size)

        val pending2 = repo.dashboard.value.pending.single { it.id == out1.pendingId }
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, pending2.status)
        assertEquals(6749L, pending2.amountCents)
        // 缺金额创建时没有金额证据；内容更新补金额后产生 1 条 LATER_NOTIFICATION 证据
        assertEquals("更新补金额证据", 1, pending2.evidenceCount)
        assertTrue("通知更新补金额说明: ${pending2.note}", pending2.note.contains("通知更新补金额"))
        assertTrue("更新后的原文应保留合并文本", db.notificationDao().getById(out2.notificationId!!)!!.text.contains("扣费金额 67.49"))

        // 用户核对后确认支出：只生成一笔 67.49 支出（微信零钱）
        val txId = repo.confirmPending(
            pending2.id,
            PendingConfirmRequest(
                classification = PendingClassification.EXPENSE,
                cashAccountId = wechatId,
                merchant = "OpenCode Go/Go Plus 微信自动续费",
                note = "自动续费"
            )
        )
        val txs = db.transactionDao().getAll()
        assertEquals(1, txs.size)
        assertEquals(TxType.EXPENSE_CASH.name, txs.single().type)
        assertEquals(6749L, txs.single().amountCents)
        assertEquals(wechatId, txs.single().fundingAccountId)
        assertEquals(txId, txs.single().id)
        assertEquals(NotificationRecordStatus.LINKED.name, db.notificationDao().getById(out1.notificationId!!)!!.status)
        assertTrue(repo.dashboard.value.pending.isEmpty())

        val diag = repo.captureDiagnostics(10).single()
        assertEquals(txId, diag.txId)
        assertTrue(diag.outcome.contains("已入账"))
    }

    // ============================================================ 普通支付/回归

    @Test
    fun ordinaryWechatPaymentStillAutoPostsAndDuplicateDoesNotDoublePost() = runBlocking {
        val before = budget()
        val c = n(
            "com.tencent.mm", "wx-pay-ordinary-1", "微信支付",
            "微信支付凭证：您已支付¥10.00，收款方:瑞幸咖啡", base + 60_000L
        )
        val out = repo.recordCapturedNotification(c)
        assertEquals("created", out.kind)
        val tx = db.transactionDao().getById(out.txId!!)!!
        assertEquals(TxType.EXPENSE_CASH.name, tx.type)
        assertEquals(1000L, tx.amountCents)
        assertEquals(wechatId, tx.fundingAccountId)
        assertEquals("瑞幸咖啡", tx.merchant)
        assertEquals(before.spentCents + 1000L, budget().spentCents)
        assertTrue(repo.dashboard.value.pending.isEmpty())

        val dup = repo.recordCapturedNotification(c.copy(receivedAt = c.receivedAt + 500L))
        assertEquals("duplicate", dup.kind)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(before.spentCents + 1000L, budget().spentCents)
    }

    @Test
    fun topupWithMissingAmountStillCreatesPendingAndLaterBankNoticeFillsAmountAsEvidence() = runBlocking {
        // 钱包通知缺金额：先等金额；后续银行快捷支付通知带金额 → 只附加佐证并补金额，不自动记支出
        val wallet = n("com.tencent.mm", "wx-topup-missing-1", "微信支付", "零钱充值成功，点击查看详情", base + 60_000L)
        val outW = repo.recordCapturedNotification(wallet)
        assertEquals("pending", outW.kind)
        val pending1 = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, pending1.status)
        assertNull(pending1.amountCents)

        val bank = n(
            "sms", "sms-bank-missing-1", "银行/运营商短信 95555", bankTenpayDebitText,
            base + 100_000L, source = CaptureSource.SMS
        )
        val outB = repo.recordCapturedNotification(bank)
        assertEquals("attached_evidence", outB.kind)
        assertEquals(outW.pendingId, outB.pendingId)
        assertEquals("不自动记支出", 0, db.transactionDao().getAll().size)
        val pending2 = repo.dashboard.value.pending.single { it.kind == PendingKind.SELF_TRANSFER }
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, pending2.status)
        assertEquals(13360L, pending2.amountCents)
        // 缺金额创建时没有金额证据；银行佐证附加后产生 1 条 LATER_NOTIFICATION 证据
        assertEquals(1, pending2.evidenceCount)
    }

    // ============================================================ 采集 payload 多字段

    @Test
    fun captureExtrasExtractAllTextFieldsAndParseAmountHiddenInBigTextOrMessages() {
        val extras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "微信支付")
            putCharSequence(Notification.EXTRA_TITLE_BIG, "OPENCODE 扣费凭证")
            putCharSequence(Notification.EXTRA_TEXT, "扣费凭证")
            putCharSequence(Notification.EXTRA_BIG_TEXT, openCodeReceiptDetail)
            putCharSequence(Notification.EXTRA_SUB_TEXT, "零钱")
            putCharSequence(Notification.EXTRA_SUMMARY_TEXT, "自动续费提醒摘要")
            putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("扣费金额 67.49", "扣费服务 OpenCode Go/Go Plus 微信自动续费"))
            val m1 = Bundle().apply {
                putCharSequence("text", "扣费金额 67.49")
                putCharSequence("sender", "微信支付")
                putLong("time", 1_700_000_000_000L)
            }
            val m2 = Bundle().apply {
                putCharSequence("text", "扣费服务 OpenCode Go/Go Plus 微信自动续费")
                putCharSequence("sender", "微信支付")
            }
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(m1, m2))
        }
        val c = CaptureListenerService.buildCaptured("com.tencent.mm", "wx-1", 1_700_000_000_000L, 1_700_000_000_050L, extras)
        assertEquals("微信支付", c.title)
        assertEquals("OPENCODE 扣费凭证", c.titleBig)
        assertEquals("扣费凭证", c.text)
        assertEquals(openCodeReceiptDetail, c.bigText)
        assertEquals("零钱", c.subText)
        assertEquals("自动续费提醒摘要", c.summaryText)
        assertEquals(listOf("扣费金额 67.49", "扣费服务 OpenCode Go/Go Plus 微信自动续费"), c.textLines)
        assertEquals(2, c.messages.size)
        assertEquals("微信支付", c.messages[0].sender)
        assertEquals("扣费金额 67.49", c.messages[0].text)
        assertEquals(1_700_000_000_000L, c.messages[0].time)

        val effectiveTitle = NotificationPayload.effectiveTitle(c)
        val effectiveText = NotificationPayload.effectiveText(c)
        assertTrue(effectiveTitle.contains("微信支付") && effectiveTitle.contains("OPENCODE 扣费凭证"))
        assertTrue(effectiveText.contains("扣费金额 67.49"))
        assertTrue(effectiveText.contains("自动续费提醒摘要"))
        assertTrue(effectiveText.contains("扣费服务 OpenCode Go/Go Plus 微信自动续费"))
        // 去重：BIG_TEXT 已包含“扣费凭证”，不应重复拼接出第二份
        assertEquals(1, Regex("扣费凭证").findAll(effectiveText).count())

        val parsed = NotificationParser().parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
        assertTrue(parsed.confidence >= 70)
    }

    @Test
    fun captureExtrasWithOnlyTextLinesOrMessagesStillYieldAmount() {
        // TEXT 只有“扣费凭证”；金额/扣费服务只在 TEXT_LINES
        val lineExtras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "微信支付")
            putCharSequence(Notification.EXTRA_TEXT, "扣费凭证")
            putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("扣费金额 67.49", "扣费服务 OpenCode Go/Go Plus 微信自动续费"))
        }
        val c1 = CaptureListenerService.buildCaptured("com.tencent.mm", "wx-lines", 1L, 2L, lineExtras)
        val p1 = NotificationParser().parse(c1)
        assertEquals(ParsedKind.TRANSACTION, p1.kind)
        assertEquals(6749L, p1.amountCents)

        val msgExtras = Bundle().apply {
            putCharSequence(Notification.EXTRA_TITLE, "微信支付")
            putCharSequence(Notification.EXTRA_TEXT, "扣费凭证")
            val m1 = Bundle().apply { putCharSequence("text", "扣费金额 67.49"); putCharSequence("sender", "微信支付") }
            putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf<Parcelable>(m1))
        }
        val c2 = CaptureListenerService.buildCaptured("com.tencent.mm", "wx-msg", 1L, 2L, msgExtras)
        val p2 = NotificationParser().parse(c2)
        assertEquals(ParsedKind.TRANSACTION, p2.kind)
        assertEquals(6749L, p2.amountCents)
    }

    // ============================================================ 诊断 API 基本行为/脱敏

    @Test
    fun captureDiagnosticsIsEmptyOnFreshDbAndRespectsLimit() = runBlocking {
        assertTrue(repo.captureDiagnostics(10).isEmpty())
        repeat(4) { i ->
            repo.recordCapturedNotification(
                n("com.tencent.mm", "wx-diag-$i", "微信支付", "您已支付¥${i + 1}.00", base + 60_000L + i * 1000L)
            )
        }
        assertEquals(4, repo.captureDiagnostics(10).size)
        assertEquals(2, repo.captureDiagnostics(2).size)
        assertTrue(repo.captureDiagnostics(0).isEmpty())
    }

    @Test
    fun diagnosticsMaskingHidesAmountsCardTailMerchantAndLongTokensButKeepsSemantics() {
        assertEquals("—", maskCaptureAmount(null))
        assertEquals("¥**.**", maskCaptureAmount(6749L))
        assertEquals("¥***.**", maskCaptureAmount(13360L))
        assertEquals("¥*.**", maskCaptureAmount(5L))

        val masked = maskCaptureText(
            "您的扣费服务已扣费成功，扣费金额 67.49，扣费服务 OpenCode Go/Go Plus 微信自动续费，" +
                "商户名称：Anomaly Innovations Inc.，卡号尾号1234"
        )
        assertTrue(masked.contains("扣费金额"))
        assertTrue(masked.contains("微信自动续费"))
        assertTrue(masked.contains("扣费成功"))
        assertFalse(masked.contains("67.49"))
        assertFalse(masked.contains("OpenCode"))
        assertFalse(masked.contains("Anomaly"))
        assertFalse("卡号尾号必须脱敏: $masked", masked.contains("1234"))
        // 商户/服务字段值保留首字符 + ***
        assertTrue("商户值应脱敏为 首字符+***: $masked", masked.contains("扣费服务 O***"))
        assertTrue("商户名称值应脱敏: $masked", masked.contains("商户名称 A***"))

        val bankMasked = maskCaptureText("【招商银行】您尾号1234的储蓄卡12月16日11:57向财付通快捷支付转出133.60元，余额5,000.00元。")
        assertTrue(bankMasked.contains("财付通"))
        assertTrue(bankMasked.contains("快捷支付"))
        assertFalse(bankMasked.contains("1234"))
        assertFalse(bankMasked.contains("133.60"))
        assertFalse(bankMasked.contains("5,000.00"))
    }

    @Test
    fun bankSmsExpensePostsOnceAndSameSmsRebroadcastIsDuplicate() = runBlocking {
        // M6 短信采集路径：短信与通知共享同一来源语义（支出→现金支出）；同一短信重复广播不重复入账。
        val t = base + 60_000L
        val sms = n(
            "sms", "sms:95588:$t", "银行/运营商短信 95588",
            "【工商银行】您尾号1234账户于12月14日10:30支出10.00元，余额8,888.00元。",
            t, source = CaptureSource.SMS
        )
        val out = repo.recordCapturedNotification(sms)
        assertEquals("created", out.kind)
        val tx = db.transactionDao().getById(out.txId!!)!!
        assertEquals(TxType.EXPENSE_CASH.name, tx.type)
        assertEquals(1_000L, tx.amountCents)
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CASH.name })
        assertEquals(500_000L - 1_000L, repo.dashboard.value.accountViews.first { it.name == MonertiaRepository.CASH_BANK }.balanceCents)

        // 同一短信再次广播（相同 key/postTime/正文）：duplicate，不重复入账
        val dup = repo.recordCapturedNotification(sms.copy(receivedAt = sms.receivedAt + 5_000L))
        assertEquals("duplicate", dup.kind)
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CASH.name })
        assertEquals(500_000L - 1_000L, repo.dashboard.value.accountViews.first { it.name == MonertiaRepository.CASH_BANK }.balanceCents)
    }

    @Test fun captureTraceOnlyKeepsRecentStagesAndDiscardsLateUpdates() {
        val trace = com.monertia.app.service.CaptureTrace
        org.junit.Assert.assertNull(trace.received(com.monertia.core.notification.NotificationPlatform.WECHAT))
        trace.toggle()
        try {
            org.junit.Assert.assertNull(trace.received(null))
            repeat(15) { trace.received(com.monertia.core.notification.NotificationPlatform.WECHAT) }
            val last = trace.current.value!!.rows.first().id
            assertEquals(12, trace.current.value!!.rows.size)
            assertEquals(1, trace.current.value!!.excluded)
            trace.toggle()
            org.junit.Assert.assertNull(trace.current.value)
            trace.toggle()
            val next = trace.received(com.monertia.core.notification.NotificationPlatform.WECHAT)
            trace.stage(last, "旧记录")
            assertEquals("已回调", trace.current.value!!.rows.single().stage)
            trace.stage(next, "已提取")
            assertEquals("已提取", trace.current.value!!.rows.single().stage)
        } finally {
            if (trace.current.value != null) trace.toggle()
        }
    }

    private fun missed(key: String = "missed", at: Long = base + 60_000) =
        n("com.tencent.mm", key, "微信支付", "微信支付凭证：您已支付¥8.82，收款方:测试商户", at)

    private suspend fun openReviewNotice(notice: CapturedNotification = missed()): Long {
        val row = repo.previewRecovery(listOf(notice)).rows.single()
        repo.recoverVisible(row, notice, null) { true }
        return db.pendingDao().getAll().single().id
    }

    private fun wx895(amount: String, offset: Long) =
        n("com.tencent.mm", "wx-reused", "微信支付", "已支付¥$amount", base + offset)

    @Test fun m895EveryRegisteredPackageKeepsIndependentAmounts() = runBlocking {
        var index = 0
        for (platform in NotificationPlatform.entries) for (pkg in platform.packages) {
            val carrier = platform.group == PlatformGroup.CARRIER
            fun notice(amount: Int, offset: Long) = n(pkg, "reusable", platform.label + "支付通知",
                if (carrier) "您的话费交费金额$amount.00元已到账" else "已支付¥$amount.00", base + offset)
            val amount = ++index
            val first = notice(amount, 1000)
            val second = notice(amount + 100, 2000)
            val id = repo.recordCapturedNotification(first).notificationId!!
            if (!carrier) assertEquals(pkg, 1, repo.previewRecovery(listOf(second)).rows.size)
            val other = repo.recordCapturedNotification(second).notificationId!!
            assertTrue(pkg, id != other)
            assertEquals(pkg, amount * 100L, db.notificationDao().getById(id)!!.parseAmountCents)
            assertEquals(pkg, (amount + 100) * 100L, db.notificationDao().getById(other)!!.parseAmountCents)
            assertEquals(pkg, "duplicate", repo.recordCapturedNotification(first).kind)
            for (eventId in listOf(id, other)) {
                val event = db.notificationDao().getById(eventId)!!
                if (carrier) {
                    assertEquals(pkg, "EVIDENCE_ONLY", event.status)
                    assertNull(event.linkedTxId)
                } else {
                    assertTrue(pkg, event.linkedTxId != null || db.pendingDao().findOpenForNotification(eventId) != null)
                }
            }
        }
        assertEquals(index * 2, db.notificationDao().getAll().size)
    }

    @Test fun m895SameTimestampDifferentAmountsNeedReview() = runBlocking {
        openReviewNotice(wx895("15.24", 1000))
        val second = wx895("4.74", 1000)
        repo.recordCapturedNotification(second)
        assertEquals(2, db.pendingDao().getAll().size)
        assertEquals("duplicate", repo.recordCapturedNotification(second).kind)
    }

    @Test fun m895BankReuseAfterWalletAssociation() = runBlocking {
        val tx = repo.addManualExpense(1524, bankId, base + 1000)
        val wx = wx895("15.24", 2000)
        val bank = n("com.icbc", "bank-reused", "交易通知", "支出人民币15.24", base + 3000)
        for (notice in listOf(wx, bank)) {
            val row = repo.previewRecovery(listOf(notice)).rows.single()
            repo.recoverVisible(row, notice, row.candidates.single { it.id == tx && !it.pending }) { true }
        }
        val later = bank.copy(text = "支出人民币4.74", postTime = base + 4000, receivedAt = base + 4000)
        repo.recordCapturedNotification(later)
        val items = repo.captureDiagnostics()
        assertEquals(2, items.count { it.txId == tx && it.amountCents == 1524L })
        val new = items.single { it.amountCents == 474L }
        assertTrue(new.txId != tx && (new.txId != null || new.pendingId != null))
    }

    @Test fun m895SmsTimestampCollision() = runBlocking {
        fun sms(amount: String) = buildSmsCaptured("95555",
            "【招商银行】您尾号1234的储蓄卡消费${amount}元，余额5000.00元", base, base + 1000)
        val first = sms("15.24")
        val next = sms("4.74")
        repo.recordCapturedNotification(first)
        repo.recordCapturedNotification(next)
        assertEquals("duplicate", repo.recordCapturedNotification(first).kind)
        assertEquals(setOf(1524L, 474L), repo.captureDiagnostics().map { it.amountCents }.toSet())
    }

    @Test fun m8106BurstOrdersAcrossRestartAndReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = "m8106-" + java.util.UUID.randomUUID() + ".db"
        fun open() = Room.databaseBuilder(context, MonertiaDatabase::class.java, file)
            .allowMainThreadQueries().build()
        suspend fun withDisk(block: suspend (MonertiaDatabase) -> Unit) {
            val disk = open()
            try { block(disk) } finally { disk.close() }
        }
        val notices = (1..24).map { order8102("ORDER100$it", it * 2000L) }
        try {
            withDisk { disk ->
                val live = MonertiaRepository(disk, zone)
                live.onboard(OnboardingConfig(cashBalances = mapOf(MonertiaRepository.CASH_WECHAT to 100000L),
                    supportDays = 10, creditOutstanding = emptyMap(), now = base))
                live.setMerchantPreference(true)
                for (notice in notices) {
                    val out = live.recordCapturedNotification(notice)
                    assertEquals("created", out.kind)
                    assertNull(out.auditWarning)
                }
                assertEquals(24, disk.transactionDao().getAll().size)
            }
            withDisk { disk ->
                val restarted = MonertiaRepository(disk, zone)
                restarted.refresh()
                assertTrue(restarted.dashboard.value.useMerchantPreference)
                assertEquals(80800L, restarted.dashboard.value.accountViews.single {
                    it.name == MonertiaRepository.CASH_WECHAT }.balanceCents)
                for (notice in notices.reversed()) {
                    val replay = notice.copy(postTime = notice.postTime + 120000L,
                        receivedAt = base + 200000L, notificationKey = "new-slot")
                    assertEquals("duplicate", restarted.recordCapturedNotification(replay).kind)
                }
                assertEquals(24, disk.notificationDao().getAll().size)
                assertEquals(19200L, disk.transactionDao().getAll().sumOf { it.amountCents })
                assertEquals(80800L, restarted.dashboard.value.accountViews.single {
                    it.name == MonertiaRepository.CASH_WECHAT }.balanceCents)
                assertTrue(restarted.captureDiagnostics(30).all { it.verifiedPosted && it.deliveryCount == 2 })
            }
        } finally {
            context.deleteDatabase(file)
        }
    }

    @Test fun m8106ConcurrentWalletBankAndReplays() = runBlocking {
        val wallet = wx895("18.73", 5000)
        val bank = n("com.icbc", "same-bank", "工商银行", "尾号1234账户支出18.73元", base + 7000)
        val sms = buildSmsCaptured("95588", "【工商银行】尾号1234账户支出18.73元", base + 9000, base + 10000)
        val deliveries = List(12) { listOf(wallet, bank, sms)[it % 3] }
        val results = deliveries.map { notification ->
            async(Dispatchers.IO) { repo.recordCapturedNotification(notification) }
        }.map { it.await() }
        assertEquals(9, results.count { it.kind == "duplicate" })
        assertEquals(3, db.notificationDao().getAll().size)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(1873L, db.transactionDao().getAll().single().amountCents)
        assertTrue(repo.captureDiagnostics().none { it.needsReview })
    }

    private fun receipt(at: Long = base + 5000, income: Boolean = false): ReceiptRequest {
        val time = java.time.Instant.ofEpochMilli(at).atZone(zone).format(receiptClock)
        return ReceiptRequest(ReceiptDraft(income, 320L, time, "测试", "img","order"), wechatId)
    }

    @Test fun m8112PreviewRepeatUndoAndReimport() = runBlocking {
        val request = receipt()
        val preview = repo.previewReceipt(request)
        assertTrue(db.transactionDao().getAll().isEmpty())
        assertFalse(preview.historical)
        val id = repo.confirmReceipt(preview)
        assertEquals(99680L, repo.dashboard.value.accountViews.single { it.id == wechatId }.balanceCents)
        assertTrue(runCatching { repo.confirmReceipt(preview, true) }.isFailure)
        val other = request.copy(accountId = bankId, draft = request.draft.copy(imageHash = "crop"))
        assertEquals(id, MonertiaRepository(db, zone).previewReceipt(other).existingId)
        assertEquals(1, db.transactionDao().getAll().size)
        repo.reverseTransaction(id, "撤销")
        assertEquals(100000L, repo.dashboard.value.accountViews.single { it.id == wechatId }.balanceCents)
        val fresh = repo.previewReceipt(request)
        assertNull(fresh.existingId)
        assertTrue(repo.confirmReceipt(fresh) != id)
        assertEquals(99680L, repo.dashboard.value.accountViews.single { it.id == wechatId }.balanceCents)
    }

    @Test fun m8112StalePreviewAndSameDayNotification() = runBlocking {
        val request = receipt()
        val before = repo.previewReceipt(request)
        repo.recordCapturedNotification(wx895("3.20", 2000))
        assertTrue(runCatching { repo.confirmReceipt(before, true) }.isFailure)
        val review = repo.previewReceipt(request)
        assertEquals(1, review.candidates.size)
        assertFalse(review.candidates.single().pending)
        assertEquals(db.transactionDao().getAll().single().id, review.candidates.single().id)
        assertTrue(runCatching { repo.confirmReceipt(review) }.isFailure)
        repo.confirmReceipt(review, true)
        assertEquals(2, db.transactionDao().getAll().size)
    }

    @Test fun m8112IncomeHistoryAndInvalidInput() = runBlocking {
        val before = repo.previewReceipt(receipt(base - 10000, true))
        assertTrue(before.historical)
        repo.confirmReceipt(before)
        assertTrue(db.transactionDao().getAll().single().historicalOnly)
        assertEquals(100000L, repo.dashboard.value.accountViews.single { it.id == wechatId }.balanceCents)
        val income = receipt(income = true)
        val next = income.copy(draft = income.draft.copy(imageHash = "new", orderHash = null))
        repo.confirmReceipt(repo.previewReceipt(next), true)
        assertEquals(100320L, repo.dashboard.value.accountViews.single { it.id == wechatId }.balanceCents)
        assertTrue(runCatching { repo.previewReceipt(next.copy(accountId = -1)) }.isFailure)
        assertTrue(runCatching { repo.previewReceipt(receipt(base + 9999999)) }.isFailure)
    }

    @Test fun m8111AllRegisteredPaymentSourcesKeepShortRepeat() = runBlocking {
        var index = 0
        for (platform in NotificationPlatform.entries) for (pkg in platform.packages) {
            if (platform.group == PlatformGroup.CARRIER) continue
            val first = n(pkg, "reused", platform.label + "支付通知", "已支付¥${++index}.00", base + 1000)
            val next = first.copy(postTime = base + 2000, receivedAt = base + 2000)
            val id = repo.recordCapturedNotification(first).notificationId!!
            val repeat = repo.recordCapturedNotification(next)
            assertTrue(pkg, id != repeat.notificationId)
            assertNotNull(pkg, repeat.pendingId)
            assertEquals(pkg, "duplicate", repo.recordCapturedNotification(next).kind)
        }
        assertTrue(index > 0)
    }

    @Test fun m8111SameSlotThreeSecondsCanDismissOrConfirmOnce() = runBlocking {
        val first = wx895("3.00", 1000)
        assertEquals("created", repo.recordCapturedNotification(first).kind)
        assertEquals("duplicate", repo.recordCapturedNotification(first.copy(receivedAt = base + 2000)).kind)
        val second = wx895("3.00", 4000)
        assertEquals(1, repo.previewRecovery(listOf(second)).rows.size)
        val pending = requireNotNull(repo.recordCapturedNotification(second).pendingId)
        assertEquals(PendingKind.SUSPECTED_DUPLICATE.name, db.pendingDao().getAll().single().kind)
        assertEquals(300L, db.transactionDao().getAll().single().amountCents)
        repo.dismissPending(pending)
        assertEquals("duplicate", repo.recordCapturedNotification(second).kind)
        assertEquals(1, db.transactionDao().getAll().size)
        val third = wx895("3.00", 4100)
        val thirdId = requireNotNull(repo.recordCapturedNotification(third).pendingId)
        repo.confirmPending(thirdId, PendingConfirmRequest(amountCents = 300,
            classification = PendingClassification.EXPENSE, cashAccountId = wechatId))
        assertEquals("duplicate", repo.recordCapturedNotification(third).kind)
        assertEquals(600L, db.transactionDao().getAll().sumOf { it.amountCents })
    }

    @Test fun m8106NoOrderAtRefreshBoundary() = runBlocking {
        val first = wx895("8.00", 1000)
        repo.recordCapturedNotification(first)
        assertNotNull(repo.recordCapturedNotification(wx895("8.00", 6000)).pendingId)
        assertNotNull(repo.recordCapturedNotification(wx895("8.00", 11001)).pendingId)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m8104PreferenceUsesOnlyConfirmedMatchingHistory() = runBlocking {
        assertFalse(repo.dashboard.value.useMerchantPreference)
        suspend fun confirm(i: Int, account: Long) {
            val notice = missed("learn$i", base + 1000L * i)
            repo.recoverVisible(repo.previewRecovery(listOf(notice)).rows.single(), notice, null) { true }
            val p = db.pendingDao().getAll().single { it.resolvedTxId == null }
            repo.confirmPending(p.id, PendingConfirmRequest(amountCents = 882,
                classification = PendingClassification.EXPENSE, cashAccountId = account))
        }
        confirm(1, bankId)
        confirm(2, bankId)
        suspend fun pay(i: Int, extra: String = ""): Long? {
            val notice = missed("new$i", base + 1000L * i)
            val tx = repo.recordCapturedNotification(notice.copy(text = notice.text.replace("8.82", "$i.11") + extra)).txId!!
            return db.transactionDao().getById(tx)!!.fundingAccountId
        }
        assertEquals(wechatId, pay(3))
        repo.setMerchantPreference(true)
        assertTrue(repo.dashboard.value.useMerchantPreference)
        assertEquals(bankId, pay(4))
        assertEquals(wechatId, pay(5, "，支付方式：零钱"))
        repo.setMerchantPreference(false)
        assertEquals(wechatId, pay(6))
        repo.setMerchantPreference(true)
        confirm(7, wechatId)
        assertEquals(wechatId, pay(8))
    }

    @Test fun m8103BankTailOverridesWalletAndAmbiguityWaits() = runBlocking {
        val exact = repo.addAccount("招商银行 1234", ManageAccountType.BANK, 0, AddAccountSource.EXTERNAL)
        fun card(key: String, tail: String) = n("com.tencent.mm", key, "微信支付",
            "您已支付¥8.00，付款方式：招商银行储蓄卡（$tail）", base + 10000)
        val first = repo.recordCapturedNotification(card("card1", "1234"))
        assertEquals("created", first.kind)
        assertEquals(exact, db.transactionDao().getById(first.txId!!)!!.fundingAccountId)
        val unknown = repo.recordCapturedNotification(card("card2", "4321"))
        assertNotNull(unknown.pendingId)
        repo.addAccount("其他银行 1234", ManageAccountType.BANK, 0, AddAccountSource.EXTERNAL)
        val ambiguous = repo.recordCapturedNotification(card("card3", "1234").copy(postTime = base + 20000))
        assertNotNull(ambiguous.pendingId)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m8106UnnamedTailOnlyEligibleForManualReclassification() {
        val bank = com.monertia.core.model.Account(1, "工资卡", AccountKind.CASH, accountType = "BANK")
        val notice = wx895("8.00，尾号1234", 500)
        assertNull(selectCashAccount(listOf(bank), "银行", notice))
        assertEquals(bank, selectCashAccount(listOf(bank), "银行", notice, forReclassSuggestion = true))
        assertNull(selectCashAccount(listOf(bank.copy(name = "工资卡5678")), "银行", notice, forReclassSuggestion = true))
        assertNull(selectCashAccount(listOf(bank, bank.copy(id = 2)), "银行", notice, forReclassSuggestion = true))
    }

    @Test fun m8103ArchivedAndAmbiguousAccountsNeverSelected() {
        val wx = com.monertia.core.model.Account(1, "微信一", AccountKind.CASH, accountType = "WECHAT")
        val other = wx.copy(id = 2, name = "微信二")
        assertNull(selectCashAccount(listOf(wx, other), "微信"))
        assertEquals(other, selectCashAccount(listOf(wx.copy(archived = true), other), "微信"))
        assertNull(selectCashAccount(listOf(wx.copy(currency = "USD")), "微信"))
        assertNull(selectCashAccount(listOf(wx), null))
        assertNull(selectCashAccount(listOf(wx), "微信", wx895("8.00，付款方式：信用卡", 500)))
    }

    @Test fun singleGenericCashAccountCanAutoCaptureKnownPaymentChannel() {
        // 快速开始只建立“我的现金”通用账户。只有这一笔有效现金账户时，来源虽是微信/支付宝，
        // 资金归属仍没有歧义，应允许普通已完成支付自动入账。多个账户仍必须核对。
        val generic = com.monertia.core.model.Account(1, "我的现金", AccountKind.CASH, accountType = "CASH")
        val notice = wx895("8.00，收款方：测试商户", 500)
        assertEquals(generic, selectCashAccount(listOf(generic), "微信", notice))
        assertEquals(generic, selectCashAccount(listOf(generic), "支付宝", notice.copy(packageName = "com.eg.android.AlipayGphone")))
        assertNull(selectCashAccount(listOf(generic, generic.copy(id = 2, name = "另一笔现金")), "微信", notice))
    }

    @Test fun quickStartGenericAccountAutoPostsOrdinaryWechatPayment() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val oneDb = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val oneRepo = MonertiaRepository(oneDb, zone)
            oneRepo.m6SkipOnboarding(now = System.currentTimeMillis())
            val at = System.currentTimeMillis()
            val out = oneRepo.recordCapturedNotification(
                n("com.tencent.mm", "wx-generic-1", "微信支付", "微信支付凭证：您已支付¥8.00，收款方：测试商户", at)
            )
            assertEquals("created", out.kind)
            assertEquals("AUTO", oneDb.transactionDao().getById(out.txId!!)!!.source)
            assertTrue(oneRepo.dashboard.value.pending.isEmpty())
        } finally {
            oneDb.close()
        }
    }

    private fun order8102(ref: String, offset: Long) = wx895("8.00", offset).copy(
        text = "已支付¥8.00，收款方:测试商户，交易单号：$ref")

    @Test fun m8102SameMerchantDifferentOrdersAndDelayedReplay() = runBlocking {
        val first = order8102("WX00123456", 1000)
        val second = order8102("WX00123457", 16000)
        val one = repo.recordCapturedNotification(first)
        assertEquals("created", one.kind)
        val preview = repo.previewRecovery(listOf(second)).rows.single()
        val two = repo.recordCapturedNotification(second)
        assertEquals("created", two.kind)
        assertTrue(one.txId != two.txId)
        assertTrue(runCatching { repo.recoverVisible(preview, second, null) { true } }.isFailure)
        val replay = order8102("WX00123456", 230000).copy(notificationKey = "other-key")
        assertEquals(1, repo.previewRecovery(listOf(replay)).known)
        assertEquals(one.notificationId, repo.recordCapturedNotification(replay).notificationId)
        assertEquals(2, db.transactionDao().getAll().size)
        assertEquals(1600L, db.transactionDao().getAll().sumOf { it.amountCents })
        assertTrue(db.notificationDao().getAll().all { it.externalId?.length == 64 })
    }

    @Test fun m8102SameAmountWithoutOrderRequiresReview() = runBlocking {
        val first = repo.recordCapturedNotification(wx895("8.00", 1000))
        assertEquals("created", first.kind)
        for (time in listOf(3000L, 16000L, 46000L)) {
            val second = wx895("8.00", time)
            assertEquals(1, repo.previewRecovery(listOf(second)).rows.size)
            val review = repo.recordCapturedNotification(second)
            assertNotNull(review.pendingId)
            assertEquals("duplicate", repo.recordCapturedNotification(second).kind)
        }
        assertEquals(3, db.pendingDao().getAll().size)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m8102ShortOrderAndConflict() = runBlocking {
        val first = order8102("WX00123456", 1000)
        val parser = NotificationParser()
        assertNull(parser.parse(order8102("1234", 1000)).externalId)
        assertNull(parser.parse(order8102("1234****0000", 1000)).externalId)
        assertNull(parser.parse(first.copy(bigText = "交易单号：WX00888888")).externalId)
        repo.recordCapturedNotification(first)
        val conflict = first.copy(text = first.text.replace("8.00", "9.00"), postTime = base + 1100)
        assertNotNull(repo.recordCapturedNotification(conflict).pendingId)
        assertEquals(800L, db.transactionDao().getAll().single().amountCents)
    }

    @Test fun m8101ReplayChecksCommittedOwnerWithoutPostingAgain() = runBlocking {
        val notice = missed()
        val first = repo.recordCapturedNotification(notice)
        assertNull(first.auditWarning)
        assertTrue(repo.captureDiagnostics().single().verifiedPosted)
        val source = db.txSourceDao().getForTx(first.txId!!).single()
        db.txSourceDao().deleteById(source.id)
        val replay = repo.recordCapturedNotification(notice)
        assertEquals("duplicate", replay.kind)
        assertNotNull(replay.auditWarning)
        assertTrue(com.monertia.app.service.CaptureTrace.describe(replay).contains("异常"))
        val row = repo.captureDiagnostics().single()
        assertTrue(row.needsReview)
        assertFalse(row.verifiedPosted)
        assertTrue(row.revisionSummary.contains("重复回调 1 次"))
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m8101PrivateFieldsExcludedFromSharedSummary() = runBlocking {
        repo.recordCapturedNotification(missed())
        val item = repo.captureDiagnostics().single().copy(titleMasked = "隐私标题", textMasked = "隐私内容",
            reasons = "商户信息和原始分值882")
        val summary = item.shareSummary()
        for (privateText in listOf("隐私", "商户信息", "882", "8.82")) assertFalse(summary.contains(privateText))
        assertTrue(summary.contains("已入账"))
    }

    @Test fun m8101PendingConflictAndExpiry() = runBlocking {
        val id = openReviewNotice()
        val p = db.pendingDao().getById(id)!!
        db.pendingDao().update(p.copy(knownAmountCents = 777))
        assertTrue(repo.captureDiagnostics().single().amountMismatch)
        db.pendingDao().update(p.copy(directionHint = "INCOME"))
        assertTrue(repo.captureDiagnostics().single().outcome.contains("方向不符"))
        db.pendingDao().update(p.copy(expiresAt = base))
        val row = repo.captureDiagnostics().single()
        assertTrue(row.outcome.contains("过期"))
        assertFalse(row.verifiedPosted)
    }

    @Test fun m8101MissingTargetIsNotSuccessful() = runBlocking {
        val notice = missed()
        repo.recordCapturedNotification(notice)
        val row = db.notificationDao().getAll().single()
        db.notificationDao().update(row.copy(linkedTxId = null))
        assertTrue(repo.captureDiagnostics().single().needsReview)
        assertNotNull(repo.recordCapturedNotification(notice).auditWarning)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m8101DismissedDoesNotClaimOpenPending() = runBlocking {
        val id = openReviewNotice()
        repo.dismissPending(id)
        val row = repo.captureDiagnostics().single()
        assertTrue(row.outcome.contains("已忽略"))
        assertFalse(row.outcome.contains("需用户确认"))
    }

    @Test fun m8101MissingPendingIsNotReportedAsOpen() = runBlocking {
        openReviewNotice()
        val event = db.pendingDao().getAll().single()
        db.pendingDao().update(event.copy(notificationId = null))
        db.openHelper.writableDatabase.execSQL("DELETE FROM amount_evidence")
        assertTrue(repo.captureDiagnostics().single().outcome.contains("找不到待确认"))
    }

    @Test fun m8101ReversedTransactionIsNotSuccessful() = runBlocking {
        val tx = repo.recordCapturedNotification(missed()).txId!!
        db.transactionDao().updateStatus(tx, "REVERSED", base + 90000)
        val result = repo.captureDiagnostics().single().outcome
        assertTrue(result.contains("已撤销"))
        assertFalse(result.contains("已入账"))
    }

    @Test fun m8101BrokenSourceOrWrongDirectionRequiresReview() = runBlocking {
        val tx = repo.recordCapturedNotification(missed()).txId!!
        val original = db.notificationDao().getAll().single()
        db.notificationDao().update(original.copy(directionHint = "INCOME"))
        assertTrue(repo.captureDiagnostics().single().outcome.contains("方向不符"))
        db.notificationDao().update(original)
        db.txSourceDao().deleteById(db.txSourceDao().getForTx(tx).single().id)
        assertTrue(repo.captureDiagnostics().single().outcome.contains("来源"))
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m895FourPaymentsKeepSeparateEvidence() = runBlocking {
        val first = openReviewNotice(wx895("15.24", 1000))
        val tx = repo.confirmPending(first, PendingConfirmRequest(amountCents = 1524,
            cashAccountId = wechatId, classification = PendingClassification.EXPENSE))
        val next = listOf(wx895("10.30", 60000), wx895("7.00", 120000), wx895("4.74", 180000))
        next.forEach { repo.recordCapturedNotification(it) }
        next.forEach { repo.recordCapturedNotification(it) }
        val rows = repo.captureDiagnostics().sortedByDescending { it.postTime }
        assertEquals(listOf(474L, 700L, 1030L, 1524L), rows.map { it.amountCents })
        assertEquals(tx, rows.last().txId)
        assertTrue(rows.dropLast(1).all { it.txId != tx && (it.txId != null || it.pendingId != null) })
        assertEquals(0, repo.previewRecovery(next).rows.size)
    }

    @Test fun m895OldMismatchIsFlaggedWithoutChangingLedger() = runBlocking {
        val id = openReviewNotice(wx895("15.24", 1000))
        val tx = repo.confirmPending(id, PendingConfirmRequest(amountCents = 1524,
            cashAccountId = wechatId, classification = PendingClassification.EXPENSE))
        val prior = db.notificationDao().getAll().single()
        db.notificationDao().update(prior.copy(parseAmountCents = 474, updateVersion = 4))
        val item = repo.captureDiagnostics().single()
        assertTrue(item.amountMismatch)
        assertTrue(item.outcome.contains("关联金额不符"))
        assertEquals(1524L, db.transactionDao().getById(tx)!!.amountCents)
    }

    @Test fun m895RefreshNoiseAndLaterSameAmount() = runBlocking {
        openReviewNotice(wx895("15.24", 1000))
        repo.recordCapturedNotification(wx895("15.24", 3000))
        repo.recordCapturedNotification(wx895("15.24", 32000).copy(title = "朋友", text = "你好"))
        assertEquals(listOf(1524L, 1524L), repo.captureDiagnostics().map { it.amountCents })
        repo.recordCapturedNotification(wx895("15.24", 250000))
        assertEquals(3, db.pendingDao().getAll().size)
        assertTrue(db.transactionDao().getAll().isEmpty())
    }

    @Test fun m895NewAmountDoesNotReplacePendingEvenBeforeConfirmation() = runBlocking {
        val first = openReviewNotice(wx895("15.24", 1000))
        val second = wx895("4.74", 2000)
        val preview = repo.previewRecovery(listOf(second)).rows.single()
        repo.recordCapturedNotification(second)
        assertTrue(runCatching { repo.recoverVisible(preview, second, null) { true } }.isFailure)
        assertEquals(1524L, db.pendingDao().getAll().single { it.id == first }.knownAmountCents)
        assertEquals(2, repo.captureDiagnostics().size)
    }

    @Test fun m895ScanPreservesOpenPayment() = runBlocking {
        openReviewNotice(wx895("15.24", 1000))
        val second = wx895("4.74", 2000)
        val row = repo.previewRecovery(listOf(second)).rows.single()
        repo.recoverVisible(row, second, null) { true }
        repo.recordCapturedNotification(second)
        assertEquals(setOf(1524L, 474L), db.pendingDao().getAll().map { it.knownAmountCents }.toSet())
    }

    @Test fun m892MergeConfirmedAndManualRestoresNotificationAndMoney() = runBlocking {
        val id = openReviewNotice()
        val original = repo.confirmPending(id, PendingConfirmRequest(amountCents = 882,
            cashAccountId = wechatId, classification = PendingClassification.EXPENSE))
        val manual = repo.addManualExpense(882, bankId, missed().postTime + 120_000)
        val before = budget()
        val pair = repo.duplicates().pairs.single()
        repo.mergeDuplicate(pair, manual)
        assertEquals(before.cashCents + 882, budget().cashCents)
        assertEquals(before.spentCents - 882, budget().spentCents)
        assertEquals("REVERSED", db.transactionDao().getById(original)!!.status)
        assertEquals(manual, db.notificationDao().getAll().single().linkedTxId)
        assertEquals(manual, db.pendingDao().getById(id)!!.resolvedTxId)
        assertEquals(1, db.txSourceDao().getForTx(manual).size)
        assertTrue(repo.duplicates().pairs.isEmpty())
        assertTrue(runCatching { repo.mergeDuplicate(pair, original) }.isFailure)
        val undo = repo.duplicates().undo!!
        assertTrue(undo.available)
        repo.undoMerge(undo)
        assertEquals(original, db.notificationDao().getAll().single().linkedTxId)
        assertEquals(original, db.pendingDao().getById(id)!!.resolvedTxId)
        assertEquals(1, db.txSourceDao().getForTx(original).size)
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        assertTrue(runCatching { repo.undoMerge(undo) }.isFailure)
    }

    @Test fun m892UnlinkReturnsWalletAndBankToOnePending() = runBlocking {
        val id = openReviewNotice()
        val bank = n("com.icbc", "bank-892", "交易通知", "支出人民币8.82", missed().postTime + 10_000)
        val row = repo.previewRecovery(listOf(bank)).rows.single()
        repo.recoverVisible(row, bank, row.candidates.single()) { true }
        val tx = repo.addManualExpense(882, bankId, bank.postTime)
        repo.linkPendingReview(repo.previewPendingReview(id), tx)
        val link = repo.duplicates().links.single()
        assertEquals(2, link.count)
        val before = budget()
        repo.unlinkInbox(link)
        assertTrue(db.notificationDao().getAll().all { it.linkedTxId == null })
        assertTrue(db.txSourceDao().getForTx(tx).isEmpty())
        assertEquals(id, repo.dashboard.value.pending.single().id)
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        assertTrue(runCatching { repo.unlinkInbox(link) }.isFailure)
        repo.linkPendingReview(repo.previewPendingReview(id), tx)
        assertEquals(2, db.txSourceDao().getForTx(tx).size)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m892OldLinkDoesNotReappearAfterSeparateBookingAndMerge() = runBlocking {
        val id = openReviewNotice()
        val keep = repo.addManualExpense(882, bankId, missed().postTime)
        repo.linkPendingReview(repo.previewPendingReview(id), keep)
        repo.unlinkInbox(repo.duplicates().links.single())
        val separate = repo.confirmPending(id, PendingConfirmRequest(amountCents = 882,
            cashAccountId = bankId, classification = PendingClassification.EXPENSE))
        repo.mergeDuplicate(repo.duplicates().pairs.single(), keep)
        assertTrue(repo.duplicates().links.isEmpty())
        repo.undoMerge(repo.duplicates().undo!!)
        assertEquals(separate, db.pendingDao().getById(id)!!.resolvedTxId)
        assertTrue(repo.duplicates().links.isEmpty())
    }

    @Test fun m892IncomeExcludesOppositeDirectionAndOutOfWindow() = runBlocking {
        val time = missed().postTime
        val keep = repo.addManualIncome(500, bankId, time)
        val drop = repo.addManualIncome(500, wechatId, time + 10_000)
        repo.addManualIncome(500, wechatId, time + 130_001)
        repo.addManualExpense(500, wechatId, time)
        val before = budget()
        val pair = repo.duplicates().pairs.single()
        assertTrue(runCatching { repo.mergeDuplicate(pair, 9999) }.isFailure)
        repo.mergeDuplicate(pair, keep)
        assertEquals(before.cashCents - 500, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        val undo = repo.duplicates().undo!!
        repo.addManualExpense(331, bankId, time)
        assertTrue(repo.duplicates().undo!!.available)
        db.transactionDao().update(db.transactionDao().getById(keep)!!.copy(merchant = "已修改"))
        assertFalse(repo.duplicates().undo!!.available)
        assertTrue(runCatching { repo.undoMerge(undo) }.isFailure)
        assertEquals("REVERSED", db.transactionDao().getById(drop)!!.status)
    }

    @Test fun m892StaleOrReversedNeverMerged() = runBlocking {
        val time = missed().postTime
        val keep = repo.addManualExpense(500, bankId, time)
        val drop = repo.addManualExpense(500, bankId, time)
        val pair = repo.duplicates().pairs.single()
        repo.reverseTransaction(drop, "test")
        val before = budget()
        assertTrue(runCatching { repo.mergeDuplicate(pair, keep) }.isFailure)
        assertTrue(repo.duplicates().pairs.isEmpty())
        assertNull(repo.duplicates().undo)
        assertEquals(before.cashCents, budget().cashCents)
    }

    @Test fun m891OnlyChosenExpenseLinkedAtBoundaryAndNoReplay() = runBlocking {
        val id = openReviewNotice()
        val time = missed().postTime
        val first = repo.addManualExpense(882, wechatId, time - 120_000)
        val second = repo.addManualExpense(882, bankId, time + 120_000)
        repo.addManualExpense(882, bankId, time + 120_001)
        repo.addManualIncome(882, bankId, time)
        repo.addManualExpense(883, bankId, time)
        val before = budget()
        val review = repo.previewPendingReview(id)
        assertEquals(listOf(first, second), review.candidates.map { it.id })
        assertNull(db.notificationDao().getAll().single().linkedTxId)
        assertTrue(runCatching { repo.linkPendingReview(review, -1) }.isFailure)
        repo.linkPendingReview(review, second)
        assertEquals(second, db.notificationDao().getAll().single().linkedTxId)
        assertEquals(second, db.pendingDao().getById(id)!!.resolvedTxId)
        assertTrue(runCatching { repo.linkPendingReview(review, first) }.isFailure)
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        val replay = missed().copy(receivedAt = System.currentTimeMillis())
        assertEquals("duplicate", repo.recordCapturedNotification(replay).kind)
        assertEquals(5, db.transactionDao().getAll().size)
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
    }

    @Test fun m891StaleReviewCannotLinkOrCreate() = runBlocking {
        val id = openReviewNotice()
        val review = repo.previewPendingReview(id)
        assertTrue(review.candidates.isEmpty())
        val tx = repo.addManualExpense(882, bankId, missed().postTime)
        val request = PendingConfirmRequest(amountCents = 882, cashAccountId = wechatId,
            classification = PendingClassification.EXPENSE)
        assertTrue(runCatching { repo.confirmPending(id, request, review) }.isFailure)
        val next = repo.previewPendingReview(id)
        db.transactionDao().update(db.transactionDao().getById(tx)!!.copy(merchant = "已改"))
        assertTrue(runCatching { repo.linkPendingReview(next, tx) }.isFailure)
        assertNull(db.notificationDao().getAll().single().linkedTxId)
        assertNull(db.pendingDao().getById(id)!!.resolvedTxId)
        repo.confirmPending(id, request, repo.previewPendingReview(id))
        assertEquals(2, db.transactionDao().getAll().size)
    }

    @Test fun m891AlipayIncomeOnlyLinksIncome() = runBlocking {
        val notice = n("com.eg.android.AlipayGphone", "ali", "支付宝", "交易成功 收款金额 8.82", base + 60_000)
        val id = openReviewNotice(notice)
        repo.addManualExpense(882, bankId, notice.postTime)
        val income = repo.addManualIncome(882, bankId, notice.postTime)
        val review = repo.previewPendingReview(id)
        assertEquals(income, review.candidates.single().id)
        val before = budget()
        repo.linkPendingReview(review, income)
        assertEquals(before.cashCents, budget().cashCents)
    }

    @Test fun m891WalletAndBankEvidenceStayTogether() = runBlocking {
        val id = openReviewNotice()
        val bank = n("com.icbc", "bank", "交易通知", "支出人民币8.82", missed().postTime + 10_000)
        val row = repo.previewRecovery(listOf(bank)).rows.single()
        repo.recoverVisible(row, bank, row.candidates.single()) { true }
        val tx = repo.addManualExpense(882, bankId, bank.postTime)
        repo.linkPendingReview(repo.previewPendingReview(id), tx)
        assertEquals(2, db.txSourceDao().getForTx(tx).size)
        assertTrue(db.notificationDao().getAll().all { it.linkedTxId == tx })
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m883PreviewAndLiveUseSameActualPayment() = runBlocking {
        val before = budget()
        val notice = n("com.tencent.mm", "wx-883", "微信支付", "支付凭证", base + 60_000,
            textLines = listOf("订单金额￥20.00", "优惠金额2元", "实付18.00", "收款方 测试小店"))
        assertEquals(1800L, repo.previewRecovery(listOf(notice)).rows.single().amount)
        assertTrue(db.notificationDao().getAll().isEmpty())
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals("created", repo.recordCapturedNotification(notice).kind)
        assertEquals("duplicate", repo.recordCapturedNotification(notice).kind)
        assertEquals(1, repo.previewRecovery(listOf(notice)).known)
        val tx = db.transactionDao().getAll().single()
        assertEquals(TxType.EXPENSE_CASH.name, tx.type)
        assertEquals(1800L, tx.amountCents)
        assertEquals(before.cashCents - 1800, budget().cashCents)
    }

    @Test fun m883AmbiguousPaymentCannotDebit() = runBlocking {
        val before = budget()
        val notice = n("com.tencent.mm", "wx-conflict", "微信支付", "支付成功10元 支付成功20元", base + 61_000)
        repo.recordCapturedNotification(notice)
        assertTrue(db.transactionDao().getAll().isEmpty())
        assertNull(db.pendingDao().getAll().single().knownAmountCents)
        assertEquals(before.cashCents, budget().cashCents)
    }

    @Test fun recoveryPreviewReadOnlyAndRealTimeReplayOnlyCountsOnce() = runBlocking {
        val notice = missed()
        val before = budget()
        val promo = n("com.tencent.mm", "ad", "微信支付", "限时优惠券立即领取", base + 70_000)
        val review = repo.previewRecovery(listOf(notice, promo, missed("another-key")))
        assertEquals(1, review.ignored)
        assertEquals(1, review.known)
        val row = review.rows.single()
        assertEquals(882L, row.amount)
        assertTrue(db.notificationDao().getAll().isEmpty())
        assertTrue(db.pendingDao().getAll().isEmpty())
        repo.recoverVisible(row, notice, null) { true }
        assertEquals(before.cashCents, budget().cashCents)
        val pending = db.pendingDao().getAll().single()
        assertEquals(notice.postTime, pending.occurredAt)
        assertEquals("duplicate", repo.recordCapturedNotification(notice).kind)
        assertEquals("duplicate", repo.recordCapturedNotification(missed("second-key")).kind)
        assertEquals(1, repo.previewRecovery(listOf(notice)).known)
        assertTrue(runCatching { repo.recoverVisible(row, notice, null) { true } }.isFailure)
        val request = PendingConfirmRequest(amountCents = 882, cashAccountId = wechatId,
            classification = PendingClassification.EXPENSE)
        val tx = repo.confirmPending(pending.id, request)
        assertEquals(tx, repo.confirmPending(pending.id, request))
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(before.cashCents - 882, budget().cashCents)
        assertEquals(before.spentCents + 882, budget().spentCents)
        assertEquals(1, db.notificationDao().getAll().size)
    }

    @Test fun recoveryRejectsLiveArrivalAndChangedPosting() = runBlocking {
        val n = missed()
        val row = repo.previewRecovery(listOf(n)).rows.single()
        assertTrue(runCatching { repo.recoverVisible(row, n.copy(text = "changed"), null) { true } }.isFailure)
        assertTrue(db.notificationDao().getAll().isEmpty())
        assertEquals("created", repo.recordCapturedNotification(n).kind)
        assertTrue(runCatching { repo.recoverVisible(row, n, null) { true } }.isFailure)
        assertEquals(1, db.transactionDao().getAll().size)
        assertTrue(db.pendingDao().getAll().isEmpty())
        assertEquals(1, repo.previewRecovery(listOf(n.copy(text = "通知内容更新"))).known)
    }

    @Test fun recoveryRollsBackOnRevocationAndRefusesStaleChoices() = runBlocking {
        val n = missed()
        val row = repo.previewRecovery(listOf(n)).rows.single()
        var checked = 0
        assertTrue(runCatching { repo.recoverVisible(row, n, null) { ++checked == 1 } }.isFailure)
        assertEquals(2, checked)
        assertTrue(db.notificationDao().getAll().isEmpty())
        assertTrue(db.pendingDao().getAllEvidence().isEmpty())
        assertTrue(db.pendingDao().getAll().isEmpty())
        repo.addManualExpense(882, wechatId, n.postTime)
        assertTrue(runCatching { repo.recoverVisible(row, n, null) { true } }.isFailure)
        val latest = repo.previewRecovery(listOf(n)).rows.single()
        assertTrue(runCatching { repo.recoverVisible(latest, n, latest.candidates.single().copy(id = 9090)) { true } }.isFailure)
        assertTrue(db.notificationDao().getAll().isEmpty())
    }

    @Test fun recoveryLinksOnlyChosenManualPaymentWithNoBalanceChange() = runBlocking {
        val n = missed()
        repo.addManualExpense(882, wechatId, n.postTime - 1000, merchant = "第一家")
        val chosen = repo.addManualExpense(882, bankId, n.postTime + 120_000, merchant = "第二家")
        repo.addManualExpense(882, bankId, n.postTime + 120_001, merchant = "第三家")
        val before = budget()
        val row = repo.previewRecovery(listOf(n)).rows.single()
        assertEquals(2, row.candidates.size)
        repo.recoverVisible(row, n, row.candidates.single { it.id == chosen }) { true }
        assertEquals(chosen, db.notificationDao().getAll().single().linkedTxId)
        assertEquals(chosen, db.txSourceDao().getForNotification(db.notificationDao().getAll().single().id).single().txId)
        assertTrue(db.pendingDao().getAll().isEmpty())
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        assertEquals(3, db.transactionDao().getAll().size)
    }

    @Test fun recoveryAttachesSecondNoticeToOpenPaymentAndKeepsTwoRealPaymentsSeparate() = runBlocking {
        val first = missed()
        val second = missed("second", first.postTime + 10_000)
        val third = missed("third", first.postTime + 20_000)
        val rows = repo.previewRecovery(listOf(first, second, third)).rows
        assertEquals(3, rows.size)
        repo.recoverVisible(rows.last(), first, null) { true }
        val next = repo.previewRecovery(listOf(second)).rows.single()
        assertTrue(next.candidates.single().pending)
        repo.recoverVisible(next, second, next.candidates.single()) { true }
        val pending = db.pendingDao().getAll().single()
        assertEquals(2, db.pendingDao().evidenceFor(pending.id).size)
        val tx = repo.confirmPending(pending.id, PendingConfirmRequest(amountCents = 882, cashAccountId = wechatId,
            classification = PendingClassification.EXPENSE))
        assertEquals(2, db.txSourceDao().getForTx(tx).size)
        val distinct = repo.previewRecovery(listOf(third)).rows.single()
        assertEquals(tx, distinct.candidates.single().id)
        repo.recoverVisible(distinct, third, null) { true }
        assertEquals(1, repo.dashboard.value.pending.size)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun recoveryRejectsUnlistedSourcesAndNonNotificationInputs() = runBlocking {
        val n = missed()
        val preview = repo.previewRecovery(listOf(n.copy(source = CaptureSource.SMS),
            n.copy(packageName = "unlisted.com.tencent.mm"), n.copy(postTime = 0), n.copy(notificationKey = null)))
        assertEquals(4, preview.ignored)
        assertTrue(preview.rows.isEmpty())
        assertTrue(db.notificationDao().getAll().isEmpty())
    }

    @Test fun recoveryDoesNotLosePaymentWhenAnOldPromotionUsedItsNotificationSlot() = runBlocking {
        val ad = n("com.tencent.mm", "reused", "微信支付", "限时优惠券立即领取", base + 1000)
        assertEquals("ignored", repo.recordCapturedNotification(ad).kind)
        val payment = missed("reused")
        val row = repo.previewRecovery(listOf(payment)).rows.single()
        repo.recoverVisible(row, payment, null) { true }
        assertEquals(2, db.notificationDao().getAll().size)
        assertEquals(1, db.pendingDao().getAll().size)
        assertEquals(1, repo.previewRecovery(listOf(payment)).known)
        assertTrue(db.transactionDao().getAll().isEmpty())
    }

    @Test fun recoveryAndLiveCallbackCompeteForOneDelivery() = runBlocking {
        val payment = missed()
        val row = repo.previewRecovery(listOf(payment)).rows.single()
        val scan = async(Dispatchers.IO) { runCatching { repo.recoverVisible(row, payment, null) { true } } }
        val live = async(Dispatchers.IO) { repo.recordCapturedNotification(payment) }
        val saved = scan.await()
        val outcome = live.await()
        assertEquals(if (saved.isSuccess) "duplicate" else "created", outcome.kind)
        assertEquals(1, db.notificationDao().getAll().size)
        assertEquals(1, db.pendingDao().getAll().size + db.transactionDao().getAll().size)
    }
}
