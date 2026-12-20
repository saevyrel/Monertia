package com.monertia.app.ui.m5.screens

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import com.monertia.app.ui.m5.M5Format.yuan
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.insights.Habits
import com.monertia.core.model.*
import java.time.*
import kotlinx.coroutines.*

@Composable
internal fun QuickSuggestion(state: DashboardState,name: String,income: Boolean,exclude: Long?,
                             category: String,apply: (String)->Unit) {
    if (name.trim().length<2 || (exclude!=null && "tx"+exclude in state.habits.ignored)) return
    key(state.loadedAt,name,income,exclude) {
        val guess by produceState<Habits.Guess?>(null) {
            delay(250)
            value = withContext(Dispatchers.Default) {
                val now = System.currentTimeMillis()
                Habits.guess(state.insightFacts(now,ZoneId.systemDefault()),name,income,exclude,now)
            }
        }
        guess?.takeIf { it.label!=category }?.let { g ->
            M5Link("用「"+g.label+"」 · 同商户 "+g.votes+"/"+g.total+" 笔",{ apply(g.label) })
        }
    }
}

private fun LocalDate.dayTitle() = "${monthValue} 月 ${dayOfMonth} 日"
private val tabs = listOf("预算", "智能分类", "周期", "管理")
private val titles = listOf("消费习惯", "智能分类", "周期候选", "管理建议")

@Composable
internal fun HabitsScreen(state: DashboardState, repo: MonertiaRepository, ui: M5Ui) {
    val opts = state.habits
    val scope = rememberCoroutineScope()
    val c = LocalM5Colors.current
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val active = if (!opts.enabled) 3 else tab
    val submit: Submit = { job ->
        if (!busy) {
            busy = true
            error = null
            scope.launch {
                try { job() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message ?: "请重新核对" }
                finally { busy = false }
            }
        }
    }
    fun ignore(key: String) = submit { repo.changeHabits(opts, ignored = opts.ignored + key) }
    BackHandler(busy) {}
    val pages = rememberSaveableStateHolder()
    var advice by remember(state.loadedAt, opts) { mutableStateOf<Advice?>(null) }
    var overflow by remember(state.loadedAt, opts) { mutableStateOf(false) }
    LaunchedEffect(state.loadedAt, opts) {
        if (opts.enabled && !opts.damaged) {
            try {
                advice = withContext(Dispatchers.Default) { state.advice(System.currentTimeMillis(), repo.zone) }
            } catch (_: ArithmeticException) { overflow = true }
        }
    }
    val a = advice
    Column(Modifier.fillMaxSize().background(c.bg)) {
        M5FixedTopBar(if (!opts.enabled) "消费习惯" else titles[active], { if (!busy) ui.back() })
        if (opts.damaged) {
            M13FormError("偏好数据异常，请核对备份")
            return@Column
        }
        if (opts.enabled) M13Segments(tabs, active, Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
            wide = 1, enabled = !busy) { tab = it; error = null }
        pages.SaveableStateProvider(active) {
            when {
                active == 3 -> ManageSuggestions(state, repo, ui, busy, error, submit, { tab = 0 }, ::ignore)
                a == null -> Box(Modifier.weight(1f).padding(18.dp)) {
                    if (overflow) M13FormError("金额超出范围，请核对账本") else M13Hint("正在分析…")
                }
                active == 0 -> BudgetAdvice(a, state, repo, ui)
                active == 1 -> CategoryAdvice(a, repo, ui, error, ::ignore)
                else -> RecurringAdvice(a, ui, repo, error, ::ignore)
            }
        }
    }
}

@Composable
private fun BudgetAdvice(a: Advice, state: DashboardState, repo: MonertiaRepository, ui: M5Ui) {
    val p = a.profile
    val c = LocalM5Colors.current
    val normal = p.model.normal
    val floor = state.preferences.settings?.floor ?: 0L
    val target = normal?.takeIf { state.budget != null && "target" !in state.habits.ignored }
        ?.coerceAtLeast(floor)
    var basis by rememberSaveable { mutableStateOf(false) }
    val projection = state.budget?.forward
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp).padding(top = 4.dp, bottom = 24.dp)) {
            Column(Modifier.fillMaxWidth().m13Ticket(accent = true).padding(horizontal = 19.dp, vertical = 21.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("近 8 周 · 消费日参考", color = c.heroInk, fontSize = 13.sp, lineHeight = 19.sp)
                if (normal != null) M13Amount(yuan(normal), size = 35f, color = c.heroInk)
                else Text("积累记录中", color = c.heroInk, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                Text(if (normal == null) "${p.model.samples} 个消费日 · 至少需要 35 天" else "${p.model.samples} 个消费日 · 近期加权",
                    color = c.heroInk, fontSize = 14.sp, lineHeight = 20.sp)
            }
            if (normal == null) M13Hint("周一到周日各需 3 次记录，最近 4 天要有消费。", Modifier.padding(top = 10.dp))
            val days = minOf(7, a.dates.size)
            M13Section("按日分配") {
                if (days > 0) M13Hint("未来 $days 天 · 元")
            }
            if (days > 0) HabitChart(a)
            else M13Group {
                M13Hint("本期暂无可分配的日额", Modifier.padding(vertical = 16.dp))
            }
            Spacer(Modifier.height(12.dp))
            M13Disclosure("分配依据", basis, { basis = !basis }) {
                Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    M13Fact(if (p.useWeights) "按消费习惯" else "按日均分", "可对照 ${p.weeks} 周", first = true)
                    if (p.weeks > 0) M13Hint("工作日与周末分组后，每天平均偏差" +
                        (if (p.gain >= 0) "减少 " else "增加 ") + yuan(kotlin.math.abs(p.gain)))
                    M13Hint(when {
                        p.useWeights -> "工作日与周末权重 ${p.model.weekday} / ${p.model.weekend}"
                        normal == null -> "近 8 周的消费记录还不够"
                        p.weeks < 4 -> "还需 ${4 - p.weeks} 周完整对照"
                        p.gain <= 100 -> "分组后每天偏差的改善未超过 1 元"
                        !p.complete -> "近 7 天有空白或刚补录的日期"
                        else -> "最近两次对照未能连续改善"
                    })
                    M13Hint("按近期消费加权，限制偶发大额影响。排除固定收支、信用费用和空白日。")
                    if (days > 0) {
                        M13Fact("本期剩余 ${a.dates.size} 天", yuan(a.suggested.sum()))
                        M13Hint("今天以首页剩余额度为上限。")
                    }
                }
            }
            if (projection != null) M13Group(Modifier.padding(top = 2.dp)) {
                M13TaskRow("下期压力", first = true) { showPressure(ui, repo, projection, state.cycle?.endEpochDay) }
            }
        }
        if (target != null) M13Footer {
            if (target > (normal ?: 0)) M13Hint("按已设生活底线", Modifier.align(Alignment.CenterHorizontally))
            M13FooterAction("试算下期每天 ${yuan(target)}") { showBudgetModes(ui, repo, target) }
        } else Spacer(Modifier.navigationBarsPadding())
    }
}

@Composable
private fun HabitChart(a: Advice) {
    val c = LocalM5Colors.current
    val n = minOf(a.dates.size, 7)
    val high = a.suggested.take(n).max().coerceAtLeast(1)
    var detail by rememberSaveable { mutableStateOf(false) }
    var count by rememberSaveable { mutableIntStateOf(31) }
    val display = minOf(a.dates.size, count)
    Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 14.dp, vertical = 8.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
            val labelsFit = maxWidth.value / n >= (a.suggested.take(n).maxOf { plainYuan(it).length } * 6.6f + 4f) *
                LocalDensity.current.fontScale
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                repeat(n) { i ->
                    val d = a.dates[i]
                    val amount = a.suggested[i]
                    val label = if (i == 0) "今天" else "一二三四五六日"[d.dayOfWeek.value - 1].toString()
                    val color = if (i == 0) c.brand else c.ink
                    val bar = if (i <= 1) Brush.verticalGradient(listOf(c.brand, c.brand.copy(alpha = .66f)))
                        else Brush.verticalGradient(listOf(c.softSurface,c.softSurface))
                    Column(Modifier.weight(1f).clearAndSetSemantics {
                        contentDescription = "${d.dayTitle()}，建议 ${yuan(amount)}，均分 ${yuan(a.even[i])}"
                    }, horizontalAlignment = Alignment.CenterHorizontally) {
                        if (labelsFit) Text(plainYuan(amount), color = color, fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold, lineHeight = 18.sp)
                        Box(Modifier.padding(top = 5.dp).fillMaxWidth(.82f)
                            .height((amount.toFloat() / high * 88f).coerceAtLeast(2f).dp)
                            .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp)).background(bar)
                            .border(1.dp, c.line, RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp)))
                        Text(label, color = color, fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 12.sp, modifier = Modifier.padding(top = 7.dp))
                    }
                }
            }
        }
        M5Divider()
        M13TaskRow(if (detail) "收起" else "查看 ${a.dates.size} 天", first = true) { detail = !detail }
        if (detail) {
            for (i in 0 until display) {
                val d = a.dates[i]
                M13Fact("${d.dayTitle()} 周${"一二三四五六日"[d.dayOfWeek.value - 1]}", yuan(a.suggested[i]),
                    if (a.even[i] == a.suggested[i]) "" else "均分 ${yuan(a.even[i])}")
            }
            if (a.dates.size > display) M13TaskRow("更多日期") { count += 31 }
        }
    }
}

@Composable
private fun ChoiceIndex(total: Int, index: Int, subject: String, choose: (Int) -> Unit) {
    val c = LocalM5Colors.current
    M13Section(subject) {
        if (total > 1) {
            if (index > 0) M13TitleAction("arrow", "上一项") { choose(index - 1) }
            else Spacer(Modifier.width(48.dp))
            Text("${index + 1}/$total", color = c.sub, fontSize = 13.sp)
            if (index < total - 1) M13TitleAction("chev", "下一项") { choose(index + 1) }
            else Spacer(Modifier.width(48.dp))
        }
    }
}

@Composable
private fun CategoryAdvice(a: Advice, repo: MonertiaRepository, ui: M5Ui, error: String?, ignore: (String) -> Unit) {
    val c = LocalM5Colors.current
    val size = a.reviews.size
    if (size == 0) {
        Box(Modifier.padding(18.dp)) {
            M5EmptyState("check", "暂无待分类建议", sub = "同一商户在至少 3 天有一致分类，且占最近 20 笔有效记录的八成以上。")
        }
        return
    }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val index = selected.coerceIn(0, size - 1)
    val (f, g) = a.reviews[index]
    val tx = f.tx
    key(tx.id) {
        M13Form("采用「${g.label}」", {
            confirmChange(ui, "采用分类", "${f.store} · ${yuan(tx.amountCents)}",
                "将流水 #${tx.id} 的分类改为「${g.label}」，可在管理中撤回。",
                work = { repo.reviewCategory(tx, g.label) })
        }, error = error) {
            Column {
                ChoiceIndex(size, index, "待分类 · $size 笔") { selected = it }
                M13Group {
                    M13Row(m5CatStyle(g.label, tx.type).icon, f.store,
                        "${M5Format.dateTimeShort(tx.occurredAt)} · ${f.account} · " +
                            (if (f.income) "收入" else if (tx.type == TxType.EXPENSE_CREDIT) "信用支出" else "支出"),
                        M5Format.txSigned(tx.type, tx.amountCents), M13Tone.Mint, first = true,
                        tailColor = c.ink, minHeight = 67.dp) { ui.go(M5Route.TxDetail(tx.id)) }
                }
            }
            Column(Modifier.fillMaxWidth().m13Ticket().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                M13Hint("建议分类")
                Text(g.label, color = c.ink, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth().clearAndSetSemantics {
                    contentDescription = "最近 ${g.total} 笔中，${g.votes} 笔为${g.label}"
                }, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    g.support.forEach { agrees ->
                        Box(Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(6.dp))
                            .background(if (agrees) c.brand else c.line))
                    }
                }
                Text("同商户 ${g.votes} / ${g.total} 笔", color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                M13Hint("最近 ${g.total} 笔中有 ${g.votes} 笔为${g.label}，分布在 ${g.days} 天。")
            }
            M13Group {
                M13TaskRow("忽略这条建议", first = true) { ignore("tx" + tx.id) }
            }
        }
    }
}

@Composable
private fun RecurringAdvice(a: Advice, ui: M5Ui, repo: MonertiaRepository, error: String?, ignore: (String) -> Unit) {
    val size = a.repeats.size
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val index = selected.coerceIn(0, maxOf(0, size - 1))
    val r = a.repeats.getOrNull(index)
    if (r == null) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            M5EmptyState("calendar", "暂无新的周期收支", sub = "同一商户连续至少 3 个月同日、同额，短月取月末。")
            M13Group { M13TaskRow("查看已有计划", first = true) { ui.go(M5Route.Rules) } }
        }
        return
    }
    key(r.name, r.income) {
        M13Form("核对计划", { showNewRule(LocalDate.now(repo.zone), repo, ui, scope, r) }, error = error) {
            Column {
                ChoiceIndex(size, index, "周期候选 · $size 项") { selected = it }
                Column(Modifier.fillMaxWidth().m13Ticket().padding(19.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    M13Hint(r.name + if (r.income) " · 每月收入" else " · 每月支出")
                    M13Amount(yuan(r.amount), size = 35f, color = LocalM5Colors.current.ink)
                    Text("下次可能在 ${r.next.year} 年 ${r.next.dayTitle()}", color = LocalM5Colors.current.ink,
                        fontSize = 15.sp, lineHeight = 22.sp)
                }
            }
            M13Group {
                r.evidence.forEachIndexed { i, (day, id) ->
                    M13Fact(day.dayTitle(), yuan(r.amount), first = i == 0) { ui.go(M5Route.TxDetail(id)) }
                }
            }
            M13Group {
                M13TaskRow("查看已有计划", first = true) { ui.go(M5Route.Rules) }
                M13TaskRow("忽略这项候选") { ignore("rule" + r.name) }
            }
        }
    }
}

@Composable
private fun ManageSuggestions(
    state: DashboardState, repo: MonertiaRepository, ui: M5Ui, busy: Boolean, error: String?,
    submit: Submit, enabled: () -> Unit, ignore: (String) -> Unit
) {
    val c = LocalM5Colors.current
    val opts = state.habits
    val undo = remember(state.loadedAt, opts.undo) {
        state.calendar?.transactions.orEmpty().filter { tx ->
            val change = opts.undo[tx.id]
            change != null && change.revision == tx.revisionCount &&
                change.after == tx.category && tx.status == TxStatus.POSTED
        }.sortedByDescending { it.editedAt }
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column(Modifier.fillMaxWidth().m13Ticket().padding(19.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    M13Hint("本机分析")
                    Text(if (opts.enabled) "建议已开启" else "建议已关闭", color = c.ink,
                        fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    M13Hint(if (opts.enabled) "从已有流水和导入历史识别分类与周期收支。"
                        else "开启后，用已有流水和导入历史估算开销、推荐分类、查找周期收支。")
                }
            }
            if (opts.enabled && "target" !in opts.ignored || opts.ignored.isNotEmpty()) item {
                M13Group {
                    val offer = opts.enabled && "target" !in opts.ignored
                    if (offer) M13TaskRow("隐藏下期目标建议", first = true, enabled = !busy) { ignore("target") }
                    if (opts.ignored.isNotEmpty()) M13TaskRow("恢复忽略的 ${opts.ignored.size} 项", first = !offer,
                        enabled = !busy) { submit { repo.changeHabits(opts, ignored = emptySet()) } }
                }
            }
            item { M13Section("可撤回的分类 · ${undo.size} 笔") }
            items(undo, key = { it.id }) { tx ->
                val before = opts.undo[tx.id]?.before?.takeIf { it.isNotBlank() } ?: "未分类"
                M13Group {
                    M13Fact(tx.merchant.orEmpty(), yuan(tx.amountCents),
                        M5Format.dateTimeShort(tx.occurredAt) + " · " + tx.category, first = true) {
                        ui.go(M5Route.TxDetail(tx.id))
                    }
                    M13TaskRow("撤回到「$before」", enabled = !busy) {
                        confirmChange(ui, "撤回分类", tx.merchant.orEmpty(), "${tx.category} → $before",
                            work = { repo.reviewCategory(tx) })
                    }
                }
            }
        }
        M13Footer {
            M13FormError(error)
            M13FooterAction(if (opts.enabled) "关闭建议" else "开启建议", enabled = !busy, loading = busy) {
                if (opts.enabled) confirmChange(ui, "关闭建议", "停止本机分析", "已确认的分类和计划会保留。",
                    work = { repo.changeHabits(opts, enabled = false) })
                else submit { repo.changeHabits(opts, enabled = true); enabled() }
            }
        }
    }
}
