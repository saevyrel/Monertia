package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.core.budget.ForwardBudget
import com.monertia.core.budget.ForwardBudget.Settings
import com.monertia.core.model.*

private const val POLICY = "budget.v1.policy"
private const val FLAG = "budget.v1.necessary."

data class BudgetPreferences(
    val settings: Settings? = null, val necessary: Set<Long> = emptySet(), val damaged: Boolean = false
) {
    internal fun context(calendar: FundsCalendar) = settings?.let { ForwardBudget.Context(it,necessary,calendar.rows) }
}

private fun Settings.encode() = listOf(mode.name,protection,floor,target,cycleLimit,limitCycle,spreadFull).joinToString("|")
private fun decode(raw: String): Settings {
    val v = raw.split('|')
    require(v.size == 7)
    fun optional(i: Int) = v[i].takeUnless { it == "null" }?.toLong()
    return Settings(ForwardBudget.Mode.valueOf(v[0]),v[1].toLong(),v[2].toLong(),optional(3),
        optional(4),optional(5),v[6].toBooleanStrict())
}

internal suspend fun MonertiaRepository.readBudgetPreferences(): BudgetPreferences {
    val rows = db.appMetaDao().budgetPreferences()
    return try {
        val settings = rows.singleOrNull { it.key == POLICY }?.let { decode(it.value) }
        val flags = rows.filter { it.key.startsWith(FLAG) }.map {
            require(it.value == "1")
            it.key.removePrefix(FLAG).toLong().also { id -> require(id > 0) }
        }.toSet()
        BudgetPreferences(settings,flags)
    } catch (_: IllegalArgumentException) {
        BudgetPreferences(damaged = true)
    }
}

internal suspend fun MonertiaRepository.initializeBudget(initial: Settings = Settings()) {
    if (db.appMetaDao().get(POLICY) == null) setMeta(POLICY,initial.encode())
}

suspend fun MonertiaRepository.saveBudgetSettings(
    settings: Settings, expected: Settings?, oldCycle: BudgetCycle? = null, end: Long? = null
) {
    db.withTransaction {
        val current = readBudgetPreferences()
        require(!current.damaged && expected == current.settings) { "预算设置已变化，请重新打开核对" }
        if (settings.limitCycle != null) require(settings.limitCycle == db.cycleDao().latestActive()?.id) {
            "周期已变更，请重新打开核对"
        }
        if (end != null) {
            val cycle = requireNotNull(db.cycleDao().latestActive()) { "请先设置周期" }
            require(oldCycle?.id == cycle.id && oldCycle.endEpochDay == cycle.endEpochDay) { "周期已变化，请重试" }
            val today = TimeX.epochDay(System.currentTimeMillis(),zone)
            require(end in today..today+3659) { "剩余天数应为 1 至 3660 天" }
            if (end != cycle.endEpochDay) db.cycleDao().update(cycle.copy(endEpochDay = end))
        }
        setMeta(POLICY,settings.encode())
    }
    refreshWithReason("调整预算模式与保护金额")
}

internal suspend fun MonertiaRepository.markNecessary(id: Long) = setMeta(FLAG+id,"1")

suspend fun MonertiaRepository.setNecessary(id: Long, enabled: Boolean) {
    db.withTransaction {
        val row = requireNotNull(db.transactionDao().getById(id)) { "找不到支出" }
        require(row.status == TxStatus.POSTED.name &&
            row.type in listOf(TxType.EXPENSE_CASH.name,TxType.EXPENSE_CREDIT.name)) { "仅可标记有效支出" }
        if (enabled) markNecessary(id) else db.appMetaDao().removeBudgetFlag(FLAG+id)
    }
    refreshWithReason(if (enabled) "标记必要支出" else "取消必要支出")
}

/** One coherent read transaction for the three alternatives. No persisted day plan. */
suspend fun MonertiaRepository.previewModes(settings: Settings, now: Long = System.currentTimeMillis(), end: Long? = null) =
    db.withTransaction {
        val data = loadAll()
        require(!data.book.damaged && !data.preferences.damaged) { "请先核对资金日历与预算设置" }
        val original = data.cycle ?: return@withTransaction emptyList()
        val cycle = if (end == null) original else original.copy(endEpochDay = end)
        val day = TimeX.epochDay(now,zone)
        if (cycle.status != BudgetCycleStatus.ACTIVE || day !in cycle.startEpochDay..cycle.endEpochDay) {
            return@withTransaction emptyList()
        }
        val preferences = data.preferences.copy(settings = settings)
        val calendar = data.copy(preferences = preferences,cycle = cycle).calendar(now,zone)
        val credit = loadCreditInputs(now)
        val reserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
        val inputs = com.monertia.core.budget.CashflowBudgetEngine.Inputs(
            data.accounts,data.snapshots,calendar.budgetTransactions().filterNot { it.historicalOnly },
            data.emergency,calendar.budgetRows(data.fixedCosts,cycle,zone),cycle,
            credit = credit,now = now,zone = zone,tempReserves = reserves
        )
        ForwardBudget.Mode.entries.map { mode ->
            val context = ForwardBudget.Context(settings.copy(mode = mode),preferences.necessary,calendar.rows)
            requireNotNull(com.monertia.core.budget.CashflowBudgetEngine.evaluate(inputs.copy(forward = context)).forward)
        }
    }

/** Logo changes only the selected policy, even when a previous cycle's limit has expired. */
suspend fun MonertiaRepository.switchBudgetMode(mode: ForwardBudget.Mode, expected: Settings?) {
    db.withTransaction {
        val previous = readBudgetPreferences()
        require(!previous.damaged && previous.settings == expected) { "设置已变化，请重新核对" }
        setMeta(POLICY,(expected ?: Settings()).copy(mode = mode).encode())
    }
    refreshWithReason("切换至" + mode.title + "模式")
}
