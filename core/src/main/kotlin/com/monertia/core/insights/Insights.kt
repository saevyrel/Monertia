package com.monertia.core.insights

import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.time.*
import java.time.temporal.ChronoUnit

enum class Span(val title: String) {
    DAY("当天"), SEVEN("近七天"), WEEK("自然周"), MONTH("月"), YEAR("年"), CUSTOM("自选")
}

data class Window(val span: Span, val start: LocalDate, val end: LocalDate) {
    val days = ChronoUnit.DAYS.between(start,end)+1
    init { require(days in 1..366) }

    fun shift(n: Long): Window = when (span) {
        Span.MONTH -> at(span,start.plusMonths(n))
        Span.YEAR -> at(span,start.plusYears(n))
        else -> copy(start=start.plusDays(n*days),end=end.plusDays(n*days))
    }

    companion object {
        fun at(span: Span, date: LocalDate): Window {
            val first = when (span) {
                Span.DAY -> date
                Span.SEVEN -> date.minusDays(6)
                Span.WEEK -> date.minusDays(date.dayOfWeek.value-1L)
                Span.MONTH -> date.withDayOfMonth(1)
                Span.YEAR -> date.withDayOfYear(1)
                Span.CUSTOM -> date.minusDays(29)
            }
            return Window(span,first,when (span) {
                Span.MONTH -> first.plusMonths(1).minusDays(1)
                Span.WEEK -> first.plusDays(6)
                Span.YEAR -> first.plusYears(1).minusDays(1)
                else -> date
            })
        }
    }
}

enum class Metric(val title: String) { OUT("支出"), IN("收入"), NET("净额") }
enum class Axis(val title: String) {
    CATEGORY("分类"), STORE("商户"), ACCOUNT("账户"), CHANNEL("渠道"),
    NEED("必要性"), FIXED("固定性"), METHOD("收付方式"), ORIGIN("来源")
}

data class Fact(
    val tx: LedgerTransaction, val time: LocalDateTime, val category: String, val store: String,
    val account: String, val channel: String, val fixed: Boolean, val necessary: Boolean, val fee: Boolean
) {
    val date get() = time.toLocalDate()
    val income = tx.type == TxType.INCOME
    val refund = tx.type == TxType.REFUND_CASH || tx.type == TxType.REFUND_CREDIT
    val expense = tx.netExpense()
    fun value(metric: Metric) = when (metric) {
        Metric.IN -> if (income) tx.amountCents else 0
        Metric.OUT -> expense
        Metric.NET -> if (income) tx.amountCents else -expense
    }
    fun label(axis: Axis) = when (axis) {
        Axis.CATEGORY -> category
        Axis.STORE -> store
        Axis.ACCOUNT -> account
        Axis.CHANNEL -> channel
        Axis.NEED -> if (income) "收入" else if (necessary) "必要" else "未标必要"
        Axis.FIXED -> if (fixed) "固定" else "其他"
        Axis.METHOD -> when {
            fee -> "信用费用"
            income -> "收入"
            tx.type == TxType.EXPENSE_CREDIT || tx.type == TxType.REFUND_CREDIT -> "信用"
            else -> "现金"
        }
        Axis.ORIGIN -> when {
            tx.historicalOnly -> "历史导入"
            tx.source == TxSource.IMPORT -> "导入"
            tx.source == TxSource.AUTO -> "自动记账"
            tx.source == TxSource.PENDING_CONFIRM -> "通知确认"
            else -> "手动"
        }
    }
}

private fun LedgerTransaction.netExpense(): Long = when (type) {
    TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT -> amountCents
    TxType.REFUND_CASH, TxType.REFUND_CREDIT -> -amountCents
    TxType.INCOME, TxType.TRANSFER, TxType.REPAYMENT -> 0L
}

/** A historical-only transaction counts in analytics, never in the daily budget. */
private fun insightRows(transactions: List<LedgerTransaction>, now: Long, from: Long = Long.MIN_VALUE): Map<Long, LedgerTransaction> {
    val reversed = transactions.asSequence().filter { it.status == TxStatus.POSTED && it.occurredAt <= now }
        .mapNotNull { it.reversalOfTxId }.toSet()
    return transactions.asSequence().filter { it.occurredAt in from..now && it.status == TxStatus.POSTED &&
        it.reversalOfTxId == null && it.id !in reversed && it.type != TxType.TRANSFER && it.type != TxType.REPAYMENT }
        .associateBy { it.id }
}

/** Same rows as a DAY/OUT drilldown, without materializing every category or sorting the entire book. */
fun todayNetExpense(transactions: List<LedgerTransaction>, now: Long, zone: ZoneId): Long =
    insightRows(transactions,now,TimeX.startOfDay(now,zone)).values
        .fold(0L) { total, entry -> Math.addExact(total,entry.netExpense()) }

fun facts(
    transactions: List<LedgerTransaction>, now: Long, zone: ZoneId, accounts: List<Account> = emptyList(),
    fixed: Set<Long> = emptySet(), necessary: Set<Long> = emptySet(), fees: Set<Long> = emptySet()
): List<Fact> {
    val names = accounts.associate { it.id to it.name }
    val valid = insightRows(transactions,now)
    fun clean(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() }
    return valid.values.map { tx ->
        val source = valid[tx.refundOfTxId] ?: tx
        val account = tx.fundingAccountId ?: tx.postings.singleOrNull()?.accountId ?: source.fundingAccountId
        val fee = source.id in fees
        Fact(tx,Instant.ofEpochMilli(tx.occurredAt).atZone(zone).toLocalDateTime(),
            if (fee) "信用费用" else clean(source.category) ?: clean(tx.category) ?: "未分类",
            clean(source.merchant) ?: clean(tx.merchant) ?: "未知商户",
            account?.let { (names[it] ?: "账户") + " · #" + it } ?: "未知账户",
            clean(tx.channel) ?: clean(source.channel) ?: "未知渠道",
            source.id in fixed || source.allocations.any { it.funding == Funding.FIXED_RESERVE },
            source.id in necessary,fee)
    }.sortedByDescending { it.tx.occurredAt }
}

data class Slice(val label: String, val rows: List<Fact>, val metric: Metric, val future: Boolean = false) {
    val amount = rows.fold(0L) { total,row -> Math.addExact(total,row.value(metric)) }
}

class Insights(val window: Window, val metric: Metric, facts: List<Fact>, val now: LocalDateTime, parts: Boolean = false) {
    val current = facts.filter { it.date in window.start..window.end && it.time <= now }
    private fun select(rows: List<Fact>) = rows.filter { metric == Metric.NET || it.income == (metric == Metric.IN) }
    val total = Slice(metric.title,select(current),metric)
    val previousWindow = window.shift(-1)
    // A partial window compares elapsed calendar days and the current local time.
    val cutoff = if (now.toLocalDate() > window.end) previousWindow.end.atTime(LocalTime.MAX)
        else minOf(previousWindow.end.atTime(LocalTime.MAX),
            now.minusDays(ChronoUnit.DAYS.between(previousWindow.start,window.start)))
    val previous = Slice("上期",select(facts.filter { it.date >= previousWindow.start && it.time <= cutoff }),metric)
    init {
        // Bound every subset, including a drill-down following an edit.
        (current + previous.rows).fold(0L) { sum,f -> Math.addExact(sum,f.tx.amountCents) }
    }
    val largest = total.rows.maxByOrNull { it.tx.amountCents }?.let { Slice("单笔最大",listOf(it),metric) }
    private val hourly = window.span == Span.DAY
    private val yearly = window.span == Span.YEAR
    val cells: List<Slice> = run {
        val groups = total.rows.groupBy {
            when {
                hourly -> it.time.hour
                yearly -> it.date.monthValue-1
                else -> ChronoUnit.DAYS.between(window.start,it.date).toInt()
            }
        }
        val count = if (hourly) 24 else if (yearly) 12 else window.days.toInt()
        List(count) { i ->
            val start = when {
                hourly -> window.start.atTime(i,0)
                yearly -> window.start.plusMonths(i.toLong()).atStartOfDay()
                else -> window.start.plusDays(i.toLong()).atStartOfDay()
            }
            val label = when {
                hourly -> i.toString()+"时"
                yearly -> (i+1).toString()+"月"
                else -> start.monthValue.toString()+"/"+start.dayOfMonth
            }
            Slice(label,groups[i].orEmpty(),metric,start > now)
        }
    }
    val bars = if (hourly && parts) listOf(0..5,6..10,11..13,14..17,18..23).mapIndexed { i,hours ->
        Slice(listOf("凌晨","早","午","下午","晚")[i]+" "+hours.first+"–"+hours.last,
            hours.flatMap { cells[it].rows },metric,cells[hours.first].future)
    } else cells
    // A missing category in a period with actual records contributes zero to the change.
    val mainShift: Pair<String,Long>? = if (previous.rows.isEmpty() || total.rows.isEmpty()) null else run {
        val before = previous.rows.groupBy { it.category }.mapValues { e -> e.value.sumExactOf { it.value(metric) } }
        val after = total.rows.groupBy { it.category }.mapValues { e -> e.value.sumExactOf { it.value(metric) } }
        (before.keys + after.keys).map { key -> key to ((after[key] ?: 0L)-(before[key] ?: 0L)) }
            .filter { it.second!=0L }.maxByOrNull { kotlin.math.abs(it.second) }
    }
    val peak = bars.filter { it.rows.isNotEmpty() }.maxByOrNull { it.amount }
    fun ranks(axis: Axis) = total.rows.groupBy { it.label(axis) }.map { (name,rows) ->
        Slice(name,rows,metric)
    }.sortedByDescending { it.amount }

    fun out(label: String,include: (Fact)->Boolean) = Slice(label,current.filter { !it.income && include(it) },Metric.OUT)
    val spending = out("净支出") { true }
    val gross = out("消费原额") { !it.refund }
    val fixed = out("固定支出原额") { !it.refund && it.fixed }
    val refunds = out("退款冲减") { it.refund }
    val fees = out("信用费用净额") { it.fee }
    private val baseline = facts.filter { it.date < window.start && it.date >= window.start.minusDays(90) && it.expense > 0 }
        .map { it.expense }.sorted()
    val median = if (baseline.size >= 10) baseline[baseline.size/2] else null
    val unusual = out("较大支出") { median != null && it.expense.toBigInteger() > median.toBigInteger()*3.toBigInteger() }
}
