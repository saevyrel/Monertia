/*
 * File-format reader adapted from SmartLedger's BillImport.kt (parseBytes / readXlsx / logicalLines)
 * — MIT License, Copyright (c) 2026 SmartLedger. See StatementParser.kt for the full notice.
 *
 * 纯 JDK：ZipInputStream + javax.xml + Charset；不写临时文件、不联网、不引入新依赖。
 */
package com.monertia.core.importing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

/**
 * 把输入字节归一成待识别表格：[Candidate] 里的 rows 是已按 CSV 规则拆好的单元格。
 * 一个文件/压缩包可能产生多个候选（UTF-8/GB18030 两种解码、多个 sheet、多个 csv/xlsx 条目），
 * 由 [StatementParser] 按表头识别、按渠道合并。
 */
internal object StatementFileReader {

    data class Candidate(val name: String, val rows: List<List<String>>)

    data class Result(
        val candidates: List<Candidate> = emptyList(),
        val warnings: List<String> = emptyList(),
        val error: String? = null
    )

    private const val MAX_ENTRIES = 256
    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 128L * 1024 * 1024
    private val GB18030: Charset = Charset.forName("GB18030")

    private class ArchiveTooLargeException(message: String) : Exception(message)

    fun read(bytes: ByteArray, fileName: String): Result {
        if (bytes.isEmpty()) return Result(error = StatementParser.EMPTY_FILE)
        val label = fileName.trim().ifBlank { "输入文件" }

        if (isZipMagic(bytes)) {
            val entries = try {
                readZipEntries(bytes)
            } catch (e: ArchiveTooLargeException) {
                return Result(error = StatementParser.TOO_LARGE)
            } catch (e: Exception) {
                return Result(
                    error = StatementParser.corruptArchive(label),
                    warnings = listOf("压缩包/xlsx 读取失败：${e.message ?: e.javaClass.simpleName}")
                )
            }
            if (entries.isEmpty()) {
                return Result(
                    error = StatementParser.corruptArchive(label),
                    warnings = listOf("压缩包为空或没有可读取条目。")
                )
            }
            if (StatementXlsxReader.looksLikeXlsx(entries)) {
                val workbook = StatementXlsxReader.read(entries)
                if (workbook.sheets.isEmpty()) {
                    val error = if (workbook.hadSheetXml) {
                        StatementParser.corruptArchive(label)
                    } else {
                        StatementParser.noSheet(label)
                    }
                    return Result(warnings = workbook.warnings, error = error)
                }
                val candidates = workbook.sheets.map { sheet ->
                    Candidate("$label#${sheet.name}", sheet.rows)
                }
                return Result(candidates = candidates, warnings = workbook.warnings)
            }
            return readZipBundle(entries, label)
        }

        // 纯文本 CSV：UTF-8 / GB18030（以及 UTF-16 BOM）；与上游一致先 UTF-8 后 GBK。
        val candidates = mutableListOf<Candidate>()
        for ((_, text) in textDecodings(bytes)) {
            if (text.isBlank()) continue
            candidates += Candidate(label, parseTextTable(text))
        }
        if (candidates.isEmpty()) return Result(error = StatementParser.EMPTY_FILE)
        return Result(candidates = candidates)
    }

    private fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()

    private fun readZipBundle(entries: Map<String, ByteArray>, label: String): Result {
        val candidates = mutableListOf<Candidate>()
        val warnings = mutableListOf<String>()

        for ((rawName, data) in entries) {
            val name = rawName.replace('\\', '/').trimStart('/')
            if (name.isEmpty() || data.isEmpty() || isMetadataEntry(name)) continue
            val lower = name.lowercase()
            when {
                lower.endsWith(".xlsx") || isZipMagic(data) -> {
                    val nested = runCatching { readZipEntries(data) }.getOrNull()
                    val isWorkbook = nested != null && StatementXlsxReader.looksLikeXlsx(nested)
                    if (!isWorkbook) {
                        if (lower.endsWith(".xlsx")) {
                            warnings += "压缩包内 $name 无法读取或不是有效的 xlsx，已忽略。"
                        }
                        continue
                    }
                    val workbook = StatementXlsxReader.read(nested!!)
                    warnings += workbook.warnings.map { "$name: $it" }
                    if (workbook.sheets.isEmpty()) {
                        warnings += "压缩包内 $name 没有可读取的工作表，已忽略。"
                        continue
                    }
                    workbook.sheets.forEach { sheet ->
                        candidates += Candidate("$label!$name#${sheet.name}", sheet.rows)
                    }
                }
                lower.endsWith(".csv") || lower.endsWith(".txt") -> {
                    for ((_, text) in textDecodings(data)) {
                        if (text.isBlank()) continue
                        candidates += Candidate("$label!$name", parseTextTable(text))
                    }
                }
                lower.endsWith(".xls") -> {
                    warnings += "压缩包内 $name 是旧版 .xls，暂不支持；请导出 xlsx 或 csv。"
                }
                else -> Unit
            }
        }

        if (candidates.isEmpty()) {
            warnings += "压缩包内没有找到可识别的 xlsx/csv 账单文件。"
            return Result(warnings = warnings, error = StatementParser.UNRECOGNIZED)
        }
        return Result(candidates = candidates, warnings = warnings)
    }

    private fun isMetadataEntry(name: String): Boolean {
        val parts = name.split('/')
        if (parts.any { it == "__MACOSX" }) return true
        val base = parts.lastOrNull().orEmpty()
        return base.startsWith(".") || base.startsWith("~$") || base.equals("Thumbs.db", ignoreCase = true)
    }

    private fun parseTextTable(text: String): List<List<String>> =
        StatementText.logicalLines(text).map { StatementText.parseCsvLine(it) }

    /**
     * 文本解码候选：UTF-16 BOM 优先；否则 UTF-8 与 GB18030 都试。
     * 上游 parseBytes 就是「先 UTF-8，失败再 GB18030」；这里把两种结果都交给表头识别，
     * 避免乱码文本误命中（正常文件只有正确解码能过表头）。
     */
    private fun textDecodings(bytes: ByteArray): List<Pair<String, String>> {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) {
                return listOf("UTF-16BE" to String(bytes, Charsets.UTF_16BE))
            }
            if (b0 == 0xFF && b1 == 0xFE) {
                return listOf("UTF-16LE" to String(bytes, Charsets.UTF_16LE))
            }
        }
        return listOf(
            "UTF-8" to String(bytes, Charsets.UTF_8),
            "GB18030" to String(bytes, GB18030)
        )
    }

    private fun readZipEntries(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var count = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                count++
                if (count > MAX_ENTRIES) throw ArchiveTooLargeException("压缩包条目超过 $MAX_ENTRIES 个")
                if (!entry.isDirectory) {
                    val name = entry.name.replace('\\', '/').trimStart('/')
                    if (name.isNotEmpty()) {
                        val data = readEntryBounded(zip)
                        total += data.size
                        if (total > MAX_TOTAL_BYTES) {
                            throw ArchiveTooLargeException("压缩包解压后超过 ${MAX_TOTAL_BYTES / (1024 * 1024)}MB")
                        }
                        if (name !in out) out[name] = data
                    }
                }
                zip.closeEntry()
            }
        }
        return out
    }

    private fun readEntryBounded(zip: ZipInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var size = 0
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            size += read
            if (size > MAX_ENTRY_BYTES) {
                throw ArchiveTooLargeException("单个压缩条目超过 ${MAX_ENTRY_BYTES / (1024 * 1024)}MB")
            }
            out.write(buffer, 0, read)
        }
        zip.closeEntry()
        return out.toByteArray()
    }
}
