package com.monertia.app.data.scan

import java.time.YearMonth
import com.monertia.core.model.SafeMoneyMath.sumExactOf

/**
 * 多页/多图/手填的“按年月合并”层（纯函数，可单测）。
 *
 * 合并规则（与 [JdBillParser] 输出的原始行配合）：
 *  1. OCR 行（真实京东版式/简化版式）：同一年月先按“金额”去重候选：
 *       - 所有出现行的金额相同（含长图底部重复月份 / 多图重叠 / OCR 重复行）→ 只算一次（去重）；
 *       - 同月出现不同金额（同页或跨页）→ **冲突**，列出候选金额，交人工选择（不求和、不静默取第一个）；
 *       - 同月同时出现“无需还款(0)”与正金额 → 冲突候选 [0, 正金额]。
 *     只有手填行（用户明确逐行填写）才累加；OCR 账单行不自动求和。
 *  2. 不同页（多图）之间、同一年月：与第 1 条同一规则（按金额候选归并，一致去重、不一致冲突）。
 *  3. 手填行：同一页（手填表单）内相同年月多行 → 全部累加（0 元行不参与），不做去重。
 *  4. 0 元（无需还款）月份保留在 [ScanMergeResult.zeroMonths] 用于展示，不进入导入行。
 *
 * “冲突”/“缺页”都不会编造金额：冲突必须人工选；缺页的差额由 [ScheduleVerifier] 保留为未拆余额。
 */
object ScheduleMerger {

    fun mergePages(pages: List<ParsedScanPage>, options: ScanParseOptions = ScanParseOptions()): ScanMergeResult {
        val entries = pages.flatMap { it.entries }
        val byPeriod = entries.groupBy { it.periodKey }
        val months = byPeriod.entries
            .sortedBy { it.key }
            .map { (period, rows) ->
                if (rows.all { it.origin == ScanMonthOrigin.MANUAL_ROW }) mergeManualMonth(period, rows)
                else mergeOcrMonth(period, rows)
            }

        val totals = pages.flatMap { it.totalCandidates }.distinct().sorted()
        val currentDues = pages.flatMap { it.currentDueCandidates }.distinct().sorted()
        val refunds = pages.flatMap { it.refunds }
        val hint = pages.mapNotNull { it.productHint }
            .groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key
        val pageKinds = pages.map { it.kind }
        val pageSummaries = pages.map { p ->
            ScanPageSummary(
                pageIndex = p.pageIndex,
                kind = p.kind,
                monthRows = p.entries.count { it.kind == ScanMonthKind.BILL && it.amountCents > 0L },
                zeroRows = p.entries.count { it.kind == ScanMonthKind.ZERO || it.amountCents == 0L },
                refundRows = p.refunds.size,
                totalCents = p.totalCandidates.singleOrNull(),
                recognizedLines = p.recognizedLines,
                ignoredLines = p.ignoredLines
            )
        }
        val rawCount = entries.size
        val dropped = months.sumOf { it.duplicateRowsDropped }
        val ignoredLines = pages.sumOf { it.ignoredLines }

        val notes = buildList {
            addAll(pages.flatMap { it.notes })
            val dedupedMonths = months.count { it.rawEntryCount > 1 && it.duplicateRowsDropped > 0 }
            if (dedupedMonths > 0) {
                add("已合并重复月份 $dedupedMonths 个，忽略重复行 $dropped 行（长图底部重复/多图重叠按年月去重）")
            }
            val conflictCount = months.count { it.conflict }
            if (conflictCount > 0) add("有 $conflictCount 个月份出现不同金额，需人工选择或手填修正（不自动相加）")
            if (totals.size > 1) add("识别到 ${totals.size} 个不同的全部待还金额，需人工选择")
            if (refunds.isNotEmpty()) add("检测到 ${refunds.size} 笔退款/已退记录，未冲减待还")
            else if (pageKinds.any { it == ScanPageKind.CONSUMPTION_DETAIL }) add("消费明细仅用于核对，不加入当前欠款")
            if (months.isEmpty() && totals.isEmpty() && currentDues.isEmpty()) add("未识别到可用的月份金额")
        }

        return ScanMergeResult(
            months = months,
            totalCandidates = totals,
            currentDueCandidates = currentDues,
            refunds = refunds,
            productHint = hint,
            pageSummaries = pageSummaries,
            pageKinds = pageKinds,
            rawEntryCount = rawCount,
            duplicateRowsDropped = dropped,
            ignoredLines = ignoredLines,
            notes = notes
        )
    }

    fun mergeTexts(texts: List<String>, options: ScanParseOptions = ScanParseOptions()): ScanMergeResult =
        mergePages(JdBillParser.parsePages(texts, options), options)

    /**
 * 手填月份与金额：每行 `YYYY-MM 金额`（也兼容 `2027年1月 100.00`、`2027-01-22 100.00`），
 * 可另起一行 `全部待还 300.00` 指定总额。与 OCR 共用同一解析/合并/验算/预览/确认流程。
     * 手填行同一年月多行按“相加”合并；支持 `;`/`；` 分隔。
     */
    fun parseManual(text: String, options: ScanParseOptions = ScanParseOptions()): ScanMergeResult {
        val normalized = text.replace("；", "\n").replace(";", "\n")
        val pages = JdBillParser.parsePages(listOf(normalized), options).map { page ->
            page.copy(entries = page.entries.map { it.copy(origin = ScanMonthOrigin.MANUAL_ROW) })
        }
        return mergePages(pages, options)
    }

    /**
     * 人工解决月份冲突：`choices` 为 年月 -> 选定金额（分）。选择 0 表示该月无需还款。
     * 未在 choices 中的冲突保持 conflict=true；返回新对象，不修改入参。
     */
    fun resolveMonthConflicts(result: ScanMergeResult, choices: Map<String, Long>): ScanMergeResult {
        if (result.conflicts.isEmpty() || choices.isEmpty()) return result
        val months = result.months.map { m ->
            if (!m.conflict) return@map m
            val chosen = choices[m.periodKey] ?: return@map m
            val amount = chosen.coerceAtLeast(0L)
            m.copy(
                amountCents = amount,
                kind = if (amount == 0L) ScanMonthKind.ZERO else ScanMonthKind.BILL,
                conflict = false,
                resolvedByUser = true
            )
        }
        return result.copy(months = months)
    }

    // ------------------------------------------------------------------ 单月合并

    private fun pickDueDay(raw: List<ScanMonthEntry>): Int? =
        raw.mapNotNull { it.dueDay }
            .groupingBy { it }.eachCount()
            .maxWithOrNull(compareBy<Map.Entry<Int, Int>> { it.value }.thenByDescending { it.key })?.key

    private fun mergeManualMonth(periodKey: String, rows: List<ScanMonthEntry>): MergedMonth {
        val pages = rows.map { it.pageIndex }.distinct().sorted()
        val total = rows.sumExactOf { it.amountCents.coerceAtLeast(0L) }
        val isZero = total == 0L
        val candidate = MonthCandidate(total, pages, rows.size)
        return MergedMonth(
            periodKey = periodKey,
            amountCents = total,
            kind = if (isZero) ScanMonthKind.ZERO else ScanMonthKind.BILL,
            dueDay = pickDueDay(rows),
            candidates = listOf(candidate),
            conflict = false,
            resolvedByUser = false,
            pages = pages,
            rawEntryCount = rows.size,
            duplicateRowsDropped = 0
        )
    }

    private fun mergeOcrMonth(periodKey: String, rows: List<ScanMonthEntry>): MergedMonth {
        val rawCount = rows.size
        val dueDay = pickDueDay(rows)
        // 真实京东版式：同月可能“待还标题行 + 底部重复行 + 多图重叠”同时出现。
        // 先按金额去重候选；只有一种金额才算确定，不同金额一律冲突（不累加、不取第一个）。
        val distinctAmounts = rows.map { it.amountCents.coerceAtLeast(0L) }.distinct().sorted()
        val candidates = distinctAmounts.map { amount ->
            val matching = rows.filter { it.amountCents.coerceAtLeast(0L) == amount }
            MonthCandidate(
                amountCents = amount,
                pages = matching.map { it.pageIndex }.distinct().sorted(),
                rawRows = matching.size
            )
        }
        val pages = rows.map { it.pageIndex }.distinct().sorted()

        if (candidates.size == 1) {
            val cand = candidates.single()
            val isZero = cand.amountCents == 0L
            val dropped = (rawCount - 1).coerceAtLeast(0)
            return MergedMonth(
                periodKey = periodKey,
                amountCents = cand.amountCents,
                kind = if (isZero) ScanMonthKind.ZERO else ScanMonthKind.BILL,
                dueDay = dueDay,
                candidates = candidates,
                conflict = false,
                resolvedByUser = false,
                pages = cand.pages,
                rawEntryCount = rawCount,
                duplicateRowsDropped = dropped
            )
        }

        // 冲突：每个不同金额保留为一个候选；同额重复行仍去重（dropped = 原始行数 - 不同金额数）。
        val keptRows = distinctAmounts.size
        return MergedMonth(
            periodKey = periodKey,
            amountCents = 0L,
            kind = ScanMonthKind.BILL,
            dueDay = dueDay,
            candidates = candidates,
            conflict = true,
            resolvedByUser = false,
            pages = pages,
            rawEntryCount = rawCount,
            duplicateRowsDropped = (rawCount - keptRows).coerceAtLeast(0)
        )
    }

    // ------------------------------------------------------------------ 展示/导入辅助

    /** 逐月明细列表（按年月升序），用于 UI 月份 sheet 与预览。 */
    fun monthRows(months: List<MergedMonth>): List<ScanRow> =
        months.filter { !it.conflict && it.kind == ScanMonthKind.BILL && it.amountCents > 0L }
            .sortedBy { it.periodKey }
            .map { ScanRow(it.periodKey, it.amountCents) }

    /** 校验手填/OCR 的年月键合法（供 UI 在构造选项时使用）。 */
    fun isValidPeriodKey(key: String): Boolean = runCatching { YearMonth.parse(key.trim()) }.isSuccess
}
