package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import kotlinx.coroutines.CoroutineScope
import java.time.LocalDate

private fun amount(cents: Long) = M5Format.yuan(cents)

@Composable
fun M5InstallmentsScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val products = state.credit?.products.orEmpty()
    val dues = remember(products) { installmentDues(products) }
    val groups = remember(dues) { dues.groupBy { it.productId } }
    val next = dues.filterNot { it.part.needsReview }
    val review = dues.filter { it.part.needsReview }
    val ordered = products.sortedBy { groups[it.accountId]?.firstOrNull()?.date ?: LocalDate.MAX }
    fun add() {
        ui.sheet.showScene("新增分期") { close -> M5InstallmentAddSheetContent(null, repo, scope, ui, close) }
    }
    M5DataChildPage("分期计划", ui.back, action = {
        if (products.isNotEmpty()) M13TitleAction("plus", "新增分期", ::add)
    }) {
        Spacer(Modifier.height(6.dp))
        ProductValue("各产品分期待还", amount(dues.sumExactOf { it.part.outstandingCents }),
            "不含已合并到账单的期次", ribbon = true)
        if (products.isEmpty()) {
            M5EmptyState("calendar", "暂无分期计划", sub = "添加信用产品后可新增或补录分期。")
            M5Button("添加信用产品", { ui.go(M5Route.Credit) })
            return@M5DataChildPage
        }
        Spacer(Modifier.height(8.dp))
        M13Section("按信用产品查看")
        M13Group {
            ordered.forEachIndexed { index, p ->
                val list = groups[p.accountId].orEmpty()
                val date = list.firstOrNull { !it.part.needsReview }
                val note = when {
                    p.plans.isEmpty() -> "暂无分期"
                    list.isEmpty() -> "查看 ${p.plans.size} 个计划"
                    else -> "${list.distinctBy { it.planId }.size} 个计划 · " +
                        if (date == null) "历史待核" else "${if (date.part.overdue) "逾期" else "下次"} ${date.date}"
                }
                M13Row("credit", p.name, note, amount(list.sumExactOf { it.part.outstandingCents }),
                    M13Tone.Mint, first = index == 0, tailColor = c.ink, minHeight = 65.dp) {
                    ui.go(M5Route.CreditInstallments(p.accountId))
                }
            }
        }
        if (next.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            M13Section("最近到期")
            M13Group { next.take(4).forEachIndexed { i, row -> DueRow(row, ui, i == 0, true) } }
        }
        if (review.isNotEmpty()) {
            M13Section("历史待核")
            M13Group { review.take(4).forEachIndexed { i, row -> DueRow(row, ui, i == 0, true) } }
        }
        if (dues.isEmpty()) M13Hint("暂无独立待还期次", Modifier.padding(vertical = 16.dp))
    }
}

@Composable
private fun DueRow(row: InstallmentDue, ui: M5Ui, first: Boolean, showProduct: Boolean = false) {
    val c = LocalM5Colors.current
    val status = when {
        row.part.needsReview -> " · 待核"
        row.part.overdue -> " · 逾期"
        row.part.paidCents > 0 -> " · 部分已还"
        else -> ""
    }
    M13Row("calendar", "${row.title.ifBlank { "分期" }} · 第 ${row.number} 期",
        (if (showProduct) "${row.productName} · " else "") + row.date + status,
        amount(row.part.outstandingCents), M13Tone.Mint, first = first,
        tailColor = if (row.part.overdue) c.danger else c.ink, minHeight = 65.dp) { ui.go(row.destination) }
}

@Composable
internal fun InstallmentMonthsScreen(productId: Long, state: DashboardState, ui: M5Ui) {
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    M5DataChildPage("逐月待还", ui.back) {
        if (product == null) {
            M5EmptyState("credit", "信用产品已不存在")
            return@M5DataChildPage
        }
        val dues = remember(product) { installmentDues(listOf(product)) }
        ScheduleHeader(product, dues)
        if (dues.isEmpty()) M13Hint("暂无独立待还期次", Modifier.padding(vertical = 16.dp))
        remember(dues) { dues.groupBy { it.month } }.forEach { (month, entries) ->
            Spacer(Modifier.height(8.dp))
            M13Section(month.toString() + "    " + amount(entries.sumExactOf { it.part.outstandingCents }))
            M13Group { entries.forEachIndexed { i, row -> DueRow(row, ui, i == 0) } }
        }
    }
}

@Composable
internal fun ScheduleHeader(product: CreditProductState, dues: List<InstallmentDue>) {
    Spacer(Modifier.height(6.dp))
    ProductValue("${product.name} · 分期待还", amount(dues.sumExactOf { it.part.outstandingCents }),
        "未并入账单 · ${dues.size} 期", ribbon = true)
}

@Composable
internal fun InstallmentDetailScreen(
    route: M5Route.InstallmentDetail, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui
) {
    val c = LocalM5Colors.current
    val (productId, planId, periodId) = route
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    val plan = product?.plans?.firstOrNull { it.plan.id == planId }
    M5DataChildPage("分期详情", ui.back) {
        if (product == null || plan == null) {
            M5EmptyState("credit", "分期计划已不存在", sub = "返回查看当前分期。")
            return@M5DataChildPage
        }
        val p = plan.plan
        val parts = plan.periods.sortedBy { it.period.periodIndex }
        val selected = parts.firstOrNull { it.period.id == periodId }
        val progress = m6PlanProgress(plan)
        val balance = plan.separateBalance()
        val caption = listOfNotNull(product.name, if (p.legacy) "历史补录" else null, plan.stateLabel()).joinToString(" · ")
        ProductValue(p.title.ifBlank { "分期" }, amount(balance), caption)
        if (periodId != null) {
            val label = when {
                selected == null -> "所选期次已变更，请返回重选"
                else -> "第 ${plan.numberOf(selected)} 期 · ${LocalDate.ofEpochDay(selected.period.dueDate)} · " +
                    periodValue(plan, selected)
            }
            Text(label, Modifier.padding(top = 12.dp, start = 4.dp), color = c.brand,
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
        fun pay(part: CreditPeriodState?) {
            ui.sheet.showForm("记录还款") { close ->
                M6RealRepaySheetContent(productId, repo, scope, ui, close, initialPeriodId = part?.period?.id)
            }
        }
        @Composable fun periodRow(part: CreditPeriodState, first: Boolean) {
            val date = LocalDate.ofEpochDay(part.period.dueDate)
            val status = listOfNotNull(
                when {
                    part.needsReview -> "历史待核"
                    part.overdue -> "已逾期"
                    else -> null
                },
                if (part.paidCents > 0) "已还 ${amount(part.paidCents)}" else null,
                if (part.activeRefundAdjustmentsCents > 0) "已调整 ${amount(part.activeRefundAdjustmentsCents)}" else null
            ).joinToString(" · ")
            val action: (() -> Unit)? = when {
                plan.voided -> null
                part.includedInBill -> ({ ui.go(M5Route.Bills(productId,part.period.includedInBillId)) })
                part.separateDue() -> ({ pay(part) })
                else -> null
            }
            InstallmentLine(date, plan.numberOf(part), periodValue(plan, part), status, first,
                color = when {
                    part.overdue -> c.danger
                    part.period.id == periodId -> c.accent
                    else -> c.ink
                }, onClick = action)
        }
        val spot = selected?.let(parts::indexOf)?.takeIf { it >= 0 } ?: parts.indexOfFirst { it.separateDue() }.coerceAtLeast(0)
        val first = (spot - 1).coerceIn(0, (parts.size - 6).coerceAtLeast(0))
        var showAll by rememberSaveable(planId) { mutableStateOf(false) }
        M13Group(Modifier.padding(top = 12.dp)) {
            val visible = if (showAll) parts else parts.drop(first).take(6)
            visible.forEachIndexed { index, part -> periodRow(part, index == 0) }
            if (parts.size > 6) M13Fact(if (showAll) "收起" else "全部 ${parts.size} 期") { showAll = !showAll }
        }
        if (plan.needsReview) M13Hint("旧排期中有待核月份，请按实际还款记录核对。", Modifier.padding(top = 10.dp))
        M13Group(Modifier.padding(top = 12.dp)) {
            if (!plan.voided) {
                val payable = if (periodId == null) balance > 0 else selected?.separateDue() == true
                if (payable) M13Fact(selected?.let { "还第 ${plan.numberOf(it)} 期" } ?: "记录还款",
                    selected?.let { amount(it.outstandingCents) }.orEmpty(),
                    first = true) { pay(selected) }
                else M13Fact("记录还款", when {
                    periodId == null -> "暂无独立待还期次"
                    selected == null -> "所选期次已变更"
                    selected.includedInBill -> "所选期次已并账"
                    else -> "所选期次已结清"
                }, first = true, color = c.muted)
                if (plan.lastFeeTarget() != null) M13Fact("追加手续费") {
                    ui.sheet.showForm("追加手续费") { close -> InstallmentFee(product, plan, repo, scope, ui, close) }
                } else M13Fact("追加手续费", "没有可追加的期次", color = c.muted)
                if (p.legacy) {
                    val editBlock = m6PlanEditBlockReason(plan, product.activeAllocations)
                    val correctBlock = m6PlanCorrectBlockReason(product, plan)
                    if (editBlock == null) M13Fact("逐月编辑") {
                        ui.sheet.showForm("编辑期次") { close -> M6PlanPeriodEditSheetContent(productId, planId, repo, scope, ui, close) }
                    } else M13Fact("逐月编辑", sub = editBlock)
                    if (correctBlock == null) M13Fact("安全纠正排期") {
                        ui.sheet.showScene("安全纠正排期") { close ->
                            M6ScheduleFormSheet(M6ScheduleFormMode.CORRECT, productId, planId, repo, scope, ui, close,
                                onDone = ui.back)
                        }
                    } else M13Fact("安全纠正排期", sub = correctBlock)
                }
                val reason = product.voidBlock(plan)
                if (reason == null) M13Fact("作废计划") {
                    ui.sheet.showForm("作废计划") { close -> VoidInstallment(product, plan, repo, scope, ui, close) }
                } else M13Fact("作废计划", sub = reason)
            }
            M13Fact("账单与分配", first = plan.voided) { ui.go(M5Route.Product(productId)) }
        }
        var expanded by rememberSaveable(planId) { mutableStateOf(false) }
        M13Disclosure("计划明细 · ${progress.label}", expanded, { expanded = !expanded }, Modifier.padding(top = 12.dp)) {
            if (!plan.voided) M13Fact("纠正错账", first = true) { ui.go(M5Route.FixErrors(productId)) }
            M13Fact("本金", amount(p.principalCents), first = plan.voided)
            M13Fact("手续费合计", amount(p.feeTotalCents))
            if (plan.activeFeeLinksCents > 0) M13Fact("其中追加", amount(plan.activeFeeLinksCents))
            if (p.prepaidAppliedCents > 0) M13Fact("已抵溢缴", amount(p.prepaidAppliedCents))
            if (plan.activeRefundAdjustmentsCents > 0) M13Fact("退款与调整", amount(plan.activeRefundAdjustmentsCents))
            M13Fact("有效应还", amount(plan.effectiveTotalDueCents))
            M13Fact("已还", amount(plan.paidCents))
            M13Fact("未并入账单的待还", amount(balance))
            if (parts.any { it.includedInBill }) M13Hint("并入账单的期次按所在账单核对余额。")
            M13Fact("起始日", LocalDate.ofEpochDay(p.startEpochDay).toString())
            m6FriendlyPlanNote(p.note)?.let { M13Fact("备注", it) }
            p.purchaseTxId?.let { id -> M13Fact("原消费", "#$id") { ui.go(M5Route.TxDetail(id)) } }
            plan.activeFeeLinkTxIds.forEach { id -> M13Fact("手续费记录", "#$id") { ui.go(M5Route.TxDetail(id)) } }
        }
        SavedInstallments(repo, state, planId)
    }
}

private fun periodValue(plan: CreditPlanState, part: CreditPeriodState): String = when {
    plan.voided || part.period.status == InstallmentPeriodStatus.VOIDED -> "已作废"
    part.includedInBill -> "并入账单 #${part.period.includedInBillId}"
    part.outstandingCents > 0L -> amount(part.outstandingCents)
    else -> "已结清"
}

/** Compact schedule rows. Only interactive rows need a 48 dp hit area. */
@Composable
internal fun InstallmentLine(
    date: LocalDate, number: Int, value: String, status: String, first: Boolean,
    color: Color = LocalM5Colors.current.ink, onClick: (() -> Unit)? = null
) {
    val c = LocalM5Colors.current
    if (!first && onClick != null) M5Divider()
    val rowShape = RoundedCornerShape(10.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = if (onClick == null) 32.dp else 48.dp)
        .then(if (onClick != null) Modifier.clip(rowShape).m5Pressable(shape = rowShape, onClick = onClick) else Modifier)
        .padding(vertical = 4.dp), contentAlignment = Alignment.CenterStart) {
        val small = maxWidth.value / LocalDensity.current.fontScale < 277 || value.length > 12
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(date.toString(), color = c.ink, fontSize = 15.sp, lineHeight = 21.sp)
                        if (!small) M13Hint("第 $number 期", Modifier.padding(start = 10.dp))
                    }
                    if (small) M13Hint("第 $number 期")
                }
                if (!small || value.length <= 10) Text(value, color = color, fontSize = 15.sp,
                    lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.widthIn(max = this@BoxWithConstraints.maxWidth * .46f))
                if (onClick != null) M5Icon("chev", c.muted, 15.dp)
            }
            if (small && value.length > 10) Text(value, color = color, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            if (status.isNotBlank()) M13Hint(status)
        }
    }
}
