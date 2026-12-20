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
import com.monertia.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

private fun OpenTarget.key() = billId?.let { "b$it" } ?: "p$periodId"

private fun CreditProductState.targetLabel(row: OpenTarget): String {
    row.billId?.let { return "账单 #$it" }
    val part = periods.singleOrNull { it.period.id == row.periodId } ?: return "期次 #${row.periodId}"
    return "${part.planTitle} · 第 ${planNumber(part)} 期"
}

internal fun CreditProductState.distributionPreview(future: Boolean): List<Pair<OpenTarget,Long>> {
    var pending = unallocatedCents
    return openTargets(future).mapNotNull { row ->
        val amount = minOf(row.outstanding,pending)
        pending -= amount
        if (amount > 0L) row to amount else null
    }
}

@Composable
internal fun ProductCreditActions(
    product: CreditProductState, day: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui
) {
    val c = LocalM5Colors.current
    val review = InstallmentReviewBasis(product,day)
    if (product.unallocatedCents > 0) {
        val rows = product.distributionPreview(true)
        M13Group(Modifier.padding(top = 12.dp)) {
            M13Fact("待分配款",M5Format.yuan(product.unallocatedCents),
                if (rows.isEmpty()) "暂无可接收的账单或期次" else "已还款或退款 · 分配时现金不变",first = true)
            val near = rows.filter { it.first.inWindow }.sumExactOf { it.second }
            if (near > 0) M13Fact("应用到近期",M5Format.yuan(near)) {
                showDistribution(false,review,repo,scope,ui)
            }
            if (rows.any { !it.first.inWindow }) M13Fact("提前还到未来",M5Format.yuan(rows.sumExactOf { it.second }),
                if (near > 0) "含近期 ${M5Format.yuan(near)}" else "抵扣后续应还") {
                showDistribution(true,review,repo,scope,ui)
            }
        }
    }
    val (pending,applied) = product.refundAdjustments.partition { it.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND }
    if (pending.isNotEmpty()) {
        M13Group(Modifier.padding(top = 12.dp)) {
            pending.forEachIndexed { i,adj ->
                M13Fact("退款改分配" + (adj.refundTxId?.let { " #$it" } ?: ""),
                    M5Format.yuan(adj.amountCents),"未分配 · 选择账单或独立期次",first = i == 0,color = c.brand) {
                    ui.sheet.showForm("退款改分配") { close ->
                        ProductRefundReallocSheet(review,adj.id,repo,scope,ui,close)
                    }
                }
            }
        }
    }
    if (applied.isNotEmpty()) {
        var expanded by androidx.compose.runtime.saveable.rememberSaveable(product.accountId) { mutableStateOf(applied.size <= 3) }
        M13Disclosure("已分配调整 · ${applied.size} 项",expanded,{ expanded = !expanded },Modifier.padding(top = 12.dp)) {
            applied.forEachIndexed { i,adj ->
                val b = adj.billId?.let { id -> product.bills.singleOrNull { it.bill.id == id } }
                val p = adj.periodId?.let { id -> product.periods.singleOrNull { it.period.id == id } }
                val target = when {
                    b != null -> "账单 #${b.bill.id} · ${M5Format.shortDate(b.bill.dueDate)}"
                    p != null -> "${p.planTitle} 第 ${product.planNumber(p)} 期"
                    else -> "关联款项已变化"
                }
                val source = adj.refundTxId
                val label = if (source == null) "更正调整" else "退款调整 #$source"
                M13Fact(target,M5Format.yuan(adj.amountCents),label,first = i == 0,
                    onClick = source?.let { { ui.go(M5Route.TxDetail(it)) } })
            }
        }
    }
}

private fun showDistribution(
    future: Boolean, review: InstallmentReviewBasis, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui
) {
    val title = if (future) "提前还到未来" else "应用到近期"
    val product = review.product
    val rows = product.distributionPreview(future)
    val applied = rows.sumExactOf { it.second }
    ui.sheet.showForm(title) { close ->
        val state by repo.dashboard.collectAsState()
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        BackHandler(busy) {}
        val stale = state.credit?.products?.singleOrNull { it.accountId == product.accountId } != product ||
            (state.calendar?.today?.toEpochDay() ?: M5Format.epochDay()) != review.day
        val issue = if (stale) "账单已变化，请重新核对" else error
        fun save() {
            if (busy || stale || applied <= 0L) return
            busy = true
            scope.launch {
                try {
                    val msg = applyUnallocatedAndMessage(repo,product.accountId,future,review)
                    close()
                    ui.toast(msg)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message ?: "未能分配" }
                finally { busy = false }
            }
        }
        M13Form("确认分配",::save,!stale && applied > 0L,busy,issue) {
            ProductValue("${product.name} · 本次分配",M5Format.yuan(applied),
                "分配后剩余 ${M5Format.yuan(product.unallocatedCents - applied)} · 现金不变")
            M13Group {
                rows.forEachIndexed { i,(row,cents) ->
                    M13Fact(product.targetLabel(row),M5Format.yuan(cents),"${LocalDate.ofEpochDay(row.dueDate)} · " +
                        if (row.overdue) "已逾期" else if (row.inWindow) "近期" else "未来",first = i == 0)
                }
            }
            if (future) M13Hint("提前抵扣未来应还，可能降低近期可用预算。")
            M13Group { M13Fact("取消",first = true) { if (!busy) close() } }
        }
    }
}

@Composable
private fun ProductRefundReallocSheet(
    review: InstallmentReviewBasis, adjustmentId: Long, repo: MonertiaRepository, scope: CoroutineScope,
    ui: M5Ui, close: () -> Unit
) {
    val state by repo.dashboard.collectAsState()
    val product = review.product
    val id = product.accountId
    val current = state.credit?.products?.singleOrNull { it.accountId == id }
    val adj = product.refundAdjustments.singleOrNull { it.id == adjustmentId &&
        it.kind == ObligationAdjustmentKind.UNALLOCATED_REFUND }
    val live = current?.refundAdjustments?.singleOrNull { it.id == adjustmentId }
    if (adj == null || live != adj) {
        M13Group(Modifier.padding(18.dp)) {
            M13Hint("没有可调整的分配",Modifier.padding(vertical = 12.dp))
            M13Fact("返回产品",onClick = close)
        }
        return
    }
    val targets = remember(product) { product.openTargets(true) }
    var targetKey by remember { mutableStateOf(targets.singleOrNull()?.key()) }
    val target = targets.singleOrNull { it.key() == targetKey }
    val stale = current != product || (state.calendar?.today?.toEpochDay() ?: M5Format.epochDay()) != review.day
    var text by remember { mutableStateOf(creditPlainYuan(adj.amountCents)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    BackHandler(busy) {}
    val amount = quickAmount(text)
    val issue = when {
        stale -> "可分配金额或账单已变化，请重新打开"
        targets.isEmpty() -> "暂无可接收的账单或独立期次"
        amount == null -> "请输入大于 0 的金额，最多两位小数"
        amount > adj.amountCents -> "最多可分配 ${M5Format.yuan(adj.amountCents)}"
        target != null && amount > target.outstanding -> "此项最多可接收 ${M5Format.yuan(target.outstanding)}"
        else -> error
    }
    fun save() {
        if (busy || issue != null || amount == null || target == null) return
        busy = true
        scope.launch {
            try {
                repo.reallocateRefundCredit(adj.id,target.billId,target.periodId,amount,reviewed = review)
                close()
                val rest = adj.amountCents - amount
                ui.toast(if (rest == 0L) "退款已分配" else "已分配 ${M5Format.yuan(amount)}，剩余 ${M5Format.yuan(rest)}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "未能修改分配" }
            finally { busy = false }
        }
    }
    fun label(row: OpenTarget) = "${product.targetLabel(row)} · ${M5Format.shortDate(row.dueDate)} · ${M5Format.yuan(row.outstanding)}"
    M13Form("更改退款分配",::save,issue == null && target != null,busy,issue) {
        M13Fields {
            adj.refundTxId?.let { tx ->
                M13Fact("#$tx ${product.name}退款",first = true) {
                    if (!busy) { close(); ui.go(M5Route.TxDetail(tx)) }
                }
            }
            M13Fact("剩余可分配",M5Format.yuan(adj.amountCents),first = adj.refundTxId == null)
            M13PickerRow("layers","分配到",target?.let(::label) ?: "选择一张账单或一个期次",
                targets.map { it.key() to label(it) },targetKey,!busy && !stale) { targetKey = it; error = null }
            M5Input(text,{ text = it; error = null },"本次改分配金额",keyboardType = KeyboardType.Decimal,
                enabled = !busy && !stale && targets.isNotEmpty())
            if (target != null && amount != null && issue == null) {
                M13ChangeRow("目标待还",M5Format.yuan(target.outstanding),M5Format.yuan(target.outstanding - amount))
                M13Fact("分配后剩余",M5Format.yuan(adj.amountCents - amount),"现金与总欠款不变")
            }
            M13Fact("取消") { if (!busy) close() }
        }
    }
}
