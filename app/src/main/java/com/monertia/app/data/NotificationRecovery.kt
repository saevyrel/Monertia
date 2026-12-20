package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.model.*
import com.monertia.core.notification.*

/** 预览只保留展示字段和投递摘要。提交必须重新从系统取得同一条通知。 */
internal data class RecoveryRow(
    val delivery: String,
    val platform: NotificationPlatform,
    val time: Long,
    val amount: Long?,
    val description: String,
    val candidates: List<ImportCandidate>
)

internal data class RecoveryReview(
    val rows: List<RecoveryRow>, val known: Int, val ignored: Int, val failed: Int
)

private const val STALE = "通知或账本已变化，请重新扫描后核对"

// 订单去重仅限同包、同方向、同金额的近期通知。短信另按发件人隔离，不跨账户或渠道猜配。
internal suspend fun NotificationDao.paymentReplay(n: CapturedNotification, parsed: ParsedNotification): NotificationRecordEntity? {
    if (n.source != CaptureSource.NOTIFICATION || n.postTime <= 0) return null
    return samePayment(n.packageName, parsed.externalId ?: return null, parsed.directionHint.name,
        parsed.currency, parsed.amountCents ?: return null,
        TimeX.minusClamped(n.postTime, 86_400_000L), TimeX.plusClamped(n.postTime, 86_400_000L))
}

private suspend fun MonertiaDatabase.alreadyCaptured(n: CapturedNotification, parsed: ParsedNotification): Boolean {
    val dao = notificationDao()
    if (dao.findByDeliveryKey(NotificationIdentity.deliveryKey(n)) != null ||
        dao.samePosting(n.packageName, n.postTime, NotificationIdentity.contentHash(n)) != null) return true
    if (dao.paymentReplay(n, parsed) != null) return true
    val prior = n.notificationKey?.let { dao.findByNotificationKey(it, n.packageName) } ?: return false
    return !prior.toDomain().startsSeparateEvent(n, parsed)

}

private suspend fun MonertiaDatabase.recoveryRow(
    n: CapturedNotification, parsed: ParsedNotification, now: Long
): RecoveryRow {
    val source = requireNotNull(NotificationPlatform.resolve(n.packageName))
    val type = when (parsed.txKindHint) {
        TxKindHint.CASH_EXPENSE -> TxType.EXPENSE_CASH
        TxKindHint.CREDIT_EXPENSE -> TxType.EXPENSE_CREDIT
        TxKindHint.INCOME -> TxType.INCOME
        TxKindHint.REPAYMENT -> TxType.REPAYMENT
        else -> null
    }
    val label = when (parsed.directionHint) {
        DirectionHint.EXPENSE -> if (type == TxType.EXPENSE_CREDIT) "信用消费" else "支出"
        DirectionHint.INCOME -> "收入"
        DirectionHint.REFUND -> "退款"
        DirectionHint.REPAYMENT -> "还款"
        DirectionHint.TRANSFER -> "转账"
        else -> "待核对"
    }
    val matches = mutableListOf<ImportCandidate>()
    val amount = parsed.amountCents
    if (amount != null && amount > 0 && parsed.evidenceType !in setOf(
            EvidenceType.SELF_TRANSFER_NOTICE, EvidenceType.TRANSFER_PENDING, EvidenceType.RED_PACKET)) {
        val accounts = accountDao().getAll().associate { it.id to it.name }
        for (tx in transactionDao().recoveryCandidates(amount, TimeX.minusClamped(n.postTime, 120_000L), TimeX.plusClamped(n.postTime, 120_000L))) {
            if (tx.currency != parsed.currency || tx.historicalOnly) continue
            val compatible = if (parsed.directionHint == DirectionHint.REFUND)
                tx.type in setOf("REFUND_CASH", "REFUND_CREDIT") else tx.type == type?.name
            if (!compatible) continue
            val account = accounts[tx.fundingAccountId]
            matches += ImportCandidate(tx.id, false, tx.occurredAt,
                listOfNotNull("已入账", account, tx.merchant).joinToString(" · "))
        }
        // 只给普通收支待确认补同额凭证，保留信用产品、转账、退款等专用确认流程。
        if (type == TxType.EXPENSE_CASH || type == TxType.INCOME) {
            for (p in pendingDao().recoveryCandidates(amount, TimeX.minusClamped(n.postTime, 180_000L), TimeX.plusClamped(n.postTime, 180_000L))) {
                if (p.resolvedTxId != null || p.relatedTxId != null || p.status in setOf("DISMISSED", "EXPIRED", "CONFIRMED") ||
                    p.kind !in setOf("AMBIGUOUS_MATCH", "AMOUNT_MISSING_PAYMENT", "AMOUNT_MISSING_INCOME", "SUSPECTED_DUPLICATE") ||
                    (p.expiresAt != null && p.expiresAt <= now) || p.directionHint != parsed.directionHint.name) continue
                val original = p.notificationId?.let { notificationDao().getById(it) }
                if (p.notificationId != null && (original == null || original.linkedTxId != null ||
                        original.parseCurrency != parsed.currency || original.txKindHint !in setOf(parsed.txKindHint.name, "NONE"))) continue
                val platform = NotificationPlatform.resolve(p.sourcePackage)?.label ?: "其他来源"
                matches += ImportCandidate(p.id, true, p.occurredAt,
                    listOfNotNull("待确认", platform, p.counterparty ?: original?.parseMerchant).joinToString(" · "))
            }
        }
    }
    return RecoveryRow(NotificationIdentity.deliveryKey(n), source, n.postTime, amount,
        listOfNotNull(label, parsed.merchant ?: parsed.counterparty).joinToString(" · "),
        matches.sortedBy { TimeX.distanceSaturated(it.at, n.postTime) })
}

private fun ParsedNotification.recoverable() =
    kind == ParsedKind.TRANSACTION || kind == ParsedKind.PENDING_NO_AMOUNT

internal suspend fun MonertiaRepository.previewRecovery(
    visible: List<CapturedNotification>, now: Long = System.currentTimeMillis()
): RecoveryReview = db.withTransaction {
    val parser = NotificationParser()
    val seen = mutableSetOf<Pair<Long, String>>()
    val rows = mutableListOf<RecoveryRow>()
    var known = 0
    var ignored = 0
    var failed = 0
    for (n in visible.sortedByDescending { it.postTime }) {
        if (n.postTime <= 0 || n.postTime > now || n.source != CaptureSource.NOTIFICATION ||
            NotificationPlatform.resolve(n.packageName) == null || n.notificationKey.isNullOrBlank()) {
            ignored++
            continue
        }
        if (!seen.add(n.postTime to NotificationIdentity.contentHash(n))) {
            known++
            continue
        }
        val parsed = runCatching { parser.parse(n) }.getOrNull()
        when {
            parsed == null -> failed++
            db.alreadyCaptured(n, parsed) -> known++
            !parsed.recoverable() -> ignored++
            else -> rows += db.recoveryRow(n, parsed, now)
        }
    }
    RecoveryReview(rows, known, ignored, failed)
}

/** 仅新增待确认或凭证，不调用实时自动入账分支。与实时回调共享 Room 写事务。 */
internal suspend fun MonertiaRepository.recoverVisible(
    row: RecoveryRow, fresh: CapturedNotification, target: ImportCandidate?,
    now: Long = System.currentTimeMillis(), stillAllowed: () -> Boolean
): String {
    val result = db.withTransaction {
        require(stillAllowed() && fresh.source == CaptureSource.NOTIFICATION && !fresh.notificationKey.isNullOrBlank() &&
            fresh.postTime in 1L..now && NotificationIdentity.deliveryKey(fresh) == row.delivery) { STALE }
        val parsed = NotificationParser().parse(fresh)
        require(!db.alreadyCaptured(fresh, parsed)) { "这条通知已有记录，请刷新并查看收件箱" }
        require(parsed.recoverable() && db.recoveryRow(fresh, parsed, now) == row &&
            (target == null || target in row.candidates)) { STALE }
        val record = NotificationRecord(
            fingerprint = NotificationIdentity.fingerprint(fresh, now), contentHash = NotificationIdentity.contentHash(fresh),
            deliveryKey = row.delivery, notificationKey = fresh.notificationKey, packageName = fresh.packageName,
            title = NotificationPayload.effectiveTitle(fresh), text = NotificationPayload.effectiveText(fresh),
            postTime = fresh.postTime, receivedAt = now, parse = parsed, createdAt = now, updatedAt = now,
            status = if (target == null) NotificationRecordStatus.PENDING else NotificationRecordStatus.EVIDENCE_ONLY,
            linkedTxId = target?.takeUnless { it.pending }?.id
        ).toEntity()
        val id = db.notificationDao().insert(record)
        val message = when {
            target == null -> {
                if (parsed.txKindHint == TxKindHint.CREDIT_EXPENSE && !parsed.creditProduct.isNullOrBlank() && parsed.hasAmount)
                    createCreditDiscoveryPending(parsed, fresh, id, now, "通知栏恢复")
                else createPending(parsed, fresh, id, now, forceAmbiguous = false, reason = "通知栏恢复")
                "已转入收件箱，确认后才会入账"
            }
            target.pending -> {
                val pending = requireNotNull(db.pendingDao().getById(target.id))
                db.pendingDao().insertEvidence(AmountEvidenceEntity(pendingEventId = pending.id,
                    source = AmountEvidenceSource.LATER_NOTIFICATION.name, amountCents = parsed.amountCents,
                    confidence = 100, rawRef = "notification:$id", createdAt = now))
                db.pendingDao().update(pending.copy(lastEvidenceAt = now))
                "已补充待确认凭证，未新增交易"
            }
            else -> {
                db.txSourceDao().insert(TxSourceEntity(txId = target.id, role = roleForNotificationRecord(record).name,
                    notificationId = id, matchConfidence = 100, linkedAt = now))
                "已关联原流水，余额未变"
            }
        }
        db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.UPDATE.name,
            entityType = "notification", entityId = id, detail = "通知栏恢复 · $message"))
        require(stillAllowed()) { STALE }
        message
    }
    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { refresh(now) }
    return result
}
