package com.monertia.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.monertia.app.AppGraph

/** 负责可选的前台运行与低频监听健康守护（60s）。账本订阅与锁屏刷新由 BudgetUpdates 负责。 */
class StatusService : Service() {
    private var promoted = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchdogJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        // ensureChannels also migrates the immutable 0.6.0 LOW channel (`monertia_status`) to v2 before the
        // foreground-service notification is posted, so the placeholder never lands on the old channel.
        NotificationCenter.ensureChannels(this)
        val repo = AppGraph.repoOrNull()
        val placeholder = NotificationCenter.buildLiveNotification(
            this, repo?.dashboard?.value ?: com.monertia.app.data.DashboardState()
        )
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NotificationCenter.ID_STATUS, placeholder, type)
            promoted = true
            CaptureHealth.foreground.value = true
            CaptureHealth.serviceProblem.value = null
        } catch (failure: Exception) {
            CaptureHealth.serviceProblem.value = "启动受限（${failure.javaClass.simpleName}）"
            stopSelf()
            return
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!promoted || !enabled(this)) {
            if (promoted) stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 系统在后台重建前台服务时，可能没有 Activity.onResume 触发连接检查。
        if (intent == null) CaptureListenerService.reconnectIfGranted(this, initialDelay = 3_000L)
        startWatchdog()
        return START_STICKY
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = serviceScope.launch {
            while (isActive) {
                CaptureHealth.ledgerReady.value = AppGraph.isReady()
                val shouldRun = ListenerStatus.isEnabled(this@StatusService) &&
                    CaptureListenerService.autoCaptureEnabled(this@StatusService)
                if (!shouldRun) {
                    CaptureListenerService.stopRecovery()
                    ListenerRecoveryJobService.cancel(this@StatusService)
                } else {
                    CaptureListenerService.verifyAndRecover(this@StatusService)
                    if (AppGraph.isReady()) {
                        CaptureListenerService.flushPendingQueue(this@StatusService)
                    }
                }
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        watchdogJob = null
        if (promoted && !enabled(this)) stopForeground(STOP_FOREGROUND_DETACH)
        CaptureHealth.foreground.value = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val WATCHDOG_INTERVAL_MS = 60_000L
        private fun prefs(context: Context) =
            context.getSharedPreferences("budget_service", Context.MODE_PRIVATE)

        fun enabled(context: Context) = prefs(context).getBoolean("foreground", true)

        fun setEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean("foreground", enabled).apply()
            CaptureHealth.serviceProblem.value = null
            if (enabled) start(context) else {
                context.stopService(Intent(context, StatusService::class.java))
                NotificationCenter.refreshAll(context)
            }
        }

        fun start(context: Context) {
            // 账本恢复受阻时只显示保护页面，不申请前台服务启动时限。
            if (!AppGraph.isReady() || !enabled(context) || CaptureHealth.foreground.value) return
            runCatching {
                ContextCompat.startForegroundService(
                    context, Intent(context, StatusService::class.java)
                )
            }.onFailure {
                if (!CaptureHealth.foreground.value)
                    CaptureHealth.serviceProblem.value = "系统未允许启动（${it.javaClass.simpleName}）"
            }
        }
    }
}
