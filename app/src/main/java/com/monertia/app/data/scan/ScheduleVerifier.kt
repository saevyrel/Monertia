package com.monertia.app.data.scan

import com.monertia.core.model.TimeX
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.math.BigInteger

/**
 * 总额验算（纯函数）：解析总额 vs 月份合计 vs 现有欠款；缺页保留未拆余额；冲突不静默通过。
 *
 * 口径（与 credit-data 的 `importCreditSchedule` 对齐）：
 *  - 匹配已有产品时：`baseTotal = 现有欠款`（本次只解释已有欠款、不新增欠款；`unsplit = 现有欠款 - 月份合计`）；
 *  - 未匹配产品（将新建）时：`baseTotal = 截图全部待还 ?: 月份合计`（新建产品欠款 = baseTotal）；
 *  - `月份合计 > baseTotal` 一律转人工（数据层会抛错/冲突，不写库）；
 *  - 解析总额与现有欠款不一致时给出明确 WARN（高/低），不静默改账；
 *  - 退款/已退/负数只做提示，不冲减待还；消费明细不加欠款。
 */
object ScheduleVerifier {

    fun verify(
        merged: ScanMergeResult,
        existingDebtCents: Long? = null,
        overrideTotalCents: Long? = null,
        fromScreenshot: Boolean = false
    ): ScanVerification {
        val checks = mutableListOf<ScanCheck>()
        val conflicts = merged.conflicts
        val rows = merged.billMonths
            .filter { it.amountCents > 0L }
            .sortedBy { it.periodKey }
            .map { ScanRow(it.periodKey, it.amountCents) }
        val monthSum = merged.billMonths.sumExactOf { it.amountCents }
        val chosen = overrideTotalCents ?: merged.totalCandidates.singleOrNull()
        val totalConflict = merged.totalCandidates.size > 1 && overrideTotalCents == null
        val baseTotal: Long? = when {
            existingDebtCents != null -> existingDebtCents
            chosen != null -> chosen
            rows.isNotEmpty() -> monthSum
            else -> null
        }
        val monthSumOverTotal = baseTotal != null && monthSum > baseTotal
        val unsplit = if (baseTotal != null) (baseTotal - monthSum).coerceAtLeast(0L) else 0L
        val existingVsParsed = if (existingDebtCents != null && chosen != null) existingDebtCents - chosen else null
        val existingVsMonths = existingDebtCents?.let { it - monthSum }
        val newDebt = if (existingDebtCents == null) (baseTotal ?: 0L) else 0L

        // 1) 未解决冲突
        if (conflicts.isNotEmpty()) {
            val names = conflicts.take(4).joinToString("、") { monthLabel(it.periodKey) } +
                if (conflicts.size > 4) " 等" else ""
            checks.add(
                ScanCheck(
                    ScanCheckCode.CONFLICT_MONTHS, ScanCheckLevel.BLOCK,
                    "有 ${conflicts.size} 个月份金额冲突（$names），请选择采用哪个金额后再导入"
                )
            )
        }
        if (totalConflict) {
            val list = merged.totalCandidates.take(4).joinToString("、") { scanYuan(it) } +
                if (merged.totalCandidates.size > 4) " 等" else ""
            checks.add(
                ScanCheck(
                    ScanCheckCode.TOTAL_CONFLICT, ScanCheckLevel.BLOCK,
                    "识别到多个不同的全部待还金额（$list），请选择正确的一个"
                )
            )
        }

        // 2) 可导入月份
        if (rows.isEmpty()) {
            val onlyZero = chosen == 0L || (merged.billMonths.isEmpty() && merged.zeroMonths.isNotEmpty())
            if (onlyZero) {
                checks.add(ScanCheck(ScanCheckCode.NO_ROWS, ScanCheckLevel.WARN, "全部待还为 ¥0.00，没有需要导入的待还月份"))
            } else {
                checks.add(
                    ScanCheck(
                        ScanCheckCode.NO_ROWS, ScanCheckLevel.BLOCK,
                        "未识别到可导入的待还月份金额；请补充截图、手填月份或先解决月份冲突"
                    )
                )
            }
        }

        // 3) 月份合计 vs 应解释总额
        if (monthSumOverTotal && baseTotal != null) {
            val msg = when {
                existingDebtCents != null && monthSum > existingDebtCents ->
                    "月份合计 ${scanYuan(monthSum)} 高于现有欠款 ${scanYuan(existingDebtCents)}；" +
                        "本次只解释已有欠款、不新增欠款，请先核对/更新账户欠款或手填修正月份"
                chosen != null ->
                    "月份合计 ${scanYuan(monthSum)} 超过全部待还 ${scanYuan(chosen)}；请核对月份或手填修正"
                else ->
                    "月份合计 ${scanYuan(monthSum)} 超过可解释总额 ${scanYuan(baseTotal)}；请核对月份或手填修正"
            }
            checks.add(ScanCheck(ScanCheckCode.MONTHS_OVER_TOTAL, ScanCheckLevel.BLOCK, msg))
        }

        // 4) 汇总总额 / 未拆余额
        if (chosen != null && !totalConflict && rows.isNotEmpty()) {
            if (monthSum == chosen) {
                checks.add(
                    ScanCheck(
                        ScanCheckCode.TOTAL_MATCH, ScanCheckLevel.OK,
                        "全部待还 ${scanYuan(chosen)} 与月份合计一致"
                    )
                )
            } else if (monthSum < chosen && !monthSumOverTotal) {
                checks.add(
                    ScanCheck(
                        ScanCheckCode.TOTAL_UNSPLIT, ScanCheckLevel.WARN,
                        "全部待还 ${scanYuan(chosen)} 比月份合计多 ${scanYuan(chosen - monthSum)}，" +
                            "差额保留为未拆余额（不编造缺失月份）"
                    )
                )
            }
        }
        if (chosen == null && !totalConflict && rows.isNotEmpty() && existingDebtCents != null && monthSum <= existingDebtCents) {
            checks.add(
                ScanCheck(
                    ScanCheckCode.NO_TOTAL_USE_EXISTING, ScanCheckLevel.WARN,
                    "未识别到汇总全部待还；按现有欠款 ${scanYuan(existingDebtCents)} 作为应解释总额" +
                        if (existingDebtCents - monthSum > 0) "，未拆余额 ${scanYuan(existingDebtCents - monthSum)}" else ""
                )
            )
        }
        if (chosen == null && !totalConflict && rows.isNotEmpty() && existingDebtCents == null) {
            checks.add(
                ScanCheck(
                    ScanCheckCode.NO_TOTAL_USE_MONTHS, ScanCheckLevel.OK,
                    "未识别到汇总全部待还；按月份合计 ${scanYuan(monthSum)} 作为全部待还"
                )
            )
        }
        // 已有欠款高于应解释总额时，差额也保留为未拆余额；已有欠款恰好等于截图总额时上面已提示过，避免重复。
        if (existingDebtCents != null && unsplit > 0L && rows.isNotEmpty() && monthSum <= existingDebtCents &&
            (chosen == null || existingVsParsed != 0L)
        ) {
            checks.add(
                ScanCheck(
                    ScanCheckCode.TOTAL_UNSPLIT, ScanCheckLevel.WARN,
                    "应解释总额 ${scanYuan(baseTotal ?: existingDebtCents)} 比月份合计多 ${scanYuan(unsplit)}，" +
                        "差额保留为未拆余额（不编造缺失月份）"
                )
            )
        }

        // 5) 现有欠款 / 新建产品
        if (existingDebtCents == null) {
            if (baseTotal != null && rows.isNotEmpty()) {
                checks.add(
                    ScanCheck(
                        ScanCheckCode.NEW_PRODUCT, ScanCheckLevel.OK,
                        "未匹配已有产品；确认后将新建并新增欠款 ${scanYuan(baseTotal)}（不新增今日消费、不改现金）"
                    )
                )
            }
        } else {
            if (existingVsParsed != null) {
                when {
                    existingVsParsed == 0L -> checks.add(
                        ScanCheck(
                            ScanCheckCode.EXISTING_MATCH, ScanCheckLevel.OK,
                            "现有欠款 ${scanYuan(existingDebtCents)} 与截图全部待还一致"
                        )
                    )
                    existingVsParsed > 0L -> checks.add(
                        ScanCheck(
                            ScanCheckCode.EXISTING_HIGHER, ScanCheckLevel.WARN,
                            "现有欠款 ${scanYuan(existingDebtCents)} 高于截图全部待还 ${scanYuan(chosen ?: 0L)}" +
                                "（差 ${scanYuan(existingVsParsed)}）；以现有欠款为应解释总额，多出部分保留为未拆余额/待核对"
                        )
                    )
                    else -> checks.add(
                        ScanCheck(
                            ScanCheckCode.EXISTING_LOWER, ScanCheckLevel.WARN,
                            "现有欠款 ${scanYuan(existingDebtCents)} 低于截图全部待还 ${scanYuan(chosen ?: 0L)}" +
                                "（差 ${scanYuan(-existingVsParsed)}）；本次只解释已有欠款、不新增欠款，如截图无误请先更新账户欠款"
                        )
                    )
                }
            } else if (chosen == null && !totalConflict && rows.isNotEmpty() && monthSum <= existingDebtCents) {
                if (existingVsMonths == 0L) {
                    checks.add(
                        ScanCheck(
                            ScanCheckCode.EXISTING_MATCH, ScanCheckLevel.OK,
                            "月份合计与现有欠款 ${scanYuan(existingDebtCents)} 一致"
                        )
                    )
                } else {
                    checks.add(
                        ScanCheck(
                            ScanCheckCode.EXISTING_MATCH, ScanCheckLevel.OK,
                            "按现有欠款 ${scanYuan(existingDebtCents)} 解释月份明细；未覆盖部分保留为未拆余额/待核对"
                        )
                    )
                }
            }
        }

        // 6) 去重 / 同月累加
        val dedupedMonths = merged.months.count { it.rawEntryCount > 1 && it.duplicateRowsDropped > 0 }
        val accumulatedMonths = merged.months.count {
            !it.conflict && it.kind == ScanMonthKind.BILL && it.rawEntryCount > 1 && it.duplicateRowsDropped == 0
        }
        if (dedupedMonths > 0 || accumulatedMonths > 0) {
            val parts = buildList {
                if (dedupedMonths > 0) add("合并重复月份 $dedupedMonths 个（忽略重复行 ${merged.duplicateRowsDropped} 行）")
                if (accumulatedMonths > 0) add("同月多行累加 $accumulatedMonths 个")
            }
            checks.add(ScanCheck(ScanCheckCode.MONTHS_MERGED, ScanCheckLevel.OK, "已按年月合并：" + parts.joinToString("；")))
        }

        // 7) 退款/已退/负数：只提示，不冲减待还
        if (merged.refunds.isNotEmpty()) {
            val total = merged.refundPendingCents
            val parts = buildList {
                add("检测到 ${merged.refunds.size} 笔退款/已退记录")
                if (total > 0L) add("金额合计 ${scanYuan(total)}")
                if (merged.fullRefundCount > 0) add("含全额退款/取消 ${merged.fullRefundCount} 笔")
                if (merged.refundUnknownAmountCount > 0) add("其中 ${merged.refundUnknownAmountCount} 笔金额未识别")
                add("均未冲减待还，避免重复扣减")
            }
            checks.add(
                ScanCheck(
                    ScanCheckCode.REFUND_NOT_NETTED,
                    if (merged.refundUnknownAmountCount > 0) ScanCheckLevel.WARN else ScanCheckLevel.OK,
                    parts.joinToString("，")
                )
            )
        }
        if (merged.hasConsumptionDetailPage) {
            checks.add(
                ScanCheck(
                    ScanCheckCode.CONSUMPTION_NOT_ADDED, ScanCheckLevel.OK,
                    "消费明细仅用于核对，不加入当前欠款；不会新增消费或改动现金"
                )
            )
        }

        // 8) 无需还款月份
        if (merged.zeroMonths.isNotEmpty()) {
            val names = merged.zeroMonths.take(4).joinToString("、") { monthLabel(it.periodKey) } +
                if (merged.zeroMonths.size > 4) " 等" else ""
            checks.add(
                ScanCheck(
                    ScanCheckCode.ZERO_MONTHS, ScanCheckLevel.OK,
                    "识别到 ${merged.zeroMonths.size} 个无需还款月份（$names），不导入为零金额期次"
                )
            )
        }
        if (merged.notes.any { it.contains("缺少年份") }) {
            checks.add(
                ScanCheck(
                    ScanCheckCode.MISSING_YEAR_IGNORED, ScanCheckLevel.WARN,
                    "部分月份缺少年份且无法推断，已忽略；请手填或使用含年份的截图"
                )
            )
        }

        // 总账余额可以包含其他义务。先按本张账单总额核对，未读到时才用已有欠款。
        val target = chosen ?: existingDebtCents
        val missing = merged.months.map { java.time.YearMonth.parse(it.periodKey) }.distinct().sorted()
            .asSequence().zipWithNext().flatMap { (a, b) ->
                generateSequence(a.plusMonths(1)) { it.plusMonths(1) }.takeWhile { it < b }
            }.take(9).toList()
        val incomplete = when {
            totalConflict || conflicts.isNotEmpty() || rows.isEmpty() -> null
            target != null && monthSum != target -> {
                val difference = if (monthSum < target) "还差" else "超出"
                "月份合计 ${scanYuan(monthSum)}，$difference ${scanYuan(TimeX.distanceSaturated(target, monthSum))}。"
            }
            fromScreenshot && missing.isNotEmpty() -> "账单月份不连续，请核实缺少的月份是否无需还款。"
            fromScreenshot && target == null -> "未读到全部待还，无法核对排期。"
            else -> null
        }?.let { reason ->
            val gaps = if (missing.isEmpty()) "" else
                "未见 " + missing.take(8).joinToString("、") { monthLabel(it.toString()) } + (if (missing.size > 8) "等月份。" else "。")
            reason + gaps + "请补选含总额和月份的截图，或手填核对。当前草稿未入账。"
        }
        if (incomplete != null) {
            checks.add(ScanCheck(ScanCheckCode.INCOMPLETE_SCHEDULE, ScanCheckLevel.BLOCK, incomplete))
        }
        val canConfirm = rows.isNotEmpty() && checks.none { it.level == ScanCheckLevel.BLOCK }
        val level = when {
            checks.any { it.level == ScanCheckLevel.BLOCK } -> ScanCheckLevel.BLOCK
            checks.any { it.level == ScanCheckLevel.WARN } -> ScanCheckLevel.WARN
            else -> ScanCheckLevel.OK
        }

        return ScanVerification(
            chosenTotalCents = chosen,
            totalCandidates = merged.totalCandidates,
            totalConflict = totalConflict,
            monthSumCents = monthSum,
            nonzeroMonthCount = rows.size,
            zeroMonthCount = merged.zeroMonths.size,
            conflictCount = conflicts.size,
            existingDebtCents = existingDebtCents,
            existingVsParsedDiffCents = existingVsParsed,
            existingVsMonthsGapCents = existingVsMonths,
            unsplitCents = unsplit,
            baseTotalCents = baseTotal,
            newDebtCents = newDebt,
            monthSumOverTotal = monthSumOverTotal,
            incompleteReason = incomplete,
            canConfirm = canConfirm,
            level = level,
            checks = checks,
            rows = rows
        )
    }
}

/** 金额展示（分 → ¥x,xxx.xx）；负数用 U+2212。仅用于脱敏诊断/验算文案。 */
internal fun scanYuan(cents: Long): String {
    val abs = BigInteger.valueOf(cents).abs()
    val whole = abs.divide(BigInteger.valueOf(100L))
    val frac = abs.remainder(BigInteger.valueOf(100L)).toString().padStart(2, '0')
    val grouped = whole.toString().reversed().chunked(3).joinToString(",").reversed()
    val sign = if (cents < 0) "−" else ""
    return "$sign¥$grouped.$frac"
}

/** 2026-12 → 2023年12月。 */
internal fun monthLabel(periodKey: String): String {
    val parts = periodKey.split("-")
    val y = parts.getOrNull(0)?.toIntOrNull()
    val m = parts.getOrNull(1)?.toIntOrNull()
    return if (y != null && m != null) "${y}年${m}月" else periodKey
}
