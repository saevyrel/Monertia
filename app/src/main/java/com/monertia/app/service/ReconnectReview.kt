package com.monertia.app.service

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** 仅保留本次连接的条数。页面打开后重新读取，不复用后台读取的通知内容。 */
internal class RecoveryHint {
    val count = MutableStateFlow(0)
    private var job: Job? = null
    private var generation = 0L

    @Synchronized fun clear() {
        generation++
        job?.cancel()
        job = null
        count.value = 0
    }

    @Synchronized fun schedule(scope: CoroutineScope, allowed: () -> Boolean, scan: suspend () -> Int) {
        clear()
        if (!allowed()) return
        val token = generation
        job = scope.launch {
            delay(2500)
            if (!allowed()) return@launch
            val size = try {
                scan()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (allowed()) CaptureHealth.captureProblem.value = "重连检查未完成，请在收件箱手动扫描"
                return@launch
            }
            synchronized(this@RecoveryHint) {
                if (token == generation && allowed()) count.value = size
            }
        }
    }
}

internal object ReconnectReview {
    val hint = RecoveryHint()
    private fun prefs(context: Context) = context.getSharedPreferences("notification_sources", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean("reconnect_preview", false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("reconnect_preview", value).apply()
        if (!value) hint.clear()
    }
}
