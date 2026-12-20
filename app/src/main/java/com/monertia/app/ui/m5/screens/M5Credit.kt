@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.monertia.app.ui.m5.screens

import com.monertia.app.data.*
import com.monertia.app.data.backup.*
import com.monertia.app.ui.m5.*

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Card
import com.monertia.app.ui.m5.M5Chip
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5EmptyState
import com.monertia.app.ui.m5.M5FlatCard
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5IconButton
import com.monertia.app.ui.m5.M5Input
import com.monertia.app.ui.m5.M5KV
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.M5Tag
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5Dues
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * M5 V3.2 信用管理 (child). Q / 总欠款 / 未出账 are separate real engine totals;
 * incomplete/unknown credit states stay explicit and offer real confirm/estimate/add actions.
 */
@Composable
fun M5CreditScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui
) {
    val c = LocalM5Colors.current
    val today = remember { M5Format.epochDay() }
    val credit = state.credit
    val budget = state.budget
    val knownBudget = budget != null && (budget.status == BudgetStatus.ACTIVE || budget.status == BudgetStatus.ESTIMATED)
    val products = credit?.products.orEmpty()
    val totals = credit?.totals
    // Estimated mode reserves the known debt total (qBudgetCents); complete mode uses real in-window Q (qEffCents).
    val q = if (state.budget?.status == com.monertia.core.model.BudgetStatus.ESTIMATED) {
        state.budget?.qBudgetCents ?: 0L
    } else totals?.qEffCents ?: 0L
    val estimated = state.budget?.status == com.monertia.core.model.BudgetStatus.ESTIMATED
    val debt = totals?.debtCents ?: 0L
    val unbilled = totals?.unbilledCents ?: 0L
    val overdue = totals?.overdueCents ?: 0L
    val stateKey = credit?.state ?: CreditState.UNKNOWN
    val unknown = credit == null || stateKey == CreditState.UNKNOWN
    val none = stateKey == CreditState.CONFIRMED_NONE
    val dues = remember(state.credit, state.loadedAt) { m5Dues(state) }
    var actionBusy by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    fun runAct(block: suspend () -> String) {
        if (actionBusy) return
        actionBusy = true
        actionError = null
        scope.launch {
            runCatching { block() }
                .onSuccess { ui.toast(it) }
                .onFailure { actionError = it.message ?: "操作失败，请重试" }
            actionBusy = false
        }
    }

    fun openAddProduct() {
        ui.sheet.showForm("添加信用产品") { close -> CreditAddProductSheet(repo, scope, ui, close) }
    }

    fun applyUnallocated(productId: Long, future: Boolean) {
        scope.launch {
            runCatching { applyUnallocatedAndMessage(repo, productId, future) }
                .onSuccess { ui.toast(it) }
                .onFailure { ui.toast(it.message ?: "应用待分配款失败，请重试") }
        }
    }

    val needConfirmCard = credit == null || stateKey == CreditState.UNKNOWN || stateKey == CreditState.LEGACY ||
        stateKey == CreditState.INCOMPLETE || stateKey == CreditState.ESTIMATED

    Column(Modifier.fillMaxSize().background(c.bg).navigationBarsPadding()) {
        // ---------------- Fixed child top bar (stays visible while content scrolls) ----------------
        M5FixedTopBar(
            title = "信用管理", onBack = { ui.back() },
            action = { M5IconButton("plus", onClick = { openAddProduct() }, contentDescription = "添加信用产品") }
        )
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 40.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                // ---------------- Hero flat card ----------------
                M5FlatCard(Modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("近期应还", color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (unknown) M5Tag("待确认", color = c.warning, background = c.warning.copy(alpha = 0.13f))
                                if (overdue > 0L) M5Tag("含逾期 ${M5Format.yuanNoDecimals(overdue)}", color = c.danger, background = c.danger.copy(alpha = 0.10f))
                                if (stateKey == CreditState.ESTIMATED) M5Tag("按欠款估算", color = c.warning, background = c.warning.copy(alpha = 0.13f))
                            }
                        }
                        Text(
                            if (unknown) "—" else M5Format.yuan(q),
                            color = if (unknown) c.muted else c.brand,
                            fontSize = 42.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.3).sp, lineHeight = 48.sp,
                            modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)
                        )
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("总欠款", color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                Text(if (unknown) "—" else M5Format.yuan(debt), color = if (unknown) c.muted else c.brand, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                            }
                            Box(Modifier.width(1.dp).height(36.dp).background(c.line))
                            Column(Modifier.weight(1f)) {
                                Text("未出账", color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                Text(if (unknown) "—" else M5Format.yuan(unbilled), color = if (unknown) c.muted else c.brand, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
                Text(
                    when {
                        estimated -> "当前按「按欠款估算」：估算金额已占用预留（含未出账）；补齐账单/分期后，未出账就不计入近期应还。"
                        knownBudget -> "近期应还已预留；未出账不计入近期应还。"
                        else -> "确认信用情况并生成预算后，近期应还才会预留；未出账不计入近期应还。"
                    },
                    color = c.muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 10.dp)
                )

                // ---------------- Credit completeness / confirmation ----------------
                if (needConfirmCard) {
                    Spacer(Modifier.height(12.dp))
                    val title = when (stateKey) {
                        CreditState.UNKNOWN -> "信用情况待确认"
                        CreditState.LEGACY -> "旧信用资料待完善"
                        CreditState.INCOMPLETE -> "信用资料待完善"
                        CreditState.ESTIMATED -> "当前按现有欠款估算"
                        else -> "信用情况待确认"
                    }
                    val desc = when (stateKey) {
                        CreditState.UNKNOWN -> "先确认有没有信用负债：没有负债请选择「确认没有信用负债」；正在使用花呗、月付等请先添加信用产品。未确认前不会生成精确的每日额度。"
                        CreditState.LEGACY -> "旧账本只记录了欠款总额，没有账单/分期明细。可先按现有欠款保守估算（会占用近期应还并生成预算），或到分期计划补录历史分期后再确认。"
                        CreditState.INCOMPLETE -> "部分信用产品的账单、分期或到期日还不完整，当前只按已知数据展示。补齐并确认后才会生成精确的每日额度；如暂时无法补齐，也可按现有欠款保守估算。"
                        CreditState.ESTIMATED -> "现已按现有欠款保守估算并生成预算；补录账单/分期并确认后可切换为精确计算。"
                        else -> "确认后预算才会按真实近期应还计算。"
                    }
                    M5FlatCard(Modifier.fillMaxWidth(), padding = PaddingValues(14.dp)) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                M5Icon("warning", tint = c.warning, size = 18.dp)
                                Text(title, color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(desc, color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 6.dp))
                            val errors = credit?.errors.orEmpty()
                            if (errors.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                errors.take(3).forEach { err ->
                                    Text("· $err", color = c.warning, fontSize = 11.sp, lineHeight = 16.sp)
                                }
                                if (errors.size > 3) {
                                    Text("· 另有 ${errors.size - 3} 项待核对", color = c.warning, fontSize = 11.sp, lineHeight = 16.sp)
                                }
                            }
                            if (actionError != null) {
                                Spacer(Modifier.height(8.dp))
                                M5Banner(actionError!!, kind = M5BannerKind.ERROR)
                            }
                            Spacer(Modifier.height(10.dp))
                            when (stateKey) {
                                CreditState.UNKNOWN -> {
                                    M5Button(
                                        text = "确认没有信用负债", onClick = {
                                            runAct {
                                                repo.confirmNoCredit()
                                                "已确认没有信用负债"
                                            }
                                        }, enabled = !actionBusy, loading = actionBusy
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    M5Button("添加信用产品", { openAddProduct() }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy)
                                }
                                CreditState.LEGACY -> {
                                    if (debt > 0L) {
                                        M5Button(
                                            text = "按现有欠款估算", onClick = {
                                                runAct {
                                                    repo.estimateCreditFromLegacy()
                                                    "已按现有欠款估算"
                                                }
                                            }, enabled = !actionBusy, loading = actionBusy
                                        )
                                        Spacer(Modifier.height(8.dp))
                                    }
                                    M5Button("补录分期", { ui.go(M5Route.Installments) }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy)
                                }
                                CreditState.ESTIMATED -> {
                                    M5Button(
                                        text = "确认信用情况", onClick = {
                                            runAct {
                                                repo.confirmCreditOverview()
                                                val st = repo.dashboard.value.credit?.state
                                                if (st == CreditState.COMPLETE) "信用情况已确认" else "已记录确认；仍有账单/分期/到期日待补齐，暂按欠款估算"
                                            }
                                        }, enabled = !actionBusy, loading = actionBusy
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    M5Button("补录分期", { ui.go(M5Route.Installments) }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy)
                                }
                                else -> {
                                    M5Button(
                                        text = "确认信用情况", onClick = {
                                            runAct {
                                                repo.confirmCreditOverview()
                                                val st = repo.dashboard.value.credit?.state
                                                if (st == CreditState.COMPLETE) "信用情况已确认" else "已记录确认；仍有账单/分期/到期日待补齐"
                                            }
                                        }, enabled = !actionBusy, loading = actionBusy
                                    )
                                    if (debt > 0L) {
                                        Spacer(Modifier.height(8.dp))
                                        M5Button(
                                            text = "按现有欠款估算", onClick = {
                                                runAct {
                                                    repo.estimateCreditFromLegacy()
                                                    "已按现有欠款估算"
                                                }
                                            }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // ---------------- Due soon ----------------
                Column(Modifier.fillMaxWidth().padding(top = 17.dp)) {
                    M5SectionHeader("接下来到期")
                    if (dues.isEmpty()) {
                        Text(
                            if (unknown) "信用情况待确认后显示近期应还。" else "近期没有应还账单",
                            color = c.muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 6.dp)
                        )
                    } else {
                        dues.forEach { due ->
                            CreditDueStrip(
                                title = "${M5Format.monthDay(due.dueEpochDay)} · ${due.productName}" + if (due.kind == "分期") " · ${due.title}" else "",
                                sub = when {
                                    due.overdue -> "${if (due.kind == "分期") "分期" else "已出账"} · 已逾期"
                                    due.kind == "分期" -> "分期 · 待还"
                                    else -> "已出账 · 待还"
                                },
                                amount = M5Format.yuan(due.amountCents),
                                overdue = due.overdue,
                                onClick = { ui.go(M5Route.Product(due.productId)) }
                            )
                        }
                        if (!knownBudget && !unknown) {
                            Text(
                                "当前尚未生成预算；确认信用情况后，近期应还才会计入可用资金预留。",
                                color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                }

                // ---------------- Credit products ----------------
                Column(Modifier.fillMaxWidth().padding(top = 17.dp)) {
                    M5SectionHeader("信用产品")
                    if (products.isEmpty()) {
                        if (none) {
                            M5EmptyState(
                                icon = "credit",
                                title = "没有信用负债",
                                sub = "已确认没有信用负债。如以后使用花呗、月付等，可在这里添加信用产品。"
                            )
                            M5Button("添加信用产品", { openAddProduct() }, kind = M5ButtonKind.SECONDARY)
                        } else {
                            M5EmptyState(
                                icon = "credit",
                                title = "还没有信用产品",
                                sub = "正在使用花呗、月付等信用产品？添加后可按账单、分期记录真实应还；没有负债也可直接确认。"
                            )
                            M5Button("添加信用产品", { openAddProduct() }, kind = M5ButtonKind.PRIMARY)
                        }
                    } else {
                        products.forEach { p ->
                            CreditProductCard(
                                product = p,
                                estimated = estimated,
                                onDetail = { ui.go(M5Route.Product(p.accountId)) },
                                onRepay = {
                                    ui.sheet.show("记录还款") { close -> M5RepaySheetContent(p.accountId, repo, scope, ui, close) }
                                },
                                onApplyNow = { applyUnallocated(p.accountId, false) },
                                onApplyFuture = { applyUnallocated(p.accountId, true) }
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@Composable
private fun CreditDueStrip(title: String, sub: String, amount: String, overdue: Boolean, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp).clip(rowShape).m5Pressable(role = Role.Button, shape = rowShape, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(12.dp).height(42.dp)) {
            Box(Modifier.align(Alignment.TopStart).padding(start = 5.dp).width(2.dp).height(42.dp).background(c.line))
            Box(
                Modifier.align(Alignment.TopStart).padding(start = 2.dp, top = 7.dp).size(8.dp)
                    .clip(RoundedCornerShape(1.5.dp)).background(if (overdue) c.danger else c.hero)
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = if (overdue) c.danger else c.muted, fontSize = 11.sp, fontWeight = if (overdue) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.padding(top = 2.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text(amount, color = if (overdue) c.danger else c.brand, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.width(2.dp))
        M5Icon("chev", tint = c.muted, size = 14.dp)
    }
}

@Composable
private fun CreditProductCard(
    product: CreditProductState,
    estimated: Boolean = false,
    onDetail: () -> Unit,
    onRepay: () -> Unit,
    onApplyNow: () -> Unit,
    onApplyFuture: () -> Unit
) {
    val c = LocalM5Colors.current
    val nextDue = product.bills.filter { it.outstandingCents > 0L && (it.inWindow || it.overdue) }
        .minByOrNull { it.bill.dueDate }?.bill?.dueDate
        ?: product.periods.filter { !it.includedInBill && it.outstandingCents > 0L && (it.inWindow || it.overdue) }
            .minByOrNull { it.period.dueDate }?.period?.dueDate
    M5Card(Modifier.fillMaxWidth().padding(bottom = 12.dp), padding = PaddingValues(16.dp)) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(c.softSurface), contentAlignment = Alignment.Center) {
                    M5Icon("credit", tint = c.accent, size = 19.dp)
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(product.name, color = c.ink, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (product.overdueCents > 0L) M5Tag("已逾期", color = c.danger, background = c.danger.copy(alpha = 0.10f))
                        if (!product.dataComplete) M5Tag("待核对", color = c.warning, background = c.warning.copy(alpha = 0.13f))
                        if (product.prepaidCents > 0L) M5Tag("溢缴 ${M5Format.yuanNoDecimals(product.prepaidCents)}", color = c.positive, background = c.positive.copy(alpha = 0.10f))
                    }
                }
                M5Link("详情", onDetail)
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("总欠款", color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    Text(M5Format.yuan(product.debtCents), color = c.brand, fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 3.dp), maxLines = 1)
                }
                Column(Modifier.weight(1f)) {
                    Text("未出账", color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    Text(M5Format.yuan(product.unbilledCents), color = c.brand, fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 3.dp), maxLines = 1)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(c.softSurface).padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(if (product.overdueCents > 0L) c.danger else c.accent))
                Text(
                    buildString {
                        if (estimated) {
                            append("按欠款估算 · 估算预留 ${M5Format.yuan(product.debtCents)}")
                            if (product.unbilledCents > 0L) append("（含未出账 ${M5Format.yuan(product.unbilledCents)}）")
                            if (product.debtCents <= 0L) append(" · 当前无欠款")
                        } else {
                            append("近期应还 ${M5Format.yuan(product.qEffCents)}")
                            if (nextDue != null) append(" · ${M5Format.monthDay(nextDue)} 到期")
                            if (product.overdueCents > 0L) append(" · 已逾期 ${M5Format.yuan(product.overdueCents)}")
                            if (product.qEffCents <= 0L && product.unbilledCents > 0L) append(" · 未出账待生成账单")
                            if (product.qEffCents <= 0L && product.unbilledCents <= 0L && product.debtCents <= 0L) append(" · 当前无欠款")
                        }
                    },
                    color = if (product.overdueCents > 0L) c.danger else c.sub,
                    fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            if (product.unallocatedCents > 0L) {
                Spacer(Modifier.height(8.dp))
                M5Banner(
                    "待分配款 ${M5Format.yuan(product.unallocatedCents)}：已还款或退款形成、尚未分配到具体账单/期次；可应用到近期未清义务，或提前还到未来。",
                    kind = M5BannerKind.WARN
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M5Button("应用到近期", onApplyNow, kind = M5ButtonKind.SECONDARY, modifier = Modifier.weight(1f))
                    M5Button("提前还到未来", onApplyFuture, kind = M5ButtonKind.OUTLINE, modifier = Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(10.dp))
            M5Button("记录还款", onRepay, kind = M5ButtonKind.PRIMARY)
        }
    }
}

// ================================================================== shared repayment sheet (also used by product page)

@Composable
internal fun M5RepaySheetContent(
    initialProductId: Long?,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit
) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val products = state.credit?.products.orEmpty()
    val cashAccounts = state.accountViews.filter { it.kind.name == "CASH" && !it.archived }
    if (products.isEmpty()) {
        M5EmptyState("credit", "还没有信用产品", sub = "先添加信用产品后再记录还款。")
        Spacer(Modifier.height(8.dp))
        M5Button("去信用管理", { close(); ui.go(M5Route.Credit) }, kind = M5ButtonKind.PRIMARY)
        Spacer(Modifier.height(8.dp))
        M5Button("关闭", { close() }, kind = M5ButtonKind.SECONDARY)
        return
    }
    val firstProduct = products.firstOrNull { it.accountId == initialProductId } ?: products.first()
    var productId by remember { mutableStateOf(firstProduct.accountId) }
    val product = products.firstOrNull { it.accountId == productId } ?: products.first()
    val defaultCashId = state.defaultAccountId?.takeIf { id -> cashAccounts.any { it.id == id } } ?: cashAccounts.firstOrNull()?.id
    var cashId by remember { mutableStateOf(defaultCashId) }
    val cashAccount = cashAccounts.firstOrNull { it.id == cashId } ?: cashAccounts.firstOrNull()
    fun defaultAmount(p: CreditProductState): String {
        val due = minOf(p.qEffCents, p.debtCents).coerceAtLeast(0L)
        return if (due > 0L) creditPlainYuan(due) else ""
    }
    var amountText by remember { mutableStateOf(defaultAmount(firstProduct)) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val cents = M5Format.parseYuan(amountText) ?: 0L
    val qEff = product.qEffCents
    val estimatedCredit = state.budget?.status == BudgetStatus.ESTIMATED
    val budgetQ = state.budget?.qBudgetCents ?: 0L

    Text("信用产品", color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        products.forEach { p ->
            M5Chip(
                text = p.name, selected = p.accountId == product.accountId,
                onClick = {
                    productId = p.accountId
                    amountText = defaultAmount(p)
                    error = null
                }
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    M5FlatCard(Modifier.fillMaxWidth(), padding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
        Column(Modifier.fillMaxWidth()) {
            M5KV(
                if (estimatedCredit) "估算预留" else "近期应还",
                M5Format.yuan(if (estimatedCredit) product.debtCents else product.qEffCents),
                valueColor = if (product.overdueCents > 0L) c.danger else c.ink
            )
            M5Divider()
            M5KV("总欠款", M5Format.yuan(product.debtCents))
            M5Divider()
            M5KV("未出账", M5Format.yuan(product.unbilledCents))
            if (product.overdueCents > 0L) {
                M5Divider()
                M5KV("其中逾期", M5Format.yuan(product.overdueCents), valueColor = c.danger)
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    M5Input(
        value = amountText,
        onChange = { amountText = it.filter { ch -> ch.isDigit() || ch == '.' }; error = null },
        label = "还款金额（元）", leading = "¥", keyboardType = KeyboardType.Decimal, modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(10.dp))
    Text("扣款账户", color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))
    if (cashAccounts.isEmpty()) {
        M5Banner("还没有可用的现金账户。请先到「账户与对账」添加现金账户，再记录还款。", kind = M5BannerKind.WARN)
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            cashAccounts.forEach { acc ->
                M5Chip(text = acc.name, selected = cashAccount?.id == acc.id, onClick = { cashId = acc.id; error = null })
            }
        }
        if (cashAccount != null) {
            Text("账户可用余额 ${M5Format.yuan(cashAccount.balanceCents)}", color = c.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
    Spacer(Modifier.height(8.dp))
    val notice = when {
        cents <= 0L -> "输入还款金额后显示真实影响。"
        estimatedCredit && product.debtCents > 0L && cents <= product.debtCents ->
            "当前为「按欠款估算」（估算预留 ${M5Format.yuan(budgetQ)}）：本次还款 ${M5Format.yuan(cents)} 会等额减少总欠款与估算预留；现金与预留等额减少，本周期可用于日常、今日额度与今天还能花不变（预计可用按重算结果）。"
        estimatedCredit && product.debtCents > 0L ->
            "当前为「按欠款估算」：其中 ${M5Format.yuan(product.debtCents)} 减少总欠款与估算预留，超出部分 ${M5Format.yuan(cents - product.debtCents)} 成为溢缴；现金减少而估算预留只减少 ${M5Format.yuan(product.debtCents)}，今日额度与预计可用按重算结果变化（通常下降）。"
        product.debtCents <= 0L -> "当前总欠款为 0；本次还款 ${M5Format.yuan(cents)} 会成为溢缴（可用于后续信用消费），不会减少任何应还；现金减少而近期应还不变，今日额度与预计可用将按重算结果变化。"
        cents <= qEff -> "本次还款不超过近期应还 ${M5Format.yuan(qEff)}：现金与近期应还等额减少，今日额度、今天还能花与预计可用天数不变。"
        qEff <= 0L -> "当前没有近期应还；本次还款 ${M5Format.yuan(cents)} 会减少总欠款并记为待分配（可抵减之后到期的应还），超出全部欠款的部分成为溢缴。现金减少而近期应还不变，今日额度与预计可用天数将按重算结果变化。"
        else -> "近期应还只减少 ${M5Format.yuan(qEff)}；超出部分 ${M5Format.yuan(cents - qEff)} 会减少总欠款并记为待分配（可抵减之后到期的应还），超出全部欠款的部分成为溢缴。现金减少但近期应还只减少 ${M5Format.yuan(qEff)}，今日额度与预计可用天数将按实际重算结果变化。"
    }
    M5Banner(notice, kind = if (cents <= 0L || (cents > 0L && ((estimatedCredit && cents <= product.debtCents) || (!estimatedCredit && cents <= qEff)) && product.debtCents > 0L)) M5BannerKind.INFO else M5BannerKind.WARN)
    Text(
        "默认按到期顺序自动分配到逾期与近期账单/期次；超出近期范围的部分记为待分配（可在信用产品页「应用到近期 / 提前还到未来」处理），超出全部欠款的部分成为溢缴。撤销与改分配可在信用产品页「还款记录」处理；交易详情可「撤销并重记」（撤销与重记一起生效，失败则都不生效）。",
        color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 6.dp)
    )
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        M5Banner(error!!, kind = M5BannerKind.ERROR)
    }
    Spacer(Modifier.height(12.dp))
    M5Button(
        text = "确认还款", onClick = {
            if (busy) return@M5Button
            when {
                cashAccount == null -> error = "请先添加并选择扣款现金账户"
                cents <= 0L -> error = "请输入大于 0 的还款金额"
                cashAccount.balanceCents < cents -> error = "账户余额不足（可用 ${M5Format.yuan(cashAccount.balanceCents)}）；请更换扣款账户或减少还款金额。"
                else -> {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching {
                            repo.recordCreditRepayment(product.accountId, cashAccount.id, cents, autoAllocate = true)
                        }.onSuccess {
                            close()
                            ui.toast("还款已记录")
                        }.onFailure { error = it.message ?: "还款失败，请重试" }
                        busy = false
                    }
                }
            }
        },
        enabled = !busy, loading = busy, modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    M5Button("取消", { close() }, kind = M5ButtonKind.SECONDARY, enabled = !busy)
}

// ================================================================== add credit product sheet

@Composable
internal fun CreditAddProductSheet(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val dashboard by repo.dashboard.collectAsState()
    var debtText by remember { mutableStateOf("0") }
    var prepaidText by remember { mutableStateOf("0") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val debt = M5Format.parseYuan(debtText.ifBlank { "0" })
    val prepaid = M5Format.parseYuan(prepaidText.ifBlank { "0" })
    val issue = when {
        name.isBlank() -> "请填写产品名称"
        dashboard.accounts.any { it.name.trim() == name.trim() } -> "已有同名账户"
        debt == null || prepaid == null || debt < 0L || prepaid < 0L -> "请输入正确金额，最多两位小数"
        debt > 0 && prepaid > 0 -> "欠款与溢缴只能填写一项"
        else -> error
    }
    M13Form("添加信用产品", {
        if (!busy && debt != null && prepaid != null && issue == null) {
            busy = true
            scope.launch {
                runCatching { repo.addCreditProduct(name.trim(), debtCents = debt, prepaidCents = prepaid) }
                    .onSuccess { close(); ui.toast("信用产品已添加") }
                    .onFailure { error = it.message ?: "添加失败，请重试" }
                busy = false
            }
        }
    }, enabled = issue == null, busy = busy, error = issue) {
        M13Fields {
            M5Input(name, { name = it; error = null }, "产品名称", "例如 花呗", Modifier.fillMaxWidth(), enabled = !busy)
            M5Divider()
            M5Input(debtText, { debtText = it; error = null }, "当前欠款", "0.00", Modifier.fillMaxWidth(),
                KeyboardType.Decimal, leading = "¥", enabled = !busy)
            M5Divider()
            M5Input(prepaidText, { prepaidText = it; error = null }, "溢缴金额", "0.00", Modifier.fillMaxWidth(),
                KeyboardType.Decimal, leading = "¥", enabled = !busy)
            M13Hint("期初欠款不计作今天的消费。")
        }
    }
}

internal fun creditPlainYuan(cents: Long): String {
    val abs = kotlin.math.abs(cents)
    return "${abs / 100}.${(abs % 100).toString().padStart(2, '0')}"
}

// ================================================================== shared credit management helpers

/** 行内文本操作（改分配 / 撤销 / 移出 / 拆出 等）；危险操作使用 danger 色，不使用假按钮。 */
@Composable
internal fun M5TextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    enabled: Boolean = true
) {
    val c = LocalM5Colors.current
    val actionShape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier.heightIn(min = 36.dp).clip(actionShape)
            .m5Pressable(enabled = enabled, role = Role.Button, shape = actionShape, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = when {
                !enabled -> c.muted.copy(alpha = 0.6f)
                danger -> c.danger
                else -> c.accent
            },
            fontSize = 12.sp, fontWeight = FontWeight.Bold
        )
    }
}

/**
 * 应用待分配款（近期 / 未来）的真实结果文案：调用仓库后按重算后的待分配款变化生成提示；
 * 没有可分配目标时如实说明“保持不变”，不伪造成功。
 */
internal suspend fun applyUnallocatedAndMessage(repo: MonertiaRepository, productId: Long, toFuture: Boolean,
    reviewed: InstallmentReviewBasis? = null): String {
    fun unallocated(): Long =
        repo.dashboard.value.credit?.products?.firstOrNull { it.accountId == productId }?.unallocatedCents ?: 0L
    val before = unallocated()
    if (before <= 0L) return "当前没有待分配款"
    if (toFuture) repo.applyUnallocatedToFutureNow(productId,reviewed = reviewed)
    else repo.applyUnallocatedNow(productId,reviewed = reviewed)
    val after = unallocated()
    val moved = (before - after).coerceAtLeast(0L)
    return when {
        moved <= 0L && toFuture -> "当前没有可提前分配的未来账单/期次；待分配款 ${M5Format.yuan(before)} 保持不变"
        moved <= 0L -> "当前没有可应用的近期账单/期次；待分配款 ${M5Format.yuan(before)} 保持不变"
        moved >= before && toFuture -> "已提前分配到未来账单/期次 ${M5Format.yuan(moved)}"
        moved >= before -> "已应用待分配款 ${M5Format.yuan(moved)} 到未清账单/期次"
        toFuture -> "已提前分配 ${M5Format.yuan(moved)}；仍有 ${M5Format.yuan(after)} 待分配（没有更多未清义务）"
        else -> "已应用 ${M5Format.yuan(moved)} 到近期账单/期次；仍有 ${M5Format.yuan(after)} 待分配（近期已无未清义务，可「提前还到未来」）"
    }
}

/** Only a successful transaction closes the confirmation. The caller binds the reviewed credit state. */
@Composable
internal fun M5ConfirmActionSheet(
    message: String,
    confirmLabel: String,
    defaultReason: String,
    reasonLabel: String = "原因（可选）",
    confirmNote: String? = null,
    onConfirm: suspend (reason: String) -> String,
    ui: M5Ui,
    scope: CoroutineScope,
    close: () -> Unit,
    destructive: Boolean = true
) {
    var reason by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(busy) {}
    fun save() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val result = onConfirm(reason.trim().ifBlank { defaultReason })
                close()
                ui.toast(result)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (e: Exception) { error = e.message ?: "操作失败，请重试" }
            finally { busy = false }
        }
    }
    M13Form(confirmLabel,::save,busy = busy,error = error,destructive = destructive) {
        M13Fields {
            Text(message,color = LocalM5Colors.current.ink,fontSize = 15.sp,lineHeight = 23.sp)
            if (defaultReason.isNotBlank()) M5Input(reason,{ reason = it; error = null },reasonLabel,
                placeholder = defaultReason,enabled = !busy)
            if (!confirmNote.isNullOrBlank()) M13Hint(confirmNote)
            M13Fact("取消") { if (!busy) close() }
        }
    }
}
