package com.monertia.app.ui.m5.screens

import androidx.compose.runtime.saveable.rememberSaveable
import com.monertia.app.ui.m5.*
import com.monertia.app.data.*
import com.monertia.app.data.backup.*

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import com.monertia.core.notification.PlatformGroup
import com.monertia.app.service.isSmsCapturePackage
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.monertia.app.service.ListenerCheck
import com.monertia.app.service.PlatformCapture
import com.monertia.app.service.previousExit
import com.monertia.core.notification.NotificationPlatform
import com.monertia.app.service.StatusService
import com.monertia.app.service.M6NotificationDiagnostics
import com.monertia.app.service.CaptureHealth
import com.monertia.app.service.CaptureTrace
import com.monertia.app.service.CaptureListenerService
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.BuildConfig
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.RawNotificationStats
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.service.ListenerStatus
import com.monertia.app.service.NotificationCenter
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Card
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5KV
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.TxStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun M5DiagnosticsScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui, traces: Boolean = false
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    var listenerEnabled by remember { mutableStateOf(ListenerStatus.isEnabled(context)) }
    val connected by CaptureHealth.connected.collectAsState()
    val retryStatus by CaptureListenerService.retryStatus.collectAsState()
    val retryResult by CaptureListenerService.retryResult.collectAsState()
    val retryAttempts by CaptureListenerService.retryAttemptCount.collectAsState()
    val callbacks by ListenerCheck.evidence.state.collectAsState()
    var wechatEnabled by remember { mutableStateOf(PlatformCapture.enabled(context, NotificationPlatform.WECHAT)) }
    var exit by remember(context) { mutableStateOf<com.monertia.app.service.PreviousExit?>(null) }
    LaunchedEffect(context) {
        exit = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { previousExit(context) }
    }
    var inspection by remember(connected) { mutableStateOf("") }
    var useForeground by remember { mutableStateOf(StatusService.enabled(context)) }
    var system by remember { mutableStateOf(M6NotificationDiagnostics.read(context)) }
    fun batteryExempt() = context.getSystemService(android.os.PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(context.packageName) == true
    var exempt by remember { mutableStateOf(batteryExempt()) }
    val testResult by ListenerCheck.result.collectAsState()
    val testing by ListenerCheck.busy.collectAsState()
    val boundAt by ListenerCheck.bound.collectAsState()
    val connectedAt by ListenerCheck.connected.collectAsState()
    val disconnectedAt by ListenerCheck.disconnected.collectAsState()
    val requestedAt by ListenerCheck.requested.collectAsState()
    val externalAt by ListenerCheck.external.collectAsState()
    fun stamp(time: Long) = if (time > 0) java.text.SimpleDateFormat("MM-dd HH:mm:ss",
        java.util.Locale.CHINA).format(java.util.Date(time)) else "暂无"
    val foreground by CaptureHealth.foreground.collectAsState()
    val recovering by CaptureHealth.recovering.collectAsState()
    val ledgerReady by CaptureHealth.ledgerReady.collectAsState()
    val lastFailureReason by CaptureHealth.lastFailureReason.collectAsState()
    val queuePendingCount by CaptureHealth.queuePendingCount.collectAsState()
    val queueOverflowCount by CaptureHealth.queueOverflowCount.collectAsState()
    val queueCorruptCount by CaptureHealth.queueCorruptCount.collectAsState()
    val lastProbeAt by CaptureHealth.lastProbeAt.collectAsState()
    val lastProbeOk by CaptureHealth.lastProbeOk.collectAsState()
    val serviceProblem by CaptureHealth.serviceProblem.collectAsState()
    val captureProblem by CaptureHealth.captureProblem.collectAsState()
    val rebindFailed by CaptureHealth.reconnectProblem.collectAsState()
    val overallState = com.monertia.app.service.evaluateListenerState(
        granted = listenerEnabled,
        connected = connected,
        recovering = recovering,
        ledgerReady = ledgerReady
    )
    val connection = overallState.label
    var notificationEnabled by remember { mutableStateOf(m5NotificationsEnabled(context)) }
    var rawStats by remember { mutableStateOf<RawNotificationStats?>(null) }
    var rawError by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var captureItems by remember { mutableStateOf<List<CaptureDiagnosticItem>>(emptyList()) }
    var recordsLimit by rememberSaveable { mutableIntStateOf(20) }
    var loadedAt by remember { mutableStateOf<Long?>(null) }
    var captureError by remember { mutableStateOf<String?>(null) }

    fun refreshSystemStatus() {
        wechatEnabled = PlatformCapture.enabled(context, NotificationPlatform.WECHAT)
        system = M6NotificationDiagnostics.read(context)
        exempt = batteryExempt()
        listenerEnabled = ListenerStatus.isEnabled(context)
        notificationEnabled = m5NotificationsEnabled(context)
    }

    fun loadRaw() {
        scope.launch {
            runCatching { repo.rawNotificationStats() }
                .onSuccess { rawStats = it; rawError = null }
                .onFailure { rawError = it.message ?: "读取原文统计失败" }
        }
    }

    fun loadCapture() {
        scope.launch {
            runCatching { repo.captureDiagnostics(if (traces) recordsLimit else 12) }
                .onSuccess { captureItems = it; captureError = null; loadedAt = System.currentTimeMillis() }
                .onFailure { captureError = it.message ?: "读取采集诊断失败" }
        }
    }

    fun captureDigest(): String = buildString {
        appendLine("Monertia ${BuildConfig.VERSION_NAME} 采集诊断（脱敏，最近 ${captureItems.size} 条）")
        appendLine("时间：${M5Format.dateTimeFull(System.currentTimeMillis())}")
        appendLine("监听状态 $connection，账本可用 $ledgerReady，前台服务 ${if (foreground) "运行中" else "未运行"}，待补队列 $queuePendingCount，溢出 $queueOverflowCount，隔离损坏 $queueCorruptCount")
        if (lastProbeAt > 0L) appendLine("最近探活 ${stamp(lastProbeAt)} · ${if (lastProbeOk == true) "正常" else "异常"}")
        lastFailureReason?.let { appendLine("最近恢复失败原因：$it") }
        appendLine("本次进程：请求 ${stamp(requestedAt)}，绑定 ${stamp(boundAt)}，连接 ${stamp(connectedAt)}，断开 ${stamp(disconnectedAt)}，外部回调 ${stamp(externalAt)}")
        appendLine("本次连接外部回调 ${callbacks.external} 次，微信来源开启 $wechatEnabled，微信非摘要 ${callbacks.wechat} 次，分组摘要 ${callbacks.summaries} 次")
        if (callbacks.at > 0) appendLine("最近微信 ${stamp(callbacks.at)} · ${callbacks.fields} · ${callbacks.outcome}")
        if (retryResult.isNotBlank() || retryStatus.isNotBlank()) appendLine("重连 $retryResult $retryStatus")
        exit?.let { appendLine("系统记录的上次退出 ${stamp(it.time)} · ${it.reason}") }
        appendLine("前台模式 $useForeground，预算渠道 ${system.channelLabel}，已发布 ${system.livePosted}，电池优化豁免 $exempt")
        if (testResult.isNotBlank()) appendLine("上次自检：$testResult")
        serviceProblem?.let { appendLine(it) }
        captureProblem?.let { appendLine(it) }
        appendLine("通知读取：${if (listenerEnabled) "已开启" else "未开启"}；系统通知：${if (notificationEnabled) "允许" else "关闭"}；待确认 ${state.pending.size} 笔")
        captureItems.forEach { it ->
            appendLine("--- #${it.notificationId} ${M5Format.dateTimeFull(it.receivedAt)} ${it.packageName}")
            appendLine(it.shareSummary())
        }
        if (captureItems.isEmpty()) appendLine("（暂无采集记录）")
    }

    fun copyDigest(share: Boolean) {
        error = null
        val text = captureDigest()
        if (share) {
            runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Monertia 采集诊断（脱敏）")
                    putExtra(Intent.EXTRA_TEXT, text)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(send, "分享采集诊断").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { error = "无法打开分享：${it.message ?: "请使用复制"}"; return }
        } else {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Monertia 采集诊断（脱敏）", text))
            }.onSuccess {
                notice = "已复制脱敏采集诊断（${captureItems.size} 条）；不含完整金额、商户或通知原文"
                // 采集诊断区通常在页面下方；顶部横幅此时在视口外，用 toast 给出即时反馈。
                ui.toast("已复制脱敏诊断摘要（${captureItems.size} 条）")
            }
                .onFailure { error = "复制失败：${it.message ?: "请重试"}"; return }
        }
    }

    LaunchedEffect(tick) {
        refreshSystemStatus()
        runCatching { repo.rawNotificationStats() }
            .onSuccess { rawStats = it; rawError = null }
            .onFailure { rawError = it.message ?: "读取原文统计失败" }

        loadCapture()
    }
    M5DataOnResume {
        refreshSystemStatus()
        loadRaw()
        loadCapture()
    }

    LaunchedEffect(connected) { refreshSystemStatus() }
    val budget = state.budget
    val health = when {
        listenerEnabled && !connected -> "预算通知可以独立显示。监听未连接，暂时收不到新的支付通知。"
        captureItems.any { it.needsReview } -> "采集记录与账本存在差异，请查看采集记录"
        captureProblem != null -> "本次运行曾出现问题 · ${captureProblem.orEmpty()}"
        !listenerEnabled -> "未开启通知使用权：不会自动读取支付通知"
        !notificationEnabled -> "监听已开启，但系统通知被关闭：回执与状态通知无法显示"
        state.pending.isNotEmpty() -> "监听已开启；有 ${state.pending.size} 条待确认（开启权限不等于全部已采集/已入账）"
        state.lastNotificationAt == null -> "监听已开启；尚未收到可识别的支付通知"
        else -> "监听已开启；最近识别 ${M5Format.dateTimeShort(state.lastNotificationAt!!)}；仍可能因通知样式/后台限制漏记"
    }
    val runStatus = when {
        budget == null -> "未设置周期"
        budget.status == BudgetStatus.NOT_STARTED -> "尚未开始"
        budget.status == BudgetStatus.PENDING_CREDIT_INFO -> "待补全信用资料"
        budget.status == BudgetStatus.CYCLE_ENDED -> "本周期已结束"
        budget.status == BudgetStatus.ESTIMATED -> "按现有欠款估算"
        else -> "正常运行"
    }
    val cashCount = state.accountViews.count { it.kind == AccountKind.CASH && !it.archived }
    val creditCount = state.accountViews.count { it.kind == AccountKind.CREDIT && !it.archived }
    val archivedCount = state.accountViews.count { it.archived }

    val session by CaptureTrace.current.collectAsState()
    M5DataChildPage(if (traces) "采集记录" else "连接诊断", ui.back, footer = {
        if (!traces) M13Footer {
            M13FooterAction(if (session == null) "开始采集测试" else "结束并清除") {
                if (session == null) CaptureListenerService.reconnectIfGranted(context)
                CaptureTrace.toggle()
            }
        }
    }) {
        Spacer(Modifier.height(6.dp))
        if (error != null) {
            M5Banner(error!!, kind = M5BannerKind.ERROR)
            Spacer(Modifier.height(4.dp))
        }
        if (notice != null) {
            M5Banner(notice!!, kind = M5BannerKind.INFO)
            Spacer(Modifier.height(4.dp))
        }
        if (rawError != null) {
            M5Banner("原文统计读取失败：${rawError!!}", kind = M5BannerKind.WARN)
            Spacer(Modifier.height(4.dp))
        }


        if (traces) {
            TraceList(captureItems, captureError, rawStats, recordsLimit, ui, loadedAt,
                refresh = { refreshSystemStatus(); loadRaw(); loadCapture() },
                more = { recordsLimit += 20; loadCapture() })
            return@M5DataChildPage
        }
        val ok = overallState == com.monertia.app.service.ListenerOverallState.HEALTHY
        M13Panel(glow = true) {
            Row(Modifier.fillMaxWidth().padding(top = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                val dot = if (ok) c.positive else c.warning
                Box(Modifier.size(18.dp).clip(CircleShape).background(dot.copy(alpha = .13f)),
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
                }
                Spacer(Modifier.width(7.dp))
                Text(overallState.label, Modifier.weight(1f), color = c.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                M13Hint(M5Format.time(System.currentTimeMillis()))
            }
            M13Hint(when (overallState) {
                com.monertia.app.service.ListenerOverallState.UNAUTHORIZED -> "开启通知使用权后，可检查接收情况。"
                com.monertia.app.service.ListenerOverallState.DISCONNECTED -> "已授权，等待系统连接监听服务。"
                com.monertia.app.service.ListenerOverallState.RECOVERING -> retryStatus.ifBlank { "正在按退避策略请求重新连接。" }
                com.monertia.app.service.ListenerOverallState.CONNECTED_LEDGER_UNAVAILABLE -> "监听已连接，但账本暂不可用；新通知会暂存在本机队列，恢复后自动补处理。"
                com.monertia.app.service.ListenerOverallState.HEALTHY -> "可以发送测试通知检查接收。"
            }, Modifier.padding(vertical = 12.dp))
            M13Fact("通知使用权", if (listenerEnabled) "已授权" else "未授权", first = true)
            M13Fact("监听服务", if (connected) "已连接" else if (recovering) "正在恢复" else "未连接")
            M13Fact("账本状态", if (ledgerReady) "可用" else "不可用")
            if (queuePendingCount > 0) M13Fact("待补处理通知", "$queuePendingCount 条")
            if (queueOverflowCount > 0) M13Fact("队列溢出告警", "累计 $queueOverflowCount 条")
            if (queueCorruptCount > 0) M13Fact("队列损坏隔离", "已保留 $queueCorruptCount 份")
            if (lastProbeAt > 0L) M13Fact("通道探活", "${stamp(lastProbeAt)} · ${if (lastProbeOk == true) "正常" else "异常"}")
            lastFailureReason?.let { M13Fact("最近失败原因", it) }
            M13Fact("微信来源", if (wechatEnabled) "已开启" else "已关闭")
        }
        if (session != null) M13Panel {
            M13Section("采集测试")
            M13Hint("触发一次通知后查看步骤。10 分钟后自动清除，不记录正文和金额。")
            session?.let { trace ->
                if (trace.rows.isEmpty()) M13Hint("尚未收到目标来源的回调", Modifier.padding(vertical = 10.dp))
                trace.rows.forEach { row -> M5KV(row.time + " " + row.source, row.stage) }
                M13Hint("已过滤 ${trace.excluded} 次 · 最近 12 条")
            }
        }
        M13Group {
            if (!listenerEnabled) M13Fact("打开通知使用权", first = true, onClick = ui.onOpenListenerSettings)
            if (ok) M13Fact("检查微信通知", sub = inspection.ifBlank { "检查通知栏可读性" }, first = true) {
                scope.launch {
                    inspection = "正在检查…"
                    inspection = CaptureListenerService.inspectWechat()
                }
            }
            if (listenerEnabled) M13Fact("重新连接监听", sub = retryStatus.ifBlank { "连接正常但收不到时使用" }) {
                if (!connected) {
                    refreshSystemStatus()
                    CaptureListenerService.reconnectIfGranted(context, forceNow = true)
                    ui.toast("已立即发起重连请求，等待系统响应")
                } else if (!testing) ui.sheet.show("重新连接通知监听") { close ->
                    M13Hint("重连期间可能漏收新通知，请避开支付时段。", Modifier.padding(vertical = 12.dp))
                    M5Button("确认重新连接", {
                        close()
                        inspection = ""
                        ui.toast(CaptureListenerService.restartListening(context))
                        refreshSystemStatus()
                    })
                    M5Link("取消", close)
                }
            }
            if (listenerEnabled && !connected && retryAttempts >= 3) {
                M13Fact("前往通知使用权重置", sub = "已连续请求 $retryAttempts 次仍未连接，建议关闭再开启 Monertia", onClick = ui.onOpenListenerSettings)
            }
            M13Fact(if (testing) "正在等待回调…" else "发送测试通知",
                sub = testResult.ifBlank { "发送一条无金额通知，不写入账本" }) {
                if (!testing) {
                    refreshSystemStatus()
                    ListenerCheck.start(context)
                }
            }
        }
        M13Group(Modifier.padding(top = 12.dp)) {
            M13Fact("刷新运行状态", first = true) {
                refreshSystemStatus()
                loadRaw()
                loadCapture()
                ui.toast("已刷新运行状态")
            }
        }
        var expanded by rememberSaveable { mutableStateOf(false) }
        M13Disclosure("诊断摘要", expanded, { expanded = !expanded }, Modifier.padding(top = 12.dp)) {
            M5SectionHeader("监听与回调")
            if (listenerEnabled && retryResult.isNotBlank()) M5KV("最近重连", retryResult)
            if (listenerEnabled && connected) {
                M5KV("本次连接 · 外部回调", "${callbacks.external} 次")
                M5KV("微信回调", "${callbacks.wechat} 次 · 摘要 ${callbacks.summaries} 次")
                if (callbacks.at > 0L) {
                    M5KV("最近微信回调", stamp(callbacks.at))
                    M5KV("文本字段", callbacks.fields)
                    M5KV("处理结果", callbacks.outcome)
                }
                val tip = when {
                    !wechatEnabled -> "微信来源已关闭。开启后才会提取新通知的文本。"
                    callbacks.wechat == 0 && callbacks.summaries > 0 -> "只收到微信分组摘要，尚未收到单条通知。"
                    callbacks.wechat == 0 -> "本次连接尚无微信回调。可检查通知栏里仍保留的微信通知，无需再次支付。"
                    else -> "这里只显示本次连接最近一条微信非摘要通知。有正文字段也可能只有隐私占位文字。"
                }
                Text(tip, color = c.sub, fontSize = 12.sp, lineHeight = 18.sp)
            }
            M5KV("上次请求重连", stamp(requestedAt))
            M5KV("系统绑定服务", stamp(boundAt))
            M5KV("监听连接成功", stamp(connectedAt))
            M5KV("最近断开", stamp(disconnectedAt))
            M5KV("本次连接最近外部回调", stamp(externalAt))
            Text("以上时间仅记录本次应用进程。系统绑定后还需等到监听连接成功。", color = c.sub, fontSize = 12.sp)

            M5SectionHeader("后台运行与预算通知")
            M5KV("前台服务", if (foreground) "运行中" else if (!useForeground) "已关闭" else "未运行", valueColor = if (foreground) c.positive else c.muted)
            val activity = context.getSystemService(android.app.ActivityManager::class.java)
            M5KV("系统后台限制", if (android.os.Build.VERSION.SDK_INT < 28 || activity == null) "无法查询"
                else if (activity.isBackgroundRestricted) "受限" else "未报告限制")
            M5KV("本次进程启动", stamp(System.currentTimeMillis() -
                (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())))
            M5KV("上次进程退出", exit?.let { stamp(it.time) } ?: "暂无系统记录")
            exit?.let { M5KV("系统记录原因", it.reason) }
            Text("进程退出记录可能来自更新或手动停止。前台服务运行和预算通知显示均不能证明监听已连接。", color = c.sub, fontSize = 12.sp)
            M5KV("预算通知渠道", system.channelLabel)
            M5KV("预算通知", if (system.livePosted) "已发布" else "未检测到")
            M5KV("锁屏渠道", if (system.channelBlocked) "通知不可用" else if (system.lockscreenBlocked) "已隐藏" else "需锁屏实测")
            M5KV("勿扰模式", if (system.dndActive) "开启" else "未检测到开启")
            M5KV("电池优化", if (exempt) "已豁免" else "未豁免")
            Text("OriginOS 请在应用管理中核对自启动和后台耗电权限，并检查最近任务是否锁定。应用无法确认这三项设置。", color = c.sub, fontSize = 13.sp)
            M5SectionHeader("通知状态")
            M5KV("系统通知", if (notificationEnabled) "允许" else "已关闭（回执/状态通知无法显示）", valueColor = if (notificationEnabled) c.ink else c.danger)
            M5KV("待确认", "${state.pending.size} 笔", valueColor = if (state.pending.isNotEmpty()) c.warning else c.ink)
            M5KV("原文统计", rawStats?.let { "含原文 ${it.recordsWithRawText} 条 / 共 ${it.totalRecords} 条通知" } ?: "读取中…")
            M5KV("待处理原文", rawStats?.let { "${it.openPending} 条待处理，其中 ${it.openPendingWithRawText} 条含原文" } ?: "读取中…")
            M5KV("默认保留期", "${rawStats?.retentionDays ?: 7} 天")
            M5KV("回执", if (state.receiptEnabled) "开启" else "关闭")
            serviceProblem?.let { M5KV("服务提示", it) }
            M5KV("最近支付通知", state.lastNotificationAt?.let { M5Format.dateTimeFull(it) } ?: "尚未收到")
            if (state.lastCaptureMessage.isNotBlank()) M5KV("最近采集", state.lastCaptureMessage)
            Text(
                "采集健康：" + health,
                color = c.sub, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 8.dp)
            )

            Spacer(Modifier.height(22.dp))

            Row(Modifier.fillMaxWidth()) {
                M5Button(
                    text = "复制诊断摘要",
                    kind = M5ButtonKind.SECONDARY,
                    icon = "note",
                    onClick = { copyDigest(share = false) },
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(8.dp))
            M5Button(
                text = "分享脱敏诊断摘要",
                kind = M5ButtonKind.OUTLINE,
                icon = "upload",
                onClick = { copyDigest(share = true) },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "摘要包含运行状态与最近 12 条记录的处理结果，隐去金额和通知原文。",
                color = c.muted, fontSize = 11.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 8.dp)
            )

            Spacer(Modifier.height(22.dp))
            M5SectionHeader("应用与数据")
            M5KV("应用版本", BuildConfig.VERSION_NAME)
            M5KV("数据格式", "v${MonertiaDatabase.SCHEMA_VERSION} · 本机")
            M5KV("界面风格", "流光")
            M5KV("预算状态", runStatus)
            M5KV(
                "当前周期",
                state.cycle?.let { "周期 #${it.id} · ${M5Format.shortDate(it.startEpochDay)} 至 ${M5Format.shortDate(it.endEpochDay)} · ${it.status.name}" } ?: "未建立"
            )
            M5KV("账户", "现金 $cashCount · 信用 $creditCount · 归档 $archivedCount")
            M5KV("待处理", "${state.pending.size} 条待确认 · 已处理 ${state.pendingHistory.count { it.status.name in setOf("CONFIRMED", "DISMISSED", "EXPIRED") }} 条")
            M5KV("原始通知记录", rawStats?.let { "共 ${it.totalRecords} 条 · 含原文 ${it.recordsWithRawText} 条 · 超期含原文 ${it.expiredWithRawText} 条（诊断不展示正文）" } ?: "读取中…")
            M5KV("上次刷新", if (state.loadedAt > 0L) M5Format.dateTimeShort(state.loadedAt) else "—")

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                M5Button(
                    text = "重新读取状态",
                    kind = M5ButtonKind.SECONDARY,
                    icon = "refresh",
                    onClick = {
                        error = null; notice = null
                        scope.launch {
                            runCatching { repo.refresh() }
                                .onSuccess { tick++; notice = "已重新读取本机数据与系统权限状态" }
                                .onFailure { error = it.message ?: "读取失败" }
                        }
                    },
                    modifier = Modifier.weight(1f)
                )

                }
        }
    }
}

@Composable
private fun TraceList(
    items: List<CaptureDiagnosticItem>, problem: String?, raw: RawNotificationStats?, limit: Int,
    ui: M5Ui, loadedAt: Long?, refresh: () -> Unit, more: () -> Unit
) {
    val c = LocalM5Colors.current
    var group by rememberSaveable { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableStateOf("全部") }
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf<Long?>(null) }
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    fun groupId(item: CaptureDiagnosticItem): Int {
        val platform = NotificationPlatform.resolve(item.packageName)
        return when {
            platform == NotificationPlatform.WECHAT -> 1
            platform?.group == PlatformGroup.BANK || isSmsCapturePackage(item.packageName) -> 2
            else -> 3
        }
    }
    val rows = items.filter { item ->
        (group == 0 || groupId(item) == group) && (source == null || source == (item.channel ?: item.packageName)) &&
            (filter == "全部" || filter == item.disposition.label)
    }
    M13Panel(glow = true) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            M13Hint("最近 ${items.size} 条", Modifier.weight(1f))
            M13Hint(loadedAt?.let { "最后刷新 ${M5Format.time(it)}" } ?: "读取中…")
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("通知去向", Modifier.weight(1f), color = c.ink, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            M5Link("刷新", refresh, icon = null)
            M13TitleAction("filter", "筛选状态与来源") { filtersOpen = !filtersOpen }
        }
        M13Hint(raw?.let { "原文 ${it.recordsWithRawText} 条 · 已过期 ${it.expiredWithRawText} 条" } ?: "正在读取通知统计")
        if (filter != "全部" || source != null) M13Fact("$filter · ${source ?: "全部来源"}", "清除", first = true) {
            filter = "全部"
            source = null
        }
        if (filtersOpen) {
            val labels = listOf("全部") + CaptureDisposition.entries.map { it.label }
            val sources = items.map { it.channel ?: it.packageName }.distinct().sorted()
            M5SelectField("处理状态", filter, labels.map { it to it }, { filter = it })
            M5SelectField("具体来源", source ?: "全部来源",
                listOf("" to "全部来源") + sources.map { it to it }, { source = it.ifBlank { null }; group = 0 })
        }
        Spacer(Modifier.height(6.dp))
    }
    M13Segments(listOf("全部", "微信", "银行", "其他"), group) { group = it; source = null }
    problem?.let { M5Banner(it, kind = M5BannerKind.WARN) }
    Spacer(Modifier.height(12.dp))
    if (rows.isEmpty()) M13Panel {
        M13Hint(if (items.isEmpty()) "暂无采集记录" else "当前筛选下没有记录", Modifier.padding(vertical = 12.dp))
    } else M13Group {
        rows.forEachIndexed { i, item ->
            val active = expanded == item.notificationId
            if (i > 0) M5Divider()
            val diagShape = RoundedCornerShape(12.dp)
            Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).clip(diagShape).m5Pressable(shape = diagShape) {
                expanded = if (active) null else item.notificationId
            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                M13Hint(M5Format.time(item.receivedAt))
                Column(Modifier.weight(1f)) {
                    Text(item.titleMasked.ifBlank { item.directionHint.ifBlank { "通知" } },
                        color = c.ink, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold)
                    M13Hint(item.channel ?: NotificationPlatform.resolve(item.packageName)?.label ?: item.packageName)
                }
                val label = item.disposition.label
                M5Tag(label, color = if (item.needsReview) c.warning else c.sub)
                M5Icon(if (active) "down" else "chev", c.sub, 15.dp, if (active) "收起" else "展开")
            }
            if (active) {
                M13Hint("${M5Format.dateTimeShort(item.receivedAt)} · #${item.notificationId}")
                M13Hint(item.revisionSummary)
                M13Hint("${item.parseKind} · ${item.directionHint} · ${item.txKindHint} · ${item.amountMasked} · 置信 ${item.confidence}")
                M13Hint(item.outcome)
                if (item.reasons.isNotBlank()) M13Hint(item.reasons)
                val id = item.txId
                if (id != null) M5Link("查看关联流水 #$id", { ui.go(M5Route.TxDetail(id)) })
                val owner = item.pendingId
                if (owner != null && item.disposition != CaptureDisposition.POSTED) {
                    val action = if (item.disposition == CaptureDisposition.PENDING) "去收件箱核对" else "查看处理记录"
                    M5Link("$action #$owner", { ui.go(M5Route.InboxItem(owner)) })
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
    if (items.size >= limit) M5Button("加载更多", more, kind = M5ButtonKind.LINK)
}
