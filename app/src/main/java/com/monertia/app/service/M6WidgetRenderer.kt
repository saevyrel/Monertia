package com.monertia.app.service

import android.app.PendingIntent
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.PathParser
import com.monertia.app.R
import com.monertia.app.data.DashboardState
import com.monertia.app.ui.m5.M5BudgetVisual
import com.monertia.app.ui.m5.M5BudgetVisualState
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.m5Dues
import com.monertia.app.ui.m5.theme.M5Colors
import com.monertia.app.ui.m5.theme.M5Mode
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.app.ui.m5.theme.m5Colors
import com.monertia.core.model.BudgetStatus
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * M6 native home-screen widget renderer (0.6.1).
 *
 * The 0.6.0 widgets were a single `ImageView` with `scaleType="fitXY"` showing a whole-card Canvas bitmap
 * rendered at a logical size. Launchers report/allocate a different aspect (a real vivo 4×2 is wider and
 * shorter than 300×150dp; 2×2 squares differ too), so the bitmap was stretched and every glyph was squashed
 * flat. This renderer replaces that with **native RemoteViews**:
 *
 * - every text is a real `TextView` (`setTextViewText` / `setTextViewTextSize` / `setTextColor`), so system
 *   fonts render at their natural proportions and are never scaled by a bitmap;
 * - the card background is a themed rounded-gradient drawable (`m6_widget_bg_*`, 6 themes × light/dark),
 *   selected with `setInt(root, "setBackgroundResource", resId)`;
 * - the brand M mark is a small tinted bitmap drawn at exact px, and the only other bitmap is the small
 *   progress bar (rounded track + fill + over marker) at exact px — no text is ever rasterised;
 * - layout adapts to the **actual** widget size from AppWidget options: Today has tall / normal / compact /
 *   mini variants (foot and brand wordmark drop out when short, hero size fits the width); 2×2 cards scale
 *   their type/padding with the square size. Nothing is a fixed-aspect whole-card image.
 *
 * Semantics (display-only, same source of truth as Home/Live):
 * - Today consumes [M5BudgetVisual] (`ui/m5/M5BudgetVisual.kt`, budget-ui): true fill ratio, OVER geometry
 *   (quota boundary marker + overflow region), title "今日已超支" + positive over amount + "超出额度 N%",
 *   EXHAUSTED/NEAR/ZERO_QUOTA/UNUSED honest states, used / quota row. Foot = runway days or observation
 *   progress ("观察 2/3 天 · 还差 1 天可估算").
 * - Runway: known → "N 天" + "至 M月D日 · 剩 K 天" with a runway/cycle-remaining bar; insufficient
 *   observation → "观察 2/3 天" + "再记 1 天可估算" + spend-day progress toward 3; zero/negative cash spend
 *   and aPlan <= 0 → honest short states ("暂无现金消费" / "净支出为负" / "资金不足").
 * - Credit: q or estimated reserve (qBudgetCents when ESTIMATED), "按欠款估算" when estimated, nearest real
 *   due "MM.dd 产品名" (overdue prefixed with "已逾期"), "¥0 / 近期没有应还", "待确认" when unknown.
 * - Privacy: `state.hideAmounts` → "••••" + "点按查看"; no amount, percent, fill, used/quota, due product,
 *   date or runway is rendered or put into the content description.
 * - Refresh triggers are unchanged (BudgetUpdates/dashboard, NotificationCenter.refreshAll from prefs/theme,
 *   Boot/Rollover/Capture/Sms, onAppWidgetOptionsChanged on resize, 30-minute fallback); static surfaces,
 *   no animation. Deep links unchanged (M5Links): Today→today, Runway→runway, Credit→credit.
 */
internal object M6WidgetRenderer {

    // ------------------------------------------------------------------ shared display geometry

    /** Rounded bar geometry, expressed as 0..1 fractions of the track. */
    internal data class WidgetBar(
        /** Fill of the whole bar for non-over states (UNUSED = 0f). */
        val fill: Float = 0f,
        /** OVER: the quota boundary (0..1) where the normal region ends and the overflow region begins. */
        val overMarker: Float? = null,
        /** Fill colour family: normal ink, warning (NEAR / EXHAUSTED), or over (ink + danger). */
        val warn: Boolean = false,
        val over: Boolean = false
    )

    internal data class TodayWidgetSpec(
        val eyebrow: String,
        val chip: String?,
        /** "¥" when the amount is a currency figure; null for phrases / masked / empty states. */
        val currency: String?,
        /** Digits only when [currency] != null, otherwise the full phrase / mask ("••••", "周期已结束", "待确认"). */
        val amount: String,
        val over: Boolean,
        val used: String?,
        val quota: String?,
        val bar: WidgetBar?,
        /** Runway days / observation progress (tall variant only). */
        val foot: String?,
        /** "点按查看详情" for masked / ended / unknown states (always visible). */
        val hint: String?,
        val description: String,
        /** Stable state id for tests / diagnostics. */
        val state: String
    )

    internal data class RunwayWidgetSpec(
        val eyebrow: String = "预计可用",
        val amount: String,
        /** "天" when the big line is a day count; null for phrases / masked states. */
        val unit: String?,
        val bar: WidgetBar?,
        val sub: String,
        val description: String,
        val state: String
    )

    internal enum class SubTone { NORMAL, WARN, DANGER }

    internal data class CreditWidgetSpec(
        val eyebrow: String = "近期应还",
        val currency: String?,
        val amount: String,
        val sub: String,
        val subTone: SubTone = SubTone.NORMAL,
        val description: String,
        val state: String
    )

    // ------------------------------------------------------------------ theme resolution

    /** Resolves the current M5 appearance off-composition (persisted prefs + system uiMode). */
    fun resolveDark(context: Context): Boolean {
        M5Prefs.init(context)
        return when (M5Prefs.mode) {
            M5Mode.LIGHT -> false
            M5Mode.DARK -> true
            M5Mode.SYSTEM ->
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
        }
    }

    fun colors(context: Context): M5Colors {
        M5Prefs.init(context)
        return m5Colors(M5Prefs.themeIndex, resolveDark(context))
    }

    // ------------------------------------------------------------------ pure copy models (display only)

    /** "观察 N/3 天" progress on the spend-day requirement (the engine needs 3 spend days to estimate). */
    private fun spendDaysFromNote(note: String): Int? =
        Regex("(\\d+)\\s*天有").find(note)?.groupValues?.getOrNull(1)?.toIntOrNull()

    internal fun runwayFoot(state: DashboardState, today: Long = M5Format.epochDay()): String? {
        val b = state.budget ?: return null
        if (!M5BudgetVisual.isKnownStatus(b.status)) return null
        if (b.runwayFundsCents <= 0L) return "资金不足，暂不估算"
        val runway = b.runwayDays
        if (runway != null) {
            if (runway <= 0) return "预计可用不足 1 天 · 仅够今天"
            val end = b.runwayToEpochDay ?: (today + runway - 1L)
            return "预计可用 $runway 天 · 至 ${M5Format.shortDate(end)}"
        }
        val note = b.runwayNote
        val spend = spendDaysFromNote(note)
        return when {
            note.contains("没有现金") -> "观察 0/3 天 · 暂无现金消费"
            note.contains("净支出为负") -> "现金净支出为负 · 暂不估算"
            spend != null && spend < 3 -> "观察 $spend/3 天 · 还差 ${3 - spend} 天可估算"
            else -> "观察数据不足 · 继续记录后估算"
        }
    }

    private fun money(cents: Long): String =
        if (cents < 0L) M5Format.signedMoney(cents) else M5Format.yuan(cents)

    /**
     * Today copy (M6). State / cents come from [M6LiveCopy.visual], i.e. the engine's `m6*` fields — the same
     * source as Home / Live: "今天还能花 ¥67.50" + "今日已花 ¥32.50" / "参考额度 ¥100.00" / "剩 15 天";
     * over → "今天已超出" + positive over amount + "超出额度 78%"; skipped budget → "今天已花 ¥32.50" with
     * only the known spent row; estimate → "按已知支出估算" chip; hidden → "今日账本已更新" + "••••" + hint.
     * Only the widget's compact phrasing (chip, foot) and privacy override live here.
     */
    internal fun todaySpec(state: DashboardState, today: Long = M5Format.epochDay()): TodayWidgetSpec {
        if (state.hideAmounts) {
            return TodayWidgetSpec(
                eyebrow = "今日账本已更新",
                chip = null,
                currency = null,
                amount = "••••",
                over = false,
                used = null,
                quota = null,
                bar = null,
                foot = null,
                hint = "点按查看详情",
                description = "Monertia 今日：今日账本已更新，点按查看详情",
                state = "HIDDEN"
            )
        }
        val v = M6LiveCopy.visual(state)
        if (v.state == M6LiveCopy.State.NOT_READY) {
            return TodayWidgetSpec(
                eyebrow = "今日账本",
                chip = null,
                currency = null,
                amount = "待确认",
                over = false,
                used = null,
                quota = null,
                bar = null,
                foot = null,
                hint = "点按查看详情",
                description = "Monertia 今日：今日账本待更新，点按查看详情",
                state = "UNKNOWN"
            )
        }
        if (v.state == M6LiveCopy.State.ENDED) {
            return TodayWidgetSpec(
                eyebrow = "预算周期",
                chip = null,
                currency = null,
                amount = "已结束",
                over = false,
                used = null,
                quota = null,
                bar = null,
                foot = null,
                hint = "点按查看今日明细",
                description = "Monertia 今日：预算周期已结束，点按查看今日明细",
                state = "ENDED"
            )
        }
        if (v.state == M6LiveCopy.State.SKIP) {
            val spent = v.todaySpentCents
            val negative = spent < 0L
            val spentText = money(spent)
            return TodayWidgetSpec(
                eyebrow = "今天已花",
                chip = null,
                currency = if (negative) "−¥" else "¥",
                amount = M5Format.yuan(if (negative) -spent else spent).removePrefix("¥"),
                over = false,
                used = "今日已花 $spentText",
                quota = null,
                bar = null,
                foot = "点按查看今日明细",
                hint = null,
                description = "Monertia 今日：今天已花 $spentText，点按查看今日明细",
                state = "SKIP"
            )
        }

        val spent = v.todaySpentCents
        val quota = v.referenceQuotaCents
        val days = v.daysLeft?.takeIf { it > 0 }
        val bar = when (v.state) {
            // ZERO_QUOTA / UNUSED keep a visible empty track (no fake full bar); hide/skip drop the bar.
            M6LiveCopy.State.ZERO_QUOTA -> WidgetBar(fill = 0f)
            M6LiveCopy.State.OVER -> WidgetBar(fill = 1f, overMarker = v.overMarkerRatio, over = true)
            M6LiveCopy.State.EXHAUSTED -> WidgetBar(fill = 1f, warn = true, overMarker = 1f)
            M6LiveCopy.State.NEAR -> WidgetBar(fill = v.fillRatio, warn = true)
            M6LiveCopy.State.PARTIAL -> WidgetBar(fill = v.fillRatio)
            M6LiveCopy.State.UNUSED -> WidgetBar(fill = 0f)
            else -> null
        }
        val overText = v.overPercent?.takeIf { it > 0 }?.let { "超出额度 $it%" } ?: "已超出参考额度"
        val estimate = v.estimate
        val chip: String? = when {
            estimate -> "按已知支出估算"
            v.state == M6LiveCopy.State.OVER -> overText
            v.state == M6LiveCopy.State.EXHAUSTED -> "额度用尽"
            v.state == M6LiveCopy.State.ZERO_QUOTA -> "暂无额度"
            v.state == M6LiveCopy.State.UNUSED -> "未消费"
            v.state == M6LiveCopy.State.PARTIAL || v.state == M6LiveCopy.State.NEAR ->
                "已用 ${v.usedPercent ?: 0}%"
            else -> null
        }
        val remainingText = v.todayRemainingCents.coerceAtLeast(0L)
        val over: Boolean
        val currency: String
        val digits: String
        when (v.state) {
            M6LiveCopy.State.OVER -> {
                over = true
                currency = "¥"
                digits = M5Format.yuan(v.overCents).removePrefix("¥")
            }
            M6LiveCopy.State.EXHAUSTED, M6LiveCopy.State.ZERO_QUOTA -> {
                over = false
                currency = "¥"
                digits = M5Format.yuan(0L).removePrefix("¥")
            }
            else -> {
                over = false
                currency = "¥"
                digits = M5Format.yuan(remainingText).removePrefix("¥")
            }
        }
        // Estimate states already use the chip for the label; the state/over wording moves to the foot row
        // (e.g. "按已知支出估算" + foot "超出额度 78% · 剩 15 天"). Non-estimate states keep the chip and foot
        // just carries "剩 N 天".
        val stateNote: String? = if (!estimate) null else when (v.state) {
            M6LiveCopy.State.OVER -> overText
            M6LiveCopy.State.EXHAUSTED -> "额度用尽"
            M6LiveCopy.State.ZERO_QUOTA -> "暂无额度"
            else -> null
        }
        val foot: String? = listOfNotNull(stateNote, days?.let { "剩 $it 天" })
            .joinToString(" · ")
            .takeIf { it.isNotBlank() }
        val usedText = (if (v.distributed) "今日承担 " else "今日已花 ") + money(spent)
        val quotaText = "参考额度 ${money(quota)}"
        val desc = buildString {
            append("Monertia 今日：")
            append(
                when (v.state) {
                    M6LiveCopy.State.OVER ->
                        "今天已超出 ${money(v.overCents)}，$usedText，$quotaText，$overText"
                    M6LiveCopy.State.EXHAUSTED -> "今天还能花 ¥0.00，今日额度已用完，$usedText，$quotaText"
                    M6LiveCopy.State.ZERO_QUOTA -> "今天还能花 ¥0.00，今日暂无额度，$usedText，$quotaText"
                    else -> "今天还能花 ${M5Format.yuan(remainingText)}，$usedText，$quotaText"
                }
            )
            if (estimate) append("，按已知支出估算")
            if (days != null) append("，剩 $days 天")
            append("，点按查看今日明细")
        }
        val stateName = when (v.state) {
            M6LiveCopy.State.OVER -> "OVER"
            M6LiveCopy.State.EXHAUSTED -> "EXHAUSTED"
            M6LiveCopy.State.ZERO_QUOTA -> "ZERO_QUOTA"
            M6LiveCopy.State.UNUSED -> "UNUSED"
            M6LiveCopy.State.NEAR -> "NEAR"
            M6LiveCopy.State.PARTIAL -> "PARTIAL"
            else -> "UNKNOWN"
        }
        return TodayWidgetSpec(
            // Titles mirror M5BudgetVisual's M6 titles: 今天还能花 / 今天已超出 / 今天已花; the quota-used-up and
            // no-allowance states are called out by the chip (额度用尽 / 暂无额度) and the description.
            eyebrow = if (v.state == M6LiveCopy.State.OVER) "今天已超出" else "今天还能花",
            chip = chip,
            currency = currency,
            amount = digits,
            over = over,
            used = usedText,
            quota = quotaText,
            bar = bar,
            foot = foot,
            hint = null,
            description = desc,
            state = stateName
        )
    }

    internal fun runwaySpec(state: DashboardState, today: Long = M5Format.epochDay()): RunwayWidgetSpec {
        if (state.hideAmounts) {
            return RunwayWidgetSpec(
                amount = "••••",
                unit = null,
                bar = null,
                sub = "点按查看",
                description = "Monertia 预计可用：金额已隐藏，点按查看",
                state = "HIDDEN"
            )
        }
        val b = state.budget
        if (b == null || !M5BudgetVisual.isKnownStatus(b.status)) {
            return RunwayWidgetSpec(
                amount = "待确认",
                unit = null,
                bar = null,
                sub = "确认后按真实数据估算",
                description = "Monertia 预计可用：待确认，确认后按真实数据估算",
                state = "UNKNOWN"
            )
        }
        if (b.runwayFundsCents <= 0L) {
            return RunwayWidgetSpec(
                amount = "资金不足",
                unit = null,
                bar = null,
                sub = "先处理应还/固定支出",
                description = "Monertia 预计可用：资金不足，先处理应还/固定支出",
                state = "NO_FUNDS"
            )
        }
        val runway = b.runwayDays
        if (runway == null) {
            val note = b.runwayNote
            val spend = spendDaysFromNote(note)
            return when {
                note.contains("没有现金") -> RunwayWidgetSpec(
                    amount = "暂无现金消费",
                    unit = null,
                    bar = WidgetBar(fill = 0f),
                    sub = "至少 3 天现金消费",
                    description = "Monertia 预计可用：暂无现金消费，至少 3 天现金消费后估算",
                    state = "NO_CASH"
                )
                note.contains("净支出为负") -> RunwayWidgetSpec(
                    amount = "净支出为负",
                    unit = null,
                    bar = null,
                    sub = "退款多于消费，暂不估算",
                    description = "Monertia 预计可用：现金净支出为负，退款多于消费，暂不估算",
                    state = "NEGATIVE"
                )
                spend != null && spend < 3 -> RunwayWidgetSpec(
                    amount = "观察 $spend/3 天",
                    unit = null,
                    bar = WidgetBar(fill = spend / 3f),
                    sub = "再记 ${3 - spend} 天可估算",
                    description = "Monertia 预计可用：观察 $spend/3 天，再记 ${3 - spend} 天可估算",
                    state = "OBSERVING"
                )
                else -> RunwayWidgetSpec(
                    amount = "数据不足",
                    unit = null,
                    bar = null,
                    sub = "继续记录后估算",
                    description = "Monertia 预计可用：数据不足，继续记录后估算",
                    state = "INSUFFICIENT"
                )
            }
        }
        if (runway <= 0) {
            return RunwayWidgetSpec(
                amount = "不足 1",
                unit = "天",
                bar = WidgetBar(fill = 0f),
                sub = "仅够今天",
                description = "Monertia 预计可用：不足 1 天，仅够今天",
                state = "LOW"
            )
        }
        val end = b.runwayToEpochDay ?: (today + runway - 1L)
        val endText = M5Format.shortDate(end)
        val daysLeft = b.daysLeft
        val sub = if (daysLeft > 0) "至 $endText · 剩 $daysLeft 天" else "至 $endText"
        val ratio = if (daysLeft > 0) (runway.toFloat() / maxOf(runway, daysLeft).toFloat()).coerceIn(0f, 1f) else 1f
        return RunwayWidgetSpec(
            amount = runway.toString(),
            unit = "天",
            bar = WidgetBar(fill = ratio),
            sub = sub,
            description = "Monertia 预计可用：$runway 天，至 $endText" + if (daysLeft > 0) "，周期剩 $daysLeft 天" else "",
            state = "KNOWN"
        )
    }

    internal fun creditSpec(state: DashboardState, today: Long = M5Format.epochDay()): CreditWidgetSpec {
        if (state.hideAmounts) {
            return CreditWidgetSpec(
                currency = null,
                amount = "••••",
                sub = "点按查看",
                description = "Monertia 近期应还：金额已隐藏，点按查看",
                state = "HIDDEN"
            )
        }
        val dues = m5Dues(state)
        val status = state.budget?.status
        val estimated = status == BudgetStatus.ESTIMATED
        // Estimated mode reserves the known debt total (qBudgetCents), matching Home/Credit/Plan.
        val q = if (estimated) (state.budget?.qBudgetCents ?: 0L)
        else (state.credit?.totals?.qEffCents ?: state.budget?.qEffCents ?: 0L)
        val creditKnown = status == BudgetStatus.ACTIVE || status == BudgetStatus.ESTIMATED ||
            status == BudgetStatus.CYCLE_ENDED || dues.isNotEmpty()
        if (!creditKnown) {
            return CreditWidgetSpec(
                currency = null,
                amount = "待确认",
                sub = "点按查看",
                description = "Monertia 近期应还：待确认，点按查看",
                state = "UNKNOWN"
            )
        }
        if (q <= 0L && dues.isEmpty()) {
            return CreditWidgetSpec(
                currency = "¥",
                amount = "0",
                sub = "近期没有应还",
                description = "Monertia 近期应还：¥0，近期没有应还",
                state = "ZERO"
            )
        }
        val nearest = dues.firstOrNull()
        val overdue = nearest?.overdue == true || (nearest != null && nearest.dueEpochDay < today)
        val amountText = M5Format.yuanNoDecimals(q.coerceAtLeast(0L))
        val digits = amountText.removePrefix("¥")
        val sub: String
        val tone: SubTone
        if (nearest != null) {
            val dueText = "${M5Format.monthDay(nearest.dueEpochDay)} ${nearest.productName}"
            if (overdue) {
                sub = "已逾期 · $dueText"
                tone = SubTone.DANGER
            } else {
                sub = dueText
                tone = SubTone.NORMAL
            }
        } else if (estimated) {
            sub = "按欠款估算"
            tone = SubTone.WARN
        } else {
            sub = "点按查看"
            tone = SubTone.NORMAL
        }
        return CreditWidgetSpec(
            currency = "¥",
            amount = digits,
            sub = sub,
            subTone = tone,
            description = "Monertia 近期应还：$amountText，$sub",
            state = if (overdue) "OVERDUE" else if (estimated && nearest == null) "ESTIMATED" else "KNOWN"
        )
    }

    // ------------------------------------------------------------------ background / colour resources

    // M6 Today widget = brand navy card (icon-C navy) in both light and dark appearance, mirroring
    // system.png: deep navy gradient, white M mark + hero amount, theme pastel accent (青柠绿 -> lime).
    private val TODAY_NAVY_LIGHT = R.drawable.m6_widget_bg_today_navy
    private val TODAY_NAVY_DARK = R.drawable.m6_widget_bg_today_navy_dark
    private val RUNWAY_LIGHT = intArrayOf(
        R.drawable.m6_widget_bg_runway_light_0, R.drawable.m6_widget_bg_runway_light_1,
        R.drawable.m6_widget_bg_runway_light_2, R.drawable.m6_widget_bg_runway_light_3,
        R.drawable.m6_widget_bg_runway_light_4, R.drawable.m6_widget_bg_runway_light_5
    )
    private val RUNWAY_DARK = intArrayOf(
        R.drawable.m6_widget_bg_runway_dark_0, R.drawable.m6_widget_bg_runway_dark_1,
        R.drawable.m6_widget_bg_runway_dark_2, R.drawable.m6_widget_bg_runway_dark_3,
        R.drawable.m6_widget_bg_runway_dark_4, R.drawable.m6_widget_bg_runway_dark_5
    )
    private val CREDIT_LIGHT = intArrayOf(
        R.drawable.m6_widget_bg_credit_light_0, R.drawable.m6_widget_bg_credit_light_1,
        R.drawable.m6_widget_bg_credit_light_2, R.drawable.m6_widget_bg_credit_light_3,
        R.drawable.m6_widget_bg_credit_light_4, R.drawable.m6_widget_bg_credit_light_5
    )
    private val CREDIT_DARK = intArrayOf(
        R.drawable.m6_widget_bg_credit_dark_0, R.drawable.m6_widget_bg_credit_dark_1,
        R.drawable.m6_widget_bg_credit_dark_2, R.drawable.m6_widget_bg_credit_dark_3,
        R.drawable.m6_widget_bg_credit_dark_4, R.drawable.m6_widget_bg_credit_dark_5
    )

    private fun pick(light: IntArray, dark: IntArray, colors: M5Colors): Int {
        val i = colors.themeIndex.coerceIn(0, light.lastIndex)
        return if (colors.dark) dark[i] else light[i]
    }

    // ------------------------------------------------------------------ public rendering entry points

    fun renderToday(
        context: Context,
        state: DashboardState,
        colors: M5Colors,
        widthDp: Float,
        heightDp: Float,
        click: PendingIntent
    ): RemoteViews {
        val spec = todaySpec(state)
        val dm = context.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val scaled = dm.scaledDensity.coerceAtLeast(1f)
        val w = widthDp.coerceIn(120f, 640f)
        val h = heightDp.coerceIn(84f, 460f)

        // Height variants: XL (tall resized card, e.g. 4×3 ≈ 300dp), TALL (4×2 on Pixel ≈ 197dp),
        // NORMAL (~128–159dp), COMPACT (~112–127dp) and MINI (~102dp vivo 4×2 / minResize 96dp).
        // Only TALL+ shows the foot row; the brand wordmark/time drop out before the hero does.
        val xl = h >= 240f
        val tall = h >= 160f
        val normal = h >= 128f
        val compact = h >= 112f
        val padH = when {
            xl -> 22f
            tall -> 18f
            normal -> 17f
            compact -> 15f
            else -> 13f
        }
        val padV = when {
            xl -> 24f
            tall -> 16f
            normal -> 12f
            compact -> 8f
            else -> 5f
        }
        val heroSp = when {
            xl -> 58f
            tall -> 44f
            normal -> 35f
            compact -> 30f
            else -> 26f
        }
        val eyebrowSp = when {
            xl -> 15.5f
            tall -> 13.5f
            normal -> 12.5f
            compact -> 12f
            else -> 11.5f
        }
        val chipSp = when {
            xl -> 13f
            tall -> 11.5f
            normal -> 11f
            compact -> 10.5f
            else -> 10f
        }
        val metaSp = when {
            xl -> 14f
            tall -> 12.5f
            normal -> 11.5f
            compact -> 11f
            else -> 10.5f
        }
        val footSp = when {
            xl -> 13f
            tall -> 12f
            normal -> 11.5f
            compact -> 11f
            else -> 10.5f
        }
        val timeSp = if (xl) 11.5f else 11f
        val curSp = when {
            xl -> 28f
            tall -> 21f
            normal -> 18f
            compact -> 15.5f
            else -> 14f
        }
        val showTime = xl || tall || normal
        val showFoot = spec.hint != null || (tall && spec.foot != null)

        val contentW = (w - padH * 2f).coerceAtLeast(40f)
        // M6 brand navy card: deep navy gradient (icon-C navy) in both light and dark appearance; the theme's
        // dark-palette pastel accent (青柠绿 -> lime) and a white hero amount keep every theme readable on navy.
        val card = if (colors.dark) colors else m5Colors(colors.themeIndex, true)
        val navy = if (colors.dark) TODAY_NAVY_DARK else TODAY_NAVY_LIGHT
        val white = 0xFFFFFFFF.toInt()
        val accent = card.heroInk.toArgb()
        val label = card.heroLabel.toArgb()
        val overInk = card.overInk.toArgb()
        val titleColor = if (spec.over) overInk else accent
        val amountColor = if (spec.over) overInk else white
        val chipColor = withAlpha(white, 0.92f)

        val views = RemoteViews(context.packageName, R.layout.widget_today)
        views.setInt(R.id.widget_root, "setBackgroundResource", navy)
        views.setViewPadding(
            R.id.widget_content,
            dp(padH, density), dp(padV, density), dp(padH, density), dp(padV, density)
        )
        // Brand row
        views.setImageViewBitmap(R.id.brand_mark, markBitmap(14f, white, density))
        views.setViewVisibility(R.id.brand_time, if (showTime) View.VISIBLE else View.GONE)
        if (showTime) {
            val now = if (state.loadedAt > 0L) state.loadedAt else System.currentTimeMillis()
            views.setTextViewText(R.id.brand_time, M5Format.time(now))
            views.setTextViewTextSize(R.id.brand_time, TypedValue.COMPLEX_UNIT_SP, timeSp)
            views.setTextColor(R.id.brand_time, withAlpha(white, 0.78f))
        }

        // Eyebrow + state chip (fit together when the card is narrow)
        val chip = spec.chip
        val (eyeSize, chipSize) = fitPair(
            spec.eyebrow, chip ?: "", contentW - 8f, eyebrowSp, chipSp,
            minSp = 9.5f, boldLeft = true, boldRight = false,
            scaled = scaled, density = density
        )
        views.setTextViewText(R.id.tv_eyebrow, spec.eyebrow)
        views.setTextViewTextSize(R.id.tv_eyebrow, TypedValue.COMPLEX_UNIT_SP, eyeSize)
        views.setTextColor(R.id.tv_eyebrow, titleColor)
        if (chip != null) {
            views.setViewVisibility(R.id.tv_state, View.VISIBLE)
            views.setTextViewText(R.id.tv_state, chip)
            views.setTextViewTextSize(R.id.tv_state, TypedValue.COMPLEX_UNIT_SP, chipSize)
            views.setTextColor(R.id.tv_state, chipColor)
        } else {
            views.setViewVisibility(R.id.tv_state, View.GONE)
            views.setTextViewText(R.id.tv_state, "")
        }

        // Hero amount
        if (spec.currency != null) {
            val curWidth = textWidthDp(spec.currency, curSp, bold = true, scaled = scaled, density = density)
            val avail = (contentW - curWidth - 3f - 2f).coerceAtLeast(24f)
            val amountSp = fitSp(
                spec.amount, avail, heroSp, minSp = 16f, bold = true,
                letterSpacing = -0.025f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_currency, View.VISIBLE)
            views.setTextViewText(R.id.tv_currency, spec.currency)
            views.setTextViewTextSize(R.id.tv_currency, TypedValue.COMPLEX_UNIT_SP, curSp)
            views.setTextColor(R.id.tv_currency, amountColor)
            views.setTextViewText(R.id.tv_amount, spec.amount)
            views.setTextViewTextSize(R.id.tv_amount, TypedValue.COMPLEX_UNIT_SP, amountSp)
            views.setTextColor(R.id.tv_amount, amountColor)
        } else {
            // Phrase / mask / empty state: no currency sign; phrase size adapts to the state and width.
            val phraseSp = when {
                spec.state == "HIDDEN" -> heroSp * 0.82f
                else -> when {
                    xl -> 36f
                    tall -> 29f
                    normal -> 27f
                    compact -> 23f
                    else -> 20f
                }
            }
            val amountSp = fitSp(
                spec.amount, contentW, phraseSp, minSp = 13f, bold = true,
                letterSpacing = -0.015f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_currency, View.GONE)
            views.setTextViewText(R.id.tv_currency, "")
            views.setTextViewText(R.id.tv_amount, spec.amount)
            views.setTextViewTextSize(R.id.tv_amount, TypedValue.COMPLEX_UNIT_SP, amountSp)
            views.setTextColor(R.id.tv_amount, amountColor)
        }

        // Progress bar (small ImageView bitmap at exact px) — never a text bitmap.
        val bar = spec.bar
        if (bar != null && spec.currency != null) {
            val barW = contentW * density
            val barH = 6f * density
            // Budget bar on the navy card: track = white @24%, fill = theme accent (lime on 青柠绿),
            // NEAR/EXHAUSTED = warning, OVER = accent up to the quota tick + overInk beyond it, white tick.
            val track = withAlpha(white, 0.24f)
            val fillColor = if (bar.over) accent else if (bar.warn) card.warning.toArgb() else accent
            val overColor = overInk
            val markerColor = white
            val bitmap = barBitmap(barW, barH, bar, track, fillColor, overColor, markerColor, density)
            views.setViewVisibility(R.id.bar, View.VISIBLE)
            views.setImageViewBitmap(R.id.bar, bitmap)
        } else {
            views.setViewVisibility(R.id.bar, View.GONE)
        }

        // Secondary row: 今日已花 / 参考额度 (skip has only the known spent row; hidden/ended/unknown have none).
        val used = spec.used
        val quota = spec.quota
        if (used != null) {
            val right = quota.orEmpty()
            val (uSize, qSize) = fitPair(
                used, right, contentW - 8f, metaSp, metaSp,
                minSp = 8.5f, boldLeft = false, boldRight = false,
                scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.row_meta, View.VISIBLE)
            views.setTextViewText(R.id.tv_used, used)
            views.setTextViewTextSize(R.id.tv_used, TypedValue.COMPLEX_UNIT_SP, uSize)
            views.setTextColor(R.id.tv_used, withAlpha(accent, 0.96f))
            if (quota != null) {
                views.setViewVisibility(R.id.tv_quota, View.VISIBLE)
                views.setTextViewText(R.id.tv_quota, quota)
                views.setTextViewTextSize(R.id.tv_quota, TypedValue.COMPLEX_UNIT_SP, qSize)
                views.setTextColor(R.id.tv_quota, withAlpha(label, 0.92f))
            } else {
                views.setViewVisibility(R.id.tv_quota, View.GONE)
                views.setTextViewText(R.id.tv_quota, "")
            }
        } else {
            views.setViewVisibility(R.id.row_meta, View.GONE)
            views.setTextViewText(R.id.tv_used, "")
            views.setTextViewText(R.id.tv_quota, "")
        }

        // Foot / hint
        val footText = spec.hint ?: spec.foot
        if (showFoot && !footText.isNullOrBlank()) {
            val size = fitSp(
                footText, contentW, footSp, minSp = 9f, bold = false,
                letterSpacing = 0f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_foot, View.VISIBLE)
            views.setTextViewText(R.id.tv_foot, footText)
            views.setTextViewTextSize(R.id.tv_foot, TypedValue.COMPLEX_UNIT_SP, size)
            views.setTextColor(R.id.tv_foot, withAlpha(label, 0.94f))
        } else {
            views.setViewVisibility(R.id.tv_foot, View.GONE)
            views.setTextViewText(R.id.tv_foot, "")
        }

        views.setContentDescription(R.id.widget_root, spec.description)
        views.setOnClickPendingIntent(R.id.widget_root, click)
        return views
    }

    fun renderRunway(
        context: Context,
        state: DashboardState,
        colors: M5Colors,
        widthDp: Float,
        heightDp: Float,
        click: PendingIntent
    ): RemoteViews {
        val spec = runwaySpec(state)
        val dm = context.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val scaled = dm.scaledDensity.coerceAtLeast(1f)
        val w = widthDp.coerceIn(84f, 420f)
        val h = heightDp.coerceIn(84f, 360f)
        val s = min(w / 150f, h / 150f).coerceIn(0.74f, 1.24f)

        val padH = 15f * s
        val padV = 13f * s
        val eyebrowSp = 11.5f * s
        val heroSp = 36f * s
        val unitSp = 15f * s
        val phraseSp = 24f * s
        val subSp = 11f * s
        val showBrand = h >= 106f
        val showSub = h >= 94f && spec.sub.isNotBlank()

        val fg = colors.onBrand.toArgb()
        val fgSoft = withAlpha(fg, 0.82f)
        val fgSub = withAlpha(fg, 0.86f)
        val contentW = (w - padH * 2f).coerceAtLeast(40f)

        val views = RemoteViews(context.packageName, R.layout.widget_runway)
        views.setInt(R.id.widget_root, "setBackgroundResource", pick(RUNWAY_LIGHT, RUNWAY_DARK, colors))
        views.setViewPadding(
            R.id.widget_content,
            dp(padH, density), dp(padV, density), dp(padH, density), dp(padV, density)
        )
        views.setViewVisibility(R.id.row_brand, if (showBrand) View.VISIBLE else View.GONE)
        views.setImageViewBitmap(R.id.brand_mark, markBitmap(15f, fg, density))

        views.setTextViewText(R.id.tv_eyebrow, spec.eyebrow)
        views.setTextViewTextSize(R.id.tv_eyebrow, TypedValue.COMPLEX_UNIT_SP, eyebrowSp)
        views.setTextColor(R.id.tv_eyebrow, fgSoft)

        // Hero: either "N 天" (unit separate) or a phrase ("观察 2/3 天" / "资金不足" / …)
        if (spec.unit != null) {
            val unitW = textWidthDp(spec.unit, unitSp, bold = true, scaled = scaled, density = density)
            val avail = (contentW - unitW - 3f - 2f).coerceAtLeast(24f)
            val amountSp = fitSp(
                spec.amount, avail, heroSp, minSp = 18f, bold = true,
                letterSpacing = -0.025f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_unit, View.VISIBLE)
            views.setTextViewText(R.id.tv_unit, spec.unit)
            views.setTextViewTextSize(R.id.tv_unit, TypedValue.COMPLEX_UNIT_SP, unitSp)
            views.setTextColor(R.id.tv_unit, fg)
            views.setTextViewText(R.id.tv_amount, spec.amount)
            views.setTextViewTextSize(R.id.tv_amount, TypedValue.COMPLEX_UNIT_SP, amountSp)
            views.setTextColor(R.id.tv_amount, fg)
        } else {
            val amountSp = fitSp(
                spec.amount, contentW, phraseSp, minSp = 14f, bold = true,
                letterSpacing = -0.02f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_unit, View.GONE)
            views.setTextViewText(R.id.tv_unit, "")
            views.setTextViewText(R.id.tv_amount, spec.amount)
            views.setTextViewTextSize(R.id.tv_amount, TypedValue.COMPLEX_UNIT_SP, amountSp)
            views.setTextColor(R.id.tv_amount, fg)
        }

        // Progress bar: runway/cycle-remaining (known), or spend-day progress toward 3 (observing).
        val bar = spec.bar
        if (bar != null) {
            val bitmap = barBitmap(
                contentW * density, 5f * density, bar,
                track = withAlpha(fg, 0.24f), fill = fg, over = fg, marker = fg, density = density
            )
            views.setViewVisibility(R.id.bar, View.VISIBLE)
            views.setImageViewBitmap(R.id.bar, bitmap)
        } else {
            views.setViewVisibility(R.id.bar, View.GONE)
        }

        if (showSub) {
            val size = fitSp(
                spec.sub, contentW, subSp, minSp = 8.5f, bold = false,
                letterSpacing = 0f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_sub, View.VISIBLE)
            views.setTextViewText(R.id.tv_sub, spec.sub)
            views.setTextViewTextSize(R.id.tv_sub, TypedValue.COMPLEX_UNIT_SP, size)
            views.setTextColor(R.id.tv_sub, fgSub)
        } else {
            views.setViewVisibility(R.id.tv_sub, View.GONE)
            views.setTextViewText(R.id.tv_sub, "")
        }

        views.setContentDescription(R.id.widget_root, spec.description)
        views.setOnClickPendingIntent(R.id.widget_root, click)
        return views
    }

    fun renderCredit(
        context: Context,
        state: DashboardState,
        colors: M5Colors,
        widthDp: Float,
        heightDp: Float,
        click: PendingIntent
    ): RemoteViews {
        val spec = creditSpec(state)
        val dm = context.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val scaled = dm.scaledDensity.coerceAtLeast(1f)
        val w = widthDp.coerceIn(84f, 420f)
        val h = heightDp.coerceIn(84f, 360f)
        val s = min(w / 150f, h / 150f).coerceIn(0.74f, 1.24f)

        val padH = 15f * s
        val padV = 13f * s
        val eyebrowSp = 11.5f * s
        val heroSp = 38f * s
        val curSp = 20f * s
        val phraseSp = 25f * s
        val subSp = 11f * s
        val showBrand = h >= 106f
        val showSub = h >= 94f && spec.sub.isNotBlank()

        val brand = colors.brand.toArgb()
        val eyebrowColor = colors.sub.toArgb()
        val muted = colors.muted.toArgb()
        val subColor = when (spec.subTone) {
            SubTone.NORMAL -> muted
            SubTone.WARN -> colors.warning.toArgb()
            SubTone.DANGER -> colors.danger.toArgb()
        }
        val contentW = (w - padH * 2f).coerceAtLeast(40f)

        val views = RemoteViews(context.packageName, R.layout.widget_credit)
        views.setInt(R.id.widget_root, "setBackgroundResource", pick(CREDIT_LIGHT, CREDIT_DARK, colors))
        views.setViewPadding(
            R.id.widget_content,
            dp(padH, density), dp(padV, density), dp(padH, density), dp(padV, density)
        )
        views.setViewVisibility(R.id.row_brand, if (showBrand) View.VISIBLE else View.GONE)
        views.setImageViewBitmap(R.id.brand_mark, markBitmap(15f, brand, density))

        views.setTextViewText(R.id.tv_eyebrow, spec.eyebrow)
        views.setTextViewTextSize(R.id.tv_eyebrow, TypedValue.COMPLEX_UNIT_SP, eyebrowSp)
        views.setTextColor(R.id.tv_eyebrow, eyebrowColor)

        if (spec.currency != null) {
            val curWidth = textWidthDp(spec.currency, curSp, bold = true, scaled = scaled, density = density)
            val avail = (contentW - curWidth - 3f - 2f).coerceAtLeast(24f)
            val amountSp = fitSp(
                spec.amount, avail, heroSp, minSp = 16f, bold = true,
                letterSpacing = -0.025f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_currency, View.VISIBLE)
            views.setTextViewText(R.id.tv_currency, spec.currency)
            views.setTextViewTextSize(R.id.tv_currency, TypedValue.COMPLEX_UNIT_SP, curSp)
            views.setTextColor(R.id.tv_currency, brand)
            views.setTextViewText(R.id.tv_amount, spec.amount)
            views.setTextViewTextSize(R.id.tv_amount, TypedValue.COMPLEX_UNIT_SP, amountSp)
            views.setTextColor(R.id.tv_amount, brand)
        } else {
            val amountSp = fitSp(
                spec.amount, contentW, phraseSp, minSp = 14f, bold = true,
                letterSpacing = -0.02f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_currency, View.GONE)
            views.setTextViewText(R.id.tv_currency, "")
            views.setTextViewText(R.id.tv_amount, spec.amount)
            views.setTextViewTextSize(R.id.tv_amount, TypedValue.COMPLEX_UNIT_SP, amountSp)
            views.setTextColor(R.id.tv_amount, brand)
        }

        if (showSub) {
            val size = fitSp(
                spec.sub, contentW, subSp, minSp = 8.5f, bold = false,
                letterSpacing = 0f, scaled = scaled, density = density
            )
            views.setViewVisibility(R.id.tv_sub, View.VISIBLE)
            views.setTextViewText(R.id.tv_sub, spec.sub)
            views.setTextViewTextSize(R.id.tv_sub, TypedValue.COMPLEX_UNIT_SP, size)
            views.setTextColor(R.id.tv_sub, subColor)
        } else {
            views.setViewVisibility(R.id.tv_sub, View.GONE)
            views.setTextViewText(R.id.tv_sub, "")
        }

        views.setContentDescription(R.id.widget_root, spec.description)
        views.setOnClickPendingIntent(R.id.widget_root, click)
        return views
    }

    // ------------------------------------------------------------------ text measurement / fitting

    private fun dp(value: Float, density: Float): Int = (value * density).roundToInt().coerceAtLeast(0)

    private fun withAlpha(color: Int, fraction: Float): Int {
        val a = ((color ushr 24) and 0xFF) * fraction.coerceIn(0f, 1f)
        return (a.toInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
    }

    private fun textWidthDp(
        text: String,
        sp: Float,
        bold: Boolean,
        scaled: Float,
        density: Float,
        letterSpacing: Float = 0f
    ): Float {
        if (text.isEmpty()) return 0f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
            textSize = 100f
        }
        val basePx = paint.measureText(text) / 100f // width in em-ish units (relative to 1sp)
        val em = sp * (1f + letterSpacing * text.length)
        val widthPx = basePx * em * scaled
        return widthPx / density
    }

    private fun fitSp(
        text: String,
        maxWidthDp: Float,
        desiredSp: Float,
        minSp: Float,
        bold: Boolean,
        letterSpacing: Float,
        scaled: Float,
        density: Float
    ): Float {
        if (text.isEmpty() || maxWidthDp <= 0f) return desiredSp
        val width = textWidthDp(text, desiredSp, bold, scaled, density, letterSpacing)
        if (width <= maxWidthDp) return desiredSp
        val fitted = desiredSp * (maxWidthDp / width) * 0.99f
        return fitted.coerceAtLeast(minSp)
    }

    /** Fits two side-by-side labels (eyebrow + chip, used + quota) into the content width. */
    private fun fitPair(
        left: String,
        right: String,
        maxWidthDp: Float,
        leftSp: Float,
        rightSp: Float,
        minSp: Float,
        boldLeft: Boolean,
        boldRight: Boolean,
        scaled: Float,
        density: Float
    ): Pair<Float, Float> {
        if (right.isEmpty()) {
            val only = fitSp(left, maxWidthDp, leftSp, minSp, boldLeft, 0f, scaled, density)
            return only to rightSp
        }
        val lw = textWidthDp(left, leftSp, boldLeft, scaled, density)
        val rw = textWidthDp(right, rightSp, boldRight, scaled, density)
        val total = lw + rw
        if (total <= maxWidthDp) return leftSp to rightSp
        val scale = (maxWidthDp / total) * 0.99f
        return (leftSp * scale).coerceAtLeast(minSp) to (rightSp * scale).coerceAtLeast(minSp)
    }

    // ------------------------------------------------------------------ small bitmaps (bar + brand mark only)

    private val MARK_PATH: Path by lazy {
        // M6 folded-wallet M (icon-BC.svg) with the fold flap merged into one silhouette; same glyph as
        // ic_m5_mark / ic_stat / the adaptive foreground.
        PathParser.createPathFromPathData(
            "M6 86V26Q6 14 18 14H29L52 38 40 56 27 43V75Z M32 86 68 21Q72 14 80 14H94V74Q94 77 91 79L73 89V46L51 86Z M32 86 54 46 66 59 51 86Z"
        ) ?: Path()
    }

    /** Tinted brand M mark at exact px (same new folded-wallet glyph as the in-app M5Mark). Not text. */
    private fun markBitmap(sizeDp: Float, color: Int, density: Float): Bitmap {
        val px = (sizeDp * density).roundToInt().coerceIn(1, 256)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        canvas.scale(px / 100f, px / 100f)
        canvas.drawPath(MARK_PATH, paint)
        return bmp
    }

    /**
     * Small proportional bar at exact px (no text): rounded track, rounded fill, and for OVER state a
     * quota-boundary marker with the spent-within-quota region in the normal ink and the overflow region
     * in the danger colour — mirroring Home's over-budget ruler geometry.
     */
    private fun barBitmap(
        widthPx: Float,
        heightPx: Float,
        bar: WidgetBar,
        track: Int,
        fill: Int,
        over: Int,
        marker: Int,
        density: Float
    ): Bitmap {
        val w = widthPx.roundToInt().coerceIn(2, 4096)
        val h = heightPx.roundToInt().coerceIn(2, 64)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val r = h / 2f
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = track; style = Paint.Style.FILL }
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, trackPaint)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill; style = Paint.Style.FILL }
        val overPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = over; style = Paint.Style.FILL }
        val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = marker; style = Paint.Style.FILL }

        fun drawTick(boundary: Float) {
            val tickW = (2.5f * density).coerceAtLeast(2f)
            val tickLeft = (boundary - tickW / 2f).coerceIn(0f, (w - tickW).coerceAtLeast(0f))
            canvas.drawRoundRect(RectF(tickLeft, 0f, tickLeft + tickW, h.toFloat()), tickW / 2f, tickW / 2f, markerPaint)
        }

        val markerRatio = bar.overMarker
        if (bar.over && markerRatio != null) {
            val boundary = (markerRatio.coerceIn(0f, 1f) * w)
            if (boundary > 0.5f) {
                // Spent-within-quota region (pill on the left, clipped at the quota boundary)
                canvas.save()
                canvas.clipRect(0f, 0f, boundary, h.toFloat())
                canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, fillPaint)
                canvas.restore()
            }
            if (boundary < w - 0.5f) {
                // Overflow region (pill on the right, clipped from the quota boundary)
                canvas.save()
                canvas.clipRect(boundary, 0f, w.toFloat(), h.toFloat())
                canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, overPaint)
                canvas.restore()
            }
            // Quota boundary tick (~2.5dp wide, full bar height) in the surface colour so it reads on both fills.
            drawTick(boundary)
        } else {
            val ratio = bar.fill.coerceIn(0f, 1f)
            if (ratio > 0f) {
                val fillW = (ratio * w).coerceAtLeast(min(h.toFloat(), w.toFloat()))
                canvas.drawRoundRect(RectF(0f, 0f, fillW, h.toFloat()), r, r, fillPaint)
            }
            // EXHAUSTED mirrors Home's end tick at the quota edge.
            if (markerRatio != null) drawTick(markerRatio.coerceIn(0f, 1f) * w)
        }
        return bmp
    }
}
