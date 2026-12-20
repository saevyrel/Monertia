package com.monertia.app.data

import com.monertia.app.data.db.*
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import org.json.JSONArray
import org.json.JSONObject

/** 只修改已核实的单笔普通现金分录。保留交易、分录、分配和订单的原始编号。 */
private suspend fun MonertiaRepository.rewriteCash(
    id: Long, amount: Long, account: Long, funding: Long?, status: String, now: Long, reason: String
) {
    val dao = db.transactionDao()
    val entity = requireNotNull(dao.getById(id))
    val posting = dao.postingsFor(id).single()
    val allocation = dao.allocationsFor(id).single()
    val names = db.accountDao().getAll().associate { it.id to it.name }
    val before = txSnapshot(requireNotNull(loadTransaction(id)), names)
    require(amount > 0 && entity.status == "POSTED" && entity.type in setOf("INCOME", "EXPENSE_CASH"))
    dao.updatePosting(posting.copy(accountId = account, amountCents = if (entity.type == "INCOME") amount else -amount))
    dao.updateAllocation(allocation.copy(amountCents = amount))
    dao.update(entity.copy(amountCents = amount, fundingAccountId = funding, fundingStatus = status))
    val updated = requireNotNull(loadTransaction(id))
    require(LedgerEngine.validate(updated).isEmpty()) { "修正后账务校验失败" }
    insertRevision(id, "FINANCIAL", reason, before, txSnapshot(updated, names),
        listOf("保留原流水，按实际分录和余额快照重算"), now)
    bumpRevision(id, now)
    db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.UPDATE.name,
        entityType = "transaction", entityId = id, detail = reason))
}

internal suspend fun MonertiaRepository.correctStatementCash(
    id: Long, amount: Long, account: Long, now: Long, changes: StatementChanges
) {
    val tx = requireNotNull(db.transactionDao().getById(id))
    val oldAccount = db.transactionDao().postingsFor(id).single().accountId
    val previous = JSONObject().put("id", id).put("amount", tx.amountCents).put("account", oldAccount)
        .put("funding", tx.fundingAccountId).put("status", tx.fundingStatus)
    val moved = JSONArray()
    if (oldAccount != account) {
        for (ref in db.externalRefDao().getAll().filter { it.txId == id }) {
            moved.put(JSONObject().put("id", ref.id).put("account", ref.accountId))
            db.externalRefDao().updateReference(ref.copy(accountId = account))
        }
    }
    changes.corrections.put(previous.put("moved", moved))
    rewriteCash(id, amount, account, account, "CONFIRMED", now, "按账单修正金额或账户")
}

internal suspend fun MonertiaRepository.restoreStatementCash(previous: JSONObject, now: Long) {
    val id = previous.getLong("id")
    fun JSONObject.optionalId(key: String) = if (isNull(key)) null else getLong(key)
    val moved = previous.getJSONArray("moved")
    if (moved.length() > 0) {
        val refs = db.externalRefDao().getAll().filter { it.txId == id }.associateBy { it.id }
        for (i in 0 until moved.length()) {
            val old = moved.getJSONObject(i)
            val ref = refs.getValue(old.getLong("id"))
            db.externalRefDao().updateReference(ref.copy(accountId = old.optionalId("account")))
        }
    }
    rewriteCash(id, previous.getLong("amount"), previous.getLong("account"), previous.optionalId("funding"),
        previous.getString("status"), now, "撤销账单修正")
}
