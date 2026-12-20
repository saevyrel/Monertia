package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.model.AuditAction
import com.monertia.core.model.TimeX
import com.monertia.core.notification.NotificationPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

private const val LAST_MERGE = "ledger.last_merge.v1"
private const val STALE_MERGE = "流水或凭证已变化，请重新打开重复排查"

internal data class DuplicateRow(
    val id: Long, val time: Long, val cents: Long, val income: Boolean, val label: String,
    val account: String, val covered: Boolean
)
internal data class DuplicatePair(val first: DuplicateRow, val second: DuplicateRow, val revision: String)
internal data class InboxLink(
    val pending: Long, val tx: DuplicateRow, val platform: String, val count: Int, val revision: String
)
internal data class MergeUndo(val keep: Long, val drop: Long, val token: String, val available: Boolean)
internal data class DuplicateReview(
    val pairs: List<DuplicatePair>, val links: List<InboxLink>, val undo: MergeUndo?, val truncated: Boolean
)

// 读取同一事务的快照。仅用户主动打开或提交时计算，不在通知回调里扫描。
private class ReviewIndex(
    val rows: Map<Long, DuplicateRow>, val revisions: Map<Long, String>,
    val sources: Map<Long, List<TxSourceEntity>>, val refs: Map<Long, List<ExternalRefEntity>>,
    val pending: Map<Long, List<PendingEventEntity>>, val notices: Map<Long, List<NotificationRecordEntity>>,
    val evidence: Map<Long, List<AmountEvidenceEntity>>
) {
    fun revision(a: Long, b: Long) = "${revisions[a]}:${revisions[b]}"

    fun links(audits: List<AuditEventEntity>): List<InboxLink> {
        val byId = pending.values.flatten().associateBy { it.id }
        return audits.distinctBy { it.entityId }.mapNotNull { audit ->
            val event = byId[audit.entityId] ?: return@mapNotNull null
            val tx = rows[event.resolvedTxId] ?: return@mapNotNull null
            if (event.status != "CONFIRMED" || audit.detail != "linked existing tx ${tx.id}" ||
                event.notificationId == null || event.relatedTxId != null) return@mapNotNull null
            val ids = noticeIds(event)
            val linked = sources[tx.id].orEmpty().filter { it.notificationId in ids }
            if (linked.size != ids.size || linked.map { it.notificationId }.toSet() != ids ||
                linked.any { it.importRowId != null }) return@mapNotNull null
            val platform = NotificationPlatform.resolve(event.sourcePackage)?.label ?: "短信或通知"
            InboxLink(event.id, tx, platform, ids.size, revisions.getValue(tx.id))
        }
    }

    fun noticeIds(event: PendingEventEntity): Set<Long> = (listOfNotNull(event.notificationId) +
        evidence[event.id].orEmpty().mapNotNull { evidence ->
            evidence.rawRef?.takeIf { it.startsWith("notification:") }?.substringAfter(':')?.toLongOrNull()
        }).toSet()
}

private suspend fun MonertiaRepository.reviewIndex(now: Long): ReviewIndex {
    val all = db.transactionDao().getAll()
    val guard = loadCorrectionGuard(all)
    val accounts = db.accountDao().getAll().map { it.toDomain() }.associateBy { it.id }
    val snapshots = db.snapshotDao().getAll().filter { it.asOf <= now }.groupBy { it.accountId }
    val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
    val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
    val sources = db.txSourceDao().getAll().sortedBy { it.id }.groupBy { it.txId }
    val refs = db.externalRefDao().getAll().sortedBy { it.id }.groupBy { it.txId }
    val pending = db.pendingDao().getAll().sortedBy { it.id }.groupBy { it.resolvedTxId }
    val evidence = db.pendingDao().getAllEvidence().sortedBy { it.id }.groupBy { it.pendingEventId }
    val notices = db.notificationDao().getAll().sortedBy { it.id }.groupBy { it.linkedTxId }
    val rows = mutableMapOf<Long, DuplicateRow>()
    val revisions = mutableMapOf<Long, String>()
    val digest = MessageDigest.getInstance("SHA-256")
    for (e in all) {
        if (e.type !in setOf("INCOME", "EXPENSE_CASH") || e.historicalOnly || e.currency != "CNY" ||
            e.reversalOfTxId != null || e.occurredAt > now || e.amountCents <= 0) continue
        val id = e.id
        val tx = e.toDomain(postings[id].orEmpty(), allocations[id].orEmpty())
        val account = accounts[tx.postings.singleOrNull()?.accountId] ?: continue
        val snapshot = snapshots[account.id]?.maxWithOrNull(compareBy({ it.asOf }, { it.id }, { it.createdAt }))
        val records = notices[id].orEmpty()
        val ids = sources[id].orEmpty().mapNotNull { it.notificationId }
        if (ids.sorted() != records.map { it.id }) continue
        // 同一笔合并的撤销只受相关账户、交易和来源变化影响，普通新流水不使它失效。
        val values = listOf(e, account, snapshot, postings[id], allocations[id], sources[id], refs[id],
            pending[id], pending[id]?.map { evidence[it.id] }, records,
            id in guard.refundedOriginals, id in guard.openPendingTx, id in guard.creditLinked,
            id in guard.fixedPaid, id in guard.emergency)
        revisions[id] = android.util.Base64.encodeToString(digest.digest(values.toString().toByteArray()), android.util.Base64.NO_WRAP)
        if (validateCorrectableTx(tx, e, accounts, guard) != null) continue
        val origin = when (e.source) {
            "AUTO" -> "自动记账"
            "IMPORT" -> "账单导入"
            "PENDING_CONFIRM" -> "已确认通知"
            else -> "手记"
        }
        val channels = records.mapNotNull { it.parseChannel }.distinct()
        val label = (listOfNotNull(origin, e.channel, e.merchant) + channels).distinct().joinToString(" · ")
        rows[id] = DuplicateRow(id, e.occurredAt, e.amountCents, e.type == "INCOME", label,
            account.name, snapshot != null && e.occurredAt <= snapshot.asOf)
    }
    return ReviewIndex(rows, revisions, sources, refs, pending.filterKeys { it != null }.mapKeys { it.key!! },
        notices.filterKeys { it != null }.mapKeys { it.key!! }, evidence)
}

private suspend fun MonertiaRepository.lastMerge() =
    db.appMetaDao().get(LAST_MERGE)?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }

internal suspend fun MonertiaRepository.duplicates(): DuplicateReview = db.withTransaction {
    val index = reviewIndex(System.currentTimeMillis())
    val pairs = mutableListOf<DuplicatePair>()
    val groups = index.rows.values.groupBy { it.income to it.cents }
    // 交易查询按时间倒序。只检查两分钟内的同额记录。
    val positions = mutableMapOf<Pair<Boolean, Long>, Int>()
    outer@ for (row in index.rows.values) {
        val key = row.income to row.cents
        val group = groups.getValue(key)
        val start = (positions[key] ?: 0) + 1
        positions[key] = start
        for (j in start until group.size) {
            val other = group[j]
            if (row.time - other.time > 120_000L) break
            pairs += DuplicatePair(row, other, index.revision(row.id, other.id))
            if (pairs.size > 100) break@outer
        }
    }
    val undo = lastMerge()?.let {
        val keep = it.getLong("keep")
        val drop = it.getLong("drop")
        MergeUndo(keep, drop, it.getString("token"), it.getString("revision") == index.revision(keep, drop))
    }
    DuplicateReview(pairs.take(100), index.links(db.auditDao().inboxLinks()), undo, pairs.size > 100)
}

private suspend fun MonertiaRepository.recordChange(id: Long, detail: String, now: Long) {
    db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.UPDATE.name,
        entityType = "transaction", entityId = id, detail = detail))
}

internal suspend fun MonertiaRepository.mergeDuplicate(pair: DuplicatePair, keep: Long) {
    db.withTransaction {
        val now = System.currentTimeMillis()
        val index = reviewIndex(now)
        val a = pair.first
        val b = pair.second
        require(a.id != b.id && keep in listOf(a.id, b.id) && a.cents == b.cents && a.income == b.income &&
            TimeX.withinMillis(a.time, b.time, 120_000L) && index.rows[a.id] == a && index.rows[b.id] == b &&
            index.revision(a.id, b.id) == pair.revision) { STALE_MERGE }
        val drop = if (keep == a.id) b.id else a.id
        val changes = JSONObject().put("token", UUID.randomUUID().toString()).put("keep", keep).put("drop", drop)
        val moved = JSONArray()
        for (s in index.sources[drop].orEmpty()) {
            moved.put(JSONArray().put(s.id).put(s.linkedAt))
            db.txSourceDao().repoint(s.id, keep, now)
        }
        changes.put("sources", moved)
        val notifications = JSONArray()
        for (n in index.notices[drop].orEmpty()) {
            notifications.put(JSONArray().put(n.id).put(n.updatedAt))
            db.notificationDao().linkToTx(n.id, keep, n.status, now)
        }
        changes.put("notices", notifications)
        val events = index.pending[drop].orEmpty()
        changes.put("pending", JSONArray(events.map { it.id }))
        for (event in events) db.pendingDao().update(event.copy(resolvedTxId = keep))
        val refs = index.refs[drop].orEmpty()
        changes.put("refs", JSONArray(refs.map { it.id }))
        for (ref in refs) db.externalRefDao().moveToTransaction(ref.id, keep)
        db.transactionDao().updateStatus(drop, "REVERSED", now)
        recordChange(drop, "重复流水合并至 #$keep", now)
        recordChange(keep, "合并重复流水 #$drop", now)
        val after = reviewIndex(now)
        require(keep in after.rows && drop in after.revisions) { STALE_MERGE }
        changes.put("revision", after.revision(keep, drop))
        db.appMetaDao().upsert(AppMetaEntity(LAST_MERGE, changes.toString()))
    }
    refreshWithReason("合并重复流水")
}

internal suspend fun MonertiaRepository.undoMerge(undo: MergeUndo) {
    db.withTransaction {
        val now = System.currentTimeMillis()
        val changes = requireNotNull(lastMerge()) { STALE_MERGE }
        val index = reviewIndex(now)
        val keep = changes.getLong("keep")
        val drop = changes.getLong("drop")
        require(changes.getString("token") == undo.token && keep == undo.keep && drop == undo.drop &&
            changes.getString("revision") == index.revision(keep, drop) &&
            db.transactionDao().getById(drop)?.status == "REVERSED") { STALE_MERGE }
        fun entries(key: String) = changes.getJSONArray(key).let { array -> (0 until array.length()).map { array.getJSONArray(it) } }
        fun ids(key: String) = changes.getJSONArray(key).let { array -> (0 until array.length()).map { array.getLong(it) } }
        for (s in entries("sources")) db.txSourceDao().repoint(s.getLong(0), drop, s.getLong(1))
        for (n in entries("notices")) {
            val record = index.notices.getValue(keep).single { it.id == n.getLong(0) }
            db.notificationDao().linkToTx(record.id, drop, record.status, n.getLong(1))
        }
        for (id in ids("pending")) {
            val event = index.pending.getValue(keep).single { it.id == id }
            db.pendingDao().update(event.copy(resolvedTxId = drop))
        }
        for (id in ids("refs")) db.externalRefDao().moveToTransaction(id, drop)
        db.transactionDao().updateStatus(drop, "POSTED", null)
        db.appMetaDao().upsert(AppMetaEntity(LAST_MERGE, ""))
        recordChange(drop, "撤销合并，恢复原流水", now)
        recordChange(keep, "撤销与 #$drop 的合并", now)
    }
    refreshWithReason("撤销重复流水合并")
}

internal suspend fun MonertiaRepository.unlinkInbox(link: InboxLink) {
    db.withTransaction {
        val now = System.currentTimeMillis()
        val index = reviewIndex(now)
        require(link in index.links(db.auditDao().inboxLinks())) { STALE_MERGE }
        val event = index.pending.getValue(link.tx.id).single { it.id == link.pending }
        val ids = index.noticeIds(event)
        for (s in index.sources.getValue(link.tx.id).filter { it.notificationId in ids }) db.txSourceDao().deleteById(s.id)
        for (n in index.notices.getValue(link.tx.id).filter { it.id in ids }) {
            db.notificationDao().update(n.copy(linkedTxId = null, updatedAt = now,
                status = if (n.id == event.notificationId) "PENDING" else "EVIDENCE_ONLY"))
        }
        db.pendingDao().update(event.copy(resolvedTxId = null, status = "READY_TO_CONFIRM", expiresAt = null))
        recordChange(link.tx.id, "解除收件箱关联 #${event.id}", now)
        db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.UPDATE.name,
            entityType = "pending", entityId = event.id, detail = "已解除关联，返回收件箱"))
    }
    refreshWithReason("解除收件箱关联")
}
