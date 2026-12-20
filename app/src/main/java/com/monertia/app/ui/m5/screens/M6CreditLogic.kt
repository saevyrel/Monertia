package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import com.monertia.app.data.CreditCorrectionAction
import com.monertia.app.data.CreditCorrectionPreview
import com.monertia.app.data.CreditCorrectionRef
import com.monertia.app.data.PendingView
import com.monertia.app.data.originalPeriodsOf
import com.monertia.app.data.remainingPeriodsOf
import com.monertia.app.ui.m5.M5Format
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.credit.MonthlyScheduleItem
import com.monertia.core.model.CreditBillStatus
import com.monertia.core.model.CreditEngineResult
import com.monertia.core.model.CreditPlanState
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.CreditRepaymentAllocation
import com.monertia.core.model.InstallmentPeriodStatus
import com.monertia.core.notification.PendingStatus
import java.time.LocalDate
import java.time.YearMonth

/**
 * M6 信用/月付/分期界面的展示映射与校验纯函数。
 *
 * 原则：
 * - 只做「展示映射 / 输入校验 / 拆分预览」，不重算账务真相（欠款、余额、预算以仓库与引擎为准）；
 * - 所有金额为分；日期以 epochDay 传入；不做隐藏的全局状态或 Android 依赖，便于 JVM 单测；
 * - 文案与 design/m6 的 credit/month/jd/fix/pay 对齐，不使用原型「演示/样例」文案。
 */

// ================================================================== 日期与金额文案

fun m6MonthDayText(epochDay: Long): String {
    val d = LocalDate.ofEpochDay(epochDay)
    return "${d.monthValue} 月 ${d.dayOfMonth} 日"
}

fun m6FullDateText(epochDay: Long): String {
    val d = LocalDate.ofEpochDay(epochDay)
    return "${d.year} 年 ${d.monthValue} 月 ${d.dayOfMonth} 日"
}

fun m6MonthText(epochDay: Long): String = "${LocalDate.ofEpochDay(epochDay).monthValue} 月"

fun m6YearMonthText(year: Int, month: Int): String = "$year 年 $month 月"

// ================================================================== 产品徽标 / 名称 / 类型

/** 产品徽标（文字 + 语义色键；UI 层把语义色键映射到主题色，不在纯逻辑里引用 Compose 颜色）。 */
data class M6CreditBadge(val text: String, val tone: String) {
    companion object {
        const val TONE_BLUE = "BLUE"
        const val TONE_RED = "RED"
        const val TONE_YELLOW = "YELLOW"
        const val TONE_PURPLE = "PURPLE"
        const val TONE_GREEN = "GREEN"
        const val TONE_NEUTRAL = "NEUTRAL"
    }
}

fun m6CreditBadge(productType: CreditProductType, name: String): M6CreditBadge = when (productType) {
    CreditProductType.HUABEI -> M6CreditBadge("花", M6CreditBadge.TONE_BLUE)
    CreditProductType.BAITIAO -> M6CreditBadge("JD", M6CreditBadge.TONE_RED)
    CreditProductType.MEITUAN -> M6CreditBadge("月", M6CreditBadge.TONE_YELLOW)
    CreditProductType.CUSTOM, CreditProductType.LEGACY ->
        M6CreditBadge(name.trim().take(1).ifBlank { "信" }, M6CreditBadge.TONE_NEUTRAL)
}

fun m6CreditBadge(product: CreditProductState): M6CreditBadge =
    m6CreditBadge(product.profile?.productType ?: CreditProductType.CUSTOM, product.name)

/** 账户编辑里的类型名称。 */
fun m6CreditTypeLabel(productType: CreditProductType): String = when (productType) {
    CreditProductType.HUABEI -> "花呗"
    CreditProductType.BAITIAO -> "京东白条"
    CreditProductType.MEITUAN -> "美团月付"
    CreditProductType.CUSTOM -> "自定义"
    CreditProductType.LEGACY -> "旧版信用"
}

/** 月付页标题：花呗月付 / 美团月付 / 其他产品名（必要时补「月付」）。 */
fun m6MonthlyTitle(product: CreditProductState): String {
    val type = product.profile?.productType ?: CreditProductType.CUSTOM
    return when (type) {
        CreditProductType.HUABEI -> "花呗月付"
        CreditProductType.MEITUAN -> "美团月付"
        else -> if (product.name.contains("月付")) product.name else "${product.name}月付"
    }
}

/** 欠款变化文案中的产品简称（fix.png：白条减少 ¥X）。 */
fun m6ProductShortName(product: CreditProductState): String = when (product.profile?.productType) {
    CreditProductType.HUABEI -> "花呗"
    CreditProductType.BAITIAO -> "白条"
    CreditProductType.MEITUAN -> "美团月付"
    else -> "欠款"
}

/** 欠款变化文案：欠款不变 / 白条减少 ¥X / 欠款增加 ¥X。 */
fun m6DebtDeltaText(product: CreditProductState, deltaCents: Long): String = when {
    deltaCents == 0L -> "欠款不变"
    deltaCents < 0L -> "${m6ProductShortName(product)}减少 ${M5Format.yuan(-deltaCents)}"
    else -> "${m6ProductShortName(product)}增加 ${M5Format.yuan(deltaCents)}"
}

// ================================================================== 计划 / 期数

/** 正在还的分期：未作废且有剩余待还。 */
fun m6ActivePlans(product: CreditProductState): List<CreditPlanState> =
    product.plans.filter { !it.voided && it.outstandingCents > 0L }

/** 纠错页候选：全部未作废的计划（含已结清/有还款的计划，由各项拒绝原因决定能否处理）。 */
fun m6LivePlans(product: CreditProductState): List<CreditPlanState> =
    product.plans.filter { !it.voided }.sortedWith(compareBy({ it.plan.startEpochDay }, { it.plan.id }))

/**
 * 分期进度（剩余 X / Y 期）：
 * - 原始总期数 Y 取计划备注里的 total（补录时记录），否则取计划自身 totalPeriods；
 * - 剩余期数 X 优先取备注里的 remain，但不超过当前仍未结清的期次数（还款/并入账单后自动减少）；
 * - 金额取引擎给出的 plan.outstandingCents（未还部分）。
 */
data class M6PlanProgress(
    val originalPeriods: Int,
    val remainingPeriods: Int,
    val remainingCents: Long,
    val overduePeriods: Int,
    val paidPeriods: Int
) {
    val label: String get() = if (originalPeriods > 0) "剩余 $remainingPeriods / $originalPeriods 期" else "剩余 $remainingPeriods 期"
}

fun m6PlanProgress(plan: CreditPlanState): M6PlanProgress {
    val livePeriods = plan.periods.filter { it.period.status != InstallmentPeriodStatus.VOIDED }
    val noteOriginal = originalPeriodsOf(plan.plan.note, 0)
    val noteRemain = remainingPeriodsOf(plan.plan.note, 0)
    val original = if (noteOriginal > 0) {
        noteOriginal
    } else {
        maxOf(plan.plan.totalPeriods, livePeriods.size + plan.historicalPeriods.coerceAtLeast(0))
    }
    val pendingCount = livePeriods.count { it.outstandingCents > 0L || it.includedInBill }
    val remaining = when {
        pendingCount <= 0 -> 0
        noteRemain > 0 -> minOf(noteRemain, pendingCount)
        else -> pendingCount
    }.coerceAtMost(original.coerceAtLeast(1))
    // 历史未知期次（needsReview）不推定逾期；只统计明确逾期且未还的期次。
    val overdue = livePeriods.count { it.overdue && !it.needsReview && it.outstandingCents > 0L && !it.includedInBill }
    val paid = livePeriods.count { !it.includedInBill && it.outstandingCents <= 0L && it.paidCents > 0L }
    return M6PlanProgress(
        originalPeriods = original,
        remainingPeriods = remaining,
        remainingCents = plan.outstandingCents,
        overduePeriods = overdue,
        paidPeriods = paid
    )
}

/** 计划备注展示：隐藏内部标记（M6_BACKFILL / M6_SCHEDULE_HASH / M6_OPENING_DUE），输出可读说明。 */
fun m6FriendlyPlanNote(note: String): String? {
    val t = note.trim()
    if (t.isEmpty()) return null
    if (t.contains("M6_BACKFILL")) {
        val total = originalPeriodsOf(t, 0)
        val remain = remainingPeriodsOf(t, 0)
        val parts = buildList {
            if (total > 0) add("原始总期数 $total 期")
            if (remain > 0) add("剩余 $remain 期")
            add("只拆分明细，不新增消费、不补造历史还款")
        }
        return "补录计划：" + parts.joinToString("；") + "。"
    }
    if (t.contains("M6_SCHEDULE_HASH")) return "账单月度排期导入：按年月合并；只拆分明细，不新增消费。"
    if (t.startsWith("M6_OPENING_DUE")) return "之前已欠余额中本期应还。"
    return t
}

// ================================================================== 月付规则

/** 普通月付规则（来自产品资料）。 */
fun m6MonthlyRule(product: CreditProductState): CreditRepaymentRule =
    CreditRepaymentRule.fromKey(product.profile?.repaymentRule)

/** 下一次还款日（epochDay）：自然月 = 次月还款日；账单周期 = 按账单日判断结账月后次月还款日；UNSET = null。 */
fun m6NextRepaymentDay(
    rule: CreditRepaymentRule,
    statementDay: Int?,
    repaymentDay: Int?,
    todayEpochDay: Long
): Long? {
    if (rule == CreditRepaymentRule.UNSET) return null
    val rp = repaymentDay?.takeIf { it in 1..31 } ?: return null
    val today = LocalDate.ofEpochDay(todayEpochDay)
    val dueMonth: YearMonth = when (rule) {
        CreditRepaymentRule.NATURAL_MONTH -> YearMonth.of(today.year, today.monthValue).plusMonths(1)
        CreditRepaymentRule.STATEMENT_CYCLE -> {
            val cut = statementDay?.takeIf { it in 1..31 } ?: return null
            val cutDate = MonthlyCreditSchedule.clampDay(today.year, today.monthValue, cut)
            val statementMonth =
                if (!today.isAfter(cutDate)) YearMonth.of(today.year, today.monthValue)
                else YearMonth.of(today.year, today.monthValue).plusMonths(1)
            statementMonth.plusMonths(1)
        }
        CreditRepaymentRule.UNSET -> return null
    }
    return MonthlyCreditSchedule.clampDay(dueMonth.year, dueMonth.monthValue, rp).toEpochDay()
}

/** 预计还款日文案：日期待定 / 1 月 10 日；可选“预计”前缀由页面决定。 */
fun m6ExpectedDueText(epochDay: Long?): String = if (epochDay == null) "日期待定" else m6MonthDayText(epochDay)

/** 保存月付设置后的提示（与 month 原型一致：已更新花呗，未新增消费）。 */
fun m6MonthlySaveMessage(productName: String): String = "已更新${productName.trim()}，未新增消费"

/** 规则示例说明：直接复用核心纯函数，保证与数据层预测同一口径。 */
fun m6RuleExample(
    rule: CreditRepaymentRule,
    statementDay: Int?,
    repaymentDay: Int?,
    todayEpochDay: Long
): String = MonthlyCreditSchedule.describeRule(rule, statementDay, repaymentDay, todayEpochDay)

/**
 * 「本期剩余应还」初始值（分；null = 留空）：
 * - 已有本期应还（期初指定账单或本期账单）→ 回填该金额；
 * - 否则，仅当欠款是“纯期初余额”（没有未出账消费、没有有效分期、没有账单）时，默认按全部欠款作为本期应还；
 * - 有其他构成（未出账/分期/账单）时留空，避免把不同义务混为一笔。
 */
fun m6InitialCurrentDueCents(
    currentDueCents: Long,
    debtCents: Long,
    unbilledCents: Long,
    activePlanCount: Int,
    activeBillCount: Int
): Long? = when {
    currentDueCents > 0L -> currentDueCents
    debtCents > 0L && unbilledCents == 0L && activePlanCount == 0 && activeBillCount == 0 -> debtCents
    else -> null
}

/** 月付设置校验结果：通过时 error=null，并给出要传给仓库的规范化值。 */
data class M6MonthlyValidation(
    val error: String? = null,
    val rule: CreditRepaymentRule = CreditRepaymentRule.UNSET,
    val statementDay: Int? = null,
    val repaymentDay: Int? = null,
    val currentDueCents: Long? = null,
    val currentDueEpochDay: Long? = null
)

/**
 * 校验月付设置表单（纯函数）：
 * - 还款方式非 UNSET 时还款日必填 1–31；账单周期时账单日必填 1–31；
 * - UNSET 时不要求日期，但不允许同时填写本期应还（没有到期日，避免生成无日期账单）；
 * - 本期应还留空/0 = 不单独指定；大于 0 时需有确定到期日且不能超过当前欠款。
 */
fun m6ValidateMonthlyInputs(
    rule: CreditRepaymentRule,
    statementDayText: String,
    repaymentDayText: String,
    currentDueText: String,
    expectedDueEpochDay: Long?,
    debtCents: Long,
    todayEpochDay: Long,
    maxDueCents: Long = debtCents
): M6MonthlyValidation {
    val statementDay = if (rule == CreditRepaymentRule.STATEMENT_CYCLE) {
        val t = statementDayText.trim()
        val v = t.toIntOrNull()
        if (t.isEmpty() || v == null || v !in 1..31) {
            return M6MonthlyValidation(error = "账单日需为 1–31 日的整数", rule = rule)
        }
        v
    } else null
    val repaymentDay = if (rule != CreditRepaymentRule.UNSET) {
        val t = repaymentDayText.trim()
        val v = t.toIntOrNull()
        if (t.isEmpty() || v == null || v !in 1..31) {
            return M6MonthlyValidation(error = "还款日需为 1–31 日的整数", rule = rule, statementDay = statementDay)
        }
        v
    } else null
    val dueRaw = currentDueText.trim()
    val dueCents: Long? = if (dueRaw.isEmpty()) null else {
        val parsed = M5Format.parseYuan(dueRaw)
            ?: return M6MonthlyValidation(error = "请输入正确的本期应还金额（元）", rule = rule, statementDay = statementDay, repaymentDay = repaymentDay)
        parsed.takeIf { it > 0L }
    }
    if (dueCents != null && dueCents > debtCents) {
        return M6MonthlyValidation(
            error = "本期应还 ${M5Format.yuan(dueCents)} 不能超过当前欠款 ${M5Format.yuan(debtCents)}",
            rule = rule, statementDay = statementDay, repaymentDay = repaymentDay
        )
    }
    if (dueCents != null && dueCents > maxDueCents) {
        return M6MonthlyValidation(
            error = "本期应还 ${M5Format.yuan(dueCents)} 不能超过可指定上限 ${M5Format.yuan(maxDueCents)}（当前欠款扣除已录入账单/分期/未出账后的余额）",
            rule = rule, statementDay = statementDay, repaymentDay = repaymentDay
        )
    }
    if (dueCents != null) {
        // 稍后设置（UNSET）：日期未知。只有“已有期初应还账单、保留其原到期日”时才允许带金额；
        // 否则先清空本期应还，避免生成无到期日的应还。
        val dueDay = if (rule == CreditRepaymentRule.UNSET) {
            expectedDueEpochDay ?: return M6MonthlyValidation(
                error = "选择「稍后设置」时，请先清空本期剩余应还；日期可稍后再填。",
                rule = rule, statementDay = statementDay, repaymentDay = repaymentDay
            )
        } else {
            expectedDueEpochDay ?: m6NextRepaymentDay(rule, statementDay, repaymentDay, todayEpochDay)
        }
        if (dueDay == null) {
            return M6MonthlyValidation(
                error = "无法确定本期到期日，请先检查还款日设置。",
                rule = rule, statementDay = statementDay, repaymentDay = repaymentDay
            )
        }
        return M6MonthlyValidation(
            error = null, rule = rule, statementDay = statementDay, repaymentDay = repaymentDay,
            currentDueCents = dueCents, currentDueEpochDay = dueDay
        )
    }
    return M6MonthlyValidation(
        error = null, rule = rule, statementDay = statementDay, repaymentDay = repaymentDay,
        currentDueCents = null, currentDueEpochDay = null
    )
}

// ================================================================== 账单聚合

/** 一条待还明细（账单/期次/未出账预测）。 */
data class M6BillLine(
    val dueEpochDay: Long,
    val label: String,
    val amountCents: Long,
    val kind: String,
    val overdue: Boolean,
    val pastDue: Boolean,
    val periodId: Long? = null,
    val billId: Long? = null
) {
    companion object {
        const val KIND_BILL = "bill"
        const val KIND_PERIOD = "period"
        const val KIND_PREDICTED = "predicted"
    }
}

/** 按年月聚合后的一个月账单。 */
data class M6MonthBill(
    val year: Int,
    val month: Int,
    val totalCents: Long,
    val lines: List<M6BillLine>
) {
    val overdueAny: Boolean get() = lines.any { it.overdue }
    val pastAny: Boolean get() = lines.any { it.pastDue && !it.overdue }
}

/** 未来账单聚合结果；[differenceCents] = 待还合计 − 账单合计（>0 未拆分；<0 超出待还待核）。 */
data class M6BillSummary(
    val months: List<M6MonthBill>,
    val totalCents: Long,
    val debtCents: Long,
    val differenceCents: Long
)

/**
 * 未来账单聚合（按到期年月分组）：
 * - 已出账账单未还（bill.outstandingCents）；
 * - 未并入账单的分期期次未还（period.outstandingCents；已并入账单的期次由账单代表，避免重复）；
 * - 未出账消费的预计账单（predicted，按规则归月）；
 * - 12 月等零金额月份不出现；同月多条明细合并为当月合计。
 */
fun m6FutureBillSummary(
    product: CreditProductState,
    predicted: List<MonthlyScheduleItem>,
    todayEpochDay: Long
): M6BillSummary {
    val lines = buildList {
        product.bills.filter { it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0L }.forEach { b ->
            val isOpening = b.bill.note.startsWith("M6_OPENING_DUE")
            add(
                M6BillLine(
                    dueEpochDay = b.bill.dueDate,
                    label = if (isOpening) "本期应还" else "已出账账单",
                    amountCents = b.outstandingCents,
                    kind = M6BillLine.KIND_BILL, billId = b.bill.id,
                    overdue = b.overdue,
                    pastDue = b.bill.dueDate < todayEpochDay
                )
            )
        }
        product.periods.filter {
            it.period.status != InstallmentPeriodStatus.VOIDED && !it.includedInBill && it.outstandingCents > 0L
        }.forEach { p ->
            val title = p.planTitle.trim().ifBlank { "分期" }
            add(
                M6BillLine(
                    dueEpochDay = p.period.dueDate,
                    label = "$title · 第 ${product.planNumber(p)} 期",
                    amountCents = p.outstandingCents,
                    kind = M6BillLine.KIND_PERIOD, periodId = p.period.id,
                    overdue = p.overdue && !p.needsReview,
                    pastDue = p.period.dueDate < todayEpochDay || p.needsReview
                )
            )
        }
        predicted.filter { it.amountCents > 0L }.forEach { item ->
            add(
                M6BillLine(
                    dueEpochDay = item.dueEpochDay,
                    label = "未出账消费（预计）",
                    amountCents = item.amountCents,
                    kind = M6BillLine.KIND_PREDICTED,
                    overdue = false,
                    pastDue = item.dueEpochDay < todayEpochDay
                )
            )
        }
    }.sortedWith(compareBy({ it.dueEpochDay }, { it.kind }, { it.label }))
    val months = lines.groupBy {
        val d = LocalDate.ofEpochDay(it.dueEpochDay)
        YearMonth.of(d.year, d.monthValue)
    }.toSortedMap().map { (ym, group) ->
        M6MonthBill(year = ym.year, month = ym.monthValue, totalCents = group.sumExactOf { it.amountCents }, lines = group)
    }
    val total = months.sumExactOf { it.totalCents }
    return M6BillSummary(
        months = months,
        totalCents = total,
        debtCents = product.debtCents,
        differenceCents = product.debtCents - total
    )
}

/** 未来账单卡片里的一行（连续同额月份压缩为区间，对应 jd.png 的「2027 年 2–6 月 ¥260.00 × 5」）。 */
data class M6BillRangeRow(
    val label: String,
    val amountText: String,
    val count: Int,
    val totalCents: Long,
    val overdueAny: Boolean,
    /** 该区间是否含历史未知（待核）月份；仅用于展示（历史未知不推定逾期）。 */
    val pastAny: Boolean = false,
    val months: List<M6MonthBill>
)

private fun m6IsNextMonth(prev: M6MonthBill, next: M6MonthBill): Boolean =
    YearMonth.of(prev.year, prev.month).plusMonths(1) == YearMonth.of(next.year, next.month)

/** 压缩连续月份：金额相同且月份连续的合并为区间；跨年写「YYYY 年 M 月至 YYYY 年 N 月」。 */
fun m6BillPreviewRows(months: List<M6MonthBill>): List<M6BillRangeRow> {
    if (months.isEmpty()) return emptyList()
    val out = mutableListOf<M6BillRangeRow>()
    var i = 0
    while (i < months.size) {
        var j = i
        while (j + 1 < months.size &&
            months[j + 1].totalCents == months[i].totalCents &&
            months[j + 1].overdueAny == months[i].overdueAny &&
            months[j + 1].pastAny == months[i].pastAny &&
            m6IsNextMonth(months[j], months[j + 1])
        ) j++
        val group = months.subList(i, j + 1)
        val first = group.first()
        val last = group.last()
        val base = when {
            group.size == 1 -> m6YearMonthText(first.year, first.month)
            first.year == last.year -> "${first.year} 年 ${first.month}–${last.month} 月"
            else -> "${first.year} 年 ${first.month} 月至 ${last.year} 年 ${last.month} 月"
        }
        val suffix = when {
            first.overdueAny -> "（含逾期）"
            first.pastAny -> "（历史待核）"
            else -> ""
        }
        out += M6BillRangeRow(
            label = base + suffix,
            amountText = if (group.size == 1) M5Format.yuan(first.totalCents) else "${M5Format.yuan(first.totalCents)} × ${group.size}",
            count = group.size,
            totalCents = first.totalCents * group.size,
            overdueAny = first.overdueAny,
            pastAny = first.pastAny,
            months = group
        )
        i = j + 1
    }
    return out
}

/** 合计校验说明：未来账单合计 vs 待还合计。 */
fun m6BillCheckNote(summary: M6BillSummary): String {
    val total = M5Format.yuan(summary.totalCents)
    val debt = M5Format.yuan(summary.debtCents)
    return when {
        summary.months.isEmpty() && summary.debtCents > 0L ->
            "还没有可对应的未来账单：待还 $debt 尚未拆分，可补录正在还的分期或核对账单截图。"
        summary.months.isEmpty() -> "当前没有未来账单待还。"
        summary.differenceCents == 0L -> "未来账单合计 $total，与待还合计一致。"
        summary.differenceCents > 0L ->
            "未来账单合计 $total；待还 $debt 中还有 ${M5Format.yuan(summary.differenceCents)} 未拆分，可补录正在还的分期。"
        else ->
            "未来账单合计 $total，比待还 $debt 多 ${M5Format.yuan(-summary.differenceCents)}：请核对是否重复或已还款。"
    }
}

/** 聚合明细的逐条说明：是否过期/历史待核。 */
fun m6BillLineStatus(line: M6BillLine): String? = when {
    line.overdue -> "已过期"
    line.pastDue -> "历史待核"
    else -> null
}

// ================================================================== 下次还款 / 本月待还 / 芯片

/** 下次还款日与金额（同一天的多笔合并；历史未知（已过期但未标逾期）不当作“下次”）。 */
data class M6NextDue(
    val dueEpochDay: Long,
    val amountCents: Long,
    val overdue: Boolean,
    val kind: String
) {
    val label: String get() = "下次 · ${m6FullDateText(dueEpochDay)}"
    val amountText: String get() = M5Format.yuan(amountCents)
}

/**
 * 下次还款：已出账账单 + 未并入账单的分期期次 + 未出账预测；
 * 只把「已逾期」或「到期日 >= 今天」的项视为下次还款；同一到期日的多笔合并金额。
 */
fun m6NextDue(
    product: CreditProductState,
    predicted: List<MonthlyScheduleItem>,
    todayEpochDay: Long
): M6NextDue? {
    data class Candidate(val day: Long, val amountCents: Long, val overdue: Boolean, val kind: String)
    val candidates = buildList {
        product.bills.filter { it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0L }.forEach { b ->
            if (b.overdue || b.bill.dueDate >= todayEpochDay) {
                add(Candidate(b.bill.dueDate, b.outstandingCents, b.overdue, "账单"))
            }
        }
        product.periods.filter {
            it.period.status != InstallmentPeriodStatus.VOIDED && !it.includedInBill && it.outstandingCents > 0L
        }.forEach { p ->
            // 历史未知期次（needsReview）不当作“下次还款”，也不推定逾期。
            if (!p.needsReview && (p.overdue || p.period.dueDate >= todayEpochDay)) {
                add(Candidate(p.period.dueDate, p.outstandingCents, p.overdue, "分期"))
            }
        }
        predicted.filter { it.amountCents > 0L && it.dueEpochDay >= todayEpochDay }.forEach { item ->
            add(Candidate(item.dueEpochDay, item.amountCents, false, "预计"))
        }
    }
    if (candidates.isEmpty()) return null
    val earliest = candidates.minOf { it.day }
    val same = candidates.filter { it.day == earliest }
    val kind = when {
        same.any { it.kind == "账单" } -> "账单"
        same.any { it.kind == "分期" } -> "分期"
        else -> "预计"
    }
    return M6NextDue(
        dueEpochDay = earliest,
        amountCents = same.sumExactOf { it.amountCents },
        overdue = same.any { it.overdue },
        kind = kind
    )
}

/** 本月（自然月）已知待还：已出账账单 + 未并入账单的分期期次，到期日落在当前自然月。 */
fun m6KnownDueThisMonthCents(product: CreditProductState, todayEpochDay: Long): Long {
    val ym = YearMonth.from(LocalDate.ofEpochDay(todayEpochDay))
    val bills = product.bills.filter {
        it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0L &&
            YearMonth.from(LocalDate.ofEpochDay(it.bill.dueDate)) == ym
    }.sumExactOf { it.outstandingCents }
    val periods = product.periods.filter {
        it.period.status != InstallmentPeriodStatus.VOIDED && !it.includedInBill && it.outstandingCents > 0L &&
            !it.needsReview && YearMonth.from(LocalDate.ofEpochDay(it.period.dueDate)) == ym
    }.sumExactOf { it.outstandingCents }
    return bills + periods
}

/** 在还分期页顶部芯片：本月待还 / X 月无需还款 / 有逾期 / 已结清。 */
data class M6InstallmentChip(val text: String, val tone: String) {
    companion object {
        const val TONE_NEUTRAL = "NEUTRAL"
        const val TONE_ACTIVE = "ACTIVE"
        const val TONE_DANGER = "DANGER"
    }
}

fun m6InstallmentChip(product: CreditProductState, todayEpochDay: Long): M6InstallmentChip {
    val month = LocalDate.ofEpochDay(todayEpochDay).monthValue
    val dueThisMonth = m6KnownDueThisMonthCents(product, todayEpochDay)
    return when {
        product.debtCents <= 0L -> M6InstallmentChip("已结清", M6InstallmentChip.TONE_NEUTRAL)
        product.overdueCents > 0L -> M6InstallmentChip("有逾期", M6InstallmentChip.TONE_DANGER)
        dueThisMonth > 0L -> M6InstallmentChip("$month 月待还", M6InstallmentChip.TONE_ACTIVE)
        else -> M6InstallmentChip("$month 月无需还款", M6InstallmentChip.TONE_NEUTRAL)
    }
}

// ================================================================== 信用管理页列表行

enum class M6CreditTarget { MONTHLY, INSTALLMENTS, PRODUCT, INBOX }

data class M6CreditRow(
    val productId: Long,
    val name: String,
    val subtitle: String,
    val amountText: String,
    val amountCents: Long,
    val target: M6CreditTarget,
    val badge: M6CreditBadge,
    val pendingCount: Int,
    val hasPending: Boolean
)

/** 待确认记录是否属于该信用产品：按建议账户或标题/正文中的产品名匹配（不做模糊猜测）。 */
fun m6PendingMatchesProduct(
    productId: Long,
    productName: String,
    suggestedAccountId: Long?,
    title: String,
    text: String,
    active: Boolean
): Boolean {
    if (!active) return false
    if (suggestedAccountId == productId) return true
    val name = productName.trim()
    if (name.isEmpty()) return false
    return title.contains(name) || text.contains(name)
}

/** 某信用产品下仍在等待确认的通知/短信笔数（已确认/已忽略/已过期不算）。 */
fun m6PendingCountForProduct(product: CreditProductState, pending: List<PendingView>): Int =
    pending.count { p ->
        val active = p.status != PendingStatus.CONFIRMED && p.status != PendingStatus.DISMISSED && p.status != PendingStatus.EXPIRED
        m6PendingMatchesProduct(product.accountId, product.name, p.suggestedAccountId, p.title, p.text, active)
    }

/** 产品行点击目标：按类型进入月付/分期/原产品详情/收件箱。 */
fun m6CreditTarget(product: CreditProductState, pendingCount: Int): M6CreditTarget {
    if (pendingCount > 0) return M6CreditTarget.INBOX
    val type = product.profile?.productType ?: CreditProductType.CUSTOM
    val activePlans = m6ActivePlans(product).size
    return when (type) {
        CreditProductType.BAITIAO -> M6CreditTarget.INSTALLMENTS
        CreditProductType.HUABEI, CreditProductType.MEITUAN -> M6CreditTarget.MONTHLY
        CreditProductType.CUSTOM -> if (activePlans > 0) M6CreditTarget.INSTALLMENTS else M6CreditTarget.MONTHLY
        CreditProductType.LEGACY -> M6CreditTarget.PRODUCT
    }
}

/**
 * 信用管理产品行：
 * - 有欠款的按产品类型生成副标题：白条 =「N 笔分期 · 1 月 22 日还 ¥260.05」，花呗/月付 =「次月 10 日还」，未设置 =「日期待定」；
 * - 有待确认消费时显示「有一笔消费待确认」并去收件箱；
 * - 金额：欠款；无欠款但有消费待确认显示「去查看」；否则 ¥0.00。
 */
fun m6CreditRow(product: CreditProductState, pendingCount: Int, todayEpochDay: Long): M6CreditRow {
    val badge = m6CreditBadge(product)
    val activePlans = m6ActivePlans(product)
    val target = m6CreditTarget(product, pendingCount)
    val next = m6NextDue(product, emptyList(), todayEpochDay)
    val rule = m6MonthlyRule(product)
    val repaymentDay = product.profile?.repaymentDay
    val statementDay = product.profile?.statementDay
    val subtitle = when {
        pendingCount > 0 -> if (pendingCount == 1) "有一笔消费待确认" else "有 $pendingCount 笔消费待确认"
        activePlans.isNotEmpty() -> {
            val countText = "${activePlans.size} 笔分期"
            when {
                product.overdueCents > 0L -> "$countText · 含逾期 ${M5Format.yuan(product.overdueCents)}"
                next != null -> "$countText · ${m6MonthDayText(next.dueEpochDay)}还 ${M5Format.yuan(next.amountCents)}"
                else -> "$countText · 日期待定"
            }
        }
        rule == CreditRepaymentRule.UNSET || repaymentDay == null -> "日期待定"
        rule == CreditRepaymentRule.STATEMENT_CYCLE -> {
            val cut = statementDay?.takeIf { it in 1..31 }
            if (cut != null) "每月 $cut 日结账 · 次月 $repaymentDay 日还" else "次月 $repaymentDay 日还"
        }
        else -> "次月 $repaymentDay 日还"
    }
    val amountText = when {
        product.debtCents > 0L -> M5Format.yuan(product.debtCents)
        pendingCount > 0 && activePlans.isEmpty() -> "去查看"
        else -> M5Format.yuan(0L)
    }
    return M6CreditRow(
        productId = product.accountId,
        name = product.name,
        subtitle = subtitle,
        amountText = amountText,
        amountCents = product.debtCents,
        target = target,
        badge = badge,
        pendingCount = pendingCount,
        hasPending = pendingCount > 0
    )
}

// ================================================================== 信用管理汇总

data class M6CreditSummary(
    val totalDebtCents: Long,
    val knownDueThisMonthCents: Long,
    val overdueCents: Long,
    val unbilledCents: Long,
    val unallocatedCents: Long,
    val productCount: Int
)

fun m6CreditSummary(credit: CreditEngineResult?, todayEpochDay: Long): M6CreditSummary {
    val products = credit?.products.orEmpty()
    return M6CreditSummary(
        totalDebtCents = credit?.totals?.debtCents ?: products.sumExactOf { it.debtCents },
        knownDueThisMonthCents = products.sumExactOf { m6KnownDueThisMonthCents(it, todayEpochDay) },
        overdueCents = credit?.totals?.overdueCents ?: products.sumExactOf { it.overdueCents },
        unbilledCents = credit?.totals?.unbilledCents ?: products.sumExactOf { it.unbilledCents },
        unallocatedCents = credit?.totals?.unallocatedCents ?: products.sumExactOf { it.unallocatedCents },
        productCount = products.size
    )
}

// ================================================================== 补录 / 纠错校验与预览

/** 当前未解释欠款。可替代的月度排期与期初应还由仓库在事务内另行核算。 */
fun m6AvailableToSplitCents(product: CreditProductState): Long =
    (product.debtCents - product.obligationCents - product.unbilledCents).coerceAtLeast(0L)

/** 补录/排期修正表单校验结果。 */
data class M6BackfillValidation(
    val error: String? = null,
    val title: String = "",
    val totalPeriods: Int = 0,
    val remainingPeriods: Int = 0,
    val pastPeriods: Int = 0,
    val totalDueCents: Long = 0L,
    val firstDueEpochDay: Long = 0L,
    val splitCents: List<Long> = emptyList(),
    val firstCents: Long = 0L,
    val restCents: Long = 0L,
    val restCount: Int = 0,
    val manualAmounts: Boolean = false
) {
    val valid: Boolean get() = error == null
    val pastLabel: String get() = "$pastPeriods"
}

/**
 * 校验补录已有分期 / 排期修正表单并计算逐月拆分（纯函数；不写库）。
 *
 * @param maxDueCents 仅用于已有明确上限的场景。补录、纠正均交给仓库预演判断。
 * @param amountTexts 逐月金额输入（可选）：null = 按剩余期数自动拆分（首期吸收尾差）；非 null 时数量必须等于剩余期数。
 */
fun m6ValidateBackfill(
    title: String,
    totalText: String,
    remainText: String,
    dueSumText: String,
    firstDueEpochDay: Long,
    amountTexts: List<String>?,
    maxDueCents: Long?
): M6BackfillValidation {
    val t = title.trim()
    if (t.isEmpty()) return M6BackfillValidation(error = "请填写商品/分期名称")
    val total = totalText.trim().toIntOrNull()
        ?: return M6BackfillValidation(error = "总期数需为 1–120 的整数", title = t)
    if (total !in 1..120) return M6BackfillValidation(error = "总期数需为 1–120 的整数", title = t)
    val remain = remainText.trim().toIntOrNull()
        ?: return M6BackfillValidation(error = "剩余期数需为 1–总期数之间的整数", title = t, totalPeriods = total)
    if (remain !in 1..total) {
        return M6BackfillValidation(error = "剩余期数需在 1–$total 之间", title = t, totalPeriods = total)
    }
    val dueSum = if (dueSumText.isBlank()) null else M5Format.parseYuan(dueSumText)
    if (dueSum == null || dueSum <= 0L) {
        return M6BackfillValidation(
            error = "请输入大于 0 的剩余待还金额（元）", title = t,
            totalPeriods = total, remainingPeriods = remain, pastPeriods = total - remain
        )
    }
    if (maxDueCents != null && dueSum > maxDueCents) {
        return M6BackfillValidation(
            error = "补录金额不能超过当前可拆分余额 ${M5Format.yuan(maxDueCents)}；补录只拆分明细，不新增消费。",
            title = t, totalPeriods = total, remainingPeriods = remain, pastPeriods = total - remain,
            totalDueCents = dueSum, firstDueEpochDay = firstDueEpochDay
        )
    }
    if (firstDueEpochDay <= 0L) {
        return M6BackfillValidation(
            error = "请选择下次还款日", title = t, totalPeriods = total, remainingPeriods = remain,
            pastPeriods = total - remain, totalDueCents = dueSum
        )
    }
    val base = M6BackfillValidation(
        error = null, title = t, totalPeriods = total, remainingPeriods = remain, pastPeriods = total - remain,
        totalDueCents = dueSum, firstDueEpochDay = firstDueEpochDay
    )
    if (amountTexts != null) {
        if (amountTexts.size != remain) {
            return base.copy(error = "逐月金额数量需等于剩余期数（$remain 期）", manualAmounts = true)
        }
        val parsed = mutableListOf<Long>()
        amountTexts.forEachIndexed { index, raw ->
            val v = if (raw.isBlank()) null else M5Format.parseYuan(raw)
            if (v == null || v <= 0L) {
                val original = "第 ${total - remain + index + 1} 期"
                val position = if (total == remain) "" else "（剩余第 ${index + 1} 期）"
                return base.copy(error = "$original${position}金额需为大于 0 的数字", manualAmounts = true)
            }
            parsed += v
        }
        val sum = parsed.sum()
        if (sum != dueSum) {
            val diff = sum - dueSum
            return base.copy(
                error = "逐月金额合计 ${M5Format.yuan(sum)} 需等于剩余待还 ${M5Format.yuan(dueSum)}（差额 ${M5Format.signedMoney(diff)}）",
                splitCents = parsed, firstCents = parsed.firstOrNull() ?: 0L,
                restCents = parsed.getOrNull(1) ?: 0L, restCount = (parsed.size - 1).coerceAtLeast(0),
                manualAmounts = true
            )
        }
        return base.copy(
            splitCents = parsed, firstCents = parsed.first(), restCents = parsed.getOrNull(1) ?: 0L,
            restCount = (parsed.size - 1).coerceAtLeast(0), manualAmounts = true
        )
    }
    if (dueSum < remain) return base.copy(error = "每期至少需要 0.01 元，请减少剩余期数")
    val split = MonthlyCreditSchedule.splitRemaining(dueSum, remain)
    return base.copy(
        splitCents = split,
        firstCents = split.first(),
        restCents = split.getOrNull(1) ?: 0L,
        restCount = (split.size - 1).coerceAtLeast(0),
        manualAmounts = false
    )
}

/** 补录源提示：已有相同商品/计划时提醒先核对来源（不自动去重、不阻止）。 */
fun m6BackfillDuplicateHint(product: CreditProductState, title: String): String? {
    val t = title.trim()
    if (t.isEmpty()) return null
    val same = product.plans.count { !it.voided && it.plan.title.trim() == t }
    return if (same > 0) "已有 $same 个同名计划「$t」；请先核对来源，避免重复添加。" else null
}

/** 逐月金额编辑校验结果（必须保持计划总额不变）。 */
data class M6PeriodEditValidation(
    val error: String? = null,
    val amountsCents: List<Long> = emptyList(),
    val totalCents: Long = 0L,
    val differenceCents: Long = 0L
) {
    val valid: Boolean get() = error == null
}

fun m6ValidatePeriodEdit(amountTexts: List<String>, expectedTotalCents: Long): M6PeriodEditValidation {
    if (amountTexts.isEmpty()) return M6PeriodEditValidation(error = "没有可编辑的期次")
    if (amountTexts.size > 120) return M6PeriodEditValidation(error = "最多可编辑 120 期")
    val parsed = mutableListOf<Long>()
    amountTexts.forEachIndexed { index, raw ->
        val v = if (raw.isBlank()) null else M5Format.parseYuan(raw)
        if (v == null || v <= 0L) {
            return M6PeriodEditValidation(
                error = "第 ${index + 1} 期金额需为大于 0 的数字",
                amountsCents = parsed, totalCents = parsed.sum(), differenceCents = parsed.sum() - expectedTotalCents
            )
        }
        parsed += v
    }
    val sum = parsed.sum()
    val diff = sum - expectedTotalCents
    if (diff != 0L) {
        val diffText = if (diff > 0L) "+${M5Format.yuan(diff)}" else M5Format.signedMoney(diff)
        return M6PeriodEditValidation(
            error = "逐月金额合计 ${M5Format.yuan(sum)} 需保持 ${M5Format.yuan(expectedTotalCents)} 不变（差额 $diffText）",
            amountsCents = parsed, totalCents = sum, differenceCents = diff
        )
    }
    return M6PeriodEditValidation(error = null, amountsCents = parsed, totalCents = sum, differenceCents = 0L)
}

/** 补录拆分预览行的金额/期数文案（首期 + 其余各期；尾差留在首期）。 */
fun m6BackfillSplitLines(v: M6BackfillValidation): List<Pair<String, String>> {
    if (!v.valid) return emptyList()
    val out = mutableListOf<Pair<String, String>>()
    out += "下次还款日" to m6FullDateText(v.firstDueEpochDay)
    out += "首期（${m6MonthDayText(v.firstDueEpochDay)}）" to M5Format.yuan(v.firstCents)
    if (v.restCount > 0) {
        val uniform = v.splitCents.drop(1).distinct().size == 1
        out += "其余 ${v.restCount} 期" to if (uniform) "${M5Format.yuan(v.restCents)} / 期" else "逐月金额见下"
    }
    out += "合计" to M5Format.yuan(v.totalDueCents)
    return out
}

// ================================================================== 分期排期修正默认值

data class M6PlanCorrectionDefaults(
    val title: String,
    val totalPeriods: Int,
    val remainingPeriods: Int,
    val totalDueCents: Long,
    val firstDueEpochDay: Long
)

/** 旧补录计划「按已核对排期修正」的初始值：总期数取备注/计划；剩余取备注/未到期未还期数；下次还款日取最早未到期期次。 */
fun m6PlanCorrectionDefaults(plan: CreditPlanState, todayEpochDay: Long): M6PlanCorrectionDefaults {
    val noteTotal = originalPeriodsOf(plan.plan.note, 0)
    val noteRemain = remainingPeriodsOf(plan.plan.note, 0)
    val total = if (noteTotal > 0) noteTotal else maxOf(plan.plan.totalPeriods, plan.periods.size)
    val live = plan.periods.filter {
        it.period.status != InstallmentPeriodStatus.VOIDED && !it.includedInBill && it.outstandingCents > 0L
    }
    val future = live.filter { it.period.dueDate >= todayEpochDay }
    val remaining = when {
        noteRemain > 0 -> noteRemain
        future.isNotEmpty() -> future.size
        else -> 1
    }.coerceIn(1, total.coerceAtLeast(1))
    val firstDue = future.minOfOrNull { it.period.dueDate }
        ?: live.minOfOrNull { it.period.dueDate }
        ?: (todayEpochDay + 30)
    val dueSum = plan.outstandingCents.takeIf { it > 0L } ?: plan.effectiveTotalDueCents
    return M6PlanCorrectionDefaults(
        title = plan.plan.title.trim().ifBlank { "补录分期" },
        totalPeriods = total.coerceAtLeast(1),
        remainingPeriods = remaining,
        totalDueCents = dueSum.coerceAtLeast(0L),
        firstDueEpochDay = firstDue
    )
}

/** 旧版补录计划（非 M6_BACKFILL 备注）且存在已到期未还期次：提示“排期待核对/取消虚假逾期”。 */
fun m6NeedsScheduleReview(plan: CreditPlanState, todayEpochDay: Long): Boolean {
    if (plan.voided || !plan.plan.legacy) return false
    if (plan.plan.note.contains("M6_BACKFILL")) return false
    // 拍照/导入的聚合排期（M6_AGGREGATE / M6_SCHEDULE_HASH）与含主消费的分期不走 correctLegacyPlan：
    // 它们由「撤销导入/逐月编辑」或「纠正错账（取消/撤销/改为已有欠款明细）」处理。
    if (plan.plan.note.contains("M6_AGGREGATE=1") || plan.plan.note.contains("M6_SCHEDULE_HASH=")) return false
    if (plan.plan.purchaseTxId != null) return false
    // 数据层标记了历史未知期次（旧 recordLegacyPlan / 旧版数据）→ 排期待核对。
    if (plan.needsReview) return true
    if (plan.periods.any { it.needsReview && it.outstandingCents > 0L && !it.includedInBill }) return true
    return plan.periods.any {
        it.period.status != InstallmentPeriodStatus.VOIDED && !it.includedInBill &&
            it.outstandingCents > 0L && it.period.dueDate < todayEpochDay
    }
}

/** 旧计划是否因“列了全部期数”而在引擎里出现虚假逾期（用于排期修正提示；历史待核不算逾期）。 */
fun m6PlanOverdueCount(plan: CreditPlanState): Int =
    plan.periods.count { it.overdue && !it.needsReview && it.outstandingCents > 0L && !it.includedInBill }

/** 逐月编辑可用性（与 updatePlanPeriodAmounts 的仓库校验对齐；返回 null 表示可编辑）。 */
fun m6PlanEditBlockReason(
    plan: CreditPlanState,
    activeAllocations: List<CreditRepaymentAllocation> = emptyList()
): String? {
    if (plan.voided) return "计划已作废，不能编辑"
    if (!plan.plan.legacy) return "只有补录的历史分期可以逐月编辑；新购分期请走退款/提前还款"
    if (plan.periods.none { it.outstandingCents > 0L }) return "计划已结清，无需编辑"
    if (plan.periods.any { it.period.paidCents > 0L || it.period.includedInBillId != null }) {
        return "已有还款或并入账单的期次不能直接编辑"
    }
    val periodIds = plan.periods.map { it.period.id }.toSet()
    if (activeAllocations.any { it.kind.name == "PERIOD" && it.periodId != null && it.periodId in periodIds }) {
        return "存在活动还款分配，不能编辑期次金额"
    }
    if (plan.activeFeeLinksCents > 0L) return "存在手续费链接，不能逐月编辑"
    if (plan.activeRefundAdjustmentsCents > 0L) return "存在退款/纠错调整，不能逐月编辑"
    return null
}

// ================================================================== 纠正错账（fix）展示映射

/** 纠错页欠款标签：白条欠款 / 花呗欠款 / 美团月付欠款 / 欠款。 */
fun m6FixDebtLabel(product: CreditProductState): String = when (product.profile?.productType) {
    CreditProductType.BAITIAO -> "白条欠款"
    CreditProductType.HUABEI -> "花呗欠款"
    CreditProductType.MEITUAN -> "美团月付欠款"
    else -> "欠款"
}

/** 一类变更的前后值文案：相同 → 只显示当前值；不同 → "前 → 后"。 */
fun m6FixBeforeAfterText(beforeCents: Long, afterCents: Long): String =
    if (beforeCents == afterCents) M5Format.yuan(beforeCents)
    else "${M5Format.yuan(beforeCents)} → ${M5Format.yuan(afterCents)}"

/** 带符号的前后值（用于待核差额，负值用 U+2212）。 */
fun m6FixSignedBeforeAfterText(beforeCents: Long, afterCents: Long): String =
    if (beforeCents == afterCents) M5Format.signedMoney(beforeCents)
    else "${M5Format.signedMoney(beforeCents)} → ${M5Format.signedMoney(afterCents)}"

fun m6FixCashDeltaText(preview: CreditCorrectionPreview): String =
    if (preview.cashBeforeCents == preview.cashAfterCents) {
        "¥0.00（不变）"
    } else {
        "${M5Format.yuan(preview.cashBeforeCents)} → ${M5Format.yuan(preview.cashAfterCents)}"
    }

/** 纠错预览卡的行（欠款 / 未出账 / 当月待还 / 现金变化 / 待核差额），对应 fix.png 的变更预览。 */
fun m6FixPreviewRows(product: CreditProductState, preview: CreditCorrectionPreview): List<Pair<String, String>> = listOf(
    m6FixDebtLabel(product) to m6FixBeforeAfterText(preview.debtBeforeCents, preview.debtAfterCents),
    "未出账" to m6FixBeforeAfterText(preview.unbilledBeforeCents, preview.unbilledAfterCents),
    "当月待还" to m6FixBeforeAfterText(preview.monthBeforeCents, preview.monthAfterCents),
    "现金变化" to m6FixCashDeltaText(preview),
    "待核差额" to m6FixSignedBeforeAfterText(preview.deltaBeforeCents, preview.deltaAfterCents)
)

/**
 * 三项纠错选择行的副标题（fix.png：欠款不变，退回未出账 / 白条减少 ¥360.05 / 改为已有欠款明细）。
 * 不可执行时返回首个原因；已处理返回“已处理，无需重复操作”。
 */
fun m6FixActionSubtitle(
    product: CreditProductState,
    action: CreditCorrectionAction,
    preview: CreditCorrectionPreview
): String {
    if (preview.alreadyApplied) return "已处理，无需重复操作"
    if (!preview.allowed) {
        val reason = preview.blockers.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: preview.message.takeIf { it.isNotBlank() }
            ?: "还有关联记录未处理，暂不能执行"
        return "暂不能执行：$reason"
    }
    return when (action) {
        CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE -> {
            if (preview.unbilledDeltaCents > 0L) "欠款不变，退回未出账 ${M5Format.yuan(preview.unbilledDeltaCents)}"
            else "欠款不变，仅移除分期排期"
        }
        CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE -> {
            val base = m6DebtDeltaText(product, preview.debtDeltaCents)
            if (preview.unbilledDeltaCents != 0L) "$base，未出账 ${M5Format.signedMoney(preview.unbilledDeltaCents)}" else base
        }
        CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY -> {
            val base = m6DebtDeltaText(product, preview.debtDeltaCents)
            if (preview.debtDeltaCents == 0L && preview.unbilledDeltaCents == 0L &&
                preview.currentDueDeltaCents == 0L && preview.obligationDeltaCents == 0L
            ) {
                "已是已有欠款明细，无需变更"
            } else {
                base + if (preview.unbilledDeltaCents != 0L) "，未出账 ${M5Format.signedMoney(preview.unbilledDeltaCents)}" else ""
            }
        }
    }
}

/** 关联项说明（拒绝原因对应项）：kind 中文 + 标签。 */
fun m6FixRefKindLabel(ref: CreditCorrectionRef): String = when (ref.kind) {
    "REPAYMENT" -> "还款"
    "PERIOD_ALLOCATION" -> "期次还款分配"
    "BILL_INCLUSION" -> "已并入账单"
    "FEE_LINK" -> "手续费"
    "REFUND" -> "退款"
    "ADJUSTMENT" -> "调整"
    "FIXED_COST" -> "固定支出"
    "BILL_ITEM" -> "账单明细"
    "OTHER" -> "其他关联"
    else -> "关联项"
}

fun m6FixRefText(ref: CreditCorrectionRef): String =
    "${m6FixRefKindLabel(ref)}：${ref.label}" + if (ref.blocking) "（需先处理）" else ""

/** 纠错执行成功后的提示（已处理过时明确“无需重复操作”）。 */
fun m6FixResultToast(action: CreditCorrectionAction, alreadyApplied: Boolean, message: String): String =
    if (alreadyApplied) "「${action.label}」已处理过，无需重复操作"
    else message.ifBlank { "已执行「${action.label}」；待还与未来账单已刷新" }

/** 安全纠正排期可用性（与 correctLegacyPlan 的仓库校验对齐；返回 null 表示可纠正）。 */
fun m6PlanCorrectBlockReason(product: CreditProductState, plan: CreditPlanState): String? {
    if (plan.voided) return "原计划已作废"
    if (!plan.plan.legacy) return "只有补录的旧分期可安全纠正排期"
    // 与 correctLegacyPlan 仓库校验对齐：
    if (plan.plan.note.contains("M6_AGGREGATE=1") || plan.plan.note.contains("M6_SCHEDULE_HASH=")) {
        return "导入的月度排期请用撤销/重新导入或逐月编辑，不走排期纠正"
    }
    if (plan.plan.purchaseTxId != null) return "原计划含主消费，不属于补录计划；请用取消分期/撤销整笔/改为已有欠款明细"
    if (plan.periods.any { it.period.paidCents > 0L || it.period.includedInBillId != null }) {
        return "原计划已有还款或并入账单，不能直接纠正；请先处理相关记录"
    }
    if (plan.activeRefundAdjustmentsCents > 0L) return "原计划存在退款/纠错调整，不能重复纠正"
    if (plan.activeFeeLinksCents > 0L) return "原计划存在手续费链接，不能直接纠正"
    val periodIds = plan.periods.map { it.period.id }.toSet()
    val hasAlloc = product.activeAllocations.any { it.kind.name == "PERIOD" && it.periodId != null && it.periodId in periodIds }
    if (hasAlloc) return "原计划存在活动还款分配，不能直接纠正"
    return null
}
