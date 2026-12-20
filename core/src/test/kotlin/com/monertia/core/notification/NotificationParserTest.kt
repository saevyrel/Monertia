package com.monertia.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 规则解析器单测：覆盖样例 A/B/C、营销/聊天/物流负样本、信用消费、缺金额、全角金额等。 */
class NotificationParserTest {

    private val parser = NotificationParser()

    private fun captured(
        pkg: String,
        title: String,
        text: String,
        key: String = "key-1",
        postTime: Long = 1_700_000_000_000L,
        source: CaptureSource = CaptureSource.NOTIFICATION,
        subText: String? = null
    ): CapturedNotification = CapturedNotification(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        receivedAt = postTime + 50,
        title = title,
        text = text,
        subText = subText,
        source = source
    )

    private fun parse(
        pkg: String,
        title: String,
        text: String,
        source: CaptureSource = CaptureSource.NOTIFICATION
    ): ParsedNotification = parser.parse(captured(pkg, title, text, source = source))

    // ------------------------------------------------------------ 样例 A

    @Test
    fun shortWechatPaymentWithoutMerchant() {
        val parsed = parse("com.tencent.mm", "微信支付", "已支付¥14.21")
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(1421L, parsed.amountCents)
    }

    @Test
    fun wechatPaymentIsExpenseTransaction() {
        val parsed = parse(
            "com.tencent.mm",
            "微信支付",
            "微信支付凭证：您已支付¥10.00，收款方:瑞幸咖啡"
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(TxKindHint.CASH_EXPENSE, parsed.txKindHint)
        assertEquals(1000L, parsed.amountCents)
        assertEquals("微信", parsed.channel)
        assertEquals(EvidenceType.WALLET_DEBIT, parsed.evidenceType)
        assertTrue("置信度应足够自动入账: ${parsed.confidence}", parsed.confidence >= 70)
        assertEquals("瑞幸咖啡", parsed.merchant)
        assertTrue(parsed.reasons.isNotEmpty())
    }

    @Test
    fun bankSmsExpenseIsTransaction() {
        val parsed = parse(
            "sms",
            "工商银行",
            "【工商银行】您尾号1234账户于12月14日10:30支出10.00元，余额8,888.00元。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(1000L, parsed.amountCents)
        assertEquals("短信", parsed.channel)
        assertEquals(EvidenceType.BANK_SMS, parsed.evidenceType)
        assertTrue(parsed.confidence >= 70)
        // 余额不能被当成交易金额
        assertNotEquals(888_800L, parsed.amountCents)
    }

    @Test
    fun bankAppExpenseIsTransaction() {
        val parsed = parse(
            "com.icbc",
            "工商银行",
            "您尾号1234的账户消费人民币10.00元，可用余额1,234.56元。"
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertEquals(1000L, parsed.amountCents)
        assertEquals("工商银行", parsed.channel)
        assertEquals(EvidenceType.BANK_DEBIT, parsed.evidenceType)
    }

    @Test
    fun carrierTopupConfirmationIsNeutralEvidenceAndNotIncome() {
        val parsed = parse(
            "10086",
            "中国移动",
            "【中国移动】尊敬的用户，您的话费交费金额10.00元已到账，感谢您的使用。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.NEUTRAL_EVIDENCE, parsed.kind)
        assertEquals(EvidenceType.CARRIER_TOPUP_CONFIRMATION, parsed.evidenceType)
        assertEquals(1000L, parsed.amountCents)
        assertEquals("中国移动", parsed.channel)
        // 关键约束：即使有金额也不是收入
        assertEquals(DirectionHint.UNKNOWN, parsed.directionHint)
        assertNotEquals(DirectionHint.INCOME, parsed.directionHint)
        assertNotEquals(DirectionHint.EXPENSE, parsed.directionHint)
    }

    @Test
    fun carrierTopupIsDetectedFromSenderNumberInTitle() {
        val parsed = parse(
            "sms",
            "10086",
            "尊敬的用户，您的话费交费金额10.00元已到账。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.NEUTRAL_EVIDENCE, parsed.kind)
        assertEquals(EvidenceType.CARRIER_TOPUP_CONFIRMATION, parsed.evidenceType)
        assertEquals("中国移动", parsed.channel)
        assertEquals(1000L, parsed.amountCents)
    }

    // ------------------------------------------------------------ 样例 B

    @Test
    fun antiFraudSmsWithTransferAndRefundWordsIsIgnored() {
        val parsed = parse(
            "sms",
            "反诈中心",
            "【反诈中心】警惕！近期出现冒充客服退款、转账诈骗案例，请勿轻信，谨防被骗。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
        assertTrue(parsed.reasons.isNotEmpty())
    }

    // ------------------------------------------------------------ 样例 C

    @Test
    fun wechatTransferWithoutAmountIsPending() {
        val parsed = parse("com.tencent.mm", "微信转账", "[转账] 请收款")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, parsed.pendingKind)
        assertNull(parsed.amountCents)
        assertEquals(DirectionHint.TRANSFER, parsed.directionHint)
        assertEquals(EvidenceType.TRANSFER_PENDING, parsed.evidenceType)
        assertNull(parsed.claimed)
    }

    @Test
    fun wechatRedPacketWithoutAmountIsPending() {
        val parsed = parse("com.tencent.mm", "微信红包", "[微信红包]恭喜发财，大吉大利")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.WECHAT_RED_PACKET, parsed.pendingKind)
        assertNull(parsed.amountCents)
        assertEquals(DirectionHint.UNKNOWN, parsed.directionHint)
        assertEquals(EvidenceType.RED_PACKET, parsed.evidenceType)
        assertNull(parsed.claimed)
    }

    @Test
    fun bareTransferWordInServiceNotificationWithoutAmountIsPending() {
        val parsed = parse("com.tencent.mm", "微信支付", "您有一笔转账待确认")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, parsed.pendingKind)
        assertNull(parsed.amountCents)
    }

    // ------------------------------------------------------------ 负样本

    @Test
    fun marketingIsIgnored() {
        val parsed = parse(
            "com.eg.android.AlipayGphone",
            "支付宝",
            "双12红包雨来袭，支付满10元立减5元，快来领取优惠券！"
        )
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
    }

    @Test
    fun ordinaryChatIsIgnoredEvenWithWalletPackage() {
        val parsed = parse("com.tencent.mm", "张三", "周末一起吃饭吗？我请客")
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
    }

    @Test
    fun chatMentioningTransferIsNotTransaction() {
        val parsed = parse("com.tencent.mm", "李四", "我晚点转账给你，别急")
        assertEquals(ParsedKind.IGNORED, parsed.kind)
    }

    @Test
    fun logisticsIsIgnored() {
        val parsed = parse(
            "sms",
            "菜鸟驿站",
            "【菜鸟驿站】您的包裹已到站，取件码8-1-2345，请及时取件。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.IGNORED, parsed.kind)
    }

    // ------------------------------------------------------------ 待确认

    @Test
    fun paymentActionWithoutAmountBecomesPending() {
        val parsed = parse("com.tencent.mm", "微信支付", "微信支付成功，详情请查看支付账单")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.AMOUNT_MISSING_PAYMENT, parsed.pendingKind)
        assertNull(parsed.amountCents)
        assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
        assertTrue(parsed.reasons.isNotEmpty())
    }

    @Test
    fun incomeActionWithoutAmountBecomesPendingIncome() {
        val parsed = parse(
            "sms",
            "招商银行",
            "【招商银行】您有一笔收款已入账，金额以实际到账为准。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.AMOUNT_MISSING_INCOME, parsed.pendingKind)
        assertNull(parsed.amountCents)
    }

    // ------------------------------------------------------------ 信用消费

    @Test
    fun creditProductsAreCreditExpense() {
        val samples = listOf(
            Triple("com.eg.android.AlipayGphone", "支付宝", "花呗消费提醒：您已使用花呗支付¥88.00"),
            Triple("com.jingdong.app.mall", "京东", "您已使用京东白条支付¥199.00，商户：京东商城"),
            Triple("com.sankuai.meituan", "美团", "您已使用美团月付支付¥36.00"),
            Triple("com.tencent.mm", "微信支付", "微信分付支付成功，金额¥50.00"),
            Triple("com.eg.android.AlipayGphone", "支付宝", "信用购支付成功¥66.00")
        )
        for ((pkg, title, text) in samples) {
            val parsed = parse(pkg, title, text)
            assertEquals("样本：$text", ParsedKind.TRANSACTION, parsed.kind)
            assertEquals("样本：$text", DirectionHint.EXPENSE, parsed.directionHint)
            assertEquals("样本：$text", TxKindHint.CREDIT_EXPENSE, parsed.txKindHint)
            assertNotNull("样本：$text", parsed.creditProduct)
            assertTrue("样本：$text", parsed.amountCents!! > 0L)
        }
    }

    // ------------------------------------------------------------ 退款/还款/收入

    @Test
    fun refundSuccessIsRefundTransaction() {
        val parsed = parse(
            "com.tencent.mm",
            "微信支付",
            "微信支付退款成功，退款金额¥10.00已原路退回"
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.REFUND, parsed.directionHint)
        assertEquals(TxKindHint.REFUND, parsed.txKindHint)
        assertEquals(EvidenceType.REFUND_CONFIRMATION, parsed.evidenceType)
        assertEquals(1000L, parsed.amountCents)
    }

    @Test
    fun repaymentSuccessIsRepaymentTransaction() {
        val parsed = parse(
            "sms",
            "工商银行",
            "【工商银行】您的信用卡还款成功，金额1,000.00元。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.REPAYMENT, parsed.directionHint)
        assertEquals(TxKindHint.REPAYMENT, parsed.txKindHint)
        assertEquals(EvidenceType.REPAYMENT_CONFIRMATION, parsed.evidenceType)
        assertEquals(100_000L, parsed.amountCents)
    }

    @Test
    fun scheduledDeductionIsNotRepaymentTransaction() {
        val parsed = parse(
            "sms",
            "工商银行",
            "【工商银行】您本期账单应还1,000.00元，将于12月20日自动扣款，请保持余额充足。",
            source = CaptureSource.SMS
        )
        // 还款/账单提醒：单独归为 REPAYMENT_REMINDER（不是交易、不是营销、不是还款成功）。
        assertEquals(ParsedKind.REPAYMENT_REMINDER, parsed.kind)
        assertEquals(EvidenceType.REPAYMENT_REMINDER, parsed.evidenceType)
        assertNotEquals(DirectionHint.REPAYMENT, parsed.directionHint)
        assertFalse(parsed.kind == ParsedKind.TRANSACTION)
        assertNull(parsed.amountCents)
    }

    // ------------------------------------------------------------ M6 追加：还款提醒/成功/营销/退款/产品线索

    @Test
    fun repaymentReminderIsDistinctFromSuccessAndMarketing() {
        // 1) 还款提醒（短信/通知同一语义）：不记交易、不是还款成功
        val reminders = listOf(
            Triple("sms", "工商银行", "【工商银行】您本期账单应还1,000.00元，将于12月20日自动扣款，请保持余额充足。"),
            Triple("com.sankuai.meituan", "美团", "美团月付还款提醒：本期应还¥36.00，请及时还款以免影响信用。"),
            Triple("com.eg.android.AlipayGphone", "支付宝", "花呗还款提醒：您有一笔花呗账单待还¥88.00元，最后还款日12月20日。"),
            Triple("com.jingdong.app.mall", "京东", "京东白条账单提醒：本期应还¥199.00，将于12月22日自动扣款。")
        )
        for ((pkg, title, text) in reminders) {
            val parsed = parse(pkg, title, text)
            assertEquals("提醒文本：$text", ParsedKind.REPAYMENT_REMINDER, parsed.kind)
            assertEquals("提醒文本：$text", EvidenceType.REPAYMENT_REMINDER, parsed.evidenceType)
            assertNull("提醒不携带可入账金额：$text", parsed.amountCents)
            assertNotEquals("提醒不是还款交易：$text", TxKindHint.REPAYMENT, parsed.txKindHint)
        }

        // 2) 还款成功：保留产品线索，方向/类型为 REPAYMENT
        val success = parse(
            "com.eg.android.AlipayGphone", "支付宝",
            "花呗还款成功，已还款¥88.00元，当前花呗已还清。"
        )
        assertEquals(ParsedKind.TRANSACTION, success.kind)
        assertEquals(DirectionHint.REPAYMENT, success.directionHint)
        assertEquals(TxKindHint.REPAYMENT, success.txKindHint)
        assertEquals(EvidenceType.REPAYMENT_CONFIRMATION, success.evidenceType)
        assertEquals("花呗", success.creditProduct)
        assertEquals(8800L, success.amountCents)

        // 3) 营销（含还款/免息/提额/到账字样）：不是收入也不是支出，也不是还款
        val marketing = listOf(
            Triple("com.sankuai.meituan", "美团", "美团月付还款立减5元，最高可借¥200000，快来领取优惠券！"),
            Triple("com.eg.android.AlipayGphone", "支付宝", "花呗提额成功，额度提升至¥50000，点击领取免息券，最高可减¥20.00"),
            Triple("com.jingdong.app.mall", "京东", "白条免息券已到账，最高可减¥10.00，限时领取！")
        )
        for ((pkg, title, text) in marketing) {
            val parsed = parse(pkg, title, text)
            assertEquals("营销文本：$text", ParsedKind.IGNORED, parsed.kind)
            assertNull("营销不记金额：$text", parsed.amountCents)
            assertTrue("营销原因应标明：$text", parsed.reasons.any { it.contains("营销") })
        }
    }

    @Test
    fun creditProductCluesArePreservedForConsumptionRepaymentAndRefund() {
        // 消费：京东白条 / 白条 / 花呗 / 美团月付 / 微信分付 均识别为信用消费并携带产品线索
        data class Case(val pkg: String, val title: String, val text: String, val product: String)
        val consumption = listOf(
            Case("com.jingdong.app.mall", "京东", "您已使用京东白条支付¥199.00，商户：京东商城", "京东白条"),
            // 标题也是“京东”时，正文“白条”会归为“京东白条”（同一产品键）；仅正文写“白条”时保留展示名“白条”。
            Case("com.jingdong.app.mall", "京东", "白条支付成功¥20.00", "京东白条"),
            Case("com.tencent.mm", "服务通知", "白条支付成功¥20.00", "白条"),
            Case("com.eg.android.AlipayGphone", "支付宝", "花呗消费提醒：您已使用花呗支付¥88.00", "花呗"),
            Case("com.sankuai.meituan", "美团", "您已使用美团月付支付¥36.00", "美团月付"),
            Case("com.sankuai.meituan", "美团", "美团月付支付成功，金额36.00元", "美团月付"),
            Case("com.tencent.mm", "微信支付", "微信分付支付成功，金额¥50.00", "微信分付")
        )
        for (c in consumption) {
            val parsed = parse(c.pkg, c.title, c.text)
            assertEquals("样本：${c.text}", ParsedKind.TRANSACTION, parsed.kind)
            assertEquals("样本：${c.text}", TxKindHint.CREDIT_EXPENSE, parsed.txKindHint)
            assertEquals("样本：${c.text}", c.product, parsed.creditProduct)
        }

        // 还款成功：不再只有消费才传递产品名
        val repayments = listOf(
            Case("com.jingdong.app.mall", "京东", "京东白条还款成功，已还款¥199.00元", "京东白条"),
            Case("com.eg.android.AlipayGphone", "支付宝", "花呗还款成功，已还款¥88.00元", "花呗"),
            Case("com.tencent.mm", "微信支付", "微信分付还款成功，金额¥50.00", "微信分付")
        )
        for (c in repayments) {
            val parsed = parse(c.pkg, c.title, c.text)
            assertEquals("还款样本：${c.text}", ParsedKind.TRANSACTION, parsed.kind)
            assertEquals("还款样本：${c.text}", DirectionHint.REPAYMENT, parsed.directionHint)
            assertEquals("还款样本：${c.text}", TxKindHint.REPAYMENT, parsed.txKindHint)
            assertEquals("还款样本：${c.text}", c.product, parsed.creditProduct)
        }

        // 退款成功：保留产品线索，方向 REFUND（不是消费/收入）
        val refund = parse(
            "sms", "支付宝",
            "【支付宝】您的花呗退款成功，退款金额¥36.00元已原路退回。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.TRANSACTION, refund.kind)
        assertEquals(DirectionHint.REFUND, refund.directionHint)
        assertEquals(TxKindHint.REFUND, refund.txKindHint)
        assertEquals("花呗", refund.creditProduct)
        assertEquals(3600L, refund.amountCents)

        // 缺少产品名（信用卡还款成功）：不编造产品名，交由待确认选择目标账户
        val generic = parse(
            "sms", "工商银行", "【工商银行】您的信用卡还款成功，金额1,000.00元。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.TRANSACTION, generic.kind)
        assertEquals(DirectionHint.REPAYMENT, generic.directionHint)
        assertNull(generic.creditProduct)
    }

    @Test
    fun refundFailedOrProcessingIsNotRecordedAsRefundOrExpense() {
        val failed = parse(
            "com.tencent.mm", "微信支付", "退款失败：退款金额¥10.00元未退回，请稍后重试。"
        )
        assertEquals(ParsedKind.IGNORED, failed.kind)
        assertNull(failed.amountCents)

        val processing = parse(
            "com.eg.android.AlipayGphone", "支付宝", "花呗退款申请已提交，预计1-3个工作日到账，退款金额¥36.00元。"
        )
        assertEquals(ParsedKind.IGNORED, processing.kind)
        assertNull(processing.amountCents)
    }

    @Test
    fun smsAndNotificationShareSameSemanticDirectionAndProduct() {
        val cases = listOf(
            Triple("您已使用美团月付支付¥36.00", DirectionHint.EXPENSE, TxKindHint.CREDIT_EXPENSE) to "美团月付",
            Triple("花呗还款成功，金额¥88.00元", DirectionHint.REPAYMENT, TxKindHint.REPAYMENT) to "花呗",
            Triple("您的花呗退款成功，退款金额¥36.00元", DirectionHint.REFUND, TxKindHint.REFUND) to "花呗"
        )
        for ((spec, product) in cases) {
            val (text, direction, txKind) = spec
            val viaNotification = parse("com.sankuai.meituan", "美团", text)
            val viaSms = parse("sms", "美团", "【美团】$text", source = CaptureSource.SMS)
            for (parsed in listOf(viaNotification, viaSms)) {
                assertEquals("文本：$text", ParsedKind.TRANSACTION, parsed.kind)
                assertEquals("文本：$text", direction, parsed.directionHint)
                assertEquals("文本：$text", txKind, parsed.txKindHint)
                assertEquals("文本：$text", product, parsed.creditProduct)
            }
        }
    }

    @Test
    fun salaryIncomeIsIncomeTransaction() {
        val parsed = parse(
            "sms",
            "招商银行",
            "【招商银行】您尾号1234账户入账工资人民币10,000.00元。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.INCOME, parsed.directionHint)
        assertEquals(TxKindHint.INCOME, parsed.txKindHint)
        assertEquals(1_000_000L, parsed.amountCents)
        assertTrue(parsed.confidence >= 70)
    }

    @Test
    fun wechatReceiptWithPaymentTitleIsIncome() {
        val parsed = parse("com.tencent.mm", "微信支付", "微信收款到账¥10.00，已存入零钱")
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(DirectionHint.INCOME, parsed.directionHint)
        assertEquals(TxKindHint.INCOME, parsed.txKindHint)
        assertEquals(1000L, parsed.amountCents)
    }

    @Test
    fun transferWithAmountKeepsTransferDirection() {
        val parsed = parse("com.tencent.mm", "微信转账", "[转账] 请收款，转账金额¥100.00")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(DirectionHint.TRANSFER, parsed.directionHint)
        assertEquals(TxKindHint.TRANSFER, parsed.txKindHint)
        assertEquals(EvidenceType.TRANSFER_PENDING, parsed.evidenceType)
        assertEquals(10_000L, parsed.amountCents)
        assertNull(parsed.claimed)
    }

    @Test
    fun claimedTransferStillNeedsUserClassification() {
        val parsed = parse("com.tencent.mm", "微信转账", "[转账] 已收款 ¥100.00")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, parsed.pendingKind)
        assertEquals(true, parsed.claimed)
        assertEquals(10_000L, parsed.amountCents)
    }

    @Test
    fun redPacketWithAmountIsNeverAutoIncome() {
        val parsed = parse("com.tencent.mm", "微信红包", "[微信红包]恭喜发财，大吉大利 5.00元")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        assertEquals(PendingKind.WECHAT_RED_PACKET, parsed.pendingKind)
        assertEquals(500L, parsed.amountCents)
        assertNull(parsed.claimed)
    }

    // ------------------------------------------------------------ 金额格式

    @Test
    fun fullWidthDigitsAndThousandsSeparatorAreParsed() {
        val parsed = parse(
            "com.tencent.mm",
            "微信支付",
            "您已支付￥１，２３４．５６元，商户:测试商户"
        )
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(123_456L, parsed.amountCents)
        assertEquals("测试商户", parsed.merchant)
    }

    @Test
    fun unknownSourceCannotReachHighConfidence() {
        val parsed = parse("com.example.unknown", "", "您已支付10.00元")
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        assertEquals(1000L, parsed.amountCents)
        assertTrue("未知来源必须低置信度，由决策层转待确认", parsed.confidence < 70)
        assertTrue(parsed.reasons.any { it.contains("未知来源") })
    }

    @Test
    fun otpAndEmptyNotificationsAreIgnored() {
        val otp = parse(
            "sms",
            "工商银行",
            "【工商银行】您的验证码为123456，请勿告诉他人。",
            source = CaptureSource.SMS
        )
        assertEquals(ParsedKind.IGNORED, otp.kind)

        val empty = parser.parse(captured("com.example", "", ""))
        assertEquals(ParsedKind.IGNORED, empty.kind)
    }

    @Test
    fun everyParseCarriesConfidenceAndReasons() {
        val samples = listOf(
            captured("com.tencent.mm", "微信支付", "您已支付¥10.00"),
            captured("sms", "反诈中心", "警惕转账诈骗", source = CaptureSource.SMS),
            captured("com.tencent.mm", "微信转账", "[转账] 请收款"),
            captured("com.tencent.mm", "微信支付", "微信支付成功")
        )
        for (sample in samples) {
            val parsed = parser.parse(sample)
            assertTrue("reasons 不能为空：${sample.text}", parsed.reasons.isNotEmpty())
            assertTrue("confidence 必须在 0..100", parsed.confidence in 0..100)
        }
    }
}
