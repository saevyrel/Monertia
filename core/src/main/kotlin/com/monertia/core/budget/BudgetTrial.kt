package com.monertia.core.budget

import java.math.BigInteger

/** Independent M10 trial. All money in cents. Never mutates a ledger or day plan. */
object BudgetTrial {
    enum class Mode { CYCLE, BALANCED, FULL }

    // Only the uncovered portion of a dated obligation belongs here.
    data class Due(val key: String, val day: Int, val cents: Long)
    data class Day(val income: Long = 0, val trusted: Boolean = false)
    data class Purchase(
        val net: Long, val necessary: Boolean, val boughtToday: Boolean,
        val alreadyReserved: Boolean = false
    )
    data class Input(
        val cashNow: Long, val protected: Long, val currentDue: Long,
        val length: Int, val left: Int, val next: List<Day>, val future: List<Due>,
        val floor: Long, val sharePercent: Int, val purchases: List<Purchase> = emptyList(),
        val earmarked: Long = 0
    )
    data class Result(
        val mode: Mode, val extra: Long, val gap: Long, val beforeIncome: Long,
        val actualToday: Long, val chargedToday: Long, val past: Long, val later: Long,
        val free: Long, val reference: Long, val remaining: Long, val firstShortDay: Int?
    )

    private fun Iterable<Long>.total() = fold(0L, Math::addExact)

    /** Cumulative rounding puts the odd cents in deterministic slots, including the last day. */
    fun cumulative(net: Long, elapsed: Int, length: Int): Long {
        require(length > 0 && elapsed in 0..length && net >= 0)
        return (BigInteger.valueOf(net) * elapsed.toBigInteger() / length.toBigInteger()).toLong()
    }

    fun compare(x: Input, spreadFull: Boolean = false): List<Result> = with(x) {
        require(length > 0 && left in 1..length && next.isNotEmpty() && sharePercent in 0..100)
        require(listOf(protected,currentDue,floor,earmarked).all { it >= 0 })
        require(next.all { it.income >= 0 } && purchases.all { it.net >= 0 })
        val dues = future.distinct()
        require(dues.all { it.day > 0 && it.cents >= 0 && it.key.isNotBlank() })
        require(dues.distinctBy { it.key }.size == dues.size)
        val byDay = dues.groupBy { it.day }
        val full = Math.subtractExact(dues.map { it.cents }.total(),earmarked).coerceAtLeast(0)
        var deficit = -earmarked
        var pre = 0L
        var received = false
        val peaks = next.mapIndexed { i, day ->
            val due = byDay[i+1].orEmpty().map { it.cents }.total()
            deficit = Math.addExact(deficit,due)
            val before = deficit
            if (!received) pre = maxOf(pre,before)
            if (day.trusted && day.income > 0) {
                deficit = Math.subtractExact(deficit,day.income)
                received = true
            }
            deficit = Math.addExact(deficit,floor)
            if (!received) pre = maxOf(pre,deficit)
            maxOf(before,deficit)
        }
        val gap = peaks.max().coerceAtLeast(0)
        val target = maxOf(pre,cumulative(gap,sharePercent,100))
        val pool = listOf(cashNow,-protected,-currentDue,-earmarked).total()
        val room = (pool.coerceAtLeast(0) - Math.multiplyExact(floor,left.toLong())).coerceAtLeast(0)
        val actual = purchases.filter { it.boughtToday }.map { it.net }.total()
        Mode.entries.map { mode ->
            val extra = when (mode) {
                Mode.CYCLE -> 0L
                Mode.BALANCED -> minOf(target,room)
                Mode.FULL -> full
            }
            var charged = 0L
            var past = 0L
            var later = 0L
            for (p in purchases.filterNot { it.alreadyReserved }) {
                val spread = p.necessary && (mode == Mode.BALANCED || mode == Mode.FULL && spreadFull)
                if (spread) {
                    val prior = cumulative(p.net,length-left,length)
                    val through = cumulative(p.net,length-left+1,length)
                    past = Math.addExact(past,prior)
                    charged = Math.addExact(charged,through-prior)
                    later = Math.addExact(later,p.net-through)
                } else if (p.boughtToday) charged = Math.addExact(charged,p.net)
            }
            val free = Math.subtractExact(pool,extra)
            // Real cash is already net of the purchase. Only reconstruct the display reference.
            val reference = Math.floorDiv(listOf(free,charged,later).total(),left.toLong())
            val remaining = Math.subtractExact(reference,charged).coerceAtMost(free.coerceAtLeast(0))
            Result(mode,extra,gap,pre,actual,charged,past,later,free,reference,remaining,
                peaks.indexOfFirst { it > extra }.takeIf { it >= 0 }?.plus(1))
        }
    }
}
