package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.credit.MonthlyScheduleItem
import com.monertia.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

@Composable
fun M6InstallmentsScreen(productId: Long, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val product = state.credit?.products?.singleOrNull { it.accountId == productId }
    val today = M5Format.epochDay()
    M5DataChildPage("产品分期", ui.back, footer = {
        if (product != null) M13Footer {
            M13FooterAction("补录已有分期") { m6OpenBackfillSheet(productId, repo, scope, ui) }
        }
    }) {
        if (product == null) {
            M5EmptyState("credit", "信用产品已不存在", sub = "返回查看其他产品。")
            return@M5DataChildPage
        }
        val dues = remember(product) { installmentDues(listOf(product)) }
        val byPlan = remember(dues) { dues.groupBy { it.planId } }
        ScheduleHeader(product, dues)
        M13Group(Modifier.padding(top = 12.dp)) {
            M13Row("calendar", "逐月待还", "按到期日查看", tone = M13Tone.Mint, first = true, minHeight = 65.dp) {
                ui.go(M5Route.InstallmentMonths(productId))
            }
        }
        Spacer(Modifier.height(8.dp))
        M13Section("分期项目")
        val plans = remember(product) { product.plans.sortedWith(
            compareBy({ it.voided }, { byPlan[it.plan.id]?.firstOrNull()?.date ?: LocalDate.MAX }, { it.plan.id })
        ) }
        val (current, history) = plans.partition { it.separateBalance() > 0 }
        @Composable fun planRow(plan: CreditPlanState, first: Boolean) {
            val rows = byPlan[plan.plan.id].orEmpty()
            val next = rows.firstOrNull { !it.part.needsReview }
            val label = listOfNotNull(
                if (rows.isEmpty()) plan.stateLabel() else m6PlanProgress(plan).label,
                next?.let { (if (it.part.overdue) "逾期 " else "下次 ") + it.date },
                if (rows.any { it.part.needsReview }) "历史待核" else null
            ).joinToString(" · ")
            M13Row("layers", plan.plan.title.ifBlank { "分期" }, label,
                if (rows.isEmpty()) "" else M5Format.yuan(plan.separateBalance()),
                M13Tone.Mint, first = first, tailColor = c.ink, minHeight = 65.dp) {
                ui.go(M5Route.InstallmentDetail(productId, plan.plan.id))
            }
        }
        M13Group {
            if (current.isEmpty()) M13Hint("没有独立待还的分期", Modifier.padding(vertical = 18.dp))
            current.forEachIndexed { i, plan -> planRow(plan, i == 0) }
        }
        if (history.isNotEmpty()) {
            var open by rememberSaveable(productId) { mutableStateOf(false) }
            M13Disclosure("已并账、结清与作废 · ${history.size}", open, { open = !open }, Modifier.padding(top = 12.dp)) {
                history.forEachIndexed { i, plan -> planRow(plan, i == 0) }
            }
        }
        M13Group(Modifier.padding(top = 12.dp)) {
            M13Row("plus", "新增分期消费", tone = M13Tone.Mint, first = true, minHeight = 58.dp) {
                ui.sheet.showScene("新增分期") { close -> M5InstallmentAddSheetContent(productId, repo, scope, ui, close) }
            }
            M13Row("scan", "截图核对", tone = M13Tone.Mint, minHeight = 58.dp) { ui.go(M5Route.Scan) }
        }
        if (product.deltaCents != 0L || product.overdueCents > 0 || dues.any { it.part.needsReview }) {
            M13Group(Modifier.padding(top = 12.dp)) {
                if (product.deltaCents != 0L) M13Fact("待核差额", M5Format.signedMoney(product.deltaCents),
                    first = true, color = c.warning) { ui.go(M5Route.FixErrors(productId)) }
                if (product.overdueCents > 0) M13Fact("产品逾期", M5Format.yuan(product.overdueCents),
                    first = product.deltaCents == 0L, color = c.danger) { ui.go(M5Route.Product(productId)) }
                if (dues.any { it.part.needsReview }) M13Fact("历史期次待核", sub = "核对后可纠正排期",
                    first = product.deltaCents == 0L && product.overdueCents == 0L) { ui.go(M5Route.FixErrors(productId)) }
            }
        }
        ProductOutlook(product, repo, today, ui)
    }
}

/** Whole product outlook is intentionally separate from the installment-only schedule. */
@Composable
private fun ProductOutlook(product: CreditProductState, repo: MonertiaRepository, today: Long, ui: M5Ui) {
    var open by rememberSaveable(product.accountId) { mutableStateOf(false) }
    M13Disclosure("产品总欠款 · " + M5Format.yuan(product.debtCents), open, { open = !open }, Modifier.padding(top = 12.dp)) {
        M13Fact("纠正错账", first = true) { ui.go(M5Route.FixErrors(product.accountId)) }
        M13Fact("旧账核对") { ui.go(M5Route.LegacyReview(product.accountId)) }
        M13Fact("账单与还款分配") { ui.go(M5Route.Product(product.accountId)) }
        M5Divider()
        var predicted by remember(product, today) { mutableStateOf<List<MonthlyScheduleItem>?>(null) }
        var failed by remember(product, today) { mutableStateOf(false) }
        LaunchedEffect(product, today) {
            try {
                predicted = repo.monthlyCreditOverview(product.accountId)?.predicted
                failed = predicted == null
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true }
        }
        val items = predicted
        if (items == null) {
            M13Hint(if (failed) "读取失败，请收起后重试" else "正在读取账单")
            return@M13Disclosure
        }
        val summary = remember(product, items, today) { m6FutureBillSummary(product, items, today) }
        val next = m6NextDue(product, items, today)
        M13Fact(m6InstallmentChip(product, today).text, M5Format.yuan(product.debtCents), first = true)
        next?.let { M13Fact(it.label, it.amountText) }
        if (product.prepaidCents > 0) M13Fact("溢缴", M5Format.yuan(product.prepaidCents))
        M13Fact("未出账", M5Format.yuan(product.unbilledCents)) { ui.go(M5Route.Unbilled(product.accountId)) }
        M13Label("未来账单 · 含普通账单和预计应还")
        m6BillPreviewRows(summary.months).forEachIndexed { i, row -> M13Fact(row.label, row.amountText, first = i == 0) }
        M13Hint(m6BillCheckNote(summary), Modifier.padding(vertical = 8.dp))
        var detailed by rememberSaveable { mutableStateOf(false) }
        if (summary.months.isNotEmpty()) M13Fact(if (detailed) "收起账单明细" else "查看账单逐月明细") { detailed = !detailed }
        if (detailed) summary.months.forEach { month ->
            M13Label("${m6YearMonthText(month.year, month.month)} · ${M5Format.yuan(month.totalCents)}")
            month.lines.forEachIndexed { i, line ->
                val part = product.periods.firstOrNull { it.period.id == line.periodId }
                val target = when {
                    part != null -> M5Route.InstallmentDetail(product.accountId, part.period.planId, part.period.id)
                    line.kind == M6BillLine.KIND_BILL -> M5Route.Bills(product.accountId,line.billId)
                    line.kind == M6BillLine.KIND_PREDICTED -> M5Route.Unbilled(product.accountId)
                    else -> null
                }
                M13Fact(line.label, M5Format.yuan(line.amountCents),
                    listOfNotNull(LocalDate.ofEpochDay(line.dueEpochDay).toString(), m6BillLineStatus(line)).joinToString(" · "),
                    first = i == 0, onClick = target?.let { { ui.go(it) } })
            }
        }
    }
}

@Composable
internal fun M6PlanPeriodEditSheetContent(
    productId: Long, planId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) {
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.singleOrNull { it.accountId == productId }
    val plan = product?.plans?.singleOrNull { it.plan.id == planId }
    if (product == null || plan == null) {
        M5EmptyState("calendar", "分期计划已变化")
        return
    }
    val review = remember { InstallmentReviewBasis(product, M5Format.epochDay()) }
    val sorted = remember { plan.periods.sortedBy { it.period.periodIndex } }
    var values by remember { mutableStateOf(sorted.map { creditPlainYuan(it.period.totalDueCents) }) }
    var reason by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val live = m6ValidatePeriodEdit(values, plan.plan.totalDueCents)
    val issue = when {
        product != review.product -> "分期已变化，请关闭后重新核对"
        else -> m6PlanEditBlockReason(plan, product.activeAllocations) ?: live.error
    }
    fun save() {
        if (busy || issue != null) return
        busy = true
        scope.launch {
            runCatching {
                repo.updatePlanPeriodAmounts(planId, live.amountsCents, reason.trim().ifBlank { "逐月修正" }, reviewed = review)
            }.onSuccess { close(); ui.toast("已更新逐月金额") }
                .onFailure { error = it.message ?: "更新失败" }
            busy = false
        }
    }
    M13Form("保存逐月金额", ::save, issue == null, busy, error ?: issue) {
        ProductValue(plan.plan.title, M5Format.yuan(plan.plan.totalDueCents), "${product.name} · 总额保持不变")
        M13Fields {
            M13Fact("当前合计", M5Format.yuan(live.totalCents), first = true)
            sorted.forEachIndexed { i, part ->
                M5Input(values[i], { value ->
                    error = null
                    values = values.toMutableList().also { it[i] = value }
                }, "第 ${plan.numberOf(part)} 期 · ${LocalDate.ofEpochDay(part.period.dueDate)}",
                    keyboardType = KeyboardType.Decimal, enabled = !busy)
            }
            M5Input(reason, { reason = it.take(40) }, "修改原因（可选）", enabled = !busy)
        }
    }
}
