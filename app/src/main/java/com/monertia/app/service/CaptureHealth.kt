package com.monertia.app.service

import kotlinx.coroutines.flow.MutableStateFlow

enum class ListenerOverallState(val label: String) {
    UNAUTHORIZED("未授权"),
    DISCONNECTED("已授权但未连接"),
    RECOVERING("正在恢复"),
    CONNECTED_LEDGER_UNAVAILABLE("已连接但账本不可用"),
    HEALTHY("正常运行")
}

internal fun evaluateListenerState(
    granted: Boolean,
    connected: Boolean,
    recovering: Boolean,
    ledgerReady: Boolean
): ListenerOverallState = when {
    !granted -> ListenerOverallState.UNAUTHORIZED
    connected && !ledgerReady -> ListenerOverallState.CONNECTED_LEDGER_UNAVAILABLE
    connected -> ListenerOverallState.HEALTHY
    recovering -> ListenerOverallState.RECOVERING
    else -> ListenerOverallState.DISCONNECTED
}

/** 本进程内的实际回调，不将权限开关当成运行状态，不保存通知内容。 */
internal object CaptureHealth {
    val connected = MutableStateFlow(false)
    val ledgerReady = MutableStateFlow(false)
    val recovering = MutableStateFlow(false)
    val foreground = MutableStateFlow(false)
    val serviceProblem = MutableStateFlow<String?>(null)
    val captureProblem = MutableStateFlow<String?>(null)
    val reconnectProblem = MutableStateFlow(false)
    val lastFailureReason = MutableStateFlow<String?>(null)
    val queuePendingCount = MutableStateFlow(0)
    val queueOverflowCount = MutableStateFlow(0)
    val queueCorruptCount = MutableStateFlow(0)
    val lastProbeAt = MutableStateFlow(0L)
    val lastProbeOk = MutableStateFlow<Boolean?>(null)
    val batteryRestricted = MutableStateFlow(false)
}
