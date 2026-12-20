package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors

internal sealed interface LegalBlock {
    data class Heading(val level: Int, val text: String) : LegalBlock
    data class Paragraph(val text: String) : LegalBlock
    data class Bullet(val text: String) : LegalBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : LegalBlock
    data object Divider : LegalBlock
}

private val TABLE_SEP_CELL = Regex("^:?-{2,}:?$")

private fun splitTableRow(line: String): List<String> =
    line.trim()
        .removePrefix("|")
        .removeSuffix("|")
        .split("|")
        .map { it.trim() }

private fun isTableSeparator(line: String): Boolean {
    val trimmed = line.trim()
    if (!trimmed.contains('|')) return false
    val cells = splitTableRow(trimmed)
    return cells.isNotEmpty() && cells.all { TABLE_SEP_CELL.matches(it) }
}

/** 轻量离线 Markdown 解析器：仅覆盖法律文档实际用到的标题、段落、列表、表格与分隔线。 */
internal fun parseLegalMarkdown(raw: String): List<LegalBlock> {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
    val blocks = mutableListOf<LegalBlock>()
    val para = mutableListOf<String>()

    fun flushParagraph() {
        if (para.isNotEmpty()) {
            val joined = para.joinToString(" ").trim()
            if (joined.isNotEmpty()) blocks += LegalBlock.Paragraph(joined)
            para.clear()
        }
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i].trim()
        when {
            line.isEmpty() -> {
                flushParagraph()
                i++
            }
            line == "---" || line == "***" || line == "___" -> {
                flushParagraph()
                blocks += LegalBlock.Divider
                i++
            }
            line.startsWith("### ") -> {
                flushParagraph()
                blocks += LegalBlock.Heading(3, line.removePrefix("### ").trim())
                i++
            }
            line.startsWith("## ") -> {
                flushParagraph()
                blocks += LegalBlock.Heading(2, line.removePrefix("## ").trim())
                i++
            }
            line.startsWith("# ") -> {
                flushParagraph()
                blocks += LegalBlock.Heading(1, line.removePrefix("# ").trim())
                i++
            }
            line.startsWith("- ") || line.startsWith("* ") -> {
                flushParagraph()
                blocks += LegalBlock.Bullet(line.drop(2).trim())
                i++
            }
            line.startsWith("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1]) -> {
                flushParagraph()
                val headers = splitTableRow(line)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val rowLine = lines[i].trim()
                    if (!rowLine.startsWith("|")) break
                    rows += splitTableRow(rowLine)
                    i++
                }
                blocks += LegalBlock.Table(headers, rows)
            }
            else -> {
                para += line
                i++
            }
        }
    }
    flushParagraph()
    return blocks
}

/** 解析行内 `**加粗**` 与 `` `行内代码` ``（支持加粗内嵌套代码），不残留原始 Markdown 符号。 */
internal fun formatInlineMarkdown(
    text: String,
    boldColor: Color,
    codeColor: Color,
    codeBg: Color
): AnnotatedString = buildAnnotatedString {
    appendInlineMarkdown(this, text, boldColor, codeColor, codeBg, isBold = false)
}

private fun appendInlineMarkdown(
    builder: AnnotatedString.Builder,
    text: String,
    boldColor: Color,
    codeColor: Color,
    codeBg: Color,
    isBold: Boolean
) {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    val content = text.substring(i + 2, end)
                    val start = builder.length
                    appendInlineMarkdown(builder, content, boldColor, codeColor, codeBg, isBold = true)
                    builder.addStyle(
                        SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor),
                        start,
                        builder.length
                    )
                    i = end + 2
                } else {
                    builder.append("**")
                    i += 2
                }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    val content = text.substring(i + 1, end)
                    val start = builder.length
                    builder.append(content)
                    builder.addStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Normal,
                            color = codeColor,
                            background = codeBg
                        ),
                        start,
                        builder.length
                    )
                    i = end + 1
                } else {
                    builder.append('`')
                    i += 1
                }
            }
            else -> {
                builder.append(text[i])
                i++
            }
        }
    }
}

/** 将纯文本协议内的段落软换行合并为自然段，避免窄屏锯齿折行（不改动任何文字内容）。 */
internal fun reflowPlainLegalText(raw: String): String {
    val paragraphs = raw.replace("\r\n", "\n").replace('\r', '\n').trim().split(Regex("\n{2,}"))
    return paragraphs.joinToString("\n\n") { block ->
        val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
        lines.joinToString(" ")
    }
}

@Composable
internal fun LegalMarkdownView(raw: String, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val blocks = remember(raw) { parseLegalMarkdown(raw) }
    val codeBg = c.softSurface
    SelectionContainer(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEachIndexed { idx, block ->
                when (block) {
                    is LegalBlock.Heading -> {
                        if (idx > 0) Spacer(Modifier.height(if (block.level == 2) 6.dp else 2.dp))
                        val size = when (block.level) {
                            1 -> 18.sp
                            2 -> 15.sp
                            else -> 13.5.sp
                        }
                        Text(
                            text = formatInlineMarkdown(block.text, c.ink, c.brand, codeBg),
                            color = c.ink,
                            fontSize = size,
                            fontWeight = FontWeight.Bold,
                            lineHeight = (size.value + 7f).sp
                        )
                    }
                    is LegalBlock.Paragraph -> {
                        Text(
                            text = formatInlineMarkdown(block.text, c.ink, c.ink, codeBg),
                            color = c.ink,
                            fontSize = 13.5.sp,
                            lineHeight = 21.sp
                        )
                    }
                    is LegalBlock.Bullet -> {
                        Row(Modifier.fillMaxWidth()) {
                            Text("•", modifier = Modifier.padding(end = 8.dp), color = c.sub, fontSize = 13.5.sp, lineHeight = 21.sp)
                            Text(
                                text = formatInlineMarkdown(block.text, c.ink, c.ink, codeBg),
                                modifier = Modifier.weight(1f),
                                color = c.ink,
                                fontSize = 13.5.sp,
                                lineHeight = 21.sp
                            )
                        }
                    }
                    is LegalBlock.Divider -> {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = c.line)
                    }
                    is LegalBlock.Table -> {
                        LegalMarkdownTable(block)
                    }
                }
            }
        }
    }
}

@Composable
private fun LegalMarkdownTable(table: LegalBlock.Table) {
    val c = LocalM5Colors.current
    val colCount = table.headers.size.coerceAtLeast(1)
    if (colCount == 3 && table.headers.firstOrNull() == "组件") {
        // 依赖清单：首行全宽展示组件名，次行展示版本与许可证，避免窄屏把包名/版本号劈成两半。
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.softSurface)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            table.rows.forEachIndexed { idx, row ->
                if (idx > 0) HorizontalDivider(color = c.line)
                Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                    Text(
                        formatInlineMarkdown(row.getOrElse(0) { "" }, c.ink, c.ink, Color.Transparent),
                        color = c.ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 17.sp
                    )
                    val ver = row.getOrElse(1) { "" }.replace("`", "")
                    val lic = row.getOrElse(2) { "" }.replace("`", "")
                    Text(
                        listOf(ver, lic).filter { it.isNotBlank() }.joinToString(" · "),
                        color = c.sub,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    } else if (colCount <= 3 && table.headers.firstOrNull() != "资源") {
        val weights = remember(colCount) {
            when (colCount) {
                3 -> listOf(1.1f, 0.55f, 1.35f)
                2 -> listOf(1.2f, 1f)
                else -> listOf(1f)
            }
        }
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.softSurface)
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                table.headers.forEachIndexed { idx, h ->
                    Text(
                        formatInlineMarkdown(h, c.ink, c.ink, Color.Transparent),
                        modifier = Modifier.weight(weights.getOrElse(idx) { 1f }),
                        color = c.sub,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 16.sp
                    )
                }
            }
            table.rows.forEach { row ->
                HorizontalDivider(color = c.line)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (idx in 0 until colCount) {
                        val cell = row.getOrElse(idx) { "" }
                        Text(
                            formatInlineMarkdown(cell, c.ink, c.ink, Color.Transparent),
                            modifier = Modifier.weight(weights.getOrElse(idx) { 1f }),
                            color = c.ink,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
            }
        }
    } else {
        // 4 列及以上明细表改为竖排条目卡片，避免窄屏裁切或隐藏横向滚动内容。
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            table.rows.forEach { row ->
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.softSurface)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    val primary = row.getOrElse(0) { "" }
                    Text(
                        formatInlineMarkdown(primary, c.ink, c.ink, Color.Transparent),
                        color = c.ink,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 18.sp
                    )
                    for (idx in 1 until colCount) {
                        val cell = row.getOrElse(idx) { "" }
                        if (cell.isBlank()) continue
                        val header = table.headers.getOrElse(idx) { "" }
                        Text(
                            buildAnnotatedString {
                                val labelStart = length
                                append("$header：")
                                addStyle(SpanStyle(color = c.sub), labelStart, length)
                                append(formatInlineMarkdown(cell, c.ink, c.ink, Color.Transparent))
                            },
                            color = c.ink,
                            fontSize = 11.5.sp,
                            lineHeight = 16.5.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun LegalPlainTextView(raw: String, reflow: Boolean = false, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val text = remember(raw, reflow) {
        if (reflow) reflowPlainLegalText(raw) else raw.replace("\r\n", "\n").trim()
    }
    SelectionContainer(modifier = modifier.fillMaxWidth()) {
        Text(
            text = text,
            modifier = Modifier.fillMaxWidth(),
            color = c.ink,
            fontFamily = if (reflow) FontFamily.Default else FontFamily.Monospace,
            fontSize = if (reflow) 12.5.sp else 11.5.sp,
            lineHeight = if (reflow) 19.sp else 17.5.sp
        )
    }
}
