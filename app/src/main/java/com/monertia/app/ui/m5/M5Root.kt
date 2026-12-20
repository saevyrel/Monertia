package com.monertia.app.ui.m5

import androidx.compose.ui.graphics.Brush
import com.monertia.app.ui.m5.screens.M13Shortcuts
import com.monertia.app.ui.m5.screens.CalendarEntry
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color as AndroidColor
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.monertia.app.AppGraph
import com.monertia.app.AppStartup
import com.monertia.app.DeepLink
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.backup.ensureDailyLocalSnapshot
import com.monertia.app.data.cleanupExpiredRawNotifications
import com.monertia.app.service.NotificationCenter
import com.monertia.app.ui.m5.screens.M5AboutScreen
import com.monertia.app.ui.m5.screens.M5AccountDetailScreen
import com.monertia.app.ui.m5.screens.M5AccountsScreen
import com.monertia.app.ui.m5.screens.M5AppearanceScreen
import com.monertia.app.ui.m5.screens.M5BackupScreen
import com.monertia.app.ui.m5.screens.M5CaptureScreen
import com.monertia.app.ui.m5.screens.M5CreditScreen
import com.monertia.app.ui.m5.screens.M5CyclesScreen
import com.monertia.app.ui.m5.screens.M5DetailScreen
import com.monertia.app.ui.m5.screens.M5DiagnosticsScreen
import com.monertia.app.ui.m5.screens.M5HomeScreen
import com.monertia.app.ui.m5.screens.M5ImportScreen
import com.monertia.app.ui.m5.screens.M5InboxScreen
import com.monertia.app.ui.m5.screens.M5InstallmentsScreen
import com.monertia.app.ui.m5.screens.InstallmentMonthsScreen
import com.monertia.app.ui.m5.screens.InstallmentDetailScreen
import com.monertia.app.ui.m5.screens.M5LedgerScreen
import com.monertia.app.ui.m5.screens.M5OnboardingScreen
import com.monertia.app.ui.m5.screens.M5PlanScreen
import com.monertia.app.ui.m5.screens.M6CreditScreen
import com.monertia.app.ui.m5.screens.M6FixErrorsScreen
import com.monertia.app.ui.m5.screens.M6InstallmentsScreen
import com.monertia.app.ui.m5.screens.M6LegacyReviewScreen
import com.monertia.app.ui.m5.screens.M6MonthlyPayScreen
import com.monertia.app.ui.m5.screens.M6RepayTrialScreen
import com.monertia.app.ui.m5.screens.M6ScanScreen
import com.monertia.app.ui.m5.screens.M6StartScreen
import com.monertia.app.ui.m5.screens.M6SystemSurfacesScreen
import com.monertia.app.ui.m5.screens.M5ProductScreen
import com.monertia.app.ui.m5.screens.M5QuickAddSheet
import com.monertia.app.ui.m5.screens.M5ReconcileScreen
import com.monertia.app.ui.m5.screens.M5RunwayScreen
import com.monertia.app.ui.m5.screens.M5SettingsScreen
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.theme.M5Mode
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.app.ui.m5.theme.M5Theme
import com.monertia.app.ui.m5.theme.M5Themes
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@Composable
fun M5Root(onOpenListenerSettings: () -> Unit, onOpenBatterySettings: () -> Unit) {
    val startup by AppGraph.state.collectAsState()
    val pendingTx by DeepLink.txId.collectAsState()
    val pendingPage by DeepLink.page.collectAsState()
    val context = LocalContext.current
    M5Prefs.init(context)

    M5Theme(themeIndex = M5Prefs.themeIndex, mode = M5Prefs.mode) {
        val c = LocalM5Colors.current
        val motionEnv = rememberM6MotionEnv()
        val activity = context.findActivity()
        CompositionLocalProvider(LocalM5ControlMotion provides motionEnv.activeMode()) {
        SideEffect {
            activity?.window?.let { window ->
                window.statusBarColor = AndroidColor.TRANSPARENT
                window.navigationBarColor = AndroidColor.TRANSPARENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !c.dark
                    isAppearanceLightNavigationBars = !c.dark
                }
            }
        }
        // Theme / privacy / mode changes refresh Live + widgets; data-driven updates come from BudgetUpdates.
        LaunchedEffect(M5Prefs.themeIndex, M5Prefs.mode, M5Prefs.lockPrivacy, M5Prefs.motion) {
            runCatching { NotificationCenter.refreshAll(context) }
        }

        val replacing by AppGraph.restoring.collectAsState()
        if (replacing) {
            androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                Column(Modifier.fillMaxWidth().m13Paper().padding(20.dp)) {
                    Text("正在恢复账本", color = c.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    M13Hint("完成后将重新加载，请保持应用开启。", Modifier.padding(top = 6.dp))
                }
            }
        }
        when (val s = startup) {
            AppStartup.Loading -> M5StartupLoading()
            is AppStartup.Blocked -> M5StartupBlocked(s.result.message, s.result.safetyCopyDir?.absolutePath, s.result.reason.name == "V1_UNSUPPORTED") {
                activity?.finish()
            }
            is AppStartup.Error -> M5StartupError(s.message, onRestore = {
                val ok = AppGraph.restoreAndRetry(context)
                if (!ok) Toast.makeText(context, "未能恢复：请保留数据并退出，稍后重试", Toast.LENGTH_LONG).show()
            }, onExit = { activity?.finish() })
            is AppStartup.Ready -> key(s.repository) {
                M5Main(s.repository, onOpenListenerSettings, onOpenBatterySettings, pendingTxId = pendingTx, pendingPage = pendingPage)
            }
        }
        }
    }
}

internal enum class InitialPage { LOADING, RETRY, START, HOME }

internal fun initialPage(state: DashboardState, failed: Boolean): InitialPage = when {
    state.loadedAt == 0L -> if (failed) InitialPage.RETRY else InitialPage.LOADING
    state.onboarded -> InitialPage.HOME
    else -> InitialPage.START
}

// Keep an open quick-entry sheet across configuration changes. Only its small
// identity request is saved here. The editable draft fields use saveable state
// inside the sheet and do not include passwords or notification text.
private val quickAddRequestSaver: Saver<QuickAddRequest, Any> = listSaver<QuickAddRequest, Long>(
    save = { request -> listOf(request.editTxId ?: 0L, request.pendingId ?: 0L, request.prefillAccountId ?: 0L, request.prefillAmountCents ?: 0L) },
    restore = { values ->
        QuickAddRequest(
            editTxId = values.getOrNull(0)?.takeIf { it != 0L },
            pendingId = values.getOrNull(1)?.takeIf { it != 0L },
            prefillAccountId = values.getOrNull(2)?.takeIf { it != 0L },
            prefillAmountCents = values.getOrNull(3)?.takeIf { it != 0L }
        )
    }
)

@Composable
private fun M5Main(
    repo: MonertiaRepository,
    onOpenListenerSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    pendingTxId: Long?,
    pendingPage: String?
) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Keep only the settled choice across destinations. Drag and animation stay local to Home.
    val homeFilled = rememberSaveable(M5Prefs.keepPull, M5Prefs.motion) { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val stack = rememberSaveable(saver = routeSaver) { mutableStateListOf<M5Route>() }
    val screens = rememberSaveableStateHolder()
    var direction by remember { mutableIntStateOf(0) }
    val importDrafts = remember { mutableMapOf<Int, com.monertia.app.ui.m5.screens.ImportDraft>() }
    val inboxDrafts = remember { mutableMapOf<Int, com.monertia.app.ui.m5.screens.InboxSession>() }
    val scans = remember { mutableMapOf<Int, com.monertia.app.ui.m5.screens.ScanSession>() }
    fun removeTop() {
        scans.remove(stack.size)
        inboxDrafts.remove(stack.size)
        importDrafts.remove(stack.size)
        screens.removeState(stack.last().pageKey(stack.size))
        stack.removeAt(stack.lastIndex)
    }
    fun clearPages() { while (stack.isNotEmpty()) removeTop() }
    var quickAddRequest by rememberSaveable(stateSaver = quickAddRequestSaver) { mutableStateOf(QuickAddRequest()) }
    var quickAddOpen by rememberSaveable { mutableStateOf(false) }
    var quickAddNonce by rememberSaveable { mutableIntStateOf(0) }
    var addCenter by remember { mutableStateOf<Offset?>(null) }
    var fromDock by rememberSaveable { mutableStateOf(false) }
    val quickAdd = if (quickAddOpen) quickAddRequest else null
    fun openQuickAdd(request: QuickAddRequest, dock: Boolean = false) {
        if (quickAddOpen) return
        fromDock = dock
        quickAddRequest = request
        quickAddNonce += 1
        quickAddOpen = true
    }
    var newEntry by remember { mutableStateOf<Long?>(null) }
    var toastMessage by remember { mutableStateOf<String?>(null) }
    var toastNonce by remember { mutableIntStateOf(0) }
    val sheet = remember { M5SheetController() }
    var refreshAttempt by remember { mutableIntStateOf(0) }
    var firstLoadFailed by remember { mutableStateOf(false) }

    fun showToast(msg: String) {
        toastMessage = msg
        toastNonce += 1
    }
    LaunchedEffect(toastNonce) {
        if (toastMessage != null) {
            delay(2300)
            toastMessage = null
            newEntry = null
        }
    }
    fun push(route: M5Route) {
        val returnIndex = recoveryReturnIndex(stack, route)
        if (returnIndex >= 0) {
            direction = -1
            while (stack.lastIndex > returnIndex) removeTop()
            return
        }
        if (stack.lastOrNull() == route) {
            // A detail may need its original schedule first. Retain the in-memory detail below it.
            val draft = scans[stack.size]?.route?.value
            if (route != M5Route.Scan || (draft?.installment == null && draft?.detail == null)) return
        }
        direction = 1
        stack.add(route)
    }
    fun pop() {
        val current = stack.lastOrNull() ?: return
        if (current is M5Route.Stats && current.view.steps.size > 1) {
            current.view.back()
            return
        }
        direction = -1
        removeTop()
    }
    fun switchTab(index: Int) {
        direction = if (index < tab) -1 else 1
        clearPages()
        tab = index
    }
    val ui = remember(sheet) {
        M5Ui(
            sheet = sheet,
            toast = { showToast(it) },
            go = { route ->
                if (route == M5Route.Calendar && stack.lastOrNull() is M5Route.ScheduleItem &&
                    stack.getOrNull(stack.size - 2) == M5Route.Calendar) pop()
                else if (route == M5Route.Calendar && stack.lastOrNull() == M5Route.Rules &&
                    stack.getOrNull(stack.size - 2) == M5Route.Calendar) pop()
                else push(route)
            },
            back = { pop() },
            switchTab = { switchTab(it) },
            openQuickAdd = { openQuickAdd(it) },
            onOpenListenerSettings = onOpenListenerSettings,
            onOpenBatterySettings = onOpenBatterySettings
        )
    }

    LaunchedEffect(refreshAttempt) {
        try {
            repo.refresh()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (it: Exception) {
            if (repo.dashboard.value.loadedAt == 0L) {
                firstLoadFailed = true
                return@LaunchedEffect
            }
            Toast.makeText(context, "加载失败：${it.message}", Toast.LENGTH_LONG).show()
        }
        // M4：每日安全快照 + 原文保留期清理；M5：刷新 Live/组件。
        runCatching { repo.ensureDailyLocalSnapshot(context) }
        runCatching { repo.cleanupExpiredRawNotifications() }
        runCatching { NotificationCenter.refreshAll(context) }
    }

    BackHandler(enabled = stack.isNotEmpty() && quickAdd == null && sheet.title == null) { pop() }

    // Deep links: receipt → tx detail; widget/pending → inbox / runway / credit / today.
    LaunchedEffect(pendingTxId, pendingPage, state.onboarded, quickAdd != null, sheet.title) {
        if (!state.onboarded || quickAdd != null || sheet.title != null) return@LaunchedEffect
        if (pendingTxId != null && pendingTxId > 0L) {
            clearPages(); tab = 1
            stack.add(M5Route.TxDetail(pendingTxId))
            DeepLink.consume()
            return@LaunchedEffect
        }
        if (pendingPage != null) {
            clearPages(); tab = 0
            when (pendingPage) {
                "inbox" -> stack.add(M5Route.Inbox)
                "runway" -> stack.add(M5Route.Runway)
                "credit" -> stack.add(M5Route.Credit)
                else -> Unit
            }
            DeepLink.consumePage()
        }
    }

    when (initialPage(state, firstLoadFailed)) {
        InitialPage.LOADING -> {
            M5StartupLoading()
            return
        }
        InitialPage.RETRY -> {
            Column(Modifier.fillMaxSize().background(c.bg).padding(24.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("暂时无法打开账本", color = c.ink)
                Spacer(Modifier.height(16.dp))
                M5Button("重新加载", onClick = {
                    firstLoadFailed = false
                    refreshAttempt++
                })
            }
            return
        }
        InitialPage.HOME, InitialPage.START -> Unit
    }

    val route = stack.lastOrNull()
    Box(Modifier.fillMaxSize().background(c.bg)) {
        val screenKey = when {
            route != null -> route.pageKey(stack.size)
            state.onboarded -> "tab/$tab"
            else -> "first-use"
        }
        val token = screenKey + "/" + (route?.let { it::class.java.name } ?: "")
        Box(Modifier.fillMaxSize().pageEntry(token, direction, route == null)) {
        screens.SaveableStateProvider(screenKey) {
        if (route != null) {
            when (route) {
                M5Route.RecoverNotifications -> com.monertia.app.ui.m5.screens.RecoverNotificationsScreen(repo, ui)
                is M5Route.InboxItem -> com.monertia.app.ui.m5.screens.InboxReviewPage(route.pendingId, state, repo, ui,
                    inboxDrafts.getOrPut(stack.size) { com.monertia.app.ui.m5.screens.InboxSession() })
                M5Route.Inbox -> M5InboxScreen(state, repo, scope, ui)
                M5Route.Accounts -> M5AccountsScreen(state, repo, scope, ui)
                M5Route.Reconcile -> M5ReconcileScreen(state, repo, scope, ui)
                is M5Route.AccountDetail -> M5AccountDetailScreen(state, repo, scope, ui, route.accountId)
                M5Route.Habits -> com.monertia.app.ui.m5.screens.HabitsScreen(state,repo,ui)
                is M5Route.Stats -> com.monertia.app.ui.m5.screens.StatsScreen(state, ui, route.view)
                M5Route.Import -> M5ImportScreen(
                    importDrafts.getOrPut(stack.size) { com.monertia.app.ui.m5.screens.ImportDraft() }, state, repo, scope, ui
                )
                M5Route.Cycles -> M5CyclesScreen(state, repo, scope, ui)
                M5Route.Installments -> M5InstallmentsScreen(state, repo, scope, ui)
                is M5Route.InstallmentMonths -> InstallmentMonthsScreen(route.productId, state, ui)
                is M5Route.InstallmentDetail -> InstallmentDetailScreen(route, state, repo, scope, ui)
                M5Route.Capture -> M5CaptureScreen(state, repo, scope, ui)
                M5Route.Sources -> com.monertia.app.ui.m5.screens.NotificationSources(repo, ui)
                M5Route.Sms -> M5CaptureScreen(state, repo, scope, ui, sms = true)
                M5Route.Diagnostics -> M5DiagnosticsScreen(state, repo, scope, ui)
                M5Route.LedgerHealth -> com.monertia.app.ui.m5.screens.M5LedgerHealthScreen(repo, scope, ui)
                M5Route.Backup -> M5BackupScreen(state, repo, scope, ui)
                M5Route.Appearance -> M5AppearanceScreen(state, repo, scope, ui)
                M5Route.About -> M5AboutScreen(state, repo, scope, ui)
                M5Route.Runway -> M5RunwayScreen(state, repo, scope, ui)
                M5Route.Credit -> M6CreditScreen(state, repo, scope, ui)
                is M5Route.Bills -> com.monertia.app.ui.m5.screens.ProductBillDetailSheet(route.productId, repo, scope, ui, ui.back, route.billId)
                is M5Route.Unbilled -> com.monertia.app.ui.m5.screens.ProductUnbilledSheet(route.productId, repo, scope, ui, ui.back)
                is M5Route.Payments -> com.monertia.app.ui.m5.screens.ProductRepaymentSheet(route.productId, repo, scope, ui, ui.back)
                is M5Route.ProductMore -> com.monertia.app.ui.m5.screens.ProductMoreSheet(route.productId, repo, scope, ui, ui.back)
                is M5Route.Product -> M5ProductScreen(route.productId, state, repo, scope, ui, route.billId, route.periodId)
                is M5Route.TxDetail -> M5DetailScreen(route.txId, state, repo, scope, ui)
                // M6 新页面（原生 Compose，按 design/m6 原型）
                M5Route.Start -> M6StartScreen(state, repo, scope, ui)
                is M5Route.MonthlyPay -> M6MonthlyPayScreen(route.productId, state, repo, scope, ui)
                is M5Route.CreditInstallments -> M6InstallmentsScreen(route.productId, state, repo, scope, ui)
                M5Route.SystemSurfaces -> M5SettingsScreen(state, repo, scope, ui, notifications = true)
                M5Route.RepayTrial -> M6RepayTrialScreen(state, repo, scope, ui)
                is M5Route.FixErrors -> M6FixErrorsScreen(route.productId, state, repo, scope, ui)
                is M5Route.LegacyReview -> M6LegacyReviewScreen(state, repo, scope, ui, route.productId, route.txId)
                M5Route.Receipt, M5Route.Scan -> M6ScanScreen(
                    state, repo, scope, ui, single = route == M5Route.Receipt,
                    session = scans.getOrPut(stack.size) { com.monertia.app.ui.m5.screens.ScanSession() }
                )
                M5Route.Traces -> M5DiagnosticsScreen(state, repo, scope, ui, traces = true)
                is M5Route.ScheduleItem -> com.monertia.app.ui.m5.screens.OccurrenceScreen(state, repo, ui, route)
                M5Route.Calendar -> CalendarEntry(state, repo, ui, standalone = ui.back)
                M5Route.Rules -> com.monertia.app.ui.m5.screens.CalendarRules(state, repo, ui)
                M5Route.Shortcuts -> M13Shortcuts(ui)
                M5Route.FixedCosts, M5Route.Reserve, M5Route.Temporary ->
                    M5PlanScreen(state, repo, scope, ui, route)
            }
        } else if (!state.onboarded) {
            com.monertia.app.ui.m5.screens.FirstAccess(ui, repo) { onBack ->
                M5OnboardingScreen(state, repo, scope, ui, onBack)
            }
        } else {
            when (tab) {
                0 -> {
                    // Hold the background while the sheet closes. The form itself reads live data.
                    val displayed = if (quickAdd != null) remember { state } else state
                    M5HomeScreen(displayed, repo, scope, ui, homeFilled, newEntry)
                }
                1 -> M5LedgerScreen(state, repo, scope, ui)
                2 -> M5PlanScreen(state, repo, scope, ui)
                else -> M5SettingsScreen(state, repo, scope, ui)
            }
        }
        }
        }
        if (route == null && state.onboarded) {
            M5BottomNav(tab = tab, onSelect = { switchTab(it) },
                onAdd = { openQuickAdd(QuickAddRequest(), dock = true) },
                onAddOriginChanged = { addCenter = it })
        }
        M5SheetLayer(sheet)
        M5ToastHost(toastMessage, newEntry != null)
        val qa = quickAdd
        if (qa != null) {
            key("quick-add-$quickAddNonce") {
                M5QuickAddSheet(
                    state = state, repo = repo, scope = scope, ui = ui, request = qa,
                    revealOriginInRoot = addCenter.takeIf { fromDock },
                    onDismiss = { quickAddOpen = false },
                    onSaved = { id ->
                        newEntry = if (qa.editTxId == null) id else null
                        quickAddOpen = false
                        showToast(if (qa.editTxId != null) "已更新记录" else "已记账")
                    }
                )
            }
        }
    }
}

@Composable
private fun M5BottomNav(
    tab: Int,
    onSelect: (Int) -> Unit,
    onAdd: () -> Unit,
    onAddOriginChanged: (Offset) -> Unit
) {
    val c = LocalM5Colors.current
    val mode = LocalM5ControlMotion.current
    val shape = RoundedCornerShape(32.dp)
    Box(
        Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = if (m13CompactViewport()) 6.dp else 15.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            Modifier.padding(horizontal=14.dp).fillMaxWidth().height(70.dp)
                .shadow(
                    elevation = 16.dp, shape = shape, clip = false,
                    ambientColor = if (c.dark) Color(0x66000000) else Color(0x22253369),
                    spotColor = if (c.dark) Color(0x88000000) else Color(0x33253369)
                )
                .clip(shape)
                .background(c.surface)
                .border(1.dp, c.line, shape)
                .padding(horizontal = 6.dp).slidingSelection(tab, mode),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val items = listOf(
                Triple("今天", "home", 0),
                Triple("账本", "ledger", 1),
                Triple("计划", "calendar", 2),
                Triple("设置", "settings", 3)
            )
            // Reserve the center independently from the four destinations.
            items.take(2).forEach { (label, icon, index) ->
                NavItem(label, icon, mode, selected = tab == index, onClick = { onSelect(index) }, modifier = Modifier.weight(1f))
            }
            Box(
                Modifier.width(56.dp).height(56.dp)
                    .onGloballyPositioned { coordinates ->
                        val p = coordinates.positionInRoot()
                        onAddOriginChanged(Offset(
                            p.x + coordinates.size.width / 2f,
                            p.y + coordinates.size.height / 2f
                        ))
                    }
                    .m13DockPress(onAdd),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier.size(56.dp).clip(CircleShape).background(c.brand),
                    contentAlignment = Alignment.Center
                ) {
                    M5Icon("plus", tint = c.onBrand, size = 27.dp, contentDescription = "记一笔")
                }
            }
            items.drop(2).forEach { (label, icon, index) ->
                NavItem(label, icon, mode, selected = tab == index, onClick = { onSelect(index) }, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun NavItem(label: String, icon: String, mode: M5Motion, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val selectedFraction by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(when (mode) {
            M5Motion.FULL -> 260
            M5Motion.SIMPLE -> 140
            M5Motion.STATIC -> 0
        }),
        label = "tabSelection"
    )
    Column(
        modifier.height(58.dp).clip(RoundedCornerShape(24.dp))
            .background(if (mode == M5Motion.FULL) Color.Transparent else c.softSurface.copy(alpha = selectedFraction))
            .semantics { this.selected = selected }.m5Pressable(role = Role.Tab, shape = RoundedCornerShape(24.dp), onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(Modifier.width(42.dp).height(26.dp).clip(RoundedCornerShape(13.dp))
            .graphicsLayer {
                val lift = if (mode == M5Motion.FULL && selected) 4f * selectedFraction * (1f - selectedFraction) else 0f
                translationY = -3.dp.toPx() * lift
            },
            contentAlignment = Alignment.Center) {
            M5Icon(icon, tint = androidx.compose.ui.graphics.lerp(c.muted, c.brand, selectedFraction), size = 22.dp)
        }
        Text(
            label, color = androidx.compose.ui.graphics.lerp(c.muted, c.brand, selectedFraction), fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, modifier = Modifier.padding(top = 1.dp)
        )
    }
}

// ---------------- startup states ----------------

@Composable
private fun M5StartupLoading() {
    // Keep the system starting window until the ledger resolves. Do not paint a second,
    // differently themed splash between the system frame and the first page.
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(view) {
        val observer = view.viewTreeObserver
        val start = android.os.SystemClock.uptimeMillis()
        val gate = android.view.ViewTreeObserver.OnPreDrawListener {
            android.os.SystemClock.uptimeMillis() - start >= 1500L
        }
        observer.addOnPreDrawListener(gate)
        onDispose {
            if (observer.isAlive) observer.removeOnPreDrawListener(gate)
            view.invalidate()
        }
    }
    val background = androidx.compose.ui.res.colorResource(com.monertia.app.R.color.m71_mid)
    Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Image(
            painter = androidx.compose.ui.res.painterResource(
                com.monertia.app.R.drawable.m71_splash),
            contentDescription = "正在打开账本", modifier = Modifier.size(288.dp))
    }
}

@Composable
private fun M5StartupBlocked(message: String, safetyCopyPath: String?, v1Unsupported: Boolean, onExit: () -> Unit) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxSize().background(c.bg).verticalScroll(rememberScrollState()).padding(24.dp).padding(top = m5TopInsetPadding(extra = 0.dp))) {
        Spacer(Modifier.height(28.dp))
        M5Mark(size = 34.dp, tint = c.brand)
        Spacer(Modifier.height(18.dp))
        Text("数据暂时不能直接打开", color = c.ink, fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
        Text(message, color = c.sub, fontSize = 14.sp, lineHeight = 22.sp, modifier = Modifier.padding(top = 12.dp))
        M5CardBlock {
            Text("已为你保留", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("原数据库文件没有被删除或改写。", color = c.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            if (!safetyCopyPath.isNullOrBlank()) {
                Text("升级前安全副本：$safetyCopyPath", color = c.muted, fontSize = 11.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 8.dp))
            }
            if (v1Unsupported) {
                Text("后续版本会支持这类旧数据的升级；现在请先保留数据并退出，或联系支持人员。", color = c.warning, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 10.dp))
            }
        }
        Spacer(Modifier.height(18.dp))
        M5Button("保留数据并退出", onClick = onExit, kind = M5ButtonKind.SECONDARY)
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun M5StartupError(message: String, onRestore: () -> Unit, onExit: () -> Unit) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().background(c.bg).verticalScroll(rememberScrollState()).padding(24.dp).padding(top = m5TopInsetPadding(extra = 0.dp))) {
        Spacer(Modifier.height(28.dp))
        M5Mark(size = 34.dp, tint = c.brand)
        Spacer(Modifier.height(18.dp))
        Text("打开数据时遇到问题", color = c.ink, fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
        Text(message, color = c.sub, fontSize = 14.sp, lineHeight = 22.sp, modifier = Modifier.padding(top = 12.dp))
        Text("你的原数据与升级前安全副本仍在。可先尝试从安全副本恢复；恢复只用于迁移失败后的回退。", color = c.sub, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 10.dp))
        Spacer(Modifier.height(20.dp))
        M5Button("从升级前副本恢复", onClick = {
            val ok = AppGraph.restoreAndRetry(context)
            if (!ok) Toast.makeText(context, "恢复未完成，请保留数据并退出，稍后重试", Toast.LENGTH_LONG).show()
        })
        Spacer(Modifier.height(8.dp))
        M5Button("保留数据并退出", onClick = onExit, kind = M5ButtonKind.OUTLINE)
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun M5CardBlock(content: @Composable () -> Unit) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().padding(top = 18.dp).clip(RoundedCornerShape(18.dp)).background(c.surface).border(1.dp, c.line, RoundedCornerShape(18.dp)).padding(16.dp)) {
        content()
    }
}
