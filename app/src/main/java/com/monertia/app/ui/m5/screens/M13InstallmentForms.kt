package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.model.CreditPlanState
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.SafeMoneyMath
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

internal enum class M6ScheduleFormMode { BACKFILL, CORRECT }

@Composable
internal fun M6BackfillSheetContent(
    initialProductId: Long?, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit,
    onDone: (() -> Unit)? = null
) = M6ScheduleFormSheet(M6ScheduleFormMode.BACKFILL, initialProductId, null, repo, scope, ui, close, onDone)

@Composable
internal fun M6ScheduleFormSheet(
    mode: M6ScheduleFormMode, initialProductId: Long?, planId: Long?, repo: MonertiaRepository,
    scope: CoroutineScope, ui: M5Ui, close: () -> Unit, onDone: (() -> Unit)? = null
) = InstallmentEditor(mode, initialProductId, planId, repo, scope, ui, close, onDone)

@Composable
internal fun M5InstallmentAddSheetContent(
    initialProductId: Long?, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) = InstallmentEditor(null, initialProductId, null, repo, scope, ui, close, null)

private data class CheckedSchedule(
    val basis: InstallmentReviewBasis,
    val schedule: M6BackfillValidation,
    val history: LegacyBackfillPreview? = null,
    val principal: Long = 0, val fee: Long = 0
)

internal fun purchaseSchedule(
    title: String, principal: Long?, fee: Long?, count: String,
    firstDue: Long, prepaid: Long
): M6BackfillValidation {
    val n = count.toIntOrNull()
    val issue = when {
        principal == null || principal <= 0 -> "请输入大于 0 的本金"
        fee == null || fee < 0 -> "请核对手续费"
        principal > SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS - fee -> "本金与手续费合计超出上限"
        n == null || n !in 1..120 -> "总期数需为 1–120 的整数"
        firstDue <= 0 -> "请选择首期日期"
        else -> null
    }
    if (issue != null) return M6BackfillValidation(error = issue)
    val net = (requireNotNull(principal) + requireNotNull(fee) - prepaid).coerceAtLeast(0)
    val periods = requireNotNull(n)
    if (net in 1L until periods.toLong()) return M6BackfillValidation(error = "抵扣后每期至少需要 0.01 元，请减少期数")
    return M6BackfillValidation(title = title.trim().ifBlank { "分期消费" }, totalPeriods = periods,
        remainingPeriods = if (net == 0L) 0 else periods, totalDueCents = net, firstDueEpochDay = firstDue,
        splitCents = if (net == 0L) emptyList() else splitEven(net, periods))
}

@Composable
private fun InstallmentEditor(
    mode: M6ScheduleFormMode?, initialProductId: Long?, planId: Long?,
    repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit, onDone: (() -> Unit)?
) {
    val state by repo.dashboard.collectAsState()
    val products = state.credit?.products.orEmpty()
    val correcting = mode == M6ScheduleFormMode.CORRECT
    var simple by remember { mutableStateOf(false) }
    val buying = mode == null && !simple
    var productId by remember {
        mutableStateOf(initialProductId ?: if (correcting)
            products.singleOrNull { p -> p.plans.any { it.plan.id == planId } }?.accountId
        else products.singleOrNull()?.accountId)
    }
    val product = products.singleOrNull { it.accountId == productId }
    val plan = product?.plans?.singleOrNull { it.plan.id == planId }
    val today = M5Format.epochDay()
    val defaults = remember(planId) { if (correcting && plan != null) m6PlanCorrectionDefaults(plan, today) else null }
    val nextMonth = LocalDate.ofEpochDay(today).plusMonths(1).toEpochDay()
    var title by remember { mutableStateOf(defaults?.title.orEmpty()) }
    var total by remember { mutableStateOf(defaults?.totalPeriods?.toString().orEmpty()) }
    var remaining by remember { mutableStateOf(defaults?.remainingPeriods?.toString().orEmpty()) }
    var sum by remember { mutableStateOf(defaults?.let { creditPlainYuan(it.totalDueCents) }.orEmpty()) }
    var fee by remember { mutableStateOf("0") }
    var firstDay by remember { mutableLongStateOf(defaults?.firstDueEpochDay ?: nextMonth) }
    var manual by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<CheckedSchedule?>(null) }
    val focus = LocalFocusManager.current
    val checked = preview
    val back = {
        if (!busy) {
            focus.clearFocus()
            if (preview == null) close() else { preview = null; error = null }
        }
    }
    BackHandler(onBack = back)
    M13SheetHeader(when {
        checked != null -> "逐月排期"
        correcting -> "安全纠正排期"
        buying -> "新增分期"
        simple -> "补录历史分期"
        else -> "补录已有分期"
    }, back)
    val issue = when {
        products.isEmpty() -> "请先添加信用产品"
        product == null && productId != null -> "原信用产品已变化，请返回重选"
        product == null -> "请选择信用产品"
        correcting && plan == null -> "原计划已变化，请返回重选"
        correcting -> m6PlanCorrectBlockReason(product, requireNotNull(plan))
        else -> null
    }
    val principal = M5Format.parseYuan(sum)
    val feeCents = M5Format.parseYuan(fee)
    val live = if (buying) purchaseSchedule(title, principal, feeCents, total, firstDay, product?.prepaidCents ?: 0)
    else m6ValidateBackfill(if (simple) title.ifBlank { "历史分期补录" } else title,
        total, if (simple) total else remaining, sum, firstDay, manual, null)
    val stale = checked != null && (product != checked.basis.product || today != checked.basis.day)
    val problem = when {
        stale -> "账本或日期已变化，请返回重算排期"
        issue != null -> issue
        checked == null -> live.error
        else -> null
    }
    fun submit() {
        if (busy || problem != null || product == null) return
        focus.clearFocus()
        error = null
        busy = true
        scope.launch {
            try {
                if (checked == null) {
                    val basis = InstallmentReviewBasis(product, today)
                    if (buying) preview = CheckedSchedule(basis, live, principal = requireNotNull(principal),
                        fee = requireNotNull(feeCents))
                    else {
                        val result = repo.previewLegacyPlanBackfill(product.accountId, live.title, live.totalPeriods,
                            live.remainingPeriods, live.totalDueCents, live.firstDueEpochDay,
                            live.splitCents.takeIf { live.manualAmounts }, reviewed = basis,
                            correctingPlanId = planId.takeIf { correcting }, simpleHistory = simple)
                        if (result.allowed) preview = CheckedSchedule(basis, live, result)
                        else error = result.blockers.firstOrNull() ?: result.message
                    }
                } else {
                    val v = checked.schedule
                    val amounts = v.splitCents.takeIf { v.manualAmounts }
                    val now = System.currentTimeMillis()
                    when {
                        buying -> repo.recordCreditExpenseWithPlan(product.accountId, checked.principal, checked.fee,
                            v.totalPeriods, v.firstDueEpochDay, now, v.title, v.title, now, reviewed = checked.basis)
                        simple -> repo.recordLegacyPlan(product.accountId, v.totalDueCents, v.totalPeriods,
                            v.firstDueEpochDay, v.title, now, reviewed = checked.basis)
                        correcting -> repo.correctLegacyPlan(requireNotNull(planId), v.title, v.totalPeriods,
                            v.remainingPeriods, v.totalDueCents, v.firstDueEpochDay, amounts,
                            "按已核对排期修正", now, reviewed = checked.basis)
                        else -> repo.recordLegacyPlanDetailed(product.accountId, v.title, v.totalPeriods,
                            v.remainingPeriods, v.totalDueCents, v.firstDueEpochDay, amounts, now, reviewed = checked.basis)
                    }
                    close()
                    ui.toast(when {
                        buying && v.totalDueCents == 0L -> "已记消费，溢缴全额抵扣"
                        buying -> "已记录分期消费"
                        correcting -> "已纠正排期"
                        else -> "已补录分期"
                    })
                    onDone?.invoke()
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "请重新核对排期" }
            finally { busy = false }
        }
    }
    val action = when {
        checked == null -> "预览排期"
        buying && checked.schedule.totalDueCents == 0L -> "记录消费"
        buying -> "记录分期消费"
        correcting -> "确认纠正排期"
        else -> "保存分期排期"
    }
    key(checked != null) {
        M13Form(action, ::submit, problem == null, busy, error ?: problem.takeIf {
            stale || issue != null || sum.isNotBlank() || total.isNotBlank() || remaining.isNotBlank()
        }) {
            if (checked != null) {
                InstallmentPreview(checked, plan, simple, back)
                return@M13Form
            }
            if (products.size < 2 || correcting) product?.let { M13Hint("信用账户 · ${it.name}") }
            M13Fields {
                if (!correcting && products.size > 1) {
                    M13PickerRow("credit", "信用账户", product?.name ?: "选择产品",
                        products.map { it.accountId.toString() to it.name }, productId?.toString(), !busy) {
                        productId = it.toLong()
                        error = null
                    }
                    M5Divider()
                }
                if (mode == null) {
                    M13Fact(if (simple) "新增分期消费" else "补录历史分期", first = true) {
                        if (!busy) { simple = !simple; error = null }
                    }
                    M5Divider()
                }
                if (correcting && plan != null) M13Hint("原计划 · ${plan.plan.title} · ${M5Format.yuan(plan.separateBalance())}")
                else if (!buying && product != null) M13Hint("历史补录 · 未解释欠款 ${M5Format.yuan(product.deltaCents.coerceAtLeast(0))}")
                M5Input(title, { title = it; error = null }, "名称",
                    if (buying) "分期消费" else if (simple) "历史分期补录" else "商品或分期名称", enabled = !busy)
                M5Divider()
                M5Input(sum, { sum = it; error = null }, if (buying) "本金" else "剩余待还",
                    keyboardType = KeyboardType.Decimal, enabled = !busy)
                if (buying) {
                    M5Divider()
                    M5Input(fee, { fee = it; error = null }, "手续费", keyboardType = KeyboardType.Decimal, enabled = !busy)
                }
                M5Divider()
                M5Input(total, { total = it; error = null }, "总期数", "1–120", keyboardType = KeyboardType.Number, enabled = !busy)
                if (mode != null) {
                    M5Divider()
                    M5Input(remaining, { remaining = it; error = null }, "剩余期数", keyboardType = KeyboardType.Number, enabled = !busy)
                }
                M5Divider()
                M6DateField(firstDay, { if (!busy) { firstDay = it; error = null } },
                    label = if (mode == null) "首期日期" else "下次还款日")
                val dates = listOf(today, today + 30, nextMonth)
                M13Segments(listOf("今天", "30 天后", "下月同日"), dates.indexOf(firstDay),
                    enabled = !busy, inset = true) { firstDay = dates[it]; error = null }
                if (firstDay < today) M13Hint(if (simple) "过去期次先标为历史待核。" else "过去未还的期次会计入逾期。")
                if (mode != null) {
                    val auto = m6ValidateBackfill(title, total, remaining, sum, firstDay, null, null)
                    val values = manual
                    M13CheckLine("逐月填写金额", values != null, !busy && (values != null || auto.valid)) { enabled ->
                        manual = if (enabled) auto.splitCents.map(::creditPlainYuan) else null
                        error = null
                    }
                    if (values != null) {
                        if (values.size != remaining.toIntOrNull()) M13Fact("按新期数重新拆分", first = true) {
                            if (!busy && auto.valid) { manual = auto.splitCents.map(::creditPlainYuan); error = null }
                        } else {
                            val datesForEdit = MonthlyCreditSchedule.monthlyDueDates(firstDay, values.size)
                            values.forEachIndexed { index, value ->
                                M5Input(value, { raw ->
                                    manual = values.toMutableList().also { it[index] = raw }
                                    error = null
                                }, "第 ${auto.pastPeriods + index + 1} 期 · ${LocalDate.ofEpochDay(datesForEdit[index])}",
                                    keyboardType = KeyboardType.Decimal, enabled = !busy)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InstallmentPreview(
    checked: CheckedSchedule, plan: CreditPlanState?, simple: Boolean, back: () -> Unit
) {
    val product = checked.basis.product
    val v = checked.schedule
    val h = checked.history
    val caption = when {
        v.splitCents.isEmpty() -> "溢缴全额抵扣 · 仅记录消费"
        v.manualAmounts -> "逐月填写"
        h == null -> "尾差计入末期"
        else -> "首期包含尾差"
    }
    ProductValue(v.title, M5Format.yuan(v.totalDueCents), "${product.name} · $caption")
    if (plan == null) m6BackfillDuplicateHint(product, v.title)?.let { M13Hint(it) }
    if (v.splitCents.isNotEmpty()) {
        val dates = MonthlyCreditSchedule.monthlyDueDates(v.firstDueEpochDay, v.splitCents.size)
        M13Group {
            Spacer(Modifier.height(11.dp))
            dates.forEachIndexed { index, day ->
                val status = if (day >= checked.basis.day) "" else if (simple) "历史待核" else "逾期"
                InstallmentLine(LocalDate.ofEpochDay(day), v.pastPeriods + index + 1,
                    M5Format.yuan(v.splitCents[index]), status, first = index == 0)
            }
            Spacer(Modifier.height(11.dp))
        }
    }
    M13Group {
        M13Fact("返回修改", first = true, onClick = back)
        var expanded by remember { mutableStateOf(false) }
        M13Fact("核对产品", product.name) { expanded = !expanded }
        if (expanded) {
            M13Fact("当前欠款", M5Format.yuan(product.debtCents))
            M13Fact("已排应还", M5Format.yuan(product.obligationCents))
            M13Fact("未出账", M5Format.yuan(product.unbilledCents))
        }
    }
    M13Fields {
        if (h == null) {
            val gross = checked.principal + checked.fee
            M13Fact("新增消费", M5Format.yuan(gross), first = true)
            if (checked.fee > 0) M13Fact("其中手续费", M5Format.yuan(checked.fee))
            if (gross > v.totalDueCents) M13Fact("抵扣溢缴", M5Format.yuan(gross - v.totalDueCents))
            M13ChangeRow("产品欠款", M5Format.yuan(product.debtCents), M5Format.yuan(product.debtCents + v.totalDueCents))
            M13Hint("实际现金不变")
        } else {
            if (plan != null) M13Fact("替代原计划", plan.plan.title, first = true)
            if (h.absorbedUnknownCents > 0L) M13Fact(if (plan != null) "原计划及未解释欠款" else "未解释欠款",
                M5Format.yuan(h.absorbedUnknownCents), first = plan == null)
            if (h.absorbedAggregateCents > 0L) M13Fact("替代已导入排期", M5Format.yuan(h.absorbedAggregateCents))
            if (h.absorbedOpeningCents > 0L) M13Fact("替代期初应还", M5Format.yuan(h.absorbedOpeningCents))
            val month = MonthlyCreditSchedule.periodKey(checked.basis.day)
            val before = h.monthlyBefore.filter { it.periodKey == month }.sumExactOf { it.amountCents }
            val after = h.monthlyAfter.filter { it.periodKey == month }.sumExactOf { it.amountCents }
            M13ChangeRow("当月待还", M5Format.yuan(before), M5Format.yuan(after))
            if (before != h.currentDueBeforeCents || after != h.currentDueAfterCents)
                M13ChangeRow("近期应还", M5Format.yuan(h.currentDueBeforeCents), M5Format.yuan(h.currentDueAfterCents))
            M13ChangeRow("待核差额", M5Format.signedMoney(h.deltaBeforeCents), M5Format.signedMoney(h.deltaAfterCents))
            fun next(day: Long?, amount: Long) = day?.let { "${LocalDate.ofEpochDay(it)} · ${M5Format.yuan(amount)}" } ?: "无"
            M13ChangeRow("最近应还", next(h.nextDueBeforeEpochDay, h.nextDueBeforeCents),
                next(h.nextDueAfterEpochDay, h.nextDueAfterCents))
            M13Hint("欠款 ${M5Format.yuan(h.debtAfterCents)} · 现金不变")
        }
    }
}

@Composable
internal fun InstallmentFee(
    product: CreditProductState, plan: CreditPlanState, repo: MonertiaRepository, scope: CoroutineScope,
    ui: M5Ui, close: () -> Unit
) {
    val review = remember { InstallmentReviewBasis(product, M5Format.epochDay()) }
    val target = plan.lastFeeTarget()
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val amount = M5Format.parseYuan(text)
    val net = ((amount ?: 0) - product.prepaidCents).coerceAtLeast(0)
    val problem = when {
        target == null -> "没有可追加费用的期次"
        amount == null || amount <= 0 -> "请输入大于 0 的手续费"
        amount > SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS - plan.plan.feeTotalCents ||
            net > SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS - plan.plan.totalDueCents -> "金额超出上限"
        else -> null
    }
    BackHandler(busy) {}
    fun save() {
        if (busy || problem != null || amount == null) return
        busy = true
        scope.launch {
            try {
                val now = System.currentTimeMillis()
                repo.addPlanFeeTransaction(plan.plan.id, amount, occurredAt = now, now = now, reviewed = review)
                close()
                ui.toast("已追加手续费")
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "请重新核对手续费" }
            finally { busy = false }
        }
    }
    M13Form("追加手续费", ::save, problem == null, busy, error ?: problem.takeIf { text.isNotEmpty() || target == null }) {
        ProductValue(plan.plan.title, M5Format.yuan(plan.separateBalance()), product.name)
        M13Fields {
            M5Input(text, { text = it; error = null }, "手续费", keyboardType = KeyboardType.Decimal, enabled = !busy)
            if (target != null) {
                val label = "第 ${plan.numberOf(target)} 期 · ${LocalDate.ofEpochDay(target.period.dueDate)}"
                M13Hint("手续费记为消费，抵扣溢缴后计入$label。")
                if (amount != null && problem == null) {
                    if (net < amount) M13Fact("抵扣溢缴", M5Format.yuan(amount - net), first = true)
                    M13ChangeRow("该期待还", M5Format.yuan(target.outstandingCents), M5Format.yuan(target.outstandingCents + net))
                }
            }
        }
    }
}

@Composable
internal fun VoidInstallment(
    product: CreditProductState, plan: CreditPlanState, repo: MonertiaRepository, scope: CoroutineScope,
    ui: M5Ui, close: () -> Unit
) {
    val review = remember { InstallmentReviewBasis(product, M5Format.epochDay()) }
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val issue = product.voidBlock(plan)
    BackHandler(busy) {}
    fun save() {
        if (busy || issue != null) return
        busy = true
        scope.launch {
            try {
                repo.voidPlan(plan.plan.id, reason.trim().ifBlank { "手动作废计划" }, reviewed = review)
                close()
                ui.toast("计划已作废")
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "请重新核对计划" }
            finally { busy = false }
        }
    }
    M13Form("确认作废计划", ::save, issue == null, busy, error ?: issue, destructive = true) {
        ProductValue(plan.plan.title, M5Format.yuan(plan.separateBalance()), product.name)
        M13Fields {
            M13Fact("移除期次", "${plan.periods.size} 期", first = true)
            M13Hint(if (plan.plan.purchaseTxId != null) "原消费保留，退回未出账。"
                else "移除补录排期，原欠款需要重新核对。")
            M13Fact("产品欠款", M5Format.yuan(product.debtCents) + " · 不变")
            M13Fact("实际现金", "不变")
            M5Input(reason, { reason = it.take(100) }, "作废原因（可选）", enabled = !busy)
        }
    }
}
