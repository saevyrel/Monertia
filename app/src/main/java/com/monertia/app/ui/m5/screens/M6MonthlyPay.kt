package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

/** The opening balance is separate from actual bills and independently scheduled installments. */
internal data class OpeningDue(
    val bill: CreditBillState?, val locked: Boolean, val ceiling: Long, val defaultCents: Long?
)

internal fun openingDue(product: CreditProductState): OpeningDue {
    val bills = product.bills.filter { it.bill.status != CreditBillStatus.VOIDED }
    val opening = bills.filter { it.bill.note.startsWith(M6_OPENING_DUE_PREFIX) }.maxByOrNull { it.bill.id }
    val due = opening?.outstandingCents ?: 0L
    val locked = opening != null && !product.canCorrect(opening) &&
        (due > 0L || opening.paidCents <= 0L)
    val allowed = if (locked) 0L else runCatching { Math.addExact(product.deltaCents,due) }
        .getOrDefault(0L).coerceIn(0L,product.debtCents.coerceAtLeast(0L))
    val value = when {
        locked -> null
        due > 0L -> due
        opening != null || allowed == 0L -> null
        else -> m6InitialCurrentDueCents(0,product.debtCents,product.unbilledCents,
            m6ActivePlans(product).size,bills.count { it.outstandingCents > 0 })?.coerceAtMost(allowed)
    }
    return OpeningDue(opening,locked,allowed,value)
}

@Composable
fun M6MonthlyPayScreen(
    productId: Long, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui
) {
    val product = state.credit?.products?.singleOrNull { it.accountId == productId }
    val today = state.calendar?.today?.toEpochDay() ?: M5Format.epochDay()
    var busy by remember { mutableStateOf(false) }
    M13TaskFrame("月付设置",ui,ui.back,busy = busy) {
        if (product == null) {
            M5EmptyState("credit","信用产品已变化",sub = "返回查看其他产品。")
            return@M13TaskFrame
        }
        var version by remember { mutableIntStateOf(0) }
        key(productId,version) {
            MonthlyEditor(product, today, repo, scope, ui, busy, { busy = it }, { version++ })
        }
    }
}

@Composable
private fun MonthlyEditor(
    product: CreditProductState, today: Long, repo: MonertiaRepository, scope: CoroutineScope,
    ui: M5Ui, busy: Boolean, setBusy: (Boolean) -> Unit, reload: () -> Unit
) {
    val id = product.accountId
    val c = LocalM5Colors.current
    val review = remember { InstallmentReviewBasis(product,today) }
    val opening = remember { openingDue(product) }
    val original = opening.bill
    val liveBills = product.bills.filter { it.bill.status != CreditBillStatus.VOIDED && it.outstandingCents > 0 }
        .sortedBy { it.bill.dueDate }
    val activeOpening = original?.takeIf { it.outstandingCents > 0 }
    val regular = activeOpening ?: liveBills.firstOrNull()
    var rule by remember { mutableStateOf(m6MonthlyRule(product)) }
    var statement by remember { mutableStateOf(product.profile?.statementDay?.toString().orEmpty()) }
    var repayment by remember { mutableStateOf(product.profile?.repaymentDay?.toString().orEmpty()) }
    var due by remember { mutableStateOf(opening.defaultCents?.let(::creditPlainYuan).orEmpty()) }
    var pickedDate by remember { mutableStateOf(activeOpening?.bill?.dueDate) }
    var error by remember { mutableStateOf<String?>(null) }
    var overview by remember(product) { mutableStateOf<MonthlyCreditOverview?>(null) }
    var overviewError by remember(product) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var submitted by remember { mutableStateOf(false) }
    val stale = review.product != product || today != review.day
    LaunchedEffect(product,retry,today) {
        try {
            overview = repo.monthlyCreditOverview(id)
            overviewError = overview == null
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { overviewError = true }
    }
    val amount = M5Format.parseYuan(due) ?: 0L
    val suggested = m6NextRepaymentDay(rule,statement.toIntOrNull(),repayment.toIntOrNull(),today)
    val date = pickedDate ?: suggested
    val validation = m6ValidateMonthlyInputs(rule,statement,repayment,if (opening.locked) "" else due,date,
        product.debtCents,today,opening.ceiling)
    val remove = !opening.locked && activeOpening != null && amount == 0L && validation.error == null
    var confirmClear by remember { mutableStateOf(false) }
    val issue = when {
        stale -> "账单或日期已变化，请重新读取"
        error != null -> error
        validation.error != null -> validation.error
        remove && !confirmClear -> "请确认清除原期初应还"
        else -> null
    }
    val enabled = !busy && !submitted && !stale
    fun save() {
        if (!enabled || submitted || issue != null) return
        submitted = true
        setBusy(true)
        scope.launch {
            try {
                repo.setMonthlyCreditRule(id,validation.rule,validation.statementDay,validation.repaymentDay,
                    validation.currentDueCents,validation.currentDueEpochDay,reviewed = review)
                ui.toast("已保存月付设置")
                reload()
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "保存失败" }
            finally { submitted = false; setBusy(false) }
        }
    }
    M13Form("保存月付设置",::save,issue == null,busy,issue) {
        ProductValue(product.name,M5Format.yuan(product.debtCents),
            "近期 ${M5Format.yuan(product.qEffCents)} · 溢缴 ${M5Format.yuan(product.prepaidCents)}")
        if (stale) M13Group { M13Fact("重新读取",sub = "按最新账单重填",first = true,onClick = reload) }
        M13Fields {
            val rules = CreditRepaymentRule.entries
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth.value < 311 * androidx.compose.ui.platform.LocalDensity.current.fontScale
                val labels = if (compact) listOf("次月还","账单周期","稍后设置") else rules.map { it.label }
                M13Segments(labels,rules.indexOf(rule),wide = if (compact) -1 else 0,enabled = enabled,inset = true) {
                    rule = rules[it]; error = null
                }
            }
            if (rule == CreditRepaymentRule.STATEMENT_CYCLE) {
                M5Input(statement,{ statement = it; error = null },"每月账单日","1–31",
                    keyboardType = KeyboardType.Number,enabled = enabled)
                M5Divider()
            }
            if (rule != CreditRepaymentRule.UNSET) {
                M5Input(repayment,{ repayment = it; error = null },"次月还款日","1–31",
                    keyboardType = KeyboardType.Number,enabled = enabled)
                M5Divider()
            }
            if (opening.locked) {
                M13Fact("本期剩余应还",M5Format.yuan(original?.outstandingCents ?: 0L),
                    "已有还款或退款调整",first = true) { ui.go(M5Route.Bills(id,original?.bill?.id)) }
            } else {
                M13Fact("可补本期",M5Format.yuan(opening.ceiling),first = true,minHeight = 32.dp)
                M5Input(due,{ due = it; error = null; confirmClear = false },"本期剩余应还（可空）",
                    keyboardType = KeyboardType.Decimal,enabled = enabled)
                if (amount > 0L) {
                    M6DateField(date ?: 0L, { if (enabled) { pickedDate = it; error = null } },label = "到期日")
                    if (date != null && date < today) M13Hint("到期日已过，未还部分将计入逾期。")
                }
                if (remove) M13CheckLine("清除原期初应还 ${M5Format.yuan(activeOpening?.outstandingCents ?: 0)}",
                    confirmClear,enabled) { confirmClear = it }
            }
            Column {
                liveBills.forEachIndexed { index, b ->
                    M13Fact("账单 #${b.bill.id}", M5Format.yuan(b.outstandingCents),
                        "${LocalDate.ofEpochDay(b.bill.dueDate)} · " +
                            if (b.overdue) "已逾期" else if (b.paidCents > 0) "部分已还" else "待还",
                        first = index == 0,color = if (b.overdue) c.danger else c.ink) {
                        ui.go(M5Route.Bills(id,b.bill.id))
                    }
                }
                if (regular != null) M13Fact("修正本期账单") {
                    ui.sheet.showForm("修正本期账单") { close ->
                        M6BillCorrectSheet(regular.bill.id,repo,scope,ui,close)
                    }
                }
                if (suggested != null) M13Hint(m6RuleExample(rule,statement.toIntOrNull(),repayment.toIntOrNull(),today))
            }
        }
        M13Group {
            val predicted = overview?.predicted.orEmpty()
            if (product.overdueCents > 0) M13Fact("逾期",M5Format.yuan(product.overdueCents),
                first = true,color = c.danger) { ui.go(M5Route.Bills(id)) }
            if (overviewError) M13Fact("读取预计账单失败","重试",first = true) { retry++ }
            if (predicted.isNotEmpty()) {
                val next = predicted.minBy { it.dueEpochDay }
                M13Fact("预计待还",M5Format.yuan(predicted.sumExactOf { it.amountCents }),
                    "已保存规则 · 最近 ${LocalDate.ofEpochDay(next.dueEpochDay)} 还 ${M5Format.yuan(next.amountCents)}",
                    first = true) { ui.go(M5Route.Unbilled(id)) }
            }
            M13Fact("补录已有分期",first = predicted.isEmpty() && product.overdueCents == 0L) {
                m6OpenBackfillSheet(id,repo,scope,ui)
            }
            M13Fact("账户名称与类型",m6CreditTypeLabel(product.profile?.productType ?: CreditProductType.CUSTOM)) {
                ui.sheet.showForm("账户名称与类型") { close -> M6CreditBasicsSheet(id,repo,scope,ui,close) }
            }
            M13Fact("产品详情") { ui.go(M5Route.Product(id)) }
            M13Fact("分期计划",M5Format.yuan(product.plans.sumExactOf { it.separateBalance() })) {
                ui.go(M5Route.CreditInstallments(id))
            }
            M13Fact("纠正错账",if (product.deltaCents != 0L) M5Format.signedMoney(product.deltaCents) else "") {
                ui.go(M5Route.FixErrors(id))
            }
        }
    }
}

@Composable
internal fun M6CreditBasicsSheet(
    productId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) {
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.singleOrNull { it.accountId == productId }
    if (product == null) {
        M5EmptyState("credit","信用账户已不存在")
        return
    }
    val review = remember { InstallmentReviewBasis(product,M5Format.epochDay()) }
    val current = review.product.profile?.productType ?: CreditProductType.CUSTOM
    val options = listOf(CreditProductType.HUABEI,CreditProductType.BAITIAO,CreditProductType.MEITUAN,
        CreditProductType.CUSTOM) + if (current == CreditProductType.LEGACY) listOf(current) else emptyList()
    var name by remember { mutableStateOf(product.name) }
    var type by remember { mutableStateOf(current) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    BackHandler(busy) {}
    val issue = when {
        review.product != product -> "账户已变化，请重新打开"
        name.isBlank() -> "请填写账户名称"
        state.accounts.any { it.id != productId && it.name.trim() == name.trim() } -> "已有同名账户"
        else -> error
    }
    fun save() {
        if (busy || issue != null) return
        busy = true
        scope.launch {
            try {
                repo.updateCreditProductBasics(productId,name.trim(),type,reviewed = review)
                close()
                ui.toast("已更新账户信息")
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "保存失败" }
            finally { busy = false }
        }
    }
    M13Form("更新账户信息",::save,issue == null,busy,issue) {
        M13Fields {
            M5Input(name,{ name = it; error = null },"名称",enabled = !busy)
            M5Divider()
            if (options.size == 4 && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.15f)
                M13Segments(options.map(::m6CreditTypeLabel),options.indexOf(type),enabled = !busy,inset = true) {
                    type = options[it]; error = null
                }
            else M13PickerRow("credit","产品类型",m6CreditTypeLabel(type),
                options.map { it.name to m6CreditTypeLabel(it) },type.name,!busy) {
                type = CreditProductType.valueOf(it); error = null
            }
        }
    }
}

@Composable
internal fun M6BillCorrectSheet(
    billId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) {
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.singleOrNull { it.bills.any { row -> row.bill.id == billId } }
    val bill = product?.bills?.singleOrNull { it.bill.id == billId }
    if (product == null || bill == null) {
        M5EmptyState("credit","账单已不存在")
        return
    }
    val original = remember(billId) { product }
    val internalNote = bill.bill.note.startsWith("M6_")
    var amountText by remember(billId) { mutableStateOf(creditPlainYuan(bill.bill.billAmountCents)) }
    var dueDay by remember(billId) { mutableLongStateOf(bill.bill.dueDate) }
    var noteText by remember(billId) { mutableStateOf(if (internalNote) "" else bill.bill.note) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    BackHandler(busy) {}
    val amount = quickAmount(amountText)
    val delta = amount?.let { runCatching { Math.addExact(product.deltaCents,bill.bill.billAmountCents - it) }.getOrNull() }
    val minimum = runCatching { product.billDetailCents(bill) }.getOrNull()
    val locked = original != product || !product.canCorrect(bill)
    val issue = when {
        original != product -> "账单或欠款已变化，请关闭后重新核对"
        bill.bill.status == CreditBillStatus.VOIDED -> "账单已作废"
        locked -> "已有还款或退款调整，请先核对相关记录"
        amount == null -> "请输入大于 0 的账单金额"
        delta == null || minimum == null -> "请核对金额范围"
        amount < minimum -> "不能低于已关联明细 ${M5Format.yuan(minimum)}"
        delta < 0L -> "超过待核欠款 ${M5Format.yuan(-delta)}，请核对金额"
        dueDay <= 0 -> "请选择到期日"
        else -> error
    }
    fun save() {
        if (busy || issue != null || amount == null || minimum == null) return
        busy = true
        scope.launch {
            try {
                repo.correctCreditBill(billId,dueDay,amount,if (internalNote) null else noteText.trim(),
                    "修正本期账单",reviewed = original,reviewedItemsCents = minimum)
                close()
                ui.toast("已修正账单 #$billId")
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "修正失败" }
            finally { busy = false }
        }
    }
    M13Form("修正账单",::save,issue == null,busy,issue) {
        ProductValue("${product.name} · 账单 #$billId",M5Format.yuan(bill.outstandingCents),
            "${LocalDate.ofEpochDay(bill.bill.dueDate)} 到期 · 原额 ${M5Format.yuan(bill.bill.billAmountCents)} · 已抵 " +
                M5Format.yuan(bill.paidCents + bill.activeRefundAdjustmentsCents),ribbon = true)
        M13Group {
            val payments = product.activeAllocations.filter { it.billId == billId }.groupBy { it.txId }
            payments.entries.forEachIndexed { i, (tx, rows) ->
                M13Fact("#$tx ${product.name}还款",M5Format.yuan(rows.sumExactOf { it.amountCents }),
                    M5Format.dateTimeShort(rows.maxOf { it.allocatedAt }),first = i == 0) {
                    if (!busy) { close(); ui.go(M5Route.TxDetail(tx)) }
                }
            }
            M13Fact("还款记录",first = payments.isEmpty()) {
                if (!busy) { close(); ui.go(M5Route.Payments(product.accountId)) }
            }
            if (bill.activeRefundAdjustmentsCents > 0 || (minimum ?: 0L) > 0)
                M13Fact("核对账单明细",minimum?.let { M5Format.yuan(it) }.orEmpty()) {
                    if (!busy) { close(); ui.go(M5Route.Bills(product.accountId,billId)) }
                }
        }
        M13Fields {
            M5Input(amountText,{ amountText = it; error = null },"账单应还金额",
                keyboardType = KeyboardType.Decimal,enabled = !busy && !locked)
            if (locked) M13Fact("到期日",LocalDate.ofEpochDay(dueDay).toString(),first = true)
            else M6DateField(dueDay,{ if (!busy) { dueDay = it; error = null } },label = "到期日")
            if (!internalNote) M5Input(noteText,{ noteText = it; error = null },"备注","选填",enabled = !busy && !locked)
            if (issue == null && delta != null && delta >= 0L && (delta > 0L || product.deltaCents != 0L))
                M13ChangeRow("待核差额",M5Format.signedMoney(product.deltaCents),M5Format.yuan(delta))
        }
    }
}
