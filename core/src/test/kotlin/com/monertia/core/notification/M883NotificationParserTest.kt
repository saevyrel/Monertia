package com.monertia.core.notification

import org.junit.Assert.*
import org.junit.Test

class M883NotificationParserTest {
    private fun parse(text: String, title: String = "微信支付", pkg: String = "com.tencent.mm") =
        NotificationParser().parse(CapturedNotification(
            packageName = pkg, notificationKey = "test", title = title, text = text,
            postTime = 1000L, receivedAt = 1001L,
            source = if (pkg == "sms") CaptureSource.SMS else CaptureSource.NOTIFICATION
        ))

    private fun alipay(text: String) = parse(text, "支付宝", "com.eg.android.AlipayGphone")

    @Test fun foldedReceipt() {
        val result = parse("支付凭证 订单金额￥２０．００ 优惠金额2元 实付１８．００ 收款方 测试小店")
        assertEquals(1800L, result.amountCents)
        assertEquals(DirectionHint.EXPENSE, result.directionHint)
        assertEquals("测试小店", result.merchant)
    }

    @Test fun payeeIsNotIncome() {
        assertEquals(DirectionHint.EXPENSE, parse("支付金额 12.00 收款方：小店").directionHint)
    }

    @Test fun actualPaidWins() {
        assertEquals(1590L, alipay("支付成功，订单金额30元，优惠14.10元，实际支付15.90").amountCents)
        assertNull(alipay("支付成功，订单金额30元，实付0元").amountCents)
    }

    @Test fun partialRefund() {
        val r = alipay("退款成功 原支付金额100元 退款金额 7.65")
        assertEquals(765L, r.amountCents)
        assertEquals(DirectionHint.REFUND, r.directionHint)
    }

    @Test fun collection() {
        for (r in listOf(alipay("交易成功，收款金额 12.34"), parse("收款成功，收款金额 12.34", "微信收款提醒"),
            alipay("交易成功，收钱码到账12.34元"))) {
            assertEquals(DirectionHint.INCOME, r.directionHint)
            assertEquals(1234L, r.amountCents)
        }
    }

    @Test fun bankDebit() {
        assertEquals(123456L, parse("尾号1234 快捷支付支出人民币-1,234.56，余额人民币8,000.00", "交易通知", "com.icbc").amountCents)
    }

    @Test fun bankIncomeBeatsGenericSuccess() {
        val r = parse("交易成功 工资收入 RMB+1,820.00", "交易通知", "com.icbc")
        assertEquals(DirectionHint.INCOME, r.directionHint)
        assertEquals(182000L, r.amountCents)
    }

    @Test fun invalidActualMustNotFallBackToOrder() {
        for (v in listOf("¥12.345", "10美元")) {
            assertNull(alipay("支付成功 订单金额80元 实付$v").amountCents)
        }
    }

    @Test fun salarySms() {
        val r = parse("工资入账 CNY +5,300.20 可用余额 8500元", "95588", "sms")
        assertEquals(DirectionHint.INCOME, r.directionHint)
        assertEquals(530020L, r.amountCents)
    }

    @Test fun unknownOrInvalidAmounts() {
        for (v in listOf("¥12.345", "12.345元", "12345678901元", "10.00 美元", "2026-12-18", "12:30", "¥1,23.45", "¥10.00USD")) {
            assertNull(v, parse("支付成功 支付金额 $v").amountCents)
        }
    }

    @Test fun referencesOnly() {
        for (v in listOf("优惠金额", "剩余可用额度", "账户余额", "累计消费金额", "手续费")) {
            assertNull(v, parse("支付成功 $v 50元").amountCents)
        }
    }

    @Test fun multiplePayments() {
        val r = parse("支付成功￥10.00 支付成功￥20.00")
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, r.kind)
        assertNull(r.amountCents)
        assertEquals(1000L, parse("支付成功￥10.00 支付成功10元").amountCents)
    }

    @Test fun incomplete() {
        for (v in listOf("未支付", "等待付款", "请付款", "退款处理中", "退款申请已提交，将原路退回", "支付失败", "未付款", "预计退至银行卡")) {
            assertEquals(v, ParsedKind.IGNORED, parse("$v 20元").kind)
        }
    }

    @Test fun quotedPayment() {
        assertEquals(ParsedKind.IGNORED, parse("我这边显示支付成功20元", "小明").kind)
    }
}
