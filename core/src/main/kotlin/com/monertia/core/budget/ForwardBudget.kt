package com.monertia.core.budget

import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.lang.Math.addExact
import java.lang.Math.subtractExact
import java.time.LocalDate

/** Calendar projections are read-only. No estimated receipt is added to cash. */
object ForwardBudget {
    enum class Mode(val title: String) { CYCLE("周期"), BALANCED("均衡"), FULL("全面预留") }

    data class Settings(
        val mode: Mode = Mode.BALANCED,
        val protection: Long = 0,
        val floor: Long = 0,
        val target: Long? = null,
        val cycleLimit: Long? = null,
        val limitCycle: Long? = null,
        val spreadFull: Boolean = false
    ) {
        init {
            require(listOfNotNull(protection, floor, target, cycleLimit).all { it in 0..SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS })
            require(target == null || target >= floor) { "每日目标不能低于生活底线" }
            require((cycleLimit == null) == (limitCycle == null))
        }
    }

    data class Context(val settings: Settings, val necessary: Set<Long>, val rows: List<Occurrence>)
    data class Charge(val today: Long, val past: Long = 0, val later: Long = 0)
    data class Pressure(val firstDay: Long?, val gap: Long)
    data class Result(
        val settings: Settings, val charge: Charge, val extra: Long, val outsideLimit: Long,
        val reserve: Long, val available: Long, val quota: Long, val remaining: Long,
        val nextEnd: Long, val fullEnd: Long, val target: Long, val expectedIncome: Long,
        val nextBills: Long, val futureTotal: Long, val hard: Pressure, val living: Pressure,
        val late3: Pressure, val late7: Pressure, val missing: Pressure
    )

    /** daily() is the same signed daily slice as the M6 engine, zero for protected postings. */
    internal fun charge(
        input: CashflowBudgetEngine.Inputs, ctx: Context, spent: Long, today: Long,
        daily: (LedgerTransaction) -> Long
    ): Charge {
        val cycle = requireNotNull(input.cycle)
        val s = ctx.settings
        if (ctx.necessary.isEmpty() || s.mode == Mode.CYCLE || s.mode == Mode.FULL && !s.spreadFull) return Charge(spent)
        val length = Math.toIntExact(cycle.endEpochDay - cycle.startEpochDay + 1)
        val elapsed = Math.toIntExact(today - cycle.startEpochDay)
        val txs = input.transactions.filter { it.occurredAt <= input.now && !it.historicalOnly && it.status == TxStatus.POSTED }
        val refunds = txs.filter { it.refundOfTxId in ctx.necessary }.groupBy { it.refundOfTxId }
        var amount = spent
        var past = 0L
        var later = 0L
        for (tx in txs) {
            if (tx.id !in ctx.necessary || tx.type !in setOf(TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT)) continue
            val day = TimeX.epochDay(tx.occurredAt,input.zone)
            // Past cycles are closed. A later refund remains today's real credit.
            if (day !in cycle.startEpochDay..today) continue
            var net = daily(tx)
            if (net <= 0) continue
            if (day == today) amount = subtractExact(amount,net)
            for (refund in refunds[tx.id].orEmpty()) {
                val part = daily(refund)
                net = addExact(net,part)
                if (TimeX.epochDay(refund.occurredAt,input.zone) == today) amount = subtractExact(amount,part)
            }
            net = net.coerceAtLeast(0)
            val prior = BudgetTrial.cumulative(net,elapsed,length)
            val through = BudgetTrial.cumulative(net,elapsed+1,length)
            past = addExact(past,prior)
            amount = addExact(amount,through-prior)
            later = addExact(later,net-through)
        }
        return Charge(amount,past,later)
    }

    /** Exclude the portions covered by unapplied principal, unbilled and temporary reserves. */
    internal fun events(
        ctx: Context, credit: CreditEngineResult, covered: Map<Long,Long>,
        temporary: List<TempReserve>, end: Long, horizon: Long
    ): List<Pair<Long,Long>> = buildList {
        for (row in ctx.rows) {
            val date = row.date.toEpochDay()
            if (date in end+1..horizon && row.remaining > 0) add(date to if (row.rule.income) row.remaining else -row.remaining)
        }
        if (credit.state == CreditState.ESTIMATED) return@buildList
        for (p in credit.products) {
            val base = covered[p.accountId] ?: 0
            val tmp = temporary.filter { it.creditAccountId == p.accountId }.sumExactOf { it.effectiveCents }
            val already = maxOf(base,tmp)
            val afterCurrent = (p.unallocatedCents - p.qRawCents).coerceAtLeast(0)
            val afterUnbilled = (afterCurrent - p.unbilledCents).coerceAtLeast(0)
            var offset = addExact(afterUnbilled,already-base)
            val dates = p.bills.map { it.bill.dueDate to it.outstandingCents } +
                p.periods.filter { !it.includedInBill && !it.needsReview }.map { it.period.dueDate to it.outstandingCents }
            var total = 0L
            for ((date, debt) in dates.sortedBy { it.first }) {
                if (date <= end || debt <= 0) continue
                val applied = minOf(offset,debt)
                offset -= applied
                if (debt > applied) {
                    add(date to -(debt-applied))
                    total = addExact(total,debt-applied)
                }
            }
            // Incomplete profiles may contain a debt balance with no usable due date.
            val undated = (p.debtCents - already).coerceAtLeast(0) - total
            if (undated > 0) add(Long.MAX_VALUE to -undated)
        }
    }

    fun plan(
        settings: Settings, end: Long, length: Int, left: Int, net: Long, cap: Long?,
        charge: Charge, events: List<Pair<Long,Long>>
    ): Result {
        require(length in 1..36600 && left in 1..length)
        val nextEnd = end + length
        val fullEnd = maxOf(nextEnd,LocalDate.ofEpochDay(end).plusYears(1).toEpochDay())
        val due = LongArray(length)
        val income = LongArray(length)
        var full = 0L
        for ((date,delta) in events) {
            if (date <= end) continue
            if (delta < 0) full = subtractExact(full,delta)
            if (date > nextEnd) continue
            val i = (date-end-1).toInt()
            if (delta < 0) due[i] = subtractExact(due[i],delta)
            else income[i] = addExact(income[i],delta)
        }
        val expected = income.fold(0L,::addExact)
        val afterProtection = subtractExact(net,settings.protection)
        val pool = minOf(afterProtection.coerceAtLeast(0), cap?.coerceAtLeast(0) ?: Long.MAX_VALUE)
        val carry = afterProtection.coerceAtLeast(0) - pool
        val baseline = addExact(pool,charge.today).coerceAtLeast(0) / left
        val floor = settings.floor
        val target = settings.target ?: if (expected == 0L) floor else maxOf(floor,baseline)

        // Each date has two checkpoints. An incoming transfer cannot pay an earlier same-day debit.
        fun pressure(opening: Long, rate: Long, delay: Int = 0): Pressure {
            var balance = opening
            var low = 0L
            var first: Long? = null
            for (i in due.indices) {
                balance = subtractExact(balance,due[i])
                val before = balance
                if (i >= delay) balance = addExact(balance,income[i-delay])
                balance = subtractExact(balance,rate)
                low = minOf(low,before,balance)
                if (first == null && low < 0) first = end+i+1
            }
            return Pressure(first,Math.negateExact(low))
        }

        // Maximum common rate satisfying every intraday bound, with integer cents.
        var joint = minOf(target,pool/left)
        var balance = addExact(pool,carry)
        for (i in due.indices) {
            balance = subtractExact(balance,due[i])
            joint = minOf(joint,balance.coerceAtLeast(0)/(left+i))
            balance = addExact(balance,income[i])
            joint = minOf(joint,balance.coerceAtLeast(0)/(left+i+1))
        }
        fun room(rate: Long) = if (rate > pool/left) 0L else pool-rate*left
        val additional = when (settings.mode) {
            Mode.CYCLE -> 0L
            Mode.FULL -> (full-carry).coerceAtLeast(0)
            Mode.BALANCED -> {
                val soft = room(baseline-baseline/5)
                val minimum = pressure(carry,minOf(floor,joint)).gap
                minOf(room(floor),maxOf(minimum,minOf(soft,pressure(carry,joint).gap)))
            }
        }
        val reserve = addExact(settings.protection,addExact(carry,additional))
        val free = subtractExact(net,reserve)
        val buffer = addExact(carry,minOf(pool,additional))
        val raw = Math.floorDiv(addExact(addExact(free,charge.today),charge.later),left.toLong())
        val remaining = minOf(subtractExact(raw,charge.today),free.coerceAtLeast(0))
        val quota = addExact(remaining,charge.today)
        return Result(settings,charge,additional,carry,reserve,free,quota,remaining,nextEnd,fullEnd,
            target,expected,due.fold(0L,::addExact),full,pressure(buffer,0),pressure(buffer,target),
            pressure(buffer,target,3),pressure(buffer,target,7),pressure(buffer,target,length))
    }
}
