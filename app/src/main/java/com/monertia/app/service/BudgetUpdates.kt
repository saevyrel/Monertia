package com.monertia.app.service

import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.monertia.app.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import com.monertia.app.AppStartup
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** 进程内只订阅一次。预算通知、回执和组件更新不依赖前台服务是否成功启动。 */
internal class BudgetUpdates(private val app: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var afterUnlock: Job? = null
    private val lockEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val off = when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> true
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> false
                else -> return
            }
            afterUnlock?.cancel()
            afterUnlock = scope.launch {
                // The system may still report the previous keyguard state on USER_PRESENT.
                if (!off) kotlinx.coroutines.delay(550)
                val state = AppGraph.repoOrNull()?.dashboard?.value ?: return@launch
                if (state.loadedAt == 0L) return@launch
                runCatching { NotificationCenter.refreshPostedPrivacy(app, state) }
            }
        }
    }

    fun start() {
        // USER_PRESENT can originate in SystemUI under its own UID. Only accept these
        // protected system actions. Never infer unlocked state from the broadcast.
        ContextCompat.registerReceiver(app, lockEvents, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_EXPORTED)
        bind()
    }

    /**
     * 绑定/重绑到 AppGraph 当前 Repository。备份恢复后 AppGraph 会创建新 Repository，
     * 这里重新绑定，保证状态通知/桌面组件与恢复后的 App 账本同源，而不是停留在旧状态。
     */
    private fun bind() {
        if (job?.isActive == true) return
        job = scope.launch {
            // 启动或恢复期间等待就绪，仓库更换时取消旧订阅。数据库受保护时不尝试绕过保护。
            AppGraph.state.collectLatest { startup ->
                when (startup) {
                    AppStartup.Loading -> return@collectLatest
                    is AppStartup.Blocked, is AppStartup.Error -> {
                        CaptureHealth.serviceProblem.value = "账本不可用，请打开应用检查"
                        app.stopService(Intent(app, StatusService::class.java))
                        app.getSystemService(android.app.NotificationManager::class.java)?.cancel(NotificationCenter.ID_STATUS)
                        return@collectLatest
                    }
                    is AppStartup.Ready -> {
                        val repo = startup.repository
                        launch { runCatching { repo.refresh() }.onFailure {
                            if (it !is kotlinx.coroutines.CancellationException)
                                CaptureHealth.serviceProblem.value = "账本刷新失败"
                        } }
                        repo.dashboard.collect { state ->
                            if (state.loadedAt == 0L) return@collect
                            NotificationCenter.updateStatus(app, state)
                            runCatching { TodayWidgetProvider.refresh(app) }
                                .onFailure { CaptureHealth.serviceProblem.value = "桌面组件刷新失败" }
                        }
                    }
                }
            }
        }
    }

}
