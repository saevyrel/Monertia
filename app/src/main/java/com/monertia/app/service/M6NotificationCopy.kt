package com.monertia.app.service

import com.monertia.app.data.DashboardState
import com.monertia.app.data.PENDING_CLEARED_OPEN_TITLE
import com.monertia.app.data.PENDING_CLEARED_RESOLVED_TITLE
import com.monertia.app.data.PendingView
import com.monertia.app.data.TxListItem
import com.monertia.app.ui.m5.M5BudgetVisual
import com.monertia.app.ui.m5.M5BudgetVisualState
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.theme.M5LockPrivacy
import com.monertia.core.model.BudgetStatus
import kotlin.math.roundToInt

/**
 * Monertia M6 native budget notification + widget copy — pure Kotlin, no Android/Compose runtime dependencies.
 *
 * The notification is a **standard Android notification** (native title / text / BigText + system progress
 * bar); no custom content view, no whole-card bitmap. The system app header already shows "Monertia" + the
 * brand small icon, so copy carries no "Monertia Live" brand.
 *
 * M6 semantics (single source of truth = the engine `BudgetSnapshot.m6*` fields; the same numbers feed
 * `M5BudgetVisual`, Home and the widgets):
 * - default: title "今天还能花 ¥67.50", body "已花 ¥32.50 · 参考额度 ¥100.00";
 * - over: title "今天已超出 ¥58.65", body "已花 … · 参考额度 … · 超出额度 78%";
 * - used up: "今日额度已用完"; no allowance: "今日暂无额度";
 * - skipped budget (`budgetSkipped` / no reference budget): title "今天已花 ¥32.50" (only what is known);
 * - estimate (credit incomplete / estimated): append "按已知支出估算" to the body;
 * - not ready (no snapshot yet): only known/neutral copy — never "补资料任务" style nagging.
 *
 * Lock privacy matrix (resolved before building):
 * - global `hideAmounts` forces HIDDEN on every surface (main and public version): "今日账本已更新" /
 *   "点按查看详情" — no amount, state, percentage or progress;
 * - `lockPrivacy` only shapes the lock-screen `publicVersion`; the unlocked shade is full unless global hide;
 * - FULL mirrors main; STATE_ONLY shows state / percentage with "金额已隐藏 · 解锁查看详情" (no ¥ amount);
 * - HIDDEN shows "今日账本已更新" / "点按查看详情" with no state, no percentage, no progress.
 *
 * The only arithmetic is display rounding of the 0..100 system progress value; every cent comes from the
 * engine.
 */
internal object M6LiveCopy {

    // ---------------------------------------------------------------- state model

    enum class State {
        /** No snapshot yet / nothing known (budget not loaded, cycle not started and not skipped). */
        NOT_READY,
        /** Reference budget skipped: bookkeeping only; only today's spending is known ("今天已花"). */
        SKIP,
        /** Budget cycle ended. */
        ENDED,
        /** Reference quota is zero/negative and nothing was spent today. */
        ZERO_QUOTA,
        /** Quota > 0 and nothing spent today. */
        UNUSED,
        /** 0 < spent < 85% of the reference quota. */
        PARTIAL,
        /** 85% <= spent < quota. */
        NEAR,
        /** Spent == quota: quota used up, not over. */
        EXHAUSTED,
        /** Spent > quota or remaining < 0: over the reference quota. */
        OVER
    }

    /**
     * Notification/widget-facing projection of the budget. All cents come from `BudgetSnapshot.m6*`
     * (`m6TodaySpentCents` / `m6ReferenceQuotaCents` / `m6TodayRemainingCents`), i.e. the same engine fields
     * `M5BudgetVisual` consumes; `progressPercent` is the rounded 0..100 system progress value.
     */
    data class Visual(
        val state: State,
        /** Today's spending perception (cash daily + ordinary credit spend net; repayments excluded). */
        val todaySpentCents: Long = 0L,
        /** Reference daily quota (0 when no quota is known). */
        val referenceQuotaCents: Long = 0L,
        /** Reference quota − today's spending (negative = over). */
        val todayRemainingCents: Long = 0L,
        /** Positive over amount (0 unless OVER). */
        val overCents: Long = 0L,
        /** Over amount as a percentage of the reference quota (rounded; null when no positive quota). */
        val overPercent: Int? = null,
        /** Spent / quota as a floored whole percentage (null when no positive quota). */
        val usedPercent: Int? = null,
        /** 0..1 bar fill; 1f for OVER / EXHAUSTED; 0f for UNUSED / ZERO_QUOTA / non-budget states. */
        val fillRatio: Float = 0f,
        /** OVER: where the quota boundary sits on the 0..1 bar; null otherwise. */
        val overMarkerRatio: Float? = null,
        /** 0..100 system progress bar value; null = no progress bar. */
        val progressPercent: Int? = null,
        /** Remaining days in the cycle (含今天), when known. */
        val daysLeft: Int? = null,
        /** True when the figures are an estimate from known spending/obligations ("按已知支出估算"). */
        val estimate: Boolean = false,
        /** Engine coverage note (diagnostic / longer explanation; short label is "按已知支出估算"). */
        val coverageNote: String = "",
        val distributed: Boolean = false
    ) {
        val quotaKnown: Boolean get() = state in KNOWN_BUDGET_STATES
        val over: Boolean get() = state == State.OVER
        val skip: Boolean get() = state == State.SKIP
    }

    private val KNOWN_BUDGET_STATES = setOf(
        State.ZERO_QUOTA, State.UNUSED, State.PARTIAL, State.NEAR, State.EXHAUSTED, State.OVER
    )

    private fun money(cents: Long): String =
        if (cents < 0L) M5Format.signedMoney(cents) else M5Format.yuan(cents)

    /**
     * Builds the M6 notification/widget projection from `DashboardState`.
     *
     * The state classification, titles, redaction variants and geometry are the shared [M5BudgetVisual]
     * (budget-core, pure JVM): notification and widgets consume exactly the same M6 model as Home, then only
     * map it to their own compact copy. In particular:
     * - `budgetSkipped` / `m6SkipBudget` → SKIP ("今天已花", only today's spending is known);
     * - `CYCLE_ENDED` → ENDED; `budget == null` → NOT_READY (neutral copy, no fabricated zero);
     * - an old snapshot in a non-blocking-but-not-planned state shows only what is known (today's spend) or
     *   neutral copy — never a "complete your profile" nag;
     * - `estimate` comes from [M5BudgetVisual.estimate] (`m6Estimate` / ESTIMATED / partial coverage), so
     *   incomplete credit data is marked "按已知支出估算" instead of blocking.
     */
    fun visual(state: DashboardState): Visual {
        val budget = state.budget
        val skip = state.budgetSkipped || budget?.m6SkipBudget == true
        val v = M5BudgetVisual.fromBudget(budget, skipBudget = skip)
        if (skip || v.skipBudget) {
            return Visual(
                state = State.SKIP,
                todaySpentCents = v.usedCents,
                referenceQuotaCents = 0L,
                todayRemainingCents = 0L,
                daysLeft = v.daysLeft.takeIf { it > 0 }
            )
        }
        if (!v.known) {
            return when (budget?.status) {
                BudgetStatus.CYCLE_ENDED -> Visual(
                    state = State.ENDED,
                    todaySpentCents = v.usedCents,
                    daysLeft = v.daysLeft.takeIf { it > 0 }
                )
                null -> Visual(state = State.NOT_READY)
                else -> {
                    // Legacy snapshot in a not-planned state (e.g. old PENDING_CREDIT_INFO / not started): only
                    // known items are shown. Today's spend is known when the engine filled it; otherwise neutral.
                    val spent = budget.m6TodaySpentCents
                    if (spent != 0L) {
                        Visual(
                            state = State.SKIP,
                            todaySpentCents = spent,
                            daysLeft = v.daysLeft.takeIf { it > 0 }
                        )
                    } else {
                        Visual(state = State.NOT_READY)
                    }
                }
            }
        }
        val mapped = when (v.state) {
            M5BudgetVisualState.ZERO_QUOTA -> State.ZERO_QUOTA
            M5BudgetVisualState.UNUSED -> State.UNUSED
            M5BudgetVisualState.PARTIAL -> State.PARTIAL
            M5BudgetVisualState.NEAR -> State.NEAR
            M5BudgetVisualState.EXHAUSTED -> State.EXHAUSTED
            M5BudgetVisualState.OVER -> State.OVER
            M5BudgetVisualState.NO_BUDGET -> State.NOT_READY
        }
        // Same rounded 0..100 progress value as M5BudgetVisual.progressValue (used by Home's bar).
        val progressPercent = when (mapped) {
            State.ZERO_QUOTA, State.NOT_READY -> null
            State.OVER, State.EXHAUSTED -> 100
            else -> (v.progressValue * 100f).roundToInt().coerceIn(0, 100)
        }
        return Visual(
            state = mapped,
            todaySpentCents = v.usedCents,
            referenceQuotaCents = v.quotaCents,
            todayRemainingCents = v.remainingCents,
            overCents = v.overCents,
            overPercent = v.overPercent,
            usedPercent = v.usedPercent,
            fillRatio = v.fillRatio,
            overMarkerRatio = v.quotaMarkerRatio,
            progressPercent = progressPercent,
            daysLeft = v.daysLeft.takeIf { it > 0 },
            estimate = v.estimate,
            coverageNote = v.coverageNote,
            distributed = budget?.forward != null
        )
    }

    // ---------------------------------------------------------------- copy model

    /**
     * One native notification's resolved strings.
     * @param kind full | state_only | hidden | skip | ended | zero_quota | not_ready
     * @param progressPercent null → no system progress bar; otherwise 0..100 on a 100 max.
     */
    data class Copy(
        val kind: String,
        val title: String,
        val text: String,
        val bigText: String,
        val progressPercent: Int? = null,
        val over: Boolean = false,
        val state: State? = null
    ) {
        // Work only from this already-redacted copy. Never consult the private budget for lock screen text.
        val collapsedText: String get() = when {
            kind != KIND_FULL -> text
            state == State.UNUSED -> if (text.contains("按已知支出估算")) "今天还没花钱 · 估算" else "今天还没花钱"
            else -> text.replace("参考额度 ", "额度 ").replace("按已知支出估算", "估算")
        }
    }

    private const val KIND_FULL = "full"
    private const val KIND_STATE_ONLY = "state_only"
    private const val KIND_HIDDEN = "hidden"
    private const val KIND_SKIP = "skip"
    private const val KIND_ENDED = "ended"
    private const val KIND_ZERO_QUOTA = "zero_quota"
    private const val KIND_NOT_READY = "not_ready"

    /** Hidden (global hide or lock-screen HIDDEN): neutral "ledger updated" copy, no amount / state / percent. */
    private const val HIDDEN_TITLE = "今日账本已更新"
    private const val HIDDEN_TEXT = "点按查看详情"

    /** Shade (unlocked) copy: global hide forces HIDDEN; lock privacy never applies to the unlocked shade. */
    fun liveMain(state: DashboardState): Copy =
        live(state, if (state.hideAmounts) M5LockPrivacy.HIDDEN.level else M5LockPrivacy.FULL.level)

    /**
     * Lock-screen `publicVersion` copy: global hide overrides lockPrivacy to HIDDEN; otherwise lockPrivacy
     * selects FULL (mirror), STATE_ONLY (state / percentage only, no amount) or HIDDEN.
     */
    fun livePublic(state: DashboardState, lockPrivacy: Int): Copy =
        live(state, if (state.hideAmounts) M5LockPrivacy.HIDDEN.level else lockPrivacy)

    /**
     * Resolves Live copy for [mode] (0 FULL / 1 STATE_ONLY / 2 HIDDEN). `hideAmounts` always wins. Unknown
     * mode values fall back to STATE_ONLY (safe default for lock surfaces), matching [M5LockPrivacy.fromLevel].
     */
    fun live(state: DashboardState, mode: Int): Copy {
        if (state.hideAmounts) return hiddenCopy()
        val v = visual(state)
        return when (mode) {
            M5LockPrivacy.FULL.level -> fullCopy(v)
            M5LockPrivacy.HIDDEN.level -> hiddenCopy()
            else -> stateOnlyCopy(v)
        }
    }

    private fun hiddenCopy(): Copy = Copy(
        kind = KIND_HIDDEN,
        title = HIDDEN_TITLE,
        text = HIDDEN_TEXT,
        bigText = HIDDEN_TEXT,
        progressPercent = null
    )

    private fun estimateSuffix(v: Visual): String = if (v.estimate) " · 按已知支出估算" else ""

    private fun overThird(v: Visual): String =
        if (v.overPercent != null && v.overPercent > 0) "超出额度 ${v.overPercent}%" else "已超出参考额度"

    /** "已花 ¥32.50 · 参考额度 ¥100.00" (+ " · 按已知支出估算" when the figures are an estimate). */
    private fun spentQuota(v: Visual): String =
        "${if (v.distributed) "今日承担" else "已花"} ${money(v.todaySpentCents)} · 参考额度 ${money(v.referenceQuotaCents)}"

    private fun periodSuffix(v: Visual): String =
        v.daysLeft?.takeIf { it > 0 }?.let { "本周期剩余 $it 天" } ?: ""

    private fun tapSuffix(period: String): String =
        if (period.isBlank()) "点按查看今日明细" else "$period · 点按查看今日明细"

    private fun fullCopy(v: Visual): Copy = when (v.state) {
        State.NOT_READY -> Copy(
            kind = KIND_NOT_READY,
            title = HIDDEN_TITLE,
            text = HIDDEN_TEXT,
            bigText = "今日账本已更新，点按查看今日明细",
            progressPercent = null,
            state = v.state
        )
        State.SKIP -> {
            val spent = "今天已花 ${money(v.todaySpentCents)}"
            Copy(
                kind = KIND_SKIP,
                title = spent,
                text = "点按查看今日明细",
                bigText = "$spent\n今日消费已记录 · 点按查看今日明细",
                progressPercent = null,
                state = v.state
            )
        }
        State.ENDED -> Copy(
            kind = KIND_ENDED,
            title = "预算周期已结束",
            text = "点按查看今日明细",
            bigText = "预算周期已结束，点按查看今日明细",
            progressPercent = null,
            state = v.state
        )
        State.ZERO_QUOTA -> Copy(
            kind = KIND_ZERO_QUOTA,
            title = "今日暂无额度",
            text = "${spentQuota(v)}${estimateSuffix(v)}",
            bigText = "今日暂无额度\n${spentQuota(v)}${estimateSuffix(v)} · 点按查看今日明细",
            progressPercent = null,
            state = v.state
        )
        State.OVER -> Copy(
            kind = KIND_FULL,
            title = "今天已超出 ${money(v.overCents)}",
            text = "${spentQuota(v)} · ${overThird(v)}${estimateSuffix(v)}",
            bigText = "${spentQuota(v)}\n${overThird(v)} · ${tapSuffix(periodSuffix(v))}${estimateSuffix(v)}",
            progressPercent = v.progressPercent,
            over = true,
            state = v.state
        )
        State.EXHAUSTED -> Copy(
            kind = KIND_FULL,
            title = "今日额度已用完",
            text = "${spentQuota(v)}${estimateSuffix(v)}",
            bigText = "今日额度已用完\n${spentQuota(v)}${estimateSuffix(v)} · ${tapSuffix(periodSuffix(v))}",
            progressPercent = v.progressPercent,
            state = v.state
        )
        State.UNUSED, State.PARTIAL, State.NEAR -> Copy(
            kind = KIND_FULL,
            title = "今天还能花 ${money(v.todayRemainingCents.coerceAtLeast(0L))}",
            text = "${spentQuota(v)}${estimateSuffix(v)}",
            bigText = "${spentQuota(v)}\n${tapSuffix(periodSuffix(v))}${estimateSuffix(v)}",
            progressPercent = v.progressPercent,
            state = v.state
        )
    }

    /**
     * Lock-screen STATE_ONLY copy: state / percentage stays, every ¥ amount is removed (no "¥", no digits
     * from the amounts). HIDDEN never reaches here (see [hiddenCopy]).
     */
    private fun stateOnlyCopy(v: Visual): Copy = when (v.state) {
        State.NOT_READY -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            text = "金额已隐藏 · 解锁查看详情", bigText = "解锁后查看今日明细", state = v.state
        )
        State.SKIP -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            text = "今天已花 · 金额已隐藏 · 解锁查看详情",
            bigText = "今天已花 · 解锁后查看今日明细",
            progressPercent = null,
            state = v.state
        )
        State.ENDED -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            text = "预算周期已结束 · 解锁查看详情",
            bigText = "解锁后查看今日明细",
            state = v.state
        )
        State.ZERO_QUOTA -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            text = "暂无额度 · 金额已隐藏 · 解锁查看详情",
            bigText = "暂无额度 · 解锁后查看完整金额与今日明细",
            progressPercent = null,
            state = v.state
        )
        State.OVER -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            text = "今天已超出 · 金额已隐藏 · 解锁查看详情",
            bigText = "今天已超出 · 解锁后查看完整金额与今日明细",
            progressPercent = v.progressPercent,
            over = true,
            state = v.state
        )
        State.EXHAUSTED -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            text = "额度用尽 · 金额已隐藏 · 解锁查看详情",
            bigText = "额度用尽 · 解锁后查看完整金额与今日明细",
            progressPercent = v.progressPercent,
            state = v.state
        )
        State.UNUSED, State.PARTIAL, State.NEAR -> Copy(
            kind = KIND_STATE_ONLY, title = "今日预算状态",
            // Use the same rounded value as the system progress bar so lock-screen copy and bar agree.
            text = "${v.progressPercent ?: 0}% 已用 · 金额已隐藏 · 解锁查看详情",
            bigText = "已用 ${v.progressPercent ?: 0}% · 解锁后查看完整金额与今日明细",
            progressPercent = v.progressPercent,
            state = v.state
        )
    }
}

/**
 * Copy helpers for instant notifications (receipt / pending), shared with [NotificationCenter].
 * All sensitive strings are resolved here, **before** building any notification or public version.
 * Matrix (unchanged from 0.6.0):
 * - main: global hide → generic ("已记一笔交易"/"解锁后查看交易详情", "有交易待确认"/"解锁后查看待处理交易");
 * - public: global hide or lockPrivacy HIDDEN → "有新动态"/"点按查看"; STATE_ONLY → generic;
 *   FULL → full content (mirrors main).
 * Native title/text/BigText only; no custom content view.
 */
internal object M6InstantCopy {
    data class Texts(val title: String, val text: String)

    private fun merchantLabel(p: PendingView): String {
        val cp = p.counterparty?.trim().orEmpty()
        if (cp.isNotEmpty()) return cp
        val title = p.title.trim()
        if (title.isNotEmpty() && title != PENDING_CLEARED_OPEN_TITLE && title != PENDING_CLEARED_RESOLVED_TITLE) {
            return title
        }
        return ""
    }

    /** Full (unhidden) receipt copy: title + merchant/channel + today remaining + runway. */
    fun receiptFull(state: DashboardState, tx: TxListItem): Texts {
        val title = "已记一笔 ${M5Format.yuan(tx.amountCents)}"
        val who = listOfNotNull(
            tx.merchant?.takeIf { it.isNotBlank() },
            tx.channel?.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank { "自动记账" }
        val parts = mutableListOf(who)
        val v = M6LiveCopy.visual(state)
        when {
            v.state == M6LiveCopy.State.SKIP -> {
                val spent = v.todaySpentCents
                parts += "今天已花 " + (if (spent < 0L) M5Format.signedMoney(spent) else M5Format.yuan(spent))
            }
            v.quotaKnown -> {
                when {
                    v.estimate -> {
                        parts += "${if (v.distributed) "今日承担" else "已花"} ${M5Format.yuan(v.todaySpentCents)} · 参考额度 ${M5Format.yuan(v.referenceQuotaCents)}"
                        if (v.over) parts += "今天已超出 ${M5Format.yuan(v.overCents)}"
                        parts += "按已知支出估算"
                    }
                    v.over -> parts += "今天已超出 ${M5Format.yuan(v.overCents)}"
                    else -> parts += "今天还能花 ${M5Format.yuan(v.todayRemainingCents.coerceAtLeast(0L))}"
                }
                state.budget?.runwayDays?.let { parts += "跑道约 $it 天" }
            }
        }
        return Texts(title, parts.joinToString(" · "))
    }

    fun receiptMain(state: DashboardState, tx: TxListItem): Texts =
        if (state.hideAmounts) Texts("已记一笔交易", "解锁后查看交易详情") else receiptFull(state, tx)

    /**
     * Public (lock-screen) receipt copy.
     * FULL → same full content; STATE_ONLY → generic without amount/merchant; HIDDEN/global hide → minimal.
     */
    fun receiptPublic(state: DashboardState, tx: TxListItem, lockPrivacy: Int): Texts = when {
        state.hideAmounts || lockPrivacy == M5LockPrivacy.HIDDEN.level -> Texts("有新动态", "点按查看")
        lockPrivacy == M5LockPrivacy.STATE_ONLY.level -> Texts("已记一笔交易", "解锁后查看交易详情")
        else -> receiptFull(state, tx)
    }

    fun pendingFull(pending: PendingView): Texts {
        val amount = pending.amountCents
        val title = if (amount != null) "有一笔待确认 ${M5Format.yuan(amount)}" else "有交易待确认"
        val merchant = merchantLabel(pending)
        val text = if (merchant.isNotEmpty()) "$merchant · 确认前不计入今天" else "点按核对 · 确认前不计入今天"
        return Texts(title, text)
    }

    fun pendingMain(state: DashboardState, pending: PendingView): Texts =
        if (state.hideAmounts) Texts("有交易待确认", "解锁后查看待处理交易") else pendingFull(pending)

    /**
     * Public (lock-screen) pending copy.
     * FULL → full content; STATE_ONLY → generic; HIDDEN/global hide → minimal.
     */
    fun pendingPublic(state: DashboardState, pending: PendingView, lockPrivacy: Int): Texts = when {
        state.hideAmounts || lockPrivacy == M5LockPrivacy.HIDDEN.level -> Texts("有新动态", "点按查看")
        lockPrivacy == M5LockPrivacy.STATE_ONLY.level -> Texts("有交易待确认", "解锁后查看待处理交易")
        else -> pendingFull(pending)
    }
}
