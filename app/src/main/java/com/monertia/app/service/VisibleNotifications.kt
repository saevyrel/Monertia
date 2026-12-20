package com.monertia.app.service

import android.app.Notification
import android.os.Bundle
import android.os.Process
import android.service.notification.StatusBarNotification
import com.monertia.app.data.*
import com.monertia.core.notification.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class VisiblePreview(
    val connection: Long, val review: RecoveryReview, val summaries: Int, val empty: Int, val disabled: Int
)

internal object VisibleNotifications {
    private fun listener(): CaptureListenerService {
        val service = CaptureListenerService.connectedListener() ?: error("监听未连接，请先检查通知使用权")
        check(ListenerStatus.isEnabled(service)) { "通知使用权未开启" }
        return service
    }

    private fun visible(service: CaptureListenerService): Array<StatusBarNotification> =
        runCatching { service.activeNotifications }.getOrNull() ?: error("系统未返回通知列表，请检查监听连接")

    private fun StatusBarNotification.isSummary() = notification.flags and Notification.FLAG_GROUP_SUMMARY != 0

    private fun StatusBarNotification.read(now: Long) = CaptureListenerService.buildCaptured(
        packageName, key, postTime, now, notification.extras ?: Bundle.EMPTY
    )

    suspend fun preview(repo: MonertiaRepository): VisiblePreview = withContext(Dispatchers.IO) {
        val service = listener()
        val connection = requireNotNull(CaptureListenerService.currentConnection()) { "连接已断开" }
        val items = visible(service)
        val now = System.currentTimeMillis()
        val captured = mutableListOf<CapturedNotification>()
        var summaries = 0
        var empty = 0
        var disabled = 0
        var failed = 0
        for (item in items) {
            if (item.user != Process.myUserHandle()) continue
            val platform = NotificationPlatform.resolve(item.packageName) ?: continue
            if (!PlatformCapture.enabled(service, platform)) { disabled++; continue }
            if (item.isSummary()) { summaries++; continue }
            val n = runCatching { item.read(now) }.getOrNull()
            when {
                n == null -> failed++
                n.readableFields() == null -> empty++
                else -> captured += n
            }
        }
        val review = repo.previewRecovery(captured, now)
        check(connection == CaptureListenerService.currentConnection() && ListenerStatus.isEnabled(service)) {
            "监听连接已变化，请重新扫描"
        }
        VisiblePreview(connection, review.copy(failed = review.failed + failed), summaries, empty, disabled)
    }

    suspend fun apply(repo: MonertiaRepository, preview: VisiblePreview, row: RecoveryRow, target: ImportCandidate?) =
        withContext(Dispatchers.IO) {
            val service = listener()
            fun allowed() = CaptureListenerService.currentConnection() == preview.connection &&
                CaptureListenerService.connectedListener() === service && ListenerStatus.isEnabled(service) &&
                PlatformCapture.enabled(service, row.platform)
            require(allowed() && row in preview.review.rows) { "连接或来源设置已变化，请重新扫描" }
            val now = System.currentTimeMillis()
            val fresh = visible(service).asSequence().filter {
                it.user == Process.myUserHandle() && it.postTime == row.time &&
                    NotificationPlatform.resolve(it.packageName) == row.platform && !it.isSummary()
            }.mapNotNull { runCatching { it.read(now) }.getOrNull() }
                .firstOrNull { NotificationIdentity.deliveryKey(it) == row.delivery }
                ?: error("原通知已移除或更新，请重新扫描")
            // Room 可能在等待另一条实时回调。提交时按原 key 再检查，避免已划掉的项目写入。
            val key = requireNotNull(fresh.notificationKey)
            repo.recoverVisible(row, fresh, target, now) {
                allowed() && runCatching {
                    service.getActiveNotifications(arrayOf(key))?.any { current ->
                        current.user == Process.myUserHandle() && current.key == key && current.postTime == row.time &&
                            !current.isSummary() && NotificationIdentity.deliveryKey(current.read(now)) == row.delivery
                    } == true
                }.getOrDefault(false)
            }
        }
}
