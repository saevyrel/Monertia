package com.monertia.core.credit

import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.time.LocalDate
import java.time.YearMonth

/**
 * M6 普通月付规则（纯日期/金额模型，不依赖 Android）：
 * - NATURAL_MONTH：自然月消费，次月 [repaymentDay] 日还；短月取月末，12 月消费跨年到次年 1 月；
 * - STATEMENT_CYCLE：按账单周期还。每月 [statementDay] 日结账，次月 [repaymentDay] 日还；
 * - UNSET：暂不设置，不预测日期。
 *
 * 所有日期都按“本地日历日”计算，生成 epochDay；只用于预测/排期，不凭空生成正式消费或还款流水。
 */
enum class CreditRepaymentRule(val key: String, val label: String) {
    NATURAL_MONTH("NATURAL_MONTH", "当月消费，次月还"),
    STATEMENT_CYCLE("STATEMENT_CYCLE", "按账单周期还"),
    UNSET("UNSET", "稍后设置");

    companion object {
        fun fromKey(raw: String?): CreditRepaymentRule =
            entries.firstOrNull { it.key == raw || it.name == raw } ?: UNSET
    }
}

data class MonthlyScheduleItem(
    val periodKey: String,
    val dueEpochDay: Long,
    val amountCents: Long,
    val sourceTxIds: List<Long> = emptyList()
)

object MonthlyCreditSchedule {
    /** 补录/排期备注里的历史起点：`M6_REVIEW_BEFORE=<epochDay>`。 */
    private val REVIEW_BEFORE = Regex("M6_REVIEW_BEFORE=(\\d+)")
    private val PAST_COUNT = Regex("[;]past=(\\d+)")
    private val TOTAL_COUNT = Regex("M6_BACKFILL:[^;]*total=(\\d+)")
    private val REMAIN_COUNT = Regex("[;]remain=(\\d+)")

    /**
     * M6：legacy 计划的“历史未知”分界 epochDay。
     * - 返回 null：已物化期次都是“明确到期”，到期未付才判逾期（M6_BACKFILL 新式补录/修正/导入）。
     * - 返回 epochDay：dueDate 早于该日的未还期次属于历史未知，标 needsReview，不判逾期。
     *   旧版 `recordLegacyPlan` 与旧数据没有 `M6_BACKFILL` 标记，回退到计划创建日 startEpochDay。
     */
    fun reviewBeforeEpochDay(legacy: Boolean, note: String, startEpochDay: Long): Long? {
        if (!legacy) return null
        REVIEW_BEFORE.find(note)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
        if (note.contains("M6_BACKFILL")) return null
        return startEpochDay
    }

    /** 补录/导入备注里的“已过期数”（未物化为期次，不推定逾期）。 */
    fun historicalPeriodsOf(note: String): Int =
        PAST_COUNT.find(note)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    /** 备注里的原始总期数（补录/导入）；解析失败返回 fallback。 */
    fun originalPeriodsOf(note: String, fallback: Int): Int =
        TOTAL_COUNT.find(note)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: fallback

    /** 备注里的剩余期数（补录/导入）；解析失败返回 fallback。 */
    fun remainingPeriodsOf(note: String, fallback: Int): Int =
        REMAIN_COUNT.find(note)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: fallback

    fun clampDay(year: Int, month: Int, day: Int): LocalDate {
        val ym = YearMonth.of(year, month)
        return ym.atDay(day.coerceIn(1, ym.lengthOfMonth()))
    }

    /** 生成某笔消费在给定规则下的到期日（epochDay）。 */
    fun dueDateFor(
        rule: CreditRepaymentRule,
        statementDay: Int?,
        repaymentDay: Int?,
        occurredEpochDay: Long
    ): Long? {
        if (rule == CreditRepaymentRule.UNSET) return null
        val dueDay = repaymentDay?.takeIf { it in 1..31 } ?: return null
        val occurred = LocalDate.ofEpochDay(occurredEpochDay)
        val statementMonth = when (rule) {
            CreditRepaymentRule.NATURAL_MONTH -> occurred.let { YearMonth.of(it.year, it.monthValue) }.plusMonths(1)
            CreditRepaymentRule.STATEMENT_CYCLE -> {
                val cut = statementDay?.takeIf { it in 1..31 } ?: 1
                val cutThisMonth = clampDay(occurred.year, occurred.monthValue, cut)
                if (!occurred.isAfter(cutThisMonth)) {
                    YearMonth.of(occurred.year, occurred.monthValue)
                } else {
                    YearMonth.of(occurred.year, occurred.monthValue).plusMonths(1)
                }.plusMonths(1)
            }
            CreditRepaymentRule.UNSET -> return null
        }
        return clampDay(statementMonth.year, statementMonth.monthValue, dueDay).toEpochDay()
    }

    /** 账单周期结账日：消费归属的结账月。 */
    fun statementDateFor(
        rule: CreditRepaymentRule,
        statementDay: Int?,
        occurredEpochDay: Long
    ): Long? {
        if (rule != CreditRepaymentRule.STATEMENT_CYCLE) return null
        val cut = statementDay?.takeIf { it in 1..31 } ?: return null
        val occurred = LocalDate.ofEpochDay(occurredEpochDay)
        val cutThisMonth = clampDay(occurred.year, occurred.monthValue, cut)
        val cutDate = if (!occurred.isAfter(cutThisMonth)) cutThisMonth else YearMonth.of(occurred.year, occurred.monthValue).plusMonths(1).let { clampDay(it.year, it.monthValue, cut) }
        return cutDate.toEpochDay()
    }

    fun periodKey(dueEpochDay: Long): String {
        val d = LocalDate.ofEpochDay(dueEpochDay)
        return "%04d-%02d".format(d.year, d.monthValue)
    }

    /**
     * 将未出账消费按到期月份归并；相同年月合并为一项。缺失日期的项目（UNSET）不进入预测。
     */
    fun groupUnbilled(
        rule: CreditRepaymentRule,
        statementDay: Int?,
        repaymentDay: Int?,
        items: List<Triple<Long, Long, Long>> // txId, occurredEpochDay, remainingCents
    ): List<MonthlyScheduleItem> {
        if (rule == CreditRepaymentRule.UNSET) return emptyList()
        val grouped = linkedMapOf<Long, MutableList<Pair<Long, Long>>>()
        for ((txId, day, amount) in items) {
            if (amount <= 0) continue
            val due = dueDateFor(rule, statementDay, repaymentDay, day) ?: continue
            grouped.getOrPut(due) { mutableListOf() }.add(txId to amount)
        }
        return grouped.entries.sortedBy { it.key }.map { (due, rows) ->
            MonthlyScheduleItem(
                periodKey = periodKey(due),
                dueEpochDay = due,
                amountCents = rows.sumExactOf { it.second },
                sourceTxIds = rows.map { it.first }
            )
        }
    }

    /** 把剩余待还按剩余期数拆分：首期拿余数，其余各期等额（尾差留在首期，总额严格相等）。 */
    fun splitRemaining(totalCents: Long, remainingPeriods: Int): List<Long> {
        require(totalCents >= 0)
        require(remainingPeriods >= 1)
        val base = totalCents / remainingPeriods
        val first = base + totalCents % remainingPeriods
        return List(remainingPeriods) { index -> if (index == 0) first else base }
    }

    /** 按到期日逐月生成首期之后的期次日（当月同日，短月取月末）。 */
    fun monthlyDueDates(firstDueEpochDay: Long, count: Int): List<Long> {
        require(count >= 1)
        val first = LocalDate.ofEpochDay(firstDueEpochDay)
        return List(count) { index ->
            val ym = YearMonth.of(first.year, first.monthValue).plusMonths(index.toLong())
            clampDay(ym.year, ym.monthValue, first.dayOfMonth).toEpochDay()
        }
    }

    fun describeRule(
        rule: CreditRepaymentRule,
        statementDay: Int?,
        repaymentDay: Int?,
        todayEpochDay: Long
    ): String {
        val today = LocalDate.ofEpochDay(todayEpochDay)
        val nextMonth = YearMonth.of(today.year, today.monthValue).plusMonths(1)
        return when (rule) {
            CreditRepaymentRule.UNSET -> "先记录余额，日期可以以后再填。"
            CreditRepaymentRule.NATURAL_MONTH -> {
                val d = repaymentDay ?: return "设置次月还款日后显示预计还款日。"
                val due = clampDay(nextMonth.year, nextMonth.monthValue, d)
                "${today.monthValue} 月消费预计 ${due.monthValue} 月 ${due.dayOfMonth} 日还，短月取月末。"
            }
            CreditRepaymentRule.STATEMENT_CYCLE -> {
                val cut = statementDay ?: return "设置账单日后显示结账与还款日。"
                val due = repaymentDay ?: return "设置次月还款日后显示预计还款日。"
                val cutDate = clampDay(today.year, today.monthValue, cut)
                "每月 $cut 日结账，账单次月 $due 日还（短月取月末）。"
            }
        }
    }
}
