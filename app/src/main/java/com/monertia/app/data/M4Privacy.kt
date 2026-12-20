package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.AuditEventEntity
import com.monertia.core.model.AuditAction
import com.monertia.core.model.TxStatus

/** 原始通知正文的默认保留期限（天）；到期由 App 启动/诊断清理。 */
const val RAW_NOTIFICATION_RETENTION_DAYS = 7

data class RawNotificationStats(
    val totalRecords: Int,
    val recordsWithRawText: Int,
    val expiredWithRawText: Int,
    val openPending: Int,
    val openPendingWithRawText: Int,
    val retentionDays: Int
)

data class RawCleanupResult(
    val recordsCleared: Int,
    val pendingCleared: Int,
    val message: String
)

/**
 * M4 隐私与数据生命周期：原始通知正文保留/清理。
 *
 * 分离原则：
 * - 可清理的是“原始通知正文”：notification_records.title / text / parseReasons；
 *   pending_events 的 title / text 在已处理/过期/用户主动清理后改写为占位说明。
 * - 保留的是结构化财务来源证据：fingerprint/deliveryKey/contentHash（去重）、packageName、postTime、
 *   parseKind/parseAmountCents/directionHint/txKindHint/parseChannel、linkedTxId、tx_sources、external_refs、
 *   amount_evidence、交易/修订/审计/导入批次/余额锚点；因此清理原文不会破坏已入账交易、去重或财务追溯。
 * - 默认仅保留必要期限（7 天）；用户可在“备份与恢复/数据与隐私”里主动清理全部原文。
 */
private val RESOLVED_PENDING = setOf("CONFIRMED", "DISMISSED", "EXPIRED")

/** 原文清理后的占位标题；重复清理/统计时不应把占位标题当成原文。 */
const val PENDING_CLEARED_OPEN_TITLE = "待处理记录（原文已清理）"
const val PENDING_CLEARED_RESOLVED_TITLE = "已处理（原文已清理）"

suspend fun MonertiaRepository.rawNotificationStats(
    now: Long = System.currentTimeMillis(),
    retentionDays: Int = RAW_NOTIFICATION_RETENTION_DAYS
): RawNotificationStats {
    val cutoff = now - retentionDays * 24L * 3600_000L
    val notifications = db.notificationDao().getAll()
    val pending = db.pendingDao().getAll()
    return RawNotificationStats(
        totalRecords = notifications.size,
        recordsWithRawText = notifications.count { it.title.isNotBlank() || it.text.isNotBlank() || it.parseReasons.isNotBlank() },
        expiredWithRawText = notifications.count {
            (it.title.isNotBlank() || it.text.isNotBlank() || it.parseReasons.isNotBlank()) && it.receivedAt < cutoff
        },
        openPending = pending.count { it.status !in RESOLVED_PENDING },
        openPendingWithRawText = pending.count {
            it.status !in RESOLVED_PENDING &&
                (it.text.isNotBlank() || (it.title.isNotBlank() && it.title != PENDING_CLEARED_OPEN_TITLE))
        },
        retentionDays = retentionDays
    )
}

/** 自动清理：只清超过保留期的原始通知正文；未过期原文与所有待处理状态/结构化证据保留。 */
suspend fun MonertiaRepository.cleanupExpiredRawNotifications(
    now: Long = System.currentTimeMillis(),
    retentionDays: Int = RAW_NOTIFICATION_RETENTION_DAYS
): RawCleanupResult {
    val cutoff = now - retentionDays * 24L * 3600_000L
    var records = 0
    var pendingCount = 0
    db.withTransaction {
        for (n in db.notificationDao().getAll()) {
            val hasRaw = n.title.isNotBlank() || n.text.isNotBlank() || n.parseReasons.isNotBlank()
            if (hasRaw && n.receivedAt < cutoff) {
                db.notificationDao().update(n.copy(title = "", text = "", parseReasons = "", updatedAt = now))
                records++
            }
        }
        for (p in db.pendingDao().getAll()) {
            val resolved = p.status in RESOLVED_PENDING
            // 已处理/过期且已过保留期：原始标题/正文改为占位，保留金额/类型/时间/来源/关联交易等结构化证据。
            val hasRaw = p.text.isNotBlank() || (p.title.isNotBlank() && p.title != PENDING_CLEARED_RESOLVED_TITLE)
            if (resolved && hasRaw && p.discoveredAt < cutoff) {
                db.pendingDao().update(
                    p.copy(
                        title = PENDING_CLEARED_RESOLVED_TITLE,
                        text = ""
                    )
                )
                pendingCount++
            }
        }
        if (records > 0 || pendingCount > 0) {
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.UPDATE.name, entityType = "privacy",
                    entityId = 0,
                    detail = "auto prune raw notification text: records=$records pending=$pendingCount retentionDays=$retentionDays"
                )
            )
        }
    }
    return RawCleanupResult(
        recordsCleared = records, pendingCleared = pendingCount,
        message = if (records == 0 && pendingCount == 0) "没有超过 ${retentionDays} 天保留期的原始通知正文需要清理"
        else "已清理 ${records} 条通知原文、${pendingCount} 条已处理待办原文；结构化财务证据与去重信息保留"
    )
}

/** 用户主动清理全部原始通知正文（保留全部结构化财务证据、去重与关联；待处理仍可按金额/类型确认）。 */
suspend fun MonertiaRepository.clearAllRawNotifications(
    now: Long = System.currentTimeMillis()
): RawCleanupResult {
    var records = 0
    var pendingCount = 0
    db.withTransaction {
        for (n in db.notificationDao().getAll()) {
            if (n.title.isNotBlank() || n.text.isNotBlank() || n.parseReasons.isNotBlank()) {
                db.notificationDao().update(n.copy(title = "", text = "", parseReasons = "", updatedAt = now))
                records++
            }
        }
        for (p in db.pendingDao().getAll()) {
            val open = p.status !in RESOLVED_PENDING
            val placeholder = if (open) PENDING_CLEARED_OPEN_TITLE else PENDING_CLEARED_RESOLVED_TITLE
            val hasRaw = p.text.isNotBlank() || (p.title.isNotBlank() && p.title != placeholder)
            if (hasRaw) {
                db.pendingDao().update(
                    p.copy(
                        title = placeholder,
                    text = ""
                )
            )
                pendingCount++
            }
        }
        if (records > 0 || pendingCount > 0) {
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.UPDATE.name, entityType = "privacy", entityId = 0,
                    detail = "manual clear all raw notification text: records=$records pending=$pendingCount"
                )
            )
        }
    }
    return RawCleanupResult(
        recordsCleared = records, pendingCleared = pendingCount,
        message = if (records == 0 && pendingCount == 0) "当前没有需要清理的原始通知正文"
        else "已清理全部 ${records} 条通知原文、${pendingCount} 条待办原文；结构化财务证据、去重键、交易/修订/导入记录与关联保留"
    )
}
