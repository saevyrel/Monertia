package com.monertia.app.service

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/**
 * Read-only notification / lock-screen diagnostics for the in-app "通知与锁屏" guide (0.6.1).
 *
 * Nothing here changes system state or fabricates success: it only reads what Android reports for this app
 * (notification permission, the v2 Live channel importance, whether the Live notification is currently posted,
 * whether DND is active, whether the device has a secure lock screen) and opens the matching system settings
 * screen. OEM lock screens (OriginOS etc.) can still hide notifications regardless of these values.
 */
object M6NotificationDiagnostics {

    data class Status(
        /** POST_NOTIFICATIONS granted + app notifications enabled in system settings. */
        val notificationsEnabled: Boolean,
        /** Whether the 0.6.1 `monertia_status_v2` channel currently exists (created on app start/refresh). */
        val channelExists: Boolean,
        /** Raw `NotificationManager.IMPORTANCE_*` for the v2 channel, or null when absent. */
        val channelImportance: Int?,
        /** Human-readable channel state for the guide. */
        val channelLabel: String,
        /** True when the user blocked the channel (importance NONE) or the app's notifications are off. */
        val channelBlocked: Boolean,
        /** True when a notification with [NotificationCenter.ID_STATUS] is currently posted for this app. */
        val livePosted: Boolean,
        /** True when that Live notification is on the current v2 channel. */
        val liveOnCurrentChannel: Boolean,
        /** True when a stale Live notification is still on the legacy 0.6.0 channel (should be false after migration). */
        val liveOnLegacyChannel: Boolean,
        /** System DND / interruption filter is not "all" (or the platform could not be read and zen_mode is on). */
        val dndActive: Boolean,
        /** Raw interruption filter when readable (for diagnostics/tests); null when unavailable. */
        val interruptionFilter: Int?,
        /** Device has a secure lock screen (PIN/pattern/password). `publicVersion` only applies on secure locks. */
        val deviceSecure: Boolean,
        val lockscreenBlocked: Boolean = false
    ) {
        /** Channel is at least DEFAULT importance and not blocked: Android can show it on a lock screen. */
        val channelAtLeastDefault: Boolean
            get() = channelExists && !channelBlocked &&
                (channelImportance ?: NotificationManager.IMPORTANCE_NONE) >= NotificationManager.IMPORTANCE_DEFAULT

        /** Channel was lowered to silent/low or off: on AOSP the lock screen hides it; guide should warn. */
        val channelLowered: Boolean
            get() = channelExists && (channelImportance ?: NotificationManager.IMPORTANCE_NONE) < NotificationManager.IMPORTANCE_DEFAULT
    }

    /** Reads current notification/lock state. Call after [NotificationCenter.ensureChannels] where possible. */
    fun read(context: Context): Status {
        val nm = context.getSystemService(NotificationManager::class.java)
        val notificationsEnabled = runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(false)
        val channel = runCatching { nm?.getNotificationChannel(NotificationCenter.CHANNEL_STATUS_V2) }.getOrNull()
        val active = runCatching { nm?.activeNotifications?.toList() }.getOrNull().orEmpty()
        val live = active.filter { it.id == NotificationCenter.ID_STATUS }
        val liveOnCurrent = live.any { it.notification.channelId == NotificationCenter.CHANNEL_STATUS_V2 }
        val liveOnLegacy = live.any { it.notification.channelId == NotificationCenter.LEGACY_CHANNEL_STATUS }

        val filter = runCatching { nm?.currentInterruptionFilter }.getOrNull()
        val zenMode = runCatching { Settings.Global.getInt(context.contentResolver, "zen_mode", 0) }.getOrNull()
        val dndActive = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> false
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
            else -> (zenMode ?: 0) != 0
        }
        val deviceSecure = runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure ?: false
        }.getOrDefault(false)
        val importance = channel?.importance
        return Status(
            lockscreenBlocked = channel?.lockscreenVisibility == android.app.Notification.VISIBILITY_SECRET,
            notificationsEnabled = notificationsEnabled,
            channelExists = channel != null,
            channelImportance = importance,
            channelLabel = channelImportanceLabel(importance),
            channelBlocked = !notificationsEnabled || importance == NotificationManager.IMPORTANCE_NONE || (channel == null),
            livePosted = live.isNotEmpty(),
            liveOnCurrentChannel = liveOnCurrent,
            liveOnLegacyChannel = liveOnLegacy,
            dndActive = dndActive,
            interruptionFilter = filter,
            deviceSecure = deviceSecure
        )
    }

    /** User-facing channel importance label. Null → channel not created yet. */
    fun channelImportanceLabel(importance: Int?): String = when (importance) {
        null -> "未创建"
        NotificationManager.IMPORTANCE_NONE -> "已关闭（不会显示）"
        NotificationManager.IMPORTANCE_MIN -> "最低（锁屏通常不显示）"
        NotificationManager.IMPORTANCE_LOW -> "低（锁屏可能不显示）"
        NotificationManager.IMPORTANCE_DEFAULT -> "默认 · 锁屏需实测"
        NotificationManager.IMPORTANCE_HIGH -> "高（可能响铃或弹出）"
        else -> "未知"
    }

    // ---------------------------------------------------------------- system settings entry points

    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    /** App notification settings (Android 8+). Falls back to the app details page. */
    fun openAppNotificationSettings(context: Context): Boolean {
        val packageUri = android.net.Uri.parse("package:${context.packageName}")
        return launch(
            context,
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        ) || launch(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
    }

    /** The v2 Live channel settings (importance / lock-screen switch). Falls back to app notification settings. */
    fun openChannelSettings(context: Context): Boolean {
        runCatching { NotificationCenter.ensureChannels(context) }
        val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, NotificationCenter.CHANNEL_STATUS_V2)
        return launch(context, channelIntent) || openAppNotificationSettings(context)
    }

    /**
     * DND / interruption settings. Tries the most specific public entry points first, then the notification
     * policy access page, then general settings. Returns false only when no candidate could be opened.
     */
    fun openDndSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS),
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        return candidates.any { launch(context, it) }
    }

    /** Lock-screen / security settings (PIN, swipe, lock-screen notification options live near here). */
    fun openLockScreenSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        return candidates.any { launch(context, it) }
    }
}
