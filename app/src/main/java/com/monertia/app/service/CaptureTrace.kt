package com.monertia.app.service

import com.monertia.app.data.CaptureOutcome
import com.monertia.core.notification.NotificationPlatform
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 仅保留当前测试的步骤，不接收消息正文、联系人或金额。 */
internal object CaptureTrace {
    data class Row(val id: Long, val time: String, val source: String, val stage: String)
    data class Session(val rows: List<Row> = emptyList(), val excluded: Int = 0)
    val current = MutableStateFlow<Session?>(null)
    private val timer = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var timeout: Job? = null
    private var sequence = 0L

    @Synchronized fun toggle() {
        timeout?.cancel()
        if (current.value != null) {
            current.value = null
            return
        }
        current.value = Session()
        timeout = timer.launch {
            delay(600_000)
            synchronized(this@CaptureTrace) { if (isActive) current.value = null }
        }
    }

    @Synchronized fun received(source: NotificationPlatform?): Long? {
        val session = current.value ?: return null
        if (source == null) {
            current.value = session.copy(excluded = session.excluded + 1)
            return null
        }
        val id = ++sequence
        val row = Row(id, LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")),
            source.label, "已回调")
        current.value = session.copy(rows = (listOf(row) + session.rows).take(12))
        return id
    }

    @Synchronized fun stage(id: Long?, label: String) {
        if (id == null) return
        val session = current.value ?: return
        current.value = session.copy(rows = session.rows.map { if (it.id == id) it.copy(stage = label) else it })
    }

    // 仅输出白名单文案，解析器的原始原因可能包含命中词。
    private fun ignoredRule(reason: String): String = when {
        "验证信息" in reason -> "验证信息"
        "尚未完成" in reason -> "交易失败或未完成"
        "失败/取消/关闭" in reason -> "失败或取消"
        "营销" in reason -> "营销或风险提示"
        "普通聊天" in reason -> "普通聊天"
        "提醒" in reason -> "账单或预扣提醒"
        "开通、管理" in reason -> "服务管理"
        "未识别到" in reason -> "未识别交易动作"
        "中性证据" in reason -> "仅作佐证"
        "解析结果未知" in reason -> "无法分类"
        else -> "非交易或证据不足"
    }

    fun describe(outcome: CaptureOutcome): String = when {
        outcome.auditWarning != null -> "结果异常 · 请查看采集诊断"
        outcome.kind == "created" -> "已自动入账"
        outcome.kind == "attached_evidence" -> "已补充待确认凭证"
        outcome.kind == "duplicate" -> "已提取 · 重复投递"
        outcome.kind == "ignored" -> "规则忽略 · ${ignoredRule(outcome.message)}"
        outcome.kind == "updated" -> "已提取 · 更新已有通知"
        outcome.pendingId != null -> "已提取 · 进入待确认"
        outcome.txId != null -> "已提取 · 已关联流水"
        else -> "已提取 · 已处理"
    }
}
