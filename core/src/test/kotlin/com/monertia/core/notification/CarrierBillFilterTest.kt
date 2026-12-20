package com.monertia.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierBillFilterTest {

    private val parser = NotificationParser()

    private fun sms(sender: String, title: String, text: String, key: String = "k-1"): CapturedNotification =
        CapturedNotification(
            packageName = sender,
            notificationKey = key,
            postTime = 1_700_000_000_000L,
            receivedAt = 1_700_000_000_050L,
            title = title,
            text = text,
            source = CaptureSource.SMS
        )

    private fun notify(pkg: String, title: String, text: String, key: String = "n-1"): CapturedNotification =
        CapturedNotification(
            packageName = pkg,
            notificationKey = key,
            postTime = 1_700_000_000_000L,
            receivedAt = 1_700_000_000_050L,
            title = title,
            text = text,
            source = CaptureSource.NOTIFICATION
        )

    @Test
    fun chinaMobileMonthlyBillWithExpenseAndPaymentWordsIsIgnored() {
        val c = sms(
            "10086",
            "中国移动",
            "【中国移动】您2026年11月本月账单已出，账期11月1日-11月30日，当月消费汇总128.50元，应缴128.50元，请及时缴费。"
        )
        val parsed = parser.parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
        assertEquals(DirectionHint.UNKNOWN, parsed.directionHint)
        val decision = NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt))
        assertEquals(IngestAction.IGNORE, decision.action)
    }

    @Test
    fun chinaUnicomStatementReadyIsIgnored() {
        val c = sms("10010", "中国联通", "【中国联通】尊敬的用户，您的月度账单已出，话费账单金额99.00元，请于25日前缴费。")
        val parsed = parser.parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertEquals(IngestAction.IGNORE, NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt)).action)
    }

    @Test
    fun chinaTelecomAmountDueIsIgnored() {
        val c = sms("10000", "中国电信", "【中国电信】您本账期应缴通信费156.80元，待缴金额156.80元，账户账单详情可登录查询。")
        val parsed = parser.parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertEquals(IngestAction.IGNORE, NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt)).action)
    }

    @Test
    fun allRequiredCarrierBillMarkersAreIgnored() {
        val markers = listOf(
            "本月账单", "月度账单", "账期", "账单已出", "应缴", "待缴",
            "套餐费", "月租", "通信费", "话费账单", "费用明细", "账户账单",
            "当月消费汇总", "账单金额"
        )
        for ((idx, marker) in markers.withIndex()) {
            val c = sms("10086", "中国移动", "【中国移动】您的${marker}为88.60元，消费88.60元，请核对。", key = "m-$idx")
            val parsed = parser.parse(c)
            assertEquals("marker=$marker 应为 IGNORED", ParsedKind.IGNORED, parsed.kind)
            assertNull("marker=$marker 不应提取交易金额", parsed.amountCents)
            val d = NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt))
            assertEquals("marker=$marker 决策应为 IGNORE", IngestAction.IGNORE, d.action)
        }
    }

    @Test
    fun packageRentAndDetailAndBoundaryWithTopupWordAreIgnored() {
        val samples = listOf(
            "【中国移动】本月套餐费59.00元，月租39.00元，费用明细合计98.00元。",
            "【中国联通】账单已出，消费120.00元，账单金额120.00元，充值成功可自动抵扣。"
        )
        for ((i, text) in samples.withIndex()) {
            val c = sms("sms", "10086", text, key = "b-$i")
            val parsed = parser.parse(c)
            assertEquals(ParsedKind.IGNORED, parsed.kind)
            assertEquals(IngestAction.IGNORE, NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt)).action)
        }
    }

    @Test
    fun decisionLayerSecondGuardBlocksForgedCarrierBillTransaction() {
        val c = sms("10086", "中国移动", "【中国移动】您本月账单金额198.00元，请及时缴费。")
        val forged = ParsedNotification(
            kind = ParsedKind.TRANSACTION,
            amountCents = 19800L,
            directionHint = DirectionHint.EXPENSE,
            txKindHint = TxKindHint.CASH_EXPENSE,
            channel = "中国移动",
            confidence = 95,
            reasons = listOf("forged expense"),
            evidenceType = EvidenceType.PAYMENT_CONFIRMATION
        )
        val decision = NotificationDecisions.decide(c, forged, DecisionContext(now = c.receivedAt))
        assertEquals(IngestAction.IGNORE, decision.action)
        assertEquals(EvidenceType.UNKNOWN, decision.evidenceType)
    }

    @Test
    fun carrierTopupConfirmationsRemainNeutralEvidence() {
        val phrases = listOf("充值成功", "充值到账", "话费充值成功", "交费成功", "交费金额50.00元已到账")
        for ((i, p) in phrases.withIndex()) {
            val c = sms("10086", "中国移动", "【中国移动】尊敬的用户，您的话费$p，感谢使用（50.00元）。", key = "t-$i")
            val parsed = parser.parse(c)
            assertEquals("phrase=$p 应为 NEUTRAL_EVIDENCE", ParsedKind.NEUTRAL_EVIDENCE, parsed.kind)
            assertEquals(EvidenceType.CARRIER_TOPUP_CONFIRMATION, parsed.evidenceType)
            assertEquals(DirectionHint.UNKNOWN, parsed.directionHint)
            assertNotEquals(DirectionHint.INCOME, parsed.directionHint)
            assertNotEquals(DirectionHint.EXPENSE, parsed.directionHint)
            val d = NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt))
            assertEquals(IngestAction.IGNORE, d.action)
        }
    }

    @Test
    fun realWalletAndBankPaymentsForCarrierBillStillCreateTransaction() {
        val wx = notify("com.tencent.mm", "微信支付", "已支付¥50.00，收款方：中国移动话费账单")
        val wxParsed = parser.parse(wx)
        assertEquals(ParsedKind.TRANSACTION, wxParsed.kind)
        assertEquals(DirectionHint.EXPENSE, wxParsed.directionHint)
        assertEquals(5000L, wxParsed.amountCents)
        assertTrue(wxParsed.confidence >= 70)
        assertEquals(
            IngestAction.CREATE_TRANSACTION,
            NotificationDecisions.decide(wx, wxParsed, DecisionContext(now = wx.receivedAt)).action
        )

        val ali = notify("com.eg.android.AlipayGphone", "支付宝", "您已付款¥100.00，收款方：中国联通通信费")
        val aliParsed = parser.parse(ali)
        assertEquals(ParsedKind.TRANSACTION, aliParsed.kind)
        assertEquals(10000L, aliParsed.amountCents)
        assertEquals(
            IngestAction.CREATE_TRANSACTION,
            NotificationDecisions.decide(ali, aliParsed, DecisionContext(now = ali.receivedAt)).action
        )
    }

    @Test
    fun strongTopupCompletionWithDescriptiveBillWordsStaysNeutralEvidence() {
        val samples = listOf(
            "【中国移动】通信费充值成功，费用明细如下：充值金额50.00元，当前话费余额80.00元。",
            "【中国电信】您的话费交费成功，交费金额50.00元已到账，套餐费及费用明细可在App查询。",
            "【中国联通】尊敬的用户，您的话费充值到账50.00元，本账期通信费可正常抵扣。",
            "【中国移动】话费充值成功50.00元，月租扣费详情请查看费用明细。"
        )
        for ((i, text) in samples.withIndex()) {
            val c = sms("10086", "中国移动", text, key = "mix-$i")
            val parsed = parser.parse(c)
            assertEquals("sample=$text 应保留为 NEUTRAL_EVIDENCE", ParsedKind.NEUTRAL_EVIDENCE, parsed.kind)
            assertEquals(EvidenceType.CARRIER_TOPUP_CONFIRMATION, parsed.evidenceType)
            assertEquals(DirectionHint.UNKNOWN, parsed.directionHint)
            assertEquals(5000L, parsed.amountCents)
            val d = NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt))
            assertEquals(IngestAction.IGNORE, d.action)
            assertEquals(EvidenceType.CARRIER_TOPUP_CONFIRMATION, d.evidenceType)
        }
    }

    @Test
    fun decisionLayerBlocksForgedTransactionEvenOnStrongTopupWithDetailWords() {
        val c = sms("10086", "中国移动", "【中国移动】通信费充值成功，费用明细如下：50.00元。")
        val forged = ParsedNotification(
            kind = ParsedKind.TRANSACTION,
            amountCents = 5000L,
            directionHint = DirectionHint.EXPENSE,
            txKindHint = TxKindHint.CASH_EXPENSE,
            channel = "中国移动",
            confidence = 95,
            reasons = listOf("forged tx"),
            evidenceType = EvidenceType.PAYMENT_CONFIRMATION
        )
        val decision = NotificationDecisions.decide(c, forged, DecisionContext(now = c.receivedAt))
        assertEquals(IngestAction.IGNORE, decision.action)
        assertEquals(EvidenceType.CARRIER_TOPUP_CONFIRMATION, decision.evidenceType)
    }

    @Test
    fun statementWithIfAlreadyPaidPhraseRemainsIgnored() {
        val c = sms("10086", "中国移动", "【中国移动】您本月账单已出，应缴通信费88.00元，若已交费请忽略。")
        val parsed = parser.parse(c)
        assertEquals(ParsedKind.IGNORED, parsed.kind)
        assertNull(parsed.amountCents)
        val decision = NotificationDecisions.decide(c, parsed, DecisionContext(now = c.receivedAt))
        assertEquals(IngestAction.IGNORE, decision.action)
    }
}
