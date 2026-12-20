package com.monertia.app.ui.m5

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import com.monertia.app.data.DashboardState
import com.monertia.app.data.M6_OPENING_DUE_PREFIX
import com.monertia.app.data.TxListItem
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.CreditBillStatus
import com.monertia.core.model.CreditEngineResult
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.InstallmentPeriodStatus
import com.monertia.core.model.TxStatus
import com.monertia.app.ui.m5.screens.planNumber
import com.monertia.app.ui.m5.screens.separateDue
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Monertia M6 今日页纯展示模型。
 *
 * 只做展示投影与文案/几何推导，绝不重算账务金额：所有分金额来自引擎 `BudgetSnapshot.m6*` 与信用引擎结果
 * `DashboardState.credit`。无 Android/Compose 依赖，可被 JVM 单测直接覆盖：
 * - 跳过预算（今天已花）/ 估算（按已知支出估算）/ 正常（今天还能花）/ 超支（今天已超出）状态映射；
 * - 金额、日期、还款安排行（花呗月付 / 白条分期 / 其它有规则或分期产品）文案；
 * - 进度条目标几何（沿用 [M5BudgetVisual] 的 fill / quotaRatioInOver / overflowRatio / quotaMarkerRatio 语义）；
 * - 动效档位与时长（完整 470ms / 简化 150ms / 静态 0ms；系统减少动态强制静态）。
 */
data class M6HomeVisual(
    val skip: Boolean,
    /** 跳过预算布局下是否因周期已结束（仍显示今日消费与记录，不隐藏数据）。 */
    val skipEnded: Boolean,
    val estimated: Boolean,
    val over: Boolean,
    /** 今天还能花 / 今天已超出 / 今天已花 */
    val title: String,
    /** 12 月 16 日 周三 */
    val dateText: String,
    /** 大金额文案，如 ¥67.50；跳过预算且引擎未给出值时显示 —（未知不显示成 0）。 */
    val amountText: String,
    /** 大金额的分值（正数；超支时为缺口；用于同步缓动）。 */
    val amountCents: Long,
    val amountKnown: Boolean,
    val usedCents: Long,
    val quotaCents: Long,
    val remainingCents: Long,
    /** 已花 ¥32.50 */
    val usedText: String,
    /** 参考额度 ¥100.00 */
    val quotaText: String,
    /** 剩余可用资金（跳过预算时为空）。 */
    val availableText: String,
    val daysLeft: Int,
    /** 还需支撑 15 天 */
    val daysText: String,
    /** 估算 chip（按已知支出估算）；完整资料时为空。 */
    val coverageChip: String?,
    /** 覆盖范围说明（不把未知当 0）；完整资料时为空。 */
    val coverageNote: String,
    val progressDescription: String,
    /** 无障碍进度值（0..1；超支/用尽为 1）；跳过预算（无进度条）为 null。 */
    val progressValue: Float?,
    /** 进度条目标几何；跳过预算（无进度条）为 null。 */
    val bar: M6BarGeometry?,
    /** 跳过预算时金额下方的说明（未设置/周期已结束）；预算模式为空。 */
    val skipHint: String = "",
    /** M6.1：应还预留范围标签（“未来 30 天 · 至 1月15日” / “全部已知欠款 · 已一次预留”）；skip/周期结束为空。 */
    val coverageRangeLabel: String = "",
    /** M6.1：更晚到期（预留窗口外）已确认应还合计；> 0 时首页显示“更晚到期的 ¥x 未计入”。 */
    val futureDueCents: Long = 0L
)

/** 进度条目标几何（全部为 0..1 比例；沿用 [M5BudgetVisual] 的几何）。 */
data class M6BarGeometry(
    /** 已用/额度内的填充比例；超支时为额度边界在整条中的位置。 */
    val inkRatio: Float,
    /** 超支部分占整条的比例；非超支为 0。 */
    val overRatio: Float,
    /** 额度边界刻度位置（超支/用尽时非空）。 */
    val markerRatio: Float? = null
)

/** 动效动画目标：大金额 + 进度条几何（跳过预算时 bar=null）。 */
data class M6BudgetTarget(
    val amountCents: Long,
    val bar: M6BarGeometry? = null,
    val spent: Long = 0L
)

/** 单帧动画结果：金额与进度由同一 fraction 驱动，保证同步。 */
data class M6BudgetFrame(
    val amountCents: Long,
    val inkRatio: Float,
    val overRatio: Float,
    val markerRatio: Float?,
    val markerAlpha: Float,
    val alpha: Float,
    val animating: Boolean,
    val spent: Long = 0L,
    val fraction: Float = 1f,
    val previous: Long = amountCents
)

/** 纯函数动效策略：时长、档位、缓动、插值与淡化。 */
enum class M6Easing { EMPHASIZED_DECELERATE, LINEAR }

object M6MotionSpec {
    const val FULL_DURATION_MS = 470
    const val SIMPLE_DURATION_MS = 150
    const val STATIC_DURATION_MS = 0

    /** 简化模式短淡入的起始透明度。 */
    const val SIMPLE_FADE_FROM_ALPHA = 0.42f

    /** 系统“减少动态效果/动画时长 0”优先于用户档位：直接切换。 */
    fun effective(user: M5Motion, systemReducedMotion: Boolean): M5Motion =
        if (systemReducedMotion) M5Motion.STATIC else user

    fun durationMs(effective: M5Motion): Int = when (effective) {
        M5Motion.FULL -> FULL_DURATION_MS
        M5Motion.SIMPLE -> SIMPLE_DURATION_MS
        M5Motion.STATIC -> STATIC_DURATION_MS
    }

    fun easing(effective: M5Motion): M6Easing = when (effective) {
        M5Motion.FULL -> M6Easing.EMPHASIZED_DECELERATE
        M5Motion.SIMPLE, M5Motion.STATIC -> M6Easing.LINEAR
    }

    /** 完整模式才做渐变/波浪的缓慢漂移；简化与静态保持静止。 */

    /** 简化模式用约 150ms 的短淡入；完整/静态不做淡入。 */
    fun usesFade(effective: M5Motion): Boolean = effective == M5Motion.SIMPLE

    fun fadeAlpha(effective: M5Motion, fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        return if (usesFade(effective)) SIMPLE_FADE_FROM_ALPHA + (1f - SIMPLE_FADE_FROM_ALPHA) * f else 1f
    }

    fun lerpLong(from: Long, to: Long, fraction: Float): Long {
        val f = fraction.coerceIn(0f, 1f).toDouble()
        return (from + (to - from) * f).roundToLong()
    }

    fun lerpFloat(from: Float, to: Float, fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        return from + (to - from) * f
    }

    /**
     * 由同一 fraction 计算一帧：大金额与进度条同步缓动。
     * - bar 为 null 的目标（跳过预算）不显示进度条；
     * - 目标为超支时额度刻度随 fraction 淡入；两端都超支时刻度平滑移动；
     * - 简化模式额外把金额透明度由 0.42 淡入到 1（短淡入）。
     */
    fun frame(from: M6BudgetTarget, to: M6BudgetTarget, fraction: Float, effective: M5Motion): M6BudgetFrame {
        val f = fraction.coerceIn(0f, 1f)
        val amount = lerpLong(from.amountCents, to.amountCents, f)
        val fromBar = from.bar
        val toBar = to.bar
        if (toBar == null) {
            return M6BudgetFrame(
                amountCents = amount, inkRatio = 0f, overRatio = 0f,
                markerRatio = null, markerAlpha = 0f,
                alpha = fadeAlpha(effective, f), animating = f < 1f,
                spent = lerpLong(from.spent, to.spent, f), fraction = f, previous = from.amountCents
            )
        }
        val fb = fromBar ?: M6BarGeometry(0f, 0f, null)
        val ink = lerpFloat(fb.inkRatio, toBar.inkRatio, f).coerceIn(0f, 1f)
        val over = lerpFloat(fb.overRatio, toBar.overRatio, f).coerceIn(0f, 1f)
        val marker: Float?
        val markerAlpha: Float
        if (toBar.markerRatio == null) {
            marker = null
            markerAlpha = 0f
        } else if (fb.markerRatio != null) {
            marker = lerpFloat(fb.markerRatio, toBar.markerRatio, f).coerceIn(0f, 1f)
            markerAlpha = 1f
        } else {
            marker = toBar.markerRatio.coerceIn(0f, 1f)
            markerAlpha = f
        }
        return M6BudgetFrame(
            amountCents = amount, inkRatio = ink, overRatio = over,
            markerRatio = marker, markerAlpha = markerAlpha,
            alpha = fadeAlpha(effective, f), animating = f < 1f,
                spent = lerpLong(from.spent, to.spent, f), fraction = f, previous = from.amountCents
        )
    }

    /** 静止帧（静态模式/无动画/初始状态）。 */
    fun resting(target: M6BudgetTarget, effective: M5Motion = M5Motion.STATIC): M6BudgetFrame =
        frame(target, target, 1f, effective)

    /** 取当前帧对应的“起点”目标，用于动画中途目标变化时无缝接续（不跳回旧值）。 */
    fun lerpTarget(from: M6BudgetTarget, to: M6BudgetTarget, fraction: Float): M6BudgetTarget {
        val f = frame(from, to, fraction, M5Motion.STATIC)
        val bar = if (to.bar == null) null else M6BarGeometry(f.inkRatio, f.overRatio, f.markerRatio)
        return M6BudgetTarget(amountCents = f.amountCents, bar = bar, spent = f.spent)
    }
}

/** 纯视觉计算：是否走“跳过预算”的今天已花布局。 */
fun m6IsSkipBudget(state: DashboardState): Boolean {
    val budget = state.budget
    return state.budgetSkipped ||
        budget?.m6SkipBudget == true ||
        budget == null ||
        budget.status == BudgetStatus.NOT_STARTED ||
        budget.status == BudgetStatus.CYCLE_ENDED
}

/**
 * 首页目标状态。金额/额度/已花全部来自 `BudgetSnapshot.m6*`；旧快照字段由引擎默认值兼容。
 * 超支显示为“今天已超出”+ 正数缺口（不显示负号金额）；估算态附“按已知支出估算”与范围说明。
 */
fun m6HomeVisual(state: DashboardState, todayEpochDay: Long): M6HomeVisual {
    val dateText = m6HomeDate(todayEpochDay)
    val budget = state.budget
    if (m6IsSkipBudget(state)) {
        val known = budget != null
        val spent = budget?.m6TodaySpentCents ?: budget?.consumptionTodayCents ?: 0L
        val ended = budget?.status == BudgetStatus.CYCLE_ENDED
        return M6HomeVisual(
            skip = true, skipEnded = ended, estimated = false, over = false,
            title = "今天已花",
            dateText = dateText,
            amountText = if (known) M5Format.yuan(abs(spent)) else "—",
            amountCents = if (known) abs(spent) else 0L,
            amountKnown = known,
            usedCents = spent, quotaCents = 0L, remainingCents = 0L,
            usedText = if (known) "已花 ${m6SignedYuan(spent)}" else "已花 —",
            quotaText = "",
            availableText = "",
            daysLeft = 0, daysText = "",
            coverageChip = null,
            coverageNote = "",
            progressDescription = if (known) "今天已花 ${M5Format.yuan(abs(spent))}，尚未设置参考额度" else "今天已花 —，尚未设置参考额度",
            progressValue = null,
            bar = null,
            skipHint = if (ended) {
                "当前周期已结束；今天的消费仍会照常记录。设置新的资金与天数即可开始新周期。"
            } else {
                "还没设置参考额度，先记下每一笔；随时可以设置参考额度。"
            }
        )
    }
    requireNotNull(budget) { "budget mode requires snapshot" }
    val used = budget.forward?.charge?.today ?: budget.m6TodaySpentCents
    val quota = budget.m6ReferenceQuotaCents
    val remaining = budget.m6TodayRemainingCents
    val visual = M5BudgetVisual.fromValues(
        planCents = quota, usedCents = used, remainingCents = remaining,
        status = budget.status, known = true
    )
    val gapCents = maxOf(-remaining, used - quota, visual.overCents, 0L)
    val over = gapCents > 0L
    val amountCents = if (over) gapCents else abs(remaining)
    val note = budget.m6CoverageNote.trim()
    // 与 budget-core 契约一致：估算/资料不完整（含手选全额预留）时标“按已知支出估算”；完整确认时 note 为空。
    val estimated = budget.m6Estimate ||
        budget.status == BudgetStatus.ESTIMATED ||
        budget.status == BudgetStatus.PENDING_CREDIT_INFO ||
        budget.m6CoveragePartial || (budget.forward == null && note.isNotEmpty())
    val chip = if (estimated) "按已知支出估算" else null
    val days = budget.daysLeft
    val progressDescription = m6ProgressDescription(
        over = over, gapCents = gapCents, used = used, quota = quota, amountCents = amountCents,
        overPercent = if (over && quota > 0L) ((gapCents * 100L + quota / 2L) / quota).toInt().coerceAtLeast(1) else null
    )
    val bar = m6BarGeometry(quota, used, remaining)
    val progressValue = if (over) 1f else bar.inkRatio.coerceIn(0f, 1f)
    return M6HomeVisual(
        skip = false, skipEnded = false, estimated = estimated, over = over,
        title = if (over) "今天已超出" else "今天还能花",
        dateText = dateText,
        amountText = M5Format.yuan(amountCents),
        amountCents = amountCents,
        amountKnown = true,
        usedCents = used, quotaCents = quota, remainingCents = remaining,
        usedText = (if (budget.forward != null) "今日承担 " else "已花 ") + m6SignedYuan(used),
        quotaText = "参考额度 ${m6SignedYuan(quota)}",
        availableText = m6SignedYuan(budget.m6AvailableCents),
        daysLeft = days,
        daysText = "还需支撑 $days 天",
        coverageChip = chip,
        coverageNote = note,
        progressDescription = progressDescription,
        progressValue = progressValue,
        bar = bar,
        skipHint = "",
        coverageRangeLabel = budget.m6CoverageRangeLabel.trim(),
        futureDueCents = budget.m6FutureDueCents
    )
}

/**
 * M6 首页进度条无障碍描述：与首页标题一致（今天已超出/今天还能花），负额度缺口也按“今天已超出”描述。
 */
private fun m6ProgressDescription(
    over: Boolean,
    gapCents: Long,
    used: Long,
    quota: Long,
    amountCents: Long,
    overPercent: Int?
): String {
    val subline = "已花 ${m6SignedYuan(used)} / 参考额度 ${m6SignedYuan(quota)}"
    return if (over) {
        "今天已超出 ${M5Format.yuan(gapCents)}，$subline" + (overPercent?.let { "，超出额度 $it%" } ?: "")
    } else {
        "今天还能花 ${M5Format.yuan(amountCents)}，$subline"
    }
}

/**
 * 进度条几何，沿用 [M5BudgetVisual] 的填充/超支/刻度语义，并单独处理负额度/缺口：
 * 只要 gap = max(-remaining, used - quota, 0) > 0（含 quota<0 且 used=0、quota=0 且 used>0、used>quota），
 * 就按“超支/缺口”几何——额度内填充 = quota / max(used, quota)（quota<=0 时为 0），其余为超支区，刻度在额度边界。
 * 因此 quota=-120, used=0 时整条为缺口色且刻度在 0 处，而不是空轨道。
 */
fun m6BarGeometry(quotaCents: Long, usedCents: Long, remainingCents: Long): M6BarGeometry {
    val gap = maxOf(-remainingCents, usedCents - quotaCents, 0L)
    if (gap > 0L) {
        val maxCents = maxOf(usedCents, quotaCents)
        val ink = if (maxCents > 0L) quotaCents.coerceIn(0L, maxCents).toFloat() / maxCents.toFloat() else 0f
        return M6BarGeometry(
            inkRatio = ink,
            overRatio = (1f - ink).coerceIn(0f, 1f),
            markerRatio = ink
        )
    }
    val v = M5BudgetVisual.fromValues(
        planCents = quotaCents, usedCents = usedCents, remainingCents = remainingCents, known = true
    )
    return when (v.state) {
        M5BudgetVisualState.EXHAUSTED -> M6BarGeometry(1f, 0f, 1f)
        M5BudgetVisualState.UNUSED, M5BudgetVisualState.ZERO_QUOTA, M5BudgetVisualState.NO_BUDGET -> M6BarGeometry(0f, 0f, null)
        M5BudgetVisualState.PARTIAL, M5BudgetVisualState.NEAR, M5BudgetVisualState.OVER ->
            M6BarGeometry(v.fillRatio.coerceIn(0f, 1f), 0f, null)
    }
}

/** 预览（外观设置）用：¥100.00 参考额度下已花 [usedCents] 的进度几何。 */
fun m6PreviewBar(usedCents: Long, quotaCents: Long = 10_000L): M6BarGeometry =
    m6BarGeometry(quotaCents, usedCents, quotaCents - usedCents)

/** 首页目标动画对象：金额与进度条几何。 */
fun M6HomeVisual.toTarget(): M6BudgetTarget = M6BudgetTarget(amountCents = amountCents, bar = bar, spent = usedCents)

/** 今天还能花 / 今天已超出 的大金额自适应字号：按可用宽度、字符数与系统字体缩放计算，避免溢出。 */
fun m6AmountFontSp(text: String, availableWidthDp: Float, fontScale: Float): Float {
    val len = text.length.coerceAtLeast(1)
    val scale = fontScale.coerceAtLeast(0.85f)
    val raw = availableWidthDp / (len * 0.60f * scale)
    return raw.coerceIn(22f, 56f)
}

fun m6AmountLineHeightSp(fontSp: Float): Float = fontSp * 1.16f

/** 12 月 16 日 周三 */
fun m6HomeDate(epochDay: Long): String {
    val d = LocalDate.ofEpochDay(epochDay)
    return "${d.monthValue} 月 ${d.dayOfMonth} 日 周${M5Format.weekday(epochDay)}"
}

/** 1 月 10 日 */
fun m6DateLabel(epochDay: Long): String {
    val d = LocalDate.ofEpochDay(epochDay)
    return "${d.monthValue} 月 ${d.dayOfMonth} 日"
}

/** 12 月 */
fun m6MonthLabel(epochDay: Long): String = "${LocalDate.ofEpochDay(epochDay).monthValue} 月"

/** 跳过预算时“今天已花”的今日消费：来自引擎 m6 口径（旧快照回退到 consumptionTodayCents）。 */
fun m6TodaySpentCents(state: DashboardState): Long? {
    val budget = state.budget ?: return null
    return budget.m6TodaySpentCents
}

/** 带符号金额：负数用 U+2212（−¥12.00），零与正数用 ¥。 */
fun m6SignedYuan(cents: Long): String = if (cents < 0L) "−${M5Format.yuan(-cents)}" else M5Format.yuan(cents)

// ---------------- 快速开始 / 重新设置：纯计算与预填 ----------------

/** 每天参考额度预览：手头可用资金 ÷ 含今天的天数（向下取整到分，与引擎口径一致）。 */
fun m6DailyQuotaPreview(cashCents: Long, days: Int): Long? {
    if (cashCents < 0L || days !in 1..3660) return null
    return Math.floorDiv(cashCents, days.toLong())
}

/** 预览文案：金额未填/非法时显示 ¥—（未知不显示为 0）。 */
fun m6QuotaPreviewText(cashCents: Long?, days: Int?): String {
    if (cashCents == null || days == null || days !in 1..3660) return "¥—"
    return M5Format.yuan(Math.floorDiv(cashCents, days.toLong()))
}

/** 可编辑金额文本（不带 ¥ 与千分位），如 1467.50。 */
fun m6EditableYuan(cents: Long): String {
    val abs = abs(cents)
    return "${abs / 100}.${(abs % 100).toString().padStart(2, '0')}"
}

/** 当前全部现金账户合计（重新设置时的预填值，只读展示，不重算账务）。 */
fun m6CurrentCashCents(state: DashboardState): Long =
    state.accountViews.filter { it.kind.name == "CASH" && !it.archived }.sumExactOf { it.balanceCents }.coerceAtLeast(0L)

/** 当前周期剩余天数（含今天）；没有周期时默认 15 天。 */
fun m6CurrentDays(state: DashboardState, todayEpochDay: Long): Int {
    val cycle = state.cycle ?: return 15
    return (cycle.endEpochDay - todayEpochDay + 1L).toInt().coerceIn(1, 3660)
}

// ---------------- 今天的记录 ----------------

/** 今天的记录：已入账、非历史、非撤销、发生日在今天；按时间倒序。 */
fun m6TodayRecords(recent: List<TxListItem>, todayEpochDay: Long): List<TxListItem> =
    recent.filter {
        it.status != TxStatus.REVERSED && !it.historicalOnly && M5Format.epochDay(it.occurredAt) == todayEpochDay
    }.sortedByDescending { it.occurredAt }

/** 记录副标题：支付渠道/来源 · 时间（如“微信支付 · 14:15”）。 */
fun m6TxSubtitle(item: TxListItem): String {
    val lead = item.channel?.takeIf { it.isNotBlank() } ?: m5SourceLabel(item)
    return "$lead · ${M5Format.time(item.occurredAt)}"
}

// ---------------- M6.1 今天的记录：冲销配对与折叠 ----------------

/**
 * 首页“今天的记录”展示组类型：
 * - [NORMAL]：普通交易（含未被冲销的原还款）；
 * - [REVERSED_PAIR]：同日原还款 + 反向交易 → 折叠为一行“已撤销还款 · 净额 ¥0.00”（不再出现两行 −¥100）；
 * - [REVERSAL_CROSS_DAY]：原还款不在今天、反向交易在今天 → 一行“撤销还款”正向 +¥100.00，副标题带原还款日期；
 * - [REVOKED_ONLY]：原还款在今天但冲销交易不在今天的列表（数据缺失/截断降级）→ 中性“已撤销还款 ¥0.00”，不双负。
 */
enum class M6RecordKind { NORMAL, REVERSED_PAIR, REVERSAL_CROSS_DAY, REVOKED_ONLY }

enum class M6RecordTone { NORMAL, POSITIVE, NEUTRAL }

/**
 * 一条首页记录展示组（已折叠）。[txId] 为点击进详情的主交易：冲销组指向反向交易（详情里可看原还款链接）；
 * 普通组/降级组指向原交易。[sortAt] 用于按“最近一次事件”倒序。
 */
data class M6RecordGroup(
    val kind: M6RecordKind,
    val txId: Long,
    val primary: TxListItem,
    val title: String,
    val subtitle: String,
    val amountText: String,
    val tone: M6RecordTone,
    val sortAt: Long,
    /** 冲销组/降级组的标签（反向冲销 / 已撤销）；普通组为空。 */
    val tag: String? = null,
    val originalId: Long? = null,
    val originalOccurredAt: Long? = null
)

/**
 * 把“今天的记录”按冲销关系折叠成展示组（纯函数）：
 * 1. 反向交易（`reversalOfTxId != null`）与其原还款：同一天 → 一行“已撤销还款 ¥0.00”；
 *    跨日 → 一行“撤销还款 +¥100.00”（副标题带原还款日期）；原还款即使不在最近 30 条里，也凭
 *    `reversalOfOccurredAt`（仓库补查）正确判断同日/跨日，且被原记录在列表里时不会重复出现。
 * 2. 原还款在列表里但对应反向交易不在今天的组里：降级为中性“已撤销还款 ¥0.00”，绝不显示两笔负向。
 * 3. 原记录缺失且没有原发生时间：降级为同日折叠“已撤销还款 ¥0.00”，不双负、不误报 +¥100。
 * 4. 其他记录按普通行保留；最后按最近一次事件时间倒序（首页先折叠再取前 3 组）。
 * 注意：还款本金本就不计入“今日已花”，这里只影响“今天的记录”展示，不改任何金额/额度。
 */
fun m6TodayRecordGroups(recent: List<TxListItem>, todayEpochDay: Long): List<M6RecordGroup> {
    val today = recent.filter {
        it.status != TxStatus.REVERSED && !it.historicalOnly && M5Format.epochDay(it.occurredAt) == todayEpochDay
    }
    val reversalToday = today.filter { it.reversalOfTxId != null }.sortedByDescending { it.occurredAt }
    val byId = today.associateBy { it.id }
    val consumedOriginals = mutableSetOf<Long>()
    val groups = mutableListOf<M6RecordGroup>()
    for (r in reversalToday) {
        val origId = r.reversalOfTxId!!
        val inListOriginal = byId[origId]
        val origAt = r.reversalOfOccurredAt ?: inListOriginal?.occurredAt
        consumedOriginals.add(origId)
        val sameDay = origAt == null || M5Format.epochDay(origAt) == todayEpochDay
        if (sameDay) {
            groups += M6RecordGroup(
                kind = M6RecordKind.REVERSED_PAIR, txId = r.id, primary = r,
                title = "已撤销还款",
                subtitle = "原还款已撤销 · ${M5Format.time(r.occurredAt)}",
                amountText = "¥0.00", tone = M6RecordTone.NEUTRAL, sortAt = r.occurredAt,
                tag = "已撤销", originalId = origId, originalOccurredAt = origAt
            )
        } else {
            groups += M6RecordGroup(
                kind = M6RecordKind.REVERSAL_CROSS_DAY, txId = r.id, primary = r,
                title = "撤销还款",
                subtitle = "原还款 ${M5Format.shortDate(M5Format.epochDay(origAt!!))} 已撤销 · ${M5Format.time(r.occurredAt)}",
                amountText = "+${M5Format.yuan(r.amountCents)}", tone = M6RecordTone.POSITIVE, sortAt = r.occurredAt,
                tag = "反向冲销", originalId = origId, originalOccurredAt = origAt
            )
        }
    }
    for (item in today) {
        if (item.reversalOfTxId != null) continue
        if (item.id in consumedOriginals) continue
        if (item.reversedByTxId != null) {
            groups += M6RecordGroup(
                kind = M6RecordKind.REVOKED_ONLY, txId = item.id, primary = item,
                title = "已撤销还款",
                subtitle = "原还款已撤销 · ${M5Format.time(item.occurredAt)}",
                amountText = "¥0.00", tone = M6RecordTone.NEUTRAL, sortAt = item.occurredAt,
                tag = "已撤销", originalId = item.id, originalOccurredAt = item.occurredAt
            )
        } else {
            groups += M6RecordGroup(
                kind = M6RecordKind.NORMAL, txId = item.id, primary = item,
                title = m5TxTitle(item),
                subtitle = m6TxSubtitle(item),
                amountText = m5TxAmountText(item),
                tone = if (m5TxAmountPositive(item)) M6RecordTone.POSITIVE else M6RecordTone.NORMAL,
                sortAt = item.occurredAt
            )
        }
    }
    return groups.sortedWith(compareByDescending<M6RecordGroup> { it.sortAt }.thenByDescending { it.txId })
}

// ---------------- 还款安排 ----------------

enum class M6RepayDestination { MONTHLY_PAY, INSTALLMENTS, PRODUCT }

enum class M6BadgeStyle { HUABEI, JD, MEITUAN, CUSTOM }

data class M6RepaymentRow(
    val productId: Long,
    val productName: String,
    val style: M6BadgeStyle,
    /** 徽标短字：花 / JD / 月 / 名称首字 */
    val badge: String,
    val subtitle: String,
    /** 右侧主文案：金额（花呗等）或下次还款日（白条等）。 */
    val value: String,
    /** 右侧次文案：下次还款金额（如 ¥260.05）；没有则为空。 */
    val valueSub: String? = null,
    val overdue: Boolean = false,
    val destination: M6RepayDestination = M6RepayDestination.PRODUCT,
    val dueEpochDay: Long? = null
)

/**
 * 从信用引擎结果推导“还款安排”列表（不访问数据库、不重算欠款）：
 * - 花呗 / 美团月付等普通月付：下一到期日 + 本期预计应还；有还款日规则但尚无账单时只显示日期、金额留 —（不编 0）；
 * - 白条与带分期计划的产品：本月有到期 → “本月日期 · 预计应还 ¥x”；本月无到期 → “N 月无需还款” + 下次日期与金额；
 * - 其它有规则/分期产品同理；无欠款、无未出账的产品不显示。
 */
fun m6RepaymentRows(
    credit: CreditEngineResult?,
    todayEpochDay: Long,
    zone: ZoneId = ZoneId.systemDefault()
): List<M6RepaymentRow> {
    if (credit == null) return emptyList()
    return credit.products
        .mapNotNull { m6RepaymentRow(it, todayEpochDay, zone) }
        .sortedWith(compareBy({ m6RepayPriority(it.style) }, { it.productId }))
}

/** Home shows individual due amounts. Keep month-level estimates separate from dated obligations. */
internal fun homeDueRows(credit: CreditEngineResult?, today: Long, end: Long): List<M6RepaymentRow> {
    if (credit == null) return emptyList()
    return credit.products.flatMap { product ->
        val summary = m6RepaymentRow(product,today,ZoneId.systemDefault()) ?: return@flatMap emptyList()
        val type = product.profile?.productType
        val installments = type == CreditProductType.BAITIAO || (
            type != CreditProductType.HUABEI && type != CreditProductType.MEITUAN &&
                product.periods.any { it.separateDue() && !it.needsReview })
        fun row(due: Long, label: String, amount: Long) = summary.copy(
            subtitle = "${LocalDate.ofEpochDay(due)} · $label" + if (due < today) " · 逾期" else "",
            value = M5Format.yuan(amount), valueSub = null, overdue = due < today, dueEpochDay = due,
            destination = if (installments) M6RepayDestination.INSTALLMENTS else M6RepayDestination.PRODUCT)
        val bills = product.bills.filter { it.bill.status != CreditBillStatus.VOIDED &&
            it.outstandingCents > 0L && it.bill.dueDate <= end }.map {
            row(it.bill.dueDate, "账单 #${it.bill.id}", it.outstandingCents)
        }
        bills + product.periods.filter { it.separateDue() && !it.needsReview && it.period.dueDate <= end }.map {
            row(it.period.dueDate, "${it.planTitle.ifBlank { "分期" }} · 第 ${product.planNumber(it)} 期",it.outstandingCents)
        }
    }.sortedWith(compareBy({ it.dueEpochDay }, { it.productId }))
}

private fun m6RepayPriority(style: M6BadgeStyle): Int = when (style) {
    M6BadgeStyle.HUABEI -> 0
    M6BadgeStyle.JD -> 1
    M6BadgeStyle.MEITUAN -> 2
    M6BadgeStyle.CUSTOM -> 3
}

private fun m6RepaymentRow(product: CreditProductState, todayEpochDay: Long, zone: ZoneId): M6RepaymentRow? {
    val profile = product.profile
    val type = profile?.productType ?: CreditProductType.CUSTOM
    val style = when (type) {
        CreditProductType.HUABEI -> M6BadgeStyle.HUABEI
        CreditProductType.BAITIAO -> M6BadgeStyle.JD
        CreditProductType.MEITUAN -> M6BadgeStyle.MEITUAN
        else -> M6BadgeStyle.CUSTOM
    }
    val badge = when (style) {
        M6BadgeStyle.HUABEI -> "花"
        M6BadgeStyle.JD -> "JD"
        M6BadgeStyle.MEITUAN -> "月"
        M6BadgeStyle.CUSTOM -> product.name.trim().take(1).ifBlank { "信" }
    }
    val rule = CreditRepaymentRule.fromKey(profile?.repaymentRule)
    val hasActivePlan = product.plans.any { !it.voided && it.outstandingCents > 0L }
    val hasRelevant = product.debtCents > 0L || product.obligationCents > 0L ||
        product.unbilledCents > 0L || product.overdueCents > 0L
    if (!hasRelevant) return null
    val forceMonthly = type == CreditProductType.HUABEI || type == CreditProductType.MEITUAN
    val installmentStyle = type == CreditProductType.BAITIAO || (!forceMonthly && hasActivePlan)
    val destination = when {
        installmentStyle -> M6RepayDestination.INSTALLMENTS
        forceMonthly || rule != CreditRepaymentRule.UNSET -> M6RepayDestination.MONTHLY_PAY
        else -> M6RepayDestination.PRODUCT
    }
    val activeBills = product.bills
        .filter { it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0L }
        .sortedBy { it.bill.dueDate }
    // 历史未知期次（needsReview）：不计逾期、不作本月应还/下次还款金额；仅用于“历史待核”提示。
    val reviewPeriods = product.periods
        .filter {
            !it.includedInBill && it.outstandingCents > 0L &&
                it.period.status != InstallmentPeriodStatus.VOIDED && it.needsReview
        }
    val activePeriods = product.periods
        .filter {
            !it.includedInBill && it.outstandingCents > 0L &&
                it.period.status != InstallmentPeriodStatus.VOIDED && !it.needsReview
        }
        .sortedBy { it.period.dueDate }
    val byDate: Map<Long, Long> = buildMap {
        for (b in activeBills) put(b.bill.dueDate, (get(b.bill.dueDate) ?: 0L) + b.outstandingCents)
        for (p in activePeriods) put(p.period.dueDate, (get(p.period.dueDate) ?: 0L) + p.outstandingCents)
    }.toSortedMap()
    val currentMonth = YearMonth.from(LocalDate.ofEpochDay(todayEpochDay))
    val thisMonth = byDate.filterKeys { YearMonth.from(LocalDate.ofEpochDay(it)) == currentMonth }
    if (installmentStyle) {
        if (thisMonth.isNotEmpty()) {
            val due = thisMonth.keys.min()
            val amount = thisMonth.values.sum()
            val overdue = due < todayEpochDay
            return M6RepaymentRow(
                productId = product.accountId, productName = product.name, style = style, badge = badge,
                subtitle = if (overdue) "${m6DateLabel(due)} · 已逾期未还" else "${m6DateLabel(due)} · 预计应还",
                value = M5Format.yuan(amount), valueSub = null, overdue = overdue,
                destination = destination, dueEpochDay = due
            )
        }
        val next = byDate.entries.firstOrNull()
        if (next != null) {
            val due = next.key
            val overdue = due < todayEpochDay
            return M6RepaymentRow(
                productId = product.accountId, productName = product.name, style = style, badge = badge,
                subtitle = if (overdue) "有逾期未还" else "${currentMonth.monthValue} 月无需还款",
                value = m6DateLabel(due), valueSub = M5Format.yuan(next.value), overdue = overdue,
                destination = destination, dueEpochDay = due
            )
        }
        if (reviewPeriods.isNotEmpty()) {
            return M6RepaymentRow(
                productId = product.accountId, productName = product.name, style = style, badge = badge,
                subtitle = "历史待核", value = "待核对", valueSub = null, overdue = false,
                destination = destination, dueEpochDay = null
            )
        }
        return M6RepaymentRow(
            productId = product.accountId, productName = product.name, style = style, badge = badge,
            subtitle = if (product.unbilledCents > 0L) "新消费待出账" else "暂无还款安排",
            value = if (product.unbilledCents > 0L) "待出账" else "待补录",
            valueSub = null, overdue = false,
            destination = destination, dueEpochDay = null
        )
    }
    // 普通月付：下一到期日 + 本期预计应还
    val opening = activeBills.firstOrNull { it.bill.note.startsWith(M6_OPENING_DUE_PREFIX) }
    val nextBill = activeBills.firstOrNull()
    val nextPeriod = activePeriods.minByOrNull { it.period.dueDate }
    val predicted = MonthlyCreditSchedule.groupUnbilled(
        rule = rule,
        statementDay = profile?.statementDay,
        repaymentDay = profile?.repaymentDay,
        items = product.unbilled.filter { it.remainingCents > 0L }.map {
            Triple(it.tx.id, M5Format.epochDay(it.tx.occurredAt, zone), it.remainingCents)
        }
    )
    val candidates = listOfNotNull(
        nextBill?.let { Triple(it.bill.dueDate, it.outstandingCents, 0) },
        nextPeriod?.let { Triple(it.period.dueDate, it.outstandingCents, 1) },
        predicted.firstOrNull()?.let { Triple(it.dueEpochDay, it.amountCents, 2) }
    ).sortedWith(compareBy({ it.first }, { it.third }))
    val fallbackDue = if (rule != CreditRepaymentRule.UNSET && product.debtCents > 0L) {
        MonthlyCreditSchedule.dueDateFor(rule, profile?.statementDay, profile?.repaymentDay, todayEpochDay)
    } else null
    val openingOutstanding = opening?.outstandingCents ?: 0L
    val profileDue = profile?.currentDueCents ?: 0L
    val profileDueDay = profile?.currentDueEpochDay
    val expectedDay = opening?.bill?.dueDate
        ?: nextBill?.bill?.dueDate
        ?: profileDueDay?.takeIf { profileDue > 0L }
        ?: candidates.firstOrNull()?.first
        ?: fallbackDue
    val expectedAmount = when {
        openingOutstanding > 0L -> openingOutstanding
        nextBill != null -> nextBill.outstandingCents
        profileDue > 0L && profileDueDay != null -> profileDue
        else -> candidates.firstOrNull()?.second ?: 0L
    }
    val hasConfirmedDue = openingOutstanding > 0L || nextBill != null ||
        (profileDue > 0L && profileDueDay != null) || candidates.isNotEmpty()
    if (!hasConfirmedDue && reviewPeriods.isNotEmpty()) {
        return M6RepaymentRow(
            productId = product.accountId, productName = product.name, style = style, badge = badge,
            subtitle = "历史待核", value = "待核对", valueSub = null, overdue = false,
            destination = destination, dueEpochDay = null
        )
    }
    if (expectedDay == null) {
        return M6RepaymentRow(
            productId = product.accountId, productName = product.name, style = style, badge = badge,
            subtitle = "还款日待设置",
            value = "¥—", valueSub = null, overdue = false,
            destination = destination, dueEpochDay = null
        )
    }
    val overdue = expectedDay < todayEpochDay && expectedAmount > 0L
    val subtitle = when {
        overdue -> "${m6DateLabel(expectedDay)} · 已逾期未还"
        expectedAmount > 0L -> "${m6DateLabel(expectedDay)} · 预计应还"
        else -> "${m6DateLabel(expectedDay)} · 还款日"
    }
    return M6RepaymentRow(
        productId = product.accountId, productName = product.name, style = style, badge = badge,
        subtitle = subtitle,
        value = if (expectedAmount > 0L) M5Format.yuan(expectedAmount) else "¥—",
        valueSub = null, overdue = overdue,
        destination = destination, dueEpochDay = expectedDay
    )
}
