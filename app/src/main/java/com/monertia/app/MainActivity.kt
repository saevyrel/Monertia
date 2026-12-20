package com.monertia.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.monertia.app.data.update.AppUpdateManager
import com.monertia.app.service.StatusService
import com.monertia.app.service.NotificationCenter
import com.monertia.app.ui.m5.M5Root
import com.monertia.app.ui.m5.theme.M5Prefs
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onResume() {
        super.onResume()
        isForeground = true
        com.monertia.app.service.CaptureHealth.ledgerReady.value = AppGraph.isReady()
        val pm = getSystemService(android.os.PowerManager::class.java)
        com.monertia.app.service.CaptureHealth.batteryRestricted.value =
            pm != null && !pm.isIgnoringBatteryOptimizations(packageName)
        com.monertia.app.service.ListenerRecoveryJobService.sync(this)
        com.monertia.app.service.CaptureListenerService.reconnectIfGranted(this)
        com.monertia.app.service.CaptureListenerService.flushPendingQueue(this)
        if (!com.monertia.app.service.CaptureHealth.foreground.value) StatusService.start(this)
        runCatching { NotificationCenter.refreshAll(this) }
        lifecycleScope.launch { AppUpdateManager.checkIfDue(this@MainActivity) }
    }

    override fun onPause() {
        isForeground = false
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        handleIntent(intent)
        AppGraph.init(this)
        M5Prefs.init(this)
        AppUpdateManager.init(this)
        setContent {
            M5Root(
                onOpenListenerSettings = { openListenerSettings() },
                onOpenBatterySettings = { openBatterySettings() }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** M4 通知深链：回执带 EXTRA_OPEN_TX 时直达对应交易详情；消费后移除，避免旋转/重入重复打开。 */
    private fun handleIntent(intent: Intent?) {
        val id = intent?.getLongExtra(DeepLink.EXTRA_OPEN_TX, -1L) ?: -1L
        if (id > 0L) {
            DeepLink.openTx(id)
            intent?.removeExtra(DeepLink.EXTRA_OPEN_TX)
        }
        val page = intent?.getStringExtra(DeepLink.EXTRA_OPEN_PAGE)
        if (!page.isNullOrBlank()) {
            DeepLink.openPage(page)
            intent?.removeExtra(DeepLink.EXTRA_OPEN_PAGE)
        }
    }

    private fun openListenerSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    }

    private fun openBatterySettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    companion object {
        /** 自动记账回执仅在用户不在 App 内时发送；由 Activity 生命周期维护。 */
        fun isForegroundNow(): Boolean = isForeground
        @Volatile private var isForeground: Boolean = false
    }
}
