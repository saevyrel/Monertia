package com.monertia.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 采集/解析/决策回归测试（2026-12-16 真机反馈：零钱充值误记收入+支出；OpenCode 自动续费漏记）。
 *
 * 重要：本文件所有通知文本都是**构造的模拟样例**（根据用户截图/OCR 的字段结构拼出的模拟形状），
 * 不是、也不声称是用户真机上的原始通知全文；真实原文仍需用户通过 App 内“采集诊断”导出/提供。
 * 覆盖：
 * 1) 多字段文本合并（BIG_TEXT / TITLE_BIG / TEXT_LINES / MESSAGES / SUMMARY_TEXT）与身份哈希；
 * 2) 自动续费/扣费凭证/免密支付回执（含金额只在 BIG_TEXT/TEXT_LINES/MESSAGES、标题为回执词、
 *    缺金额待确认、未来提醒/开通/失败/聊天负样本）；
 * 3) 零钱充值/提现/余额充值/转入零钱等内部划转：绝不入收入/支出，只进 SELF_TRANSFER 待确认；
 * 4) 银行快捷支付通知只作为佐证附加到内部划转待确认（不自动合并、不只看金额+时间、多候选转待确认）；
 * 5) 普通支付/银行支出/收入/转账/红包回归不变。
 */
class M6CaptureSemanticsTest {

    private val parser = NotificationParser()
    private val t0 = 1_700_000_000_000L

    // ------------------------------------------------------------ 构造辅助（模拟样例，非真实原文）

    private fun captured(
        pkg: String,
        title: String,
        text: String,
        key: String = "key-1",
        postTime: Long = t0,
        receivedAt: Long = postTime + 50,
        source: CaptureSource = CaptureSource.NOTIFICATION,
        subText: String? = null,
        titleBig: String? = null,
        bigText: String? = null,
        summaryText: String? = null,
        textLines: List<String> = emptyList(),
        messages: List<CapturedMessage> = emptyList()
    ): CapturedNotification = CapturedNotification(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        receivedAt = receivedAt,
        title = title,
        text = text,
        subText = subText,
        source = source,
        titleBig = titleBig,
        bigText = bigText,
        summaryText = summaryText,
        textLines = textLines,
        messages = messages
    )

    private fun parse(c: CapturedNotification): ParsedNotification = parser.parse(c)

    /** 模拟微信支付“扣费凭证”详情页被折叠进通知 BigText/多行后的字段形状（构造样例）。 */
    private val openCodeReceiptDetail =
        "扣费凭证 扣费金额 67.49 标价 10.00美元 汇率 1美元=6.749935人民币 " +
            "扣费服务 OpenCode Go/Go Plus 微信自动续费 扣费内容 OpenCode-online-STRIPE " +
            "支付方式 零钱 扣费时间 2026-12-16 11:59:26 备注 你的扣费服务已扣费成功，轻触本消息可查看账单详情"

    /** 模拟银行“向财付通快捷支付转出”的扣款腿通知（构造样例，非真实短信原文）。 */
    private val bankTenpayDebitText =
        "【招商银行】您尾号1234的储蓄卡12月16日11:57向财付通快捷支付转出133.60元，余额5,000.00元。"

    /** 模拟钱包侧“零钱充值成功”通知（构造样例）。 */
    private val walletTopupText = "零钱充值成功，已到账¥133.60"

    private fun pending(
        id: Long = 7L,
        status: PendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
        title: String = "微信支付",
        text: String = walletTopupText,
        amount: Long? = 13360L,
        occurredAt: Long = t0,
        sourcePackage: String = "com.tencent.mm",
        direction: DirectionHint = DirectionHint.TRANSFER
    ): PendingEvent = PendingEvent(
        id = id,
        kind = PendingKind.SELF_TRANSFER,
        status = status,
        directionHint = direction,
        title = title,
        text = text,
        sourcePackage = sourcePackage,
        occurredAt = occurredAt,
        discoveredAt = occurredAt,
        knownAmountCents = amount
    )

    private fun ctx(
        now: Long = t0,
        candidates: List<TxCandidate> = emptyList(),
        existingPending: List<PendingEvent> = emptyList(),
        existingByDeliveryKey: NotificationRecord? = null,
        existingByNotificationKey: NotificationRecord? = null
    ): DecisionContext = DecisionContext(
        existingByDeliveryKey = existingByDeliveryKey,
        existingByNotificationKey = existingByNotificationKey,
        candidates = candidates,
        existingPending = existingPending,
        now = now
    )

    private fun recordFor(c: CapturedNotification, id: Long = 1L): NotificationRecord = NotificationRecord(
        id = id,
        fingerprint = NotificationIdentity.fingerprint(c, 1L),
        contentHash = NotificationIdentity.contentHash(c),
        deliveryKey = NotificationIdentity.deliveryKey(c),
        notificationKey = c.notificationKey,
        packageName = c.packageName,
        title = c.title,
        text = c.text,
        postTime = c.postTime,
        receivedAt = c.receivedAt,
        parse = parser.parse(c),
        status = NotificationRecordStatus.UNPROCESSED
    )

    // ============================================================ 1. 多字段文本合并

    @Test
    fun bigTextOnlyAmountIsCombinedAndParsed() {
        val c = captured(
            "com.tencent.mm", "微信支付", "扣费凭证",
            bigText = openCodeReceiptDetail
        )
        val payloadText = NotificationPayload.effectiveText(c)
        assertTrue("有效正文应包含 BIG_TEXT 金额字段", payloadText.contains("扣费金额 67.49"))
        assertTrue("有效正文应包含扣费服务", payloadText.contains("OpenCode Go/Go Plus 微信自动续费"))
        // 合并去重：TEXT 的“扣费凭证”已被更完整的 BIG_TEXT 包含，不应重复拼接
        assertEquals(1, Regex("扣费凭证").findAll(payloadText).count())

        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(TxKindHint.CASH_EXPENSE, parsed.txKindHint)
        assertEquals(6749L, parsed.amountCents)
        assertEquals("微信", parsed.channel)
        assertTrue("置信度应可自动入账：${parsed.confidence}", parsed.confidence >= 70)
        assertNotNull("应识别扣费服务为商户", parsed.merchant)
        assertTrue(parsed.merchant!!.contains("OpenCode"))
        assertTrue(parsed.reasons.any { it.contains("扣费") || it.contains("自动续费") })
    }

    @Test
    fun textLinesOnlyAmountIsCombinedAndParsed() {
        val c = captured(
            "com.tencent.mm", "微信支付", "扣费凭证",
            textLines = listOf(
                "扣费金额 67.49",
                "扣费服务 OpenCode Go/Go Plus 微信自动续费",
                "支付方式 零钱"
            )
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
        assertTrue(parsed.merchant!!.contains("OpenCode"))
    }

    @Test
    fun messagesOnlyAmountIsCombinedAndParsed() {
        val c = captured(
            "com.tencent.mm", "微信支付", "扣费凭证",
            messages = listOf(
                CapturedMessage(sender = "微信支付", text = "扣费金额 67.49", time = t0),
                CapturedMessage(sender = "微信支付", text = "扣费服务 OpenCode Go/Go Plus 微信自动续费", time = t0 + 10)
            )
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
    }

    @Test
    fun titleBigIsCombinedIntoTitleAndKeepsServiceSemantics() {
        val c = captured(
            "com.tencent.mm", "OPENCODE", "扣费金额 67.49",
            titleBig = "扣费凭证 自动续费"
        )
        val payloadTitle = NotificationPayload.effectiveTitle(c)
        assertTrue(payloadTitle.contains("OPENCODE"))
        assertTrue(payloadTitle.contains("扣费凭证"))
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(6749L, parsed.amountCents)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
    }

    @Test
    fun summaryTextAndSubTextAreCombined() {
        val c = captured(
            "com.tencent.mm", "微信支付", "扣费凭证",
            subText = "扣费金额 67.49",
            summaryText = "OpenCode Go/Go Plus 微信自动续费",
            bigText = "你的扣费服务已扣费成功，轻触本消息可查看账单详情"
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(6749L, parsed.amountCents)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
    }

    @Test
    fun identityHashChangesWhenBigTextChanges() {
        val base = captured("com.tencent.mm", "微信支付", "扣费凭证", key = "wx-1", bigText = "扣费金额 67.49")
        val updated = captured("com.tencent.mm", "微信支付", "扣费凭证", key = "wx-1", bigText = "扣费金额 67.49 扣费服务 OpenCode")
        val same = captured("com.tencent.mm", " 微信支付 ", "扣费凭证  ", key = "wx-1", bigText = "  扣费金额 67.49 ")
        assertNotEquals(NotificationIdentity.contentHash(base), NotificationIdentity.contentHash(updated))
        assertEquals(NotificationIdentity.contentHash(base), NotificationIdentity.contentHash(same))
        assertNotEquals(NotificationIdentity.deliveryKey(base), NotificationIdentity.deliveryKey(updated))
    }

    // ============================================================ 2. OpenCode 自动续费/扣费回执

    @Test
    fun autoRenewalReceiptWithAmountInTextIsExpense() {
        // 用户截图中的扣费信息形状（构造样例）：扣费成功 + 扣费金额 + 扣费服务 + 支付方式零钱
        val c = captured(
            "com.tencent.mm", "微信支付",
            "你的扣费服务已扣费成功，扣费金额 67.49，扣费服务 OpenCode Go/Go Plus 微信自动续费，扣费内容 OpenCode-online-STRIPE，支付方式 零钱"
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(TxKindHint.CASH_EXPENSE, parsed.txKindHint)
        assertEquals(6749L, parsed.amountCents)
        assertTrue("置信度 >= 70：${parsed.confidence}", parsed.confidence >= 70)
        assertTrue(parsed.merchant!!.contains("OpenCode"))
        assertFalse("绝不能把扣费回执当收入", parsed.directionHint == DirectionHint.INCOME)
    }

    @Test
    fun autoRenewalReceiptWithAmountOnlyInBigTextIsExpense() {
        // 模拟旧采集缺陷：TEXT 只有“扣费凭证”，金额/扣费服务只在 BIG_TEXT
        val c = captured(
            "com.tencent.mm", "微信支付", "扣费凭证",
            bigText = openCodeReceiptDetail
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
        assertTrue(parsed.confidence >= 70)
        assertFalse("标价 10.00 美元/汇率 6.749935 不能被当成扣费金额", parsed.amountCents == 1000L || parsed.amountCents == 674_993L)
    }

    @Test
    fun receiptTitleWordsAreNotTreatedAsChat() {
        // 标题可能是“扣费凭证/扣费服务/自动续费服务名”，不在旧 SERVICE_TITLES 列表里
        val cases = listOf(
            captured("com.tencent.mm", "扣费凭证", "OPENCODE 扣费金额 67.49"),
            captured("com.tencent.mm", "扣费服务", "OpenCode Go/Go Plus 微信自动续费 扣费成功 ¥67.49"),
            captured("com.tencent.mm", "OpenCode Go/Go Plus 微信自动续费", "你的扣费服务已扣费成功，扣费金额 67.49")
        )
        for (c in cases) {
            val parsed = parse(c)
            assertEquals("标题=${c.title}", ParsedKind.TRANSACTION, parsed.kind)
            assertEquals("标题=${c.title}", DirectionHint.EXPENSE, parsed.directionHint)
            assertEquals("标题=${c.title}", 6749L, parsed.amountCents)
            assertTrue("标题=${c.title} 置信度=${parsed.confidence}", parsed.confidence >= 70)
        }
    }

    @Test
    fun merchantTitleWithReceiptBodyIsNotChat() {
        // 标题是商户名（如 OPENCODE），正文是扣费凭证：不能按普通聊天忽略
        val c = captured("com.tencent.mm", "OPENCODE", "扣费凭证", bigText = "扣费金额 67.49 扣费服务 OpenCode Go/Go Plus 微信自动续费")
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
    }

    @Test
    fun receiptWithoutAmountBecomesPendingWithClearReason() {
        val c = captured(
            "com.tencent.mm", "微信支付",
            "你的扣费服务已扣费成功，轻触本消息可查看账单详情"
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.AMOUNT_MISSING_PAYMENT, parsed.pendingKind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertNull(parsed.amountCents)
        assertTrue("原因应说明是扣费回执缺金额：${parsed.reasons}", parsed.reasons.any { it.contains("扣费回执") && it.contains("未包含金额") })
    }

    @Test
    fun receiptWithoutAmountOrServiceWordStillPendingWhenTitleIsReceipt() {
        val c = captured("com.tencent.mm", "扣费凭证", "OPENCODE 微信自动续费")
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.AMOUNT_MISSING_PAYMENT, parsed.pendingKind)
        assertNull(parsed.amountCents)
    }

    @Test
    fun autoRenewalContextWithAmountButNoReceiptWordIsExpense() {
        val c = captured("com.tencent.mm", "微信支付", "OpenCode Go/Go Plus 微信自动续费 67.49元")
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
        assertTrue("弱续费语境 + 金额置信度应 >= 70：${parsed.confidence}", parsed.confidence >= 70)
    }

    @Test
    fun autoRenewalFutureReminderIsIgnored() {
        val c = captured(
            "com.tencent.mm", "微信支付",
            "您的 OpenCode Go/Go Plus 微信自动续费将于12月20日自动扣款¥67.49，请保持余额充足"
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertTrue(parsed.reasons.any { it.contains("未来") || it.contains("提醒") || it.contains("将于") })
    }

    @Test
    fun autoRenewalActivationNoticeIsIgnored() {
        val c = captured(
            "com.tencent.mm", "微信支付",
            "已开通 OpenCode Go/Go Plus 微信自动续费，扣费金额 67.49，首月优惠"
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
    }

    @Test
    fun autoRenewalFailureNoticeIsIgnored() {
        val c = captured("com.tencent.mm", "微信支付", "扣费失败：OpenCode Go 微信自动续费，扣费金额 67.49，请检查余额")
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
    }

    @Test
    fun autoDebitSuccessBeatsScheduledWord() {
        // “自动扣款成功”包含 SCHEDULED 的“自动扣款”，但它是已完成回执，不能按未来提醒忽略
        val c = captured("com.tencent.mm", "微信支付", "自动扣款成功，扣费金额 67.49元，扣费服务 OpenCode Go/Go Plus 微信自动续费")
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
    }

    @Test
    fun plainDeductionSuccessIsExpense() {
        val c = captured("com.tencent.mm", "微信支付", "扣费成功，扣费金额 67.49")
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(6749L, parsed.amountCents)
    }

    @Test
    fun friendChatMentioningAutoRenewalIsIgnored() {
        // 标题是联系人名，正文只是聊天里提到“自动续费 + 金额”，不能誤记支出或生成待确认
        val c = captured("com.tencent.mm", "张三", "我开了自动续费，每个月67.49元")
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
    }

    @Test
    fun friendChatMentioningAutoRenewalWithoutAmountIsIgnored() {
        val c = captured("com.tencent.mm", "张三", "我开了自动续费，下个月扣款")
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
    }

    // ============================================================ 3. 零钱充值/提现/内部划转解析

    @Test
    fun walletTopupIsSelfTransferPendingNotIncome() {
        // 用户场景 A 钱包侧（构造样例）：旧解析因“到账”误判收入 +¥133.60
        val c = captured("com.tencent.mm", "微信支付", walletTopupText)
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(EvidenceType.SELF_TRANSFER_NOTICE, parsed.evidenceType)
        assertEquals(DirectionHint.TRANSFER, parsed.directionHint)
        assertEquals(TxKindHint.TRANSFER, parsed.txKindHint)
        assertEquals(13360L, parsed.amountCents)
        assertFalse("绝不方向为收入", parsed.directionHint == DirectionHint.INCOME)
        assertFalse("绝不方向为支出", parsed.directionHint == DirectionHint.EXPENSE)
        assertTrue(parsed.reasons.any { it.contains("内部划转") })
    }

    @Test
    fun walletTopupWithoutAmountIsSelfTransferPending() {
        val c = captured("com.tencent.mm", "微信支付", "零钱充值成功，点击查看详情")
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertNull(parsed.amountCents)
        assertTrue(parsed.reasons.any { it.contains("未包含金额") })
    }

    @Test
    fun walletGenericRechargeSuccessIsSelfTransferNotIncome() {
        // 未写“零钱/余额”，仅“充值成功，已到账”：钱包渠道下仍按充值待确认，绝不自动记收入
        val c = captured("com.tencent.mm", "微信支付", "充值成功，已到账¥133.60")
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(13360L, parsed.amountCents)
        assertFalse(parsed.directionHint == DirectionHint.INCOME)
    }

    @Test
    fun walletWithdrawalIsSelfTransferPending() {
        val c = captured("com.tencent.mm", "微信支付", "零钱提现成功，¥100.00已到账银行卡")
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(10000L, parsed.amountCents)
        assertTrue(parsed.reasons.any { it.contains("提现") || it.contains("转出") })
    }

    @Test
    fun bankExplicitTopupNoticeIsSelfTransferPending() {
        // 用户场景 A 银行侧若明确写“充值/转入零钱”：也只进内部划转待确认
        val c = captured(
            "sms", "银行/运营商短信 95555",
            "【招商银行】您尾号1234的储蓄卡12月16日11:56向财付通快捷支付充值133.60元，余额5,000.00元。",
            source = CaptureSource.SMS
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(13360L, parsed.amountCents)
        assertEquals("短信", parsed.channel)
    }

    @Test
    fun bankTransferToWalletNoticeIsSelfTransferPending() {
        val c = captured(
            "sms", "银行/运营商短信 95588",
            "【工商银行】您尾号1234账户转入零钱133.60元。",
            source = CaptureSource.SMS
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(13360L, parsed.amountCents)
    }

    @Test
    fun bankWithdrawalNoticeIsSelfTransferPending() {
        val c = captured(
            "sms", "银行/运营商短信 95588",
            "【工商银行】您尾号1234账户提现133.60元已到账。",
            source = CaptureSource.SMS
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(13360L, parsed.amountCents)
    }

    @Test
    fun bankIncomeFromTenpayIsSelfTransferNotIncome() {
        // 银行短信“收入/入账 + 对方财付通/零钱”通常是零钱提现到卡（内部划转），不能记成收入
        val c = captured(
            "sms", "银行/运营商短信 95555",
            "【招商银行】您尾号1234账户收入133.60元，对方户名：财付通。",
            source = CaptureSource.SMS
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        assertEquals(13360L, parsed.amountCents)
        assertFalse(parsed.directionHint == DirectionHint.INCOME)
    }

    @Test
    fun bankSalaryIncomeIsStillIncome() {
        val c = captured(
            "sms", "招商银行",
            "【招商银行】您尾号1234账户入账工资人民币10,000.00元。",
            source = CaptureSource.SMS
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.INCOME, parsed.directionHint)
        assertEquals(1_000_000L, parsed.amountCents)
    }

    @Test
    fun ordinaryBankDebitIsStillExpense() {
        val c = captured(
            "sms", "工商银行",
            "【工商银行】您尾号1234账户于10:30支出10.00元，余额8,888.00元。",
            source = CaptureSource.SMS
        )
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(1000L, parsed.amountCents)
    }

    @Test
    fun ordinaryBankTenpayDebitIsStillExpenseWhenNoTopupPending() {
        // 银行“财付通快捷支付转出”本身仍是普通支出（由决策层决定是否附加到内部划转待确认）
        val c = captured("sms", "银行/运营商短信 95555", bankTenpayDebitText, source = CaptureSource.SMS)
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(13360L, parsed.amountCents)
        assertFalse("财付通快捷支付转出不是内部划转提示本身", parsed.pendingKind == PendingKind.SELF_TRANSFER)
    }

    @Test
    fun ordinaryWechatPaymentIsStillExpense() {
        val c = captured("com.tencent.mm", "微信支付", "微信支付凭证：您已支付¥10.00，收款方:瑞幸咖啡")
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(1000L, parsed.amountCents)
        assertEquals("瑞幸咖啡", parsed.merchant)
    }

    @Test
    fun incomeIntoWalletIsStillIncome() {
        // “微信收款到账，已存入零钱”是收入，不能被“零钱+存入”误判成充值划转
        val c = captured("com.tencent.mm", "微信支付", "微信收款到账¥10.00，已存入零钱")
        val parsed = parse(c)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.INCOME, parsed.directionHint)
        assertEquals(TxKindHint.INCOME, parsed.txKindHint)
        assertEquals(1000L, parsed.amountCents)
    }

    @Test
    fun topupMarketingIsIgnored() {
        val c = captured("com.tencent.mm", "微信支付", "零钱充值立减5元，快来领取优惠券！")
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
    }

    @Test
    fun withdrawFeeMarketingIsIgnored() {
        val c = captured("com.tencent.mm", "微信支付", "提现免手续费，快来体验")
        val parsed = parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
    }

    @Test
    fun transferAndRedPacketRegressionsArePreserved() {
        val transfer = parse(captured("com.tencent.mm", "微信转账", "[转账] 请收款，转账金额¥100.00"))
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, transfer.kind)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, transfer.pendingKind)
        assertEquals(10000L, transfer.amountCents)

        val redPacket = parse(captured("com.tencent.mm", "微信红包", "[微信红包]恭喜发财，大吉大利 5.00元"))
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, redPacket.kind)
        assertEquals(PendingKind.WECHAT_RED_PACKET, redPacket.pendingKind)
        assertEquals(500L, redPacket.amountCents)
    }

    // ============================================================ 4. 决策层：内部划转待确认与佐证附加

    @Test
    fun selfTransferWalletNoticeCreatesPendingNotTransaction() {
        val c = captured("com.tencent.mm", "微信支付", walletTopupText)
        val parsed = parse(c)
        val decision = NotificationDecisions.decide(c, parsed, ctx(now = t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingKind.SELF_TRANSFER, decision.pendingKind)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, decision.pendingStatus)
        assertEquals(EvidenceType.SELF_TRANSFER_NOTICE, decision.evidenceType)
        assertEquals(TxSourceRole.WALLET, decision.sourceRole)
        assertFalse(decision.action == IngestAction.CREATE_TRANSACTION)
    }

    @Test
    fun selfTransferWithoutAmountWaitsForAmount() {
        val c = captured("com.tencent.mm", "微信支付", "零钱充值成功，点击查看详情")
        val parsed = parse(c)
        val decision = NotificationDecisions.decide(c, parsed, ctx(now = t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingKind.SELF_TRANSFER, decision.pendingKind)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, decision.pendingStatus)
    }

    @Test
    fun laterBankNoticeAttachesEvidenceToOpenSelfTransferPending() {
        // 用户场景 A：11:56 钱包零钱充值 → 11:57 银行“财付通快捷支付转出”
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-1", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val parsed = parse(bank)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        val decision = NotificationDecisions.decide(
            bank, parsed, ctx(now = t0 + 60_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.ATTACH_EVIDENCE, decision.action)
        assertEquals(7L, decision.targetPendingId)
        assertEquals(PendingKind.SELF_TRANSFER, decision.pendingKind)
        assertEquals(EvidenceType.BANK_SMS, decision.evidenceType)
        assertEquals(TxSourceRole.BANK_SMS, decision.sourceRole)
        assertNull("不自动创建/关联交易", decision.targetTxId)
        assertTrue(decision.reason.contains("财付通") || decision.reason.contains("支付通道"))
    }

    @Test
    fun bankNoticeWithoutRailHintIsNotAttachedEvenWithSameAmountAndTime() {
        // 同金额、同时间但银行通知没有财付通/微信/快捷支付等通道语义：不得仅凭金额+时间并入内部划转
        val bank = captured(
            "sms", "工商银行",
            "【工商银行】您尾号1234账户于11:57支出133.60元，余额5,000.00元。",
            key = "sms-bank-2", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val parsed = parse(bank)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        val decision = NotificationDecisions.decide(
            bank, parsed, ctx(now = t0 + 60_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
        assertNull(decision.targetPendingId)
    }

    @Test
    fun bankNoticeWithSpecificMerchantIsNotAttached() {
        // 银行通知带具体消费商户（瑞幸咖啡）：不是零钱充值的扣款腿，不能被并入内部划转
        val bank = captured(
            "sms", "工商银行",
            "【工商银行】您尾号1234账户向财付通快捷支付转出133.60元，商户名称:瑞幸咖啡。",
            key = "sms-bank-3", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val parsed = parse(bank)
        assertEquals("瑞幸咖啡", parsed.merchant)
        val decision = NotificationDecisions.decide(
            bank, parsed, ctx(now = t0 + 60_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun bankNoticeOutsideWindowIsNotAttached() {
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-4", postTime = t0 + 200_000L, receivedAt = t0 + 200_050L,
            source = CaptureSource.SMS
        )
        val decision = NotificationDecisions.decide(
            bank, parse(bank), ctx(now = t0 + 200_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun bankNoticeWithDifferentAmountIsNotAttached() {
        val bank = captured(
            "sms", "银行/运营商短信 95555",
            "【招商银行】您尾号1234的储蓄卡12月16日11:57向财付通快捷支付转出133.61元，余额5,000.00元。",
            key = "sms-bank-5", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val decision = NotificationDecisions.decide(
            bank, parse(bank), ctx(now = t0 + 60_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun bankNoticeWithMultipleOpenSelfTransferPendingsBecomesPendingNotExpense() {
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-6", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val decision = NotificationDecisions.decide(
            bank, parse(bank),
            ctx(
                now = t0 + 60_050L,
                existingPending = listOf(pending(id = 7L), pending(id = 8L))
            )
        )
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingKind.SUSPECTED_DUPLICATE, decision.pendingKind)
        assertNull(decision.targetPendingId)
        assertEquals("多候选时绝不任选、也不自动记支出", PendingStatus.WAITING_FOR_CLASSIFICATION, decision.pendingStatus)
    }

    @Test
    fun secondExplicitSelfTransferNoticeAttachesToOpenPending() {
        // 银行明确写“向微信零钱充值” + 钱包“零钱充值成功”（同一事件的两条明确划转通知）
        val bankTopup = captured(
            "sms", "银行/运营商短信 95555",
            "【招商银行】您尾号1234的储蓄卡12月16日11:56向微信零钱充值133.60元，余额5,000.00元。",
            key = "sms-topup-1", postTime = t0 + 30_000L, receivedAt = t0 + 30_050L,
            source = CaptureSource.SMS
        )
        val parsed = parse(bankTopup)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        val decision = NotificationDecisions.decide(
            bankTopup, parsed, ctx(now = t0 + 30_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.ATTACH_EVIDENCE, decision.action)
        assertEquals(7L, decision.targetPendingId)
        assertEquals(TxSourceRole.BANK_SMS, decision.sourceRole)
    }

    @Test
    fun oppositeFlowSelfTransferIsNotAttached() {
        // 充值流入 vs 提现流出：金额相同也不互相附加
        val withdraw = captured(
            "com.tencent.mm", "微信支付", "零钱提现成功，¥133.60已到账银行卡",
            key = "wx-withdraw-1", postTime = t0 + 30_000L, receivedAt = t0 + 30_050L
        )
        val parsed = parse(withdraw)
        assertEquals(PendingKind.SELF_TRANSFER, parsed.pendingKind)
        val decision = NotificationDecisions.decide(
            withdraw, parsed, ctx(now = t0 + 30_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingKind.SELF_TRANSFER, decision.pendingKind)
    }

    @Test
    fun secondSameChannelWalletTopupNoticeCreatesNewPendingInsteadOfMerging() {
        // 同一钱包渠道连续两条同金额“零钱充值成功”可能是两笔真实充值：不自动并成一条待确认
        val second = captured(
            "com.tencent.mm", "微信支付", walletTopupText,
            key = "wx-topup-2", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L
        )
        val decision = NotificationDecisions.decide(
            second, parse(second), ctx(now = t0 + 60_050L, existingPending = listOf(pending(id = 7L)))
        )
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingKind.SELF_TRANSFER, decision.pendingKind)
        assertNull(decision.targetPendingId)
    }

    @Test
    fun bankDebitNoticeDoesNotAttachToWithdrawalPending() {
        // 待确认是“零钱提现到银行卡”（OUT）；银行扣款通知（财付通快捷支付转出）是充值腿，不能作为提现佐证
        val withdrawPending = pending(
            id = 11L, title = "微信支付", text = "零钱提现成功，¥133.60已到账银行卡"
        )
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-10", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val decision = NotificationDecisions.decide(
            bank, parse(bank), ctx(now = t0 + 60_050L, existingPending = listOf(withdrawPending))
        )
        assertFalse(decision.action == IngestAction.ATTACH_EVIDENCE)
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun bankNoticeCanFillAmountOfMissingAmountSelfTransferPending() {
        // 钱包通知缺金额 → 银行快捷支付通知带金额：作为佐证附加并补金额
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-7", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val missingAmountPending = pending(id = 9L, status = PendingStatus.WAITING_FOR_AMOUNT, amount = null)
        val decision = NotificationDecisions.decide(
            bank, parse(bank), ctx(now = t0 + 60_050L, existingPending = listOf(missingAmountPending))
        )
        assertEquals(IngestAction.ATTACH_EVIDENCE, decision.action)
        assertEquals(9L, decision.targetPendingId)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, decision.pendingStatus)
    }

    @Test
    fun bankNoticeFirstWithNoPendingStillAutoPostsExpense() {
        // 旧行为保留：没有内部划转待确认时，银行“财付通快捷支付转出”仍自动记支出（普通支付不能回归）
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-8", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val decision = NotificationDecisions.decide(bank, parse(bank), ctx(now = t0 + 60_050L))
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun bankNoticeLinksToExistingWalletExpenseInsteadOfAttaching() {
        // 银行先到已自动记支出，随后银行短信（不同 role）到达：仍按原逻辑关联到已有交易，不重复入账
        val bank = captured(
            "sms", "银行/运营商短信 95555", bankTenpayDebitText,
            key = "sms-bank-9", postTime = t0 + 60_000L, receivedAt = t0 + 60_050L,
            source = CaptureSource.SMS
        )
        val existingExpense = TxCandidate(
            txId = 21L,
            amountCents = 13360L,
            direction = DirectionHint.EXPENSE,
            type = null,
            merchant = null,
            occurredAt = t0 + 59_000L,
            channels = setOf("招商银行"),
            roles = setOf(TxSourceRole.BANK_APP.name),
            hasBankSource = true
        )
        val decision = NotificationDecisions.decide(
            bank, parse(bank),
            ctx(
                now = t0 + 60_050L,
                candidates = listOf(existingExpense),
                existingPending = listOf(pending(id = 7L))
            )
        )
        assertEquals(IngestAction.LINK_TO_TX, decision.action)
        assertEquals(21L, decision.targetTxId)
    }

    @Test
    fun autoRenewalReceiptDecisionCreatesTransaction() {
        val c = captured("com.tencent.mm", "微信支付", "扣费凭证", bigText = openCodeReceiptDetail)
        val decision = NotificationDecisions.decide(c, parse(c), ctx(now = t0))
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
        assertEquals(TxSourceRole.WALLET, decision.sourceRole)
    }

    @Test
    fun autoRenewalMissingAmountDecisionCreatesPending() {
        val c = captured("com.tencent.mm", "微信支付", "你的扣费服务已扣费成功，轻触本消息可查看账单详情")
        val decision = NotificationDecisions.decide(c, parse(c), ctx(now = t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingKind.AMOUNT_MISSING_PAYMENT, decision.pendingKind)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, decision.pendingStatus)
    }

    @Test
    fun duplicateSelfTransferDeliveryIsIgnored() {
        val c = captured("com.tencent.mm", "微信支付", walletTopupText, key = "wx-topup-dup")
        val existing = recordFor(c, id = 3L)
        val decision = NotificationDecisions.decide(
            c, parse(c), ctx(now = t0, existingByDeliveryKey = existing)
        )
        assertEquals(IdentityDecision.DUPLICATE_DELIVERY, decision.identity)
        assertEquals(IngestAction.IGNORE, decision.action)
        assertEquals(3L, decision.duplicateOfNotificationId)
    }

    // ============================================================ 5. 待确认状态机

    @Test
    fun selfTransferPendingStateMachineFlowsToConfirmed() {
        val c = captured("com.tencent.mm", "微信支付", walletTopupText)
        val parsed = parse(c)
        var event = PendingStateMachine.create(parsed, c, now = t0)
        assertEquals(PendingKind.SELF_TRANSFER, event.kind)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, event.status)
        assertEquals(13360L, event.knownAmountCents)
        assertEquals("微信零钱", event.counterparty)
        assertTrue("待确认说明应提示内部划转/不计收支", event.note.contains("内部划转"))
        assertFalse("内部划转不等待领取", event.status == PendingStatus.WAITING_FOR_CLAIM)

        event = PendingStateMachine.classify(event, DirectionHint.TRANSFER, TxKindHint.TRANSFER, now = t0)
        assertEquals(PendingStatus.READY_TO_CONFIRM, event.status)
        val confirmed = PendingStateMachine.confirm(event, txId = 88L, now = t0)
        assertEquals(PendingStatus.CONFIRMED, confirmed.status)
        assertEquals(88L, confirmed.resolvedTxId)
    }

    @Test
    fun selfTransferPendingWithoutAmountWaitsThenAcceptsEvidence() {
        val c = captured("com.tencent.mm", "微信支付", "零钱充值成功，点击查看详情")
        var event = PendingStateMachine.create(parse(c), c, now = t0)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, event.status)
        assertNull(event.knownAmountCents)
        event = PendingStateMachine.applyEvidence(
            event,
            AmountEvidence(
                pendingEventId = 1L,
                source = AmountEvidenceSource.LATER_NOTIFICATION,
                amountCents = 13360L,
                confidence = 90,
                rawRef = "notification:2",
                createdAt = t0 + 60_000L
            ),
            now = t0 + 60_000L
        )
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, event.status)
        assertEquals(13360L, event.knownAmountCents)
        event = PendingStateMachine.classify(event, DirectionHint.TRANSFER, TxKindHint.TRANSFER, now = t0 + 60_000L)
        assertEquals(PendingStatus.READY_TO_CONFIRM, event.status)
    }

    @Test
    fun selfTransferStateMachineFallbackUsesSelfTransferKind() {
        val c = captured("com.tencent.mm", "微信支付", walletTopupText)
        val parsed = parse(c).copy(pendingKind = null)
        val event = PendingStateMachine.create(parsed, c, now = t0)
        assertEquals(PendingKind.SELF_TRANSFER, event.kind)
    }
}
