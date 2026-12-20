/*
 * XLSX / ZIP / CSV encoding / header-validation tests. XLSX files are built in memory
 * (no external fixtures), adapted from SmartLedger's BillImportTest.kt wechatXlsx() helper
 * (MIT License, Copyright (c) 2026 SmartLedger). See StatementParser.kt for the full notice.
 */
package com.monertia.core.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatementParserFilesTest {

    private val fixtures = StatementTestFixtures

    private fun parseText(text: String): ParsedStatement =
        StatementParser.parse(text.toByteArray(Charsets.UTF_8), "input.csv")

    private fun wechatXlsxRows(): List<List<String>> = listOf(
        listOf("微信支付账单明细"),
        StatementTestFixtures.WECHAT_HEADER.split(","),
        listOf(
            "2026-12-08 15:40:00", "商户消费", "瑞幸咖啡", "咖啡", "支出", "12.34",
            "招商银行储蓄卡(1234)", "支付成功", "4200001111", "", ""
        ),
        listOf(
            "2026-12-08 16:00:00", "商户消费", "花呗店", "商品", "支出", "9.90",
            "花呗", "支付成功", "4200003333", "", ""
        )
    )

    @Test
    fun xlsxSharedStringsReadsWechatBill() {
        val bytes = fixtures.xlsx(wechatXlsxRows())
        val parsed = StatementParser.parse(bytes, "wechat.xlsx")
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(2, parsed.rows.size)
        val luckin = parsed.rows.first { it.orderId == "4200001111" }
        assertEquals(StatementDirection.EXPENSE, luckin.direction)
        assertEquals(1234L, luckin.amountCents)
        assertEquals("瑞幸咖啡", luckin.counterparty)
        assertEquals("咖啡", luckin.merchant)
        assertEquals("招商银行储蓄卡(1234)", luckin.payMethod)
        assertEquals(StatementTestFixtures.shanghai("2026-12-08 15:40:00"), luckin.occurredAt)
        val huabei = parsed.rows.first { it.orderId == "4200003333" }
        assertEquals(StatementDirection.CREDIT, huabei.direction)
        assertEquals("花呗", huabei.productHint)
        assertEquals(990L, huabei.amountCents)
    }

    @Test
    fun xlsxInlineStringsReadsWechatBill() {
        val bytes = fixtures.xlsx(wechatXlsxRows(), inlineStrings = true)
        val parsed = StatementParser.parse(bytes, "wechat-inline.xlsx")
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(2, parsed.rows.size)
        val luckin = parsed.rows.first { it.orderId == "4200001111" }
        assertEquals(1234L, luckin.amountCents)
        assertEquals("瑞幸咖啡", luckin.counterparty)
        val huabei = parsed.rows.first { it.orderId == "4200003333" }
        assertEquals(StatementDirection.CREDIT, huabei.direction)
        assertEquals("花呗", huabei.productHint)
    }

    @Test
    fun xlsxNumericSerialTimeAndNumericAmount() {
        val rows = listOf(
            listOf("微信支付账单明细"),
            StatementTestFixtures.WECHAT_HEADER.split(","),
            listOf(
                "46364.77670138889", "商户消费", "瑞幸咖啡", "咖啡", "支出", "139",
                "工商银行储蓄卡(1234)", "支付成功", "SERIAL139", "", ""
            ),
            listOf(
                "46365.50027777778", "扫二维码付款", "收款人", "二维码收款", "支出", "16",
                "工商银行储蓄卡(1234)", "已转账", "SERIAL16", "", ""
            )
        )
        val numeric = setOf(2 to 0, 2 to 5, 3 to 0, 3 to 5)
        val bytes = fixtures.xlsx(rows, numericCells = numeric)
        val parsed = StatementParser.parse(bytes, "serial.xlsx")
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        val byId = parsed.rows.associateBy { it.orderId }
        assertEquals("2026-12-08 18:38:27", StatementTestFixtures.formatShanghai(byId.getValue("SERIAL139").occurredAt))
        assertEquals(13900L, byId.getValue("SERIAL139").amountCents)
        assertEquals(StatementDirection.EXPENSE, byId.getValue("SERIAL139").direction)
        assertEquals("2026-12-09 12:00:24", StatementTestFixtures.formatShanghai(byId.getValue("SERIAL16").occurredAt))
        assertEquals(1600L, byId.getValue("SERIAL16").amountCents)
        assertEquals(StatementDirection.EXPENSE, byId.getValue("SERIAL16").direction)
    }

    @Test
    fun xlsxMultiSheetPicksDataSheetAfterCover() {
        val cover = listOf(listOf("微信支付账单明细"), listOf("说明：本文件仅用于演示"))
        val data = listOf(
            StatementTestFixtures.WECHAT_HEADER.split(","),
            listOf(
                "2026-12-08 15:40:00", "商户消费", "瑞幸咖啡", "咖啡", "支出", "12.34",
                "零钱", "支付成功", "4200001111", "", ""
            )
        )
        val bytes = fixtures.xlsxSheets(
            listOf(
                StatementTestFixtures.SheetSpec("cover", cover),
                StatementTestFixtures.SheetSpec("data", data)
            )
        )
        val parsed = StatementParser.parse(bytes, "multi.xlsx")
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(1, parsed.rows.size)
        assertEquals("4200001111", parsed.rows.single().orderId)
        assertEquals(1234L, parsed.rows.single().amountCents)
    }

    @Test
    fun zipContainingXlsxIsParsed() {
        val zip = fixtures.zipOf(
            "readme.txt" to "说明：微信账单导出包".toByteArray(Charsets.UTF_8),
            "wechat_bill.xlsx" to fixtures.xlsx(wechatXlsxRows())
        )
        val parsed = StatementParser.parse(zip, "wechat_bill.zip")
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(2, parsed.rows.size)
        assertEquals(1234L, parsed.rows.first { it.orderId == "4200001111" }.amountCents)
        assertEquals(StatementDirection.CREDIT, parsed.rows.first { it.orderId == "4200003333" }.direction)
    }

    @Test
    fun zipContainingGbkCsvSkipsMetadataAndReadme() {
        val zip = fixtures.zipOf(
            "__MACOSX/._alipay_record.csv" to byteArrayOf(1, 2, 3),
            "readme.txt" to fixtures.csv("说明：支付宝账单导出包", StatementTestFixtures.GB18030),
            "alipay_record.csv" to fixtures.csv(StatementTestFixtures.ALIPAY_OLD_SAMPLE, StatementTestFixtures.GB18030)
        )
        val parsed = StatementParser.parse(zip, "alipay_record.zip")
        assertNull(parsed.error)
        assertEquals(StatementChannel.ALIPAY, parsed.channel)
        assertEquals(6, parsed.rows.size)
        assertEquals(2680L, parsed.rows.first { it.orderId == "202612080001" }.amountCents)
        assertEquals(
            StatementDirection.CREDIT,
            parsed.rows.first { it.orderId == "202612080003" }.direction
        )
        assertTrue(parsed.rows.any { it.orderId == "202612080002#refund" })
    }

    @Test
    fun zipContainingMultipleCsvMergesSameChannel() {
        val part1 = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,12.34,零钱,支付成功,PART1,,"
        )
        val part2 = fixtures.table(
            StatementTestFixtures.WECHAT_HEADER,
            "2026-12-08 16:00:00,商户消费,星巴克,咖啡,支出,8.00,零钱,支付成功,PART2,,"
        )
        val zip = fixtures.zipOf(
            "part1.csv" to fixtures.csv(part1),
            "part2.csv" to fixtures.csv(part2)
        )
        val parsed = StatementParser.parse(zip, "parts.zip")
        assertNull(parsed.error)
        assertEquals(StatementChannel.WECHAT, parsed.channel)
        assertEquals(2, parsed.rows.size)
        assertEquals(setOf("PART1", "PART2"), parsed.rows.map { it.orderId }.toSet())
        assertEquals(1234L, parsed.rows.first { it.orderId == "PART1" }.amountCents)
        assertEquals(800L, parsed.rows.first { it.orderId == "PART2" }.amountCents)
    }

    @Test
    fun csvEncodingsUtf8BomGbkAndUtf16Le() {
        val utf8Bom = StatementParser.parse(
            fixtures.csv("\uFEFF" + StatementTestFixtures.WECHAT_SAMPLE),
            "wechat-bom.csv"
        )
        assertNull(utf8Bom.error)
        assertEquals(StatementChannel.WECHAT, utf8Bom.channel)
        assertEquals(8, utf8Bom.rows.size)

        val gbk = StatementParser.parse(
            fixtures.csv(StatementTestFixtures.ALIPAY_OLD_SAMPLE, StatementTestFixtures.GB18030),
            "alipay-gbk.csv"
        )
        assertNull(gbk.error)
        assertEquals(StatementChannel.ALIPAY, gbk.channel)
        assertEquals(6, gbk.rows.size)
        assertEquals("盒马", gbk.rows.first { it.orderId == "202612080001" }.counterparty)

        val utf16 = StatementParser.parse(
            fixtures.utf16LeWithBom(StatementTestFixtures.WECHAT_SAMPLE),
            "wechat-utf16.csv"
        )
        assertNull(utf16.error)
        assertEquals(StatementChannel.WECHAT, utf16.channel)
        assertEquals(8, utf16.rows.size)
    }

    @Test
    fun ownExportCsvIsRecognizedAsUnknownChannelWithWarning() {
        val body = fixtures.table(
            StatementTestFixtures.OWN_HEADER,
            "2026-12-09,12:01:48,支出,20.00,餐饮,来福餐厅,工商银行储蓄卡(1234),,自动",
            "2026-12-09,16:53:56,收入,56.74,其他,红包,微信,,自动",
            "2026-12-08,16:00:00,支出,9.90,购物,花呗店,花呗,,手动",
            "2026-12-09,12:03:00,支出,20.00,餐饮,另一家,工商银行储蓄卡(1234),,自动",
            "2026-12-09,18:00:00,支出,100.00,转账,张三,零钱,,自动",
            "2026-12-09,19:00:00,收入,20.00,退款,来福餐厅,微信,退款,自动"
        )
        val parsed = parseText(body)
        assertNull(parsed.error)
        assertEquals(StatementChannel.UNKNOWN, parsed.channel)
        assertTrue(parsed.rows.all { it.sourceSystem == "own" })
        assertTrue(parsed.warnings.any { it.contains("自导出账单") })
        assertEquals(6, parsed.rows.size)

        val meal = parsed.rows.first { it.counterparty == "来福餐厅" && it.direction == StatementDirection.EXPENSE }
        assertEquals(2000L, meal.amountCents)
        assertEquals("2026-12-09 12:01:48", StatementTestFixtures.formatShanghai(meal.occurredAt))
        assertEquals("2026-12-09 12:01:48|expense|2000|来福餐厅", meal.orderId)
        // 自导出 CSV 没有更细的交易类型列；rawType 保留类型列原文（支出），分类在 category 列由解析器映射。
        assertEquals("支出", meal.rawType)
        assertEquals("工商银行储蓄卡(1234)", meal.payMethod)
        assertEquals(StatementDirection.EXPENSE, meal.direction)

        val redPacket = parsed.rows.first { it.counterparty == "红包" }
        assertEquals(StatementDirection.INCOME, redPacket.direction)
        assertEquals(5674L, redPacket.amountCents)

        val huabeiShop = parsed.rows.first { it.counterparty == "花呗店" }
        assertEquals(StatementDirection.CREDIT, huabeiShop.direction)
        assertEquals("花呗", huabeiShop.productHint)
        assertEquals("花呗", huabeiShop.payMethod)

        val transfer = parsed.rows.first { it.counterparty == "张三" }
        assertEquals(StatementDirection.TRANSFER, transfer.direction)
        assertEquals(10000L, transfer.amountCents)

        val refund = parsed.rows.first { it.direction == StatementDirection.REFUND }
        assertEquals(2000L, refund.amountCents)
        assertEquals("来福餐厅", refund.counterparty)
        assertEquals(meal.orderId, refund.refundOfOrderId)
        // 退款行保留自己的稳定单号作为去重键（真实退款号 / 自导出的复合单号），不与原消费键冲突；
        // 配对关系由 refundOfOrderId 单独表达。
        assertEquals(refund.orderId + "#refund", refund.dedupeKey)
    }

    @Test
    fun headerMismatchRejectsWholeFile() {
        val garbage = parseText("随便写的一张表\n1,2,3")
        assertEquals(StatementParser.UNRECOGNIZED, garbage.error)
        assertEquals(StatementChannel.UNKNOWN, garbage.channel)
        assertTrue(garbage.rows.isEmpty())

        val lookalike = parseText("日期,金额,备注\n2026-12-09,12.00,不是账单")
        assertEquals(StatementParser.UNRECOGNIZED, lookalike.error)
        assertTrue(lookalike.rows.isEmpty())

        // 有收/支、金额但没有交易单号/交易号 → 不是官方表头。
        val noOrderColumn = parseText(
            "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态\n" +
                "2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,12.34,零钱,支付成功"
        )
        assertEquals(StatementParser.UNRECOGNIZED, noOrderColumn.error)
        assertTrue(noOrderColumn.rows.isEmpty())

        // 有交易单号但无交易时间 → isHeader 成立但渠道无法判定，仍整份拒绝。
        val noTimeColumn = parseText("交易单号,收/支,金额\nX1,支出,12.34")
        assertEquals(StatementParser.UNRECOGNIZED, noTimeColumn.error)
        assertTrue(noTimeColumn.rows.isEmpty())

        // 支付宝表头但缺少金额列 → 不是表头。
        val alipayWithoutAmount = parseText(
            "交易号,交易时间,收/支,类型\nA1,2026-12-08 15:40:00,支出,即时到账"
        )
        assertEquals(StatementParser.UNRECOGNIZED, alipayWithoutAmount.error)
        assertTrue(alipayWithoutAmount.rows.isEmpty())
    }

    @Test
    fun badEmptyAndTruncatedFilesNeverThrow() {
        val empty = StatementParser.parse(ByteArray(0), "empty.csv")
        assertEquals(StatementParser.EMPTY_FILE, empty.error)
        assertEquals(StatementChannel.UNKNOWN, empty.channel)
        assertTrue(empty.rows.isEmpty())
        assertTrue(empty.error!!.startsWith("无法识别"))

        val whitespace = StatementParser.parse("  \n\t\r\n".toByteArray(), "blank.csv")
        assertEquals(StatementParser.EMPTY_FILE, whitespace.error)
        assertTrue(whitespace.rows.isEmpty())

        val binary = StatementParser.parse(byteArrayOf(0, 1, 2, 3, 4, 5, 0x7F, 0), "noise.bin")
        assertNotNull(binary.error)
        assertTrue(binary.rows.isEmpty())

        // PK 开头但内容是垃圾：应返回可读错误，不能抛异常。
        val corruptZip = StatementParser.parse(
            byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 5, 6, 7, 8, 9, 10),
            "broken.zip"
        )
        assertNotNull(corruptZip.error)
        assertTrue(corruptZip.error!!.startsWith("无法识别"))
        assertTrue(corruptZip.rows.isEmpty())

        val emptyZip = StatementParser.parse(fixtures.zipOf(), "empty.zip")
        assertNotNull(emptyZip.error)
        assertTrue(emptyZip.rows.isEmpty())

        val zipWithoutBill = StatementParser.parse(
            fixtures.zipOf("readme.txt" to "hello".toByteArray()),
            "no-bill.zip"
        )
        assertEquals(StatementParser.UNRECOGNIZED, zipWithoutBill.error)
        assertTrue(zipWithoutBill.rows.isEmpty())

        val onlyXls = StatementParser.parse(
            fixtures.zipOf("legacy.xls" to byteArrayOf(1, 2, 3)),
            "legacy.zip"
        )
        assertEquals(StatementParser.UNRECOGNIZED, onlyXls.error)
        assertTrue(onlyXls.rows.isEmpty())
        assertTrue(onlyXls.warnings.any { it.contains(".xls") })

        // xlsx 的 sheet XML 损坏。
        val corruptXlsx = StatementParser.parse(
            fixtures.zipOf(
                "xl/workbook.xml" to "<workbook/>".toByteArray(),
                "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row><c r=\"A1\"".toByteArray()
            ),
            "broken.xlsx"
        )
        assertNotNull(corruptXlsx.error)
        assertTrue(corruptXlsx.error!!.startsWith("无法识别"))
        assertTrue(corruptXlsx.rows.isEmpty())

        // 有 workbook 但没有 worksheet。
        val noSheet = StatementParser.parse(
            fixtures.zipOf("xl/workbook.xml" to "<workbook/>".toByteArray()),
            "no-sheet.xlsx"
        )
        assertNotNull(noSheet.error)
        assertTrue(noSheet.error!!.startsWith("无法识别"))
        assertTrue(noSheet.rows.isEmpty())

        // 截断的合法 xlsx：不能抛异常。
        val valid = fixtures.xlsx(wechatXlsxRows())
        val truncated = StatementParser.parse(valid.copyOf(valid.size / 2), "truncated.xlsx")
        assertNotNull(truncated.error)
        assertTrue(truncated.rows.isEmpty())
    }

    @Test
    fun emptyAndHeaderOnlyAreDifferent() {
        val headerOnly = StatementParser.parse(
            StatementTestFixtures.WECHAT_HEADER.toByteArray(),
            "header-only.csv"
        )
        assertNull(headerOnly.error)
        assertEquals(StatementChannel.WECHAT, headerOnly.channel)
        assertTrue(headerOnly.rows.isEmpty())
        assertTrue(headerOnly.warnings.any { it.contains("没有数据行") })
        assertFalse(headerOnly.warnings.any { it.contains("自导出") })
    }
}
