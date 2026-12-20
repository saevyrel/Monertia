package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.core.budget.*
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import org.json.JSONObject
import java.time.LocalDate
import java.time.Instant

// One versioned value per series. The Room v7 backup and fingerprint include app_meta.
private const val PREFIX = "calendar.v1."

private fun JSONObject.dates() = keys().asSequence().map { LocalDate.parse(it) }.toList()
private fun Recurrence.encode(): String = JSONObject().apply {
    put("name",name)
    put("income",income)
    put("first",first.toString())
    put("frequency",frequency.name)
    put("amount",amount)
    put("end",end?.toString())
    put("revision",revision)
    put("prices",JSONObject().also { obj -> prices.forEach { (d,p) -> obj.put(d.toString(),p) } })
    put("pauses",JSONObject().also { obj -> pauses.forEach { (d,p) -> obj.put(d.toString(),p?.toString().orEmpty()) } })
    put("changes",JSONObject().also { obj ->
        exceptions.forEach { (d,x) ->
            obj.put(d.toString(),JSONObject().apply {
                put("due",x.due?.toString())
                put("amount",x.amount)
                put("skip",x.skip)
                put("links",JSONObject().also { l -> x.links.forEach { (id,v) -> l.put(id.toString(),v) } })
            })
        }
    })
}.toString()

private fun decode(id: String, value: String): Recurrence = with(JSONObject(value)) {
    val changes = getJSONObject("changes")
    val prices = getJSONObject("prices")
    val pauses = getJSONObject("pauses")
    Recurrence(id,getString("name"),getBoolean("income"),LocalDate.parse(getString("first")),
        Frequency.valueOf(getString("frequency")),getLong("amount"),
        optString("end").takeIf { it.isNotEmpty() }?.let(LocalDate::parse),
        exceptions = changes.dates().associateWith { d ->
            val obj = changes.getJSONObject(d.toString())
            val links = obj.getJSONObject("links")
            Adjustment(obj.optString("due").takeIf { it.isNotEmpty() }?.let(LocalDate::parse),
                obj.getBoolean("skip"),if (obj.has("amount")) obj.getLong("amount") else null,
                links.keys().asSequence().associate { it.toLong() to links.getLong(it) })
        },
        prices = prices.dates().associateWith { prices.getLong(it.toString()) },
        pauses = pauses.dates().associateWith { pauses.getString(it.toString()).takeIf(String::isNotEmpty)?.let(LocalDate::parse) },
        revision = getLong("revision"))
}

internal data class RuleBook(val rules: List<Recurrence>, val damaged: Boolean = false) {
    val claimed = rules.flatMap { it.exceptions.values }.flatMap { it.links.keys }
    val unique = claimed.groupingBy { it }.eachCount().filterValues { it == 1 }.keys
}

internal suspend fun MonertiaRepository.readRules(): RuleBook {
    var damaged = false
    val rules = db.appMetaDao().calendarRules().mapNotNull {
        try { decode(it.key.removePrefix(PREFIX),it.value) }
        catch (_: Exception) { damaged = true; null }
    }
    val book = RuleBook(rules,damaged)
    return if (book.unique.size == book.claimed.size) book else book.copy(damaged=true)
}

private suspend fun MonertiaRepository.storeRule(rule: Recurrence) {
    val json = rule.copy(revision = Math.incrementExact(rule.revision)).encode()
    require(json.toByteArray().size <= 512000) { "计划记录过多，请另建后续计划" }
    setMeta(PREFIX + rule.id,json)
}

private fun RuleBook.current(old: Recurrence): Recurrence {
    require(!damaged && rules.singleOrNull { it.id == old.id } == old) { "计划已变化，请刷新后核对" }
    return old
}

suspend fun MonertiaRepository.createRule(rule: Recurrence) {
    db.withTransaction {
        require(rule.id.isNotBlank() && rule.revision == 0L && rule.exceptions.isEmpty() &&
            rule.prices.isEmpty() && rule.pauses.isEmpty() && db.appMetaDao().get(PREFIX + rule.id) == null) { "请勿重复创建" }
        val book = readRules()
        require(!book.damaged) { "请先核对损坏的计划数据" }
        require(book.rules.none {
            it.name == rule.name && it.income == rule.income && it.first == rule.first && it.frequency == rule.frequency
        }) { "同名同日起的计划已存在" }
        storeRule(rule)
    }
    refresh()
}

suspend fun MonertiaRepository.togglePause(rule: Recurrence, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        readRules().current(rule)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val open = rule.pauses.entries.singleOrNull { it.value == null }
        require(open == null || today >= open.key) { "当前日期早于暂停日，请检查系统时间" }
        val pauses = if (open == null) rule.pauses + (today to null) else rule.pauses + (open.key to today)
        storeRule(rule.copy(pauses = pauses))
    }
    refresh(now)
}

suspend fun MonertiaRepository.adjustItem(item: Occurrence, due: LocalDate = item.date,
    skip: Boolean = item.skip, amount: Long = item.amount, onward: Boolean = false) {
    db.withTransaction {
        val rule = readRules().current(item.rule)
        val key = item.original
        require(rule.expand(key).lastOrNull()?.original == key) { "期次无效" }
        val old = rule.exceptions[key] ?: Adjustment()
        require(due >= key) { "延期日不能早于原计划日" }
        require(!skip || old.links.isEmpty()) { "请先解除本期流水关联" }
        require(amount >= old.links.values.sum()) { "金额不能低于关联总额" }
        require(!onward || key >= LocalDate.now(zone) && rule.frequency != Frequency.ONCE) {
            "历史期和一次性计划只能单独修改"
        }
        val updated = old.copy(due=due,skip=skip,amount=amount)
        // Explicit exceptions (including advance settlements) keep their agreed amount.
        val prices = if (onward) rule.prices.filterKeys { it < key } + (key to amount) else rule.prices
        storeRule(rule.copy(exceptions=rule.exceptions + (key to updated), prices=prices))
    }
    refresh()
}

suspend fun MonertiaRepository.unlinkPayment(item: Occurrence, txId: Long) {
    db.withTransaction {
        val rule = readRules().current(item.rule)
        val old = rule.exceptions.getValue(item.original)
        require(txId in old.links)
        storeRule(rule.copy(exceptions=rule.exceptions + (item.original to old.copy(links=old.links - txId))))
    }
    refresh()
}

/** Either match one existing posting or create and claim a manual posting in the same transaction. */
suspend fun MonertiaRepository.settleItem(item: Occurrence, cents: Long, accountId: Long? = null,
    existingId: Long? = null, now: Long = System.currentTimeMillis(),
    reviewedTx: LedgerTransaction? = null, reviewedBalance: Long? = null
): Long {
    val id = db.withTransaction {
        val data = loadAll()
        val rule = data.book.current(item.rule)
        val current = data.calendar(now,zone,item.original).rows.singleOrNull {
            it.rule.id == rule.id && it.original == item.original
        }
        require(current == item && cents in 1..item.remaining) { "请刷新核对本期剩余金额" }
        val old = rule.exceptions[item.original] ?: Adjustment()
        require(old.links.values.sum() == item.paid) { "请先解除已撤销或已变更的关联" }
        val txId = if (existingId != null) {
            val tx = data.transactions.singleOrNull { it.id == existingId } ?: error("原流水已不存在")
            require(reviewedTx == null || tx == reviewedTx) { "流水已变化，请重新核对日期和账户" }
            require(existingId !in data.book.claimed && tx.eligible(rule,cents,now)) { "流水已变更或已关联" }
            existingId
        } else {
            val cash = data.accounts.singleOrNull {
                it.id == accountId && it.kind == AccountKind.CASH && !it.archived && it.includeInAvailable
            } ?: error("原现金账户不可用，请重新选择")
            val delta = if (rule.income) cents else -cents
            val ledger = com.monertia.core.ledger.LedgerEngine
            val balance = ledger.balanceAt(cash.id, data.snapshots, data.transactions, now)
            require(reviewedBalance == null || balance == reviewedBalance) { "账户余额已变化，请重新核对" }
            require(data.snapshots.none { it.accountId == cash.id && it.asOf == now }) {
                "刚核对过账户余额，请再次确认"
            }
            Math.addExact(balance, delta)
            Math.addExact(ledger.cashCents(data.accounts,data.snapshots,data.transactions,now),delta)
            val tx = if (rule.income) Transactions.income(cents,cash.id,now,rule.name,"周期收入")
                else Transactions.expenseCash(cents,cash.id,listOf(Transactions.dailyAllocation(cents)),now,rule.name,note="周期支出")
            persistTransaction(tx).also { auditCreate(it,"calendar manual",now) }
        }
        val change = old.copy(amount=item.amount,links=old.links + (txId to cents))
        storeRule(rule.copy(exceptions=rule.exceptions + (item.original to change)))
        txId
    }
    refresh(now)
    return id
}

internal fun LedgerTransaction.eligible(rule: Recurrence, cents: Long, now: Long) =
    amountCents == cents && cents > 0 && status == TxStatus.POSTED && occurredAt <= now &&
        reversalOfTxId == null && !historicalOnly &&
        type == (if (rule.income) TxType.INCOME else TxType.EXPENSE_CASH) &&
        allocations.none { it.funding == Funding.EMERGENCY || it.funding == Funding.FIXED_RESERVE }
