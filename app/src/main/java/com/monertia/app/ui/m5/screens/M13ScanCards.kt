package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.ScanDiffAction
import com.monertia.app.data.ScheduleImportPreview
import com.monertia.app.data.scan.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.M5Format.yuan
import com.monertia.app.ui.m5.theme.LocalM5Colors
import java.time.YearMonth

/** Include explicit gaps between first and last due months. Unread months have no amount. */
internal fun ScanMergeResult.missingMonths(limit: Int = 36): List<String> =
    months.map { YearMonth.parse(it.periodKey) }.distinct().sorted().asSequence().zipWithNext()
        .flatMap { (a, b) -> generateSequence(a.plusMonths(1)) { it.plusMonths(1) }.takeWhile { it < b } }
        .take(limit).map { it.toString() }.toList()

internal fun ScanMergeResult.editText(total: Long?): String = buildString {
    total?.let { appendLine("全部待还 ${java.math.BigDecimal.valueOf(it, 2).toPlainString()}") }
    val amounts = months.associateBy { it.periodKey }
    for (key in (amounts.keys + missingMonths()).sorted()) {
        val row = amounts[key]
        val value = if (row == null || row.conflict) "" else java.math.BigDecimal.valueOf(row.amountCents, 2).toPlainString()
        appendLine("$key $value")
    }
}.trimEnd()

@Composable
internal fun ScanHeading(label: String, title: String, caption: String) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().m13Ticket(false).padding(horizontal = 18.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        M13Hint(label)
        Text(title, color = c.brand, fontSize = 29.sp, lineHeight = 37.sp, fontWeight = FontWeight.Bold)
        if (caption.isNotBlank()) M13Hint(caption)
    }
}

@Composable
internal fun ScanAmountCard(
    resolved: ScanMergeResult, v: ScanVerification, fromImage: Boolean, targetName: String
) {
    val expected = v.chosenTotalCents ?: v.existingDebtCents
    val gap = expected?.minus(v.monthSumCents)
    val missing = if (fromImage) resolved.missingMonths() else emptyList()
    val status = when {
        v.conflictCount > 0 -> "冲突 ${v.conflictCount} 个月"
        missing.isNotEmpty() -> "待填 ${missing.size} 个月"
        v.totalConflict -> "待选总额"
        else -> "${v.nonzeroMonthCount} 个月"
    }
    Column(Modifier.fillMaxWidth().m13Ticket(false).padding(17.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        M13Captions(if (gap == null || gap == 0L) "月表合计" else if (gap > 0) "月表差额" else "月表超出", status)
        M13Amount(yuan(if (gap == null || gap == 0L) v.monthSumCents else kotlin.math.abs(gap)), Modifier.fillMaxWidth(), 36f)
        if (expected != null) {
            M13Track(v.monthSumCents.toFloat() / expected.coerceAtLeast(1L))
            M13Captions("已识别 ${yuan(v.monthSumCents)}",
                (if (v.chosenTotalCents != null) "账单 " else "欠款 ") + yuan(expected))
        }
        M13Hint(targetName)
    }
}

@Composable
internal fun ScanMonthList(
    resolved: ScanMergeResult, preview: ScanPreview?, v: ScanVerification, fromImage: Boolean,
    isFinal: Boolean, enabled: Boolean, dueDay: Int, setTotal: (Long) -> Unit,
    resolve: (String, Long) -> Unit, setAction: (String, ScanDiffAction) -> Unit, addMonth: (MergedMonth) -> Unit
) {
    val c = LocalM5Colors.current
    val gap = resolved.singleGap()
    val expected = v.chosenTotalCents ?: v.existingDebtCents
    val months = resolved.months.associateBy { it.periodKey }
    val missing = if (fromImage) resolved.missingMonths() else listOfNotNull(gap).filter { v.incompleteReason != null }
    val planned = preview?.rows.orEmpty().associateBy { it.periodKey }
    val keys = (months.keys + missing + planned.keys).sorted()
    if (resolved.totalConflict) M13Fields {
        M13Hint("截图中的全部待还金额不同，请按原账单选择。")
        resolved.totalCandidates.forEach { value ->
            ImportChoice(yuan(value), value == v.chosenTotalCents, Modifier.fillMaxWidth(), enabled && !isFinal) { setTotal(value) }
        }
    }
    M13Group {
        keys.forEachIndexed { index, key ->
            val month = months[key]
            val change = planned[key]
            val removed = change?.removed == true
            val amount = when {
                removed -> "移除"
                month == null -> "待填"
                month.conflict -> "待核对"
                month.isZero -> "无需还款"
                else -> yuan(month.amountCents)
            }
            val status = when (change?.status) {
                ScanPreviewStatus.MATCHED -> "一致"
                ScanPreviewStatus.DIFF -> if (change.action == ScanDiffAction.CORRECT) "校正" else "保留现有"
                ScanPreviewStatus.NEW -> if (isFinal) "新增" else ""
                ScanPreviewStatus.REPLACE -> if (removed) "上次导入" else "替换"
                ScanPreviewStatus.SAME -> "已存在"
                null -> ""
            }
            val previous = change?.existingAmountCents?.let { old ->
                val day = change.existingDueDay
                val due = when {
                    !change.existingDueDayConsistent -> " · 多个到期日"
                    day != null && day != dueDay -> " · ${day}日"
                    else -> ""
                }
                "原 ${yuan(old)}$due"
            }
            val note = listOfNotNull(status.ifBlank { null }, previous, change?.sourceLabel?.takeIf { it.isNotBlank() }).joinToString(" · ")
            M13Fact(key + (month?.dueDay?.let { " · ${it}日" } ?: ""), amount, note, first = index == 0,
                color = if (month == null || month.conflict || removed) c.danger else c.ink)
            if (month?.conflict == true) month.candidates.forEach { item ->
                ImportChoice(if (item.amountCents == 0L) "无需还款" else yuan(item.amountCents),
                    false, Modifier.fillMaxWidth().padding(bottom = 6.dp), enabled && !isFinal) { resolve(key, item.amountCents) }
            }
            if (change?.status == ScanPreviewStatus.DIFF) {
                if (!change.canCorrect) M13Hint(change.cannotCorrectReason ?: "此月需到原账单处理。", Modifier.padding(bottom = 10.dp))
                else if (!isFinal) {
                    M13Segments(listOf("保留现有", "按导入校正"), if (change.action == ScanDiffAction.CORRECT) 1 else 0,
                        Modifier.padding(bottom = 10.dp), inset = true, enabled = enabled) {
                        setAction(key, if (it == 1) ScanDiffAction.CORRECT else ScanDiffAction.KEEP)
                    }
                }
            }
            if (key == gap && !isFinal && expected != null && expected >= v.monthSumCents && !removed) {
                var input by remember(key, expected) { mutableStateOf("") }
                val cents = M5Format.parseYuan(input)
                val fits = cents != null && cents == expected - v.monthSumCents
                M5Input(input, { input = it.take(16) }, "${monthLabel(key)}待还（元）", "无需还款填 0",
                    keyboardType = KeyboardType.Decimal, enabled = enabled,
                    error = if (input.isNotBlank() && !fits) "补入后与总额不符" else null)
                M5Button("补入${monthLabel(key)}", {
                    if (fits) addMonth(MergedMonth(key, cents,
                        if (cents == 0L) ScanMonthKind.ZERO else ScanMonthKind.BILL, dueDay = dueDay, resolvedByUser = true))
                }, Modifier.padding(vertical = 8.dp), kind = M5ButtonKind.SECONDARY, enabled = fits && enabled)
            }
        }
        M13Fact("月份合计", yuan(v.monthSumCents), first = keys.isEmpty())
    }
}

@Composable
internal fun ScheduleImpact(data: ScheduleImportPreview, preview: ScanPreview?, dueDay: Int) {
    M13Fields {
        M13Hint("每月 ${dueDay} 日 · 短月取月末")
        M13ChangeRow("总欠款", yuan(data.debtBeforeCents), yuan(data.debtAfterCents))
        M13ChangeRow("本期应还", yuan(data.currentDueBeforeCents), yuan(data.currentDueAfterCents))
        M13ChangeRow("下次应还", yuan(data.nextDueBeforeCents), yuan(data.nextDueAfterCents))
        data.nextDueAfterEpochDay?.let { M13Hint("下次还款日 · ${java.time.LocalDate.ofEpochDay(it)}") }
        M13ChangeRow("待核差额", M5Format.signedMoney(data.deltaBeforeCents), M5Format.signedMoney(data.deltaAfterCents))
        if (data.openingBeforeCents > 0 || data.openingAfterCents > 0) {
            M13ChangeRow("期初应还", yuan(data.openingBeforeCents), yuan(data.openingAfterCents))
        }
        if (data.absorbedOpeningCents > 0) M13Hint("冲减期初应还 ${yuan(data.absorbedOpeningCents)}")
        data.replacedPlanId?.let { M13Hint("替换上次月表 #$it") }
        if (!preview?.removedPriorMonths.isNullOrEmpty()) M13FormError("将移除旧月表中的 ${preview?.removedPriorMonths?.joinToString("、")}")
        M13Hint("一致 ${data.matchedMonths} · 保留 ${data.keptMonths} · 校正 ${data.correctedMonths} · 新增 ${data.newMonths}")
    }
}
