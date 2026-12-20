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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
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
import java.time.LocalDate
import java.time.ZoneId

private val FixedCost.open get() = status == FixedCostStatus.PLANNED || status == FixedCostStatus.PARTIAL

private fun FixedCost.statusName() = when (status) {
    FixedCostStatus.PARTIAL -> "部分支付"
    FixedCostStatus.PAID -> "已结清"
    FixedCostStatus.CARRIED -> "已承接"
    FixedCostStatus.CYCLE_CLOSED -> "待承接"
    FixedCostStatus.CANCELLED -> "已取消"
    else -> "待支付"
}

@Composable
internal fun FixedCostsScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val cycle = state.cycle
    val active = cycle != null && cycle.status == BudgetCycleStatus.ACTIVE &&
        M5Format.epochDay() in cycle.startEpochDay..cycle.endEpochDay
    val items = remember(state.fixedCosts, cycle?.id) {
        state.fixedCosts.filter { it.cycleId == cycle?.id && it.status !in setOf(FixedCostStatus.CANCELLED, FixedCostStatus.CARRIED) }
            .sortedWith(compareBy({ it.status == FixedCostStatus.PAID }, { it.dueAt ?: Long.MAX_VALUE }, { it.id }))
    }
    val pending = items.filter { it.open || it.status == FixedCostStatus.CYCLE_CLOSED }
    M5DataChildPage("固定支出", ui.back, footer = {
        M13Footer {
            M13FooterAction(if (active) "新增固定支出" else "周期记录") {
                if (cycle == null || !active) ui.go(M5Route.Cycles)
                else ui.sheet.showForm("新增单期支出") { close -> FixedCostEditor(cycle.id, null, repo, scope, ui, close) }
            }
        }
    }) {
        Row(Modifier.fillMaxWidth().padding(top = 5.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (cycle?.status == BudgetCycleStatus.CLOSED) "待承接" else "本期待付",
                Modifier.weight(1f), color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold, lineHeight = 21.sp)
            M13Hint("${items.size} 项")
        }
        M13Amount(M5Format.yuan(pending.sumExactOf { it.outstandingAtClose() }), color = c.ink)
        Spacer(Modifier.height(12.dp))
        if (items.isEmpty()) M13Group {
            M13Hint(if (active) "本期没有单期固定支出。" else "请先开启新周期。", Modifier.padding(vertical = 16.dp))
        }
        for (cost in items) {
            val due = cost.dueAt?.let { LocalDate.ofEpochDay(M5Format.epochDay(it)).toString() } ?: "日期未定"
            val paid = cost.status == FixedCostStatus.PAID
            Column(Modifier.fillMaxWidth().m13Paper(false).m5Pressable(shape = RoundedCornerShape(22.dp)) { showFixed(cost.id, repo, scope, ui) }
                .padding(horizontal = 16.dp, vertical = 17.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(cost.name, Modifier.weight(1f), color = c.ink, fontSize = 16.sp,
                        lineHeight = 22.sp, fontWeight = FontWeight.Bold)
                    M13Hint(due)
                    M5Icon("chev", c.sub, 16.dp)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(cost.statusName(), Modifier.weight(1f), color = c.ink, fontSize = 14.sp)
                    M13Amount(M5Format.yuan(if (paid) cost.paidCents else cost.outstandingAtClose()),
                        Modifier.fillMaxWidth(.67f), size = 22f, color = c.ink, fractional = false,
                        align = androidx.compose.ui.text.style.TextAlign.End)
                }
                M13Track(if (paid) 1f else cost.paidCents.toFloat() / cost.plannedCents.coerceAtLeast(1))
                M13Captions("已付 ${M5Format.yuan(cost.paidCents)}", "计划 ${M5Format.yuan(cost.plannedCents)}")
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

internal fun showFixed(id: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    ui.sheet.showScene("固定支出") { close -> FixedItemSheet(id, repo, scope, ui, close) }
}

@Composable
private fun FixedCostEditor(
    cycleId: Long, original: FixedCost?, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf(original?.name.orEmpty()) }
    var amount by rememberSaveable { mutableStateOf(original?.plannedCents?.let(::plainYuan).orEmpty()) }
    var day by rememberSaveable { mutableStateOf(original?.dueAt?.let { M5Format.epochDay(it) }) }
    var note by rememberSaveable { mutableStateOf(original?.note.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember(name, amount, day, note) { mutableStateOf<String?>(null) }
    val cents = M5Format.parseYuan(amount) ?: 0
    val warning = when {
        name.isBlank() || cents <= 0L -> "请填写名称和计划金额"
        original != null && cents < original.paidCents -> "已支付 ${M5Format.yuan(original.paidCents)}"
        else -> null
    }
    fun save() {
        if (busy || warning != null) return
        val due = day?.let { LocalDate.ofEpochDay(it).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }
        val title = name.trim()
        val memo = note.trim()
        busy = true
        scope.launch {
            runCatching {
                if (original == null) repo.addFixedCost(title, cents, due, memo, cycleId)
                else repo.updateFixedCost(original.id, title, cents, due, memo, reviewed = original)
            }.onSuccess {
                close()
                ui.toast("固定支出已保存")
            }.onFailure { error = it.message ?: "保存失败" }
            busy = false
        }
    }
    M13Form("保存固定支出", ::save, warning == null, busy, error ?: warning) {
        M13Fields {
            Spacer(Modifier.height(1.dp))
            M5Input(name, { name = it }, "名称", enabled = !busy)
            M5Divider()
            M5Input(amount, { if (it.length <= 18) amount = it }, "计划金额", keyboardType = KeyboardType.Decimal, enabled = !busy)
            M5Divider()
            M6DateField(day ?: 0, { day = it }, label = "到期日", placeholder = "请选择日期（选填）")
            M13TaskRow("清除日期", first = true, enabled = !busy && day != null) { day = null }
            M5Divider()
            M5Input(note, { note = it }, "备注", enabled = !busy)
        }
    }
}

@Composable
private fun FixedItemSheet(fixedId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val cost = state.fixedCosts.firstOrNull { it.id == fixedId }
    if (cost == null) {
        M13SheetHeader("固定支出", close)
        M13Form("关闭", close) { M13Hint("这笔固定支出已失效") }
        return
    }
    val same = state.cycle?.id == cost.cycleId
    val active = same && state.cycle?.status == BudgetCycleStatus.ACTIVE
    val editable = active && cost.open
    val remaining = cost.outstandingAtClose()
    val payable = editable && remaining > 0L
    val canReverse = same && cost.paidTxId != null && cost.status !in setOf(FixedCostStatus.CANCELLED, FixedCostStatus.CARRIED)
    var payments by remember(cost) { mutableStateOf<List<FixedPayment>>(emptyList()) }
    var detailError by remember(cost) { mutableStateOf<String?>(null) }
    LaunchedEffect(cost) {
        try { payments = repo.fixedPayments(fixedId) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { detailError = e.message ?: "支付记录加载失败" }
    }
    var credit by rememberSaveable { mutableStateOf(false) }
    val accounts = state.accountViews.filter { !it.archived &&
        it.kind == (if (credit) AccountKind.CREDIT else AccountKind.CASH) }
    var cashId by rememberSaveable { mutableStateOf(state.defaultAccountId?.takeIf { id -> accounts.any { it.id == id } }
        ?: accounts.firstOrNull()?.id) }
    var creditId by rememberSaveable { mutableStateOf(state.accountViews.firstOrNull {
        !it.archived && it.kind == AccountKind.CREDIT }?.id) }
    val chosen = accounts.firstOrNull { it.id == if (credit) creditId else cashId }
    val product = if (credit) state.credit?.products?.firstOrNull { it.accountId == chosen?.id } else null
    var amount by rememberSaveable(cost.id, cost.updatedAt) { mutableStateOf(plainYuan(remaining)) }
    val actual = M5Format.parseYuan(amount) ?: 0
    val partial = actual in 1L until remaining
    var keep by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf("") }
    var error by remember(task, credit, chosen?.id, amount, keep) { mutableStateOf<String?>(null) }
    val action = when (task) {
        "edit" -> "修改固定支出"
        "reverse" -> "撤销最近支付"
        "cancel" -> "取消固定支出"
        else -> "固定支出"
    }
    val exit = { if (!busy) { if (task.isEmpty()) close() else task = "" } }
    BackHandler(task.isNotEmpty() || busy) { exit() }
    M13SheetHeader(action, exit)
    if (task == "edit") {
        FixedCostEditor(cost.cycleId, cost, repo, scope, ui, close)
        return
    }
    val warning = when {
        !payable || task.isNotEmpty() -> null
        actual <= 0 -> "请输入本次实付金额"
        chosen == null -> if (credit) "请选择信用产品" else "请选择现金账户"
        !credit && chosen.balanceCents < actual -> "${chosen.name} 余额不足，可用 ${M5Format.signedMoney(chosen.balanceCents)}"
        else -> null
    }
    fun runTask() {
        if (busy || warning != null) return
        val intent = task
        if (intent.isEmpty() && !payable) return close()
        val viaCredit = credit
        val continuePayment = keep
        busy = true
        scope.launch {
            runCatching {
                when (intent) {
                    "reverse" -> {
                        repo.reverseFixedPayment(cost.id, reviewed = cost)
                        "已撤销最近支付"
                    }
                    "cancel" -> {
                        repo.cancelFixedCost(cost.id, reviewed = cost)
                        "已取消固定支出"
                    }
                    else -> {
                        val account = requireNotNull(chosen)
                        val result = repo.payFixedCostDetailed(cost.id, actual, account.id, viaCredit,
                            continueRemaining = continuePayment, reviewed = cost, reviewedBalance = account.balanceCents)
                        if (result.status == "PARTIAL") "已付 ${M5Format.yuan(actual)}，剩余 ${M5Format.yuan(remaining - actual)}"
                        else "已记录${if (viaCredit) "信用" else "现金"}支付 ${M5Format.yuan(actual)}"
                    }
                }
            }.onSuccess { close(); ui.toast(it) }.onFailure { error = it.message ?: "请重新核对支付" }
            busy = false
        }
    }
    if (task.isNotEmpty()) {
        val reverse = task == "reverse"
        val latest = payments.firstOrNull { it.id == cost.paidTxId }
        M13Form("确认$action", ::runTask, if (reverse) canReverse && latest?.active == true else editable,
            busy, error ?: detailError, destructive = true) {
            M13Fields {
                M13Fact(cost.name, if (reverse) latest?.amount?.let(M5Format::yuan) ?: "—" else M5Format.yuan(remaining), first = true)
                M13Hint(if (reverse) "撤销支付 #${cost.paidTxId}，恢复对应待付金额。"
                    else "释放未付部分，已付记录保留。")
                if (reverse && latest?.credit == true) M13TaskRow("查看信用产品", enabled = latest.account != null) {
                    latest.account?.let { close(); ui.go(M5Route.Product(it)) }
                }
                M13TaskRow("返回核对", enabled = !busy) { task = "" }
            }
        }
        return
    }
    M13Form(if (payable) "记录支付" else "关闭", ::runTask, warning == null, busy, error ?: warning) {
        Column(Modifier.fillMaxWidth().m13Paper(false).background(Brush.linearGradient(listOf(c.soft, c.hero, c.glow)))
            .padding(17.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(cost.name, color = c.heroInk, fontSize = 15.sp, lineHeight = 22.sp)
            M13Amount(if (payable) "待付 ${M5Format.yuan(remaining)}" else cost.statusName(), size = 25f,
                color = c.heroInk, fractional = false)
            Text("计划 ${M5Format.yuan(cost.plannedCents)} · 已付 ${M5Format.yuan(cost.paidCents)}",
                color = c.heroInk, fontSize = 13.sp, lineHeight = 20.sp)
            if (cost.note.isNotBlank()) Text(cost.note, color = c.heroInk, fontSize = 13.sp)
        }
        if (editable) M13Fields {
            if (payable) {
                M5Input(amount, { if (it.length <= 18) amount = it }, "本次实付", keyboardType = KeyboardType.Decimal, enabled = !busy)
                M13Segments(listOf("现金支付", "信用支付"), if (credit) 1 else 0, enabled = !busy, inset = true) { credit = it == 1 }
                if (accounts.isEmpty()) {
                    M13TaskRow(if (credit) "添加信用产品" else "添加现金账户", first = true, enabled = !busy) {
                        close(); ui.go(if (credit) M5Route.Credit else M5Route.Accounts)
                    }
                } else {
                    fun choice(a: AccountView) = if (credit) a.name else a.balanceOption()
                    M5SelectField(if (credit) "信用产品" else "现金账户", chosen?.let(::choice).orEmpty(),
                        accounts.map { it.id.toString() to choice(it) },
                        { if (credit) creditId = it.toLong() else cashId = it.toLong() }, enabled = !busy)
                }
                if (partial) M5SwitchRow("剩余继续待付", "${M5Format.yuan(remaining - actual)} · " +
                    if (keep) "保留预留" else "不再支付，释放预留", keep, { keep = it })
                if (product != null) {
                    val prepaid = product.prepaidCents.coerceIn(0, actual.coerceAtLeast(0))
                    M13Hint("欠款 ${M5Format.yuan(product.debtCents)} · 未出账 ${M5Format.yuan(product.unbilledCents)}")
                    if (actual > 0) M13Hint("本次新增欠款 ${M5Format.yuan(actual - prepaid)}" +
                        if (prepaid > 0) " · 溢缴抵扣 ${M5Format.yuan(prepaid)}" else " · 现金不变")
                }
                if (actual > remaining) M13Hint("超出计划 ${M5Format.yuan(actual - remaining)}" +
                    if (!credit) "，计入今日日常消费。" else "。")
            }
            Column {
                M13TaskRow("修改", first = true, enabled = !busy) { task = "edit" }
                M13TaskRow("取消固定支出", "释放未付部分", danger = true, enabled = !busy) { task = "cancel" }
            }
        }
        if (payments.isNotEmpty() || canReverse) M13Group {
            payments.forEachIndexed { index, line ->
                M13TaskRow((if (line.active) "已付" else "已撤销") + " #${line.id}",
                    M5Format.yuan(line.amount) + if (line.credit) " · 信用支付" else " · 现金支付", first = index == 0,
                    enabled = !busy) { close(); ui.go(M5Route.TxDetail(line.id)) }
            }
            if (canReverse) M13TaskRow("撤销最近支付", danger = true, enabled = !busy && payments.isNotEmpty()) { task = "reverse" }
        }
        M13FormError(detailError)
    }
}
