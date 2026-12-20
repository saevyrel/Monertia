package com.monertia.app.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * 监听恢复控制器（主线程调用）。
 *
 * 采用限流指数退避持续恢复（默认 10.5s → 20s → 40s → 60s → 120s → 300s 封顶），
 * 避免旧版“3 次后永久放弃”导致长期断连，也绝不进行高频 requestRebind 循环。
 * request() 被调用只代表“已发起请求”，绝不代表“已连接”。
 */
internal class ListenerRecovery(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val backoffScheduleMs: List<Long> = DEFAULT_BACKOFF_MS,
    private val updateGlobalHealth: Boolean = true
) {
    val status = MutableStateFlow("")
    val result = MutableStateFlow("")
    val recovering = MutableStateFlow(false)
    val lastFailureReason = MutableStateFlow<String?>(null)
    val attemptCount = MutableStateFlow(0)
    val lastRequestAt = MutableStateFlow(0L)
    private var attempts = 0
    private var lastAttempt: Long? = null
    private var job: Job? = null
    private var generation = 0L

    fun connected() {
        val count = attempts
        val waiting = job?.isActive == true
        stop()
        result.value = when {
            count > 0 -> "已连接 · 本轮请求 $count 次"
            waiting -> "系统已自行连接"
            else -> ""
        }
    }

    fun stop() {
        generation++
        val oldJob = job
        job = null
        oldJob?.cancel()
        attempts = 0
        lastAttempt = null
        attemptCount.value = 0
        recovering.value = false
        result.value = ""
        status.value = ""
        lastFailureReason.value = null
        if (updateGlobalHealth) {
            CaptureHealth.recovering.value = false
            CaptureHealth.reconnectProblem.value = false
            CaptureHealth.lastFailureReason.value = null
        }
    }

    fun start(
        needed: () -> Boolean,
        initialDelay: Long = 0L,
        forceNow: Boolean = false,
        request: () -> Unit
    ): Boolean {
        if (!needed()) {
            stop()
            return false
        }
        val preserveAttempts = if (forceNow && job?.isActive == true) {
            val elapsed = now() - (lastAttempt ?: Long.MIN_VALUE)
            if (elapsed in 0 until MIN_FORCE_COOLDOWN_MS) {
                status.value = "刚刚已发起重连，请稍候等待系统响应"
                return false
            }
            val prevAttempts = attempts
            generation++
            job?.cancel()
            job = null
            prevAttempts
        } else if (job?.isActive == true) {
            return false
        } else {
            // 新一轮恢复前彻底清理旧状态，避免残留 attempts/lastAttempt/Job
            stop()
            0
        }
        val myGen = generation
        attempts = preserveAttempts
        attemptCount.value = preserveAttempts
        recovering.value = true
        if (updateGlobalHealth) CaptureHealth.recovering.value = true
        status.value = if (preserveAttempts > 0) "正在立即重新请求系统连接…" else "正在恢复 · 等待系统连接"
        job = scope.launch {
            if (!forceNow && initialDelay > 0L) delay(initialDelay)
            var backoffIndex = 0
            while (true) {
                if (myGen != generation || !needed()) {
                    if (myGen == generation) stop()
                    return@launch
                }
                val ts = now()
                lastAttempt = ts
                lastRequestAt.value = ts
                attempts++
                attemptCount.value = attempts
                val failure = runCatching(request).exceptionOrNull()
                if (myGen != generation || attempts == 0) return@launch
                val reason = failure?.javaClass?.simpleName
                lastFailureReason.value = reason
                if (updateGlobalHealth) {
                    CaptureHealth.reconnectProblem.value = failure != null
                    CaptureHealth.lastFailureReason.value = reason
                }
                status.value = if (failure == null) {
                    "已发起恢复请求（第 $attempts 次），等待系统连接"
                } else {
                    "恢复请求受限（第 $attempts 次 · $reason），稍后退避重试"
                }
                if (!needed()) {
                    if (myGen == generation) stop()
                    return@launch
                }
                val interval = backoffScheduleMs.getOrElse(backoffIndex) { backoffScheduleMs.last() }
                if (backoffIndex < backoffScheduleMs.lastIndex) backoffIndex++
                delay(interval)
            }
        }
        return true
    }

    companion object {
        const val MIN_FORCE_COOLDOWN_MS = 3_000L
        val DEFAULT_BACKOFF_MS = listOf(10_500L, 20_000L, 40_000L, 60_000L, 120_000L, 300_000L)
    }
}
