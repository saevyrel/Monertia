/*
 * Test fixtures adapted from SmartLedger's BillImportTest.kt / AlipayParseTest.kt
 * (MIT License, Copyright (c) 2026 SmartLedger). The parser under test is a port of
 * SmartLedger's BillImport.kt; see StatementParser.kt for the full MIT notice.
 */
package com.monertia.core.importing

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 内存构造 xlsx/zip/csv 与东八区时间断言的小工具；不依赖任何外部样本文件。 */
internal object StatementTestFixtures {

    val SHANGHAI: ZoneOffset = ZoneOffset.ofHours(8)
    val GB18030: Charset = Charset.forName("GB18030")

    const val WECHAT_HEADER =
        "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注"
    const val ALIPAY_OLD_HEADER =
        "交易号,商家订单号,交易创建时间,付款时间,最近修改时间,交易来源地,类型,交易对方,商品名称,金额（元）,收/支,交易状态,服务费（元）,成功退款（元）,备注,资金状态"
    const val ALIPAY_NEW_HEADER =
        "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注"
    const val OWN_HEADER = "日期,时间,类型,金额,分类,商户,支付方式,备注,来源"

    /** 上游 BillImportTest 的微信样本（含消费/零钱/花呗/信用卡/提现/退款/重复行/失败行）。 */
    val WECHAT_SAMPLE: String = """
        微信支付账单明细
        微信昵称：[张三]
        起始时间：[2026-12-01 00:00:00] 终止时间：[2026-12-08 23:59:59]
        ----------------------微信支付账单明细列表--------------------
        $WECHAT_HEADER
        2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,¥12.34,招商银行储蓄卡(1234),支付成功,4200001111,,
        2026-12-08 15:42:00,商户消费,星巴克,咖啡,支出,¥12.34,零钱,支付成功,4200002222,,
        2026-12-08 16:00:00,商户消费,花呗店,商品,支出,¥9.90,花呗,支付成功,4200003333,,
        2026-12-08 16:10:00,商户消费,信用卡店,商品,支出,¥16.00,招商银行信用卡(1234),支付成功,4200005555,,
        2026-12-08 18:00:00,提现,零钱提现,提现,不计收支,¥100.00,招商银行储蓄卡(1234),提现已到账,4200004444,,
        2026-12-08 19:00:00,退款,瑞幸咖啡,退款,收入,¥12.34,招商银行储蓄卡(1234),已退款,4200001111,,
        2026-12-08 15:40:00,商户消费,瑞幸咖啡,咖啡,支出,¥12.34,招商银行储蓄卡(1234),已全额退款,4200001111,,
        2026-12-08 20:00:00,商户消费,失败店,商品,支出,¥8.00,零钱,支付失败,4200006666,,
    """.trimIndent()

    /** 上游 BillImportTest 的支付宝旧版样本（成功退款列 + 真实退款行 + 信用购店）。 */
    val ALIPAY_OLD_SAMPLE: String = """
        支付宝交易记录明细查询
        账号:[a@b.com]
        起始时间:[2026-12-01 00:00:00]    终止时间:[2026-12-08 23:59:59]
        ---------------------------------交易记录明细列表------------------------------------
        $ALIPAY_OLD_HEADER
        202612080001,,2026-12-08 12:16:00,2026-12-08 12:16:05,2026-12-08 12:16:05,上海,即时到账,盒马,购物,26.80,支出,交易成功,0.00,0.00,,已支出
        202612080002,,2026-12-08 13:00:00,2026-12-08 13:00:02,2026-12-08 13:10:00,上海,即时到账,天猫,退货,50.00,支出,交易成功,0.00,50.00,,已支出
        202612080003,,2026-12-08 14:00:00,2026-12-08 14:00:00,2026-12-08 14:00:00,上海,即时到账,信用购店,商品,30.00,支出,交易成功,0.00,0.00,,已支出
        202612080004,,2026-12-08 15:00:00,2026-12-08 15:00:00,2026-12-08 15:20:00,上海,即时到账,书店,图书,20.00,支出,交易成功,0.00,20.00,,已支出
        202612080004,,2026-12-08 15:20:00,2026-12-08 15:20:00,2026-12-08 15:20:00,上海,退款,书店,退款,20.00,收入,退款成功,0.00,20.00,,已收入
    """.trimIndent()

    fun table(header: String, vararg rows: String): String =
        (listOf(header) + rows).joinToString("\n")

    fun shanghai(text: String): Long =
        LocalDateTime.parse(text, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
            .toInstant(SHANGHAI).toEpochMilli()

    fun formatShanghai(millis: Long, pattern: String = "yyyy-MM-dd HH:mm:ss"): String =
        Instant.ofEpochMilli(millis).atOffset(SHANGHAI).format(DateTimeFormatter.ofPattern(pattern))

    fun csv(text: String, charset: Charset = Charsets.UTF_8): ByteArray = text.toByteArray(charset)

    fun utf16LeWithBom(text: String): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)

    fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    data class SheetSpec(
        val name: String,
        val rows: List<List<String>>,
        /** 零基 (rowIndex, colIndex)：写为数值单元格（无 t 属性、<v> 原值），用于 Excel 序列时间/数值金额。 */
        val numericCells: Set<Pair<Int, Int>> = emptySet()
    )

    fun xlsx(
        rows: List<List<String>>,
        numericCells: Set<Pair<Int, Int>> = emptySet(),
        inlineStrings: Boolean = false,
        sheetName: String = "sheet1"
    ): ByteArray = xlsxSheets(listOf(SheetSpec(sheetName, rows, numericCells)), inlineStrings)

    fun xlsxSheets(sheets: List<SheetSpec>, inlineStrings: Boolean = false): ByteArray {
        val shared = ArrayList<String>()
        val sharedIndex = HashMap<String, Int>()
        fun indexOf(value: String): Int {
            sharedIndex[value]?.let { return it }
            val index = shared.size
            shared.add(value)
            sharedIndex[value] = index
            return index
        }

        val sheetFiles = ArrayList<Pair<String, String>>()
        for ((sheetIndex, sheet) in sheets.withIndex()) {
            val xml = StringBuilder()
            xml.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            xml.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            for ((rowIndex, row) in sheet.rows.withIndex()) {
                xml.append("""<row r="${rowIndex + 1}">""")
                for ((colIndex, value) in row.withIndex()) {
                    val ref = "${columnName(colIndex)}${rowIndex + 1}"
                    val numeric = (rowIndex to colIndex) in sheet.numericCells
                    when {
                        numeric -> xml.append("""<c r="$ref"><v>${xmlEscape(value)}</v></c>""")
                        inlineStrings -> xml.append(
                            """<c r="$ref" t="inlineStr"><is><t xml:space="preserve">${xmlEscape(value)}</t></is></c>"""
                        )
                        value.isEmpty() -> Unit // 跳过空单元格，顺带覆盖按 r 引用补空列的路径
                        else -> xml.append("""<c r="$ref" t="s"><v>${indexOf(value)}</v></c>""")
                    }
                }
                xml.append("</row>")
            }
            xml.append("</sheetData></worksheet>")
            sheetFiles += "xl/worksheets/sheet${sheetIndex + 1}.xml" to xml.toString()
        }

        val sharedXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${shared.size}" uniqueCount="${shared.size}">""")
            for (text in shared) {
                append("""<si><t xml:space="preserve">${xmlEscape(text)}</t></si>""")
            }
            append("</sst>")
        }

        val workbookXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>""")
            for ((index, sheet) in sheets.withIndex()) {
                append("""<sheet name="${xmlEscape(sheet.name)}" sheetId="${index + 1}" r:id="rId${index + 1}"/>""")
            }
            append("</sheets></workbook>")
        }

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/></Types>"""

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("[Content_Types].xml", contentTypes.toByteArray(Charsets.UTF_8))
            put("xl/workbook.xml", workbookXml.toByteArray(Charsets.UTF_8))
            if (!inlineStrings && shared.isNotEmpty()) {
                put("xl/sharedStrings.xml", sharedXml.toByteArray(Charsets.UTF_8))
            }
            for ((name, xml) in sheetFiles) {
                put(name, xml.toByteArray(Charsets.UTF_8))
            }
        }
        return out.toByteArray()
    }

    fun columnName(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n >= 0) {
            sb.append(('A'.code + (n % 26)).toChar())
            n = n / 26 - 1
        }
        return sb.reverse().toString()
    }

    private fun xmlEscape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
