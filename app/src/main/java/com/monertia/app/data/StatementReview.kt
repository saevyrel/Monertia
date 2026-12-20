package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementRow
import com.monertia.core.model.*
import com.monertia.core.notification.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

private const val LAST_IMPORT = "statement.review.undo.v1"

internal class StatementMatches(
    transactions: List<LedgerTransaction>,
    pending: List<PendingEventEntity>,
    notices: List<NotificationRecordEntity>,
    sources: List<TxSourceEntity>,
    now: Long,
    private val accountNames: Map<Long, String> = emptyMap()
) {
    private val byNotice = notices.associateBy { it.id }
    private val smsTx = sources.filter { it.role == TxSourceRole.BANK_SMS.name }.map { it.txId }.toSet()
    private val cash = transactions.filter { it.status == TxStatus.POSTED && !it.historicalOnly &&
        it.currency == "CNY" && it.reversalOfTxId == null && it.type in setOf(TxType.EXPENSE_CASH, TxType.INCOME) }
    private val posted = cash
        .groupBy { it.amountCents }
    private val open = pending.filter {
        val notice = byNotice[it.notificationId]
        it.resolvedTxId == null && it.relatedTxId == null && (it.expiresAt == null || it.expiresAt > now) &&
            (it.notificationId == null || (notice != null && notice.linkedTxId == null &&
                notice.txKindHint in setOf("CASH_EXPENSE", "INCOME", "NONE"))) &&
            it.kind in setOf("AMOUNT_MISSING_PAYMENT", "AMOUNT_MISSING_INCOME", "AMBIGUOUS_MATCH", "SUSPECTED_DUPLICATE") &&
            it.status in setOf("DETECTED", "WAITING_FOR_AMOUNT", "WAITING_FOR_CLASSIFICATION", "READY_TO_CONFIRM")
    }.groupBy { it.knownAmountCents }

    // 以三分钟为一桶，避免每个账单行扫描整个账本。最终仍按毫秒判断边界。
    private val cashTimes = cash.groupBy { it.occurredAt / 180_000L }
    private val pendingTimes = open.values.flatten().groupBy { it.occurredAt / 180_000L }
    private val byId = transactions.associateBy { it.id }

    private fun merchantKey(value: String?) = value?.filterNot { it.isWhitespace() }?.lowercase()
        ?.takeIf { it.length >= 2 && it !in setOf("商户", "未知", "其他", "微信支付", "支付宝", "财付通", "微信", "消费", "转账", "--") }

    private fun describe(tx: LedgerTransaction) = listOfNotNull(
        tx.postings.singleOrNull()?.accountId?.let { accountNames[it] }, tx.channel, tx.merchant
    ).filter { it.isNotBlank() }.joinToString(" · ")

    private fun typeFor(row: StatementRow) = when (row.direction) {
        StatementDirection.EXPENSE -> TxType.EXPENSE_CASH
        StatementDirection.INCOME -> TxType.INCOME
        else -> null
    }

    fun orderDifference(row: StatementRow, account: Long, txId: Long): List<StatementDifference> {
        val type = typeFor(row) ?: return emptyList()
        val tx = byId[txId] ?: return listOf(StatementDifference(txId, 0, null, "原订单流水不存在", ""))
        val reasons = buildList {
            if (tx.status != TxStatus.POSTED) add("原流水已撤销")
            if (tx.type != type) add("收支类型不同")
            if (tx.amountCents != row.amountCents) add("金额不同")
            if (tx.postings.none { it.accountId == account }) add("账户不同")
        }
        if (reasons.isEmpty()) return emptyList()
        return listOf(StatementDifference(txId, tx.occurredAt, tx.amountCents, reasons.joinToString("、"), describe(tx)))
    }

    fun differences(row: StatementRow, account: Long): List<StatementDifference> {
        val type = typeFor(row) ?: return emptyList()
        val names = listOfNotNull(merchantKey(row.merchant), merchantKey(row.counterparty)).toSet()
        val bucket = row.occurredAt / 180_000L
        val result = mutableListOf<StatementDifference>()
        for (slot in bucket - 1..bucket + 1) {
            for (tx in cashTimes[slot].orEmpty()) {
                if (tx.type != type || !TimeX.withinMillis(tx.occurredAt, row.occurredAt, 120_000L)) continue
                val differentAccount = tx.postings.none { it.accountId == account }
                val amountChanged = tx.amountCents != row.amountCents
                if (!amountChanged && !differentAccount) continue
                if (amountChanged && merchantKey(tx.merchant) !in names) continue
                val reason = when {
                    !amountChanged -> "同额，账户不同"
                    differentAccount -> "同商户，金额和账户不同"
                    else -> "同商户，金额不同"
                }
                result += StatementDifference(tx.id, tx.occurredAt, tx.amountCents, reason, describe(tx))
            }
            for (p in pendingTimes[slot].orEmpty()) {
                if (p.directionHint != row.direction.name || p.knownAmountCents == row.amountCents ||
                    !TimeX.withinMillis(p.occurredAt, row.occurredAt, 180_000L)) continue
                val notice = byNotice[p.notificationId]
                val name = listOfNotNull(p.counterparty, notice?.parseMerchant, notice?.parseCounterparty)
                    .firstOrNull { merchantKey(it) in names } ?: continue
                result += StatementDifference(p.id, p.occurredAt, p.knownAmountCents,
                    if (p.knownAmountCents == null) "同商户，待补金额" else "同商户，金额不同", name, true)
            }
        }
        return result.sortedBy { TimeX.distanceSaturated(it.at, row.occurredAt) }
    }

    fun find(row: StatementRow, account: Long): List<ImportCandidate> {
        val type = typeFor(row) ?: return emptyList()
        val matches = mutableListOf<ImportCandidate>()
        for (tx in posted[row.amountCents].orEmpty()) {
            if (tx.type != type || tx.postings.none { it.accountId == account } ||
                !TimeX.withinMillis(tx.occurredAt, row.occurredAt, 120_000L)) continue
            val source = when (tx.source) {
                TxSource.MANUAL -> "手记"
                TxSource.IMPORT -> "其他已导入记录"
                TxSource.AUTO -> "自动记账"
                TxSource.PENDING_CONFIRM -> "已确认通知"
            }
            matches += ImportCandidate(tx.id, false, tx.occurredAt,
                listOfNotNull(source, "银行短信".takeIf { tx.id in smsTx }, tx.channel, tx.merchant).filter { it.isNotBlank() }.joinToString(" · "))
        }
        for (event in open[row.amountCents].orEmpty()) {
            if (event.directionHint != row.direction.name || !TimeX.withinMillis(event.occurredAt, row.occurredAt, 180_000L)) continue
            val label = if (byNotice[event.notificationId]?.evidenceType == EvidenceType.BANK_SMS.name) "银行短信"
                else NotificationPlatform.resolve(event.sourcePackage)?.label
                ?: if (event.sourcePackage == "sms" || event.sourcePackage.all { it.isDigit() }) "短信" else "通知"
            matches += ImportCandidate(event.id, true, event.occurredAt,
                listOfNotNull("待确认", label, event.counterparty).joinToString(" · "))
        }
        return matches.sortedBy { TimeX.distanceSaturated(it.at, row.occurredAt) }
    }
}

// 一次性预览与撤销校验。只保存摘要和行号，不复制通知正文。
internal suspend fun MonertiaDatabase.statementRevision(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: Any?) {
        digest.update(value.toString().toByteArray())
        digest.update(0.toByte())
    }
    accountDao().getAll().sortedBy { it.id }.forEach(::add)
    snapshotDao().getAll().sortedBy { it.id }.forEach(::add)
    transactionDao().getAll().forEach(::add)
    transactionDao().getAllPostings().sortedBy { it.id }.forEach(::add)
    transactionDao().getAllAllocations().sortedBy { it.id }.forEach(::add)
    txSourceDao().getAll().sortedBy { it.id }.forEach(::add)
    externalRefDao().getAll().sortedBy { it.id }.forEach(::add)
    importBatchDao().getAll().forEach(::add)
    for (p in pendingDao().getAll().sortedBy { it.id }) {
        if (p.status !in setOf("DISMISSED", "EXPIRED")) add(p)
    }
    notificationDao().openPendingNotifications().forEach(::add)
    pendingDao().getAllEvidence().sortedBy { it.id }.forEach(::add)
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class StatementChanges {
    val token = UUID.randomUUID().toString()
    val corrections = JSONArray()
    val transactions = JSONArray()
    val snapshots = JSONArray()
    val sources = JSONArray()
    val refs = JSONArray()
    val pending = JSONArray()
    val notifications = JSONArray()

    suspend fun resolve(repo: MonertiaRepository, pendingId: Long, txId: Long, now: Long) {
        val db = repo.db
        val p = requireNotNull(db.pendingDao().getById(pendingId))
        require(p.resolvedTxId == null && p.status !in setOf("CONFIRMED", "EXPIRED", "DISMISSED")) { "待确认已变化，请重新预览" }
        val ids = listOfNotNull(p.notificationId) + db.pendingDao().evidenceFor(p.id).mapNotNull {
            it.rawRef?.takeIf { raw -> raw.startsWith("notification:") }?.substringAfter(':')?.toLongOrNull()
        }
        for (id in ids.distinct()) {
            val n = requireNotNull(db.notificationDao().getById(id)) { "原通知已变化，请重新预览" }
            require(n.linkedTxId == null && db.txSourceDao().getForNotification(id).isEmpty()) { "通知已有归属，请核对已有流水" }
            notifications.put(JSONObject().put("id", id).put("status", n.status).put("updated", n.updatedAt)
                .put("tx", txId).put("version", n.updateVersion).put("count", n.deliveryCount))
            db.notificationDao().linkToTx(id, txId, if (id == p.notificationId) "LINKED" else "EVIDENCE_ONLY", now)
            sources.put(db.txSourceDao().insert(TxSourceEntity(txId = txId, role = repo.roleForNotificationRecord(n).name,
                notificationId = id, matchConfidence = 100, linkedAt = now)))
        }
        pending.put(JSONObject().put("id", p.id).put("status", p.status).put("tx", txId))
        db.pendingDao().update(p.copy(status = "CONFIRMED", resolvedTxId = txId))
    }

    suspend fun save(db: MonertiaDatabase, batchId: Long, previous: ImportBatchEntity?) {
        val json = JSONObject().put("token", token).put("batch", batchId)
            .put("corrections", corrections).put("tx", transactions).put("snap", snapshots).put("sources", sources).put("refs", refs)
            .put("pending", pending).put("notifications", notifications).put("revision", db.statementRevision())
        if (previous != null) json.put("previous", JSONObject().put("count", previous.importedCount)
            .put("history", previous.historicalCount).put("skip", previous.skippedCount)
            .put("dup", previous.duplicateCount).put("anchor", previous.anchorAt).put("balance", previous.anchorBalanceCents))
        db.appMetaDao().upsert(AppMetaEntity(LAST_IMPORT, json.toString()))
    }
}

internal suspend fun MonertiaDatabase.lastStatementImport() =
    appMetaDao().get(LAST_IMPORT)?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }

suspend fun MonertiaRepository.undoStatementImport(token: String, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val j = requireNotNull(db.lastStatementImport()) { "没有可撤销的导入" }
        require(j.getString("token") == token && j.getString("revision") == db.statementRevision()) {
            "账本或待确认已变化，无法安全撤销。请核对流水。"
        }
        val id = j.getLong("batch")
        val batch = db.importBatchDao().getAll().single { it.id == id }
        fun array(key: String) = j.getJSONArray(key)
        fun ids(key: String) = array(key).let { a -> List(a.length()) { a.getLong(it) } }
        for (i in 0 until array("notifications").length()) {
            val entry = array("notifications").getJSONObject(i)
            val rec = requireNotNull(db.notificationDao().getById(entry.getLong("id")))
            require(rec.linkedTxId == entry.getLong("tx") && rec.updateVersion == entry.getInt("version") &&
                rec.deliveryCount == entry.getInt("count")) { "关联通知已变化，撤销已停止" }
            db.notificationDao().update(rec.copy(status = entry.getString("status"), linkedTxId = null,
                updatedAt = entry.getLong("updated")))
        }
        for (i in 0 until array("pending").length()) {
            val entry = array("pending").getJSONObject(i)
            val p = requireNotNull(db.pendingDao().getById(entry.getLong("id")))
            require(p.resolvedTxId == entry.getLong("tx") && p.status == "CONFIRMED")
            db.pendingDao().update(p.copy(status = entry.getString("status"), resolvedTxId = null))
        }
        for (source in ids("sources")) db.txSourceDao().deleteById(source)
        for (ref in ids("refs")) check(db.externalRefDao().removeImportEntry(ref) == 1)
        for (tx in ids("tx")) {
            val row = requireNotNull(db.transactionDao().getById(tx))
            check(row.status == "POSTED" && row.source == "IMPORT")
            db.transactionDao().updateStatus(tx, TxStatus.REVERSED.name, now)
        }
        for (snapshot in ids("snap")) check(db.snapshotDao().removeImportEntry(snapshot) == 1)
        j.optJSONArray("corrections")?.let { corrections ->
            for (i in 0 until corrections.length()) restoreStatementCash(corrections.getJSONObject(i), now)
        }
        val previous = j.optJSONObject("previous")
        if (previous == null) check(db.importBatchDao().removeImportEntry(id) == 1)
        else db.importBatchDao().update(batch.copy(importedCount = previous.getInt("count"),
            historicalCount = previous.getInt("history"), skippedCount = previous.getInt("skip"),
            duplicateCount = previous.getInt("dup"), anchorAt = if (previous.has("anchor")) previous.getLong("anchor") else null,
            anchorBalanceCents = if (previous.has("balance")) previous.getLong("balance") else null))
        db.appMetaDao().upsert(AppMetaEntity(LAST_IMPORT, ""))
        db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.REVERSE.name,
            entityType = "import_batch", entityId = id, detail = "撤销本次导入，撤回 ${ids("tx").size} 笔新增流水"))
    }
    refreshWithReason("撤销账单导入", now)
}
