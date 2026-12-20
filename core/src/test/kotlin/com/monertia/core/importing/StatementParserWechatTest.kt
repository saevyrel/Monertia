/*
 * WeChat statement tests adapted from SmartLedger's BillImportTest.kt (MIT License,
 * Copyright (c) 2026 SmartLedger). See StatementParser.kt for the full MIT notice.
 */
package com.monertia.core.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class StatementParserWechatTest {

    private val fixtures = StatementTestFixtures

    private fun parseWechat(body: String): ParsedStatement =
        StatementParser.parse(fixtures.csv(body), "wechat.csv")

    @Test
    fun wechatBillParsesExpenseRefundTransferCreditAndFailure() {
        val parsed = StatementParser.parse(
            StatementTestFixtures.WECHAT_SAMPLE.toByteArray(Charsets.UTF_8),
            "wechat.csv"
        )
        assertNull(parsed.error)
        assertTrue(parsed.warnings.toString(), parsed.warnings.none { it.contains("无法解析") })
        assertTrue(parsed.warnings.none { it.contains("缺少交易单号") })
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(8, parsed.rows.size)
        assertTrue(parsed.rows.all { it.channel == StatementChannel.WECHAT && it.sourceSystem == "wechat" })

        // 银行卡消费：EXPENSE，支付方式保留真实扣款卡，而不是把渠道（微信）当资金账户。
        val luckin = parsed.rows.first {
            it.orderId == "4200001111" && it.direction == StatementDirection.EXPENSE && it.status == "支付成功"
        }
        assertEquals(1234L, luckin.amountCents)
        assertEquals("瑞幸咖啡", luckin.counterparty)
        assertEquals("咖啡", luckin.merchant)
        assertEquals("招商银行储蓄卡(1234)", luckin.payMethod)
        assertEquals("商户消费", luckin.rawType)
        assertEquals("支付成功", luckin.status)
        assertNull(luckin.productHint)
        assertNull(luckin.refundOfOrderId)
        assertEquals(StatementTestFixtures.shanghai("2026-12-08 15:40:00"), luckin.occurredAt)
        assertEquals("4200001111", luckin.dedupeKey)
        assertTrue(luckin.rawText.contains("瑞幸咖啡"))
        assertTrue(luckin.rawText.contains("¥12.34"))

        val wallet = parsed.rows.first { it.orderId == "4200002222" }
        assertEquals(StatementDirection.EXPENSE, wallet.direction)
        assertEquals("零钱", wallet.payMethod)
        assertEquals(1234L, wallet.amountCents)

        // 花呗：CREDIT + productHint；支付平台仍是微信，但资金线索是花呗。
        val huabei = parsed.rows.first { it.orderId == "4200003333" }
        assertEquals(StatementDirection.CREDIT, huabei.direction)
        assertEquals("花呗", huabei.productHint)
        assertEquals("花呗", huabei.payMethod)
        assertEquals(990L, huabei.amountCents)

        // 信用卡消费：M3 口径也标 CREDIT，productHint=信用卡，payMethod 保留发卡行。
        val creditCard = parsed.rows.first { it.orderId == "4200005555" }
        assertEquals(StatementDirection.CREDIT, creditCard.direction)
        assertEquals("信用卡", creditCard.productHint)
        assertEquals("招商银行信用卡(1234)", creditCard.payMethod)
        assertEquals(1600L, creditCard.amountCents)

        // 提现：上游「资金划转」→ TRANSFER（行保留，应用层可跳过）。
        val withdraw = parsed.rows.first { it.orderId == "4200004444" }
        assertEquals(StatementDirection.TRANSFER, withdraw.direction)
        assertEquals("提现已到账", withdraw.status)
        assertEquals(10000L, withdraw.amountCents)
        assertEquals("零钱提现", withdraw.counterparty)

        // 退款：REFUND，与原消费配对；原单号与消费共享，但 dedupeKey 带 #refund。
        val refund = parsed.rows.first {
            it.orderId == "4200001111" && it.direction == StatementDirection.REFUND
        }
        assertEquals(1234L, refund.amountCents)
        assertEquals("4200001111", refund.refundOfOrderId)
        assertEquals("4200001111#refund", refund.dedupeKey)
        assertEquals("已退款", refund.status)
        assertEquals("退款", refund.rawType)

        // 同一订单的重复消费行不丢（应用层按 dedupeKey 标重复）。
        val sameOrderExpenses = parsed.rows.filter {
            it.orderId == "4200001111" && it.direction == StatementDirection.EXPENSE
        }
        assertEquals(2, sameOrderExpenses.size)
        assertTrue(sameOrderExpenses.any { it.status == "已全额退款" })
        assertTrue(sameOrderExpenses.all { it.dedupeKey == "4200001111" })

        // 支付失败：保留行 + status，方向 IGNORE，不当作消费。
        val failed = parsed.rows.first { it.orderId == "4200006666" }
        assertEquals(StatementDirection.IGNORE, failed.direction)
        assertEquals("支付失败", failed.status)
        assertEquals(800L, failed.amountCents)
        assertEquals("失败店", failed.counterparty)

        assertTrue(parsed.rows.none { it.orderId.endsWith("#refund") })
    }

    @Test
    fun dedupeKeyIsExposedWithStableDefaults() {
        val defaults = StatementRow()
        assertEquals(StatementChannel.UNKNOWN, defaults.channel)
        assertEquals("unknown", defaults.sourceSystem)
        assertEquals("", defaults.orderId)
        assertEquals(0L, defaults.occurredAt)
        assertEquals(0L, defaults.amountCents)
        assertEquals(StatementDirection.IGNORE, defaults.direction)
        assertEquals("", defaults.rawType)
        assertNull(defaults.merchant)
        assertNull(defaults.counterparty)
        assertNull(defaults.payMethod)
        assertNull(defaults.productHint)
        assertNull(defaults.refundOfOrderId)
        assertNull(defaults.status)
        assertEquals("", defaults.rawText)
        assertEquals("", defaults.dedupeKey)

        assertEquals("O1", StatementRow(orderId = "O1").dedupeKey)
        assertEquals(
            "O1#refund",
            StatementRow(orderId = "O1", direction = StatementDirection.REFUND).dedupeKey
        )
        assertEquals(
            "O1#refund",
            StatementRow(orderId = "O1#refund", direction = StatementDirection.REFUND).dedupeKey
        )
        assertEquals(
            "O1#refund",
            StatementRow.dedupeKeyFor(StatementDirection.REFUND, "O1")
        )
        assertTrue(
            StatementRow(orderId = "O1", direction = StatementDirection.REFUND)
                .toString()
                .contains("dedupeKey=O1#refund")
        )
        // data class 的 equals/copy 稳定（copy 修改关键字段时需同步传 dedupeKey，见 KDoc）。
        val row = StatementRow(orderId = "O1", direction = StatementDirection.REFUND, amountCents = 100)
        assertEquals(row, row.copy())
    }

    @Test
    fun wechatTransfersRedPacketsTopupAndQrPayment() {
        val body = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-09 10:00:00,转账,张三,转账,支出,100.00,零钱,已转账,TRANSFER_OUT,,",
            "2026-12-09 10:01:00,微信红包,李四,微信红包,支出,50.00,零钱,支付成功,RED_OUT,,",
            "2026-12-09 10:02:00,微信红包,王五,微信红包,收入,66.00,零钱,已收钱,RED_IN,,",
            "2026-12-09 10:03:00,零钱通,零钱通,转入,不计收支,200.00,零钱,支付成功,ZERO_TONG,,",
            "2026-12-09 10:04:00,充值,零钱充值,充值,不计收支,100.00,工商银行储蓄卡(1234),充值成功,TOPUP,,",
            "2026-12-09 10:05:00,商户消费,某商户,商品,支出,8.00,零钱通,支付成功,PAY_WITH_ZERO_TONG,,",
            "2026-12-09 10:06:00,扫二维码付款,收款人,二维码收款,支出,16.00,工商银行储蓄卡(1234),已转账,QR_PAY,,",
            "2026-12-09 10:07:00,商户消费,腾讯动漫,充值600点券,支出,6.00,零钱,支付成功,GAME_TOPUP,,",
            "2026-12-09 10:08:00,其他,提现到微信零钱,/,收入,56.74,/,已到账,CASH_OUT,,",
            "2026-12-09 10:09:00,转账,某银行,转出,不计收支,500.00,零钱,已转账,TRANSFER_NONE,,"
        )
        val parsed = parseWechat(body)
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        val byId = parsed.rows.associateBy { it.orderId }
        assertEquals(10, parsed.rows.size)

        // 转账/红包/零钱通/充值/提现：TRANSFER。
        assertEquals(StatementDirection.TRANSFER, byId.getValue("TRANSFER_OUT").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("RED_OUT").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("RED_IN").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("ZERO_TONG").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("TOPUP").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("CASH_OUT").direction)
        assertEquals(StatementDirection.TRANSFER, byId.getValue("TRANSFER_NONE").direction)

        // 支付方式/商品名里的「零钱通」「充值」不是资金划转；消费仍是 EXPENSE。
        assertEquals(StatementDirection.EXPENSE, byId.getValue("PAY_WITH_ZERO_TONG").direction)
        assertEquals("零钱通", byId.getValue("PAY_WITH_ZERO_TONG").payMethod)
        assertEquals(StatementDirection.EXPENSE, byId.getValue("GAME_TOPUP").direction)
        assertEquals("充值600点券", byId.getValue("GAME_TOPUP").merchant)
        // 已转账状态 ≠ 转账类型：扫二维码付款仍按消费（沿用上游测试语义）。
        assertEquals(StatementDirection.EXPENSE, byId.getValue("QR_PAY").direction)
        assertEquals("已转账", byId.getValue("QR_PAY").status)
    }

    @Test
    fun wechatExcelSerialTimeAndShanghaiTimezoneIndependentOfDevice() {
        val body = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "46364.77670138889,商户消费,瑞幸咖啡,咖啡,支出,139,工商银行储蓄卡(1234),支付成功,SERIAL139,,",
            "46365.50027777778,扫二维码付款,收款人,二维码收款,支出,16,工商银行储蓄卡(1234),已转账,SERIAL16,,",
            "2026-12-04 17:34:00,商户消费,腾讯动漫,充值600点券,支出,6,零钱,支付成功,SERIALTOPUP,,",
            "2026-12-04 16:53:56,其他,提现到微信零钱,/,收入,56.74,/,已到账,SERIALCASH,,",
            "2026-12-05 09:08,商户消费,早餐店,包子,支出,5.00,零钱,支付成功,MINUTE_ONLY,,",
            "2026/12/06 07:08:09,商户消费,早餐店,包子,支出,5.00,零钱,支付成功,SLASH_TIME,,"
        )
        val original = TimeZone.getDefault()
        try {
            // 故意把 JVM 默认时区改成 UTC，证明解析固定按东八区，不随设备时区漂移。
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val parsed = parseWechat(body)
            assertNull(parsed.error)
            val byId = parsed.rows.associateBy { it.orderId }

            val meal = byId.getValue("SERIAL139")
            assertEquals(StatementTestFixtures.shanghai("2026-12-08 18:38:27"), meal.occurredAt)
            assertEquals("2026-12-08 18:38:27", StatementTestFixtures.formatShanghai(meal.occurredAt))
            assertEquals(13900L, meal.amountCents)
            assertEquals(StatementDirection.EXPENSE, meal.direction)

            val transfer = byId.getValue("SERIAL16")
            assertEquals("2026-12-09 12:00:24", StatementTestFixtures.formatShanghai(transfer.occurredAt))
            assertEquals(1600L, transfer.amountCents)
            assertEquals(StatementDirection.EXPENSE, transfer.direction) // 状态已转账不改变类型

            assertEquals(600L, byId.getValue("SERIALTOPUP").amountCents)
            assertEquals(StatementDirection.EXPENSE, byId.getValue("SERIALTOPUP").direction)

            val cashOut = byId.getValue("SERIALCASH")
            assertEquals(5674L, cashOut.amountCents)
            assertEquals(StatementDirection.TRANSFER, cashOut.direction)
            assertEquals("2026-12-04 16:53:56", StatementTestFixtures.formatShanghai(cashOut.occurredAt))

            assertEquals(
                StatementTestFixtures.shanghai("2026-12-05 09:08:00"),
                byId.getValue("MINUTE_ONLY").occurredAt
            )
            assertEquals(
                StatementTestFixtures.shanghai("2026-12-06 07:08:09"),
                byId.getValue("SLASH_TIME").occurredAt
            )
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun wechatCreditProductsAndRepaymentsAreDistinguished() {
        val body = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-09 10:00:00,信用卡还款,招商银行信用卡,信用卡还款,支出,1000.00,招商银行储蓄卡(1234),还款成功,CR1,,",
            "2026-12-09 09:00:00,商户消费,京东,白条还款,支出,200.00,招商银行储蓄卡(1234),支付成功,CR2,,",
            "2026-12-09 08:00:00,商户消费,京东,商品,支出,300.00,京东白条,支付成功,CR3,,",
            "2026-12-09 07:00:00,商户消费,美团,外卖,支出,30.00,美团月付,支付成功,CR4,,",
            "2026-12-09 06:00:00,商户消费,分付商户,商品,支出,40.00,分付,支付成功,CR5,,",
            "2026-12-09 05:00:00,其他,花呗,花呗还款,支出,500.00,余额,支付成功,CR6,,",
            "2026-12-09 04:00:00,转账,张三,还款,支出,100.00,零钱,已转账,CR7,,",
            "2026-12-09 03:00:00,信用借还,某平台,借款,支出,50.00,余额,交易成功,CR8,,",
            "2026-12-09 02:00:00,其他还款,某银行,还款,支出,100.00,余额,交易成功,CR9,,",
            "2026-12-09 01:00:00,商户消费,花呗店,商品,支出,10.00,花呗,支付失败,CR10,,",
            "2026-12-09 00:30:00,信用卡还款,招商银行信用卡,信用卡还款,支出,1000.00,招商银行储蓄卡(1234),交易关闭,CR11,,"
        )
        val parsed = parseWechat(body)
        assertNull(parsed.error)
        val byId = parsed.rows.associateBy { it.orderId }
        assertEquals(11, parsed.rows.size)

        // 信用卡还款：REPAYMENT_CREDIT + 信用卡线索；资金来自储蓄卡（payMethod 保留）。
        val cardRepay = byId.getValue("CR1")
        assertEquals(StatementDirection.REPAYMENT_CREDIT, cardRepay.direction)
        assertEquals("信用卡", cardRepay.productHint)
        assertEquals("招商银行储蓄卡(1234)", cardRepay.payMethod)
        assertEquals("还款成功", cardRepay.status)
        assertEquals(100000L, cardRepay.amountCents)

        // 白条还款：REPAYMENT_CREDIT；白条消费：CREDIT。
        assertEquals(StatementDirection.REPAYMENT_CREDIT, byId.getValue("CR2").direction)
        assertEquals("白条", byId.getValue("CR2").productHint)
        val baitiaoSpend = byId.getValue("CR3")
        assertEquals(StatementDirection.CREDIT, baitiaoSpend.direction)
        assertEquals("白条", baitiaoSpend.productHint)
        assertEquals("京东白条", baitiaoSpend.payMethod)

        // 月付 / 分付 / 花呗。
        assertEquals(StatementDirection.CREDIT, byId.getValue("CR4").direction)
        assertEquals("美团月付", byId.getValue("CR4").productHint)
        assertEquals(StatementDirection.CREDIT, byId.getValue("CR5").direction)
        assertEquals("分付", byId.getValue("CR5").productHint)
        val huabeiRepay = byId.getValue("CR6")
        assertEquals(StatementDirection.REPAYMENT_CREDIT, huabeiRepay.direction)
        assertEquals("花呗", huabeiRepay.productHint)

        // 转账备注「还款」但无信用产品线索：仍是 TRANSFER，不误判为信用还款。
        assertEquals(StatementDirection.TRANSFER, byId.getValue("CR7").direction)

        // 无产品线索的信用借还 / 其他还款：REPAYMENT（与 REPAYMENT_CREDIT 可区分）。
        assertEquals(StatementDirection.REPAYMENT, byId.getValue("CR8").direction)
        assertEquals(StatementDirection.REPAYMENT, byId.getValue("CR9").direction)

        // 失败的信用消费/还款：IGNORE + status；保留 productHint 线索但不当作已发生。
        val failed = byId.getValue("CR10")
        assertEquals(StatementDirection.IGNORE, failed.direction)
        assertEquals("支付失败", failed.status)
        assertEquals("花呗", failed.productHint)
        val closedRepay = byId.getValue("CR11")
        assertEquals(StatementDirection.IGNORE, closedRepay.direction)
        assertEquals("交易关闭", closedRepay.status)
    }

    @Test
    fun wechatFailedClosedUnknownAndInvalidRowsAreKeptAsIgnore() {
        val body = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-09 10:00:00,商户消费,甲,商品,支出,10.00,零钱,支付失败,FAILED,,",
            "2026-12-09 10:01:00,商户消费,乙,商品,支出,11.00,零钱,交易关闭,CLOSED,,",
            "2026-12-09 10:02:00,商户消费,丙,商品,支出,12.00,零钱,等待付款,WAITING,,",
            "2026-12-09 10:03:00,商户消费,丁,商品,支出,13.00,零钱,已取消,CANCELLED,,",
            "2026-12-09 10:04:00,商户消费,戊,商品,其他,14.00,零钱,支付成功,UNKNOWN_DIR,,",
            "2026-12-09 10:05:00,商户消费,己,商品,,15.00,零钱,支付成功,BLANK_DIR,,",
            "2026-12-09 10:06:00,其他,庚,某活动,不计收支,16.00,/,交易成功,NEUTRAL,,",
            "not-a-date,商户消费,辛,商品,支出,17.00,零钱,支付成功,BAD_TIME,,",
            "2026-12-09 10:08:00,商户消费,壬,商品,支出,abc,零钱,支付成功,BAD_AMOUNT,,",
            "2026-12-09 10:09:00,商户消费,癸,商品,支出,0.00,零钱,支付成功,ZERO_AMOUNT,,",
            "2026-12-09 10:10:00,退款,甲,退款,收入,10.00,零钱,退款失败,REFUND_FAILED,,",
            ",商户消费,子,商品,支出,18.00,零钱,支付成功,NO_TIME,,"
        )
        val parsed = parseWechat(body)
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(12, parsed.rows.size)
        val byId = parsed.rows.associateBy { it.orderId }
        assertEquals(12, byId.size)

        // 这些行都不丢，方向为 IGNORE，应用层可展示原因后跳过。
        for (id in listOf(
            "FAILED", "CLOSED", "WAITING", "CANCELLED", "UNKNOWN_DIR", "BLANK_DIR",
            "NEUTRAL", "BAD_TIME", "BAD_AMOUNT", "ZERO_AMOUNT", "REFUND_FAILED", "NO_TIME"
        )) {
            assertEquals("row $id", StatementDirection.IGNORE, byId.getValue(id).direction)
        }

        // 状态原文保留。
        assertEquals("支付失败", byId.getValue("FAILED").status)
        assertEquals("交易关闭", byId.getValue("CLOSED").status)
        assertEquals("等待付款", byId.getValue("WAITING").status)
        assertEquals("已取消", byId.getValue("CANCELLED").status)
        assertEquals("退款失败", byId.getValue("REFUND_FAILED").status)

        // 时间/金额非法：保留原行，occurredAt/amountCents 置 0。
        val badTime = byId.getValue("BAD_TIME")
        assertEquals(0L, badTime.occurredAt)
        assertEquals(1700L, badTime.amountCents)
        val badAmount = byId.getValue("BAD_AMOUNT")
        assertEquals(0L, badAmount.amountCents)
        assertEquals(StatementTestFixtures.shanghai("2026-12-09 10:08:00"), badAmount.occurredAt)
        val noTime = byId.getValue("NO_TIME")
        assertEquals(0L, noTime.occurredAt)
        assertEquals(1800L, noTime.amountCents)
        val zero = byId.getValue("ZERO_AMOUNT")
        assertEquals(0L, zero.amountCents)
        assertEquals(StatementDirection.IGNORE, zero.direction)

        // 退款失败不能当成 REFUND。
        assertEquals("退款", byId.getValue("REFUND_FAILED").rawType)
        assertNull(byId.getValue("REFUND_FAILED").refundOfOrderId)

        assertTrue(parsed.warnings.any { it.contains("交易时间无法解析") })
        assertTrue(parsed.warnings.any { it.contains("金额无法解析") })
        assertTrue(parsed.warnings.any { it.contains("收/支无法识别") })
    }

    @Test
    fun quotedNewlineAndCommaDoNotSwallowFollowingRows() {
        val body = """
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-12-08 15:40:00,商户消费,瑞幸,"咖啡
            第二行",支出,12.34,零钱,支付成功,Q1,,
            2026-12-08 16:00:00,商户消费,星巴克,"咖啡,大杯",支出,8.00,零钱,支付成功,Q2,,
        """.trimIndent()
        val parsed = parseWechat(body)
        assertNull(parsed.error)
        assertEquals(2, parsed.rows.size)
        val q1 = parsed.rows.first { it.orderId == "Q1" }
        val q2 = parsed.rows.first { it.orderId == "Q2" }
        assertEquals(1234L, q1.amountCents)
        assertEquals("咖啡\n第二行", q1.merchant)
        assertEquals(StatementDirection.EXPENSE, q1.direction)
        assertEquals(800L, q2.amountCents)
        assertEquals("咖啡,大杯", q2.merchant)
        assertEquals(StatementDirection.EXPENSE, q2.direction)
    }

    @Test
    fun missingOrderIdUsesStableUniqueFingerprint() {
        val body = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,12.34,零钱,支付成功,,,",
            "2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,12.34,零钱,支付成功,,,",
            "2026-12-08 16:00:00,商户消费,星巴克,咖啡,支出,8.00,零钱,支付成功,-,,"
        )
        val first = parseWechat(body)
        val second = parseWechat(body)
        assertNull(first.error)
        assertEquals(3, first.rows.size)
        val ids = first.rows.map { it.orderId }
        assertTrue(ids.all { it.startsWith("fp:") })
        assertEquals(3, ids.toSet().size) // 两条完全相同的内容也要有稳定且不同的指纹
        assertEquals(ids, second.rows.map { it.orderId }) // 重复解析同一文件稳定
        assertTrue(first.rows.all { it.direction == StatementDirection.EXPENSE })
        assertTrue(first.warnings.any { it.contains("缺少交易单号") })
        // 指纹行仍参与退款等配对：这里没有退款列，只验证 dedupeKey 与 orderId 一致。
        first.rows.forEach { assertEquals(it.orderId, it.dedupeKey) }
    }

    @Test
    fun amountPrecisionAndInvalidAmounts() {
        val body = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-09 10:00:00,商户消费,甲,商品,支出,\"¥1,234.56\",零钱,支付成功,AMT1,,",
            "2026-12-09 10:01:00,商户消费,乙,商品,支出,0.01,零钱,支付成功,AMT2,,",
            "2026-12-09 10:02:00,商户消费,丙,商品,支出,139,零钱,支付成功,AMT3,,",
            "2026-12-09 10:03:00,商户消费,丁,商品,支出,12.3400,零钱,支付成功,AMT4,,",
            "2026-12-09 10:04:00,商户消费,戊,商品,支出,-12.34,零钱,支付成功,AMT5,,",
            "2026-12-09 10:05:00,商户消费,己,商品,支出,\"1,23\",零钱,支付成功,AMT6,,",
            "2026-12-09 10:06:00,商户消费,庚,商品,支出,9999999.99,零钱,支付成功,AMT7,,",
            "2026-12-09 10:07:00,商户消费,辛,商品,支出,10000000,零钱,支付成功,AMT8,,",
            "2026-12-09 10:08:00,商户消费,壬,商品,支出,0.29,零钱,支付成功,AMT9,,"
        )
        val parsed = parseWechat(body)
        assertNull(parsed.error)
        assertEquals(9, parsed.rows.size)
        val byId = parsed.rows.associateBy { it.orderId }

        assertEquals(123456L, byId.getValue("AMT1").amountCents)
        assertEquals(StatementDirection.EXPENSE, byId.getValue("AMT1").direction)
        assertEquals(1L, byId.getValue("AMT2").amountCents)
        assertEquals(13900L, byId.getValue("AMT3").amountCents)
        assertEquals(1234L, byId.getValue("AMT4").amountCents) // 12.3400 四舍五入到分
        assertEquals(1234L, byId.getValue("AMT5").amountCents) // 取绝对值，方向以收/支为准
        assertEquals(StatementDirection.EXPENSE, byId.getValue("AMT5").direction)
        assertEquals(999999999L, byId.getValue("AMT7").amountCents)
        assertEquals(29L, byId.getValue("AMT9").amountCents)

        // 非法千分位（1,23）与超过上限（>= 1000 万元）保留为 IGNORE，金额 0。
        val badGrouping = byId.getValue("AMT6")
        assertEquals(StatementDirection.IGNORE, badGrouping.direction)
        assertEquals(0L, badGrouping.amountCents)
        val tooLarge = byId.getValue("AMT8")
        assertEquals(StatementDirection.IGNORE, tooLarge.direction)
        assertEquals(0L, tooLarge.amountCents)
        assertTrue(parsed.warnings.any { it.contains("AMT6") || it.contains("第 7 行") })
        assertTrue(parsed.warnings.any { it.contains("金额无法解析") })
    }

    @Test
    fun footerSummaryAndSeparatorRowsAreNotTransactions() {
        val body = """
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,12.34,零钱,支付成功,Q1,,
            ------
            共 1 笔记录
        """.trimIndent()
        val parsed = parseWechat(body)
        assertNull(parsed.error)
        assertEquals(1, parsed.rows.size)
        val q1 = parsed.rows.single()
        assertEquals("Q1", q1.orderId)
        assertEquals(1234L, q1.amountCents)
        assertFalse(parsed.warnings.any { it.contains("缺少交易单号") })
    }

    @Test
    fun wechatHeaderOnlyIsSuccessWithWarning() {
        val parsed = parseWechat(StatementTestFixtures.WECHAT_HEADER)
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertTrue(parsed.rows.isEmpty())
        assertNotNull(parsed.warnings.firstOrNull { it.contains("没有数据行") })
    }
}
