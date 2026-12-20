package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalDensity
import com.monertia.app.ui.m5.theme.M5Motion
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.budget.ForwardBudget.Mode
import com.monertia.core.budget.ForwardBudget.Settings
import com.monertia.core.budget.ForwardBudget.Pressure
import com.monertia.core.budget.ForwardBudget.Result
import com.monertia.core.model.Money
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun showBudgetModes(ui: M5Ui, repo: MonertiaRepository, trialTarget: Long? = null) {
    ui.sheet.showScene("预算模式") { close -> ModePicker(repo,ui,close,trialTarget) }
}

@Composable
internal fun BudgetOutlook(p: Result, end: Long? = null, calendar: (() -> Unit)? = null) {
    val c = LocalM5Colors.current
        fun gap(risk: Pressure) = if (risk.gap > 0) "缺 " + M5Format.yuan(risk.gap) else "可覆盖"
    fun date(day: Long) = LocalDate.ofEpochDay(day).let { "${it.monthValue}/${it.dayOfMonth}" }
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().m13Ticket().padding(18.dp)) {
            Text(p.settings.mode.title + " · 下期已知待付",color = c.sub,fontSize = 13.sp)
            M13Amount(M5Format.yuan(p.nextBills),Modifier.fillMaxWidth().padding(vertical=6.dp), color = c.ink)
            Text(if (end == null) "下期至 " + LocalDate.ofEpochDay(p.nextEnd) else date(end+1) + " – " + date(p.nextEnd),
                color = c.ink,fontSize = 15.sp)
        }
        M13Section("到账情景")
        M13Group {
            listOf("按时到账" to p.living,"晚 3 天" to p.late3, "晚 7 天" to p.late7,
                "未到账" to p.missing).forEachIndexed { i,(label,risk) ->
                M13Fact(label,gap(risk),risk.firstDay?.let { date(it) + " 首次缺口" }.orEmpty(),first=i==0,
                    color=if (risk.gap > 0) c.warning else c.ink)
            }
        }
        Spacer(Modifier.height(12.dp))
        M13Group {
            M13Fact("预计收入",M5Format.yuan(p.expectedIncome),first=true)
            M13Fact("每日目标",M5Format.yuan(p.target))
            M13Fact("只算必付款",gap(p.hard),p.hard.firstDay?.let { date(it) + " 首次缺口" }.orEmpty(),
                color=if (p.hard.gap > 0) c.warning else c.ink)
        }
        if (calendar != null) M13Row("calendar","查看资金日历",first=true,onClick=calendar)
        Text("按本期天数推算，同日先付后收。缺口取期间最大值。" +
            if (p.settings.mode == Mode.FULL) "固定计划计至 " + date(p.fullEnd) + "，信用欠款计至结清。" else "",
            color=c.sub, fontSize=12.5.sp, lineHeight=19.sp, modifier=Modifier.padding(6.dp))
    }
}

internal fun showPressure(ui: M5Ui, repo: MonertiaRepository, p: Result, end: Long?) {
    ui.sheet.showScene("下期压力") { close ->
        Column(Modifier.fillMaxSize()) {
            M13SheetHeader("下期压力",close)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp)) {
                BudgetOutlook(p,end) { close(); ui.go(M5Route.Calendar) }
            }
            M13Footer { M13FooterAction("试算调整") { showBudgetModes(ui,repo) } }
        }
    }
}

@Composable
private fun ModePicker(repo: MonertiaRepository, ui: M5Ui, close: () -> Unit, trialTarget: Long?) {
    val c = LocalM5Colors.current
    val scope = rememberCoroutineScope()
    val state by repo.dashboard.collectAsState()
    val old = remember { state.preferences.settings }
    val original = remember { old ?: Settings() }
    val cycle = remember { state.cycle?.takeIf { (state.budget?.daysLeft ?: 0) > 0 } }
    val today = remember { state.budget?.epochDay ?: LocalDate.now().toEpochDay() }
    var days by remember { mutableStateOf(cycle?.let { (it.endEpochDay-today+1).toString() }.orEmpty()) }
    var mode by remember { mutableStateOf(original.mode) }
    fun money(n: Long?) = n?.let { Money.formatPlain(it) }.orEmpty()
    var protection by remember { mutableStateOf(money(original.protection)) }
    var floor by remember { mutableStateOf(money(original.floor)) }
    var target by remember { mutableStateOf(money(trialTarget ?: original.target)) }
    var limit by remember { mutableStateOf(money(original.cycleLimit.takeIf { original.limitCycle == cycle?.id })) }
    var spread by remember { mutableStateOf(original.spreadFull) }
    var advanced by remember { mutableStateOf(trialTarget!=null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun parse(s: String): Long? = if (s.isBlank()) null else requireNotNull(Money.parseYuan(s)) { "请输入有效金额，最多两位小数" }
    val end = days.toIntOrNull()?.takeIf { it in 1..3660 }?.let { today + it - 1 }
    val attempt = runCatching {
        require(!state.preferences.damaged) { "设置损坏，请先核对备份" }
        require(cycle == null || end != null) { "剩余天数应为 1 至 3660 天" }
        val cap = parse(limit)
        Settings(mode,parse(protection) ?: 0,parse(floor) ?: 0,parse(target),cap,cycle?.id?.takeIf { cap != null },spread)
    }
    val settings = attempt.getOrNull()
    val key = settings?.copy(mode = Mode.CYCLE)
    var results by remember(key,end,state.loadedAt) { mutableStateOf<List<Result>>(emptyList()) }
    LaunchedEffect(key,end,state.loadedAt) {
        error = null
        if (key != null && cycle != null) {
            delay(150)
            try { results = repo.previewModes(key,end = end) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "试算失败" }
        }
    }
    val selected = results.find { it.settings.mode == mode }
    var outlook by remember { mutableStateOf<Result?>(null) }
    val scroll = rememberScrollState()
    val p = outlook
    if (p != null) {
        BackHandler { outlook = null }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(15.dp,8.dp), verticalAlignment=Alignment.CenterVertically) {
                M5IconButton("arrow",{ outlook = null },contentDescription = "返回预算模式")
                Text("下期压力",Modifier.padding(start=6.dp),color=c.ink,fontSize=21.sp,fontWeight=FontWeight.Bold)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp)) {
                BudgetOutlook(p,end)
            }
            M13Footer { M13FooterAction("试算调整") { outlook = null } }
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        M13SheetHeader("预算模式",close)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)
            .padding(horizontal=18.dp).padding(bottom=18.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
            Text(if (cycle == null) "设置资金周期后可试算" else "今天剩余", Modifier.weight(1f),
                color=c.ink,fontSize=16.sp,fontWeight=FontWeight.Bold)
            if (selected != null) M5Link("下期压力", { outlook = selected })
        }
        Mode.entries.forEach { choice ->
            val result = results.find { it.settings.mode == choice }
            val active = mode == choice
            val selectionMotion = LocalM5ControlMotion.current
            val activeFraction by animateFloatAsState(
                if (active) 1f else 0f,
                tween(when (selectionMotion) {
                    M5Motion.FULL -> 240
                    M5Motion.SIMPLE -> 130
                    M5Motion.STATIC -> 0
                }, easing = pressEase),
                label = "budgetModeSelection"
            )
            val option = Modifier
                .background(lerp(c.surface, lerp(c.surface, c.glow, .25f), activeFraction))
                .border(1.dp, c.brand.copy(alpha = .12f + .88f * activeFraction), M13Style.paper)
                .then(if (selectionMotion == M5Motion.FULL) Modifier.graphicsLayer {
                    val rebound = activeFraction * (1f - activeFraction)
                    translationY = -1.5.dp.toPx() * rebound
                    scaleX = 1f + .008f * rebound
                    scaleY = scaleX
                } else Modifier)
            Row(Modifier.fillMaxWidth().clip(M13Style.paper).then(option)
                .semantics { this.selected = active }.m5Pressable(!busy, role = Role.RadioButton, shape = M13Style.paper) { mode = choice }
                .heightIn(min=if (m13CompactViewport()) 74.dp else 80.dp).padding(horizontal=17.dp,vertical=13.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.padding(top=2.dp).size(21.dp).clip(CircleShape)
                    .background(if (active) c.brand else Color.Transparent)
                    .border(1.dp,if (active) c.brand else c.sub,CircleShape),contentAlignment=Alignment.Center) {
                    if (active) M5Icon("check",c.onBrand,15.dp)
                }
                Column(Modifier.weight(1f)) {
                    val label = choice.title
                    val amount = result?.let { m6SignedYuan(it.remaining) }.orEmpty()
                    if (LocalDensity.current.fontScale > 1.22f || amount.length > 12) {
                        Text(label, color=c.ink,fontWeight=FontWeight.Bold,fontSize=16.sp)
                        if (result != null) M13Amount(amount,Modifier.fillMaxWidth(),20f,fractional=false)
                    } else Row(verticalAlignment=Alignment.CenterVertically) {
                        Text(label,Modifier.weight(1f),color=c.ink,fontWeight=FontWeight.Bold,fontSize=16.sp)
                        Text(amount, color=c.brand, fontWeight=FontWeight.Bold,fontSize=20.sp)
                    }
                    Text(when (choice) {
                        Mode.CYCLE -> "扣除本期必付，按天均分"
                        Mode.BALANCED -> "兼顾下期，分摊必要支出"
                        Mode.FULL -> "预留未来支出，不抵扣预计收入"
                    },color=c.sub,fontSize=13.sp,lineHeight=19.sp,modifier=Modifier.padding(top=4.dp))
                }
            }
        }
        if (selected != null) {
            Column(Modifier.fillMaxWidth().m13Paper(false).padding(16.dp)) {
                M13Pair("跨期另留",M5Format.yuan(selected.extra),"今日承担",m6SignedYuan(selected.charge.today))
                if (selected.available < 0) Text("当前预留还差 " + M5Format.yuan(Math.negateExact(selected.available)),
                    color=c.warning,fontSize=13.sp,modifier=Modifier.padding(top=8.dp))
                if (selected.charge.later > 0 || selected.charge.past > 0) {
                    M5Divider(Modifier.padding(vertical=10.dp))
                    Text("必要支出已分至过去 " + M5Format.yuan(selected.charge.past) +
                        "，后续承担 " + M5Format.yuan(selected.charge.later),color=c.sub,fontSize=13.sp,lineHeight=19.sp)
                }
            }
        }
        M13Group {
            val rowShape = RoundedCornerShape(12.dp)
            Row(Modifier.fillMaxWidth().heightIn(min=52.dp).clip(rowShape).m5Pressable(shape = rowShape) { advanced = !advanced },
                verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                M5Icon("layers",size=19.dp)
                Text("周期与生活目标",Modifier.weight(1f),color=c.brand,fontSize=15.sp,fontWeight=FontWeight.Bold)
                M5Icon("down",c.brand,18.dp)
            }
        }
        if (advanced) {
            if (cycle != null) {
                M5Input(limit,{ limit = it },"本期总预算（元，可空）","不超过实际可用资金",keyboardType = KeyboardType.Decimal)
                Text("含本期已付现金、还款及待付固定和信用款。只限本周期，不改账户余额。",color = c.muted,fontSize = 12.sp)
                M5Input(days,{ days = it },"剩余天数（含今天）",keyboardType = KeyboardType.Number)
            }
            M5Input(protection,{ protection = it },"额外保护金（元）","不含已设应急金",keyboardType = KeyboardType.Decimal)
            M5Input(floor,{ floor = it },"均衡 · 每日生活底线（元）",keyboardType = KeyboardType.Decimal)
            M5Input(target,{ target = it },"下期每日目标（元，可空）","有预计收入时参考本期日均",keyboardType = KeyboardType.Decimal)
            Text("均衡优先照顾本期底线。通常尽量将降幅控制在两成内，必要还款和基本生活缺口可能使降幅更大。无预计收入且未设目标时按底线测算。",color = c.sub,fontSize = 12.sp)
            M5SwitchRow("全面预留也分摊必要支出","关闭时与周期模式一样，当天承担全额",spread,{ spread = it })
        }
        }
        val ready = !busy && settings != null && (cycle == null || selected != null)
        M13Footer {
            (attempt.exceptionOrNull()?.message ?: error)?.let { Text(it,color=c.warning,fontSize=13.sp) }
            M13FooterAction(if (!ready && settings != null && error == null) "正在试算" else "保存模式", ready, busy) {
                if (settings != null && !busy) {
                    busy = true
                    scope.launch {
                        try {
                            repo.saveBudgetSettings(settings,old,cycle,end)
                            ui.toast("已切换至" + mode.title + "模式")
                            close()
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "保存失败" }
                        finally { busy = false }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeModeMenu(
    state: DashboardState, repo: MonertiaRepository, ui: M5Ui, motion: M5Motion, modifier: Modifier,
    onMenuOpen: () -> Unit = {}, foldCue: @Composable BoxScope.() -> Unit = {}
) {
    val c = LocalM5Colors.current
    val scope = rememberCoroutineScope()
    val current = state.preferences.settings
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val squash = remember { Animatable(0f) }
    val elastic = motion == M5Motion.FULL
    var pulse by remember { mutableIntStateOf(0) }
    var released by remember { mutableIntStateOf(0) }
    LaunchedEffect(pressed,pulse,elastic) {
        when {
            !elastic -> squash.snapTo(0f)
            pressed -> squash.animateTo(1f,spring(dampingRatio = .85f, stiffness = 1150f))
            else -> {
                // A short tap can end within one frame. Give it the same small release impulse.
                if (pulse != released && squash.value < .72f) squash.snapTo(.72f)
                released = pulse
                squash.animateTo(0f,spring(dampingRatio = .38f, stiffness = 585f))
            }
        }
    }
    var open by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val logoFocus = remember { FocusRequester() }
    var returnFocus by remember { mutableStateOf(false) }
    fun closeMenu() {
        if (!open || closing) return
        closing = true
    }
    LaunchedEffect(closing, elastic) {
        if (!closing) return@LaunchedEffect
        delay(if (elastic) 110L else 0L)
        open = false
        closing = false
    }
    LaunchedEffect(open, saving) {
        if (open) returnFocus = true
        else if (returnFocus && !saving) {
            logoFocus.requestFocus()
            returnFocus = false
        }
    }
    BoxWithConstraints(modifier) {
        val width = maxWidth
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.heightIn(min = 48.dp).widthIn(max = (width - 82.dp).coerceAtLeast(98.dp))
            .focusRequester(logoFocus).clickable(
            interactionSource = interactions, indication = null,
            enabled = !saving && !closing, onClickLabel = "切换预算模式", role = androidx.compose.ui.semantics.Role.Button,
            onClick = {
                if (elastic) pulse++
                onMenuOpen()
                open = true
                closing = false
            }
        ), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.graphicsLayer {
                val compression = if (elastic) squash.value.coerceIn(-.45f,1f) else 0f
                scaleX = 1f + .12f * compression
                scaleY = 1f - .18f * compression
            }) { M5Logo(size = 27.dp, color = c.heroInk) }
            if (!open) Text(current?.mode?.title ?: "预算模式",
                modifier = Modifier.padding(start = 8.dp).background(c.surface.copy(alpha=.55f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                color = c.heroInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { if (!open) foldCue() }
        }
        if (open) {
            val centered = remember { object : androidx.compose.ui.window.PopupPositionProvider {
                override fun calculatePosition(anchorBounds: androidx.compose.ui.unit.IntRect,
                    windowSize: androidx.compose.ui.unit.IntSize,layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                    popupContentSize: androidx.compose.ui.unit.IntSize) = androidx.compose.ui.unit.IntOffset(
                    (windowSize.width-popupContentSize.width)/2,
                    (anchorBounds.center.y-popupContentSize.height/2).coerceAtLeast(0))
            } }
            Popup(popupPositionProvider=centered,
                onDismissRequest = { closeMenu() },
                properties = PopupProperties(focusable = true)
            ) {
                val capsule = RoundedCornerShape(50)
                val reveal = remember { Animatable(if (elastic) 0f else 1f) }
                LaunchedEffect(elastic, closing) {
                    if (!elastic) reveal.snapTo(1f)
                    else reveal.animateTo(
                        if (closing) 0f else 1f,
                        tween(if (closing) 110 else 155, easing = FastOutSlowInEasing)
                    )
                }
                Row(Modifier.width((width - 56.dp).coerceIn(186.dp,239.dp))
                    .graphicsLayer {
                        alpha = if (elastic) reveal.value else 1f
                        scaleX = if (elastic) .94f + .06f * reveal.value else 1f
                        scaleY = scaleX
                    }
                    .padding(3.dp).shadow(3.dp,capsule).background(c.surface.copy(alpha = .97f),capsule)
                    .padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (choice in Mode.entries) {
                        val active = choice == current?.mode
                        val activeFraction by animateFloatAsState(
                            if (active) 1f else 0f,
                            tween(when (motion) {
                                M5Motion.FULL -> 210
                                M5Motion.SIMPLE -> 120
                                M5Motion.STATIC -> 0
                            }, easing = pressEase),
                            label = "homeModeOption"
                        )
                        Box(Modifier.weight(if (choice == Mode.FULL) 1.55f else 1f)
                            .heightIn(min = 48.dp).semantics { selected = active }
                            .clip(capsule).m5Pressable(enabled = !saving && !closing, role = Role.RadioButton, shape = capsule) {
                                if (!saving && !closing) {
                                    val shouldSwitch = !active
                                    closeMenu()
                                    if (shouldSwitch) {
                                        saving = true
                                        scope.launch {
                                            try { repo.switchBudgetMode(choice,current) }
                                            catch (e: CancellationException) { throw e }
                                            catch (e: Exception) { ui.toast(e.message ?: "切换失败，请重试") }
                                            finally { saving = false }
                                        }
                                    }
                                }
                            },contentAlignment = Alignment.Center) {
                            val optionTextMotion = if (motion == M5Motion.FULL) Modifier.graphicsLayer {
                                val rebound = activeFraction * (1f - activeFraction)
                                translationY = -1.5.dp.toPx() * rebound
                            } else Modifier
                            Text(choice.title,modifier = Modifier.fillMaxWidth().then(optionTextMotion)
                                .background(lerp(androidx.compose.ui.graphics.Color.Transparent, c.heroInk, activeFraction),capsule)
                                .padding(vertical = 9.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                color = lerp(c.ink, c.onBrand, activeFraction),
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                fontSize = if (width < 243.dp) 12.sp else 13.sp)
                        }
                    }
                }
            }
        }
    }
}
