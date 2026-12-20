package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.LocalDate

private fun date(day: Long) = LocalDate.ofEpochDay(day).toString()
private fun money(n: Long) = M5Format.signedMoney(n)
private fun BudgetCycle.summary(): JSONObject? = runCatching { JSONObject(summaryJson) }.getOrNull()
private fun BudgetCycle.closeLabel() = when (closeReason) {
    "ROLLED_OVER" -> "开启新周期"
    "EARLY_ENDED" -> "提前结束"
    "ENDED" -> "到期结束"
    else -> "已结束"
}

@Composable
fun M5CyclesScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val today = M5Format.epochDay()
    val cycle = state.cycle
    val active = cycle?.status == BudgetCycleStatus.ACTIVE
    val unpaid = state.fixedCosts.filter { it.cycleId == cycle?.id && it.status in
        setOf(FixedCostStatus.PLANNED, FixedCostStatus.PARTIAL, FixedCostStatus.CYCLE_CLOSED) }
        .sumExactOf { it.outstandingAtClose() }
    val history = state.cycles.filter { it.status == BudgetCycleStatus.CLOSED }.sortedByDescending { it.id }
    fun summary(id: Long, ending: Boolean = false) {
        ui.sheet.showForm(if (ending) "只结束本期" else "结算摘要") { close ->
            CycleStatement(id, repo, scope, ui, close, ending)
        }
    }
    M5DataChildPage("周期记录", ui.back, footer = {
        M13Footer {
            M13FooterAction(if (active) "结束并开启新周期" else "开始新周期") { showNewCycle(repo, scope, ui) }
        }
    }) {
        Spacer(Modifier.height(4.dp))
        if (cycle == null) {
            M13Group { M13Fact("尚未设置周期", "设置预算", first = true) { ui.go(M5Route.Start) } }
        } else {
            val length = (cycle.endEpochDay - cycle.startEpochDay + 1).coerceAtLeast(1L)
            val days = (cycle.endEpochDay - today + 1).coerceIn(0, length)
            Column(Modifier.fillMaxWidth().m13Paper().padding(18.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                M13Captions(if (active) "本期 · $length 天" else "上期", "${date(cycle.startEpochDay)} 起")
                Text(if (active) "剩余 $days 天" else "已结束", color = c.brand, fontSize = 33.sp,
                    fontWeight = FontWeight.Bold, lineHeight = 43.sp, letterSpacing = (-1).sp)
                M13Track(if (active) 1f - days.toFloat() / length else 1f)
                val end = cycle.closedAt?.let { M5Format.epochDay(it) } ?: cycle.endEpochDay
                M13Captions("今天 ${date(today)}", "至 ${date(end)}")
                if (!active && unpaid > 0) M13Hint("未付固定 ${money(unpaid)} 待承接")
            }
            if (active) {
                Spacer(Modifier.height(12.dp))
                M13Group {
                    M13Row("file", "本期结算预览", "未付固定 ${money(unpaid)}", tone = M13Tone.Mint,
                        first = true, minHeight = 65.dp) { summary(cycle.id) }
                    M13Row("calendar", "调整期限", tone = M13Tone.Mint, minHeight = 61.dp) { showCycleTarget(repo, scope, ui) }
                    M13Row("chart", "资金跑道", tone = M13Tone.Mint, minHeight = 61.dp) { ui.go(M5Route.Runway) }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        M13Section("结算记录")
        M13Group {
            if (history.isEmpty()) M13Hint("结束本期后，结算摘要会保存在这里。", Modifier.padding(vertical = 16.dp))
            history.forEachIndexed { i, h ->
                val snapshot = remember(h.summaryJson) { h.summary() }
                val end = h.closedAt?.let { M5Format.epochDay(it) } ?: h.endEpochDay
                M13Row("clock", "${date(h.startEpochDay)} 至 ${date(end)}", h.closeLabel() +
                    if (snapshot == null) " · 无摘要" else "",
                    if (snapshot?.has("cashCents") == true) money(snapshot.getLong("cashCents")) else "",
                    M13Tone.Mint, first = i == 0, minHeight = 65.dp) { summary(h.id) }
            }
        }
        Spacer(Modifier.height(14.dp))
        M13Group {
            M13Row("credit", "信用管理", tone = M13Tone.Mint, first = true, minHeight = 61.dp) { ui.go(M5Route.Credit) }
            if (cycle != null && active) M13TaskRow("只结束本期",
                if (unpaid > 0L) "现金保留，未付固定 ${money(unpaid)} 待承接" else "结余现金留在账户", danger = true) {
                summary(cycle.id, true)
            }
        }
    }
}

@Composable
private fun CycleStatement(
    id: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit, ending: Boolean = false
) {
    val state by repo.dashboard.collectAsState()
    val cycle = state.cycles.firstOrNull { it.id == id } ?: state.cycle?.takeIf { it.id == id }
    val live = cycle?.status == BudgetCycleStatus.ACTIVE
    var facts by remember(id, state.loadedAt) { mutableStateOf<CycleClosingPreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(id, live, state.loadedAt) {
        if (live && !busy) try {
            facts = repo.cycleClosingPreview()?.takeIf { it.cycle?.id == id } ?: error("本期已变化，请返回重试")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "结算预览加载失败" }
    }
    val data = remember(cycle, facts) {
        if (live) facts?.statement(0, "", null) else cycle?.summary()
    }
    fun submit() {
        if (!ending) return close()
        val checked = facts ?: return
        if (!live || busy) return
        busy = true
        scope.launch {
            runCatching { repo.endCycleOnly(if (checked.endReason == "ENDED") "ENDED" else "EARLY_ENDED", reviewed = checked) }
                .onSuccess { close(); ui.toast("本期已结束") }
                .onFailure { error = it.message ?: "结算失败" }
            busy = false
        }
    }
    M13Form(if (ending) "确认结束本期" else "关闭", ::submit, enabled = !ending || live && facts != null,
        busy = busy, error = error, destructive = ending) {
        if (cycle == null) M13Hint("周期记录已失效")
        else if (data == null) {
            M13Fields {
                M13Captions(date(cycle.startEpochDay), date(cycle.endEpochDay))
                M13Hint(if (live) "正在读取结算…" else "这一期没有保存结算金额。")
            }
        } else {
            StatementCard(cycle, data, live, state.fixedCosts)
            if (live) M13Hint(if (ending) "结束后暂停每日预算。现金留在账户，未付固定待下期承接。"
                else "结余留在账户，承接时只保留未付部分。")
            var details by remember { mutableStateOf(false) }
            M13Disclosure("收支与预留明细", details, { details = !details }) {
                listOf("本期消费" to "consumptionCents", "日均消费" to "dailyAvgCents",
                    "信用净还款" to "creditRepaidCents", "固定预留" to "reserveCents",
                    "信用待还" to "creditDebtCents", "未出账" to "unbilledCents").forEach { (name, key) ->
                    if (data.has(key)) M13Fact(name, money(data.optLong(key)), minHeight = 40.dp)
                }
                cycle.closedAt?.let { M13Fact("结束时间", M5Format.dateTimeFull(it)) }
            }
        }
    }
}

@Composable
private fun StatementCard(cycle: BudgetCycle, data: JSONObject, live: Boolean, fixed: List<FixedCost>) {
    val c = LocalM5Colors.current
    val end = cycle.closedAt?.let { M5Format.epochDay(it) } ?: M5Format.epochDay()
    val items = data.optJSONArray("unpaidItems")
    val list = (0 until (items?.length() ?: 0)).mapNotNull { items?.optJSONObject(it) }
    val outstanding = list.joinToString("、") { "${it.optString("name")} ${money(it.optLong("amount"))}" }
    val resolution = when (data.optString("fixedDecision")) {
        "PENDING" -> {
            val rows = fixed.filter { it.cycleId == cycle.id && list.any { item -> item.optLong("id") == it.id } }
            when {
                rows.isEmpty() -> "结算时待承接"
                rows.all { it.status == FixedCostStatus.CARRIED } -> "已承接"
                rows.all { it.status == FixedCostStatus.CANCELLED } -> "未承接"
                else -> "待承接"
            }
        }
        "CARRIED" -> "已承接"
        "CANCELLED" -> "未承接"
        else -> ""
    }
    Column(Modifier.fillMaxWidth().m13Paper().padding(16.dp)) {
        M13Captions(date(cycle.startEpochDay), date(end))
        M13Hint("结余现金", Modifier.padding(top = 18.dp, bottom = 4.dp))
        M13Amount(if (data.has("cashCents")) money(data.optLong("cashCents")) else "—", color = c.ink)
        Canvas(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 6.dp).height(2.dp)) {
            drawLine(c.sub, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())))
        }
        var first = true
        for ((name, key) in listOf("期初现金" to "openingCashCents", "现金变化" to "cashChangeCents",
                "固定已付" to "fixedPaidCents", "未付固定" to "unpaidFixedCents", "近期信用应还" to "qEffCents",
                "应急金" to "emergencyCents")) {
            if (!data.has(key)) continue
            M13Fact(name, money(data.optLong(key)), first = first, minHeight = 38.dp)
            first = false
            if (key == "unpaidFixedCents" && outstanding.isNotBlank()) {
                M13Hint(outstanding + if (!live && resolution.isNotEmpty()) " · $resolution" else "",
                    Modifier.padding(bottom = 6.dp))
            }
        }
        if (!live && !data.has("fixedDecision") && data.has("carriedFixedCents")) {
            M13Fact("原摘要结转额", money(data.optLong("carriedFixedCents")), minHeight = 38.dp)
        }
        M13Fact("原定结束", date(cycle.endEpochDay), minHeight = 38.dp)
        M13Hint(if (live) "本期结算预览" else cycle.closeLabel())
    }
}

internal fun showCycleTarget(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    ui.sheet.showForm("调整期限") { close -> CycleEditor(false, repo, scope, ui, close) }
}

private fun showNewCycle(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    ui.sheet.showScene("开启新周期") { close -> CycleEditor(true, repo, scope, ui, close) }
}

@Composable
private fun CycleEditor(
    starting: Boolean, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) {
    val state by repo.dashboard.collectAsState()
    val source = remember { state.cycle }
    val today = M5Format.epochDay()
    val initial = ((source?.endEpochDay ?: today) - today + 1).coerceAtLeast(0).toInt()
    val active = source?.status == BudgetCycleStatus.ACTIVE
    var days by rememberSaveable { mutableStateOf(if (starting) "30" else initial.coerceAtLeast(1).toString()) }
    var extra by rememberSaveable { mutableStateOf("0") }
    var carry by rememberSaveable { mutableStateOf(true) }
    var showing by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf<CycleProjection?>(null) }
    var busy by remember { mutableStateOf(false) }
    val n = days.toIntOrNull()
    val amount = if (extra.isBlank()) 0L else M5Format.parseYuan(extra)
    val maxDays = if (starting) 365 else 3660
    val end = n?.takeIf { it in 1..maxDays }?.let { today + it - 1 }
    val changed = source != state.cycle
    val issue = when {
        changed -> "周期已变化，请重新打开"
        end == null -> "请输入 1 至 $maxDays 天"
        amount == null || amount < 0 -> "请核对转入金额"
        else -> null
    }
    var preview by remember(days, carry, extra, today, state.loadedAt) { mutableStateOf<CycleProjection?>(null) }
    var error by remember(days, carry, extra, today) { mutableStateOf<String?>(null) }
    val options = if (starting && issue == null) NewCycleOptions(requireNotNull(n), carry, requireNotNull(amount),
        when { !active -> "ROLLED_OVER"; initial == 0 -> "ENDED"; else -> "EARLY_ENDED" }) else null
    LaunchedEffect(days, carry, extra, today, state.loadedAt) {
        if (issue != null || end == null || busy) return@LaunchedEffect
        try {
            val value = if (options != null) repo.previewNewCycle(options.copy(now = System.currentTimeMillis()))
                else repo.previewCycleTarget(end)
            if (value.closing?.cycle == source) preview = value else error = "周期已变化，请重新打开"
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "暂时无法预览" }
    }
    val plan = if (confirming) locked else preview
    val unpaid = state.fixedCosts.filter { it.cycleId == source?.id &&
        it.status in setOf(FixedCostStatus.PARTIAL, FixedCostStatus.PLANNED, FixedCostStatus.CYCLE_CLOSED) &&
        it.outstandingAtClose() > 0L }
    fun submit() {
        if (busy || plan == null || issue != null) return
        if (starting && !confirming) {
            locked = plan
            confirming = true
            return
        }
        busy = true
        scope.launch {
            runCatching {
                if (options != null) repo.startNewCycle(options.copy(now = System.currentTimeMillis()), plan)
                else repo.updateCycleTargetDate(plan.end, reviewed = plan)
            }.onSuccess {
                close()
                ui.toast(if (starting) "已开启新周期" else "期限已更新")
            }.onFailure {
                error = it.message ?: "保存失败，请核对账本"
                confirming = false
            }
            busy = false
        }
    }
    if (starting) {
        val goBack = { if (!busy) { if (showing) showing = false else if (confirming) confirming = false else close() } }
        BackHandler(showing || confirming || busy) { goBack() }
        M13SheetHeader(when { showing -> "结算摘要"; confirming -> "确认新周期"; else -> "开启新周期" }, goBack)
        if (showing && source != null) {
            CycleStatement(source.id, repo, scope, ui, { showing = false })
            return
        }
        if (confirming) {
            M13Form(if (active) "确认结束并开启" else "确认开启", ::submit,
                enabled = plan != null && issue == null, busy = busy, error = error ?: issue) {
                if (plan != null) {
                    M13PlanAmount("新周期今日剩余", money(plan.remaining), "${date(plan.today)} 至 ${date(plan.end)}")
                    M13Group {
                        M13Fact("现金余额", money(plan.cash), first = true)
                        if (unpaid.isNotEmpty()) M13Fact(if (carry) "承接未付固定" else "放弃未付固定",
                            money(plan.closing?.carriedFixedCents ?: 0), color = if (carry) LocalM5Colors.current.ink else LocalM5Colors.current.danger)
                        M13Fact("应急金转入", money(plan.topUp))
                        M13Fact("固定与周期支出", money(plan.fixed))
                        M13Fact("信用预留", money(plan.credit))
                        M13Fact("用于日常", money(plan.available))
                    }
                    if (plan.partialCredit) M13Hint("信用资料未齐，按已知金额计入。")
                    if (active) M13Hint("确认后结束本期，结余现金留在账户。")
                }
                M5Link("返回修改", { if (!busy) confirming = false })
            }
            return
        }
    }
    val unchanged = !starting && n == initial
    M13Form(if (starting) "开启新周期" else "保存调整", ::submit,
        enabled = plan != null && !unchanged && issue == null, busy = busy,
        error = issue ?: error ?: if (unchanged) "请选择新的结束日" else null) {
        val caption = if (end != null) (if (starting && plan != null) "可用 ${money(plan.available)} · " else "") +
            "截至 ${date(end)}" else "请核对天数"
        M13PlanAmount(if (starting) "新周期今日剩余" else "调整后今日剩余", plan?.remaining?.let(::money) ?: "—", caption)
        M13Fields {
            M5Input(days, { if (it.all(Char::isDigit) && it.length <= 5) days = it },
                label = if (starting) "新周期天数" else "剩余天数", keyboardType = KeyboardType.Number, enabled = !busy)
            val choices = if (starting) listOf(30, 60, 90) else listOf(7, 15, 30)
            M13Segments(choices.map { if (starting) "$it 天" else "延长 $it 天" },
                if (starting) choices.indexOf(n) else -1, Modifier.padding(vertical = 5.dp), enabled = !busy, inset = true) {
                days = (choices[it] + if (starting) 0 else initial).toString()
            }
            if (!starting) {
                M6DateField(end ?: 0L, { days = (it - today + 1).coerceAtLeast(0).toString() },
                    label = "结束日期", latestDay = today + 3659, earliestDay = today)
                M13Fact("当前今日剩余", state.budget?.takeIf { it.status != BudgetStatus.CYCLE_ENDED }
                    ?.m6TodayRemainingCents?.let(::money) ?: "—", first = true, minHeight = 38.dp)
            }
        }
        if (starting) {
            Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 16.dp, vertical = 14.dp)) {
                M13Fact("结余现金", (plan?.cash ?: state.budget?.cashCents)?.let(::money) ?: "—",
                    first = true, minHeight = 38.dp)
                if (unpaid.isNotEmpty()) {
                    M5SwitchRow("承接未付固定 ${money(unpaid.sumExactOf { it.outstandingAtClose() })}", "", carry, { carry = it })
                    M13Hint(unpaid.joinToString("、") { it.name + " " + money(it.outstandingAtClose()) })
                }
                Spacer(Modifier.height(16.dp))
                M5Input(extra, { if (it.length <= 18) extra = it }, label = "从结余转入应急金",
                    placeholder = "0", keyboardType = KeyboardType.Decimal)
                Spacer(Modifier.height(14.dp))
                M13Fact("应急金合计", plan?.emergency?.let(::money) ?: "—", first = true, minHeight = 38.dp)
            }
            if (source != null) M13Group {
                M13Row("file", "查看结算摘要", tone = M13Tone.Mint, first = true, minHeight = 61.dp) { showing = true }
            }
        } else M13Group {
            M13Row("layers", "查看预算配置", tone = M13Tone.Mint, first = true, minHeight = 61.dp) {
                if (!busy) showBudgetModes(ui, repo)
            }
            M13Row("calendar", "结束并开启新周期", tone = M13Tone.Mint, minHeight = 61.dp) {
                if (!busy) showNewCycle(repo, scope, ui)
            }
        }
    }
}
