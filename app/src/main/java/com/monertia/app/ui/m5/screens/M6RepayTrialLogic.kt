package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.M5Format
import kotlin.math.max
import kotlin.math.min

/**
 * M6 独立还款试算（纯函数，不读写仓库、不依赖 Android）。
 *
 * 验收口径（Monertia-审查与下一版验收.md「还款与今日消费的验收口径」）：
 * 假设今天还没消费，含今天剩 [M6_REPAY_TRIAL_DAYS] 天，除还款准备金外没有其他预留。
 * 还款本金永远不计入今日消费；实际扣现与已预留相互抵消，未覆盖（超出已预留）的部分由剩余天数分摊。
 *
 * 记：
 * - 还款前可用 = 实际现金 − 已预留；
 * - 还款后可用 = (实际现金 − 本次还款) − max(0, 已预留 − 本次还款)；
 * - 每日参考 = floor(可用 / 剩余天数)（负值向下取整，缺口如实显示）；
 * - 释放预留 = min(已预留, 本次还款)；未预留部分 = max(0, 本次还款 − 已预留)；
 * - 今日消费：0 → 0（还款不是消费）。
 *
 * 验收表 4 行（现金 1,300；已预留/实还/还款后可用/每日参考）：
 * 1) 300 / 300 → 1,000 / 100 → 100；
 * 2) 300 / 100 → 1,000 / 100 → 100，仍预留 200；
 * 3) 100 / 300 → 1,000 / 120 → 100；
 * 4) 0   / 300 → 1,000 / 130 → 100。
 */
const val M6_REPAY_TRIAL_DAYS: Int = 10

/** 试算输入。金额全部为分；[daysLeft] 含今天。 */
data class M6RepayTrialInput(
    val cashCents: Long,
    val reservedCents: Long,
    val paidCents: Long,
    val daysLeft: Int = M6_REPAY_TRIAL_DAYS,
    val todaySpentCents: Long = 0L
)

/** 试算结果。所有字段均由 [m6RepayTrial] 纯计算得出，UI 只展示不重算。 */
data class M6RepayTrialResult(
    val error: String? = null,
    val daysLeft: Int = M6_REPAY_TRIAL_DAYS,
    val cashBeforeCents: Long = 0L,
    val cashAfterCents: Long = 0L,
    val reservedBeforeCents: Long = 0L,
    val reservedAfterCents: Long = 0L,
    val paidCents: Long = 0L,
    /** 本次还款释放的已预留金额 = min(已预留, 本次还款)。 */
    val releasedReserveCents: Long = 0L,
    /** 本次还款中未由预留覆盖的部分 = max(0, 本次还款 − 已预留)，由剩余天数分摊。 */
    val uncoveredCents: Long = 0L,
    /** 还款前剩余可用 = 实际现金 − 已预留。 */
    val availableBeforeCents: Long = 0L,
    /** 还款后剩余可用 = (实际现金 − 本次还款) − max(0, 已预留 − 本次还款)。 */
    val availableAfterCents: Long = 0L,
    val dailyBeforeCents: Long = 0L,
    val dailyAfterCents: Long = 0L,
    val todaySpentBeforeCents: Long = 0L,
    val todaySpentAfterCents: Long = 0L
) {
    val valid: Boolean get() = error == null
}

/** 向下取整除法（负值向负无穷取整），与验收口径的 floor 一致。 */
fun m6FloorDiv(value: Long, divisor: Int): Long {
    val d = divisor.coerceAtLeast(1).toLong()
    return Math.floorDiv(value, d)
}

/**
 * 独立还款试算。所有金额为分。
 * 输入非法时返回带 [M6RepayTrialResult.error] 的结果（其他字段为 0），不抛异常。
 */
fun m6RepayTrial(input: M6RepayTrialInput): M6RepayTrialResult {
    val days = input.daysLeft.coerceAtLeast(1)
    val error = when {
        input.cashCents < 0L -> "实际现金不能为负"
        input.reservedCents < 0L -> "已预留不能为负"
        input.paidCents <= 0L -> "本次还款需大于 0"
        input.paidCents > input.cashCents -> "本次还款不能超过实际现金 ${M5Format.yuan(input.cashCents)}"
        input.todaySpentCents < 0L -> "今日消费不能为负"
        else -> null
    }
    if (error != null) return M6RepayTrialResult(error = error, daysLeft = days)
    val cash = input.cashCents
    val reserved = input.reservedCents
    val paid = input.paidCents
    val availableBefore = cash - reserved
    val reservedAfter = max(0L, reserved - paid)
    val cashAfter = cash - paid
    val availableAfter = cashAfter - reservedAfter
    return M6RepayTrialResult(
        error = null,
        daysLeft = days,
        cashBeforeCents = cash,
        cashAfterCents = cashAfter,
        reservedBeforeCents = reserved,
        reservedAfterCents = reservedAfter,
        paidCents = paid,
        releasedReserveCents = min(reserved, paid),
        uncoveredCents = max(0L, paid - reserved),
        availableBeforeCents = availableBefore,
        availableAfterCents = availableAfter,
        dailyBeforeCents = m6FloorDiv(availableBefore, days),
        dailyAfterCents = m6FloorDiv(availableAfter, days),
        todaySpentBeforeCents = input.todaySpentCents,
        todaySpentAfterCents = input.todaySpentCents
    )
}

/**
 * 试算预设（按“本次还款额”派生已预留，对应 pay.png / 验收表口径）：
 * - 全额预留：本次还款全部来自已预留 = min(本次还款, 实际现金)；
 * - 部分预留：本次还款的约三分之一已预留 = min(本次还款 / 3, 实际现金)（整数分）；
 * - 未预留：已预留 = 0。
 * 例：本次还款 300、现金 1300 → 全额 300 / 部分 100 / 未预留 0（与 pay.png 一致，可再手动改）。
 */
enum class M6RepayPreset { ALL, PARTIAL, NONE }

fun m6RepayPresetReserveCents(preset: M6RepayPreset, paidCents: Long, cashCents: Long): Long {
    val cash = cashCents.coerceAtLeast(0L)
    val paid = paidCents.coerceAtLeast(0L)
    return when (preset) {
        M6RepayPreset.ALL -> minOf(paid, cash)
        M6RepayPreset.PARTIAL -> minOf(paid / 3, cash)
        M6RepayPreset.NONE -> 0L
    }
}

/** 输入框用金额文本（元，无千分位；整数省略 .00，如 30000→"300"、36005→"360.05"）。 */
fun m6InputYuan(cents: Long): String {
    val abs = kotlin.math.abs(cents)
    val whole = abs / 100
    val frac = abs % 100
    return whole.toString() + if (frac == 0L) "" else "." + frac.toString().padStart(2, '0')
}

/** 文本输入解析结果（仅做格式与范围校验；业务金额计算交给 [m6RepayTrial]）。 */
data class M6RepayParsedInput(
    val cashCents: Long = 0L,
    val reservedCents: Long = 0L,
    val paidCents: Long = 0L,
    val error: String? = null
)

/**
 * 解析三个输入框（元，可空）：实际现金、已预留、本次还款。
 * - 实际现金必填且不能为负；
 * - 已预留留空按 0；
 * - 本次还款必填且大于 0，且不能超过实际现金。
 */
fun m6ParseRepayInputs(cashText: String, reservedText: String, paidText: String): M6RepayParsedInput {
    val cashRaw = cashText.trim()
    if (cashRaw.isEmpty()) return M6RepayParsedInput(error = "请输入实际现金")
    val cash = M5Format.parseYuan(cashRaw) ?: return M6RepayParsedInput(error = "请输入正确的实际现金（元）")
    if (cash < 0L) return M6RepayParsedInput(error = "实际现金不能为负")
    val reserved = if (reservedText.trim().isEmpty()) 0L else {
        M5Format.parseYuan(reservedText) ?: return M6RepayParsedInput(cashCents = cash, error = "请输入正确的已预留金额（元）")
    }
    if (reserved < 0L) return M6RepayParsedInput(cashCents = cash, error = "已预留不能为负")
    val paidRaw = paidText.trim()
    if (paidRaw.isEmpty()) return M6RepayParsedInput(cashCents = cash, reservedCents = reserved, error = "请输入本次还款金额")
    val paid = M5Format.parseYuan(paidRaw) ?: return M6RepayParsedInput(cashCents = cash, reservedCents = reserved, error = "请输入正确的本次还款金额（元）")
    if (paid <= 0L) return M6RepayParsedInput(cashCents = cash, reservedCents = reserved, error = "本次还款需大于 0")
    if (paid > cash) {
        return M6RepayParsedInput(
            cashCents = cash, reservedCents = reserved, paidCents = paid,
            error = "本次还款不能超过实际现金 ${M5Format.yuan(cash)}"
        )
    }
    return M6RepayParsedInput(cashCents = cash, reservedCents = reserved, paidCents = paid, error = null)
}

/** 释放预留与未预留分摊说明（按验收口径：释放预留、仍预留、未预留部分分摊到剩余天数）。 */
fun m6RepayReleaseNote(result: M6RepayTrialResult): String {
    if (!result.valid) return result.error.orEmpty()
    val days = result.daysLeft
    val released = M5Format.yuan(result.releasedReserveCents)
    val remain = M5Format.yuan(result.reservedAfterCents)
    val uncovered = M5Format.yuan(result.uncoveredCents)
    return when {
        result.uncoveredCents > 0L && result.reservedAfterCents > 0L ->
            "释放预留 $released，仍预留 $remain；未预留部分 $uncovered 分摊到剩余 $days 天。"
        result.uncoveredCents > 0L ->
            "释放预留 $released；未预留部分 $uncovered 分摊到剩余 $days 天。"
        result.reservedAfterCents > 0L ->
            "释放预留 $released，仍预留 $remain；未预留部分为 0。"
        else ->
            "释放预留 $released；未预留部分为 0。"
    }
}

/**
 * 真实还款后的“今日消费不变”核对：还款本金永远不计入今日消费。
 * 返回一行明确文案，例如「今日消费 ¥38.00 → ¥38.00（还款本金不计入）」。金额为分。
 */
fun m6RepayTodaySpendNote(todaySpentBeforeCents: Long, todaySpentAfterCents: Long): String {
    val before = M5Format.yuan(todaySpentBeforeCents)
    val after = M5Format.yuan(todaySpentAfterCents)
    return if (todaySpentBeforeCents == todaySpentAfterCents) {
        "今日消费 $before → $after（还款本金不计入今日消费）"
    } else {
        "今日消费 $before → $after（仅其他消费/退款会改变今日消费；还款本金不计入）"
    }
}

/**
 * 真实还款默认金额（分）：优先“近期应还”（不超过欠款）；近期应还为 0 但仍有欠款时按全部待还预填。
 * 不硬编码演示数字；用户可改为部分还款金额。
 */
fun m6DefaultRepayAmountCents(qEffCents: Long, debtCents: Long): Long = when {
    debtCents <= 0L -> 0L
    qEffCents > 0L -> minOf(qEffCents, debtCents)
    else -> debtCents
}

/**
 * 真实还款金额校验（分）。返回 null 表示可提交；否则返回展示用错误。
 * 核对输入和界面余额，确认时在写入事务内再次核对账面余额。
 */
fun m6ValidateRealRepay(amountCents: Long, cashBalanceCents: Long): String? = when {
    amountCents <= 0L -> "请输入大于 0 的还款金额"
    cashBalanceCents < 0L -> "扣款账户余额异常，请检查账户"
    amountCents > cashBalanceCents -> "账户余额不足（可用 ${M5Format.yuan(cashBalanceCents)}）；请更换扣款账户或减少还款金额"
    else -> null
}

/** 真实还款影响提示（按当前产品状态估计；最终以仓库重算结果为准）。 */
fun m6RealRepayImpactNote(
    amountCents: Long,
    debtCents: Long,
    qEffCents: Long,
    estimated: Boolean,
    productName: String
): String {
    if (amountCents <= 0L) return "输入还款金额后显示真实影响。"
    return when {
        debtCents <= 0L ->
            "当前总欠款为 0；本次还款 ${M5Format.yuan(amountCents)} 会成为溢缴（可用于后续信用消费），不会减少任何应还；今日消费不变。"
        amountCents > debtCents ->
            "本次还款超过总欠款 ${M5Format.yuan(debtCents)}，超出部分 ${M5Format.yuan(amountCents - debtCents)} 会成为溢缴；今日消费不变。"
        estimated ->
            "当前为「按欠款估算」：本次还款 ${M5Format.yuan(amountCents)} 会等额减少总欠款与估算预留；今日消费不变，现金与预留等额减少。"
        amountCents <= qEffCents ->
            "本次还款不超过近期应还 ${M5Format.yuan(qEffCents)}：现金与近期应还等额减少；今日消费不变。"
        else ->
            "近期应还只减少 ${M5Format.yuan(qEffCents)}；超出部分 ${M5Format.yuan(amountCents - qEffCents)} 会减少总欠款并记为待分配，超出全部欠款的部分成为溢缴；今日消费不变。"
    }
}

/**
 * 还款试算页“真实还款”区域的展示模型：返回当前预算的今日消费 / 剩余核对文案。
 * 只展示仓库/引擎给出的数值，不重算预算。
 */
fun m6RealRepayBudgetLine(todaySpentCents: Long, todayRemainingCents: Long, hasBudget: Boolean): String {
    if (!hasBudget) return "尚未设置参考额度｜今日消费 ${M5Format.yuan(todaySpentCents)}"
    val remaining = if (todayRemainingCents < 0L) "今天已超出 ${M5Format.yuan(-todayRemainingCents)}" else "今天还能花 ${M5Format.yuan(todayRemainingCents)}"
    return "今日已花 ${M5Format.yuan(todaySpentCents)} · $remaining"
}

/** A specific allocation may be outside the reserve window even if the amounts match. */
internal fun m13RepaymentNote(label: String, cents: Long, outstanding: Long): String {
    require(cents in 1..outstanding)
    return "$label\n现金减少 ${M5Format.yuan(cents)}，该笔还剩 ${M5Format.yuan(outstanding-cents)}。近期应还和预算按分配结果重算。"
}
