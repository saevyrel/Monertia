package com.monertia.app.ui.m5

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.app.ui.m5.theme.M5Prefs
import kotlinx.coroutines.CoroutineScope

sealed interface M5Route {
    data object Receipt : M5Route
    data object Calendar : M5Route
    data object Rules : M5Route
    data class ScheduleItem(val ruleId: String, val original: java.time.LocalDate) : M5Route
    data object Traces : M5Route
    data object Shortcuts : M5Route
    data object FixedCosts : M5Route
    data object Reserve : M5Route
    data object Temporary : M5Route

    data object Inbox : M5Route
    data class InboxItem(val pendingId: Long) : M5Route
    data object RecoverNotifications : M5Route
    data object Accounts : M5Route
    data object Reconcile : M5Route
    data class AccountDetail(val accountId: Long) : M5Route
    data object Habits : M5Route
    class Stats(val view: com.monertia.app.ui.m5.screens.StatsView) : M5Route
    data object Import : M5Route
    data object Cycles : M5Route
    data object Installments : M5Route
    data class InstallmentMonths(val productId: Long) : M5Route
    data class InstallmentDetail(val productId: Long, val planId: Long, val periodId: Long? = null) : M5Route
    data object Capture : M5Route
    data object Sources : M5Route
    data object Sms : M5Route
    data object Diagnostics : M5Route
    data object LedgerHealth : M5Route
    data object Backup : M5Route
    data object Appearance : M5Route
    data object About : M5Route
    data object Runway : M5Route
    data object Credit : M5Route
    data class Product(val productId: Long, val billId: Long? = null, val periodId: Long? = null) : M5Route {
        init { require(billId == null || periodId == null) }
    }
    data class Bills(val productId: Long, val billId: Long? = null) : M5Route
    data class Unbilled(val productId: Long) : M5Route
    data class Payments(val productId: Long) : M5Route
    data class ProductMore(val productId: Long) : M5Route
    data class TxDetail(val txId: Long) : M5Route
    // ---- M6 新增页面（原生 Compose，按 design/m6 原型实现） ----
    /** 快速开始 / 重新设置资金与天数（支持跳过初始化直接记账）。 */
    data object Start : M5Route
    /** 普通月付规则与本期应还（花呗/美团月付/自定义等）。 */
    data class MonthlyPay(val productId: Long) : M5Route
    /** 在还分期（白条等）：计划、未来账单、补录与逐月修正。 */
    data class CreditInstallments(val productId: Long) : M5Route
    /** 纠正错账：取消分期保留消费 / 记重了撤销整笔 / 改为已有欠款明细。 */
    data class FixErrors(val productId: Long? = null) : M5Route
    /** 还款试算（独立试算 + 真实还款入口）。 */
    data object RepayTrial : M5Route
    /** 截图导入：本地 OCR、按年月合并、验算、预览与撤销。 */
    data object Scan : M5Route
    /** 通知、桌面组件与应用图标预览（含隐私状态）。 */
    data object SystemSurfaces : M5Route
    /** 旧账核对：先备份、差异清单、逐项确认与撤回。 */
    data class LegacyReview(val productId: Long? = null, val txId: Long? = null) : M5Route
}

data class QuickAddRequest(
    val editTxId: Long? = null,
    val pendingId: Long? = null,
    val prefillAccountId: Long? = null,
    val prefillAmountCents: Long? = null
)

class M5SheetController {
    internal var title by mutableStateOf<String?>(null)
        private set
    internal var content by mutableStateOf<(@Composable (close: () -> Unit) -> Unit)?>(null)
        private set

    internal var fullHeight by mutableStateOf(false)
        private set

    internal var ownsHeader by mutableStateOf(false)
        private set

    /** Keeps the sheet composed during its exit flight. */
    internal var closing by mutableStateOf(false)
        private set

    /** For multi-step screens that own back navigation and preserve the draft at the root. */
    fun showScene(title: String, content: @Composable (close: () -> Unit) -> Unit) {
        showForm(title, content)
        ownsHeader = true
    }

    fun showForm(title: String, content: @Composable (close: () -> Unit) -> Unit) {
        ownsHeader = false
        closing = false
        fullHeight = true
        this.title = title
        this.content = content
    }

    fun showPage(title: String, content: @Composable (close: () -> Unit) -> Unit) = showForm(title) { close ->
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp).padding(bottom = 18.dp)) { content(close) }
    }

    fun show(title: String, content: @Composable (close: () -> Unit) -> Unit) {
        ownsHeader = false
        closing = false
        fullHeight = false
        this.title = title
        this.content = content
    }

    fun close() {
        if (title != null && content != null) closing = true
    }

    internal fun finishClose(content: (@Composable (close: () -> Unit) -> Unit)?) {
        if (this.content !== content) return
        title = null
        this.content = null
        closing = false
    }
}

class M5Ui(
    val sheet: M5SheetController,
    val toast: (String) -> Unit,
    val go: (M5Route) -> Unit,
    val back: () -> Unit,
    val switchTab: (Int) -> Unit,
    val openQuickAdd: (QuickAddRequest) -> Unit,
    val onOpenListenerSettings: () -> Unit,
    val onOpenBatterySettings: () -> Unit
) {
    internal var calendarFocus by mutableStateOf<java.time.LocalDate?>(null)

    /** Cross-screen ledger filter request (e.g. Product → 还款记录). Consumed by M5LedgerScreen. */
    var ledgerFilterRequest by mutableStateOf<String?>(null)
        private set

    fun openLedgerFilter(filterKey: String) {
        ledgerFilterRequest = filterKey
        switchTab(1)
    }

    fun consumeLedgerFilter(): String? {
        val v = ledgerFilterRequest
        ledgerFilterRequest = null
        return v
    }
}

@Composable
fun M5SheetLayer(controller: M5SheetController) {
    val c = LocalM5Colors.current
    val title = controller.title
    val content = controller.content
    val motion = rememberM6MotionEnv().activeMode()
    BackHandler(enabled = title != null) { controller.close() }
    if (title == null || content == null) return
    // A save may finish after another sheet has replaced this one.
    val close = { if (controller.content === content) controller.close() }
    key(title, content) {
        val travel = remember { Animatable(if (motion == M5Motion.STATIC) 1f else 0f) }
        val full = controller.fullHeight
        val closing = controller.closing
        LaunchedEffect(motion, closing) {
            val target = if (closing) 0f else 1f
            val duration = when {
                motion == M5Motion.STATIC -> 0
                motion == M5Motion.SIMPLE -> if (closing) 110 else 140
                closing -> if (full) 195 else 230
                full -> 195
                else -> 230
            }
            if (duration == 0) travel.snapTo(target)
            else travel.animateTo(target, tween(duration, easing = pageEase))
            if (closing) controller.finishClose(content)
        }
        Box(Modifier.fillMaxSize().semantics { paneTitle = title }) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = travel.value }
                .background(if (full) androidx.compose.ui.graphics.lerp(c.bg, c.ink,.08f) else c.scrim)
                .pointerInput(title) { detectTapGestures { close() } })
            val shell = Modifier.align(Alignment.BottomCenter)
                .padding(top = m5TopInsetPadding(if (full) 12.dp else 6.dp))
                .then(if (full) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                .graphicsLayer {
                    alpha = travel.value
                    if (motion == M5Motion.FULL) translationY = (1 - travel.value) * (if (full) 28.dp else 54.dp).toPx()
                }
                .clip(RoundedCornerShape(topStart = 27.dp, topEnd = 27.dp))
                .background(if (full) c.bg else c.surface)
                // Own the entire sheet hit area. Blank rows and the title must not fall through
                // to the dismissible scrim; children retain their normal click and scroll gestures.
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                .imePadding()
            Column(shell) {
                if (!controller.ownsHeader) M13SheetHeader(title, close)
                if (full) content(close)
                else Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp).padding(bottom = 18.dp)) { content(close) }
            }
            // Do not let a second tap reach a saving form while its exit flight
            // is still visible. The transparent sibling remains above the sheet
            // only for the short closing interval.
            if (closing) {
                Box(Modifier.fillMaxSize().pointerInput("sheet-closing") {
                    detectTapGestures { }
                })
            }
        }
    }
}

@Composable
internal fun M13SheetHeader(title: String, close: () -> Unit, trailing: String? = null) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Box(Modifier.align(Alignment.CenterHorizontally).width(36.dp).height(4.dp).clip(RoundedCornerShape(8.dp)).background(c.line))
        Row(Modifier.fillMaxWidth().heightIn(min = 57.dp).padding(horizontal = 15.dp), verticalAlignment = Alignment.CenterVertically) {
            M5IconButton("close", close, tint = c.brand, background = c.softSurface, contentDescription = "关闭")
            Text(title, Modifier.weight(1f).padding(start = 7.dp), color = c.ink, fontSize = 21.sp,
                fontWeight = FontWeight.Bold, lineHeight = 27.sp)
            if (trailing != null) Text(trailing, color = c.sub, fontSize = 13.sp)
        }
    }
}

@Composable
fun M5ToastHost(message: String?, saved: Boolean = false) {
    val mode = rememberM6MotionEnv().activeMode()
    val duration = if (mode == com.monertia.app.ui.m5.theme.M5Motion.STATIC) 0 else 140
    val c = LocalM5Colors.current
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn(tween(duration)),
        exit = fadeOut(tween(duration)),
        modifier = Modifier.fillMaxSize()
    ) {
        Box(Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = 100.dp), contentAlignment = Alignment.BottomCenter) {
            androidx.compose.foundation.layout.Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(7.dp),
                modifier = Modifier.padding(horizontal = 24.dp).clip(RoundedCornerShape(22.dp)).background(c.brand).padding(horizontal = 16.dp, vertical = 11.dp)
            ) {
                if (saved && mode == com.monertia.app.ui.m5.theme.M5Motion.FULL) SuccessTick(c.onBrand)
                Text(message.orEmpty(), color = c.onBrand, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
