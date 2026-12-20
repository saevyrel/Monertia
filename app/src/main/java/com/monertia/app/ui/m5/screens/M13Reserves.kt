package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun ReserveScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val budget = state.budget?.takeIf { it.status == BudgetStatus.ACTIVE || it.status == BudgetStatus.ESTIMATED }
    val credit = state.credit
    val full = credit?.state == CreditState.ESTIMATED
    val debt = credit?.totals?.debtCents ?: 0L
    val canEstimate = debt > 0 && credit != null && !(credit.dataComplete && credit.overviewConfirmed) &&
        credit.state in setOf(CreditState.LEGACY, CreditState.INCOMPLETE, CreditState.UNKNOWN)
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun update(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            runCatching { action() }.onFailure { error = it.message ?: "设置失败，请重试" }
            busy = false
        }
    }
    M5DataChildPage("应还预留范围", ui.back) {
        Spacer(Modifier.height(4.dp))
        val days = listOf(30, 60, 90)
        val legacy = budget?.forward == null
        val amount = budget?.let { Math.addExact(it.m6CreditReservedCents, it.m6UnbilledReservedCents) }
        val end = budget?.m6WindowEndEpochDay?.let { LocalDate.ofEpochDay(it) }
        val cutoff = credit?.let { LocalDate.ofEpochDay(M5Format.epochDay() + it.hDays) }
        M13PlanAmount("信用预留", amount?.let(M5Format::yuan) ?: "—", when {
            budget == null -> "暂无进行中的预算"
            full -> "全部已知欠款"
            else -> "截至 $end"
        })
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth().m13Paper(false).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!legacy) M13Hint("信用管理 · 近期范围")
            M13Segments(days.map { "$it 天" }, days.indexOf(state.coverageDays), inset = true,
                enabled = !busy) { i ->
                if (days[i] != state.coverageDays) update { repo.setCoverageDays(days[i]) }
            }
            if (!legacy || (credit?.hDays ?: 0) > state.coverageDays || state.coverageDays !in days)
                M13Hint("近期应还至 $cutoff" + if (credit != null && credit.hDays > state.coverageDays) "，按更晚的目标日或收入日计算。" else "")
            if (budget != null) {
                M13Hint(when {
                    full -> "已按全部已知欠款预留。"
                    !legacy -> "本期预算至 $end，含本期应还和已发生未出账。"
                    else -> "包含范围内应还和已发生未出账。"
                })
                Column {
                    var first = true
                    for (p in credit?.products.orEmpty()) {
                        val covered = budget.creditCoveredByAccount[p.accountId] ?: continue
                        M13Fact(p.name, M5Format.yuan(covered), first = first,
                            sub = if (p.unallocatedCents > 0) "待分配 ${M5Format.yuan(p.unallocatedCents)}" else "",
                            minHeight = 40.dp) { ui.go(M5Route.Product(p.accountId)) }
                        first = false
                    }
                    if (budget.m6FutureDueCents > 0 && !full) M13Fact("更晚到期", M5Format.yuan(budget.m6FutureDueCents))
                }
            } else M13TaskRow("周期记录", first = true) { ui.go(M5Route.Cycles) }
        }
        Spacer(Modifier.height(12.dp))
        M13Group {
            when {
                full -> M13TaskRow("取消全额预留", M5Format.yuan(debt), first = true, enabled = !busy) {
                    update { repo.clearFullReserveEstimate() }
                }
                canEstimate -> M13TaskRow("预留全部已知欠款", M5Format.yuan(debt), first = true, enabled = !busy) {
                    update { repo.selectFullReserveEstimate() }
                }
                else -> M13Hint(when {
                    credit == null -> "信用信息待核对"
                    debt <= 0 -> "暂无已知欠款"
                    else -> "信用资料已确认，按到期日预留。"
                }, Modifier.padding(vertical = 15.dp))
            }
            M13TaskRow("最近到期与已留金额") { ui.go(M5Route.Credit) }
            M13TaskRow("预算模式") { showBudgetModes(ui, repo) }
        }
        M13FormError(error)
        if (budget != null) {
            Spacer(Modifier.height(12.dp))
            M13Group {
                M13Fact(if (full) "全部已知欠款" else "应还净额", M5Format.yuan(budget.m6CreditReservedCents), first = true)
                if (!full) M13Fact("未出账净额", M5Format.yuan(budget.m6UnbilledReservedCents))
                M13Fact("临时预留重叠", M5Format.yuan(budget.m6TempOverlapCents)) { ui.go(M5Route.Temporary) }
            }
        }
    }
}

@Composable
internal fun TemporaryScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val budget = state.budget
    val today = M5Format.epochDay()
    val all = state.storedReserves.filter { it.effectiveCents > 0 }
    val (active, expired) = all.partition { (it.expiresAtEpochDay ?: Long.MAX_VALUE) >= today }
    fun edit(row: TempReserve?) {
        ui.sheet.showScene(if (row == null) "新增临时预留" else "临时预留") { close ->
            TempReserveSheet(repo, scope, ui, close, row)
        }
    }
    M5DataChildPage("临时预留", ui.back, footer = {
        M13Footer {
            if (active.size >= MAX_TEMP_RESERVES) M13Hint("最多 20 笔，请先释放一笔。")
            M13FooterAction("新增临时预留", enabled = active.size < MAX_TEMP_RESERVES) { edit(null) }
        }
    }) {
        Spacer(Modifier.height(4.dp))
        M13PlanAmount("追加预留", M5Format.yuan(budget?.m6TempReservedCents ?: 0),
            if (budget?.status in setOf(BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED))
                "与信用预留重叠 ${M5Format.yuan(budget?.m6TempOverlapCents ?: 0)}" else "暂无进行中的预算")
        Spacer(Modifier.height(12.dp))
        M13Group {
            if (active.isEmpty()) M13Hint("暂无临时预留", Modifier.padding(vertical = 16.dp))
            active.forEachIndexed { i, row ->
                val product = row.creditAccountId?.let { id -> state.accountViews.firstOrNull { it.id == id }?.name ?: "原产品已失效" }
                val purpose = if (product == null) "通用" else product + if (row.autoSettle) " · 替应还预留" else " · 长期缓冲"
                M13TaskRow(row.note.ifBlank { product ?: "通用预留" }, buildString {
                    append("$purpose · 剩余 ${M5Format.yuan(row.effectiveCents)}")
                    if (row.appliedSettledCents > 0) append(" · 已核销 ${M5Format.yuan(row.appliedSettledCents)}")
                    row.expiresAtEpochDay?.let { append(" · 至 ${LocalDate.ofEpochDay(it)}") }
                }, first = i == 0) { edit(row) }
            }
        }
        Spacer(Modifier.height(12.dp))
        M13Group { M13TaskRow("应还预留范围", first = true) { ui.go(M5Route.Reserve) } }
        if (expired.isNotEmpty()) {
            var show by rememberSaveable { mutableStateOf(false) }
            Spacer(Modifier.height(12.dp))
            M13Disclosure("已过期 · ${expired.size}", show, { show = !show }) {
                expired.forEachIndexed { i, row ->
                    M13TaskRow(row.note.ifBlank { "临时预留" }, "已于 ${LocalDate.ofEpochDay(row.expiresAtEpochDay!!)} 到期",
                        first = i == 0) { edit(row) }
                }
            }
        }
    }
}

@Composable
private fun TempReserveSheet(
    repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit, editing: TempReserve?
) {
    val state by repo.dashboard.collectAsState()
    val today = M5Format.epochDay()
    val products = state.accountViews.filter { it.kind == AccountKind.CREDIT && !it.archived }
    val budget = state.budget
    var amount by rememberSaveable { mutableStateOf(editing?.amountCents?.let(::plainYuan).orEmpty()) }
    val cents = M5Format.parseYuan(amount) ?: 0L
    var note by rememberSaveable { mutableStateOf(editing?.note.orEmpty()) }
    var product by rememberSaveable { mutableStateOf(editing?.creditAccountId) }
    var auto by rememberSaveable { mutableStateOf(editing?.autoSettle ?: true) }
    var expiry by rememberSaveable { mutableStateOf(editing?.expiresAtEpochDay) }
    var error by remember(amount, product, note, expiry, auto) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var release by remember { mutableStateOf(false) }
    val chosen = products.firstOrNull { it.id == product }
    val stale = editing != null && state.storedReserves.none { it == editing }
    val issue = when {
        stale -> "预留已变化，请返回核对"
        release -> null
        cents <= 0 -> "请输入有效金额"
        product != null && chosen == null -> "原产品已失效，请重新选择"
        (expiry ?: today) < today -> "请选择今天或之后的日期"
        else -> null
    }
    val candidate = TempReserve(editing?.id ?: -1, cents, note, product, editing?.createdAt ?: 0, expiry,
        auto && product != null, minOf(cents.coerceAtLeast(0L), editing?.settledCents ?: 0))
    val rows = state.storedReserves.filterNot { it.id == editing?.id } + candidate
    val trial = if (budget != null && budget.status in setOf(BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED) && issue == null)
        CashflowBudgetEngine.tempReserveCalc(rows, budget.creditCoveredByAccount, today) else null
    fun save() {
        if (issue != null || busy) return
        val remove = release
        busy = true
        scope.launch {
            runCatching {
                when {
                    remove && editing != null -> {
                        check(repo.releaseTempReserve(editing.id, reviewed = editing)) { "预留已释放或核销" }
                        "预留已释放"
                    }
                    editing == null -> {
                        repo.addTempReserve(cents, candidate.note, candidate.creditAccountId,
                            candidate.expiresAtEpochDay, candidate.autoSettle)
                        "临时预留已添加"
                    }
                    else -> {
                        repo.replaceTempReserve(editing.id, cents, candidate.note, candidate.creditAccountId,
                            candidate.expiresAtEpochDay, candidate.autoSettle, reviewed = editing)
                        "预留已更新"
                    }
                }
            }.onSuccess { close(); ui.toast(it) }.onFailure { error = it.message ?: "保存失败" }
            busy = false
        }
    }
    val back = { if (!busy) { if (release) release = false else close() } }
    BackHandler(release || busy) { back() }
    M13SheetHeader(when { release -> "释放预留"; editing == null -> "新增临时预留"; else -> "临时预留" }, back)
    if (release && editing != null) {
        M13Form("确认释放", ::save, issue == null, busy, error ?: issue, destructive = true) {
            M13Group {
                M13Fact(editing.note.ifBlank { "剩余预留" }, M5Format.yuan(editing.effectiveCents), first = true)
                M13Hint("释放后，撤销旧还款不会恢复这笔预留。", Modifier.padding(bottom = 12.dp))
                M13TaskRow("返回修改", enabled = !busy) { release = false }
            }
        }
        return
    }
    M13Form(if (editing == null) "添加临时预留" else "保存修改", ::save, issue == null, busy, error ?: issue) {
        M13Fields {
            M5Input(amount, { if (it.length <= 18) amount = it }, "预留金额", keyboardType = KeyboardType.Decimal, enabled = !busy)
            M5Divider()
            M5Input(note, { note = it.take(60) }, "备注", enabled = !busy)
            M5Divider()
            M5SelectField("关联产品", chosen?.name ?: if (product == null) "通用预留" else "请选择产品",
                listOf("" to "通用预留") + products.map { it.id.toString() to it.name },
                { product = it.toLongOrNull(); auto = true }, enabled = !busy)
            if (chosen != null) {
                M13Segments(listOf("替应还预留", "长期缓冲"), if (auto) 0 else 1, enabled = !busy, inset = true) { auto = it == 0 }
                M13Hint(if (auto) "随这项产品的还款核销，撤销还款时恢复。" else "还清后继续保留。")
                M13Fact("产品已覆盖", M5Format.yuan(budget?.creditCoveredByAccount?.get(chosen.id) ?: 0), first = true)
            } else if (product == null) M13Hint("通用预留不随还款核销。")
            if (editing != null) M13Fact("已核销", M5Format.yuan(editing.appliedSettledCents))
            if (trial != null) M13Fact("保存后合计追加", M5Format.yuan(trial.counted))
            M6DateField(expiry ?: 0L, { expiry = it }, label = "有效至（选填）", earliestDay = today, placeholder = "长期有效")
            if (expiry != null) M13TaskRow("清除日期", first = true) { expiry = null }
        }
        if (editing != null) M13Group {
            M13TaskRow("释放这笔临时预留", "撤销旧还款也不会恢复这笔预留", first = true,
                danger = true, enabled = !busy && !stale) { release = true }
        }
    }
}

@Composable
internal fun EmergencySheet(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val state by repo.dashboard.collectAsState()
    val b = state.budget
    val balance = state.emergency?.balanceAt(System.currentTimeMillis()) ?: b?.emergencyCents ?: 0L
    val target = state.emergency?.targetCents ?: 0L
    var draw by rememberSaveable { mutableStateOf(false) }
    var amount by rememberSaveable { mutableStateOf("") }
    var goal by rememberSaveable(target) { mutableStateOf(plainYuan(target)) }
    var error by remember(draw, amount, goal) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val cap = if (draw) balance else b?.let { emergencyLimit(it.cashCents, it.availableCents, balance, it.reserveCents) } ?: 0
    val cents = M5Format.parseYuan(amount) ?: 0
    val issue = when {
        cents <= 0 -> "请输入有效金额"
        cents > cap -> if (draw) "超过应急金余额" else "超过可补充金额"
        else -> null
    }
    val goalCents = M5Format.parseYuan(goal)
    val withdrawing = draw
    fun save(setTarget: Boolean) {
        if (busy || (!setTarget && issue != null)) return
        if (setTarget && (goalCents == null || goalCents < 0)) {
            error = "目标金额应为零或正数"
            return
        }
        busy = true
        scope.launch {
            runCatching {
                when {
                    setTarget -> repo.setEmergencyTarget(requireNotNull(goalCents))
                    withdrawing -> repo.drawEmergency(cents, reviewedBalance = balance)
                    else -> repo.topUpEmergency(cents, reviewedBalance = balance)
                }
            }.onSuccess {
                if (!setTarget) amount = ""
                ui.toast(when { setTarget -> "应急金目标已保存"; withdrawing -> "已动用应急金"; else -> "已补充应急金" })
            }.onFailure { error = it.message ?: "请重新核对应急金额" }
            busy = false
        }
    }
    M13Form(if (draw) "动用回日常" else "补充应急金", { save(false) }, issue == null, busy,
        error ?: issue?.takeIf { amount.isNotEmpty() }) {
        M13PlanAmount("应急金余额", M5Format.yuan(balance), "目标 ${M5Format.yuan(target)} · 现金总额不变")
        M13Fields {
            M13Segments(listOf("补充", "动用"), if (draw) 1 else 0, enabled = !busy, inset = true) { draw = it == 1 }
            M5Input(amount, { if (it.length <= 18) amount = it }, if (draw) "动用金额" else "补充金额",
                keyboardType = KeyboardType.Decimal, enabled = !busy)
            M13Fact(if (draw) "可动用" else "可补充", M5Format.yuan(cap), first = true, minHeight = 38.dp)
        }
        M13Fields {
            M5Input(goal, { if (it.length <= 18) goal = it }, "目标金额", keyboardType = KeyboardType.Decimal, enabled = !busy)
            M13TaskRow("保存目标", goalCents?.let(M5Format::yuan) ?: "请核对金额", first = true, enabled = !busy) { save(true) }
            if (target > 0) M13Fact("距目标", M5Format.yuan((target - balance).coerceAtLeast(0)), minHeight = 38.dp)
        }
        val paid = state.calendar?.transactions.orEmpty().filter { tx ->
            tx.status == TxStatus.POSTED && tx.type == TxType.EXPENSE_CASH && !tx.historicalOnly &&
                tx.allocations.any { it.funding == Funding.EMERGENCY }
        }.sortedByDescending { it.occurredAt }
        M13Section("应急支出")
        M13Group {
            if (paid.isEmpty()) M13Hint("暂无应急支出", Modifier.padding(vertical = 16.dp))
            paid.forEachIndexed { index, tx ->
                M13Fact(tx.merchant?.takeIf { it.isNotBlank() } ?: "应急支出 #${tx.id}",
                    M5Format.yuan(tx.allocations.filter { it.funding == Funding.EMERGENCY }.sumExactOf { it.amountCents }),
                    M5Format.dateTimeShort(tx.occurredAt), first = index == 0) {
                    if (!busy) { close(); ui.go(M5Route.TxDetail(tx.id)) }
                }
            }
        }
    }
}
