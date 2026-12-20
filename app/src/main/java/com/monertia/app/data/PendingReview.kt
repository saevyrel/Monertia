package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.model.AuditAction
import com.monertia.core.model.SafeMoneyMath.sumExactBigOf
import com.monertia.core.model.TimeX
import java.math.BigInteger

/** 仅在收件箱打开时生成，提交时在同一事务内重新核实。 */
@ConsistentCopyVisibility
data class PendingReview internal constructor(
    internal val event: PendingEventEntity,
    internal val versions: List<Pair<Long, Int>>,
    internal val transactions: List<TransactionEntity>,
    val candidates: List<ImportCandidate>,
    val checkedAmount: Long? = event.knownAmountCents,
    val canLink: Boolean = true
)

internal suspend fun MonertiaDatabase.pendingReview(id: Long, now: Long, enteredAmount: Long? = null): PendingReview {
    val p = requireNotNull(pendingDao().getById(id)) { "待确认不存在" }
    require(p.status !in setOf("CONFIRMED", "DISMISSED", "EXPIRED") && p.resolvedTxId == null &&
        (p.expiresAt == null || p.expiresAt > now)) { "这条待确认已处理或过期，请刷新收件箱" }
    val empty = PendingReview(p, emptyList(), emptyList(), emptyList(), enteredAmount ?: p.knownAmountCents)
    val amount = empty.checkedAmount ?: return empty
    if (amount <= 0 || p.relatedTxId != null || p.notificationId == null ||
        p.kind !in setOf("AMBIGUOUS_MATCH", "SUSPECTED_DUPLICATE", "AMOUNT_MISSING_PAYMENT", "AMOUNT_MISSING_INCOME")) return empty
    val type = when (p.directionHint) {
        "EXPENSE" -> "EXPENSE_CASH"
        "INCOME" -> "INCOME"
        else -> return empty
    }
    val refs = pendingDao().evidenceFor(id).mapNotNull {
        it.rawRef?.takeIf { ref -> ref.startsWith("notification:") }?.substringAfter(':')?.toLongOrNull()
    }
    var compatible = p.knownAmountCents == null || p.knownAmountCents == amount
    val versions = (listOf(p.notificationId) + refs).distinct().sorted().map { ref ->
        val n = notificationDao().getById(ref) ?: return empty
        if (n.linkedTxId != null || n.parseCurrency != "CNY" || n.directionHint != p.directionHint ||
            n.txKindHint !in setOf("CASH_EXPENSE", "INCOME", "NONE")) return empty
        if (n.parseAmountCents != null && n.parseAmountCents != amount) compatible = false
        ref to n.updateVersion
    }
    val matches = transactionDao().recoveryCandidates(
        amount, TimeX.minusClamped(p.occurredAt, 120_000L), TimeX.plusClamped(p.occurredAt, 120_000L)
    )
        .filter { it.type == type && it.currency == "CNY" && !it.historicalOnly && it.reversalOfTxId == null }
        .sortedBy { TimeX.distanceSaturated(it.occurredAt, p.occurredAt) }
    val accounts = if (matches.isEmpty()) emptyMap() else accountDao().getAll().associate { it.id to it.name }
    val choices = matches.map { tx ->
        val source = when (tx.source) {
            "AUTO" -> "自动记账"
            "IMPORT" -> "账单导入"
            "PENDING_CONFIRM" -> "已确认通知"
            else -> "手记"
        }
        ImportCandidate(tx.id, false, tx.occurredAt,
            listOfNotNull(source, accounts[tx.fundingAccountId], tx.merchant).joinToString(" · "))
    }
    return PendingReview(p, versions, matches, choices, amount, compatible)
}

suspend fun MonertiaRepository.previewPendingReview(id: Long, enteredAmount: Long? = null): PendingReview =
    db.withTransaction { db.pendingReview(id, System.currentTimeMillis(), enteredAmount) }

internal suspend fun MonertiaDatabase.verifyReview(id: Long, review: PendingReview) {
    require(review == pendingReview(id, System.currentTimeMillis(), review.checkedAmount)) { "待确认或候选流水已变化，请重新打开核对" }
}

suspend fun MonertiaRepository.linkPendingReview(review: PendingReview, txId: Long) {
    db.withTransaction {
        val id = review.event.id
        db.verifyReview(id, review)
        require(review.canLink) { "通知与所填金额不一致，不能直接关联" }
        require(review.candidates.any { it.id == txId }) { "请选择列表中的流水" }
        val now = System.currentTimeMillis()
        if (review.event.knownAmountCents == null) {
            val amount = requireNotNull(review.checkedAmount)
            db.pendingDao().insertEvidence(AmountEvidenceEntity(
                pendingEventId = id, source = com.monertia.core.notification.AmountEvidenceSource.MANUAL.name,
                amountCents = amount, confidence = 100, createdAt = now
            ))
            db.pendingDao().update(review.event.copy(knownAmountCents = amount, lastEvidenceAt = now))
        }
        // 复用账单核对的凭证绑定逻辑，不生成导入批次、分录或余额快照。
        StatementChanges().resolve(this@linkPendingReview, id, txId, now)
        db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.PENDING_CONFIRM.name,
            entityType = "pending", entityId = id, detail = "linked existing tx $txId"))
    }
    refresh()
}

/** Conditions displayed for a pending cash refund, checked again in the write transaction. */
@ConsistentCopyVisibility
data class PendingRefundTarget internal constructor(
    internal val transaction: TransactionEntity,
    val accountId: Long,
    val accountName: String,
    val remainingCents: Long
) {
    val id get() = transaction.id
    val amount get() = transaction.amountCents
    val merchant get() = transaction.merchant?.ifBlank { null } ?: "现金支出"
    val at get() = transaction.occurredAt
}

private suspend fun MonertiaDatabase.refundOptions(at: Long, onlyId: Long? = null): List<PendingRefundTarget> {
    val txs = transactionDao().getAll().filter { it.status == "POSTED" }
    val refundsByOriginal = txs.filter { it.refundOfTxId != null }.groupBy { it.refundOfTxId }
    val cash = accountDao().getAll().filter { it.kind == "CASH" && it.currency == "CNY" && !it.archived }.associateBy { it.id }
    val legs = if (onlyId == null) transactionDao().getAllPostings() else transactionDao().postingsFor(onlyId)
    val accounts = legs.filter { it.role == "CASH_LEG" }.groupBy { it.txId }
    return txs.mapNotNull { tx ->
        if (tx.type != "EXPENSE_CASH" || tx.currency != "CNY" || tx.occurredAt > at ||
            tx.reversalOfTxId != null || onlyId != null && tx.id != onlyId) return@mapNotNull null
        val leg = accounts[tx.id]?.singleOrNull() ?: return@mapNotNull null
        val account = cash[leg.accountId] ?: return@mapNotNull null
        if (leg.amountCents != -tx.amountCents) return@mapNotNull null
        val refundedTotal = refundsByOriginal[tx.id].orEmpty().sumExactBigOf { it.amountCents }
        val left = BigInteger.valueOf(tx.amountCents).subtract(refundedTotal)
        if (left < BigInteger.ONE || left > BigInteger.valueOf(tx.amountCents)) return@mapNotNull null
        PendingRefundTarget(tx, account.id, account.name, left.toLong())
    }
}

internal suspend fun MonertiaDatabase.refundTarget(id: Long, at: Long) = refundOptions(at, id).singleOrNull()

internal suspend fun MonertiaRepository.pendingRefundOptions(pendingId: Long) = db.withTransaction {
    val p = db.pendingReview(pendingId, System.currentTimeMillis()).event
    db.refundOptions(p.occurredAt)
}

@ConsistentCopyVisibility
data class FundingReview internal constructor(
    internal val event: PendingEventEntity, internal val transaction: TransactionEntity, val originalId: Long
)

internal suspend fun MonertiaDatabase.fundingReview(pendingId: Long, now: Long): FundingReview {
    val p = pendingReview(pendingId, now).event
    require(p.kind == "FUNDING_RECLASS") { "该提醒不能更改扣款账户" }
    val tx = requireNotNull(p.relatedTxId?.let { transactionDao().getById(it) }) { "缺少原交易" }
    require(tx.status == "POSTED" && tx.type in setOf("EXPENSE_CASH", "INCOME", "REFUND_CASH") &&
        (p.knownAmountCents == null || p.knownAmountCents == tx.amountCents)) { "原交易已变化，请核对账本" }
    val leg = transactionDao().postingsFor(tx.id).singleOrNull { it.role == "CASH_LEG" }
    require(leg != null && (tx.fundingAccountId == null || tx.fundingAccountId == leg.accountId)) { "请核对原账户分录" }
    return FundingReview(p, tx, leg.accountId)
}

internal suspend fun MonertiaRepository.previewFundingReview(pendingId: Long) =
    db.withTransaction { db.fundingReview(pendingId, System.currentTimeMillis()) }
