package com.monertia.app.service

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat

object ListenerStatus {
    fun isEnabled(context: Context): Boolean {
        val target = ComponentName(context, CaptureListenerService::class.java)
        // Android 8.1 起优先查询当前用户对这个组件的真实授权，旧设备才读设置字符串。
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            runCatching {
                context.getSystemService(android.app.NotificationManager::class.java)
                    ?.isNotificationListenerAccessGranted(target)
            }.getOrNull()?.let { return it }
        }
        val flat = Settings.Secure.getString(
            context.contentResolver, "enabled_notification_listeners"
        ) ?: return false
        return flat.split(':').any { ComponentName.unflattenFromString(it) == target }
    }
}

/**
 * 采集授权状态（通知监听与短信接收各自独立判定，绝不把“有解析规则”当作“已授权/已采集”）。
 *
 * - GRANTED：已获得对应权限/系统监听已开启；
 * - DENIED：用户明确拒绝过短信运行时权限（本机记录；再次申请或到系统设置可恢复）；
 * - NOT_REQUESTED：尚未申请（或系统尚未授予，且没有拒绝记录）；
 * - UNAVAILABLE：本机安装包未声明 RECEIVE_SMS（或系统无短信能力），无法提供直接短信接收。
 */
enum class CaptureAuthState { GRANTED, DENIED, NOT_REQUESTED, UNAVAILABLE }

object SmsPermissionStatus {
    private const val PREFS = "monertia_capture_perms"
    private const val KEY_SMS_DENIED = "sms_receive_denied"

    /** 安装包是否声明 RECEIVE_SMS：未声明时不能把“未授权”说成“待申请”。 */
    fun isDeclared(context: Context): Boolean = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.contains(Manifest.permission.RECEIVE_SMS) == true
    }.getOrDefault(false)

    fun isGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    fun isDenied(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SMS_DENIED, false)

    fun state(context: Context): CaptureAuthState = when {
        !isDeclared(context) -> CaptureAuthState.UNAVAILABLE
        isGranted(context) -> CaptureAuthState.GRANTED
        isDenied(context) -> CaptureAuthState.DENIED
        else -> CaptureAuthState.NOT_REQUESTED
    }

    /** 用户拒绝短信权限时记录；仅用于明确区分“未申请”与“已拒绝”，授权后清除。 */
    fun markDenied(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SMS_DENIED, true).apply()
    }

    fun markGranted(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SMS_DENIED, false).apply()
    }

    fun label(state: CaptureAuthState): String = when (state) {
        CaptureAuthState.GRANTED -> "已授权"
        CaptureAuthState.DENIED -> "已拒绝"
        CaptureAuthState.NOT_REQUESTED -> "未授权"
        CaptureAuthState.UNAVAILABLE -> "本机不可用"
    }

    fun detail(state: CaptureAuthState): String = when (state) {
        CaptureAuthState.GRANTED ->
            "已获得短信接收权限：系统收到短信时会在本机识别支付、还款与提醒类短信，拿不准的进入收件箱等你确认。"
        CaptureAuthState.DENIED ->
            "你之前拒绝了短信接收权限，目前不会读取短信。可点“重新申请”；若系统不再弹窗，请到系统设置为本应用开启短信权限。"
        CaptureAuthState.NOT_REQUESTED ->
            "尚未授权短信接收权限；未授权时不会读取任何短信。可点下方按钮申请。"
        CaptureAuthState.UNAVAILABLE ->
            "当前安装包未提供短信接收权限（或系统不提供短信功能），无法直接读取短信；仍可开启通知使用权识别支付/银行通知。"
    }
}

/**
 * 采集状态说明：把“规则就绪”与“真机实际已收到并采集”分开说明。
 * 只有实际收到通知/短信并完成采集后，最近采集时间才会非空；不把解析规则存在说成已采集成功。
 */
fun captureCollectionNote(ruleReady: Boolean, lastNotificationAt: Long?, lastSmsAt: Long?): String {
    val parts = mutableListOf<String>()
    parts.add(if (ruleReady) "识别规则已就绪（本机运行，不联网、不上传原文）" else "识别规则未就绪")
    parts.add(if (lastNotificationAt != null) "最近收到通知：已采集" else "尚未收到支付/银行通知")
    parts.add(if (lastSmsAt != null) "最近收到短信：已采集" else "尚未收到短信")
    parts.add("规则就绪不代表实际已收到；只有真正收到并识别后才会记录")
    return parts.joinToString("；")
}

/** 已入库通知记录是否来自短信采集（用于分别展示“最近收到通知/短信”，不把规则就绪当已采集）。 */
fun isSmsCapturePackage(packageName: String): Boolean {
    val pkg = packageName.trim()
    val lower = pkg.lowercase()
    return lower == "sms" || lower == "mms" || lower == "com.android.mms" ||
        (pkg.isNotEmpty() && pkg.all { it.isDigit() })
}
