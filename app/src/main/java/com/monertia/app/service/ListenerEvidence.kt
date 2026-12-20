package com.monertia.app.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.monertia.core.notification.CapturedNotification
import kotlinx.coroutines.flow.MutableStateFlow

/** 本次连接的回调证据。只接收计数、时间与固定标签，绝不保存通知文本或标识符。 */
internal class ListenerEvidence {
    data class State(
        val external: Int = 0,
        val wechat: Int = 0,
        val summaries: Int = 0,
        val at: Long = 0,
        val fields: String = "",
        val outcome: String = ""
    )
    val state = MutableStateFlow(State())
    private var generation = 0L

    @Synchronized fun reset() {
        generation++
        state.value = State()
    }

    @Synchronized fun external() {
        state.value = state.value.copy(external = state.value.external + 1)
    }

    @Synchronized fun begin(time: Long, summary: Boolean): Long? {
        val old = state.value
        if (summary) {
            state.value = old.copy(summaries = old.summaries + 1)
            return null
        }
        state.value = old.copy(wechat = old.wechat + 1, at = time, fields = "尚未读取", outcome = "已收到回调")
        return ++generation
    }

    @Synchronized fun update(id: Long?, outcome: String, fields: String? = null) {
        if (id != generation) return
        val old = state.value
        state.value = old.copy(fields = fields ?: old.fields, outcome = outcome)
    }
}

internal fun CapturedNotification.readableFields(): String? = when {
    text.isNotBlank() || !bigText.isNullOrBlank() || textLines.isNotEmpty() || messages.isNotEmpty() -> "有正文字段"
    !summaryText.isNullOrBlank() || !subText.isNullOrBlank() -> "仅摘要或副标题"
    title.isNotBlank() || !titleBig.isNullOrBlank() -> "仅标题"
    else -> null
}

internal data class PreviousExit(val time: Long, val reason: String)

/** Android 11+ 只读取本包主进程的系统归因，不读取堆栈，也不推断厂商策略。 */
internal fun previousExit(context: Context): PreviousExit? {
    if (Build.VERSION.SDK_INT < 30) return null
    return runCatching {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
            .firstOrNull { it.processName == context.packageName } ?: return null
        PreviousExit(exit.timestamp, when (exit.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足"
            ApplicationExitInfo.REASON_ANR -> "应用无响应"
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "进程崩溃"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "用户请求停止"
            ApplicationExitInfo.REASON_USER_STOPPED -> "用户会话停止"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源使用过多"
            ApplicationExitInfo.REASON_EXIT_SELF -> "进程自行退出"
            ApplicationExitInfo.REASON_SIGNALED -> "系统信号终止"
            else -> "系统未明确说明（代码 ${exit.reason}）"
        })
    }.getOrNull()
}
