package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.AuditEventEntity
import com.monertia.core.insights.*
import com.monertia.core.model.*
import java.time.*
import org.json.JSONArray
import org.json.JSONObject

private const val KEY = "insights.v1.local"
data class CategoryUndo(val before: String?,val after: String,val revision: Int)
data class HabitOptions(
    val enabled: Boolean = false, val ignored: Set<String> = emptySet(),
    val undo: Map<Long,CategoryUndo> = emptyMap(), val damaged: Boolean = false
)

private fun HabitOptions.encode() = JSONObject().apply {
    put("enabled",enabled)
    put("ignored",JSONArray(ignored.toList()))
    put("undo",JSONObject().apply {
        undo.forEach { (id,u) ->
            put(id.toString(),JSONObject().apply {
                put("before",u.before)
                put("after",u.after)
                put("revision",u.revision)
            })
        }
    })
}.toString()

internal suspend fun MonertiaRepository.habitOptions(): HabitOptions {
    val raw = db.appMetaDao().get(KEY) ?: return HabitOptions()
    return try {
        val o = JSONObject(raw)
        val list = o.getJSONArray("ignored")
        val changes = o.getJSONObject("undo")
        HabitOptions(o.getBoolean("enabled"),(0 until list.length()).map { list.getString(it) }.toSet(),
            changes.keys().asSequence().associate { id ->
                val u = changes.getJSONObject(id)
                id.toLong() to CategoryUndo(if (u.has("before")) u.getString("before") else null,
                    u.getString("after"),u.getInt("revision"))
            })
    } catch (_: org.json.JSONException) { HabitOptions(damaged=true) }
      catch (_: NumberFormatException) { HabitOptions(damaged=true) }
}

internal suspend fun MonertiaRepository.changeHabits(expected: HabitOptions,enabled: Boolean = expected.enabled,
    ignored: Set<String> = expected.ignored) {
    db.withTransaction {
        require(!expected.damaged && expected==habitOptions()) { "偏好已变化，请重新打开" }
        setMeta(KEY,expected.copy(enabled=enabled,ignored=ignored).encode())
    }
    refresh()
}

// Revision, undo marker and category are committed together. No posting or allocation is touched.
internal suspend fun MonertiaRepository.reviewCategory(expected: LedgerTransaction,suggestion: String? = null) {
    val now = System.currentTimeMillis()
    val reason = if (suggestion==null) "撤回建议分类" else "采用建议分类"
    db.withTransaction {
        val settings = habitOptions()
        require(!settings.damaged)
        val tx = requireNotNull(loadTransaction(expected.id))
        require(tx.status==TxStatus.POSTED && tx.revisionCount==expected.revisionCount &&
            tx.editedAt==expected.editedAt && tx.category==expected.category && tx.merchant==expected.merchant &&
            tx.occurredAt==expected.occurredAt && tx.type==expected.type && tx.amountCents==expected.amountCents &&
            tx.type in listOf(TxType.INCOME,TxType.EXPENSE_CASH,TxType.EXPENSE_CREDIT)) { "流水已变化，请重新核对" }
        val old = settings.undo[tx.id]
        val category = if (suggestion!=null) {
            require(settings.enabled && Habits.unclassified(tx.category) && suggestion.length in 1..20 &&
                !Habits.unclassified(suggestion) && "tx"+tx.id !in settings.ignored) { "建议已失效" }
            val data = loadAll()
            val rows = facts(data.transactions,now,zone,fees=db.creditFeeLinkDao().getAll()
                .filter { it.status==CreditRecordStatus.ACTIVE.name }.map { it.txId }.toSet())
            require(rows.any { it.tx.id==tx.id && !it.fee } && Habits.guess(rows,tx.merchant.orEmpty(),tx.type==TxType.INCOME,tx.id,now)?.label==suggestion) {
                "商户记录已变化，请重新核对"
            }
            suggestion
        } else {
            require(old!=null && old.after==tx.category && old.revision==tx.revisionCount) { "此后已编辑，请在详情核对" }
            old.before
        }
        val names = db.accountDao().getAll().associate { it.id to it.name }
        val entity = requireNotNull(db.transactionDao().getById(tx.id))
        db.transactionDao().update(entity.copy(category=category))
        insertRevision(tx.id,"METADATA",reason,txSnapshot(tx,names),txSnapshot(tx.copy(category=category),names),
            listOf("仅更改分类"),now)
        bumpRevision(tx.id,now)
        db.auditDao().insert(AuditEventEntity(at=now,action=AuditAction.UPDATE.name,
            entityType="transaction",entityId=tx.id,detail=reason))
        val undo = if (suggestion==null) settings.undo-tx.id else
            settings.undo+(tx.id to CategoryUndo(tx.category,suggestion,tx.revisionCount+1))
        setMeta(KEY,settings.copy(undo=undo).encode())
    }
    refreshWithReason(reason,now)
}

internal data class Advice(
    val profile: Habits.Profile,val dates: List<LocalDate>,val even: List<Long>,val suggested: List<Long>,
    val reviews: List<Pair<Fact,Habits.Guess>>,val repeats: List<Habits.Candidate>
)

internal fun DashboardState.advice(now: Long,zone: ZoneId): Advice {
    require(habits.enabled)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val rows = insightFacts(now,zone).filter { it.tx.createdAt<=now && (it.tx.editedAt ?: it.tx.createdAt)<=now }
    val profile = Habits.profile(rows,today,zone)
    val groups = rows.groupBy { Habits.key(it.store) to it.income }
    val predictions = mutableMapOf<Pair<String,Boolean>,Habits.Guess?>()
    val reviews = rows.mapNotNull { f ->
        if (f.refund || f.fee || !Habits.unclassified(f.tx.category) || "tx"+f.tx.id in habits.ignored) return@mapNotNull null
        val key = Habits.key(f.store) to f.income
        if (key !in predictions) predictions[key]=Habits.guess(groups.getValue(key),f.store,f.income,null,now)
        predictions[key]?.let { f to it }
    }
    val repeats = if (calendar==null || calendar.damaged) emptyList() else
        Habits.monthly(rows,today,(calendar.rules.map { it.name } + fixedCosts.map { it.name }).toSet()).filter { "rule"+it.name !in habits.ignored }
    // Only the already free balance. Do not count the day charge, forecast income or any reserve again.
    val b = budget?.takeIf { !budgetSkipped && it.status in setOf(BudgetStatus.ACTIVE,BudgetStatus.ESTIMATED) && it.epochDay==today.toEpochDay() && it.daysLeft in 1..3660 &&
        it.m6AvailableCents>0 && it.m6TodayRemainingCents>0 && it.message?.contains("超出安全范围")!=true }
    if (b==null) return Advice(profile,emptyList(),emptyList(),emptyList(),reviews,repeats)
    val dates = List(b.daysLeft) { today.plusDays(it.toLong()) }
    val pool = b.m6AvailableCents
    fun split(model: Habits.Model?): List<Long> {
        val trial = Habits.allocate(pool,dates,model,preferences.settings?.floor ?: 0)
        if (trial.first()<=b.m6TodayRemainingCents) return trial
        if (dates.size==1) return listOf(b.m6TodayRemainingCents)
        return listOf(b.m6TodayRemainingCents)+Habits.allocate(pool-b.m6TodayRemainingCents,
            dates.drop(1),model,preferences.settings?.floor ?: 0)
    }
    val even = split(null)
    return Advice(profile,dates,even,if (profile.useWeights) split(profile.model) else even,reviews,repeats)
}
