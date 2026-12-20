package com.monertia.app.ui.m5.screens

import kotlinx.coroutines.launch
import com.monertia.app.service.ReconnectReview
import com.monertia.app.service.StatusService
import com.monertia.app.ui.m5.*
import com.monertia.app.data.*
import com.monertia.app.data.backup.*

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import com.monertia.app.service.CaptureHealth
import com.monertia.app.service.PlatformCapture
import com.monertia.core.notification.NotificationPlatform
import com.monertia.core.notification.NotificationRecordStatus
import com.monertia.core.notification.PlatformGroup
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.service.CaptureAuthState
import com.monertia.app.service.ListenerStatus
import com.monertia.app.service.SmsPermissionStatus
import com.monertia.app.service.captureCollectionNote
import com.monertia.app.service.isSmsCapturePackage
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5KV
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.M5SettingRow
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.CoroutineScope

/**
 * Re-read external system state (notification-listener access, notification permission, back stack)
 * whenever the activity resumes — e.g. returning from Android's notification-access settings.
 */
@Composable
internal fun M5DataOnResume(onResume: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latest by rememberUpdatedState(onResume)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) latest()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

internal fun m5NotificationsEnabled(context: Context): Boolean =
    context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() ?: true

@Composable
fun M5CaptureScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    sms: Boolean = false
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val connected by CaptureHealth.connected.collectAsState()
    val recovering by CaptureHealth.recovering.collectAsState()
    val ledgerReady by CaptureHealth.ledgerReady.collectAsState()
    val lastFailureReason by CaptureHealth.lastFailureReason.collectAsState()
    val queuePendingCount by CaptureHealth.queuePendingCount.collectAsState()
    val queueOverflowCount by CaptureHealth.queueOverflowCount.collectAsState()
    val queueCorruptCount by CaptureHealth.queueCorruptCount.collectAsState()
    val lastProbeAt by CaptureHealth.lastProbeAt.collectAsState()
    val lastProbeOk by CaptureHealth.lastProbeOk.collectAsState()
    var listenerEnabled by remember { mutableStateOf(ListenerStatus.isEnabled(context)) }
    var notificationEnabled by remember { mutableStateOf(m5NotificationsEnabled(context)) }
    var smsState by remember { mutableStateOf(SmsPermissionStatus.state(context)) }
    val overallState = com.monertia.app.service.evaluateListenerState(
        granted = listenerEnabled,
        connected = connected,
        recovering = recovering,
        ledgerReady = ledgerReady
    )

    fun refreshStatus() {
        listenerEnabled = ListenerStatus.isEnabled(context)
        notificationEnabled = m5NotificationsEnabled(context)
        smsState = SmsPermissionStatus.state(context)
    }

    // 短信接收权限运行时申请入口（Manifest 已声明 RECEIVE_SMS；本机未声明时按钮不出现，状态明确为不可用）。
    val smsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) SmsPermissionStatus.markGranted(context) else SmsPermissionStatus.markDenied(context)
        smsState = SmsPermissionStatus.state(context)
        ui.toast(if (granted) "已授权短信接收" else "未授权短信接收，可稍后重新申请")
    }
    fun openAppDetails() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    androidx.compose.runtime.LaunchedEffect(connected) { refreshStatus() }
    M5DataOnResume { refreshStatus() }

    val lastSmsAt = remember(state.notifications) {
        state.notifications.filter { isSmsCapturePackage(it.packageName) }.maxOfOrNull { it.receivedAt }
    }
    val lastNotifyAt = remember(state.notifications) {
        state.notifications.filter { !isSmsCapturePackage(it.packageName) }.maxOfOrNull { it.receivedAt }
    }

    var busyToggle by remember { mutableStateOf<String?>(null) }
    var reconnectPreview by remember { mutableStateOf(ReconnectReview.enabled(context)) }
    var toggleError by remember { mutableStateOf<String?>(null) }
    var useForeground by remember { mutableStateOf(StatusService.enabled(context)) }
    if (sms) {
        M5DataChildPage("短信接收权限", ui.back, footer = { M13Footer { M13FooterAction("返回", onClick = ui.back) } }) {
            Spacer(Modifier.height(8.dp))
            M13Metric("短信接收权限", SmsPermissionStatus.label(smsState), "")
            M13Fields {
                when (smsState) {
                    CaptureAuthState.GRANTED -> M13Fact("管理短信接收权限", first = true, onClick = ::openAppDetails)
                    CaptureAuthState.DENIED -> {
                        M13Fact("重新申请短信接收权限", first = true) { smsLauncher.launch(Manifest.permission.RECEIVE_SMS) }
                        M13Fact("去系统设置开启短信权限", onClick = ::openAppDetails)
                    }
                    CaptureAuthState.NOT_REQUESTED -> M13Fact("申请短信接收权限", first = true) {
                        smsLauncher.launch(Manifest.permission.RECEIVE_SMS)
                    }
                    CaptureAuthState.UNAVAILABLE -> Unit
                }
                M13Hint(SmsPermissionStatus.detail(smsState))
            }
            Spacer(Modifier.height(12.dp))
            M13Panel {
                M13Fact("最近收到短信", lastSmsAt?.let { M5Format.dateTimeShort(it) } ?: "暂无", first = true)
                M13Hint("通知使用权与短信接收权限分别管理。", Modifier.padding(bottom = 8.dp))
            }
        }
        return
    }
    val enabledCount = NotificationPlatform.entries.count { PlatformCapture.enabled(context, it) }
    var detail by rememberSaveable { mutableStateOf(false) }
    M5DataChildPage("自动记账", ui.back) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            @Composable fun task(icon: String, title: String, desc: String, tone: M13Tone, route: M5Route) {
                val tint = if (tone == M13Tone.Mint) c.glow else c.softSurface
                Column(Modifier.weight(1f).m13Paper(false).background(Brush.linearGradient(listOf(
                    lerp(c.surface, tint, if (tone == M13Tone.Mint) .24f else .68f), c.surface)))
                    .m5Pressable(shape = M13Style.paper) { ui.go(route) }.padding(15.dp)) {
                    M13Spot(icon, tone, 36.dp)
                    Text(title, Modifier.padding(top = 12.dp), color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        M13Hint(desc, Modifier.weight(1f))
                        M5Icon("chev", c.sub, 15.dp)
                    }
                }
            }
            task("clock", "采集记录", "查通知去向", M13Tone.Mint, M5Route.Traces)
            task("scan", "连接诊断", "收不到通知", M13Tone.Blue, M5Route.Diagnostics)
        }
        Spacer(Modifier.height(10.dp))
        M13Section("记账来源")
        M13Group {
            M13Row("layers", "通知来源", tail = "$enabledCount / ${NotificationPlatform.entries.size} 已开启",
                tone = M13Tone.Blue, first = true) { ui.go(M5Route.Sources) }
            M13Row("bell", "通知使用权", tail = overallState.label, tone = M13Tone.Blue, onClick = ui.onOpenListenerSettings)
            M13Row("file", "短信接收权限", tail = SmsPermissionStatus.label(smsState),
                tone = M13Tone.Blue) { ui.go(M5Route.Sms) }
        }
        if (listenerEnabled && !notificationEnabled)
            M13Hint("系统通知已关闭，回执和状态通知不可见。", Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(10.dp))
        M13Section("识别与记账")
        M13Group {
            M5SwitchRow("重连后检查漏记", "", reconnectPreview, { enabled ->
                ReconnectReview.setEnabled(context, enabled)
                reconnectPreview = enabled
            })
            M5Divider()
            M5SwitchRow("沿用商户扣款账户", "", state.useMerchantPreference, { enabled ->
                if (busyToggle == null) {
                    busyToggle = "merchant"
                    toggleError = null
                    scope.launch {
                        runCatching { repo.setMerchantPreference(enabled) }
                            .onFailure { toggleError = "保存扣款账户偏好失败" }
                        busyToggle = null
                    }
                }
            })
            M13Fact("本机识别规则", "已就绪") { detail = !detail }
            if (detail) {
                M13Hint("重连后只提示可能漏记的笔数，不自动补账。付款方式不明时，可沿用同一来源、同一商户近 90 天内最后两次一致的人工选择。",
                    Modifier.padding(bottom = 12.dp))
            }
            toggleError?.let { M13FormError(it) }
        }
        Spacer(Modifier.height(10.dp))
        M13Section("后台运行")
        M13Group {
            M5SwitchRow("使用前台服务", "", useForeground, {
                useForeground = it
                StatusService.setEnabled(context, it)
            })
            M13Row("settings", "电池优化", tail = "系统设置", tone = M13Tone.Blue, onClick = ui.onOpenBatterySettings)
        }
        M13Hint("关闭前台服务后改用普通持续通知，系统可能延迟刷新。", Modifier.padding(top = 8.dp))
        if (state.pending.isNotEmpty()) {
            M13Group(Modifier.padding(top = 14.dp)) {
                M13Row("inbox", "收件箱", tail = "${state.pending.size} 笔待核对", first = true) { ui.go(M5Route.Inbox) }
            }
        }
        var info by rememberSaveable { mutableStateOf(false) }
        M13Disclosure("识别状态", info, { info = !info }, Modifier.padding(top = 12.dp)) {
            M5KV("连接状态", overallState.label)
            M5KV("账本状态", if (ledgerReady) "可用" else "不可用（待恢复）")
            if (queuePendingCount > 0) M5KV("待补处理队列", "$queuePendingCount 条")
            if (queueOverflowCount > 0) M5KV("队列溢出告警", "累计 $queueOverflowCount 条（请及时检查）")
            if (queueCorruptCount > 0) M5KV("队列异常隔离", "已保留 $queueCorruptCount 份原文件")
            if (lastProbeAt > 0L) M5KV("最近通道探活", "${M5Format.dateTimeShort(lastProbeAt)} · ${if (lastProbeOk == true) "正常" else "异常"}")
            lastFailureReason?.let { M5KV("最近恢复失败", it) }
            M5KV("系统通知", if (notificationEnabled) "允许" else "已关闭")
            M5KV("最近收到通知", lastNotifyAt?.let { M5Format.dateTimeShort(it) } ?: "暂无")
            M5KV("最近收到短信", lastSmsAt?.let { M5Format.dateTimeShort(it) } ?: "暂无")
            M5KV("回执", if (state.receiptEnabled) "开启" else "关闭")
            M5KV("最近识别", state.lastNotificationAt?.let { M5Format.dateTimeShort(it) } ?: "暂无")
            if (state.lastCaptureMessage.isNotBlank()) M5KV("最近采集", state.lastCaptureMessage)
            M13Hint(captureCollectionNote(true, lastNotifyAt, lastSmsAt))
        }
    }
}

@Composable
internal fun NotificationSources(repo: MonertiaRepository, ui: M5Ui) {
    val history by remember(repo) { repo.platformHistory() }.collectAsState(initial = emptyMap())
    val context = LocalContext.current
    val colors = LocalM5Colors.current
    val latest by PlatformCapture.latest.collectAsState()
    var enabled by remember {
        mutableStateOf(NotificationPlatform.entries.filter { PlatformCapture.enabled(context, it) }.toSet())
    }
    val groups = remember { NotificationPlatform.entries.groupBy { it.group } }
    val titles = mapOf(PlatformGroup.PAYMENT to "支付与购物", PlatformGroup.BANK to "银行应用", PlatformGroup.CARRIER to "运营商")
    M5DataChildPage("通知来源", ui.back, footer = { M13Footer { M13FooterAction("返回", onClick = ui.back) } }) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            M13Hint("已开启", Modifier.weight(1f))
            Text("${enabled.size} / ${NotificationPlatform.entries.size}", color = colors.ink,
                fontSize = 23.sp, fontWeight = FontWeight.Bold)
        }
        M13Hint(PlatformGroup.entries.joinToString("　") { "${titles[it]} ${groups[it].orEmpty().size}" })
        M13Hint("关闭后不读取新通知，历史记录保留。")
        for (group in PlatformGroup.entries) {
            val sources = groups[group].orEmpty()
            var expanded by rememberSaveable { mutableStateOf(group == PlatformGroup.PAYMENT) }
            M13Group(Modifier.padding(top = 12.dp)) {
                val groupShape = RoundedCornerShape(12.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(groupShape).m5Pressable(shape = groupShape) { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(titles.getValue(group), Modifier.weight(1f), color = colors.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    M13Hint("${sources.count { it in enabled }} / ${sources.size}")
                    Spacer(Modifier.width(8.dp))
                    M5Icon(if (expanded) "down" else "chev", colors.sub, 16.dp, if (expanded) "收起" else "展开")
                }
                if (expanded) for (source in sources) {
                    val saved = history[source]
                    val live = latest[source]
                    val subtitle = when {
                        live != null && live.time > (saved?.first ?: 0L) -> "${M5Format.dateTimeShort(live.time)} · ${live.label}"
                        saved != null -> "${M5Format.dateTimeShort(saved.first)} · ${saved.second.displayLabel()}"
                        source !in enabled -> "已关闭，未读取新通知"
                        else -> "暂无采集记录"
                    }
                    val detail = if (source !in enabled && (saved != null || live != null)) "已关闭 · 上次 $subtitle" else subtitle
                    M5Divider()
                    M5SwitchRow(source.label, detail, source in enabled, { value ->
                        PlatformCapture.setEnabled(context, source, value)
                        enabled = if (value) enabled + source else enabled - source
                    }, Modifier.heightIn(min = 67.dp))
                }
            }
        }
        M13Hint("时间为最近一次处理通知的时间。临时状态仅在本次运行期间显示。", Modifier.padding(top = 12.dp))
    }
}

private fun NotificationRecordStatus.displayLabel(): String = when (this) {
    NotificationRecordStatus.UNPROCESSED -> "未处理"
    NotificationRecordStatus.LINKED -> "已关联流水"
    NotificationRecordStatus.EVIDENCE_ONLY -> "已作为凭证"
    NotificationRecordStatus.PENDING -> "待确认"
    NotificationRecordStatus.IGNORED -> "已忽略"
    NotificationRecordStatus.AMBIGUOUS -> "需核对归属"
    NotificationRecordStatus.DUPLICATE -> "重复投递"
}
