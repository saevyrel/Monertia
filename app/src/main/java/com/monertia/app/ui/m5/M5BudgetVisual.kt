package com.monertia.app.ui.m5

import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus

/**
 * Pure, display-only state model for the M6 daily "今天还能花" budget hero, ruler, Live notification and widgets.
 *
 * It NEVER computes or changes financial values: every cent comes from the engine (BudgetSnapshot). The model only
 * classifies the budget into an unambiguous visual state and derives the copy / bar geometry that all surfaces share.
 * No Android or Compose imports here, so JVM unit tests and the background notification/widget services can use it.
 *
 * M6 data source ([fromBudget]):
 * - `usedCents` = `m6TodaySpentCents`（已花：现金日常 + 普通信用消费净额；还款本金/固定/应急/历史/分期购买不计）
 * - `quotaCents` = `m6ReferenceQuotaCents`（参考额度 = floor((可用资金 + 今日消费) / 含今天剩余天数)）
 * - `remainingCents` = `m6TodayRemainingCents`（今日剩余 = 参考额度 − 今日消费；负值即缺口）
 * - old snapshots built without M6 values remain compatible because BudgetSnapshot's m6 defaults mirror the legacy
 *   fields (`m6ReferenceQuotaCents = planCents`, `m6TodaySpentCents = consumptionTodayCents`, ...).
 *
 * State precedence (see [M5BudgetVisual.fromValues]):
 * 1. `known == false` / no budget snapshot / skipped budget  -> [M5BudgetVisualState.NO_BUDGET]
 * 2. `quota <= 0 && used <= 0 && remaining >= 0`            -> [M5BudgetVisualState.ZERO_QUOTA]
 * 3. `used > quota || remaining < 0`                        -> [M5BudgetVisualState.OVER]（含负额度：缺口）
 * 4. `used <= 0`                                            -> [M5BudgetVisualState.UNUSED]
 * 5. `used == quota || remaining == 0`                      -> [M5BudgetVisualState.EXHAUSTED]
 * 6. `used >= 85% of quota`                                 -> [M5BudgetVisualState.NEAR]
 * 7. otherwise                                              -> [M5BudgetVisualState.PARTIAL]
 *
 * M6 copy:
 * - title: OVER -> "今天已超出"; other known states -> "今天还能花"（含额度用尽/暂无额度，金额显示 ¥0.00）;
 *   skipped budget -> "今天已花"（Home 以 skipBudget 判断，不显示参考额度）.
 * - subline: "已花 ¥x / 参考额度 ¥y".
 * - amountText: 非超支=剩余(≥0)；超支=缺口正数；skip=今日已花；NO_BUDGET="—".
 * - estimate / coveragePartial / coverageNote: 按已知支出/欠款估算的展示标记与覆盖说明（完整确认时为空）。
 *
 * Geometry (unchanged, shared with M5BudgetRuler / widgets):
 * - Non-over: the ruler spans `0..quota`; `fillRatio = used / quota` (0..1).
 * - Over: the ruler spans `0..max(used, quota)`; the first `quotaRatioInOver = quota / max(used, quota)` of the bar is
 *   the spent-within-quota region, the remainder (`overflowRatio = 1 - quotaRatioInOver`) is the overdrawn region.
 *   `fillRatio` is 1f for over (the whole visual is filled) and `quotaMarkerRatio` is where the quota boundary sits.
 * - `progressValue` is always the value to feed a 0..1 progress bar / `ProgressBarRangeInfo` current value.
 * - `overCents` is positive (the gap). `overPercent` is relative to the quota (rounded, at least 1 when over by a
 *   positive amount) and is null when the quota is <= 0.
 */
enum class M5BudgetVisualState {
    /** No usable budget: snapshot null, credit info pending, cycle ended / not started, or skipped (see skipBudget). */
    NO_BUDGET,
    /** Quota is zero and nothing has been spent: there is no daily allowance to show. */
    ZERO_QUOTA,
    /** Quota > 0 and nothing spent (or net refunds): "未消费". */
    UNUSED,
    /** 0 < used < 85% of quota. */
    PARTIAL,
    /** 85% <= used < quota: "接近额度". */
    NEAR,
    /** used == quota (remaining == 0): quota used up, not overdrawn. */
    EXHAUSTED,
    /** used > quota or remaining < 0: "今天已超出" (positive gap; includes negative quota). */
    OVER
}

data class M5BudgetVisual(
    val state: M5BudgetVisualState,
    val known: Boolean,
    /** Engine reference quota (`m6ReferenceQuotaCents`); may be negative when the reference pool is negative. */
    val quotaCents: Long,
    /** Engine today's consumption (`m6TodaySpentCents`); refunds reduce it, can be negative. */
    val usedCents: Long,
    /** Engine today's remaining (`m6TodayRemainingCents`) as supplied (signed; negative when over). */
    val remainingCents: Long,
    /** Positive gap (0 unless [state] == OVER). Equals `-remainingCents` when consistent. */
    val overCents: Long,
    /** Gap as a percentage of the quota, rounded; null when quota <= 0. Minimum 1 when over by > 0. */
    val overPercent: Int?,
    /** Used / quota as a whole percentage (floored), null when quota <= 0. Can exceed 100 when over. */
    val usedPercent: Int?,
    /** 0..1 fill for non-over states (`used / quota`); 1f for OVER; 0f for ZERO_QUOTA / NO_BUDGET. */
    val fillRatio: Float,
    /** OVER: quota / max(used, quota) in 0..1 (0f when quota <= 0). For non-over states: 1f. */
    val quotaRatioInOver: Float,
    /** OVER: 1 - quotaRatioInOver (0f otherwise). */
    val overflowRatio: Float,
    /** OVER: where the quota boundary tick sits on the 0..1 bar; null for other states. */
    val quotaMarkerRatio: Float?,
    /** Current value for a 0..1 progress bar / ProgressBarRangeInfo. */
    val progressValue: Float,
    /** Whether today is over the reference quota (negative remaining). */
    val over: Boolean,
    /** Raw snapshot status used to pick NO_BUDGET copy (null when built from bare values without a status). */
    val status: BudgetStatus?,
    /** M6 title: "今天还能花" / "今天已超出" / "今天已花"(skip) / NO_BUDGET copy. */
    val title: String,
    /** Positive money magnitude with ¥ (gap when over; today's spend when skipped); "—" for NO_BUDGET; "••••" masked. */
    val amountText: String,
    /** "已花 ¥133.60" (signed when net refunds make it negative); masked in privacy variants. */
    val usedText: String,
    /** "参考额度 ¥74.95" (signed when the quota is negative); "参考额度 —" when skipped; masked in privacy variants. */
    val quotaText: String,
    /** "已花 ¥… / 参考额度 ¥…" for known states; "已花 ¥…" when skipped; "" for NO_BUDGET; masked in privacy variants. */
    val subline: String,
    /** Home hero chip: "未消费" / "已用 62%" / "接近额度" / "额度用尽" / "超出额度 78%" / "暂无额度". */
    val stateChip: String,
    /** Compact / state-only label: "未消费" / "已用 62%" / "额度用尽" / "已超出 78%" / "暂无额度". */
    val shortLabel: String,
    /** Full accessibility description, e.g. "今天已超出 ¥58.65，已花 ¥133.60 / 参考额度 ¥74.95，超出额度 78%". */
    val progressStateDescription: String,
    /** True when money amounts were redacted (hidden or state-only variants). */
    val amountsHidden: Boolean = false,
    /** True when the whole budget status is redacted (`hidden()`): draw no fill/marker and show no state/percent. */
    val progressHidden: Boolean = false,
    /** M6: budget is an estimate (credit not confirmed / incomplete, or user picked full-reserve estimate). */
    val estimate: Boolean = false,
    /** M6: credit coverage is partial (unconfirmed / incomplete / legacy data); not a blocking state. */
    val coveragePartial: Boolean = false,
    /** M6: human-readable coverage note (empty when credit is fully confirmed / none). */
    val coverageNote: String = "",
    /** M6: budget was skipped (cycle not set yet): title "今天已花", amount = today's spend, no reference quota. */
    val skipBudget: Boolean = false,
    /** M6: user selected full-reserve estimate (all known credit debt reserved at once). */
    val fullReserve: Boolean = false,
    /** Days left including today (0 when no active budget). */
    val daysLeft: Int = 0,
    /** M6.1: actual due-reserve window in days (= hDays: max(daysLeft, coverage setting, days-to-income)); 0 when no active budget. */
    val coverageDays: Int = 30,
    /** M6.1: window end epochDay (= today + coverageDays); 0 when unknown. */
    val windowEndEpochDay: Long = 0L,
    /** M6.1: human label for the range row, e.g. "未来 30 天 · 至 1月15日"; "全部已知欠款 · 已一次预留" for full reserve; "" for skip/ended. */
    val coverageRangeLabel: String = "",
    /** M6.1: confirmed dues later than the window that are not reserved in this reference quota (0 for full reserve/skip/ended). */
    val futureDueCents: Long = 0L
) {
    /** Lock-screen "仅展示状态": state and usage percent stay, money amounts are masked. */
    fun stateOnly(): M5BudgetVisual {
        if (!known || state == M5BudgetVisualState.NO_BUDGET) return copy(amountsHidden = true, progressHidden = progressHidden)
        val desc = when (state) {
            M5BudgetVisualState.OVER -> "今天已超出" + (overPercent?.let { " $it%" } ?: "") + "，金额已隐藏"
            M5BudgetVisualState.EXHAUSTED -> "今日参考额度已用完，金额已隐藏"
            M5BudgetVisualState.ZERO_QUOTA -> "今日暂无参考额度，金额已隐藏"
            M5BudgetVisualState.UNUSED -> "未消费，金额已隐藏"
            M5BudgetVisualState.NEAR -> "已用 ${usedPercent ?: 0}%，接近额度，金额已隐藏"
            else -> "已用 ${usedPercent ?: 0}%，金额已隐藏"
        }
        return copy(
            amountsHidden = true,
            amountText = "••••",
            usedText = "已花 ••••",
            quotaText = "参考额度 ••••",
            subline = "金额已隐藏 · 解锁查看详情",
            progressStateDescription = desc,
            // 覆盖说明里含“待核差额 ¥x / 窗口外应还 ¥x”等金额，状态展示/隐藏时不下发原文；
            // estimate/coveragePartial 标记保留，供上层显示不含金额的“按已知支出估算/手选全额预留”。
            coverageNote = "",
            futureDueCents = 0L
        )
    }

    /**
     * Global "隐藏金额" / lock-screen "完全隐藏": no amounts, no percentages, no state, no ruler fill.
     * Consumers should render only [amountText] ("••••") / [subline] and skip drawing a progress fill.
     */
    fun hidden(): M5BudgetVisual = copy(
        state = M5BudgetVisualState.NO_BUDGET,
        known = false,
        usedCents = 0L,
        quotaCents = 0L,
        remainingCents = 0L,
        overCents = 0L,
        overPercent = null,
        usedPercent = null,
        fillRatio = 0f,
        quotaRatioInOver = 0f,
        overflowRatio = 0f,
        quotaMarkerRatio = null,
        progressValue = 0f,
        over = false,
        title = "预算状态已隐藏",
        amountText = "••••",
        usedText = "已花 ••••",
        quotaText = "参考额度 ••••",
        subline = "金额已隐藏",
        stateChip = "金额已隐藏",
        shortLabel = "金额已隐藏",
        progressStateDescription = "预算状态已隐藏",
        estimate = false,
        coveragePartial = false,
        coverageNote = "",
        coverageRangeLabel = "",
        futureDueCents = 0L,
        amountsHidden = true,
        progressHidden = true
    )

    companion object {
        /** Budget snapshots usable for a daily plan: ACTIVE (incl. estimated coverage) or ESTIMATED. */
        fun isKnownStatus(status: BudgetStatus?): Boolean =
            status == BudgetStatus.ACTIVE || status == BudgetStatus.ESTIMATED

        /**
         * Build from the engine's [BudgetSnapshot] using M6 fields. Old snapshots built without M6 values are
         * supported (m6 defaults mirror legacy fields). `skipBudget` overrides the snapshot's [BudgetSnapshot.m6SkipBudget]
         * — pass `state.budgetSkipped || budget?.m6SkipBudget == true` from DashboardState so a skip with no snapshot
         * still renders "今天已花".
         */
        fun fromBudget(
            budget: BudgetSnapshot?,
            known: Boolean = isKnownStatus(budget?.status),
            skipBudget: Boolean = budget?.m6SkipBudget == true
        ): M5BudgetVisual {
            if (budget == null) {
                if (skipBudget) return skipVisual(0L)
                return fromValues(0L, 0L, 0L, null, known = false)
            }
            if (skipBudget) return skipVisual(budget.m6TodaySpentCents)
            val estimate = budget.m6Estimate || budget.status == BudgetStatus.ESTIMATED || budget.m6CoveragePartial
            return fromValues(
                planCents = budget.m6ReferenceQuotaCents,
                usedCents = budget.forward?.charge?.today ?: budget.m6TodaySpentCents,
                remainingCents = budget.m6TodayRemainingCents,
                status = budget.status,
                known = known,
                estimate = estimate,
                coverageNote = budget.m6CoverageNote,
                coveragePartial = budget.m6CoveragePartial,
                fullReserve = budget.m6FullReserve,
                daysLeft = budget.daysLeft,
                coverageDays = budget.m6CoverageDays,
                windowEndEpochDay = budget.m6WindowEndEpochDay,
                coverageRangeLabel = if (known) budget.m6CoverageRangeLabel else "",
                futureDueCents = if (known) budget.m6FutureDueCents else 0L
            )
        }

        /** Skipped-budget visual: only today's spend is shown; no reference quota/ruler. */
        private fun skipVisual(todaySpentCents: Long): M5BudgetVisual {
            val used = todaySpentCents
            val spentText = M5Format.yuan(used)
            return M5BudgetVisual(
                state = M5BudgetVisualState.NO_BUDGET,
                known = false,
                quotaCents = 0L,
                usedCents = used,
                remainingCents = 0L,
                overCents = 0L,
                overPercent = null,
                usedPercent = null,
                fillRatio = 0f,
                quotaRatioInOver = 1f,
                overflowRatio = 0f,
                quotaMarkerRatio = null,
                progressValue = 0f,
                over = false,
                status = BudgetStatus.NOT_STARTED,
                title = "今天已花",
                amountText = spentText,
                usedText = "已花 $spentText",
                quotaText = "参考额度 —",
                subline = "已花 $spentText",
                stateChip = "",
                shortLabel = "今天已花",
                progressStateDescription = "今天已花 $spentText，尚未设置参考额度",
                skipBudget = true
            )
        }

        /**
         * Build from raw engine values. `known` defaults to `true` when no status is supplied, otherwise to
         * ACTIVE/ESTIMATED. `remainingCents` should be the engine's remaining (`quota - used`).
         */
        fun fromValues(
            planCents: Long,
            usedCents: Long,
            remainingCents: Long,
            status: BudgetStatus? = null,
            known: Boolean? = null,
            estimate: Boolean = false,
            coverageNote: String = "",
            coveragePartial: Boolean = false,
            fullReserve: Boolean = false,
            daysLeft: Int = 0,
            coverageDays: Int = 30,
            windowEndEpochDay: Long = 0L,
            coverageRangeLabel: String = "",
            futureDueCents: Long = 0L
        ): M5BudgetVisual {
            val isKnown = known ?: if (status == null) true else isKnownStatus(status)
            val quota = planCents
            val used = usedCents
            val remaining = remainingCents

            if (!isKnown) {
                val title = when (status) {
                    BudgetStatus.CYCLE_ENDED -> "当前周期已结束"
                    else -> "信用情况待确认"
                }
                return M5BudgetVisual(
                    state = M5BudgetVisualState.NO_BUDGET,
                    known = false,
                    quotaCents = quota,
                    usedCents = used,
                    remainingCents = remaining,
                    overCents = 0L,
                    overPercent = null,
                    usedPercent = null,
                    fillRatio = 0f,
                    quotaRatioInOver = 1f,
                    overflowRatio = 0f,
                    quotaMarkerRatio = null,
                    progressValue = 0f,
                    over = false,
                    status = status,
                    title = title,
                    amountText = "—",
                    usedText = "已花 —",
                    quotaText = "参考额度 —",
                    subline = "",
                    stateChip = "",
                    shortLabel = title,
                    progressStateDescription = "$title，暂无预算进度",
                    estimate = estimate,
                    coveragePartial = coveragePartial,
                    coverageNote = coverageNote,
                    fullReserve = fullReserve,
                    daysLeft = daysLeft,
                    coverageDays = coverageDays,
                    windowEndEpochDay = windowEndEpochDay,
                    coverageRangeLabel = "",
                    futureDueCents = 0L
                )
            }

            val overByQuota = used > quota
            val overByRemaining = remaining < 0L
            val state = when {
                quota <= 0L && used <= 0L && remaining >= 0L -> M5BudgetVisualState.ZERO_QUOTA
                overByQuota || overByRemaining -> M5BudgetVisualState.OVER
                used <= 0L -> M5BudgetVisualState.UNUSED
                used == quota || remaining == 0L -> M5BudgetVisualState.EXHAUSTED
                used * 100L >= quota * 85L -> M5BudgetVisualState.NEAR
                else -> M5BudgetVisualState.PARTIAL
            }

            val over = state == M5BudgetVisualState.OVER
            val overCents = if (over) maxOf(-remaining, used - quota, 0L) else 0L
            val overPercent: Int? = if (over && quota > 0L) {
                val rounded = ((overCents * 100L + quota / 2L) / quota).toInt()
                if (overCents > 0L) rounded.coerceAtLeast(1) else rounded
            } else null
            val usedPercent: Int? = when {
                quota <= 0L -> null
                used <= 0L -> 0
                else -> ((used * 100L) / quota).toInt()
            }

            val maxCents = if (over) maxOf(used, quota) else quota
            val quotaRatioInOver = if (over) {
                if (maxCents > 0L) quota.coerceIn(0L, maxCents).toFloat() / maxCents.toFloat() else 0f
            } else 1f
            val overflowRatio = if (over) (1f - quotaRatioInOver).coerceIn(0f, 1f) else 0f
            val markerRatio = if (over) quotaRatioInOver else null

            val fillRatio = when (state) {
                M5BudgetVisualState.OVER, M5BudgetVisualState.EXHAUSTED -> 1f
                M5BudgetVisualState.PARTIAL, M5BudgetVisualState.NEAR ->
                    if (quota > 0L) (used.toDouble() / quota.toDouble()).coerceIn(0.0, 1.0).toFloat() else 0f
                else -> 0f
            }
            val progressValue = when (state) {
                M5BudgetVisualState.OVER -> 1f
                M5BudgetVisualState.EXHAUSTED -> 1f
                M5BudgetVisualState.PARTIAL, M5BudgetVisualState.NEAR -> fillRatio
                else -> 0f
            }

            val usedText = "已花 " + if (used < 0L) M5Format.signedMoney(used) else M5Format.yuan(used)
            val quotaText = "参考额度 " + if (quota < 0L) M5Format.signedMoney(quota) else M5Format.yuan(quota)
            val subline = "$usedText / $quotaText"

            // M6: only two budget titles — "今天还能花" and "今天已超出" (skip's "今天已花" is handled by skipVisual).
            val title = if (over) "今天已超出" else "今天还能花"

            val amountText = when (state) {
                M5BudgetVisualState.OVER -> M5Format.yuan(overCents)
                M5BudgetVisualState.NO_BUDGET -> "—"
                else -> M5Format.yuan(remaining.coerceAtLeast(0L))
            }

            val stateChip = when (state) {
                M5BudgetVisualState.ZERO_QUOTA -> "暂无额度"
                M5BudgetVisualState.UNUSED -> "未消费"
                M5BudgetVisualState.PARTIAL -> "已用 ${usedPercent ?: 0}%"
                M5BudgetVisualState.NEAR -> "接近额度"
                M5BudgetVisualState.EXHAUSTED -> "额度用尽"
                M5BudgetVisualState.OVER -> overPercent?.let { "超出额度 $it%" } ?: "超出额度"
                M5BudgetVisualState.NO_BUDGET -> ""
            }
            val shortLabel = when (state) {
                M5BudgetVisualState.ZERO_QUOTA -> "暂无额度"
                M5BudgetVisualState.UNUSED -> "未消费"
                M5BudgetVisualState.PARTIAL -> "已用 ${usedPercent ?: 0}%"
                M5BudgetVisualState.NEAR -> "已用 ${usedPercent ?: 0}%"
                M5BudgetVisualState.EXHAUSTED -> "额度用尽"
                M5BudgetVisualState.OVER -> overPercent?.let { "已超出 $it%" } ?: "已超出"
                M5BudgetVisualState.NO_BUDGET -> title
            }

            val progressStateDescription = when (state) {
                M5BudgetVisualState.ZERO_QUOTA -> "今日暂无参考额度，$subline"
                M5BudgetVisualState.UNUSED -> "今天还能花 $amountText，$subline"
                M5BudgetVisualState.PARTIAL -> "已用 ${usedPercent ?: 0}%，$subline，今天还能花 $amountText"
                M5BudgetVisualState.NEAR -> "已用 ${usedPercent ?: 0}%，接近额度，$subline，今天还能花 $amountText"
                M5BudgetVisualState.EXHAUSTED -> "今日参考额度已用完，$subline"
                M5BudgetVisualState.OVER ->
                    "今天已超出 $amountText，$subline" + (overPercent?.let { "，超出额度 $it%" } ?: "")
                M5BudgetVisualState.NO_BUDGET -> "$title，暂无预算进度"
            }

            return M5BudgetVisual(
                state = state,
                known = true,
                quotaCents = quota,
                usedCents = used,
                remainingCents = remaining,
                overCents = overCents,
                overPercent = overPercent,
                usedPercent = usedPercent,
                fillRatio = fillRatio,
                quotaRatioInOver = quotaRatioInOver,
                overflowRatio = overflowRatio,
                quotaMarkerRatio = markerRatio,
                progressValue = progressValue,
                over = over,
                status = status,
                title = title,
                amountText = amountText,
                usedText = usedText,
                quotaText = quotaText,
                subline = subline,
                stateChip = stateChip,
                shortLabel = shortLabel,
                progressStateDescription = progressStateDescription,
                estimate = estimate,
                coveragePartial = coveragePartial,
                coverageNote = coverageNote,
                fullReserve = fullReserve,
                daysLeft = daysLeft,
                coverageDays = coverageDays,
                windowEndEpochDay = windowEndEpochDay,
                coverageRangeLabel = coverageRangeLabel,
                futureDueCents = futureDueCents
            )
        }
    }
}
