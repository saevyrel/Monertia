package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.AppMetaEntity
import com.monertia.app.data.db.AuditEventEntity
import com.monertia.core.model.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * M6 预算相关持久化操作（参考额度入口）：
 * - 临时预留：增 / 替换 / 释放 / 清空；持久化在 app_meta，不新增表、不做 schema 迁移；
 *   关联信用账户的预留分为“替该账户应还预留”（autoSettle=true，随还款自动核销）与“长期缓冲”（autoSettle=false，不核销）；
 *   通用预留（未关联账户）不参与还款核销。
 * - 还款核销：由 [MonertiaRepository.persistTransaction] 单一写入口在插入交易后调用 [applyTempReserveSettlement]，
 *   覆盖手工还款、自动发现、待确认、撤销、撤销并重记与历史导入（historicalOnly 跳过）。
 *   核销记录 txId→[(reserveId,cents)] 与 settledCents 同事务写入，撤销时按原记录精确恢复。
 * - 手选全额预留：选择/取消“按全部已知欠款一次预留”（信用状态 ESTIMATED ↔ ACTIVE 估算）。
 *
 * 引擎只读取这些数据做不重叠计算（见 CashflowBudgetEngine），不会改写它们。
 * 所有写操作在调用方事务（或本文件内事务）中落库，随后带原因刷新 Dashboard，使参考额度变化原因可追溯。
 */
internal const val META_TEMP_RESERVES = "m6_temp_reserves"
internal const val META_TEMP_RESERVE_SETTLEMENTS = "m6_temp_reserve_settlements"
internal const val META_BUDGET_TRACE = "m6_budget_trace"

internal const val MAX_TEMP_RESERVES = 20
private const val MAX_TEMP_NOTE_LEN = 60

/** 一笔还款对某临时预留的核销/撤销恢复记录（持久化在 m6_temp_reserve_settlements）。 */
internal data class TempSettlement(val reserveId: Long, val cents: Long)

internal fun encodeTempReserves(list: List<TempReserve>): String {
    val arr = JSONArray()
    for (t in list) {
        val o = JSONObject()
        o.put("id", t.id)
        o.put("amountCents", t.amountCents)
        o.put("note", t.note)
        val linkedAccount = t.creditAccountId
        if (linkedAccount != null) o.put("creditAccountId", linkedAccount) else o.put("creditAccountId", JSONObject.NULL)
        o.put("createdAt", t.createdAt)
        val expires = t.expiresAtEpochDay
        if (expires != null) o.put("expiresAtEpochDay", expires) else o.put("expiresAtEpochDay", JSONObject.NULL)
        o.put("autoSettle", t.autoSettle)
        o.put("settledCents", t.settledCents)
        arr.put(o)
    }
    return arr.toString()
}

internal fun decodeTempReserves(raw: String?): List<TempReserve> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val amount = o.optLong("amountCents", 0L)
            if (amount <= 0L) return@mapNotNull null
            TempReserve(
                id = o.optLong("id", 0L),
                amountCents = amount,
                note = o.optString("note", ""),
                creditAccountId = if (o.isNull("creditAccountId")) null else o.optLong("creditAccountId"),
                createdAt = o.optLong("createdAt", 0L),
                expiresAtEpochDay = if (o.isNull("expiresAtEpochDay")) null else o.optLong("expiresAtEpochDay"),
                // 旧数据缺字段：默认“随还款自动核销”，已核销 0（向后兼容）。
                autoSettle = if (o.has("autoSettle")) o.optBoolean("autoSettle", true) else true,
                settledCents = o.optLong("settledCents", 0L).coerceIn(0L, amount)
            )
        }
    }.getOrElse { emptyList() }
}

internal fun encodeTempSettlements(map: Map<Long, List<TempSettlement>>): String {
    val root = JSONObject()
    for ((txId, entries) in map) {
        if (entries.isEmpty()) continue
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().put("reserveId", e.reserveId).put("cents", e.cents))
        }
        root.put(txId.toString(), arr)
    }
    return root.toString()
}

internal fun decodeTempSettlements(raw: String?): Map<Long, List<TempSettlement>> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        val root = JSONObject(raw)
        val out = mutableMapOf<Long, List<TempSettlement>>()
        for (key in root.keys()) {
            val txId = key.toLongOrNull() ?: continue
            val arr = root.optJSONArray(key) ?: continue
            val entries = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val rid = o.optLong("reserveId", 0L)
                val cents = o.optLong("cents", 0L)
                if (rid <= 0L || cents <= 0L) null else TempSettlement(rid, cents)
            }
            if (entries.isNotEmpty()) out[txId] = entries
        }
        out
    }.getOrElse { emptyMap() }
}

private suspend fun MonertiaRepository.persistTempReserves(list: List<TempReserve>) {
    db.appMetaDao().upsert(AppMetaEntity(META_TEMP_RESERVES, encodeTempReserves(list)))
}

private suspend fun MonertiaRepository.persistTempSettlements(map: Map<Long, List<TempSettlement>>) {
    db.appMetaDao().upsert(AppMetaEntity(META_TEMP_RESERVE_SETTLEMENTS, encodeTempSettlements(map)))
}

private suspend fun MonertiaRepository.auditBudgetOp(entity: String, entityId: Long?, detail: String, now: Long) {
    db.auditDao().insert(
        AuditEventEntity(
            at = now,
            action = AuditAction.CONFIG_CHANGE.name,
            entityType = entity,
            entityId = entityId,
            detail = detail
        )
    )
}

private suspend fun MonertiaRepository.auditTempSettlement(entityId: Long, detail: String, at: Long) {
    db.auditDao().insert(
        AuditEventEntity(
            at = at,
            action = AuditAction.UPDATE.name,
            entityType = "temp_reserve_settlement",
            entityId = entityId,
            detail = detail
        )
    )
}

private fun cleanTempNote(note: String): String = note.trim().take(MAX_TEMP_NOTE_LEN)

/** 从核销映射中移除某笔预留的条目（释放/清空时用，避免残留无效引用）。 */
private fun Map<Long, List<TempSettlement>>.withoutReserve(reserveId: Long): Map<Long, List<TempSettlement>> =
    mapNotNull { (txId, entries) ->
        val rest = entries.filter { it.reserveId != reserveId }
        if (rest.isEmpty()) null else txId to rest
    }.toMap()

/**
 * 新增一笔临时预留。
 * @param creditAccountId 关联某信用账户；为空表示通用预留（不参与还款核销、不与账户预留重叠）。
 * @param expiresAtEpochDay 到期 epochDay；过期自动失效（不占用参考额度、不参与核销）。
 * @param autoSettle 仅关联账户时有效：true=替该账户应还预留（随还款按创建顺序自动核销）；false=长期缓冲（不核销）。
 */
suspend fun MonertiaRepository.addTempReserve(
    amountCents: Long,
    note: String = "",
    creditAccountId: Long? = null,
    expiresAtEpochDay: Long? = null,
    autoSettle: Boolean = true,
    now: Long = System.currentTimeMillis()
): Long {
    require(amountCents > 0L) { "临时预留金额必须大于 0" }
    SafeMoneyMath.requireWithinCeiling(amountCents, "临时预留金额")
    var newId = 0L
    db.withTransaction {
        val existing = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
        // 已全部核销的旧记录保留用于撤销恢复，但不占新预留名额。
        val today = TimeX.epochDay(now, zone)
        val activeCount = existing.count { it.effectiveCents > 0L && (it.expiresAtEpochDay ?: Long.MAX_VALUE) >= today }
        require(activeCount < MAX_TEMP_RESERVES) { "临时预留最多 $MAX_TEMP_RESERVES 笔，请先释放不用的预留" }
        if (creditAccountId != null) {
            val acc = db.accountDao().getById(creditAccountId) ?: error("关联的信用账户不存在")
            require(acc.kind == AccountKind.CREDIT.name) { "临时预留只能关联信用账户" }
            require(!acc.archived) { "请选择未归档的信用产品" }
        }
        newId = Math.addExact(existing.maxOfOrNull { it.id } ?: 0L, 1L)
        val item = TempReserve(
            id = newId,
            amountCents = amountCents,
            note = cleanTempNote(note),
            creditAccountId = creditAccountId,
            createdAt = now,
            expiresAtEpochDay = expiresAtEpochDay,
            autoSettle = autoSettle,
            settledCents = 0L
        )
        persistTempReserves(existing + item)
        auditBudgetOp(
            "temp_reserve", newId,
            "add amount=$amountCents account=${creditAccountId ?: "-"} autoSettle=$autoSettle expiry=${expiresAtEpochDay ?: "-"} note=${item.note}",
            now
        )
    }
    refreshWithReason(
        if (creditAccountId != null && autoSettle) "新增临时预留（替应还预留）" else "新增临时预留（长期缓冲）",
        now
    )
    return newId
}

/**
 * 替换一笔临时预留（保留 id/createdAt 与已核销金额；可改金额、备注、关联账户、到期日、用途）。
 * 调低金额时已核销金额不超过新金额；已核销记录仍保留，便于撤销还款时精确恢复（恢复上限为已核销金额）。
 */
suspend fun MonertiaRepository.replaceTempReserve(
    id: Long,
    amountCents: Long,
    note: String = "",
    creditAccountId: Long? = null,
    expiresAtEpochDay: Long? = null,
    autoSettle: Boolean = true,
    now: Long = System.currentTimeMillis(),
    reviewed: TempReserve? = null
) {
    require(amountCents > 0L) { "临时预留金额必须大于 0" }
    SafeMoneyMath.requireWithinCeiling(amountCents, "临时预留金额")
    db.withTransaction {
        val existing = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
        val old = existing.firstOrNull { it.id == id } ?: error("临时预留不存在")
        require(reviewed == null || old == reviewed && old.effectiveCents > 0L) { "预留已变化，请返回核对" }
        if (creditAccountId != null) {
            val acc = db.accountDao().getById(creditAccountId) ?: error("关联的信用账户不存在")
            require(acc.kind == AccountKind.CREDIT.name) { "临时预留只能关联信用账户" }
            require(!acc.archived) { "请选择未归档的信用产品" }
        }
        val keptSettled = old.settledCents.coerceIn(0L, amountCents)
        val updated = TempReserve(
            id = old.id,
            amountCents = amountCents,
            note = cleanTempNote(note),
            creditAccountId = creditAccountId,
            createdAt = old.createdAt,
            expiresAtEpochDay = expiresAtEpochDay,
            autoSettle = autoSettle,
            settledCents = keptSettled
        )
        val rows = existing.map { if (it.id == id) updated else it }
        val today = TimeX.epochDay(now, zone)
        fun active(r: TempReserve) = r.effectiveCents > 0L && (r.expiresAtEpochDay ?: Long.MAX_VALUE) >= today
        require(active(old) || rows.count(::active) <= MAX_TEMP_RESERVES) { "活动预留已满，请先释放一笔" }
        persistTempReserves(rows)
        auditBudgetOp(
            "temp_reserve", id,
            "replace amount=${old.amountCents}->$amountCents account=${creditAccountId ?: "-"} autoSettle=${old.autoSettle}->$autoSettle expiry=${expiresAtEpochDay ?: "-"} keptSettled=$keptSettled",
            now
        )
    }
    refreshWithReason(
        if (creditAccountId != null && autoSettle) "更新临时预留（替应还预留）" else "更新临时预留（长期缓冲）",
        now
    )
}

/**
 * 释放一笔仍有效的临时预留；不存在或已全部核销（不在活动列表）时返回 false 且不触发刷新（幂等）。
 * 释放会同时清理该预留的核销映射：之后撤销对应还款不会再恢复这笔已释放的预留。
 */
suspend fun MonertiaRepository.releaseTempReserve(
    id: Long,
    now: Long = System.currentTimeMillis(),
    reviewed: TempReserve? = null
): Boolean {
    var removed = false
    var releasedSettled = 0L
    db.withTransaction {
        val existing = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
        val target = existing.firstOrNull { it.id == id } ?: return@withTransaction
        // 已全部核销的记录不在活动列表；按“不存在”处理，保留以支持撤销恢复。
        require(reviewed == null || target == reviewed) { "预留已变化，请返回核对" }
        if (target.effectiveCents <= 0L) return@withTransaction
        releasedSettled = target.appliedSettledCents
        persistTempReserves(existing.filter { it.id != id })
        val settlements = decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))
        persistTempSettlements(settlements.withoutReserve(id))
        auditBudgetOp("temp_reserve", id, "release amount=${target.amountCents} settled=$releasedSettled", now)
        removed = true
    }
    if (removed) refreshWithReason("释放临时预留", now)
    return removed
}

/** 清空全部临时预留（幂等）：同时清空核销映射；之后撤销旧还款不会再恢复这些预留。 */
suspend fun MonertiaRepository.clearTempReserves(now: Long = System.currentTimeMillis()) {
    var cleared = 0
    db.withTransaction {
        val existing = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
        if (existing.isEmpty()) return@withTransaction
        cleared = existing.size
        persistTempReserves(emptyList())
        persistTempSettlements(emptyMap())
        auditBudgetOp("temp_reserve", null, "clear count=$cleared", now)
    }
    if (cleared > 0) refreshWithReason("清空临时预留", now)
}

/**
 * 还款核销/撤销恢复（由 persistTransaction 单一写入口在交易与分录落库后、同一事务内调用）。
 *
 * - POSTED 还款（reversalOfTxId==null，非历史导入）：取出该信用账户下 autoSettle=true、未过期、effective>0 的预留，
 *   按创建顺序（持久化顺序即 id/createdAt 升序）核销，最多核销到还款金额；记录 txId→[(reserveId,cents)] 并累加 settledCents。
 * - 反向交易（reversalOfTxId!=null）：按原交易 txId 的映射精确恢复每笔 settledCents，并清除条目；
 *   即使跨日/重启也按 meta 恢复。
 * - 长期缓冲（autoSettle=false）、通用预留（creditAccountId=null）、其他账户的预留、已过期/已全部核销的预留都不参与核销。
 */
internal suspend fun MonertiaRepository.applyTempReserveSettlement(txId: Long, tx: LedgerTransaction) {
    if (tx.type != TxType.REPAYMENT) return
    if (tx.historicalOnly || tx.status != TxStatus.POSTED) return
    val reserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
    val settlements = decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS)).toMutableMap()
    val reversalOf = tx.reversalOfTxId
    if (reversalOf != null) {
        val entries = settlements.remove(reversalOf) ?: return
        persistTempSettlements(settlements)
        if (entries.isEmpty()) return
        val backByReserve = entries.groupBy({ it.reserveId }, { it.cents }).mapValues { it.value.sum() }
        var restored = 0L
        val updated = reserves.map { r ->
            val back = backByReserve[r.id] ?: return@map r
            val actual = minOf(back, r.settledCents)
            restored += actual
            r.copy(settledCents = (r.settledCents - actual).coerceAtLeast(0L))
        }
        if (restored > 0L) {
            persistTempReserves(updated)
            auditTempSettlement(
                txId,
                "restore reversal=$txId original=$reversalOf restored=$restored " +
                    entries.joinToString(",") { "reserve=${it.reserveId}:${it.cents}" },
                tx.occurredAt
            )
        }
        return
    }
    val accountId = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId ?: return
    var remaining = tx.amountCents
    if (remaining <= 0L) return
    val day = TimeX.epochDay(tx.occurredAt, zone)
    val entries = mutableListOf<TempSettlement>()
    // 创建顺序：createdAt 升序，同刻按 id；替换保留 createdAt/id，因此仍是原创建顺序。
    val ordered = reserves.sortedWith(compareBy({ it.createdAt }, { it.id }))
    val updated = ordered.map { r ->
        if (remaining <= 0L || r.creditAccountId != accountId || !r.autoSettle) return@map r
        val expiry = r.expiresAtEpochDay
        if (tx.occurredAt < r.createdAt || expiry != null && day > expiry) return@map r
        val eff = r.effectiveCents
        if (eff <= 0L) return@map r
        val take = minOf(remaining, eff)
        remaining -= take
        entries += TempSettlement(r.id, take)
        r.copy(settledCents = r.settledCents + take)
    }
    if (entries.isEmpty()) return
    persistTempReserves(updated)
    settlements[txId] = entries
    persistTempSettlements(settlements)
    auditTempSettlement(
        txId,
        "settle tx=$txId account=$accountId " + entries.joinToString(",") { "reserve=${it.reserveId}:${it.cents}" },
        tx.occurredAt
    )
}

/**
 * 手选全额预留：按全部已知欠款一次预留（信用状态置 ESTIMATED）。
 * 适用于旧资料/资料不完整但用户希望保守安排的情况；已确认完整（COMPLETE）或无已知欠款时拒绝。
 */
suspend fun MonertiaRepository.selectFullReserveEstimate(now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val engine = creditEngineAt(now)
        if (engine.state == CreditState.ESTIMATED) return@withTransaction
        require(engine.totals.debtCents > 0L) { "没有已知信用欠款，不需要全额预留" }
        require(!(engine.dataComplete && engine.overviewConfirmed)) { "信用资料已完整确认，不需要按欠款估算" }
        require(engine.state in setOf(CreditState.LEGACY, CreditState.INCOMPLETE, CreditState.UNKNOWN)) {
            "当前信用状态不需要全额预留"
        }
        setMeta(MonertiaRepository.META_CREDIT_COMPLETENESS, CreditState.ESTIMATED.name)
        setMeta(MonertiaRepository.META_OVERVIEW_CONFIRMED, "false")
        auditBudgetOp(
            "budget_estimate", null,
            "select full reserve (ESTIMATED): debt=${engine.totals.debtCents}", now
        )
    }
    refreshWithReason("手选全额预留：按全部已知欠款预留", now)
}

/**
 * 取消手选全额预留：回到“按已知支出估算”的普通模式（应还预留范围 + 未出账 + 固定/应急/临时预留）。
 * 信用资料状态回到 INCOMPLETE（有信用账户）或 UNKNOWN（无信用账户）；之后仍可补录并确认转为 COMPLETE。
 */
suspend fun MonertiaRepository.clearFullReserveEstimate(now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val engine = creditEngineAt(now)
        require(engine.state == CreditState.ESTIMATED) { "当前不是手选全额预留状态" }
        val hasCreditAccounts = db.accountDao().getAll().any { it.kind == AccountKind.CREDIT.name && !it.archived }
        setMeta(
            MonertiaRepository.META_CREDIT_COMPLETENESS,
            if (hasCreditAccounts) CreditState.INCOMPLETE.name else CreditState.UNKNOWN.name
        )
        setMeta(MonertiaRepository.META_OVERVIEW_CONFIRMED, "false")
        auditBudgetOp(
            "budget_estimate", null,
            "clear full reserve: ESTIMATED -> ${if (hasCreditAccounts) "INCOMPLETE" else "UNKNOWN"}", now
        )
    }
    refreshWithReason("取消全额预留，改按已知支出估算", now)
}
