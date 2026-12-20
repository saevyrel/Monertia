package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.budget.ForwardBudget
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*

/** A read-only projection of the exact calibration and cycle edit applied on save. */
@ConsistentCopyVisibility
data class ReferenceBudgetPreview internal constructor(
    val cashCents: Long, val days: Int, val end: Long, val accountName: String,
    val target: Long, val remaining: Long, val quota: Long, val estimated: Boolean,
    val settings: ForwardBudget.Settings?, val due: Long,
    internal val defaultId: Long?, internal val balances: Map<Long, Long>,
    internal val currentCycle: BudgetCycle?
)

internal suspend fun MonertiaRepository.previewReferenceBudget(
    cash: Long, days: Int, now: Long = System.currentTimeMillis()
): ReferenceBudgetPreview = db.withTransaction {
    require(cash >= 0 && days in 1..3660) { "请核对资金和天数" }
    SafeMoneyMath.requireWithinCeiling(cash)
    val source = loadAll()
    val eligible = source.accounts.filter { it.kind == AccountKind.CASH && it.includeInAvailable && !it.archived }
    val meta = db.appMetaDao().get(MonertiaRepository.META_DEFAULT_ACCOUNT)?.toLongOrNull()
    val default = eligible.firstOrNull { it.id == meta } ?: eligible.firstOrNull()
    val balances = eligible.associate {
        it.id to LedgerEngine.balanceAt(it.id, source.snapshots, source.transactions, now)
    }
    val target = referenceAccountTarget(cash, balances, default?.id)
    val account = default ?: Account(-1L, MonertiaRepository.DEFAULT_CASH_NAME, AccountKind.CASH)
    val accounts = if (default == null) source.accounts + account else source.accounts
    val snapshots = source.snapshots + BalanceSnapshot(Long.MAX_VALUE, account.id, now, target, SnapshotReason.CALIBRATION)
    val day = TimeX.epochDay(now, zone)
    val end = day + days - 1
    val active = db.cycleDao().latestActive()?.toDomain()
    val cycle = active?.copy(endEpochDay = end) ?: BudgetCycle(-1L, day, end, createdAt = now)
    require(cycle.startEpochDay <= day) { "周期还未开始，请先核对日期" }
    val first = db.appMetaDao().get(MonertiaRepository.META_ONBOARDING) != "true"
    val prefs = if (first && source.preferences.settings == null)
        source.preferences.copy(settings = ForwardBudget.Settings()) else source.preferences
    val data = source.copy(accounts = accounts, snapshots = snapshots, preferences = prefs, cycle = cycle)
    val calendar = data.calendar(now, zone)
    require(!calendar.damaged && !prefs.damaged) { "预算设置或计划异常，请先检查账本" }
    val credit = loadCreditInputs(now).copy(accounts = accounts, snapshots = snapshots, daysLeft = days)
    val result = CashflowBudgetEngine.evaluate(CashflowBudgetEngine.Inputs(
        accounts = accounts, snapshots = snapshots,
        transactions = calendar.budgetTransactions().filter { !it.historicalOnly },
        emergency = data.emergency, fixedCosts = calendar.budgetRows(data.fixedCosts, cycle, zone),
        cycle = cycle, existingPlan = active?.let { db.dayPlanDao().get(it.id, day)?.toDomain() },
        credit = credit, now = now, zone = zone, recalcReason = "重新设置资金与天数",
        tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)),
        previousTrace = db.appMetaDao().get(META_BUDGET_TRACE)?.let { BudgetTrace.decode(it) },
        forward = prefs.context(calendar)
    ))
    require(result.status == BudgetStatus.ACTIVE || result.status == BudgetStatus.ESTIMATED) {
        "暂时无法计算，请核对资金和周期"
    }
    ReferenceBudgetPreview(cash, days, end, account.name, target, result.m6TodayRemainingCents,
        result.m6ReferenceQuotaCents, result.status == BudgetStatus.ESTIMATED, prefs.settings,
        result.m6CreditReservedCents, default?.id, balances, active)
}

internal fun referenceAccountTarget(cash: Long, balances: Map<Long, Long>, default: Long?): Long {
    val otherTotal = balances.entries.filter { it.key != default }
        .fold(java.math.BigInteger.ZERO) { sum, row -> sum + row.value.toBigInteger() }
    val target = cash.toBigInteger() - otherTotal
    require(SafeMoneyMath.isWithinLongRange(target)) { "校准余额超出范围" }
    return target.toLong().also { SafeMoneyMath.requireWithinCeiling(it, "校准余额") }
}
