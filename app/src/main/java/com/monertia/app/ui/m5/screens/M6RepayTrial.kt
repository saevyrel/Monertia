@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Trial inputs are local. Only the amount and product enter the real repayment editor. */
@Composable
fun M6RepayTrialScreen(
    state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui
) {
    val products = state.credit?.products.orEmpty()
    val initial = products.firstOrNull { it.qEffCents > 0 } ?: products.firstOrNull { it.debtCents > 0 } ?: products.firstOrNull()
    var productId by remember { mutableStateOf(initial?.accountId) }
    val product = products.singleOrNull { it.accountId == productId }
    fun suggested(p: CreditProductState?) = p?.let { m6DefaultRepayAmountCents(it.qEffCents, it.debtCents) }
        ?.takeIf { it > 0L }
    val cash = state.credit?.totals?.cashCents ?: state.budget?.cashCents
    var cashText by remember { mutableStateOf(cash?.takeIf { it >= 0 }?.let(::creditPlainYuan).orEmpty()) }
    var reservedText by remember { mutableStateOf(m6InputYuan(initial?.qEffCents ?: 0L)) }
    var paidText by remember { mutableStateOf(suggested(initial)?.let(::m6InputYuan).orEmpty()) }
    var result by remember { mutableStateOf<M6RepayTrialResult?>(null) }
    val parsed = m6ParseRepayInputs(cashText, reservedText, paidText)
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val trial = result
    val back = { if (result != null) result = null else ui.back() }
    M13TaskFrame(if (trial == null) "还款试算" else "试算结果", ui, back) {
        if (trial == null) {
            val paid = M5Format.parseYuan(paidText)
            val balance = M5Format.parseYuan(cashText)
            val presets = M6RepayPreset.entries.map { m6RepayPresetReserveCents(it, paid ?: 0, balance ?: 0) }
            val canPreset = paid != null && paid > 0 && balance != null && paid <= balance
            val active = if (canPreset) presets.indexOf(M5Format.parseYuan(reservedText) ?: -1L) else -1
            M13Form("查看试算", {
                if (parsed.error == null) {
                    focus.clearFocus()
                    result = m6RepayTrial(M6RepayTrialInput(parsed.cashCents,parsed.reservedCents,parsed.paidCents))
                }
            }, parsed.error == null, error = parsed.error?.takeIf { paidText.isNotBlank() || cashText.isBlank() }) {
                M13Fields {
                    if (products.size > 1) M13PickerRow("credit", "信用产品", product?.name ?: "请选择",
                        products.map { it.accountId.toString() to it.name }, productId?.toString()) { key ->
                        val selected = products.single { it.accountId.toString() == key }
                        if (selected.accountId != productId) {
                            productId = selected.accountId
                            reservedText = m6InputYuan(selected.qEffCents)
                            paidText = suggested(selected)?.let(::m6InputYuan).orEmpty()
                        }
                    }
                    M5Input(cashText, { cashText = it }, "实际现金", "0.00", keyboardType = KeyboardType.Decimal)
                    M5Divider()
                    M5Input(reservedText, { reservedText = it }, "已预留", "0", keyboardType = KeyboardType.Decimal)
                    M5Divider()
                    M5Input(paidText, { paidText = it }, "试算金额", "0.00", keyboardType = KeyboardType.Decimal)
                    M13Segments(listOf("全额预留", "部分预留", "未预留"), active, enabled = canPreset, inset = true) { index ->
                        focus.clearFocus()
                        reservedText = m6InputYuan(presets[index])
                    }
                    Column {
                        M13Fact("各产品应还", first = true) { ui.go(M5Route.Credit) }
                        M13Fact("最近还款与撤销", if (products.size > 1) product?.name.orEmpty() else "") {
                            if (product != null) ui.go(M5Route.Payments(product.accountId)) else ui.openLedgerFilter("repay")
                        }
                        if (products.size > 1) M13Fact("全部产品还款") { ui.openLedgerFilter("repay") }
                    }
                }
            }
        } else {
            fun money(cents: Long) = M5Format.signedMoney(cents)
            val c = LocalM5Colors.current
            M13Form(if (product == null) "查看信用产品" else "去记录还款", {
                if (product == null) ui.go(M5Route.Credit)
                else ui.sheet.showForm("记录还款") { close ->
                    M6RealRepaySheetContent(product.accountId,repo,scope,ui,close,initialAmountCents = trial.paidCents) {
                        result = null
                        ui.go(M5Route.Payments(product.accountId))
                    }
                }
            }) {
                ProductValue("还款后现金", money(trial.cashAfterCents), "仅试算")
                M13Panel {
                    @Composable fun line(label: String, value: String, negative: Boolean = false) {
                        M13Fact(label, value, first = true, color = if (negative) c.danger else c.ink, minHeight = 32.dp)
                    }
                    line("释放预留", money(trial.releasedReserveCents))
                    line("剩余可用", money(trial.availableBeforeCents) + " → " + money(trial.availableAfterCents),
                        trial.availableAfterCents < 0)
                    line("每日参考 · ${trial.daysLeft} 天示例",
                        money(trial.dailyBeforeCents) + " → " + money(trial.dailyAfterCents), trial.dailyAfterCents < 0)
                    line("今日消费", "不变")
                    line("日常资金变化", money(-trial.uncoveredCents), trial.uncoveredCents > 0)
                    line("剩余预留", money(trial.reservedAfterCents))
                    if (product != null) {
                        line("${product.name}待还减少", money(minOf(product.debtCents,trial.paidCents)))
                        if (trial.paidCents > product.debtCents) line("溢缴增加", money(trial.paidCents - product.debtCents))
                    }
                    if (trial.availableAfterCents < 0L) M13Hint("预留超过剩余现金，缺口 ${money(-trial.availableAfterCents)}")
                    M13Fact("换一组数", onClick = back)
                }
            }
        }
    }
}

// ================================================================== 真实还款 sheet

private data class M6RepayTarget(
    val key: String,
    val label: String,
    val kind: RepaymentAllocationKind,
    val billId: Long? = null,
    val periodId: Long? = null,
    val outstandingCents: Long,
    val dueEpochDay: Long
)

@Composable
internal fun M6RealRepaySheetContent(
    initialProductId: Long?,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    initialPeriodId: Long? = null,
    initialBillId: Long? = null,
    initialAmountCents: Long? = null,
    onDone: (() -> Unit)? = null
) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val today = remember { M5Format.epochDay() }
    val products = state.credit?.products.orEmpty()
    val cashAccounts = state.accountViews.filter { it.kind.name == "CASH" && !it.archived }
    if (products.isEmpty()) {
        M5EmptyState("credit", "还没有信用产品", sub = "先添加信用产品后才能记录还款。")
        Spacer(Modifier.height(8.dp))
        M5Button("去信用管理", { close(); ui.go(M5Route.Credit) }, kind = M5ButtonKind.PRIMARY)
        Spacer(Modifier.height(8.dp))
        M5Button("关闭", { close() }, kind = M5ButtonKind.SECONDARY)
        return
    }
    fun input(cents: Long) = if (cents <= 0L) "" else java.math.BigDecimal.valueOf(cents, 2).toPlainString()
    fun defaultAmount(p: CreditProductState): String =
        input(m6DefaultRepayAmountCents(p.qEffCents, p.debtCents))

    val firstProduct = products.firstOrNull { it.accountId == initialProductId }
        ?: products.firstOrNull { it.debtCents > 0L } ?: products.first()
    var productId by remember { mutableStateOf(initialProductId ?: firstProduct.accountId) }
    val product = products.firstOrNull { it.accountId == productId }
    if (product == null) {
        Text("信用产品已变更，请重新选择", color = c.warning)
        M5Button("关闭", close)
        return
    }
    val defaultCashId = state.defaultAccountId?.takeIf { id -> cashAccounts.any { it.id == id } } ?: cashAccounts.firstOrNull()?.id
    var cashId by remember { mutableStateOf(defaultCashId) }
    val cashAccount = cashAccounts.firstOrNull { it.id == cashId }
    var targetKey by remember { mutableStateOf(initialPeriodId?.let { "period:$it" } ?: initialBillId?.let { "bill:$it" } ?: "auto") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val targets = remember(product, today) {
        buildList {
            product.bills.filter { it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0L }
                .sortedBy { it.bill.dueDate }.forEach { b ->
                    val opening = b.bill.note.startsWith("M6_OPENING_DUE")
                    val over = if (b.overdue) " · 已逾期" else ""
                    add(
                        M6RepayTarget(
                            key = "bill:${b.bill.id}",
                            label = (if (opening) "本期应还" else "账单") + " ${m6MonthDayText(b.bill.dueDate)}$over · ${M5Format.yuan(b.outstandingCents)}",
                            kind = RepaymentAllocationKind.BILL, billId = b.bill.id,
                            outstandingCents = b.outstandingCents, dueEpochDay = b.bill.dueDate
                        )
                    )
                }
            product.periods.filter {
                it.period.status != InstallmentPeriodStatus.VOIDED && !it.includedInBill && it.outstandingCents > 0L
            }.sortedBy { it.period.dueDate }.forEach { p ->
                val over = if (p.needsReview) " · 待核对" else if (p.overdue) " · 已逾期" else ""
                add(
                    M6RepayTarget(
                        key = "period:${p.period.id}",
                        label = "${p.planTitle.ifBlank { "分期" }.take(6)}·第 ${product.planNumber(p)} 期 ${m6MonthDayText(p.period.dueDate)}$over · ${M5Format.yuan(p.outstandingCents)}",
                        kind = RepaymentAllocationKind.PERIOD, periodId = p.period.id,
                        outstandingCents = p.outstandingCents, dueEpochDay = p.period.dueDate
                    )
                )
            }
        }
    }
    val target = targets.firstOrNull { it.key == targetKey }
    val missingTarget = targetKey != "auto" && target == null
    var amountText by remember {
        mutableStateOf(when {
            initialPeriodId != null || initialBillId != null -> target?.let { input(it.outstandingCents) }.orEmpty()
            initialAmountCents != null -> input(initialAmountCents)
            else -> defaultAmount(firstProduct)
        })
    }
    val cents = quickAmount(amountText) ?: 0L
    val estimatedCredit = state.budget?.status == BudgetStatus.ESTIMATED
    val budget = state.budget
    val hasBudget = budget != null && (budget.status == BudgetStatus.ACTIVE || budget.status == BudgetStatus.ESTIMATED)
    val todaySpent = budget?.m6TodaySpentCents ?: budget?.consumptionTodayCents ?: 0L
    val todayRemaining = budget?.m6TodayRemainingCents ?: budget?.remainingCents ?: 0L

    fun validate(): String? {
        if (missingTarget) return "目标已变更，请重新选择"
        if (cashAccount == null) return "请先添加并选择扣款现金账户"
        val base = m6ValidateRealRepay(cents, cashAccount.balanceCents)
        if (base != null) return base
        if (target != null) {
            if (cents > target.outstandingCents) {
                return "指定目标未还仅 ${M5Format.yuan(target.outstandingCents)}；本次还款不能超过该目标，或改用「自动分配」。"
            }
            if (cents > product.debtCents) {
                return "指定目标时本次还款不能超过当前欠款 ${M5Format.yuan(product.debtCents)}；超出部分会成为溢缴，请改用「自动分配」或减少金额。"
            }
        }
        return null
    }

    val initialMode = when {
        initialPeriodId != null || initialBillId != null -> 0
        initialAmountCents != null -> 2
        product.qEffCents in 1..product.debtCents -> 1
        product.debtCents > 0 -> 0
        else -> 2
    }
    var mode by remember { mutableStateOf(initialMode) }
    val request = remember { androidx.compose.ui.focus.FocusRequester() }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val bad = validate()
    val accountBefore = cashAccount?.balanceCents
    val reduction = cents.coerceAtMost(product.debtCents)
    val extra = cents - reduction
    val unassigned = if (target != null) 0L else (reduction - product.qEffCents).coerceAtLeast(0L)
    val formError = error ?: bad?.takeIf { amountText.isNotBlank() || missingTarget || cashAccount == null }

    fun submit() {
        if (busy || cashAccount == null || bad != null) return
        busy = true
        error = null
        val beforeSpent = repo.dashboard.value.budget?.m6TodaySpentCents ?: 0L
        scope.launch {
            runCatching {
                repo.recordCreditRepayment(
                    creditAccountId = product.accountId,
                    cashAccountId = cashAccount.id,
                    amountCents = cents,
                    autoAllocate = target == null,
                    allocations = target?.let {
                        listOf(RepaymentAllocationRequest(billId = it.billId, periodId = it.periodId,
                            kind = it.kind, amountCents = cents))
                    },
                    reviewed = RepaymentReview(product, cashAccount)
                )
            }.onSuccess {
                val spent = repo.dashboard.value.budget?.m6TodaySpentCents ?: 0L
                busy = false
                close()
                ui.toast("已记录还款 ${M5Format.yuan(cents)} · ${m6RepayTodaySpendNote(beforeSpent, spent)}")
                onDone?.invoke()
            }.onFailure {
                error = it.message ?: "还款失败，请重试"
                runCatching { repo.refresh() }
                busy = false
            }
        }
    }

    fun preset(index: Int) {
        mode = index
        error = null
        if (index == 2) {
            amountText = ""
            request.requestFocus()
        } else {
            focus.clearFocus()
            targetKey = "auto"
            amountText = input(if (index == 0) product.debtCents else product.qEffCents)
        }
    }

    M13Form("记录还款", ::submit, enabled = bad == null, busy = busy, error = formError) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            M13Spot("credit", M13Tone.Violet, 39.dp)
            Column(Modifier.weight(1f)) {
                Text(product.name, fontSize = 16.sp, color = c.ink, fontWeight = FontWeight.Bold)
                if (estimatedCredit) M13Hint("估算")
            }
            Text("近期应还 ${M5Format.yuan(product.qEffCents)}", Modifier.widthIn(max = 174.dp),
                color = c.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
        if (products.size > 1) M13Group {
            M13PickerRow("credit", "信用产品", product.name, products.map { it.accountId.toString() to it.name },
                productId.toString(), !busy) { id ->
                products.firstOrNull { it.accountId.toString() == id && it.accountId != productId }?.let { selected ->
                    targetKey = "auto"
                    productId = selected.accountId
                    amountText = defaultAmount(selected)
                    mode = when {
                        selected.qEffCents in 1..selected.debtCents -> 1
                        selected.debtCents > 0 -> 0
                        else -> 2
                    }
                    error = null
                }
            }
        }
        Column(Modifier.fillMaxWidth().clip(M13Style.paper)
            .background(Brush.linearGradient(listOf(lerp(c.surface, c.glow, .13f), c.surface)))
            .border(1.dp, c.line, M13Style.paper)) {
            Box(Modifier.fillMaxWidth().height(5.dp).background(Brush.horizontalGradient(listOf(c.soft, c.hero, c.glow))))
            Column(Modifier.padding(horizontal = 16.dp).padding(top = 11.dp, bottom = 12.dp)) {
                QuickAmountField("本次还款", amountText, !busy, "", {
                    amountText = it
                    mode = 2
                    error = null
                }, amountText.isNotEmpty() && cents == 0L, null, compact = true, request = request)
                Spacer(Modifier.height(8.dp))
                if (target == null) M13Segments(listOf("全部待还", "近期应还", "部分还款"),
                    mode, enabled = !busy, inset = true, onSelect = ::preset)
                else M13Segments(listOf("所选未还", "部分还款"), if (mode == 2) 1 else 0, enabled = !busy, inset = true) {
                    if (it == 1) preset(2)
                    else {
                        mode = 0
                        amountText = input(target.outstandingCents)
                        error = null
                        focus.clearFocus()
                    }
                }
            }
        }
        M13Group {
            fun display(account: AccountView) = account.name + " · " + M5Format.signedMoney(account.balanceCents)
            if (cashAccounts.isEmpty()) M13Fact("付款账户", "添加现金账户", first = true) {
                close()
                ui.go(M5Route.Accounts)
            } else M13PickerRow("bank", "付款账户", cashAccount?.let(::display) ?: "请选择",
                cashAccounts.map { it.id.toString() to display(it) }, cashId?.toString(), !busy) {
                cashId = it.toLongOrNull()
                error = null
            }
            M5Divider()
            val auto = "自动 · 按到期顺序"
            M13PickerRow("layers", "分配到", if (missingTarget) "目标已变化" else target?.label ?: auto,
                listOf("auto" to auto) + targets.map { it.key to it.label }, targetKey, !busy) { key ->
                if (targetKey != key) {
                    targetKey = key
                    error = null
                    val selected = targets.firstOrNull { it.key == key }
                    if (selected == null) {
                        mode = 2
                    } else if (mode != 2 || cents <= 0L || cents > selected.outstandingCents) {
                        mode = 0
                        amountText = input(selected.outstandingCents)
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 3.dp)) {
            Text("还款后", Modifier.padding(vertical = 7.dp), color = c.ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            M13ChangeRow("账户余额", accountBefore?.let { M5Format.signedMoney(it) } ?: "—",
                if (bad == null && accountBefore != null) M5Format.signedMoney(accountBefore - cents) else "—")
            M13ChangeRow("信用待还", M5Format.yuan(product.debtCents),
                if (bad == null) M5Format.yuan(product.debtCents - reduction) else "—")
            M5Divider(Modifier.padding(vertical = 8.dp))
            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                M13Hint("溢缴增加 " + if (bad == null) M5Format.yuan(extra) else "—")
                M13Hint("留待分配 " + if (bad == null) M5Format.yuan(unassigned) else "—")
            }
            M5Divider(Modifier.padding(vertical = 8.dp))
            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                M13Hint("未出账 " + M5Format.yuan(product.unbilledCents))
                M13Hint("逾期 " + M5Format.yuan(product.overdueCents))
                M13Hint("溢缴 " + M5Format.yuan(product.prepaidCents))
            }
            if (bad == null && target != null) M13Hint(m13RepaymentNote(target.label, cents, target.outstandingCents), Modifier.padding(top = 9.dp))
            if (bad == null && (extra > 0 || unassigned > 0 || estimatedCredit) && target == null)
                M13Hint(m6RealRepayImpactNote(cents, product.debtCents, product.qEffCents, estimatedCredit, product.name),
                    Modifier.padding(top = 9.dp))
            M13Hint("还款本金不计入消费", Modifier.padding(top = 11.dp))
            M13Hint(m6RealRepayBudgetLine(todaySpent, todayRemaining, hasBudget), Modifier.padding(top = 5.dp))
        }
    }
}
