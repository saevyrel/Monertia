/*
 * Alipay statement tests adapted from SmartLedger's BillImportTest.kt (MIT License,
 * Copyright (c) 2026 SmartLedger). See StatementParser.kt for the full MIT notice.
 */
package com.monertia.core.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatementParserAlipayTest {

    private val fixtures = StatementTestFixtures

    private fun parseAlipay(body: String): ParsedStatement =
        StatementParser.parse(fixtures.csv(body), "alipay.csv")

    @Test
    fun alipayOldFormatRefundColumnPairsAndCreditShopIsCredit() {
        val parsed = StatementParser.parse(
            StatementTestFixtures.ALIPAY_OLD_SAMPLE.toByteArray(Charsets.UTF_8),
            "alipay.csv"
        )
        assertNull(parsed.error)
        assertEquals(StatementChannel.ALIPAY, parsed.channel)
        assertTrue(parsed.rows.all { it.channel == StatementChannel.ALIPAY && it.sourceSystem == "alipay" })
        // 5 行原始明细 + 1 行由 0002 成功退款列生成的 synthetic 退款。
        assertEquals(6, parsed.rows.size)
        assertTrue(parsed.rows.none { it.orderId == "202612080004#refund" })

        val hema = parsed.rows.first { it.orderId == "202612080001" }
        assertEquals(StatementDirection.EXPENSE, hema.direction)
        assertEquals(2680L, hema.amountCents)
        assertEquals("盒马", hema.counterparty)
        assertEquals("购物", hema.merchant)
        assertNull(hema.payMethod) // 旧版支付宝表没有收/付款方式列，不臆造资金账户
        assertNull(hema.productHint)
        assertEquals("即时到账", hema.rawType)
        assertEquals("交易成功", hema.status)
        // 旧版表用付款时间（12:16:05），不是交易创建时间（12:16:00）。
        assertEquals(StatementTestFixtures.shanghai("2026-12-08 12:16:05"), hema.occurredAt)

        // 0002：成功退款 50，但本文件里没有金额 50 的真实退款行 → synthetic REFUND。
        val tmallExpense = parsed.rows.first {
            it.orderId == "202612080002" && it.direction == StatementDirection.EXPENSE
        }
        assertEquals(5000L, tmallExpense.amountCents)
        assertEquals("天猫", tmallExpense.counterparty)
        assertEquals("退货", tmallExpense.merchant)
        assertEquals("即时到账", tmallExpense.rawType) // 旧版表「类型」列=即时到账；「退货」是商品名称
        val tmallRefunds = parsed.rows.filter {
            it.refundOfOrderId == "202612080002" && it.direction == StatementDirection.REFUND
        }
        assertEquals(1, tmallRefunds.size)
        val synthetic = tmallRefunds.single()
        assertEquals("202612080002#refund", synthetic.orderId)
        assertEquals("202612080002#refund", synthetic.dedupeKey)
        assertEquals("202612080002", synthetic.refundOfOrderId)
        assertEquals(5000L, synthetic.amountCents)
        assertEquals(StatementDirection.REFUND, synthetic.direction)
        assertEquals("退款", synthetic.rawType)
        assertEquals("成功退款", synthetic.status)
        assertEquals("天猫", synthetic.counterparty)
        assertEquals(StatementTestFixtures.shanghai("2026-12-08 13:00:02"), synthetic.occurredAt)
        assertTrue(synthetic.rawText.contains("成功退款列"))

        // 0003：交易对方「信用购店」按上游全文信用线索 → CREDIT + productHint。
        val creditShop = parsed.rows.first { it.orderId == "202612080003" }
        assertEquals(StatementDirection.CREDIT, creditShop.direction)
        assertEquals("信用购", creditShop.productHint)
        assertEquals(3000L, creditShop.amountCents)

        // 0004：成功退款 20 与真实退款行（同单号、同金额）配对，不重复生成 synthetic。
        val bookExpense = parsed.rows.first {
            it.orderId == "202612080004" && it.direction == StatementDirection.EXPENSE
        }
        assertEquals(2000L, bookExpense.amountCents)
        assertTrue(bookExpense.rawText.contains("20.00")) // 原始行摘要保留成功退款列，供追溯
        val bookRefunds = parsed.rows.filter {
            it.refundOfOrderId == "202612080004" && it.direction == StatementDirection.REFUND
        }
        assertEquals(1, bookRefunds.size)
        val bookRefund = bookRefunds.single()
        assertEquals("202612080004", bookRefund.orderId)
        assertEquals("202612080004#refund", bookRefund.dedupeKey)
        assertEquals("202612080004", bookRefund.refundOfOrderId)
        assertEquals(2000L, bookRefund.amountCents)
        assertEquals("退款成功", bookRefund.status)
        assertEquals("2026-12-08 15:20:00", StatementTestFixtures.formatShanghai(bookRefund.occurredAt))
    }

    @Test
    fun alipayNewFormatTransferRepaymentCreditRefundAndClosed() {
        val body = fixtures.table(
            StatementTestFixtures.ALIPAY_NEW_HEADER,
            "2026-12-09 08:40:44,交通出行,公交公司,a@b.com,公交,支出,1.00,余额宝,交易成功,ALI9001,M1,",
            "2026-12-09 09:00:00,日用百货,花呗店,a@b.com,商品,支出,9.90,花呗,交易成功,ALI9002,M2,",
            "2026-12-09 10:00:00,投资理财,余额宝,a@b.com,转入,不计收支,100.00,余额,交易成功,ALI9003,M3,",
            "2026-12-09 11:00:00,充值缴费,中国移动,a@b.com,话费,支出,50.00,招商银行储蓄卡(1234),交易成功,ALI9004,M4,",
            "2026-12-09 12:00:00,餐饮美食,瑞幸咖啡,a@b.com,咖啡,支出,12.00,余额宝,交易关闭,ALI9005,M5,",
            "2026-12-09 14:00:00,日用百货,商店,a@b.com,商品,支出,16.00,招商银行信用卡(1234),交易成功,ALI9008,M8,",
            "2026-12-09 16:00:00,退款,商店,a@b.com,退款,收入,16.00,余额,退款成功,ALI9008,M8R,",
            "2026-12-09 13:00:00,余额宝,余额宝,a@b.com,收益,收入,0.10,余额宝,交易成功,ALI9007,M7,",
            "2026-12-09 15:00:00,信用借还,花呗,a@b.com,花呗还款,支出,200.00,余额,交易成功,ALI9009,M9,",
            "2026-12-09 15:10:00,信用借还,招商银行信用卡,a@b.com,信用卡还款,支出,500.00,招商银行储蓄卡(1234),交易成功,ALI9010,M10,",
            "2026-12-09 15:20:00,信用借还,借呗,a@b.com,借呗还款,支出,300.00,余额,交易成功,ALI9011,M11,",
            "2026-12-09 15:30:00,信用借还,借呗,a@b.com,借呗借款,收入,1000.00,余额,交易成功,ALI9012,M12,",
            "2026-12-09 17:00:00,日用百货,商店,a@b.com,商品,支出,16.00,先用后付,交易成功,ALI9013,M13,",
            "2026-12-09 17:10:00,日用百货,黄金金条旗舰店,a@b.com,金饰,支出,16.00,工商银行储蓄卡(1234),交易成功,ALI9014,M14,",
            "2026-12-09 17:20:00,日用百货,花呗店,a@b.com,退回至花呗,支出,9.90,花呗,交易成功,ALI9015,M15,",
            "2026-12-09 17:30:00,日用百货,商店,a@b.com,商品,支出,16.00,美团月付,交易成功,ALI9016,M16,",
            "2026-12-09 17:40:00,日用百货,商店,a@b.com,商品,支出,17.00,月付,交易成功,ALI9017,M17,",
            "2026-12-09 17:50:00,转账红包,张三,a@b.com,转账,支出,88.00,余额,交易成功,ALI9018,M18,",
            "2026-12-09 17:55:00,投资理财,基金公司,a@b.com,申购,支出,100.00,余额,交易成功,ALI9019,M19,",
            "2026-12-09 17:58:00,信用借还,某平台,a@b.com,借款,支出,50.00,余额,交易成功,ALI9020,M20,"
        )
        val parsed = parseAlipay(body)
        assertNull(parsed.error)
        assertEquals(StatementChannel.ALIPAY, parsed.channel)
        assertEquals(20, parsed.rows.size)
        // ALI9008 同时有消费行与退款行（共享交易单号），不要用 associateBy 覆盖。
        val byId = parsed.rows.filter { !(it.orderId == "ALI9008" && it.direction == StatementDirection.REFUND) }
            .associateBy { it.orderId }
        assertEquals(19, byId.size)

        // 余额宝只是支付方式 → 仍是消费，payMethod 保留；余额/储蓄卡同理。
        val bus = byId.getValue("ALI9001")
        assertEquals(StatementDirection.EXPENSE, bus.direction)
        assertEquals("余额宝", bus.payMethod)
        assertEquals(100L, bus.amountCents)
        assertNull(bus.productHint)
        val phone = byId.getValue("ALI9004")
        assertEquals(StatementDirection.EXPENSE, phone.direction)
        assertEquals("招商银行储蓄卡(1234)", phone.payMethod)
        assertEquals(5000L, phone.amountCents)

        // 花呗消费 → CREDIT；交易关闭 → IGNORE。
        assertEquals(StatementDirection.CREDIT, byId.getValue("ALI9002").direction)
        assertEquals("花呗", byId.getValue("ALI9002").productHint)
        val closed = byId.getValue("ALI9005")
        assertEquals(StatementDirection.IGNORE, closed.direction)
        assertEquals("交易关闭", closed.status)
        assertEquals("余额宝", closed.payMethod)

        // 理财/余额宝收益/转账红包/基金申购 → TRANSFER（不是收入/消费）。
        val invest = byId.getValue("ALI9003")
        assertEquals(StatementDirection.TRANSFER, invest.direction)
        assertEquals("余额宝", invest.counterparty)
        assertEquals(10000L, invest.amountCents)
        val yieldRow = byId.getValue("ALI9007")
        assertEquals(StatementDirection.TRANSFER, yieldRow.direction)
        assertEquals(10L, yieldRow.amountCents)
        assertEquals("收益", yieldRow.merchant)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("ALI9018").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("ALI9019").direction)

        // 信用卡消费：CREDIT + productHint=信用卡；真实退款行配对并继承信用线索。
        val creditCard = parsed.rows.first {
            it.orderId == "ALI9008" && it.direction == StatementDirection.CREDIT
        }
        assertEquals(StatementDirection.CREDIT, creditCard.direction)
        assertEquals("信用卡", creditCard.productHint)
        assertEquals("招商银行信用卡(1234)", creditCard.payMethod)
        assertEquals(1600L, creditCard.amountCents)
        // 退款行与消费共享 orderId "ALI9008"，关联为 REFUND，且 dedupeKey 区分。
        val cardRefund = parsed.rows.first {
            it.orderId == "ALI9008" && it.direction == StatementDirection.REFUND
        }
        assertEquals(1600L, cardRefund.amountCents)
        assertEquals("ALI9008", cardRefund.refundOfOrderId)
        assertEquals("ALI9008#refund", cardRefund.dedupeKey)
        assertEquals("信用卡", cardRefund.productHint) // 从原信用消费继承
        assertEquals("退款成功", cardRefund.status)
        assertEquals(StatementTestFixtures.shanghai("2026-12-09 16:00:00"), cardRefund.occurredAt)

        // 还款：花呗/信用卡/借呗 → REPAYMENT_CREDIT；借呗借款收入不算还款；无产品线索 → REPAYMENT。
        val huabeiRepay = byId.getValue("ALI9009")
        assertEquals(StatementDirection.REPAYMENT_CREDIT, huabeiRepay.direction)
        assertEquals("花呗", huabeiRepay.productHint)
        assertEquals(20000L, huabeiRepay.amountCents)
        val cardRepay = byId.getValue("ALI9010")
        assertEquals(StatementDirection.REPAYMENT_CREDIT, cardRepay.direction)
        assertEquals("信用卡", cardRepay.productHint)
        assertEquals("招商银行储蓄卡(1234)", cardRepay.payMethod)
        val jiebeiRepay = byId.getValue("ALI9011")
        assertEquals(StatementDirection.REPAYMENT_CREDIT, jiebeiRepay.direction)
        assertEquals("借呗", jiebeiRepay.productHint)
        val jiebeiLoan = byId.getValue("ALI9012")
        assertEquals(StatementDirection.INCOME, jiebeiLoan.direction)
        assertEquals("借呗", jiebeiLoan.productHint)
        assertEquals(100000L, jiebeiLoan.amountCents)
        val genericRepay = byId.getValue("ALI9020")
        assertEquals(StatementDirection.REPAYMENT, genericRepay.direction)
        assertNull(genericRepay.productHint)

        // 先用后付 / 美团月付 / 裸月付 → CREDIT；黄金金条店（非京东金条）仍为 EXPENSE。
        assertEquals(StatementDirection.CREDIT, byId.getValue("ALI9013").direction)
        assertEquals("先用后付", byId.getValue("ALI9013").productHint)
        assertEquals(StatementDirection.CREDIT, byId.getValue("ALI9016").direction)
        assertEquals("美团月付", byId.getValue("ALI9016").productHint)
        assertEquals(StatementDirection.CREDIT, byId.getValue("ALI9017").direction)
        assertEquals("月付", byId.getValue("ALI9017").productHint)
        val goldShop = byId.getValue("ALI9014")
        assertEquals(StatementDirection.EXPENSE, goldShop.direction)
        assertNull(goldShop.productHint)
        assertEquals("工商银行储蓄卡(1234)", goldShop.payMethod)

        // 「退回至花呗」但收/支=支出：按上游视为信用消费，不算退款（退款需收入/不计收支）。
        val returnToHuabei = byId.getValue("ALI9015")
        assertEquals(StatementDirection.CREDIT, returnToHuabei.direction)
        assertEquals("花呗", returnToHuabei.productHint)
        assertEquals("退回至花呗", returnToHuabei.merchant)
        assertNull(returnToHuabei.refundOfOrderId)
    }

    @Test
    fun alipaySeparateRefundOrderDoesNotCreateSecondRefund() {
        val body = fixtures.table(
            StatementTestFixtures.ALIPAY_OLD_HEADER,
            "202612080002,,2026-12-08 13:00:00,2026-12-08 13:00:02,2026-12-08 13:10:00,上海,即时到账,天猫,退货,50.00,支出,交易成功,0.00,50.00,,已支出",
            "202612090007,,2026-12-08 13:20:00,2026-12-08 13:20:00,2026-12-08 13:20:00,上海,退款,天猫,退款,50.00,收入,退款成功,0.00,0.00,,已收入",
            "202612080099,,2026-12-08 18:00:00,2026-12-08 18:00:00,2026-12-08 18:00:00,上海,即时到账,书店,图书,30.00,支出,交易成功,0.00,30.00,,已支出"
        )
        val parsed = parseAlipay(body)
        assertNull(parsed.error)
        // 3 行原始明细 + 1 行 0099 synthetic；0002 由真实退款 0007 覆盖。
        assertEquals(4, parsed.rows.size)
        val refunds = parsed.rows.filter { it.direction == StatementDirection.REFUND }
        assertEquals(2, refunds.size)
        val tmallRefund = refunds.first { it.refundOfOrderId == "202612080002" }
        assertEquals("202612090007", tmallRefund.orderId) // 真实退款行保留自己的交易号
        assertEquals("202612090007#refund", tmallRefund.dedupeKey)
        assertEquals(5000L, tmallRefund.amountCents)
        assertEquals("退款成功", tmallRefund.status)
        assertEquals("退款", tmallRefund.rawType)
        val bookRefund = refunds.first { it.orderId == "202612080099#refund" }
        assertEquals("202612080099", bookRefund.refundOfOrderId)
        assertEquals(3000L, bookRefund.amountCents)
        assertEquals("成功退款", bookRefund.status)
        assertEquals(1, refunds.count { it.counterparty == "天猫" })
        assertTrue(parsed.rows.none { it.orderId == "202612080002#refund" })
    }

    @Test
    fun alipayCreditRefundsAreEmittedForTheHistoryLayer() {
        // 上游在这里会把信用退款整行跳过；M3 需要把信用退款作为历史记录交给应用层，故仍输出 REFUND。
        val body = fixtures.table(
            StatementTestFixtures.ALIPAY_OLD_HEADER,
            "202612080101,,2026-12-08 16:00:00,2026-12-08 16:00:00,2026-12-08 16:00:00,上海,即时到账,花呗店,商品,40.00,支出,交易成功,0.00,40.00,,已支出",
            "202612080102,,2026-12-08 16:10:00,2026-12-08 16:10:00,2026-12-08 16:10:00,上海,即时到账,信用购店,商品,50.00,支出,交易成功,0.00,50.00,,已支出",
            "202612080102,,2026-12-08 16:30:00,2026-12-08 16:30:00,2026-12-08 16:30:00,上海,退款,信用购店,退款,50.00,收入,退款成功,0.00,50.00,,已收入"
        )
        val parsed = parseAlipay(body)
        assertNull(parsed.error)
        // 3 行原始明细 + 1 行 0101 synthetic；0102 由真实退款行覆盖。
        assertEquals(4, parsed.rows.size)

        val huabei = parsed.rows.first { it.orderId == "202612080101" }
        assertEquals(StatementDirection.CREDIT, huabei.direction)
        assertEquals("花呗", huabei.productHint)

        val huabeiRefund = parsed.rows.first { it.orderId == "202612080101#refund" }
        assertEquals(StatementDirection.REFUND, huabeiRefund.direction)
        assertEquals("花呗", huabeiRefund.productHint) // synthetic 继承原信用消费线索
        assertEquals("花呗店", huabeiRefund.counterparty)
        assertEquals(4000L, huabeiRefund.amountCents)
        assertEquals("202612080101", huabeiRefund.refundOfOrderId)
        assertEquals("202612080101#refund", huabeiRefund.dedupeKey)

        val creditShop = parsed.rows.first {
            it.orderId == "202612080102" && it.direction == StatementDirection.CREDIT
        }
        assertEquals("信用购", creditShop.productHint)
        val creditShopRefunds = parsed.rows.filter {
            it.orderId == "202612080102" && it.direction == StatementDirection.REFUND
        }
        assertEquals(1, creditShopRefunds.size)
        val realRefund = creditShopRefunds.single()
        assertEquals("202612080102", realRefund.refundOfOrderId)
        assertEquals("信用购", realRefund.productHint)
        assertEquals("202612080102#refund", realRefund.dedupeKey)
        assertTrue(parsed.rows.none { it.orderId == "202612080102#refund" })
    }

    @Test
    fun alipayUnsuccessfulAndNeutralRowsAreKept() {
        val body = fixtures.table(
            StatementTestFixtures.ALIPAY_NEW_HEADER,
            "2026-12-09 10:00:00,日用百货,商店,a@b.com,商品,支出,10.00,余额,支付失败,FAIL1,M1,",
            "2026-12-09 10:01:00,日用百货,商店,a@b.com,商品,支出,10.00,余额,交易关闭,CLOSE1,M2,",
            "2026-12-09 10:02:00,其他,平台,a@b.com,活动,不计收支,0.00,余额,交易成功,NEUTRAL1,M3,",
            "2026-12-09 10:03:00,投资理财,余额宝,a@b.com,转入,不计收支,100.00,余额,交易成功,INVEST1,M4,",
            "2026-12-09 10:04:00,信用借还,花呗,a@b.com,花呗还款,支出,200.00,余额,还款成功,REPAY1,M5,"
        )
        val parsed = parseAlipay(body)
        assertNull(parsed.error)
        assertEquals(5, parsed.rows.size)
        val byId = parsed.rows.associateBy { it.orderId }
        // 失败/关闭：保留行和状态；即使金额为 0 的中性行也保留为 IGNORE。
        assertEquals(StatementDirection.IGNORE, byId.getValue("FAIL1").direction)
        assertEquals("支付失败", byId.getValue("FAIL1").status)
        assertEquals(StatementDirection.IGNORE, byId.getValue("CLOSE1").direction)
        assertEquals("交易关闭", byId.getValue("CLOSE1").status)
        val neutral = byId.getValue("NEUTRAL1")
        assertEquals(StatementDirection.IGNORE, neutral.direction)
        assertEquals(0L, neutral.amountCents)
        assertNotNull(parsed.warnings.firstOrNull { it.contains("金额无法解析") || it.contains("0") })
        assertEquals(StatementDirection.TRANSFER, byId.getValue("INVEST1").direction)
        val repay = byId.getValue("REPAY1")
        assertEquals(StatementDirection.REPAYMENT_CREDIT, repay.direction)
        assertEquals("花呗", repay.productHint)
    }
}
