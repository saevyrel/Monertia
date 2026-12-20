package com.monertia.app.ui.m5.screens

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.M5Format.yuan
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.budget.*
import com.monertia.core.insights.Habits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal typealias Submit = (suspend () -> Unit) -> Unit

@Composable
internal fun DateButton(label: String, date: LocalDate, onDate: (LocalDate) -> Unit) {
    val context = LocalContext.current
    M5Button("$label  $date", {
        DatePickerDialog(context,{ _,y,m,d -> onDate(LocalDate.of(y,m+1,d)) },
            date.year,date.monthValue-1,date.dayOfMonth).show()
    },kind=M5ButtonKind.SECONDARY)
}

@Composable
internal fun CalendarEntry(
    state: DashboardState, repo: MonertiaRepository, ui: M5Ui, standalone: (() -> Unit)? = null
) {
    val cal = state.calendar
    if (cal == null) {
        if (standalone != null) M5DataChildPage("资金日历", standalone) { M13Hint("计划数据暂不可用") }
        return
    }
    val scope = rememberCoroutineScope()
    val current = YearMonth.from(cal.today)
    var month by rememberSaveable { mutableStateOf(current) }
    var day by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var history by rememberSaveable { mutableStateOf(false) }
    val list = rememberLazyListState()
    if (standalone != null) {
        LaunchedEffect(ui.calendarFocus, current) {
            val focus = ui.calendarFocus
            if (focus != null || month < current) {
                month = focus?.let(YearMonth::from)?.coerceAtLeast(current) ?: current
                day = null
                history = false
                list.scrollToItem(0)
                ui.calendarFocus = null
            }
        }
    }
    val visible = remember(cal, month, standalone != null) {
        if (standalone == null) cal else cal.throughMonth(month.atEndOfMonth())
    }
    val path = remember(visible, state.budget, state.credit, state.fixedCosts) {
        if (cal.damaged || state.budget?.message?.contains("超出安全范围") == true) null
        else runCatching { visible.path(state, repo.zone) }.getOrNull()
    }
    val cash = state.budget?.cashCents
    val gap = path?.firstOrNull { it.balance < 0 }
    val summary = when {
        cal.damaged -> "计划数据异常，请检查账本或恢复快照"
        path == null || cash == null -> "无法预测，请核对账户余额"
        cal.stale.isNotEmpty() -> "有 ${cal.stale.size} 笔失效关联待核对"
        cash < 0 -> "当前缺口 ${yuan(cash)}"
        gap != null -> "${maxOf(cal.today, gap.event.date)} 首次缺口 ${yuan(gap.balance)}"
        path.isEmpty() -> "添加工资、房租、保险等周期收支"
        else -> "未来一年已知收付无缺口"
    }
    fun choose(event: CashEvent) {
        when (val source = event.origin) {
            is CashOrigin.Bill -> ui.go(M5Route.Product(source.accountId, billId = source.billId))
            is CashOrigin.Installment -> ui.go(M5Route.Product(source.accountId, periodId = source.periodId))
            is CashOrigin.Fixed -> showFixed(source.costId, repo, scope, ui)
            null -> event.item?.let { ui.go(M5Route.ScheduleItem(it.rule.id, it.original)) }
        }
    }
    if (standalone == null) {
        val end = state.cycle?.endEpochDay?.let(LocalDate::ofEpochDay)
        val upcoming = path.orEmpty().map { it.event }.filter {
            it.delta != 0L && it.date <= (end ?: cal.until)
        }
        val warning = gap != null || cal.stale.isNotEmpty() || cal.damaged || path == null || cash == null || cash < 0
        PlanAgenda(state, cal.today, upcoming, summary.takeIf { warning || path.isNullOrEmpty() }, warning,
            openCalendar = { ui.go(M5Route.Calendar) }, choose = ::choose)
        return
    }
    if (history) {
        BackHandler(ui.sheet.title == null) { history = false }
        CalendarHistory(cal, ui) { history = false }
        return
    }
    Column(Modifier.fillMaxSize().background(LocalM5Colors.current.bg)) {
        M5FixedTopBar("资金日历", standalone)
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 18.dp)) {
            CalendarBoard(state, visible, path, month, day, summary, ::choose, list,
                onMonth = {
                    month = month.plusMonths(it.toLong())
                    day = null
                    scope.launch { list.scrollToItem(0) }
                }, onDate = { day = it },
                rules = { ui.go(M5Route.Rules) }, history = { history = true },
                runway = { ui.go(M5Route.Runway) })
        }
        M13Footer {
            M13FooterAction("新增计划", enabled = !cal.damaged) {
                showNewRule(cal.today, repo, ui, scope, defaultDay = day ?: maxOf(month.atDay(1), cal.today))
            }
        }
    }
}

@Composable
private fun CalendarHistory(cal: FundsCalendar, ui: M5Ui, back: () -> Unit) {
    val rows = remember(cal) {
        cal.rows.filter { it.original in it.rule.exceptions }.sortedByDescending { it.original }
    }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        M5FixedTopBar("核对记录", back)
        LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (rows.isEmpty()) item { M5EmptyState("calendar", "暂无核对记录", sub = "延期、跳过或收付后在这里查看。") }
            items(rows) { row ->
                val stale = row.rule.exceptions[row.original]?.links?.keys?.any { it in cal.stale } == true
                val status = when {
                    stale -> "关联已失效"
                    row.date != row.original -> "延期至 ${row.date}"
                    else -> row.event().statusLabel()
                }
                M13Group {
                    M13Fact(row.rule.name, if (row.skip) "已跳过" else "剩余 ${yuan(row.remaining)}",
                        "${row.original} · $status\n已结 ${yuan(row.paid)} · 计划 ${yuan(row.amount)}",
                        first = true, minHeight = 74.dp) {
                        ui.go(M5Route.ScheduleItem(row.rule.id, row.original))
                    }
                }
            }
        }
    }
}

@Composable
internal fun CalendarRules(state: DashboardState, repo: MonertiaRepository, ui: M5Ui) {
    val cal = state.calendar
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        M5FixedTopBar("周期规则", ui.back)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { M13Hint("暂停后保留已单独调整或关联的期次。") }
            if (cal == null || cal.damaged) item { M13FormError("计划数据异常，请先检查账本。") }
            else if (cal.rules.isEmpty()) item { M5EmptyState("calendar", "暂无周期规则") }
            else items(cal.rules, key = { it.id }) { rule ->
                val paused = rule.pauses.containsValue(null)
                val action = if (paused) "恢复计划" else "暂停计划"
                val first = rule.expand(rule.first).firstOrNull()
                M13Group {
                    M13Fact(rule.name, "${rule.frequency.label} · ${yuan(rule.amount)}", first = true)
                    M13Hint("${rule.first} 起" + (rule.end?.let { "，至 $it" } ?: "") +
                        (if (rule.income) " · 收入" else " · 支出") + (if (paused) " · 已暂停" else ""))
                    if (rule.prices.isNotEmpty()) {
                        rule.prices.toSortedMap().forEach { (date, price) ->
                            M13Hint("$date 起 · ${yuan(price)}", Modifier.padding(top = 5.dp))
                        }
                    }
                    M13TaskRow("查看首期", if (first == null) "首期在暂停期间" else "", first = true, enabled = first != null) {
                        ui.go(M5Route.ScheduleItem(rule.id, rule.first))
                    }
                    M13TaskRow(action, rule.name) {
                        confirmChange(ui, action, rule.name,
                            if (paused) "从今天起恢复计划。" else "从今天起暂停，保留已调整或关联的期次。",
                            work = { repo.togglePause(rule) })
                    }
                }
            }
        }
        M13Footer {
            M13FooterAction("新增规则", enabled = cal != null && !cal.damaged) {
                if (cal != null) showNewRule(cal.today, repo, ui, scope)
            }
        }
    }
}

internal fun showNewRule(
    today: LocalDate, repo: MonertiaRepository, ui: M5Ui, scope: CoroutineScope,
    seed: Habits.Candidate? = null, defaultDay: LocalDate = today
) {
    ui.sheet.showScene("新增周期收支") { close ->
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var review by rememberSaveable { mutableStateOf(false) }
        val exit = { if (!busy) { if (review) { review = false; error = null } else close() } }
        BackHandler(review || busy) { exit() }
        M13SheetHeader(if (review) "确认周期收支" else "新增周期收支", exit)
        NewRule(defaultDay, seed, review, busy, error, onReview = { review = true }, onSave = { rule ->
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        repo.createRule(rule)
                        close()
                        ui.calendarFocus = rule.first
                        ui.go(M5Route.Calendar)
                        ui.toast("计划已保存")
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message ?: "保存失败" }
                    finally { busy = false }
                }
            }
        })
    }
}

@Composable
private fun NewRule(
    defaultDay: LocalDate, seed: Habits.Candidate?, review: Boolean, busy: Boolean, error: String?,
    onReview: () -> Unit, onSave: (Recurrence) -> Unit
) {
    val id = rememberSaveable { UUID.randomUUID().toString() }
    var name by rememberSaveable { mutableStateOf(seed?.name.orEmpty()) }
    var price by rememberSaveable { mutableStateOf(seed?.amount?.let { BigDecimal.valueOf(it, 2).toPlainString() }.orEmpty()) }
    var first by rememberSaveable { mutableStateOf(seed?.next ?: defaultDay) }
    var end by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var frequency by rememberSaveable { mutableStateOf(Frequency.MONTHLY) }
    var income by rememberSaveable { mutableStateOf(seed?.income ?: false) }
    val until = end.takeUnless { frequency == Frequency.ONCE }
    val n = M5Format.parseYuan(price) ?: 0
    val why = when {
        name.trim().length !in 1..50 -> "名称需为 1 至 50 字"
        n !in 1..99_999_999_999L -> "请核对每期金额"
        first.year !in 1900..2200 || until != null && (until < first || until.year > 2200) -> "请核对首期和截止日"
        else -> null
    }
    val last = LocalDate.of(2200, 12, 31).toEpochDay()
    key(review) {
        M13Form(if (review) "确认保存" else "保存计划", {
            if (why == null) {
                if (!review) onReview()
                else onSave(Recurrence(id, name.trim(), income, first, frequency, n, until))
            }
        }, enabled = why == null, busy = busy, error = error ?: why) {
            if (review) {
                M13PlanAmount(name.trim(), yuan(n), (if (income) "固定收入" else "固定支出") + " · ${frequency.label}")
                M13Group {
                    M13Fact("首期", first.toString(), first = true)
                    if (frequency != Frequency.ONCE) M13Fact("截止日", until?.toString() ?: "长期")
                }
                M13Hint(if (income) "实际到账后再计入现金。" else "本周期的待付金额会预留。已添加的单期支出请勿重复安排。")
            } else M13Fields {
                M13Segments(listOf("固定收入", "固定支出"), if (income) 0 else 1, inset = true) { income = it == 0 }
                M5Input(name, { name = it }, "名称")
                M5Divider()
                M5Input(price, { if (it.length <= 18) price = it }, "每期金额", keyboardType = KeyboardType.Decimal)
                M13Segments(Frequency.entries.map { it.label }, frequency.ordinal, inset = true) { frequency = Frequency.entries[it] }
                M6DateField(first.toEpochDay(), { first = LocalDate.ofEpochDay(it) }, label = "首期",
                    earliestDay = LocalDate.of(1900, 1, 1).toEpochDay(), latestDay = last, hasDate = true)
                if (frequency != Frequency.ONCE) {
                    M5Divider()
                    M6DateField((end ?: first).toEpochDay(), { end = LocalDate.ofEpochDay(it) },
                        label = "截止日（可空）", placeholder = "年 / 月 / 日", earliestDay = first.toEpochDay(),
                        latestDay = last, hasDate = end != null)
                    M13TaskRow("取消截止日", first = true, enabled = end != null) { end = null }
                }
                M13Hint("短月取月末，下一期仍按原日期。预计收入不计入实际余额。")
            }
        }
    }
}
