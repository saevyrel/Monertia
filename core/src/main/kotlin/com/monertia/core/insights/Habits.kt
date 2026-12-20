package com.monertia.core.insights

import com.monertia.core.model.*
import java.time.*
import java.text.Normalizer
import java.util.Locale
import kotlin.math.*

object Habits {
    data class Model(val samples: Int, val normal: Long?, val weekday: Int = 1000, val weekend: Int = 1000)
    data class Profile(val model: Model, val weeks: Int, val gain: Long, val latestWin: Boolean, val complete: Boolean) {
        val useWeights get() = model.normal != null && weeks>=4 && gain>100 && latestWin && complete
    }
    // Retain only the facts that actually contributed, in model order. No second UI approximation.
    data class Guess(val label: String, val support: List<Boolean>, val days: Int) {
        val votes get() = support.count { it }
        val total get() = support.size
    }
    data class Candidate(
        val name: String, val next: LocalDate, val amount: Long, val income: Boolean,
        val evidence: List<Pair<LocalDate, Long>>
    )

    private val spaces = Regex("\\s+")
    fun key(value: String) = Normalizer.normalize(value,Normalizer.Form.NFKC).trim()
        .replace(spaces," ").lowercase(Locale.ROOT)

    private fun Fact.knownAt(zone: ZoneId) = Instant.ofEpochMilli(maxOf(tx.createdAt,
        tx.editedAt ?: tx.createdAt,tx.occurredAt)).atZone(zone).toLocalDate()

    // Only observed purchase days enter the denominator. A missing day cannot certify zero spend.
    private fun daily(rows: List<Fact>, first: LocalDate, until: LocalDate, knownBefore: LocalDate,
                      zone: ZoneId): Map<LocalDate,Long> {
        val known = rows.filter { it.date < until && it.knownAt(zone)<knownBefore && !it.income && !it.fee && !it.fixed }
        val returned = known.filter { it.refund }.groupBy { it.tx.refundOfTxId }
            .mapValues { e -> e.value.fold(0L) { a,f -> Math.addExact(a,f.tx.amountCents) } }
        val totals = mutableMapOf<LocalDate,Long>()
        known.filter { !it.refund && it.date>=first }.forEach {
            val cost = (it.expense-(returned[it.tx.id] ?: 0)).coerceAtLeast(0)
            totals[it.date] = Math.addExact(totals[it.date] ?: 0,cost)
        }
        return totals.filterValues { it>0 }
    }

    private fun LocalDate.rest() = dayOfWeek.value>=6
    private fun fit(rows: List<Fact>, end: LocalDate,zone: ZoneId): Model {
        val days = daily(rows,end.minusWeeks(8),end,end,zone)
        if (days.size<35 || DayOfWeek.entries.any { d -> days.keys.count { it.dayOfWeek==d }<3 } ||
            days.keys.max()<end.minusDays(4)) return Model(days.size,null)
        val values = days.values.sorted()
        fun q(p: Int) = values[(values.size-1)*p/4].toDouble()
        val cap = max(q(2)+3000,q(3)+3*(q(3)-q(1)))
        var work = 0.0
        var rest = 0.0
        var workN = 0.0
        var restN = 0.0
        for ((date,cents) in days) {
            val weight = 0.5.pow((end.toEpochDay()-date.toEpochDay()-1)/21.0)
            val cost = min(cap,cents.toDouble())*weight
            if (date.rest()) { rest+=cost; restN+=weight } else { work+=cost; workN+=weight }
        }
        val mean = (work+rest)/(workN+restN)
        fun weight(total: Double,n: Double) = (((total/mean+8)/(n+8)).coerceIn(.55,1.65)*1000).roundToInt()
        return Model(days.size,mean.roundToLong(),weight(work,workN),weight(rest,restN))
    }

    // Whole cents, largest remainder with stable date order. Multiplication may exceed Long.
    fun allocate(pool: Long,dates: List<LocalDate>,model: Model?,floor: Long = 0): List<Long> {
        require(pool>=0 && dates.size in 1..3660 && floor>=0)
        val base = min(floor,pool/dates.size)
        val free = (pool-base*dates.size).toBigInteger()
        val weights = dates.map { if (model==null) 1000 else if (it.rest()) model.weekend else model.weekday }
        require(weights.all { it in 550..1650 })
        val divisor = weights.sum().toBigInteger()
        val parts = weights.map { (it.toBigInteger()*free).divideAndRemainder(divisor) }
        val results = parts.map { base+it[0].toLong() }.toMutableList()
        val extra = (pool-results.sum()).toInt()
        parts.indices.sortedByDescending { parts[it][1] }.take(extra).forEach { results[it]++ }
        return results
    }

    fun profile(input: List<Fact>,today: LocalDate,zone: ZoneId): Profile {
        val rows = input.filter { it.date>=today.minusWeeks(24) && it.date<today }
        val current = fit(rows,today,zone)
        val gains = mutableListOf<Double>()
        for (week in 16 downTo 1) {
            val start = today.minusWeeks(week.toLong())
            val then = fit(rows,start,zone)
            if (then.normal==null) continue
            val target = daily(rows,start,start.plusWeeks(1),today,zone)
            if (target.size!=7) continue
            val dates = target.keys.sorted()
            val pool = target.values.fold(0L,Math::addExact)
            fun error(m: Model?): Double {
                val allocation = allocate(pool,dates,m)
                return dates.indices.sumOf { abs(allocation[it]-target.getValue(dates[it])).toDouble() }/7
            }
            gains.add(error(null)-error(then))
        }
        // No historical advantage from a late import. Require recent wins, too.
        return Profile(current,gains.size,if (gains.isEmpty()) 0 else gains.average().roundToLong(),
            gains.takeLast(2).all { it>0 },daily(rows,today.minusWeeks(1),today,today,zone).size==7)
    }

    private val generic = setOf("其他","其它","未分类","消费","收入","支出","未知","转账","退款","还款")
    fun unclassified(value: String?) = value.isNullOrBlank() || value.trim() in generic
    private fun validMerchant(store: String) = store.length in 2..60 &&
        store !in setOf("未知商户","微信支付","支付宝","财付通","付款","收款","美团","淘宝","京东") &&
        store.any { it.isLetter() }

    // Labels need distinct dates. Ignore refunds and exclude the edited transaction from its own vote.
    fun guess(rows: List<Fact>,merchant: String,income: Boolean,exclude: Long?,now: Long): Guess? {
        val name = key(merchant)
        if (!validMerchant(name)) return null
        val history = rows.asSequence().filter { f ->
            f.income==income && !f.refund && !f.fee && f.tx.id!=exclude &&
                f.tx.occurredAt in (now-180L*86400000)..now && f.tx.createdAt<=now &&
                (f.tx.editedAt ?: f.tx.createdAt)<=now && key(f.store)==name &&
                !unclassified(f.category) && f.category.length<=20
        }.sortedByDescending { it.tx.occurredAt }.take(20).toList()
        val best = history.groupBy { it.category }.maxByOrNull { it.value.size } ?: return null
        if (best.value.distinctBy { it.date }.size<3 || best.value.size*5<history.size*4 ||
            history.first().category!=best.key) return null
        return Guess(best.key, history.map { it.category == best.key }, best.value.distinctBy { it.date }.size)
    }

    fun monthly(rows: List<Fact>,today: LocalDate,existing: Set<String>): List<Candidate> {
        val names = existing.map(::key).toSet()
        val returned = rows.mapNotNull { it.tx.refundOfTxId }.toSet()
        return rows.filter { !it.fixed && !it.refund && !it.fee && it.tx.id !in returned &&
            it.date<=today && it.date>=today.minusMonths(5) && validMerchant(key(it.store)) && key(it.store) !in names }
            .groupBy { key(it.store) to it.income }.values.mapNotNull { group ->
                if (group.size !in 3..6) return@mapNotNull null
                val sorted = group.sortedBy { it.date }
                val last = sorted.last()
                val anchor = sorted.maxOf { it.date.dayOfMonth }
                fun due(month: YearMonth) = month.atDay(minOf(anchor,month.lengthOfMonth()))
                val next = due(YearMonth.from(last.date).plusMonths(1))
                if (next<today || sorted.withIndex().any { (i,f) -> f.tx.amountCents!=last.tx.amountCents ||
                    f.date!=due(YearMonth.from(sorted.first().date).plusMonths(i.toLong())) }) null
                else Candidate(last.store, next, last.tx.amountCents, last.income, sorted.map { it.date to it.tx.id })
            }.sortedBy { it.next }
    }
}
