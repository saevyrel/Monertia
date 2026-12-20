package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.CreditProductState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private fun CreditFixCandidate.label(action: CreditCorrectionAction) = when {
    action == CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE && !hasPurchaseTx -> "移除补录排期"
    else -> action.label
}

/** Only read candidates on entry. Each impact calculation runs once when the action is opened. */
@Composable
fun M6FixErrorsScreen(
    productId: Long?, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui
) {
    val c = LocalM5Colors.current
    val products = state.credit?.products.orEmpty()
    var selected by rememberSaveable(productId) {
        mutableStateOf(productId ?: products.firstOrNull { p ->
            p.deltaCents != 0L || p.plans.any { !it.voided && (it.needsReview || it.plan.purchaseTxId != null) }
        }?.accountId ?: products.firstOrNull()?.accountId)
    }
    val target = products.singleOrNull { it.accountId == selected }
    var retry by remember { mutableIntStateOf(0) }
    val today = state.calendar?.today?.toEpochDay() ?: M5Format.epochDay()
    var candidates by remember(target, retry, today) { mutableStateOf<List<CreditFixCandidate>?>(null) }
    var error by remember(target, retry, today) { mutableStateOf<String?>(null) }
    LaunchedEffect(target, state.loadedAt, retry, today) {
        if (target == null) return@LaunchedEffect
        try {
            candidates = repo.creditFixCandidates(target.accountId)
            error = null
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { error = e.message ?: "读取失败" }
    }
    key(selected) {
        M5DataChildPage("纠正错账", ui.back) {
            if (target != null) ProductValue(target.name, M5Format.yuan(target.debtCents),
                "近期 ${M5Format.yuan(target.qEffCents)} · 溢缴 ${M5Format.yuan(target.prepaidCents)}")
            if (products.size > 1 || (target == null && products.isNotEmpty())) {
                M13Group(Modifier.padding(top = 10.dp)) {
                    M13PickerRow("credit", "信用账户", target?.name ?: "请选择",
                        products.map { it.accountId.toString() to it.name }, selected?.toString()) {
                        selected = it.toLong()
                    }
                }
                Spacer(Modifier.height(10.dp))
            } else target?.let { M13Hint("信用账户 · ${it.name}", Modifier.padding(vertical = 10.dp)) }
            if (target == null) {
                M5EmptyState("credit", if (products.isEmpty()) "还没有信用产品" else "原信用账户已变化")
                M13Group {
                    M13Fact("信用管理", first = true) { ui.go(M5Route.Credit) }
                    M13Fact("旧账核对") { ui.go(M5Route.LegacyReview()) }
                }
                return@M5DataChildPage
            }
            val accountId = target.accountId
            val rows = candidates
            if (target.deltaCents != 0L || target.overdueCents > 0) M13Panel {
                if (target.deltaCents != 0L) M13Fact("待核差额", M5Format.signedMoney(target.deltaCents),
                    first = true, color = c.warning)
                if (target.overdueCents > 0) M13Fact("逾期", M5Format.yuan(target.overdueCents),
                    first = target.deltaCents == 0L, color = c.danger)
            }
            M13Group {
                when {
                    error != null -> M13Fact("读取失败", sub = error.orEmpty(), first = true) { retry++ }
                    rows == null -> M13Hint("正在读取…", Modifier.padding(vertical = 14.dp))
                    rows.isEmpty() -> M13Hint("没有待核对的分期或重复消费", Modifier.padding(vertical = 15.dp))
                    else -> rows.forEachIndexed { index, item ->
                        val plan = item.planId?.takeUnless { item.key.startsWith("tx:") }?.let { id ->
                            target.plans.firstOrNull { it.plan.id == id }
                        }
                        val source = item.purchaseTxId
                        val name = item.title.ifBlank { if (plan != null) "分期" else "信用消费" }
                        val subtitle = when {
                            item.needsReview -> "历史期次待核"
                            plan != null && plan.plan.legacy -> "历史补录"
                            plan != null -> "分期消费"
                            else -> "未出账 · 核对是否重复"
                        }
                        M13Fact(name, M5Format.yuan(item.amountCents), subtitle, first = index == 0) {
                            if (plan != null) ui.go(M5Route.InstallmentDetail(accountId, plan.plan.id))
                            else if (source != null) ui.go(M5Route.TxDetail(source))
                        }
                        if (plan?.plan?.legacy == true) {
                            val block = m6PlanCorrectBlockReason(target,plan)
                            if (block == null) M13Fact("按已核对排期修正") {
                                ui.sheet.showScene("安全纠正排期") { close ->
                                    M6ScheduleFormSheet(M6ScheduleFormMode.CORRECT,accountId,plan.plan.id,
                                        repo,scope,ui,close) { retry++ }
                                }
                            } else M13Fact("按已核对排期修正", sub = block)
                        }
                        item.suggestedActions.forEach { action ->
                            val already = action == CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY &&
                                item.legacy && !item.hasPurchaseTx && target.deltaCents >= 0
                            if (already) M13Fact(item.label(action), "已是补录", color = c.sub, emphasis = false)
                            else if (plan == null && source != null && action == CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE) {
                                M13Fact(item.label(action),sub = "核对旧账差异和凭证") {
                                    ui.go(M5Route.LegacyReview(accountId,source))
                                }
                            } else M13Fact(item.label(action)) {
                                ui.sheet.showForm("纠正影响") { close ->
                                    FixImpact(item,action,repo,scope,ui,close) { retry++ }
                                }
                            }
                        }
                    }
                }
                M13Fact("补录分期") { m6OpenBackfillSheet(accountId,repo,scope,ui) { retry++ } }
                M13Fact("核对账单截图") { ui.go(M5Route.Scan) }
                M13Fact("旧账核对") { ui.go(M5Route.LegacyReview(accountId)) }
                M13Fact("产品详情") { ui.go(M5Route.Product(accountId)) }
                M13Fact("重试读取") { retry++ }
            }
            var open by rememberSaveable(accountId) { mutableStateOf(false) }
            M13Disclosure("欠款明细",open,{ open = !open },Modifier.padding(top = 12.dp)) {
                M13Fact("未出账",M5Format.yuan(target.unbilledCents),first = true) { ui.go(M5Route.Unbilled(accountId)) }
                M13Fact("账单与分期",M5Format.yuan(target.obligationCents)) { ui.go(M5Route.Bills(accountId)) }
                M13Fact("分期计划","${m6LivePlans(target).size} 个") { ui.go(M5Route.CreditInstallments(accountId)) }
                M13Fact("待核差额",M5Format.signedMoney(target.deltaCents))
            }
        }
    }
}

private data class CheckedCorrection(val basis: InstallmentReviewBasis, val preview: CreditCorrectionPreview)

@Composable
private fun FixImpact(
    item: CreditFixCandidate, action: CreditCorrectionAction, repo: MonertiaRepository,
    scope: CoroutineScope, ui: M5Ui, close: () -> Unit, onExecuted: () -> Unit
) {
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.singleOrNull { it.accountId == item.productId }
    val fromTx = item.key.startsWith("tx:")
    val targetPlan = item.planId.takeUnless { fromTx }
    val targetTx = item.purchaseTxId.takeIf { fromTx }
    var attempt by remember { mutableIntStateOf(0) }
    var checked by remember(attempt) { mutableStateOf<CheckedCorrection?>(null) }
    var error by remember(attempt) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val today = M5Format.epochDay()
    LaunchedEffect(attempt) {
        if (product == null) {
            error = "信用产品已变化"
            return@LaunchedEffect
        }
        try {
            val preview = repo.previewCreditCorrection(action, targetPlan,targetTx)
            require(preview.productId == item.productId && preview.debtBeforeCents == product.debtCents &&
                preview.obligationBeforeCents == product.obligationCents &&
                preview.unbilledBeforeCents == product.unbilledCents) { "账本已变化，请重新预览" }
            checked = CheckedCorrection(InstallmentReviewBasis(product,today), preview)
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { error = e.message ?: "预览失败" }
    }
    val current = checked
    val pv = current?.preview
    val stale = current != null && (current.basis.product != product || current.basis.day != today ||
        state.credit?.totals?.cashCents != current.preview.cashBeforeCents)
    val issue = when {
        stale -> "账本或日期已变化，请重新预览"
        error != null -> error
        pv?.alreadyApplied == true -> "该操作已处理"
        pv?.allowed == false -> pv.blockers.firstOrNull() ?: "请先核对关联记录"
        else -> null
    }
    BackHandler(enabled = busy) {}
    fun apply() {
        if (busy || issue != null || current == null || pv == null || !pv.allowed || pv.alreadyApplied) return
        busy = true
        scope.launch {
            try {
                val result = repo.applyCreditCorrection(action, targetPlan,targetTx,reason = item.label(action),
                    reviewed = pv,basis = current.basis)
                close()
                ui.toast(if (result.alreadyApplied) "已处理" else "已纠正 · ${item.title}")
                onExecuted()
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "请重新预览" }
            finally { busy = false }
        }
    }
    M13Form(item.label(action), ::apply, issue == null && pv?.allowed == true, busy, issue, destructive = true) {
        M13Panel {
            M13Fact("纠正方式",item.label(action),first = true)
            val title = pv?.title?.ifBlank { item.title } ?: item.title
            val txId = pv?.purchaseTxId ?: item.purchaseTxId
            if (txId != null) M13Fact(title,"#$txId") { if (!busy) { close(); ui.go(M5Route.TxDetail(txId)) } }
            else M13Hint(title,Modifier.padding(vertical = 6.dp))
            if (pv != null) {
                fun money(cents: Long) = M5Format.signedMoney(cents)
                @Composable fun change(label: String, before: Long, after: Long) {
                    if (before != after) M13ChangeRow(label,money(before),money(after))
                }
                change("产品欠款",pv.debtBeforeCents,pv.debtAfterCents)
                change("应还合计",pv.obligationBeforeCents,pv.obligationAfterCents)
                change("未出账",pv.unbilledBeforeCents,pv.unbilledAfterCents)
                change("当月待还",pv.monthBeforeCents,pv.monthAfterCents)
                change("近期应还",pv.currentDueBeforeCents,pv.currentDueAfterCents)
                change("期初应还",pv.openingBeforeCents,pv.openingAfterCents)
                change("已导入排期",pv.aggregateBeforeCents,pv.aggregateAfterCents)
                change("待核差额",pv.deltaBeforeCents,pv.deltaAfterCents)
                if (pv.cashDeltaCents == 0L) M13Fact("实际现金",money(pv.cashBeforeCents) + " · 不变",first = true)
                else change("实际现金",pv.cashBeforeCents,pv.cashAfterCents)
                if (pv.allowed && !pv.alreadyApplied) M13Hint(when (action) {
                    CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE -> if (item.hasPurchaseTx) "原消费保留，退回未出账。" else "移除排期，欠款保留。"
                    CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE -> if (fromTx) "撤销这笔信用消费。" else "同时撤销分期和原消费。"
                    CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY -> pv.message
                },Modifier.padding(bottom = 8.dp))
            } else if (error == null) M13Hint("正在预览…")
            if (product != null) M13Fact("产品详情") {
                if (!busy) { close(); ui.go(M5Route.Product(product.accountId)) }
            }
            M13Fact("重新预览") { if (!busy) attempt++ }
            M13Fact("取消") { if (!busy) close() }
        }
        if (pv != null && product != null) {
            if (pv.relatedRefs.isNotEmpty() || pv.blockers.size > 1)
                CorrectionLinks(product,pv,ui,close)
            var all by remember { mutableStateOf(false) }
            M13Disclosure("完整对比",all,{ all = !all }) {
                m6FixPreviewRows(product,pv).forEachIndexed { i, row -> M13Fact(row.first,row.second,first = i == 0) }
            }
        }
    }
}

@Composable
internal fun CorrectionLinks(product: CreditProductState, preview: CreditCorrectionPreview, ui: M5Ui, close: () -> Unit) {
    M13Panel {
        val id = product.accountId
        preview.relatedRefs.forEachIndexed { index, ref ->
            val route = when (ref.kind) {
                "BILL_INCLUSION","BILL_ITEM" -> M5Route.Bills(id,ref.refId)
                "FIXED_COST" -> M5Route.FixedCosts
                "BALANCE" -> M5Route.AccountDetail(id)
                "REPAYMENT","PERIOD_ALLOCATION" -> M5Route.Payments(id)
                "REFUND" -> ref.refId?.let { M5Route.TxDetail(it) } ?: M5Route.Product(id)
                "FEE_LINK" -> preview.planId?.let { M5Route.InstallmentDetail(id,it) } ?: M5Route.Product(id)
                else -> M5Route.Product(id)
            }
            M13Fact(m6FixRefKindLabel(ref), sub = ref.label, first = index == 0) { close(); ui.go(route) }
        }
        preview.blockers.filterNot { reason -> preview.relatedRefs.any { it.label == reason } }.distinct().forEach {
            M13Hint(it,Modifier.padding(vertical = 6.dp))
        }
    }
}
