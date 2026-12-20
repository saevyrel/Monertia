package com.monertia.app.ui.m5.screens

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.monertia.app.data.MonertiaRepository
import kotlinx.coroutines.launch
import com.monertia.app.ui.m5.m13Hero
import com.monertia.app.ui.m5.m13Paper
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.service.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.*

internal enum class SetupStep(val title: String, val detail: String) {
    INTRO("先选需要的功能", "预算提醒和自动记账都可选。跳过后仍能手动记账，随时可到设置补开。"),
    POST("随时查看预算", "允许发送通知后，可以在通知栏查看今日预算。跳过后收不到预算提醒和记账回执。"),
    LISTENER("识别支付通知", "系统会授予读取通知的权限。应用只在本机处理目标来源，可在设置里管理原文保留时间。跳过后可能漏记微信等支付。"),
    SMS("接收银行短信", "只在需要时开启。允许接收新短信后，在本机识别银行收支与还款提醒。跳过后无法通过短信记账，不影响通知识别。"),
    LOCK("锁屏显示什么", "预算状态保留通知栏常驻通知，财务变动另发普通通知。OriginOS 可能只隐藏常驻通知的锁屏卡片，这是系统限制；可在设置中隐藏全部通知和组件金额。"),
    REVIEW("核对一下设置", "点任一项可重新设置。手机系统未发出的支付通知无法自动记账。")
}

internal fun setupListenerLabel(granted: Boolean, connected: Boolean) = when {
    !granted -> "未授权"
    connected -> "已连接"
    else -> "已授权，待连接"
}

private fun Context.firstSetup() = getSharedPreferences("monertia_setup", Context.MODE_PRIVATE)

@Composable
internal fun FirstAccess(
    ui: M5Ui, repo: MonertiaRepository,
    budget: @Composable (onBack: () -> Unit) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { context.firstSetup() }
    var finished by rememberSaveable { mutableStateOf(prefs.getBoolean("reviewed", false)) }
    val pages = rememberSaveableStateHolder()
    val openListener = ui.onOpenListenerSettings
    val openBattery = ui.onOpenBatterySettings
    val c = LocalM5Colors.current
    var step by rememberSaveable {
        mutableStateOf(SetupStep.entries.getOrNull(prefs.getInt("step", 0)) ?: SetupStep.INTRO)
    }
    LaunchedEffect(step) { prefs.edit().putInt("step", step.ordinal).apply() }
    if (finished) {
        pages.SaveableStateProvider("budget") {
            budget {
                step = SetupStep.INTRO
                prefs.edit().putBoolean("reviewed", false).putInt("step", 0).apply()
                finished = false
            }
        }
        return
    }
    var fromSummary by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var deniedPost by rememberSaveable { mutableStateOf(prefs.getBoolean("postAsked", false)) }
    var notify by remember { mutableStateOf(M6NotificationDiagnostics.read(context)) }
    var grant by remember { mutableStateOf(ListenerStatus.isEnabled(context)) }
    var sms by remember { mutableStateOf(SmsPermissionStatus.state(context)) }
    var exempt by remember { mutableStateOf(false) }
    val connected by CaptureHealth.connected.collectAsState()
    fun refresh() {
        notify = M6NotificationDiagnostics.read(context)
        grant = ListenerStatus.isEnabled(context)
        sms = SmsPermissionStatus.state(context)
        exempt = context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    var resume by remember { mutableIntStateOf(0) }
    M5DataOnResume { resume++ }
    // Settings can return before the listener is bound or the grant is visible.
    LaunchedEffect(step, connected, resume) {
        refresh()
        kotlinx.coroutines.delay(800)
        refresh()
    }
    val postRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        deniedPost = !allowed
        prefs.edit().putBoolean("postAsked", !allowed).apply()
        if (allowed) runCatching { NotificationCenter.refreshAll(context) }
        refresh()
    }
    val smsRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) SmsPermissionStatus.markGranted(context) else SmsPermissionStatus.markDenied(context)
        refresh()
    }
    fun finish() {
        prefs.edit().putBoolean("reviewed", true).apply()
        finished = true
    }
    fun advance() {
        if (step == SetupStep.REVIEW) finish()
        else step = if (fromSummary) SetupStep.REVIEW else SetupStep.entries[step.ordinal + 1]
        fromSummary = false
    }
    fun back() {
        step = if (fromSummary) SetupStep.REVIEW else SetupStep.entries[(step.ordinal - 1).coerceAtLeast(0)]
        fromSummary = false
    }
    BackHandler(enabled = step != SetupStep.INTRO) { back() }
    val postOn = notify.notificationsEnabled && !notify.channelBlocked
    val available = when (step) {
        SetupStep.POST -> postOn
        SetupStep.LISTENER -> grant
        SetupStep.SMS -> sms == CaptureAuthState.GRANTED || sms == CaptureAuthState.UNAVAILABLE
        else -> true
    }
    val postState = when {
        !notify.notificationsEnabled -> if (deniedPost) "未允许" else "未开启"
        notify.channelBlocked -> "预算频道已关闭"
        else -> "已允许"
    }
    val rows = listOf(
        Triple(SetupStep.POST, "预算通知", postState),
        Triple(SetupStep.LISTENER, "通知读取", setupListenerLabel(grant, connected)),
        Triple(SetupStep.SMS, "银行短信", SmsPermissionStatus.label(sms)),
        Triple(SetupStep.LOCK, "锁屏隐私", M5Prefs.lockPrivacy.label)
    )
    if (step == SetupStep.INTRO) {
        M5DataChildPage("使用准备", { dispatcher?.onBackPressed() }, footer = {
            M13Footer {
                M13FormError(error)
                M13FooterAction("继续设预算", enabled = !busy) { finish() }
            }
        }) {
            Column(Modifier.fillMaxWidth().m13Arc(welcome = true).padding(horizontal = 20.dp, vertical = 23.dp)) {
                M5Mark(54.dp, c.heroInk)
                Spacer(Modifier.height(16.dp))
                Text("从第一笔开始", color = c.heroInk, fontSize = 23.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text("先手动记账，自动记账随时可开。", color = c.heroInk, fontSize = 13.sp, lineHeight = 20.sp)
            }
            Spacer(Modifier.height(13.dp))
            M13Group {
                M13Row("scan", "自动记账", tail = if (grant) setupListenerLabel(grant, connected) else "通知读取",
                    tone = M13Tone.Blue, first = true) { ui.go(M5Route.Capture) }
                M13Row("bell", "通知提醒", tail = if (postOn) "已开启" else "可选", tone = M13Tone.Blue) {
                    ui.go(M5Route.SystemSurfaces)
                }
                M13Row("file", "银行短信", tail = if (sms == CaptureAuthState.GRANTED) "已允许" else "可选",
                    tone = M13Tone.Blue) { ui.go(M5Route.Sms) }
            }
            Spacer(Modifier.height(6.dp))
            M13Section("隐私与后台") {
                M5Link("逐项设置", { if (!busy) step = SetupStep.POST })
            }
            M13Group {
                M13Row("shield", "锁屏展示范围", tone = M13Tone.Blue, first = true) {
                    showLockPrivacy(ui, context, repo.dashboard.value.hideAmounts)
                }
                M13Row("settings", "连接诊断", tone = M13Tone.Blue) { ui.go(M5Route.Diagnostics) }
            }
            Spacer(Modifier.height(12.dp))
            M5Button("先手动记账", {
                if (!busy) {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { m6SkipFirstRun(repo) }.onFailure { error = it.message ?: "未能创建账本，请重试" }
                        busy = false
                    }
                }
            }, Modifier.fillMaxWidth().heightIn(min = 48.dp), kind = M5ButtonKind.LINK, enabled = !busy, loading = busy)
        }
        return
    }
    Column(Modifier.fillMaxSize().background(c.bg).safeDrawingPadding().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            if (step != SetupStep.INTRO) {
                M5IconButton(icon = "arrow", onClick = { back() }, background = c.softSurface, contentDescription = "上一步")
                Spacer(Modifier.width(12.dp))
            }
            Text("${step.ordinal} / 5",
                color = c.sub, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (step != SetupStep.REVIEW)
                M5Button("直接设预算", { finish() }, kind = M5ButtonKind.LINK, modifier = Modifier.width(126.dp))
        }
        key(step) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(12.dp))
                val navy = c.heroInk
                Column(Modifier.fillMaxWidth().m13Hero().padding(24.dp)) {
                    M5Mark(42.dp, navy)
                    Spacer(Modifier.height(20.dp))
                    Text(step.title, color = navy, fontSize = 27.sp, lineHeight = 35.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(20.dp))
                Text(step.detail, color = c.sub, fontSize = 15.sp, lineHeight = 24.sp)
                Spacer(Modifier.height(18.dp))
                if (step == SetupStep.LOCK) {
                    M5LockPrivacy.entries.forEach { option ->
                        val selected = M5Prefs.lockPrivacy == option
                        M5Button(option.label, { M5Prefs.updateLockPrivacy(option) },
                            kind = if (selected) M5ButtonKind.PRIMARY else M5ButtonKind.SECONDARY,
                            icon = if (selected) "check" else null)
                        Spacer(Modifier.height(6.dp))
                    }
                    Text(when (M5Prefs.lockPrivacy) {
                        M5LockPrivacy.FULL -> "公开版本包含金额和今日明细。"
                        M5LockPrivacy.STATE_ONLY -> "公开版本只显示预算状态，不含金额。"
                        M5LockPrivacy.HIDDEN -> "公开版本仅提示账本已更新。"
                    }, color = c.sub, fontSize = 13.sp)
                    Spacer(Modifier.height(18.dp))
                    Text("后台运行", color = c.ink, fontWeight = FontWeight.Bold)
                    Text(if (exempt) "已豁免电池优化，厂商后台限制仍需实际验证。" else "系统省电可能延迟通知。可以稍后再设置。", color = c.sub, fontSize = 13.sp)
                    if (!exempt) M5Button("查看电池优化设置", openBattery, kind = M5ButtonKind.LINK)
                } else {
                    rows.filter { step == SetupStep.REVIEW || step == it.first }.forEach { (target, label, status) ->
                        val review = step == SetupStep.REVIEW
                        val rowShape = RoundedCornerShape(12.dp)
                        val click = if (!review) Modifier else Modifier.clip(rowShape).m5Pressable(shape = rowShape) {
                            fromSummary = true
                            step = target
                        }
                        Row(Modifier.fillMaxWidth().m13Paper(false).then(click)
                            .padding(horizontal = 16.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), color = c.ink, fontWeight = FontWeight.SemiBold)
                            Text(status, color = c.brand, fontSize = 13.sp)
                            if (review) M5Icon("chev", c.muted, 16.dp)
                        }
                        Spacer(Modifier.height(9.dp))
                    }
                    if (step == SetupStep.LISTENER && grant && !connected)
                        M5Button("重新检查连接", { CaptureListenerService.reconnectIfGranted(context); refresh() }, kind = M5ButtonKind.LINK)
                    if (step == SetupStep.REVIEW && (!grant || !postOn))
                        Text("未开启的功能可能无法提醒或自动记账，仍可手动记账。", color = c.warning, fontSize = 13.sp)
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        M5Button(when {
            step == SetupStep.REVIEW -> "设置预算"
            available -> if (fromSummary) "返回核对" else "继续"
            step == SetupStep.POST -> if (deniedPost || notify.notificationsEnabled) "打开通知设置" else "开启预算通知"
            step == SetupStep.LISTENER -> "前往通知使用权设置"
            sms == CaptureAuthState.DENIED -> "打开应用权限设置"
            else -> "允许接收短信"
        }, {
            when {
                available -> advance()
                step == SetupStep.POST && notify.notificationsEnabled -> M6NotificationDiagnostics.openChannelSettings(context)
                step == SetupStep.POST && Build.VERSION.SDK_INT >= 33 && !deniedPost -> postRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
                step == SetupStep.POST -> M6NotificationDiagnostics.openAppNotificationSettings(context)
                step == SetupStep.LISTENER -> openListener()
                sms == CaptureAuthState.DENIED -> runCatching {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }
                else -> smsRequest.launch(Manifest.permission.RECEIVE_SMS)
            }
        })
        if (!available) M5Button(
            "暂时跳过", { advance() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), kind = M5ButtonKind.LINK)
        Spacer(Modifier.height(16.dp))
    }
}
