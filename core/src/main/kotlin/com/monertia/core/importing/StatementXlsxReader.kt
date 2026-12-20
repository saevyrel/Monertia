/*
 * XLSX reader ported and hardened from SmartLedger's BillImport.kt (readXlsx/xmlTextList/childText)
 * — MIT License, Copyright (c) 2026 SmartLedger. See StatementParser.kt for the full notice.
 */
package com.monertia.core.importing

import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 纯 JDK 的极简 XLSX 读取器：只取 sharedStrings + 工作表单元格，不解析样式/公式/合并单元格。
 *
 * 相比上游修复/增强了：
 * - 直接按字节解析 XML（尊重 XML 声明的编码，不再 UTF-8 二次转码）；
 * - 支持 inlineStr（上游 childText 只找直接子节点 t，会读空）；
 * - 按 `<row>` 与单元格 r 引用定位，空列补齐、乱序/缺省 ref 更稳；
 * - 解析全部 worksheet，由上层按表头挑选（封面页/说明页不会挡住数据页）；
 * - 禁用 DOCTYPE/外部实体，避免恶意文件 XXE。
 */
internal object StatementXlsxReader {

    data class Sheet(val name: String, val rows: List<List<String>>)

    data class Result(
        val sheets: List<Sheet>,
        val warnings: List<String> = emptyList(),
        val hadSheetXml: Boolean = false,
        val hadWorkbook: Boolean = false
    )

    private val SHEET_ENTRY = Regex("^xl/worksheets/sheet[^/]*\\.xml$", RegexOption.IGNORE_CASE)
    private val SHEET_NUMBER = Regex("sheet(\\d+)\\.xml$", RegexOption.IGNORE_CASE)

    /** 压缩包条目是否整体是一个 xlsx（而不是「内含 xlsx/csv 的普通 zip」）。 */
    fun looksLikeXlsx(entries: Map<String, ByteArray>): Boolean {
        val byLower = entries.keys.associateBy { normalizeEntryName(it).lowercase() }
        if (byLower.keys.any { SHEET_ENTRY.matches(it) }) return true
        if ("xl/workbook.xml" in byLower) return true
        if ("xl/sharedstrings.xml" in byLower) return true
        val contentTypes = entries.entries.firstOrNull { normalizeEntryName(it.key).lowercase() == "[content_types].xml" }
        if (contentTypes != null) {
            val text = runCatching { contentTypes.value.toString(Charsets.UTF_8) }.getOrDefault("")
            if (text.contains("spreadsheetml", ignoreCase = true)) return true
        }
        return false
    }

    fun read(entries: Map<String, ByteArray>): Result {
        val warnings = mutableListOf<String>()
        val byLower = LinkedHashMap<String, ByteArray>()
        for ((name, bytes) in entries) {
            val key = normalizeEntryName(name).lowercase()
            if (key !in byLower) byLower[key] = bytes
        }
        val hadWorkbook = "xl/workbook.xml" in byLower
        val sheetEntries = entries.entries
            .filter { SHEET_ENTRY.matches(normalizeEntryName(it.key)) }
            .sortedWith(compareBy({ sheetOrder(normalizeEntryName(it.key)) }, { normalizeEntryName(it.key) }))
        if (sheetEntries.isEmpty()) {
            return Result(emptyList(), warnings, hadSheetXml = false, hadWorkbook = hadWorkbook)
        }

        val shared = runCatching { parseSharedStrings(byLower["xl/sharedstrings.xml"]) }
            .onFailure { warnings += "sharedStrings.xml 解析失败：${it.message ?: "未知错误"}" }
            .getOrDefault(emptyList())

        val sheets = mutableListOf<Sheet>()
        for ((rawName, bytes) in sheetEntries) {
            val name = normalizeEntryName(rawName)
            val rows = try {
                parseSheet(bytes, shared)
            } catch (e: Exception) {
                warnings += "$name 解析失败：${e.message ?: "未知错误"}"
                continue
            }
            sheets.add(Sheet(name, rows))
        }
        return Result(sheets, warnings, hadSheetXml = true, hadWorkbook = hadWorkbook)
    }

    private fun normalizeEntryName(name: String): String =
        name.replace('\\', '/').trimStart('/')

    private fun sheetOrder(name: String): Int =
        SHEET_NUMBER.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private fun parseSharedStrings(bytes: ByteArray?): List<String> {
        if (bytes == null || bytes.isEmpty()) return emptyList()
        val doc = parseXml(bytes)
        val nodes = doc.getElementsByTagName("*")
        val out = ArrayList<String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            if (localName(node) == "si") out.add(node.textContent.orEmpty().trim())
        }
        return out
    }

    private fun parseSheet(bytes: ByteArray, shared: List<String>): List<List<String>> {
        val doc = parseXml(bytes)
        val rows = ArrayList<List<String>>()
        var current = ArrayList<String>()
        var currentRowNumber: String? = null
        var pendingRowNumber: String? = null
        var nextCol = 0

        fun flush() {
            if (current.isNotEmpty()) rows.add(current)
            current = ArrayList()
            currentRowNumber = null
        }

        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            when (localName(node)) {
                "row" -> {
                    flush()
                    pendingRowNumber = digits(node.getAttribute("r")).ifEmpty { null }
                    nextCol = 0
                }
                "c" -> {
                    val ref = node.getAttribute("r").trim()
                    val refRow = digits(ref)
                    val refLetters = ref.takeWhile { it.isLetter() }
                    val rowKey = refRow.ifEmpty { pendingRowNumber ?: currentRowNumber ?: "1" }
                    if (currentRowNumber != null && rowKey != currentRowNumber && current.isNotEmpty()) {
                        flush()
                    }
                    if (currentRowNumber == null || rowKey != currentRowNumber) {
                        if (current.isNotEmpty()) flush()
                        currentRowNumber = rowKey
                    }
                    val col = if (refLetters.isNotEmpty()) columnIndex(refLetters) else nextCol
                    nextCol = col + 1
                    while (current.size <= col) current.add("")
                    current[col] = cellValue(node, shared)
                }
            }
        }
        flush()
        return rows
    }

    private fun cellValue(cell: Element, shared: List<String>): String {
        val type = cell.getAttribute("t")
        return when (type) {
            "s" -> {
                val raw = childText(cell, "v").trim()
                val index = raw.toIntOrNull()
                if (index != null && index in shared.indices) shared[index] else ""
            }
            "inlineStr" -> inlineText(cell)
            "" -> {
                val inline = childElement(cell, "is")
                if (inline != null && childElement(cell, "v") == null) inlineText(cell) else childText(cell, "v")
            }
            else -> childText(cell, "v")
        }
    }

    private fun inlineText(cell: Element): String {
        val isNode = childElement(cell, "is") ?: cell
        return isNode.textContent.orEmpty().trim()
    }

    private fun childElement(node: Element, local: String): Element? {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element && localName(child) == local) return child
        }
        return null
    }

    private fun childText(node: Element, local: String): String =
        childElement(node, local)?.textContent.orEmpty().trim()

    private fun localName(element: Element): String =
        element.localName ?: element.nodeName.substringAfter(':')

    private fun digits(value: String): String = value.filter { it.isDigit() }

    private fun columnIndex(letters: String): Int {
        var index = 0
        for (ch in letters) {
            val upper = ch.uppercaseChar()
            if (upper < 'A' || upper > 'Z') continue
            index = index * 26 + (upper - 'A' + 1)
        }
        return (index - 1).coerceAtLeast(0)
    }

    private fun parseXml(bytes: ByteArray): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        // 真机 Android 的默认 DocumentBuilderFactory 对 XInclude/实体展开开关会抛
        // UnsupportedOperationException（"This parser does not support specification ..."），
        // JVM 单测不会暴露；这两个是可选的防御性设置，不支持时跳过即可（不解析外部实体由后续 feature 兜底）。
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.isExpandEntityReferences = false }
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        val builder = factory.newDocumentBuilder()
        builder.setErrorHandler(object : ErrorHandler {
            override fun warning(exception: SAXParseException) = Unit
            override fun error(exception: SAXParseException) {
                throw exception
            }

            override fun fatalError(exception: SAXParseException) {
                throw exception
            }
        })
        return builder.parse(ByteArrayInputStream(bytes))
    }
}
