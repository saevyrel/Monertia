/*
 * Text / time / money helpers ported and adapted from SmartLedger's BillImport.kt
 * (MIT License, Copyright (c) 2026 SmartLedger). See StatementParser.kt for the full notice.
 */
package com.monertia.core.importing

import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

/**
 * 账单文本/时间/金额的纯函数工具。所有时间都按东八区（UTC+8）解释，不依赖设备时区。
 */
internal object StatementText {

    /** 账单注明东八区；中国无夏令时，固定 +08:00 即可。 */
    val SHANGHAI: ZoneOffset = ZoneOffset.ofHours(8)

    private const val EXCEL_MIN_SERIAL = 20_000.0
    private const val EXCEL_MAX_SERIAL = 80_000.0
    private const val MILLIS_PER_DAY = 86_400_000L
    /** Excel 1899-12-30 00:00:00（东八区）——兼容 Excel 把 1900 当闰年的历史偏移。 */
    private val EXCEL_EPOCH_MILLIS: Long = LocalDate.of(1899, 12, 30)
        .atStartOfDay(SHANGHAI).toInstant().toEpochMilli()

    private val DATE_TIME_FORMATTERS: List<DateTimeFormatter> = listOf(
        "uuuu-MM-dd HH:mm:ss",
        "uuuu-MM-dd HH:mm",
        "uuuu-MM-dd HH:mm:ss.SSS",
        "uuuu/MM/dd HH:mm:ss",
        "uuuu/M/d HH:mm:ss",
    "uuuu/MM/dd HH:mm",
    "uuuu/M/d HH:mm",
    // 真实支付宝导出会出现不补零的小时（如 2026/12/14 1:14）；H 同时接受 1 位和 2 位小时。
    "uuuu/MM/dd H:mm",
    "uuuu/M/d H:mm",
    "uuuu/MM/dd H:mm:ss",
    "uuuu/M/d H:mm:ss",
    "uuuu-MM-dd H:mm",
    "uuuu-M-d H:mm",
    "uuuu-MM-dd'T'HH:mm:ss",
        "uuuu-MM-dd'T'HH:mm"
    ).map { pattern ->
        DateTimeFormatter.ofPattern(pattern, Locale.CHINA).withResolverStyle(ResolverStyle.STRICT)
    }

    private val DATE_ONLY_FORMATTERS: List<DateTimeFormatter> = listOf(
        "uuuu-MM-dd",
        "uuuu/M/d"
    ).map { pattern ->
        DateTimeFormatter.ofPattern(pattern, Locale.CHINA).withResolverStyle(ResolverStyle.STRICT)
    }

    /** 与上游一致：引号里的换行仍算同一格，不能把商品说明拆成下一笔。 */
    fun logicalLines(text: String): List<String> {
        val lines = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var i = 0
        val source = text.removePrefix("\uFEFF")
        while (i < source.length) {
            val ch = source[i]
            if (ch == '"') {
                if (quoted && i + 1 < source.length && source[i + 1] == '"') {
                    current.append("\"\"")
                    i += 2
                    continue
                }
                quoted = !quoted
                current.append(ch)
            } else if (!quoted && (ch == '\n' || ch == '\r')) {
                if (ch == '\r' && i + 1 < source.length && source[i + 1] == '\n') i++
                val line = current.toString().trimEnd()
                if (line.isNotBlank()) lines.add(line)
                current.clear()
            } else {
                current.append(ch)
            }
            i++
        }
        val tail = current.toString().trimEnd()
        if (tail.isNotBlank()) lines.add(tail)
        return lines
    }

    /** 与上游一致：支持引号、转义引号（""）与单元格前后空白裁剪。 */
    fun parseCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        current.append('"')
                        i++
                    } else {
                        quoted = false
                    }
                } else {
                    current.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> quoted = true
                    ',' -> {
                        out.add(current.toString().trim())
                        current.clear()
                    }
                    else -> current.append(ch)
                }
            }
            i++
        }
        out.add(current.toString().trim())
        return out
    }

    /** 表头规范化：去 BOM、去空白（含全角/不换行空格）；上游仅去普通空格，这里更稳。 */
    fun normalizeHeader(value: String): String =
        value.removePrefix("\uFEFF").trim().replace(Regex("[\\s\\u3000\\u00A0]+"), "")

    /** 原始行摘要：所有单元格按原顺序以 ` | ` 连接（已 trim）。 */
    fun rawRowText(cells: List<String>): String = cells.joinToString(" | ") { it.trim() }

    /**
     * 金额 → 分（正数绝对值）。支持 ¥/￥/元、千分位、全角逗号、前后空白与制表符。
     * - 千分位必须是 1～3 位 + 每组 3 位（与上游 parseAmountToken 一致，`100,20` 拒绝）；
     * - 0、负数、非数字返回 null；`-12.34` 取绝对值（方向以收/支列为准）；
     * - 超过 2 位小数按 HALF_UP 四舍五入到分（Excel 数值偶有浮点尾数）；
     * - 上限沿用上游：金额必须 < 10,000,000 元。
     */
    fun parseAmountCents(raw: String): Long? {
        val cleaned = raw.trim()
            .replace("\uFEFF", "")
            .replace("¥", "")
            .replace("￥", "")
            .replace("元", "")
            .replace("\t", "")
            .replace(" ", "")
            .replace("\u00A0", "")
            .replace("\u3000", "")
            .replace('，', ',')
            .trim()
        if (cleaned.isEmpty() || cleaned == "-" || cleaned == "/" || cleaned == "—") return null
        val body = cleaned.removePrefix("+").removePrefix("-").removePrefix("−")
        if (body.isEmpty()) return null
        val grouped = Regex("^\\d{1,3}(,\\d{3})+(\\.\\d+)?$")
        val plain = Regex("^\\d+(\\.\\d+)?$")
        val normalized = when {
            grouped.matches(body) -> body.replace(",", "")
            body.contains(",") -> return null
            plain.matches(body) -> body
            else -> return null
        }
        val value = normalized.toBigDecimalOrNull() ?: return null
        if (value.signum() <= 0) return null
        if (value >= MAX_AMOUNT_YUAN) return null
        val cents = value.movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
        return if (cents > 0) cents else null
    }

    private val MAX_AMOUNT_YUAN: BigDecimal = BigDecimal("10000000")

    /** 分 → 元字符串（两位小数），用于 synthetic 行摘要/amountText。 */
    fun formatYuan(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString()

    /** 判断原始金额文本是否只是 0（用于「成功退款」列：0.00 视为无退款，不告警）。 */
    fun isZeroAmountText(raw: String): Boolean {
        val cleaned = raw.trim()
            .replace("\uFEFF", "")
            .replace("¥", "")
            .replace("￥", "")
            .replace("元", "")
            .replace("\t", "")
            .replace(" ", "")
            .replace("\u00A0", "")
            .replace("\u3000", "")
            .replace('，', ',')
            .trim()
        if (cleaned.isEmpty() || cleaned == "-" || cleaned == "/") return true
        val body = cleaned.removePrefix("+").removePrefix("-").removePrefix("−")
        return Regex("^0+(\\.0+)?$").matches(body.replace(",", ""))
    }

    /**
     * 交易时间 → epoch millis（东八区）。
     * 支持：
     * - `yyyy-MM-dd HH:mm:ss` / `yyyy-MM-dd HH:mm`（上游两种）；
     * - `yyyy/MM/dd HH:mm[:ss]`、`yyyy/M/d HH:mm[:ss]`、ISO `yyyy-MM-dd'T'HH:mm[:ss]`、纯日期（当天 00:00）；
     * - Excel 序列时间（如 46364.77670138889，1899-12-30 起算，取整到秒，与上游一致）。
     */
    fun parseTimeMillis(raw: String): Long? {
        val text = raw.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return null
        val serial = text.toDoubleOrNull()
        if (serial != null && serial > EXCEL_MIN_SERIAL && serial < EXCEL_MAX_SERIAL) {
            return excelSerialToMillis(serial)
        }
        for (formatter in DATE_TIME_FORMATTERS) {
            try {
                val local = LocalDateTime.parse(text, formatter)
                return local.toInstant(SHANGHAI).toEpochMilli()
            } catch (_: DateTimeParseException) {
                // try next
            }
        }
        for (formatter in DATE_ONLY_FORMATTERS) {
            try {
                val date = LocalDate.parse(text, formatter)
                return date.atStartOfDay(SHANGHAI).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                // try next
            }
        }
        return null
    }

    /** 微信导出的 xlsx 把时间写成 Excel 序列；账单注明东八区，1899-12-30 起算。 */
    private fun excelSerialToMillis(serial: Double): Long {
        val days = kotlin.math.floor(serial).toLong()
        val fraction = serial - days
        val seconds = Math.round(fraction * 86_400.0)
        return EXCEL_EPOCH_MILLIS + days * MILLIS_PER_DAY + seconds * 1000L
    }

    /** 稳定 SHA-256 十六进制摘要。 */
    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val v = byte.toInt() and 0xFF
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    /** 无交易单号行的稳定指纹（同一文件重复解析得到同一结果；重复行追加出现序号以区分）。 */
    fun fingerprintBase(
        sourceSystem: String,
        rawText: String,
        timeText: String,
        amountText: String,
        directionText: String,
        kind: String,
        product: String,
        payMethod: String,
        counterparty: String,
        status: String
    ): String = sha256Hex(
        listOf(
            sourceSystem, rawText, timeText, amountText, directionText,
            kind, product, payMethod, counterparty, status
        ).joinToString("\u001F")
    )
}
