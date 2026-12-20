package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.M13Panel
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.core.model.TxStatus
import com.monertia.app.data.*
import com.monertia.app.service.ReconnectReview
import com.monertia.app.data.backup.*
import com.monertia.app.ui.m5.*

import androidx.compose.foundation.background
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.monertia.app.BuildConfig
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.setHideAmounts
import com.monertia.app.data.setReceiptEnabled
import com.monertia.app.service.ListenerStatus
import com.monertia.app.service.M6NotificationDiagnostics
import com.monertia.app.service.NotificationCenter
import com.monertia.app.service.TodayWidgetProvider
import com.monertia.app.service.RunwayWidgetProvider
import com.monertia.app.service.CreditWidgetProvider
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5Mark
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SettingRow
import com.monertia.app.ui.m5.M5SwitchRow
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5LockPrivacy
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.app.ui.m5.theme.M5Themes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun M5SettingsScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, notifications: Boolean = false) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val listenerConnected by com.monertia.app.service.CaptureHealth.connected.collectAsState()
    val updateState by com.monertia.app.data.update.AppUpdateManager.state.collectAsState()
    var listenerOn by remember { mutableStateOf(ListenerStatus.isEnabled(context)) }
    var busyToggle by remember { mutableStateOf<String?>(null) }
    var toggleError by remember { mutableStateOf<String?>(null) }
    var notifyStatus by remember { mutableStateOf(M6NotificationDiagnostics.read(context)) }

    fun refreshNotifyStatus() {
        runCatching { NotificationCenter.ensureChannels(context) }
        notifyStatus = M6NotificationDiagnostics.read(context)
    }

    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                listenerOn = ListenerStatus.isEnabled(context)
                refreshNotifyStatus()
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(state.loadedAt, listenerConnected) {
        listenerOn = ListenerStatus.isEnabled(context)
        refreshNotifyStatus()
    }

    fun toggleReceipt(enabled: Boolean) {
        if (busyToggle != null) return
        busyToggle = "receipt"; toggleError = null
        scope.launch {
            runCatching {
                repo.setReceiptEnabled(enabled)
                repo.refresh()
                NotificationCenter.refreshAll(context)
            }.onFailure { toggleError = it.message ?: "设置失败，请重试" }
            busyToggle = null
        }
    }

    fun editReminderMinimum() {
        ui.sheet.show("交易提醒起点") { close ->
            val current = state.reminderMinimumCents
            var input by remember { mutableStateOf(if (current == 0L) "" else plainYuan(current)) }
            var saving by remember { mutableStateOf(false) }
            var failure by remember { mutableStateOf<String?>(null) }
            val cents = parseReminderMinimum(input)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("低于这个金额时，不显示记账回执和待确认通知。金额未知时仍提醒。入账、预算和收件箱不受影响。",
                    color = c.sub, fontSize = 13.sp, lineHeight = 20.sp)
                M5Input(value = input, onChange = { input = it; failure = null },
                    label = "最低提醒金额（元）", leading = "¥", placeholder = "输入 0 表示不限金额",
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
                    enabled = !saving, modifier = Modifier.fillMaxWidth(),
                    error = failure ?: if (input.isNotEmpty() && cents == null) "请输入有效的非负金额，最多两位小数" else null)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (yuan in listOf(0, 5, 10, 50)) {
                        M5Chip(text = if (yuan == 0) "不限" else "${yuan}元", selected = cents == yuan * 100L,
                            onClick = { if (!saving) { input = yuan.toString(); failure = null } })
                    }
                }
                Text(if (cents == null || cents == 0L) "回执是否发送仍由「自动记账回执」开关控制。"
                    else "满 ${M5Format.yuan(cents)} 即可提醒，含等于该金额的交易。",
                    color = c.muted, fontSize = 12.sp, lineHeight = 18.sp)
                M5Button(text = "保存", modifier = Modifier.fillMaxWidth().background(c.brand, RoundedCornerShape(15.dp)),
                    enabled = cents != null && !saving, loading = saving, onClick = {
                    if (cents == null || saving) return@M5Button
                    saving = true
                    scope.launch {
                        runCatching { repo.setReminderMinimum(cents) }
                            .onSuccess {
                                NotificationCenter.refreshAll(context)
                                close()
                                ui.toast("已更新交易提醒起点")
                            }
                            .onFailure { failure = it.message ?: "保存失败，请重试" }
                        saving = false
                    }
                })
            }
        }
    }

    fun toggleHide(enabled: Boolean) {
        if (busyToggle != null) return
        busyToggle = "hide"; toggleError = null
        scope.launch {
            runCatching {
                repo.setHideAmounts(enabled)
                repo.refresh()
                NotificationCenter.refreshAll(context)
            }.onFailure { toggleError = it.message ?: "设置失败，请重试" }
            busyToggle = null
        }
    }


    if (notifications) {
        var error by remember { mutableStateOf<String?>(null) }
        var notice by remember { mutableStateOf<String?>(null) }
    fun sendReceiptPreview() {
        error = null
        notice = null
        refreshNotifyStatus()
        if (!state.receiptEnabled) {
            error = "自动记账回执当前已关闭；请先在设置中开启「自动记账回执」，再预览回执。"
            return
        }
        if (!m5NotificationsEnabled(context)) {
            error = "系统通知已关闭，回执无法显示；请先打开系统通知设置。"
            return
        }
        val tx = state.recentTransactions.firstOrNull { it.status == TxStatus.POSTED }
        if (tx == null) {
            error = "还没有已入账交易，无法预览回执；请先记一笔。"
            return
        }
        if (!state.allowsReminder(tx.amountCents)) {
            notice = "最近一笔低于提醒起点，未发送回执。可在设置中调整金额。"
            return
        }
        runCatching { NotificationCenter.notifyReceipt(context, state, tx.id) }
            .onSuccess {
                notice = "已发送回执通知（交易 #${tx.id}）；点按通知应直达该笔交易详情。若通知栏未出现，请检查系统通知权限。"
            }
            .onFailure { error = it.message ?: "发送回执预览失败" }
    }

        fun lockTest() = openLockTest(ui, context, ::refreshNotifyStatus)
        M5DataChildPage("通知与锁屏", ui.back) {
            Spacer(Modifier.height(12.dp))
            M13Section("记账提醒")
            M13Panel {
                Spacer(Modifier.height(13.dp))
                M5SwitchRow("自动记账回执", "", state.receiptEnabled, {
                    if (busyToggle == null) toggleReceipt(it)
                })
                M13Fact("提醒起点", if (state.reminderMinimumCents == 0L) "不限" else M5Format.yuan(state.reminderMinimumCents),
                    onClick = ::editReminderMinimum)
                M13Fact("发送回执测试", sub = "使用最近一笔已入账交易") { sendReceiptPreview() }
                error?.let { M13FormError(it) }
                notice?.let { M13Hint(it) }
                Spacer(Modifier.height(13.dp))
            }
            M13Section("隐私")
            M13Panel {
                Spacer(Modifier.height(13.dp))
                M5SwitchRow("隐藏通知与组件金额", "", state.hideAmounts, {
                    if (busyToggle == null) toggleHide(it)
                })
                M13Fact("锁屏展示", M5Prefs.lockPrivacy.label) {
                    showLockPrivacy(ui, context, state.hideAmounts)
                }
                M13Fact("锁屏测试", onClick = ::lockTest)
                toggleError?.let { M13FormError(it) }
                if (state.hideAmounts) M13Hint("通知栏、锁屏与桌面组件已隐藏金额。")
                Spacer(Modifier.height(13.dp))
            }
            val ns = notifyStatus
            M13Section("系统设置")
            M13Panel {
                Spacer(Modifier.height(13.dp))
                M13Fact("应用通知", if (ns.notificationsEnabled) "已开启" else "已关闭", first = true) {
                    if (!M6NotificationDiagnostics.openAppNotificationSettings(context)) ui.toast("请从系统设置打开应用通知")
                }
                M13Fact("预算状态频道", ns.channelLabel) {
                    if (!M6NotificationDiagnostics.openChannelSettings(context)) ui.toast("请从系统设置打开通知频道")
                }
                M13Fact("勿扰设置", if (ns.dndActive) "已开启" else "未开启") {
                    if (!M6NotificationDiagnostics.openDndSettings(context)) ui.toast("请从系统设置打开勿扰模式")
                }
                M13Fact("锁屏设置", if (ns.deviceSecure) "已设密码" else "未设密码") {
                    if (!M6NotificationDiagnostics.openLockScreenSettings(context)) ui.toast("请从系统设置打开锁屏设置")
                }
                M13Fact("预算通知", when {
                    ns.liveOnCurrentChannel -> "已发送"
                    ns.liveOnLegacyChannel -> "旧版频道 · 自动切换中"
                    ns.livePosted -> "已发送"
                    !ns.notificationsEnabled -> "通知已关闭"
                    else -> "未显示"
                })
                M13Hint(when {
                    !ns.notificationsEnabled -> "应用通知已关闭，预算与回执暂时无法显示。"
                    ns.channelBlocked -> "预算状态频道已关闭。"
                    ns.lockscreenBlocked -> "频道已禁止锁屏显示。"
                    ns.channelLowered -> "频道重要度较低，建议在系统设置中恢复默认。"
                    ns.dndActive -> "勿扰模式可能影响锁屏显示。"
                    !ns.livePosted -> "请检查电池与后台运行设置。"
                    else -> "可通过锁屏测试检查实际显示。"
                })
                M5Button(
                    "查看 OriginOS 设置指引",
                    {
                        ui.sheet.show("通知与锁屏设置指引") { close ->
                            Column(Modifier.fillMaxWidth()) {
            Text("预算状态与财务变动通知", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    "常见 Android 可按下面几步检查；系统设置路径可能因机型与版本略有不同。预算状态保留常驻通知，钱财变动另发普通通知。",
                                    color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp)
                                )
                                Spacer(Modifier.height(8.dp))
                                NotifyGuideStep("1", "允许通知", "系统设置 → 应用与权限 → 通知管理 → Monertia → 允许通知；Android 13+ 还需在应用内授予通知权限。")
                                NotifyGuideStep("2", "允许锁屏通知", "在 Monertia 的通知设置中打开「锁屏通知」；OriginOS 可在 设置 → 通知与状态栏 → 锁屏通知 中允许 Monertia。")
                                NotifyGuideStep("3", "关闭勿扰，或允许通知", "勿扰开启时锁屏通常不显示通知。可暂时关闭勿扰，或在勿扰设置中允许 Monertia 通知。")
                                NotifyGuideStep("4", "放开后台", "设置 → 电池 → 后台耗电管理 / 应用管理 → Monertia → 允许后台高耗电或不受限制；否则常驻通知可能被系统清理。")
                                Spacer(Modifier.height(8.dp))
                                Text("频道说明", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text(
            "预算状态通知使用「预算状态」频道，负责常驻显示今日额度。财务变动使用「账务变动」普通通知频道，发生消费、收入、退款或还款时发送，可在锁屏查看并点按核对。旧版低优先级回执频道会在升级或刷新后自动移除。",
                                    color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp)
                                )
                                Spacer(Modifier.height(10.dp))
                                Text("已知系统限制", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    "• 锁屏由系统与桌面决定。OriginOS 已知可能只在锁屏区域隐藏前台服务的常驻通知，即使通知权限和频道正常；通知栏中的常驻状态仍会保留。这是厂商系统限制，应用无法强制改变锁屏呈现。\n" +
                                        "• Monertia 会同时保留预算常驻通知，并在发生消费、收入、退款或还款时发送可清除的普通「账务变动」通知。常驻通知的锁屏卡片被隐藏时，普通通知仍是锁屏提醒的备用路径；其他 Android 系统也可能按自己的通知策略裁切。\n" +
                                        "• 未设置锁屏密码（滑动解锁）时，Android 会直接显示通知正文；「仅展示状态 / 完全隐藏」只在设置了 PIN/图案/密码的安全锁屏上生效。此时可开启「隐藏通知与组件金额」在所有位置隐藏金额。\n" +
                                        "• 频道被手动调低或关闭后，应用无法自动调回；可在「频道设置」中恢复为「默认」。\n" +
                                        "• 勿扰开启时，锁屏与通知栏都可能不显示；关闭勿扰或允许通知后再查看。",
                                    color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp)
                                )
                                Spacer(Modifier.height(14.dp))
                                M5Button("知道了", onClick = close, kind = M5ButtonKind.SECONDARY)
                            }
                        }
                    },
                    kind = M5ButtonKind.LINK
                )
            }

            M13Panel {
                M13Row("phone", "桌面组件", "添加方法与显示说明", tone = M13Tone.Blue, first = true,
                    onClick = {
                        ui.sheet.show("桌面组件") { close ->
                            Column(Modifier.fillMaxWidth()) {
                                Text("桌面组件", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text("长按桌面空白处 → 小组件 → Monertia。可添加「今日」「预计可用」「近期应还」。", color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp))
                                Spacer(Modifier.height(8.dp))
                                val awm = remember { AppWidgetManager.getInstance(context) }
                                if (awm.isRequestPinAppWidgetSupported) {
                                    fun pin(clazz: Class<*>, label: String) {
                                        val ok = runCatching {
                                            awm.requestPinAppWidget(ComponentName(context, clazz), null, null)
                                        }.getOrDefault(false)
                                        ui.toast(if (ok) "已向桌面发送请求。没有提示时，请长按桌面手动添加$label" else "请长按桌面空白处添加$label")
                                    }
                                    var systemPin by remember { mutableStateOf(false) }
                                    M13Disclosure("通过系统请求添加", systemPin, { systemPin = !systemPin }) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        M5Button("添加今日 4×2", { pin(TodayWidgetProvider::class.java, "今日") }, kind = M5ButtonKind.SECONDARY, modifier = Modifier.weight(1f))
                                        M5Button("添加预计可用", { pin(RunwayWidgetProvider::class.java, "预计可用") }, kind = M5ButtonKind.SECONDARY, modifier = Modifier.weight(1f))
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    M5Button("添加近期应还 2×2", { pin(CreditWidgetProvider::class.java, "近期应还") }, kind = M5ButtonKind.SECONDARY)
                                    }
                                }
                                Spacer(Modifier.height(12.dp))
            Text("预算状态通知", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Text("「预算状态」常驻通知实时显示今天还能花、已花与参考额度，随主题调整强调色、原位刷新。发生消费、收入、退款或还款时，另发普通「账务变动」通知，点按可直达交易核对；待确认通知点按可直达收件箱。", color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp))
                                Spacer(Modifier.height(12.dp))
                                Text("锁屏", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text("锁屏由系统展示通知，隐私档位在「锁屏隐私」设置。OriginOS 可能不显示常驻通知的锁屏卡片，这是系统限制；通知栏常驻状态仍保留，财务变动普通通知仍按系统通知权限显示。勿扰、锁屏密码与厂商锁屏开关也可能影响结果，可在「通知与锁屏」查看实时状态与系统设置入口。", color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp))
                                Spacer(Modifier.height(14.dp))
                                M5Button("知道了", onClick = close, kind = M5ButtonKind.SECONDARY)
                            }
                        }
                    }
                )

            }
        }
        return
    }
    Column(Modifier.fillMaxSize().background(c.bg)) {
        M13Heading("设置")
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 80.dp).verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp).padding(bottom = 20.dp)) {
            M13Label("预算与偏好", Modifier.padding(top = 1.dp))
            M13Group {
                val theme = M5Themes[M5Prefs.themeIndex].name +
                    if (M5Prefs.mode == com.monertia.app.ui.m5.theme.M5Mode.DARK) " · 深色" else ""
                M13Row("palette", "主题与显示", tail = theme, first = true, tone = M13Tone.Theme) { ui.go(M5Route.Appearance) }
                M13Row("layers", "预算模式", tone = M13Tone.Mint,
                    tail = if (state.preferences.damaged) "需核对" else state.preferences.settings?.mode?.title ?: "原预算"
                ) { showBudgetModes(ui, repo) }
                M13Row("pie", "消费习惯", tone = M13Tone.Mint,
                    tail = if (state.habits.enabled) "已开启" else "已关闭") { ui.go(M5Route.Habits) }
                M13Row("wallet", "账户与对账", tone = M13Tone.Mint) { ui.go(M5Route.Accounts) }
            }
            M13Label("记账与提醒")
            M13Group {
                M13Row("auto", "自动记账", first = true, tone = M13Tone.Blue,
                    tail = if (listenerOn && !listenerConnected) "连接异常" else "来源与排查",
                    tailColor = if (listenerOn && !listenerConnected) c.warning else c.sub) { ui.go(M5Route.Capture) }
                M13Row("bell", "通知与锁屏", tail = "回执与隐私", tone = M13Tone.Blue) { ui.go(M5Route.SystemSurfaces) }
            }
            M13Label("数据与工具")
            M13Group {
                M13Row("shield", "备份与隐私", tone = M13Tone.Violet, first = true) { ui.go(M5Route.Backup) }
                M13Row("sound", "账本健康检查", tone = M13Tone.Violet) { ui.go(M5Route.LedgerHealth) }
                M13Row("menu", "常用入口", tone = M13Tone.Violet) { ui.go(M5Route.Shortcuts) }
                M13Row("info", "关于 Monertia", tone = M13Tone.Violet, showDot = updateState.showBadge) { ui.go(M5Route.About) }
            }
        }
    }
}

@Composable
internal fun M13Shortcuts(ui:M5Ui) {
    M5DataChildPage("常用入口",ui.back) {
        M13Group(Modifier.padding(top = 6.dp)) {
            M13Row("download","统一导入", first=true, tone=M13Tone.Violet) { ui.go(M5Route.Import) }
            M13Row("inbox","收件箱", tone=M13Tone.Violet) { ui.go(M5Route.Inbox) }
            M13Row("trend","资金跑道", tone=M13Tone.Violet) { ui.go(M5Route.Runway) }
            M13Row("credit","信用管理", tone=M13Tone.Violet) { ui.go(M5Route.Credit) }
            M13Row("target","还款试算", tone=M13Tone.Violet) { ui.go(M5Route.RepayTrial) }
            M13Row("clock","周期记录", tone=M13Tone.Violet) { ui.go(M5Route.Cycles) }
            M13Row("split","分期计划", tone=M13Tone.Violet) { ui.go(M5Route.Installments) }
            M13Row("calendar","资金日历", tone=M13Tone.Violet) { ui.go(M5Route.Calendar) }
        }
    }
}

/** Numbered step inside the notification/lock guide sheet. */
@Composable
private fun NotifyGuideStep(index: String, title: String, body: String) {
    val c = LocalM5Colors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier.size(20.dp).clip(RoundedCornerShape(50)).background(c.softSurface),
            contentAlignment = Alignment.Center
        ) {
            Text(index, color = c.brand, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(start = 9.dp)) {
            Text(title, color = c.ink, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
            Text(body, color = c.sub, fontSize = 11.5.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

private fun openLockTest(ui: M5Ui, context: android.content.Context, onResume: () -> Unit = {}) {
    ui.sheet.show("锁屏测试") {
        var current by remember { mutableStateOf(M6NotificationDiagnostics.read(context)) }
        M5DataOnResume { current = M6NotificationDiagnostics.read(context); onResume() }
        LockCheckPanel(current)
    }
}

/** One privacy selector for first use, system surfaces and settings. */
internal fun showLockPrivacy(ui: M5Ui, context: android.content.Context, hidden: Boolean) {
    ui.sheet.showForm("锁屏隐私") { close ->
        val c = LocalM5Colors.current
        M13Form("测试通知", { close(); openLockTest(ui, context) }) {
            M13Metric("当前策略", M5Prefs.lockPrivacy.label, "")
            M13Fields {
                Text("锁屏展示", color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                M13Segments(M5LockPrivacy.entries.map { it.label }, M5Prefs.lockPrivacy.ordinal, wide = 1, inset = true) {
                    M5Prefs.updateLockPrivacy(M5LockPrivacy.entries[it])
                    runCatching { NotificationCenter.refreshAll(context) }
                }
                M13Hint(when {
                    hidden -> "通知和桌面组件已隐藏金额，此设置优先。"
                    M5Prefs.lockPrivacy == M5LockPrivacy.FULL -> "锁屏显示金额、已用、额度与跑道。"
                    M5Prefs.lockPrivacy == M5LockPrivacy.STATE_ONLY -> "只显示预算状态与使用比例，隐藏金额。"
                    else -> "只提示已更新，不显示金额、商户或比例。"
                })
                M13Hint("实际显示受系统隐私设置和锁屏密码影响。")
            }
        }
    }
}
