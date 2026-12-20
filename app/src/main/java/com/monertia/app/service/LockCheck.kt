package com.monertia.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Drawable
import androidx.core.app.NotificationCompat
import com.monertia.app.R

/** Manual test on the real budget channel. Never use the ledger or change channel options. */
internal object LockCheck {
    const val ID = 5102
    const val TIMEOUT = 60_000L

    fun build(context: Context): Notification =
        NotificationCompat.Builder(context, NotificationCenter.CHANNEL_STATUS_V2)
            .setSmallIcon(R.drawable.ic_stat_fold)
            .setContentTitle("锁屏显示测试")
            .setContentText("看见这条通知后，请解锁回到设置。")
            .setContentIntent(NotificationCenter.openApp(context, ID))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSilent(true)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setTimeoutAfter(TIMEOUT)
            .build()

    fun start(context: Context): Boolean = runCatching {
        if (M6NotificationDiagnostics.read(context).channelBlocked) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.notify(ID, build(context))
        true
    }.getOrDefault(false)

    fun stop(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
    }

    data class Sources(val application: Drawable?, val small: Drawable?, val testActive: Boolean)

    fun sources(context: Context): Sources {
        val records = runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
        }.getOrDefault(emptyArray())
        val status = records.firstOrNull { it.id == NotificationCenter.ID_STATUS }
        return Sources(
            runCatching { context.applicationInfo.loadIcon(context.packageManager) }.getOrNull(),
            runCatching { status?.notification?.smallIcon?.loadDrawable(context) }.getOrNull(),
            records.any { it.id == ID }
        )
    }
}
