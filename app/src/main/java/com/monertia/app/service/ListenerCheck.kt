package com.monertia.app.service

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.monertia.app.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** 进程内时间戳，不保存通知内容。仅用户点击时发出一次测试消息。 */
internal object ListenerCheck {
    val evidence = ListenerEvidence()
    val bound = MutableStateFlow(0L)
    val connected = MutableStateFlow(0L)
    val disconnected = MutableStateFlow(0L)
    val requested = MutableStateFlow(0L)
    val external = MutableStateFlow(0L)
    val result = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private const val ID = 5103
    private var pending: Pair<String, CompletableDeferred<Unit>>? = null

    fun reset() {
        external.value = 0L
        evidence.reset()
        pending?.second?.cancel()
        result.value = ""
    }

    fun received(id: Int, tag: String?) {
        val check = pending ?: return
        if (id == ID && check.first == tag) check.second.complete(Unit)
    }

    fun start(context: Context) {
        if (busy.value) return
        val app = context.applicationContext
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!ListenerStatus.isEnabled(app)) {
            result.value = "请先开启通知使用权"
            return
        }
        if (M6NotificationDiagnostics.read(app).channelBlocked) {
            result.value = "预算通知无法发送，请检查通知权限和预算渠道。无法据此判断监听。"
            return
        }
        busy.value = true
        result.value = "正在等待系统回调…"
        scope.launch {
            val tag = java.util.UUID.randomUUID().toString()
            val reply = CompletableDeferred<Unit>()
            pending = tag to reply
            try {
                val notification = NotificationCompat.Builder(app, NotificationCenter.CHANNEL_STATUS_V2)
                    .setSmallIcon(R.drawable.ic_stat_fold)
                    .setContentTitle("通知监听自检")
                    .setContentText("正在验证系统回调，测试结束后自动移除。")
                    .setLocalOnly(true).setSilent(true).setTimeoutAfter(12_000L).build()
                manager.notify(tag, ID, notification)
                result.value = if (withTimeoutOrNull(8_000L) { reply.await() } != null)
                    "收到本机测试回调。微信通知是否可读，仍需单独检查。"
                else if (manager.activeNotifications.any { it.id == ID && it.tag == tag })
                    "测试通知已显示，8 秒内未收到回调。请检查监听连接和系统过滤设置。"
                else "未确认测试通知是否显示，请检查预算通知渠道。"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                result.value = "系统未完成自检（${e.javaClass.simpleName}）"
            } finally {
                pending = null
                runCatching { manager.cancel(tag, ID) }
                busy.value = false
            }
        }
    }
}
