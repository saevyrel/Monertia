package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun CashOverview(title: String, detail: String, balance: Long, accounts: List<AccountView> = emptyList()) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().m13Arc().padding(20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, Modifier.weight(1f), color = c.heroInk, fontSize = 13.sp,
                lineHeight = 19.sp, fontWeight = FontWeight.Bold)
            Text(detail, color = c.heroInk, fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
        }
        M13Amount(M5Format.signedMoney(balance), Modifier.fillMaxWidth().padding(top = 12.dp), 38f, c.heroInk)
        val positive = accounts.filter { it.balanceCents > 0 }
        if (positive.isNotEmpty()) {
            val palette = if (c.dark) listOf(0xFF94EDCC, 0xFFADC8FF, 0xFFE1B0FC)
                else listOf(0xFF227961, 0xFF315897, 0xFF8760A6)
            // Geometry only. The signed total comes from the ledger, including overdrawn accounts.
            Canvas(Modifier.fillMaxWidth().padding(top = 19.dp).height(7.dp).clip(RoundedCornerShape(6.dp))) {
                val gap = (size.width / (positive.size * 4f)).coerceAtMost(3.dp.toPx())
                val scale = (size.width - gap * (positive.size - 1)) / positive.sumOf { it.balanceCents.toDouble() }
                var left = 0f
                positive.forEachIndexed { i, account ->
                    val width = (scale * account.balanceCents).toFloat()
                    drawRect(Color(palette[i % 3]), androidx.compose.ui.geometry.Offset(left, 0f),
                        androidx.compose.ui.geometry.Size(width, size.height))
                    left += width + gap
                }
            }
            if (accounts.any { it.balanceCents < 0 }) Text("色带仅显示正余额占比", color = c.heroInk,
                modifier = Modifier.padding(top = 6.dp), fontSize = 12.sp)
        }
    }
}

@Composable
fun M5AccountsScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    var showArchived by rememberSaveable { mutableStateOf(false) }
    val cash = state.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
    val archived = state.accountViews.filter { it.archived }
    val total = state.budget?.cashCents ?: cash.sumExactOf { it.balanceCents }
    M5DataChildPage("账户与对账", ui.back, footer = {
        M13Footer {
            M13FooterAction("添加现金账户") {
                ui.sheet.showForm("添加现金账户") { close -> AddAccountSheetContent(state, repo, scope, ui, close) }
            }
        }
    }) {
        Spacer(Modifier.height(6.dp))
        CashOverview("可用现金合计", "${cash.size} 个现金账户", total, cash)
        Spacer(Modifier.height(16.dp))
        if (cash.isEmpty()) M5EmptyState("wallet", "还没有现金账户", sub = "添加可用于记账的银行卡或零钱账户。")
        else M13Group {
            cash.forEachIndexed { index, acc -> AccountRow(acc, index == 0) { ui.go(M5Route.AccountDetail(acc.id)) } }
        }
        Spacer(Modifier.height(14.dp))
        M13Group {
            M13Row("target", "核对全部余额", state.lastReconcileAt?.let { "上次核对 · ${M5Format.dateTimeShort(it)}" }
                ?: "逐账户校准", tone = M13Tone.Mint, first = true, minHeight = 64.dp) {
                ui.go(M5Route.Reconcile)
            }
            M13Row("transfer", "内部转账", tone = M13Tone.Mint, minHeight = 60.dp) {
                ui.sheet.showScene("内部转账") { close -> InternalTransferSheet(repo, scope, ui, close) }
            }
            M13Row("credit", "信用产品", state.credit?.products?.size?.let { "$it 个产品" }.orEmpty(),
                tone = M13Tone.Mint, minHeight = 64.dp) { ui.go(M5Route.Credit) }
        }
        M13Disclosure("归档账户 · ${archived.size}", showArchived, { showArchived = !showArchived }, Modifier.padding(top = 14.dp)) {
            if (archived.isEmpty()) M13Hint("暂无归档账户", Modifier.padding(top = 12.dp))
            else {
                archived.forEachIndexed { i, acc -> AccountRow(acc, i == 0) { ui.go(M5Route.AccountDetail(acc.id)) } }
                M13Hint("归档账户保留历史流水。恢复后可重新用于记账与预算。")
            }
        }
    }
}

@Composable
private fun AccountRow(acc: AccountView, first: Boolean, onClick: () -> Unit) {
    val bank = acc.type == ManageAccountType.BANK
    M13Row(if (bank) "bank" else if (acc.kind == AccountKind.CREDIT) "credit" else "wallet", acc.name,
        when {
            acc.archived -> "已归档"
            acc.isDefault -> "默认账户"
            else -> acc.type.label
        }, M5Format.signedMoney(acc.balanceCents), if (bank) M13Tone.Blue else M13Tone.Mint,
        first = first, tailColor = LocalM5Colors.current.ink, minHeight = 64.dp, onClick = onClick)
}

internal fun AccountView.balanceOption() = "$name · ${M5Format.signedMoney(balanceCents)}"

@Composable
private fun InternalTransferSheet(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val current by repo.dashboard.collectAsState()
    val accounts = current.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
    var fromId by remember { mutableStateOf(accounts.firstOrNull()?.id) }
    var toId by remember { mutableStateOf(accounts.getOrNull(1)?.id) }
    var text by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var date by remember { mutableLongStateOf(M5Format.epochDay()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    if (adding) {
        val cancel = { adding = false }
        BackHandler { cancel() }
        M13SheetHeader("添加现金账户", cancel)
        AddAccountSheetContent(current, repo, scope, ui, cancel) { id ->
            if (fromId == null) fromId = id else toId = id
            error = null
        }
        return
    }
    val from = accounts.firstOrNull { it.id == fromId }
    val to = accounts.firstOrNull { it.id == toId }
    val cents = M5Format.parseYuan(text) ?: 0L
    var reviewed by remember(fromId, toId, text, date) { mutableStateOf<MonertiaRepository.TransferReview?>(null) }
    val warning = when {
        accounts.size < 2 -> "请先添加两个现金账户"
        from == null || to == null -> "请选择转出和转入账户"
        from.id == to.id -> "转出和转入账户必须不同"
        text.isNotEmpty() && cents <= 0 -> "输入正数，最多两位小数"
        cents > from.balanceCents && date == M5Format.epochDay() -> "转账金额超过账户余额"
        date > M5Format.epochDay() -> "只能记录已经发生的转账"
        else -> null
    }
    fun submit() {
        if (busy || warning != null || from == null || to == null || cents <= 0) return
        val now = System.currentTimeMillis()
        val whenPaid = if (date == M5Format.epochDay(now)) now else LocalDate.ofEpochDay(date)
            .plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() - 1
        val memo = note.trim()
        busy = true
        scope.launch {
            runCatching { repo.addManualTransfer(cents, from.id, to.id, whenPaid, memo, checkCashAccounts = true, reviewed = reviewed) }
                .onSuccess { close(); ui.toast("已转账 ${M5Format.yuan(cents)}") }
                .onFailure {
                    reviewed = (it as? MonertiaRepository.ReviewTransfer)?.review
                    error = it.message ?: "转账失败，请重试"
                }
            busy = false
        }
    }
    M13SheetHeader("内部转账", { if (!busy) close() })
    M13Form(if (reviewed == null) "保存转账" else "确认补记转账", ::submit, warning == null && cents > 0, busy, error ?: warning) {
        M13Fields {
            M5Input(text, { if (it.length <= 14) text = it; error = null },
                label = "金额", placeholder = "0.00", keyboardType = KeyboardType.Decimal, enabled = !busy)
            M5Divider()
            val options = accounts.map { it.id.toString() to it.balanceOption() }
            M5SelectField("转出", from?.balanceOption().orEmpty(), options,
                { fromId = it.toLong(); error = null }, enabled = !busy)
            M5Divider()
            M5SelectField("转入", to?.balanceOption().orEmpty(), options,
                { toId = it.toLong(); error = null }, enabled = !busy)
            M5Divider()
            M6DateField(date, { date = it; error = null }, label = "实际转账日", latestDay = M5Format.epochDay())
            M13Fact("添加现金账户", first = true) { if (!busy) adding = true }
            M13Hint("两端一起记入，不计收入或消费。")
        }
        var more by remember { mutableStateOf(false) }
        M13Disclosure("备注（选填）", more, { more = !more }) {
            M5Input(note, { note = it.take(60) }, placeholder = "转账备注", enabled = !busy)
        }
    }
}

@Composable
private fun AddAccountSheetContent(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    added: (Long) -> Unit = {}
) {
    val c = LocalM5Colors.current
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(ManageAccountType.CASH) }
    var initialText by remember { mutableStateOf("") }
    var source by remember { mutableStateOf(AddAccountSource.EXTERNAL) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val hasCash = state.accountViews.any { it.kind == AccountKind.CASH && !it.archived }

    fun submit() {
        if (busy) return
        val cents = if (initialText.isBlank()) 0L else M5Format.parseYuan(initialText)
        if (name.isBlank()) { error = "请填写账户名称"; return }
        if (cents == null || cents < 0) { error = "初始余额格式不正确（最多两位小数，不能为负）"; return }
        val effectiveSource = if (hasCash) source else AddAccountSource.EXTERNAL
        if (effectiveSource == AddAccountSource.ALLOCATE_FROM_DEFAULT && cents <= 0L) {
            error = "从默认账户划转时，金额必须大于 0"; return
        }
        busy = true; error = null
        scope.launch {
            runCatching { repo.addAccount(name.trim(), type, cents, effectiveSource) }
                .onSuccess { id ->
                    added(id)
                    busy = false
                    close()
                    ui.toast("已添加账户「${name.trim()}」")
                }
                .onFailure { error = it.message ?: "添加失败，请重试"; busy = false }
        }
    }

    val initial = if (initialText.isBlank()) 0L else M5Format.parseYuan(initialText)
    val cash = state.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
    val external = !hasCash || source == AddAccountSource.EXTERNAL
    val total = state.budget?.cashCents ?: cash.sumExactOf { it.balanceCents }
    val hint = when {
        name.isBlank() -> "请填写账户名称"
        initial == null -> "请输入有效的初始余额，最多两位小数"
        !external && initial <= 0 -> "从默认账户划转时，金额必须大于 0"
        !external && initial > (cash.firstOrNull { it.isDefault }?.balanceCents ?: 0L) -> "默认账户余额不足"
        else -> null
    }
    M13Form("添加账户", ::submit, enabled = hint == null, busy = busy, error = error ?: hint) {
        M13Fields {
            M5Input(name, { name = it.take(24); error = null }, label = "名称")
            M5Divider()
            M5SelectField("账户类型", type.label, ManageAccountType.entries.map { it.key to it.label },
                { type = ManageAccountType.fromKey(it); error = null })
            M5Divider()
            M5Input(initialText, { if (it.length <= 12) initialText = it; error = null },
                label = "初始余额", placeholder = "0", keyboardType = KeyboardType.Decimal)
            if (hasCash) {
                M13Segments(listOf("外部资金", "默认账户划转"), if (external) 0 else 1,
                    modifier = Modifier.clip(M13Style.field).background(c.bg).padding(2.dp)) {
                    source = if (it == 0) AddAccountSource.EXTERNAL else AddAccountSource.ALLOCATE_FROM_DEFAULT
                    error = null
                }
            }
            M13Fact("现金合计", if (initial == null) "—" else
                M5Format.signedMoney(if (external) total + initial else total), first = true)
            M13Hint(if (external) "余额作为期初资金，不计为收入。" else "从默认账户划入，现金合计不变。")
        }
    }
}
