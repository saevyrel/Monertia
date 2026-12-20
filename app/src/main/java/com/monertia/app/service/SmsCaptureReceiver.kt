package com.monertia.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.monertia.app.AppGraph
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SmsCaptureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return
        val body = messages.joinToString("") { it.displayMessageBody.orEmpty() }
        if (body.isBlank()) return
        val sender = messages.firstOrNull()?.displayOriginatingAddress ?: "unknown"
        AppGraph.init(context)
        val repo = AppGraph.repoOrNull() ?: return
        val now = System.currentTimeMillis()
        // 关键：通知 key / postTime 使用短信自身时间戳（而不是每次广播的当前时间）。
        // 同一条短信被系统重复广播（多 key/重发）时，sender + 短信时间戳 + 正文相同 → deliveryKey 相同，
        // 由决策层识别为重复投递而不重复入账；不同短信时间戳不同，不会被误并。
        val messageTime = messages.mapNotNull { m -> runCatching { m.timestampMillis }.getOrNull() }
            .filter { it > 0L }
            .maxOrNull() ?: now
        val captured = buildSmsCaptured(
            sender = sender,
            body = body,
            messageTimestampMillis = messageTime,
            now = now
        )
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val outcome = repo.recordCapturedNotification(captured)
                outcome.auditWarning?.let { CaptureHealth.captureProblem.value = it }
                NotificationCenter.notifyCaptureReceipt(context, repo.dashboard.value, outcome)
                TodayWidgetProvider.refresh(context)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                CaptureHealth.captureProblem.value = "短信处理或刷新失败，请核对流水（${failure.javaClass.simpleName}）"
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * 把一条系统短信广播映射为采集输入（纯函数，便于单测）。
 * 标题保留发送方；source=SMS；身份由 sender + 短信时间戳 + 正文决定。
 * 缺少短信时间戳时退化为当前时间（无法跨广播去重，仍可正常解析一次）。
 */
internal fun buildSmsCaptured(
    sender: String,
    body: String,
    messageTimestampMillis: Long,
    now: Long
): CapturedNotification {
    val cleanSender = sender.trim().ifEmpty { "unknown" }
    val ts = if (messageTimestampMillis > 0L) messageTimestampMillis else now
    return CapturedNotification(
        packageName = "sms",
        notificationKey = "sms:$cleanSender:$ts",
        postTime = ts,
        receivedAt = now,
        title = "银行/运营商短信 $cleanSender",
        text = body,
        source = CaptureSource.SMS
    )
}
