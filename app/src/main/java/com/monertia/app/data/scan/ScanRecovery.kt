package com.monertia.app.data.scan

import java.time.YearMonth

/** 只定位有前后两行证据的单个空档。缺少首末月、多处断档和冲突仍交给补图/完整手填。 */
internal fun ScanMergeResult.singleGap(): String? {
    if (conflicts.isNotEmpty() || totalConflict) return null
    val keys = months.map { YearMonth.parse(it.periodKey) }.distinct().sorted()
    var gap: YearMonth? = null
    for ((a, b) in keys.zipWithNext()) {
        if (a.plusMonths(1) == b) continue
        if (gap != null || a.plusMonths(2) != b) return null
        gap = a.plusMonths(1)
    }
    return gap?.toString()
}

/** 二次识别只能补证据，原有行、到期日和总额不可被覆盖。 */
internal fun ScanMergeResult.recoverGap(retry: ScanMergeResult): ScanMergeResult? {
    val key = singleGap() ?: return null
    val total = parsedTotalCents ?: return null
    if (retry.conflicts.isNotEmpty() || retry.totalConflict ||
        retry.parsedTotalCents?.let { it != total } == true) return null
    val old = months.associateBy { it.periodKey }
    for (candidate in retry.months) {
        if (candidate.periodKey == key) continue
        val prior = old[candidate.periodKey] ?: return null
        if (prior.amountCents != candidate.amountCents ||
            (prior.dueDay != null && candidate.dueDay != null && prior.dueDay != candidate.dueDay)) return null
    }
    val row = retry.months.singleOrNull { it.periodKey == key } ?: return null
    val gap = YearMonth.parse(key)
    val adjacent = listOf(gap.minusMonths(1), gap.plusMonths(1)).map { it.toString() }
    if (!adjacent.all { k -> retry.months.any { it.periodKey == k } }) return null
    if (row.dueDay == null || adjacent.any { old[it]?.dueDay != row.dueDay }) return null
    if (total < monthSumCents || total - monthSumCents != row.amountCents) return null
    return copy(months = (months + row).sortedBy { it.periodKey }, rawEntryCount = rawEntryCount + row.rawEntryCount)
}

/** 识别到的总额小于明细合计时，第二次读数仅可作为待人工选择的候选项。 */
internal fun ScanMergeResult.offerAlternateTotal(retry: ScanMergeResult): ScanMergeResult? {
    val first = parsedTotalCents ?: return null
    val alternative = retry.parsedTotalCents ?: return null
    if (first >= monthSumCents || alternative != monthSumCents || singleGap() != null ||
        conflicts.isNotEmpty() || retry.conflicts.isNotEmpty()) return null
    fun ScanMergeResult.values() = months.associate { it.periodKey to (it.amountCents to it.dueDay) }
    if (values() != retry.values()) return null
    return copy(totalCandidates = listOf(first, alternative))
}

/** A hand-entered line must contribute an amount of its own. OCR may otherwise
 * infer an amount from a following line and silently drop an unfinished month. */
internal fun readManualSchedule(
    text: String, options: ScanParseOptions, prior: ScanMergeResult? = null
): ScanMergeResult {
    val lines = text.split('\n', ';', '；').map { it.trim() }.filter { it.isNotBlank() }
    val empty = Regex("""(?:(?:20\d\d|2100)[年./-])?\d{1,2}月?(?:[月./-]\d{1,2}日?)?""")
    val money = Regex("""(?:^|[\s:：¥￥月日还额])(?:\d{1,3}(?:,\d{3})+|\d{1,9})(?:\.\d{1,2})?\s*元?$""")
    for ((index, line) in lines.withIndex()) {
        require(!empty.matches(line)) { "请补填 $line 的金额，无需还款填 0" }
        require(money.containsMatchIn(line) || line.endsWith("无需还款")) {
            "请核对第 ${index + 1} 行金额，最多两位小数"
        }
    }
    val draft = ScheduleMerger.parseManual(text, options)
    require(draft.months.isNotEmpty()) { "请按每行一个月份和金额填写，如 2027-01 100.00" }
    require(draft.ignoredLines == 0 && draft.rawEntryCount + draft.totalCandidates.size == lines.size &&
        draft.refunds.isEmpty()) { "有行未识别，请核对月份、金额及总额" }
    require(prior?.totalConflict != true || draft.totalCandidates.isNotEmpty()) { "请填写核对后的全部待还" }
    val previous = prior?.months.orEmpty().associateBy { it.periodKey }
    // Dates in the hand-written form do not identify a platform. Preserve the
    // original due day when only the amount was edited.
    return draft.copy(productHint = prior?.productHint, months = draft.months.map { row ->
        row.copy(dueDay = row.dueDay ?: previous[row.periodKey]?.dueDay)
    })
}
