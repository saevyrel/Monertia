package com.monertia.app.service

import android.content.Context
import com.monertia.core.notification.NotificationPlatform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** 只持久化用户选择。临时处理状态只含平台、时间与固定文案，不含通知字段。 */
internal object PlatformCapture {
    class Progress(val time: Long, val label: String)
    val latest = MutableStateFlow<Map<NotificationPlatform, Progress>>(emptyMap())
    private fun prefs(context: Context) =
        context.getSharedPreferences("notification_sources", Context.MODE_PRIVATE)

    fun enabled(context: Context, source: NotificationPlatform) =
        prefs(context).getBoolean(source.name, source.enabledByDefault)

    fun setEnabled(context: Context, source: NotificationPlatform, enabled: Boolean) {
        prefs(context).edit().putBoolean(source.name, enabled).apply()
        ReconnectReview.hint.clear()
    }

    class Event(val source: NotificationPlatform, val time: Long, private val trace: Long?, private val sample: Long?) {
        private var current: Progress? = null

        fun noText(groupSummary: Boolean) {
            if (groupSummary) CaptureTrace.stage(trace, "空白分组摘要，已跳过")
            else stage("无可读文本", "无可读文本")
        }

        fun stage(label: String, fields: String? = null) {
            ListenerCheck.evidence.update(sample, label, fields)
            CaptureTrace.stage(trace, label)
            val next = Progress(time, label)
            // 旧回调在后台处理完时，不能覆盖同平台较新的状态。
            latest.update { if (current == null || it[source] === current) it + (source to next) else it }
            current = next
        }
    }

    fun begin(context: Context, packageName: String, time: Long, summary: Boolean = false): Event? {
        val source = NotificationPlatform.resolve(packageName)
        val trace = CaptureTrace.received(source)
        if (source == null) return null
        val sample = if (source == NotificationPlatform.WECHAT) ListenerCheck.evidence.begin(time, summary) else null
        if (!enabled(context, source)) {
            ListenerCheck.evidence.update(sample, "来源已关闭", "未读取")
            CaptureTrace.stage(trace, "来源已关闭，未读取")
            return null
        }
        return Event(source, time, trace, sample)
    }
}
