package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.foldAmount
import com.monertia.app.ui.m5.FoldCue
import com.monertia.app.ui.m5.activeMode
import com.monertia.app.ui.m5.m6SignedYuan
import com.monertia.app.ui.m5.theme.M5Motion
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import com.monertia.app.service.ReconnectReview
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.ui.m5.M5CatIcon
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5Logo
import com.monertia.app.ui.m5.M5Mark
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5Tag
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.M6BadgeStyle
import com.monertia.app.ui.m5.rememberHomePull
import com.monertia.app.ui.m5.pullBackground
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.fillMaxSize
import com.monertia.app.ui.m5.M6ProgressBar
import com.monertia.app.ui.m5.M6RecordGroup
import com.monertia.app.ui.m5.M6RecordKind
import com.monertia.app.ui.m5.M6RecordTone
import com.monertia.app.ui.m5.M6RepayDestination
import com.monertia.app.ui.m5.M6RepaymentRow
import com.monertia.app.ui.m5.M6TxRow
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.m5TopInsetPadding
import com.monertia.app.ui.m5.m6AmountFontSp
import com.monertia.app.ui.m5.m6AmountLineHeightSp
import com.monertia.app.ui.m5.m6HomeVisual
import com.monertia.app.ui.m5.m6RepaymentRows
import com.monertia.app.ui.m5.m6TodayRecordGroups
import com.monertia.app.ui.m5.toTarget
import com.monertia.app.ui.m5.rememberM6BudgetAnimation
import com.monertia.app.ui.m5.rememberM6MotionEnv
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.TxType
import com.monertia.core.insights.Span
import com.monertia.core.insights.Window
import java.time.LocalDate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.CoroutineScope

/**
 * Monertia M6 今日页（按 design/m6/home.png + index.html 的 home 实现）。
 *
 * 结构：青柠→薄荷渐变 hero（wordmark + 收件箱、今天还能花/今天已超出/今天已花、大金额、进度条、已花/参考额度、
 * 剩余可用资金玻璃卡）→ 还款安排（花呗月付/白条分期/其它有规则产品，管理信用）→ 今天的记录（全部）。
 *
 * - 金额、今日消费、参考额度、剩余可用资金全部来自 `BudgetSnapshot.m6*`（引擎口径），本页只做展示投影
 *  （见 M6HomeModel）；负额度/缺口显示“今天已超出 ¥缺口”，不显示为“还能花”。
 * - 跳过预算（未设置周期/周期已结束）显示“今天已花”+ 今日消费 + “设置参考额度”入口 + 记录/已知账单，不阻断记账。
 * - 估算/资料不完整时展示“按已知支出估算”提示与范围说明；未知不显示成已确认的 0。
 * - 覆盖范围行“应还预留范围：未来 N 天 · 至 X 月 X 日 ›”始终展示（跳过预算/周期结束除外），点按进计划调整；
 *   窗口外更晚到期的应还以“更晚到期的 ¥x 未计入”小字说明（金额全部来自引擎字段，不在页面重算）。
 * - 今天的记录先按冲销关系折叠再取前 3 组（见 [m6TodayRecordGroups]）：同日撤销还款折叠为一行“已撤销还款 ¥0.00”，
 *   跨日撤销只显示一行“撤销还款 +¥100.00”，不再出现两行 −¥100。
 * - 动效：金额与进度同一 fraction 同步缓动（完整 480ms / 简化 150ms 短淡入 / 静态直接切换），
 *   遵循系统减少动态与生命周期；页面离开组合/后台即停止，不空转。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun M5HomeScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    homeFilled: androidx.compose.runtime.MutableState<Boolean>,
    newEntry: Long? = null
) {
    val c = LocalM5Colors.current
    val today = state.calendar?.today?.toEpochDay() ?: M5Format.epochDay()
    // 纯展示投影：每次重组即时重算（退款/撤销/补录/改预算立刻反映），不复用旧值。
    val visual = m6HomeVisual(state, today)
    val end = state.budget?.m6WindowEndEpochDay?.takeIf { it >= today } ?: (today + (state.credit?.hDays ?: 0))
    val rows = remember(state.credit, today, end) { homeDueRows(state.credit, today, end) }
    val other = remember(state.credit, today, rows) {
        val shown = rows.take(3).map { it.productId }.toSet()
        m6RepaymentRows(state.credit, today).filterNot { it.productId in shown }
    }
    val recordGroups = remember(state.recentTransactions, today) {
        m6TodayRecordGroups(state.recentTransactions, today).take(3)
    }
    val compact = m13CompactViewport()
    val accounts = remember(state.accounts) { state.accounts.associate { it.id to it.name } }
    val recent = remember(state.calendar,recordGroups) {
        val ids = recordGroups.map { it.txId }.toSet()
        state.calendar?.transactions.orEmpty().filter { it.id in ids }.associateBy { it.id }
    }
    val pending = state.pending
    val pendingCount = pending.size

    // 动效环境：用户档位 + 系统减少动态 + 生命周期；完整模式支持下拉铺色。
    val env = rememberM6MotionEnv()
    val pull = rememberHomePull(homeFilled)
    val scroll = rememberScrollState()
    val frame = rememberM6BudgetAnimation(visual.toTarget(), env)
    val amountText = visual.amountText
    val mode = env.activeMode()

    CompositionLocalProvider(LocalOverscrollConfiguration provides null) {
    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxSize().background(c.bg).pullBackground(pull, scroll, env)
            .navigationBarsPadding().padding(bottom = 80.dp).verticalScroll(scroll).padding(bottom = 22.dp)
    ) {
        Box(Modifier.fillMaxWidth().onSizeChanged { pull.hero = it.height }) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val fontScale = LocalDensity.current.fontScale
                // hero 水平留白 20dp（390dp 基准）；可用宽度扣除两侧留白。
                val contentWidthDp = (maxWidth.value - 40f).coerceAtLeast(160f)
                Column(
                    Modifier.fillMaxWidth().padding(top = m5TopInsetPadding(extra = 6.dp))
                        .padding(horizontal = 20.dp).padding(bottom = if (compact) 16.dp else 20.dp)
                ) {
                    // 品牌 wordmark + 收件箱圆形按钮（待确认提示）
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        HomeModeMenu(state, repo, ui, mode, Modifier.weight(1f),
                            onMenuOpen = { pull.cancelTransient() }) { FoldCue(pull) }
                        M6InboxButton(pendingCount = pendingCount, onClick = { ui.go(M5Route.Inbox) })
                    }
                    Spacer(Modifier.height(if (compact) 15.dp else 20.dp))

                    // 标题 + 日期（窄屏/大字体自动改为两行，避免挤压或溢出）
                    val titleColor = if (visual.over) c.overInk else c.heroInk
                    val compactTitle = contentWidthDp < 300f || fontScale >= 1.3f
                    if (compactTitle) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(
                                visual.title, color = titleColor, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                visual.dateText.replace("日 周","日 · 周"), color = c.heroInk, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 3.dp)
                            )
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                visual.title, color = titleColor, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                visual.dateText.replace("日 周","日 · 周"), color = c.heroInk, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                lineHeight = 16.sp, maxLines = 1
                            )
                        }
                    }

                    // 大金额：按可用宽度/字符数/字体缩放自适应字号，长金额与放大字体都不溢出；负缺口显示正数缺口。
                    Spacer(Modifier.height(2.dp))
                    BoxWithConstraints(Modifier.fillMaxWidth().foldAmount(pull,scroll,mode)) {
                        val sizeSp = m6AmountFontSp(amountText, maxWidth.value, fontScale)
                        @Composable
                        fun Amount(value: String, offset: Float) {
                        Text(
                            value,
                            color = if (visual.over) c.overInk else c.heroInk,
                            fontSize = sizeSp.sp,
                            lineHeight = m6AmountLineHeightSp(sizeSp).sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.04f * sizeSp).sp,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.alpha(frame.alpha).graphicsLayer { translationY = offset * size.height }
                        )
                        }
                        Box(Modifier.clipToBounds()) {
                            if (mode == M5Motion.FULL && frame.animating && visual.amountKnown && frame.previous != visual.amountCents) {
                                val direction = if (visual.amountCents < frame.previous) 1f else -1f
                                Amount(M5Format.yuan(frame.previous), direction * frame.fraction)
                                Amount(amountText, direction * (frame.fraction - 1f))
                            } else Amount(amountText, 0f)
                        }
                    }

                    if (visual.skip) {
                        // 跳过预算：今天已花 + 今日消费 + 说明 + 设置参考额度入口（不显示假进度/假额度）。
                        Spacer(Modifier.height(4.dp))
                        Text(
                            visual.skipHint, color = c.heroLabel, fontSize = 12.sp, lineHeight = 18.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(14.dp))
                        M6HeroActionButton(
                            text = "设置参考额度",
                            onClick = { ui.go(M5Route.Start) }
                        )
                    } else {
                        // 进度条：沿用 M5BudgetVisual 几何（正常=已花/参考额度；超支=额度内 + 缺口色 + 边界刻度）。
                        Spacer(Modifier.height(6.dp))
                        M6ProgressBar(
                            inkRatio = frame.inkRatio,
                            overRatio = frame.overRatio,
                            markerRatio = frame.markerRatio,
                            markerAlpha = frame.markerAlpha,
                            description = visual.progressDescription,
                            progressValue = visual.progressValue,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(9.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (state.budget?.forward == null && mode == M5Motion.FULL && frame.animating) "已花 ${m6SignedYuan(frame.spent)}" else visual.usedText, color = c.heroInk, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                                lineHeight = 18.sp, modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                visual.quotaText, color = c.heroInk, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                                lineHeight = 18.sp,
                                textAlign = TextAlign.End, modifier = Modifier.weight(1f)
                            )
                        }
                        val actual = state.todayNetExpenseCents
                        val spread = (state.budget?.forward?.charge?.later ?: 0L) > 0
                        val todayShape = RoundedCornerShape(12.dp)
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(todayShape).m5Pressable(role = Role.Button, shape = todayShape) {
                            ui.go(M5Route.Stats(StatsView(null,state.hideAmounts).also {
                                it.window = Window.at(Span.DAY, LocalDate.ofEpochDay(today))
                            }))
                        }, verticalAlignment = Alignment.CenterVertically) {
                            val value = if (actual == null) "—" else m6SignedYuan(actual)
                            Text("今日实际消费 $value" + (if (spread) " · 必要支出已分摊" else ""),
                                color = c.heroInk, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp,
                                lineHeight = 20.sp)
                        }
                        Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                        M6GlassRunwayCard(
                            availableText = visual.availableText,
                            daysText = visual.daysText,
                            contentWidthDp = contentWidthDp,
                            fontScale = fontScale,
                            onClick = { ui.go(M5Route.Runway) }
                        )
                    }
                }
            }
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            if (!visual.skip && visual.coverageRangeLabel.isNotBlank()) {
                val rangeShape = RoundedCornerShape(12.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(rangeShape).m5Pressable(role = Role.Button, shape = rangeShape) { ui.switchTab(2) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text((if (visual.coverageChip != null) "按已知支出估算 · " else "") + visual.coverageRangeLabel,
                        color = c.sub, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("查看依据", color = c.brand, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    M5Icon("chev",c.brand,16.dp)
                }
            }

            val possibleMissed = ReconnectReview.hint.count.collectAsState().value
            if (possibleMissed > 0) {
                M5Link("连接恢复时发现 $possibleMissed 笔可能漏记，重新扫描核对", {
                    ui.go(M5Route.RecoverNotifications)
                })
            }

            // ---------------- 还款安排 ----------------
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "还款安排", color = c.ink, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.2).sp, modifier = Modifier.weight(1f)
                )
                M5Link("管理信用", { ui.go(M5Route.Credit) })
            }
            if (rows.isEmpty()) {
                val unknown = state.credit?.state == com.monertia.core.model.CreditState.UNKNOWN
                Text(when {
                    unknown -> "信用待核对"
                    state.credit?.products.isNullOrEmpty() -> "添加信用产品，查看下次还款"
                    else -> "近期没有待还款项"
                }, color = c.muted, fontSize = 13.sp, lineHeight = 19.sp,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                        .m5Pressable(role = Role.Button, shape = RoundedCornerShape(12.dp)) { ui.go(M5Route.Credit) }.padding(vertical = 12.dp))
            } else {
                rows.take(3).forEachIndexed { index, row ->
                    M6RepayRow(row, index == minOf(rows.lastIndex, 2)) { openRepayment(row, ui) }
                }
            }
            if (other.isNotEmpty() || rows.size > 3) {
                var more by rememberSaveable { mutableStateOf(false) }
                M13Disclosure("其他还款安排", more, { more = !more }, Modifier.padding(top = 6.dp)) {
                    (rows.drop(3) + other.filter { item -> rows.none { it.productId == item.productId } })
                        .forEach { item -> M6RepayRow(item, false) { openRepayment(item,ui) } }
                }
            }

            // ---------------- 今天的记录 ----------------
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "今天的记录", color = c.ink, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.2).sp, modifier = Modifier.weight(1f)
                )
                M5Link("全部", { ui.switchTab(1) })
            }
            if (recordGroups.isEmpty()) {
                Text(
                    "＋   记下今天的第一笔",
                    color = c.brand, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp).clip(RoundedCornerShape(16.dp))
                        .background(c.softSurface).m5Pressable(role = Role.Button, shape = RoundedCornerShape(16.dp)) {
                            ui.openQuickAdd(com.monertia.app.ui.m5.QuickAddRequest())
                        }.padding(horizontal = 16.dp, vertical = 16.dp)
                )
            } else {
                recordGroups.forEachIndexed { index, g ->
                    if (index > 0) M5Divider()
                    androidx.compose.runtime.key(g.txId) {
                    val enter = remember { androidx.compose.animation.core.Animatable(
                        if (newEntry == g.txId && mode == M5Motion.FULL) 0f else 1f) }
                    androidx.compose.runtime.LaunchedEffect(mode) {
                        if (mode != M5Motion.FULL) enter.snapTo(1f)
                        else if (enter.value < 1f) enter.animateTo(1f, androidx.compose.animation.core.tween(310))
                    }
                    Box(Modifier.graphicsLayer {
                        alpha = enter.value
                        translationY = -9.dp.toPx() * (1f - enter.value)
                    }) {
                    if (g.kind == M6RecordKind.NORMAL) {
                        M6TxRow(
                            item = g.primary,
                            account = recent[g.txId]?.let { tx ->
                                tx.postings.mapNotNull { accounts[it.accountId] }.distinct().joinToString(" → ")
                                    .ifEmpty { tx.fundingAccountId?.let(accounts::get).orEmpty() }
                            }.orEmpty(),
                            onClick = { ui.go(M5Route.TxDetail(g.txId)) },
                            todayEpochDay = today
                        )
                    } else {
                        M6SpecialRecordRow(group = g, onClick = { ui.go(M5Route.TxDetail(g.txId)) })
                    }
                    }
                    }
                }
            }
            if (!visual.skip) {
                var expanded by rememberSaveable { mutableStateOf(false) }
                M13Disclosure("预留依据", expanded, { expanded = !expanded }, Modifier.padding(top = 12.dp)) {
                    state.budget?.forward?.let { f ->
                        M13Fact("额外保护金", M5Format.yuan(f.settings.protection), first = true)
                        M13Fact("跨期另留", M5Format.yuan(f.extra))
                        if (f.outsideLimit > 0) M13Fact("周期预算外保留", M5Format.yuan(f.outsideLimit))
                    }
                    if (visual.coverageNote.isNotBlank()) M13Hint(visual.coverageNote, Modifier.padding(vertical = 10.dp))
                    else if (visual.futureDueCents > 0L) M13Hint("更晚到期的 ${M5Format.yuan(visual.futureDueCents)} 未计入")
                    M13Fact("调整应还预留范围") { ui.go(M5Route.Reserve) }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
    FoldCue(pull,bottom=true)
    }
    }
}

/** 收件箱圆形按钮：hero 上的半透明白圆 + 待确认提示点。 */
@Composable
private fun M6InboxButton(pendingCount: Int, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    val bg = if (c.dark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.52f)
    val desc = if (pendingCount > 0) "收件箱，$pendingCount 笔交易待确认" else "收件箱"
    val circleShape = RoundedCornerShape(50)
    Box(
        Modifier.size(48.dp).clip(circleShape).background(bg).m5Pressable(role = Role.Button, shape = circleShape, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        M5Icon("inbox", tint = c.heroInk, size = 23.dp, contentDescription = desc)
        if (pendingCount > 0) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp).size(10.dp)
                    .clip(RoundedCornerShape(50)).background(c.overInk)
                    .border(1.5.dp, if (c.dark) c.hero else Color(0xFFE9FB9E), RoundedCornerShape(50))
            )
        }
    }
}

/** 跳过预算模式的 hero 主按钮（深蓝底白字；深色主题下用浅色 heroInk + 深字）。 */
@Composable
private fun M6HeroActionButton(text: String, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    val bg = if (c.dark) c.heroInk else c.brand
    val actionShape = RoundedCornerShape(15.dp)
    Box(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(actionShape).background(bg)
            .m5Pressable(role = Role.Button, shape = actionShape, onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = c.onBrand, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** 玻璃卡：剩余可用资金 + 还需支撑 N 天 →。320dp/大字体时改为上下两行，金额不挤掉。 */
@Composable
private fun M6GlassRunwayCard(
    availableText: String,
    daysText: String,
    contentWidthDp: Float,
    fontScale: Float,
    onClick: () -> Unit
) {
    val c = LocalM5Colors.current
    val glassBg = if (c.dark) Color.White.copy(alpha = 0.09f) else Color.White.copy(alpha = 0.40f)
    val glassBorder = if (c.dark) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.62f)
    val shape = RoundedCornerShape(20.dp)
    val compact = contentWidthDp / fontScale < 280f || availableText.length > 13
    Column(
        Modifier.fillMaxWidth().clip(shape).background(glassBg).border(1.dp, glassBorder, shape)
            .m5Pressable(role = Role.Button, shape = shape, onClick = onClick).padding(horizontal = 15.dp, vertical = 14.dp)
    ) {
        if (compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("剩余可用资金", color = c.heroInk, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                M5Icon("chev", tint = c.heroInk, size = 15.dp)
            }
            Spacer(Modifier.height(2.dp))
            M13Amount(availableText, Modifier.fillMaxWidth(), 21f, c.heroInk, fractional = false)
            Text(daysText, color = c.heroInk, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("剩余可用资金", color = c.heroInk, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, lineHeight = 15.sp)
                    Text(
                        availableText, color = c.heroInk, fontSize = 21.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp, lineHeight = 25.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(daysText, color = c.heroInk, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    Spacer(Modifier.width(2.dp))
                    M5Icon("chev", tint = c.heroInk, size = 16.dp)
                }
            }
        }
    }
}

/** 还款安排行：徽标 + 产品名 + 副标题（1 月 10 日 · 预计应还 / 12 月无需还款）+ 金额或下次还款日 + 箭头。 */
@Composable
private fun M6RepayRow(row: M6RepaymentRow, last: Boolean, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth()) {
        val rowShape = RoundedCornerShape(12.dp)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 61.dp).clip(rowShape).m5Pressable(role = Role.Button, shape = rowShape, onClick = onClick)
                .padding(vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            M13Spot("credit", M13Tone.Neutral, 38.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    row.productName, color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    row.subtitle, color = if (row.overdue) c.danger else c.muted, fontSize = 12.5.sp,
                    lineHeight = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        row.value, color = if (row.overdue) c.danger else c.ink, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1
                    )
                    Spacer(Modifier.width(2.dp))
                    M5Icon("chev", tint = if (row.overdue) c.danger else c.ink, size = 15.dp)
                }
                val sub = row.valueSub
                if (sub != null) {
                    Text(
                        sub, color = if (row.overdue) c.danger else c.muted, fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(top = 1.dp)
                    )
                }
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(c.line.copy(alpha = 0.72f)))
    }
}

/** 按产品类型路由：普通月付→MonthlyPay，白条/分期→CreditInstallments，其它→Product。 */
private fun openRepayment(row: M6RepaymentRow, ui: M5Ui) {
    when (row.destination) {
        M6RepayDestination.MONTHLY_PAY -> ui.go(M5Route.MonthlyPay(row.productId))
        M6RepayDestination.INSTALLMENTS -> ui.go(M5Route.CreditInstallments(row.productId))
        M6RepayDestination.PRODUCT -> ui.go(M5Route.Product(row.productId))
    }
}

/**
 * M6.1 特殊记录行：撤销还款折叠/跨日/降级组（普通行仍用 [M6TxRow]）。
 * - 同日折叠“已撤销还款”：金额 ¥0.00 中性色 + 「已撤销」标签，副标题说明原还款已撤销 + 时间；
 * - 跨日“撤销还款”：金额 +¥100.00 正向色 + 「反向冲销」标签，副标题带原还款日期；
 * - 降级（原记录在但冲销不在今天）：中性“已撤销还款 ¥0.00”，不出现两笔负向。
 */
@Composable
private fun M6SpecialRecordRow(group: M6RecordGroup, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    val neutral = group.tone == M6RecordTone.NEUTRAL
    val amountColor = when (group.tone) {
        M6RecordTone.POSITIVE -> c.positive
        M6RecordTone.NEUTRAL -> c.muted
        M6RecordTone.NORMAL -> c.ink
    }
    val tagColor = if (neutral) c.muted else c.accent
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(rowShape).m5Pressable(role = Role.Button, shape = rowShape, onClick = onClick)
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        M5CatIcon(category = null, type = TxType.REPAYMENT, size = 39.dp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    group.title, color = if (neutral) c.muted else c.ink, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold, lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                val tag = group.tag
                if (tag != null) M5Tag(tag, color = tagColor, background = c.softSurface)
            }
            Text(
                group.subtitle, color = c.muted, fontSize = 12.5.sp, lineHeight = 16.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
            )
        }
        Text(
            group.amountText, color = amountColor, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1
        )
        M5Icon("chev", tint = if (neutral) c.muted else c.ink, size = 15.dp)
    }
}
