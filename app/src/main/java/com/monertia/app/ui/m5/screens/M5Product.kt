@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import com.monertia.app.ui.m5.*
import com.monertia.app.data.*
import com.monertia.app.data.db.RepaymentHeader
import androidx.compose.runtime.saveable.rememberSaveable
import com.monertia.app.data.backup.*

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import com.monertia.app.ui.m5.m5Toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.monertia.app.ui.m5.M5SettingRow
import com.monertia.app.ui.m5.M5Tag
import com.monertia.app.ui.m5.M5Toggle
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/**
 * M5 V3.2 信用产品详情 (child). Real product/bill/unbilled/installment state from the credit engine;
 * every action goes through the real repository (repayment, create bill from unbilled, add installment)
 * and the M4 credit-management operations restored in 0.6.1:
 * 待分配款应用/提前还到未来、账单作废与明细调整、退款调整改分配、分期计划详情（追加手续费/作废）、
 * 还款记录（改分配、撤销、撤销并重记与按产品回查）。
 */
@Composable
fun M5ProductScreen(
    productId: Long,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    selectedBillId: Long? = null,
    selectedPeriodId: Long? = null
) {
    val c = LocalM5Colors.current
    val credit = state.credit
    val product = credit?.products?.firstOrNull { it.accountId == productId }

    fun openRepaymentHistory() {
        ui.go(M5Route.Payments(productId))
    }
    fun openPlanDetail(planId: Long) {
        ui.go(M5Route.InstallmentDetail(productId, planId))
    }

    Column(Modifier.fillMaxSize().background(c.bg)) {
        M5FixedTopBar("信用产品详情",ui.back)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp,vertical=6.dp)) {
                if (product == null) {
                    M5EmptyState(
                        icon = "credit",
                        title = "信用产品不存在",
                        sub = "该产品可能已被移除或归档。请返回信用管理查看现有产品。"
                    )
                    M5Button("返回信用管理", { ui.back() }, kind = M5ButtonKind.PRIMARY)
                    Spacer(Modifier.height(8.dp))
                    M5Button("前往信用管理", { ui.go(M5Route.Credit) }, kind = M5ButtonKind.SECONDARY)
                    Spacer(Modifier.height(16.dp))
                    return@Column
                }

                val productErrors = credit.errors.filter { it.startsWith(product.name) }.take(4)
                val plansOutstanding = product.plans.filter { !it.voided }.sumExactOf { it.outstandingCents }
                val outstandingBills = product.bills.filter { it.outstandingCents > 0L && it.bill.status != CreditBillStatus.VOIDED }
                val inWindowBills = outstandingBills.filter { it.inWindow || it.overdue }
                val inWindowSum = inWindowBills.sumExactOf { it.outstandingCents }
                val earliestDue = outstandingBills.minByOrNull { it.bill.dueDate }?.bill?.dueDate
                val activeRepaymentTxIds = product.activeAllocations.map { it.txId }.distinct()
                val sortedPlans = product.plans.sortedWith(
                    compareBy<CreditPlanState>(
                        { if (it.voided) 2 else if (it.outstandingCents > 0L) 0 else 1 },
                        { -it.plan.startEpochDay },
                        { -it.plan.id }
                    )
                )

                Column(Modifier.fillMaxWidth().m13Hero().padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(product.name + " · 总待还",color=c.heroInk,fontSize=15.sp,fontWeight=FontWeight.Bold)
                    M13Amount(M5Format.yuan(product.debtCents),Modifier.fillMaxWidth(),37f,c.heroInk)
                    Text("溢缴 "+M5Format.yuan(product.prepaidCents)+"   ·   近期应还 "+M5Format.yuan(product.qEffCents),
                        color=c.heroInk,fontSize=13.sp,fontWeight=FontWeight.SemiBold)
                    if (product.overdueCents>0L) Text("逾期 "+M5Format.yuan(product.overdueCents),
                        color=c.overInk,fontSize=13.sp,fontWeight=FontWeight.Bold)
                    if (!product.dataComplete) Text("资料待核对",color=c.heroInk,fontSize=13.sp)
                    val portions=listOf(product.obligationBillsCents to c.heroInk,
                        product.obligationPeriodsCents to if (c.dark) Color(0xFF82E3C7) else Color(0xFF188172),
                        product.unbilledCents to if (c.dark) Color(0xFFD9BEFF) else Color(0xFF9366B4))
                        .filter { it.first>0L }
                    val total=portions.sumOf { it.first.toDouble() }
                    if (total>0.0) Row(Modifier.fillMaxWidth().padding(top=8.dp).height(7.dp)
                        .clip(RoundedCornerShape(8.dp)),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
                        portions.forEach { (amount,tint) -> Box(Modifier.weight((amount/total).toFloat()).height(7.dp).background(tint)) }
                    }
                }
                if (selectedBillId != null || selectedPeriodId != null) {
                    val bill = product.bills.firstOrNull { it.bill.id == selectedBillId }
                    val plan = product.plans.firstOrNull { row -> row.periods.any { it.period.id == selectedPeriodId } }
                    val part = plan?.periods?.firstOrNull { it.period.id == selectedPeriodId }
                    M13Group(Modifier.padding(top = 12.dp)) {
                        when {
                            bill != null && bill.bill.status != CreditBillStatus.VOIDED && bill.outstandingCents > 0 ->
                                M13Fact("日历 · 账单 #${bill.bill.id}", M5Format.yuan(bill.outstandingCents),
                                    "${LocalDate.ofEpochDay(bill.bill.dueDate)} 到期 · 记录还款", first = true) {
                                    ui.sheet.showForm("记录还款") { close ->
                                        M6RealRepaySheetContent(productId, repo, scope, ui, close, initialBillId = bill.bill.id)
                                    }
                                }
                            plan != null && !plan.voided && part != null && !part.includedInBill &&
                                !part.needsReview && part.outstandingCents > 0 ->
                                M13Fact("日历 · ${part.planTitle} 第 ${product.planNumber(part)} 期", M5Format.yuan(part.outstandingCents),
                                    "${LocalDate.ofEpochDay(part.period.dueDate)} 到期 · 查看本期", first = true) {
                                    ui.go(M5Route.InstallmentDetail(productId, plan.plan.id, selectedPeriodId))
                                }
                            else -> M13Hint("日历所选款项已结清或有变化", Modifier.padding(vertical = 14.dp))
                        }
                    }
                }
                if (productErrors.isNotEmpty() || product.deltaCents != 0L) {
                    M13Group(Modifier.padding(top = 12.dp)) {
                        M13Fact("信用资料待核对",M5Format.signedMoney(product.deltaCents),
                            "欠款 + 待分配 − 已出账 − 独立分期 − 未出账",first = true,color = c.warning) {
                            ui.go(M5Route.FixErrors(productId))
                        }
                        productErrors.forEach { M13Hint(it,Modifier.padding(vertical = 6.dp)) }
                        M13Fact("去信用管理",sub = "核对欠款与预留方式") { ui.go(M5Route.Credit) }
                    }
                }
                val earliest=outstandingBills.minByOrNull { it.bill.dueDate }
                M13Group(Modifier.padding(top=14.dp)) {
                    val title=when {
                        earliest==null -> "账单记录"
                        outstandingBills.size==1 -> "账单 #${earliest.bill.id}"
                        else -> "待还账单 · ${outstandingBills.size} 笔"
                    }
                    val note=when {
                        earliest==null -> "暂无待还账单"
                        outstandingBills.size==1 -> java.time.LocalDate.ofEpochDay(earliest.bill.dueDate).toString() +
                            (if (earliest.overdue) " · 逾期" else if (earliest.inWindow) " · 最近到期" else " · 未到期") +
                            if (earliest.paidCents>0L) "\n已还 "+M5Format.yuan(earliest.paidCents) else ""
                        else -> "最近到期 "+M5Format.shortDate(earliest.bill.dueDate)+" · 近期 "+M5Format.yuan(inWindowSum)
                    }
                    M13Row("calendar",title,note,M5Format.yuan(product.obligationBillsCents),
                        M13Tone.Violet,first=true,tailColor=c.ink,minHeight=if (earliest != null && earliest.paidCents>0) 83.dp else 65.dp) {
                        ui.go(M5Route.Bills(productId,selectedBillId ?: outstandingBills.singleOrNull()?.bill?.id))
                    }
                }
                Spacer(Modifier.height(8.dp))
                M13Section("其他款项")
                M13Group {
                    M13Row("layers","分期与逐月排期","未并入账单",M5Format.yuan(product.obligationPeriodsCents),
                        M13Tone.Blue,first=true,tailColor=c.ink,minHeight=65.dp) { ui.go(M5Route.CreditInstallments(productId)) }
                    M13Row("shopping","未出账",if (product.unbilledCents>0L) "${product.unbilled.count { it.remainingCents>0L }} 笔待出账" else "",
                        M5Format.yuan(product.unbilledCents),M13Tone.Blue,tailColor=c.ink,minHeight=65.dp) {
                        ui.go(M5Route.Unbilled(productId))
                    }
                }
                M13Group(Modifier.padding(top=13.dp)) {
                    M13Row("file","生成账单",tone=M13Tone.Blue,first=true,minHeight=58.dp) {
                        ui.sheet.showForm("生成账单") { close -> ProductIssueBillSheet(productId,repo,scope,ui,close) }
                    }
                    M13Row("clock","还款记录与改分配",
                        if (activeRepaymentTxIds.isEmpty()) "" else "${activeRepaymentTxIds.size} 笔还款",
                        tone=M13Tone.Blue,minHeight=58.dp,onClick=::openRepaymentHistory)
                }
                M13Group(Modifier.padding(top=13.dp)) {
                    M13Row("settings","产品管理","月付设置、名称与纠错",tone=M13Tone.Blue,first=true,minHeight=65.dp) {
                        ui.go(M5Route.ProductMore(productId))
                    }
                }
                ProductCreditActions(product,state.calendar?.today?.toEpochDay() ?: M5Format.epochDay(),repo,scope,ui)

                M13Section("分期计划") {
                    M5Link("新增分期",{
                        ui.sheet.showScene("新增分期") { close -> M5InstallmentAddSheetContent(productId,repo,scope,ui,close) }
                    })
                }
                if (sortedPlans.isNotEmpty()) M13Group {
                    sortedPlans.forEach { plan -> ProductPlanRow(plan=plan,onClick={ openPlanDetail(plan.plan.id) }) }
                }
                if (product.activeAllocations.isNotEmpty()) {
                    val allocated=product.activeAllocations.groupBy { it.kind }.mapValues { e -> e.value.sumExactOf { it.amountCents } }
                    M13Label("还款分配")
                    M13Group {
                        M13Fact("账单与期次",M5Format.yuan((allocated[RepaymentAllocationKind.BILL] ?: 0L) +
                            (allocated[RepaymentAllocationKind.PERIOD] ?: 0L)),first=true)
                        allocated[RepaymentAllocationKind.UNALLOCATED]?.let { M13Fact("待分配",M5Format.yuan(it)) }
                        allocated[RepaymentAllocationKind.EXTRA]?.let { M13Fact("溢缴",M5Format.yuan(it)) }
                    }
                }
            }
        }
        M13Footer {
            if (product!=null) M13FooterAction("记录还款") {
                ui.sheet.showForm("记录还款") { close -> M6RealRepaySheetContent(productId,repo,scope,ui,close) }
            }
        }
    }
}

@Composable
private fun ProductPlanRow(plan: CreditPlanState, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(rowShape).m5Pressable(shape = rowShape, onClick = onClick).padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    plan.plan.title, color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                )
                when {
                    plan.voided -> M5Tag("已作废", color = c.muted, background = c.softSurface)
                    plan.periods.any { it.overdue && it.outstandingCents > 0L } -> M5Tag("有逾期", color = c.danger, background = c.danger.copy(alpha = 0.10f))
                    plan.separateBalance() == 0L && plan.periods.any { it.includedInBill } -> M5Tag("已并入账单", color = c.sub, background = c.softSurface)
                    plan.outstandingCents <= 0L -> M5Tag("已结清", color = c.positive, background = c.positive.copy(alpha = 0.10f))
                    plan.paidCents > 0L -> M5Tag("部分已还", color = c.warning, background = c.warning.copy(alpha = 0.13f))
                    else -> M5Tag("进行中", color = c.accent, background = c.softSurface)
                }
            }
            Text(
                "独立待还 ${M5Format.yuan(plan.separateBalance())} · ${m6PlanProgress(plan).originalPeriods} 期 · 已还 ${M5Format.yuan(plan.paidCents)}" +
                    if (plan.activeFeeLinksCents > 0L) " · 手续费 ${M5Format.yuan(plan.activeFeeLinksCents)}" else "",
                color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp)
            )
        }
        M5Icon("chev", tint = c.muted, size = 15.dp)
    }
}

// ================================================================== product management sheet

@Composable
internal fun ProductMoreSheet(productId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    if (product == null) {
        M5DataChildPage("产品管理", close) {
            M5EmptyState("credit", "信用产品已不存在", sub = "返回信用管理查看现有产品。")
        }
        return
    }
    M5DataChildPage("产品管理", close, footer = { M13Footer { M13FooterAction("关闭", onClick = close) } }) {
    M13Section(product.name)
    M13Group {
        M13Row("calendar","月付设置",product.profile?.repaymentDay?.let { "每月 ${it} 日还款" } ?: "还款日与本期账单",
            tone=M13Tone.Blue,first=true,minHeight=65.dp) { ui.go(M5Route.MonthlyPay(productId)) }
        M13Row("edit","修改名称与类型",product.name,tone=M13Tone.Blue,minHeight=58.dp) {
            ui.sheet.showForm("账户名称与类型") { done -> M6CreditBasicsSheet(productId,repo,scope,ui,done) }
        }
        product.bills.filter { !it.bill.note.startsWith("M6_OPENING_DUE") && it.bill.status != CreditBillStatus.VOIDED }
            .sortedBy { it.bill.dueDate }.forEach { bill ->
            val allowed = product.canCorrect(bill)
            M13Row("file", "修正账单", "#${bill.bill.id} · " + if (allowed) M5Format.shortDate(bill.bill.dueDate)
                else "先核对关联还款与调整", tone = M13Tone.Blue, minHeight = 65.dp) {
                if (allowed) ui.sheet.showForm("修正账单") { done -> M6BillCorrectSheet(bill.bill.id, repo, scope, ui, done) }
                else ui.go(M5Route.Bills(productId))
            }
        }
        M13Row("shield","纠正错账",tone=M13Tone.Blue,minHeight=58.dp) { ui.go(M5Route.FixErrors(productId)) }
        M13Row("clock","旧账核对",tone=M13Tone.Blue,minHeight=58.dp) { ui.go(M5Route.LegacyReview(productId)) }
    }
}

}

internal fun CreditProductState.canCorrect(b: CreditBillState) =
    b.bill.status != CreditBillStatus.VOIDED && b.paidCents == 0L && b.activeRefundAdjustmentsCents == 0L &&
        activeAllocations.none { it.billId == b.bill.id } && refundAdjustments.none { it.billId == b.bill.id }

@Composable
internal fun ProductValue(label: String, amount: String, caption: String, ribbon: Boolean = false) {
    val c = LocalM5Colors.current
    val shape = if (ribbon) Modifier.m13Hero() else Modifier.clip(RoundedCornerShape(22.dp))
        .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(c.soft, c.hero, c.glow)))
    Column(Modifier.fillMaxWidth().then(shape).padding(horizontal = 19.dp, vertical = if (ribbon) 20.dp else 18.dp),
        verticalArrangement = Arrangement.spacedBy(if (ribbon) 8.dp else 7.dp)) {
        Text(label, color = c.heroInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        M13Amount(amount, Modifier.fillMaxWidth(), if (ribbon) 37f else 26f, c.heroInk, fractional = ribbon)
        Text(caption, color = c.heroInk, fontSize = 13.sp, lineHeight = 19.sp, fontWeight = if (ribbon) FontWeight.SemiBold else FontWeight.Normal)
    }
}

// ================================================================== bill detail sheet

@Composable
internal fun ProductBillDetailSheet(
    productId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui,
    close: () -> Unit, initialBillId: Long? = null
) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.singleOrNull { it.accountId == productId }
    if (product == null) {
        M5DataChildPage("账单详情",close) { M5EmptyState("credit","信用产品已不存在") }
        return
    }
    val bills = product.bills.sortedWith(compareBy({ it.bill.status == CreditBillStatus.VOIDED },
        { it.outstandingCents <= 0L }, { it.bill.dueDate }, { it.bill.id }))
    var selected by rememberSaveable(productId,initialBillId) {
        mutableStateOf(initialBillId ?: bills.firstOrNull()?.bill?.id)
    }
    val selectedId = selected ?: bills.firstOrNull()?.bill?.id
    val b = bills.singleOrNull { it.bill.id == selectedId }
    val bill = b?.bill
    val review = InstallmentReviewBasis(product,state.calendar?.today?.toEpochDay() ?: M5Format.epochDay())
    fun issue() = ui.sheet.showForm("生成账单") { done -> ProductIssueBillSheet(productId,repo,scope,ui,done) }
    fun billLabel(item: CreditBillState) = "#${item.bill.id} · ${LocalDate.ofEpochDay(item.bill.dueDate)} · " +
        when {
            item.bill.status == CreditBillStatus.VOIDED -> "已作废"
            item.outstandingCents <= 0 -> "已结清"
            else -> M5Format.yuan(item.outstandingCents)
        }
    M5DataChildPage("账单详情",close,action = {
        if (b != null && bill != null) M5Link("汇总",{
            ui.sheet.show("账单汇总") {
                M13Group {
                    M13Fact("账单 #${bill.id}",M5Format.yuan(b.effectiveDueCents),
                        if (bill.status == CreditBillStatus.VOIDED) "已作废"
                        else if (b.outstandingCents == 0L) "已结清"
                        else if (b.overdue) "已逾期" else if (b.inWindow) "计入近期" else "未计入近期",first = true)
                    M13Fact("已出账待还",M5Format.yuan(product.obligationBillsCents))
                    M13Fact("近期应还",M5Format.yuan(product.qEffCents))
                    if (product.overdueCents > 0L) M13Fact("其中逾期",M5Format.yuan(product.overdueCents),color = c.danger)
                    M13Fact("生成账单",onClick = ::issue)
                }
            }
        },Modifier.widthIn(min = 48.dp),icon = null)
    },footer = {
        M13Footer {
            if (b != null && bill != null && bill.status != CreditBillStatus.VOIDED && b.outstandingCents > 0)
                M13FooterAction("记录还款") {
                    ui.sheet.showForm("记录还款") { done ->
                        M6RealRepaySheetContent(productId,repo,scope,ui,done,initialBillId = bill.id)
                    }
                }
            else M13FooterAction("生成账单",onClick = ::issue)
        }
    }) {
        Spacer(Modifier.height(7.dp))
        if (bills.size > 1 || (bills.isNotEmpty() && b == null)) {
            M13Group {
                M13PickerRow("calendar","选择账单",b?.let(::billLabel) ?: "请选择",
                    bills.map { it.bill.id.toString() to billLabel(it) },selectedId?.toString()) {
                    selected = it.toLong()
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (b == null || bill == null) {
            M5EmptyState("credit",if (bills.isEmpty()) "暂无已出账账单" else "所选账单已不存在")
            return@M5DataChildPage
        }
        val id = bill.id
        val voided = bill.status == CreditBillStatus.VOIDED
        val locked = !voided && !product.canCorrect(b)
        val manage = bill.status == CreditBillStatus.OPEN && !locked
        val related = product.activeAllocations.filter { it.billId == id }.groupBy { it.txId }.toSortedMap(reverseOrder())
        val refunds = product.refundAdjustments.filter { it.billId == id }
        val periods = product.periods.filter { it.period.includedInBillId == id }
        val used = b.paidCents + b.activeRefundAdjustmentsCents
        ProductValue("${product.name} · 账单 #$id",M5Format.yuan(b.outstandingCents),
            "${LocalDate.ofEpochDay(bill.dueDate)} 到期 · 原额 ${M5Format.yuan(bill.billAmountCents)} · 已抵 ${M5Format.yuan(used)}",
            ribbon = true)
        Spacer(Modifier.height(12.dp))
        M13Panel {
            related.entries.forEachIndexed { i,(tx,rows) ->
                M13Fact("#$tx ${product.name}还款",M5Format.yuan(rows.sumExactOf { it.amountCents }),
                    "还款 · ${M5Format.dateTimeShort(rows.maxOf { it.allocatedAt })}",first = i == 0) {
                    ui.go(M5Route.TxDetail(tx))
                }
            }
            refunds.forEachIndexed { i,adj ->
                val tx = adj.refundTxId
                M13Fact(tx?.let { "#$it 退款调整" } ?: "退款调整",M5Format.yuan(adj.amountCents),
                    M5Format.dateTimeShort(adj.createdAt),first = i == 0 && related.isEmpty(),
                    onClick = tx?.let { { ui.go(M5Route.TxDetail(it)) } })
            }
            M13Fact("还款记录",first = related.isEmpty() && refunds.isEmpty()) { ui.go(M5Route.Payments(productId)) }
        }
        M13Panel {
            if (locked) Text("已有还款或退款调整，请先核对相关记录",
                Modifier.fillMaxWidth().padding(vertical = 8.dp).clip(M13Style.field).background(c.softSurface).padding(12.dp),
                color = c.danger,fontSize = 13.sp,lineHeight = 19.sp)
            var first = true
            periods.forEach { part ->
                val label = "${part.planTitle} 第 ${product.planNumber(part)} 期"
                val amount = M5Format.yuan(part.effectiveDueCents)
                M13Fact(label,amount,"分期 · ${LocalDate.ofEpochDay(part.period.dueDate)}",first = first) {
                    ui.go(M5Route.InstallmentDetail(productId,part.period.planId,part.period.id))
                }
                first = false
                if (manage) M13Fact("拆出期次","−$amount",color = c.danger) {
                    ui.sheet.showForm("从账单拆出期次") { done ->
                        M5ConfirmActionSheet("账单 #$id 减少 $amount。$label 恢复为独立应还，按原到期日计算。",
                            "确认拆出期次","用户调整账单","调整原因（可选）",onConfirm = { reason ->
                                repo.removePeriodFromBill(part.period.id,reason,reviewed = review)
                                "已拆出期次"
                            },ui = ui,scope = scope,close = done)
                    }
                }
            }
            b.linkedItems.forEach { item ->
                val tx = item.txId?.let { b.linkedTransactions[it] }
                val label = tx?.let { "#${it.id} " + (it.merchant?.takeIf(String::isNotBlank) ?: it.category ?: "信用消费") }
                    ?: "关联消费明细 #${item.id}"
                val amount = M5Format.yuan(item.amountCents)
                M13Fact(label,amount,tx?.let { "信用消费 · ${M5Format.dateTimeShort(it.occurredAt)}" }.orEmpty(),
                    first = first,onClick = tx?.let { { ui.go(M5Route.TxDetail(it.id)) } })
                first = false
                if (manage) M13Fact("移出明细","−$amount",color = c.danger) {
                    ui.sheet.showForm("移出账单明细") { done ->
                        M5ConfirmActionSheet("账单 #$id 减少 $amount。$label 退回未出账，原消费保留。",
                            "确认移出明细","用户调整账单","调整原因（可选）",onConfirm = { reason ->
                                repo.unlinkBillItem(item.id,reason,reviewed = review)
                                "已移出明细"
                            },ui = ui,scope = scope,close = done)
                    }
                }
            }
            if (!voided) M13Fact("修正账单",first = first) {
                ui.sheet.showForm("修正账单") { done -> M6BillCorrectSheet(id,repo,scope,ui,done) }
            } else M13Fact("已作废",sub = bill.voidReason.orEmpty(),first = first)
            if (manage) M13Fact("作废账单","解除关联",color = c.danger) {
                ui.sheet.showForm("作废账单") { done ->
                    M5ConfirmActionSheet("作废账单 #$id，解除 ${b.linkedItems.size} 笔消费和 ${periods.size} 个期次。消费退回未出账，期次恢复独立应还。",
                        "确认作废账单","用户作废","作废原因（可选）","原始交易保留。作废后如需恢复，请重新出账。",
                        onConfirm = { reason ->
                            repo.voidBill(id,reason,reviewed = review)
                            "账单 #$id 已作废"
                        },ui = ui,scope = scope,close = done)
                }
            }
        }
        if (bill.note.isNotBlank() && !bill.note.startsWith("M6_")) M13Group {
            M13Fact("备注",sub = bill.note,first = true)
        }
    }
}

// ================================================================== unbilled sheet

@Composable
internal fun ProductUnbilledSheet(productId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    if (product == null) {
        M5DataChildPage("未出账", close) {
            M5EmptyState("credit", "信用产品已不存在", sub = "返回信用管理查看现有产品。")
        }
        return
    }
    val items = product.unbilled.filter { it.contributionCents > 0L || it.remainingCents > 0L }.sortedByDescending { it.tx.occurredAt }
    val periods = product.periods.filter { !it.includedInBill && it.outstandingCents > 0 &&
        it.period.status != InstallmentPeriodStatus.VOIDED }.sortedBy { it.period.dueDate }
    val eligible = items.any { it.remainingCents > 0 && it.tx.id !in state.feeTxIds } || periods.any { !it.overdue && it.paidCents == 0L }
    M5DataChildPage("未出账", close, footer = {
        M13Footer {
            M13FooterAction("生成账单", enabled = eligible) {
                ui.sheet.showForm("生成账单") { done -> ProductIssueBillSheet(productId, repo, scope, ui, done) }
            }
        }
    }) {
        Spacer(Modifier.height(6.dp))
        ProductValue(product.name + " · 未出账", M5Format.yuan(product.unbilledCents),
            "${items.count { it.remainingCents > 0L }} 笔待出账 · 近期应还 ${M5Format.yuan(product.qEffCents)} · 溢缴 ${M5Format.yuan(product.prepaidCents)}")
        Spacer(Modifier.height(12.dp))
        if (items.isEmpty()) M5EmptyState("note", "没有未出账消费", sub = "分期消费按各期到期日计算。")
        for (u in items) {
            val label = u.tx.merchant?.takeIf { it.isNotBlank() } ?: u.tx.category?.takeIf { it.isNotBlank() } ?: "信用消费"
            M13Panel {
                M13Fact("#${u.tx.id} $label", M5Format.yuan(u.remainingCents),
                    "信用消费 · ${M5Format.dateTimeShort(u.tx.occurredAt)}", first = true) { ui.go(M5Route.TxDetail(u.tx.id)) }
                if (u.refundedCents > 0L) M13Fact("已退", M5Format.yuan(u.refundedCents),
                    "原额 ${M5Format.yuan(u.contributionCents)}")
                if (u.remainingCents > 0L && u.tx.id !in state.feeTxIds) M13Fact("转为分期") {
                    ui.sheet.showForm("转为分期") { done -> ConvertUnbilled(u, label, repo, scope, ui, done) }
                }
            }
        }
        if (periods.isNotEmpty()) {
            M13Section("独立期次")
            M13Panel {
                periods.forEachIndexed { i, p ->
                    M13Fact("${p.planTitle} · 第 ${product.planNumber(p)} 期 · ${M5Format.shortDate(p.period.dueDate)}",
                        M5Format.yuan(p.outstandingCents), if (p.needsReview) "待核对" else "", first = i == 0) {
                        ui.go(M5Route.InstallmentDetail(productId, p.period.planId, p.period.id))
                    }
                }
            }
        }
        M13Group { M13Fact("应还预留范围", "${state.coverageDays} 天", first = true) { ui.go(M5Route.Reserve) } }
    }
}

@Composable
private fun ConvertUnbilled(
    item: CreditUnbilledState, name: String, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit
) {
    var title by remember { mutableStateOf(name) }
    var count by remember { mutableStateOf("") }
    var fee by remember { mutableStateOf("") }
    var first by remember { mutableStateOf(LocalDate.now().plusMonths(1).toEpochDay()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val n = count.toIntOrNull()
    val cost = Money.parseYuan(fee.ifBlank { "0" })
    val invalid = when {
        title.isBlank() -> "请填写分期名称"
        n == null || n !in 1..120 -> "请输入 1 至 120 期"
        cost == null || cost > SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS - item.tx.amountCents -> "请核对手续费"
        else -> null
    }
    M13Form("转为分期", {
        if (!busy && invalid == null && n != null && cost != null) {
            busy = true
            scope.launch {
                runCatching {
                    repo.convertUnbilledToInstallment(item.tx.id, n, cost, first, title.trim())
                }.onSuccess {
                    close()
                    ui.toast("已转为 $n 期")
                }.onFailure { error = it.message ?: "未能转为分期" }
                busy = false
            }
        }
    }, enabled = invalid == null, busy = busy, error = error ?: invalid?.takeIf { count.isNotEmpty() }) {
        ProductValue("原消费 #${item.tx.id}", M5Format.yuan(item.tx.amountCents),
            "已退 ${M5Format.yuan(item.refundedCents)} · 待出账 ${M5Format.yuan(item.remainingCents)}")
        M13Fields {
            M5Input(title, { title = it; error = null }, "分期名称", modifier = Modifier.fillMaxWidth())
            M5Input(count, { count = it; error = null }, "期数", "1 至 120", Modifier.fillMaxWidth(), KeyboardType.Number)
            M5Input(fee, { fee = it; error = null }, "手续费合计", "0.00", Modifier.fillMaxWidth(), KeyboardType.Decimal, leading = "¥")
            M6DateField(first, { first = it; error = null }, label = "首次到期")
            M13Hint("原消费保留。手续费单独入账，已退金额按期次抵减。")
        }
    }
}

// ================================================================== create bill from unbilled sheet

@Composable
private fun ProductIssueBillSheet(productId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val today = remember { M5Format.epochDay() }
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    if (product == null) {
        Text("这个信用产品已不存在。", color = c.muted, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        M5Button("关闭", { close() }, kind = M5ButtonKind.SECONDARY)
        return
    }
    val items = product.unbilled.filter { it.remainingCents > 0L && it.tx.id !in state.feeTxIds }.sortedByDescending { it.tx.occurredAt }
    // M4 出账语义：账单可同时并入未出账消费与未还独立期次（已并入账单/已逾期/无剩余应还/已作废计划的期次不列出）。
    val periods = product.periods
        .filter {
            !it.includedInBill && !it.overdue && it.outstandingCents > 0L &&
                it.paidCents == 0L && it.period.paidCents == 0L &&
                it.period.status.name != "VOIDED" &&
                product.plans.firstOrNull { pl -> pl.plan.id == it.period.planId }?.voided != true
        }
        .sortedBy { it.period.dueDate }
    if (items.isEmpty() && periods.isEmpty()) {
        M5EmptyState("note", "没有可出账的未出账消费或独立期次", sub = "信用消费入账后才可生成账单；新增分期消费会直接建立分期计划，不进入未出账。")
        Spacer(Modifier.height(8.dp))
        M5Button("关闭", { close() }, kind = M5ButtonKind.SECONDARY)
        return
    }
    var selected by remember { mutableStateOf(emptySet<Long>()) }
    var selectedPeriods by remember { mutableStateOf(emptySet<Long>()) }
    val defaultDue = (state.cycle?.endEpochDay ?: (today + 14)).coerceAtLeast(today)
    var dueDay by remember { mutableStateOf(defaultDue) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val validSelected = items.filter { it.tx.id in selected }
    val validPeriods = periods.filter { it.period.id in selectedPeriods }
    val selectedTotal = validSelected.sumExactOf { it.remainingCents } + validPeriods.sumExactOf { it.effectiveDueCents }
    val count = validSelected.size + validPeriods.size
    val stale = count != selected.size + selectedPeriods.size
    val issue = when {
        stale -> "所选明细已变化，请重新选择"
        count == 0 -> "请勾选出账明细并核对到期日"
        dueDay <= 0L -> "请选择到期日"
        else -> error
    }
    M13Form("生成账单", {
        if (!busy && !stale && count > 0 && dueDay > 0L) {
            val ids = validSelected.map { it.tx.id }
            val pids = validPeriods.map { it.period.id }
            busy = true
            error = null
            val due = dueDay
            scope.launch {
                runCatching {
                    repo.createBill(productId, due, linkTxIds = ids, linkPeriodIds = pids, reviewed = product)
                }.onSuccess {
                    close()
                    ui.toast("账单已生成" + if (pids.isNotEmpty()) " · 含 ${pids.size} 个独立期次" else "")
                }.onFailure { error = it.message ?: "生成账单失败，请重试" }
                busy = false
            }
        }
    }, enabled = count > 0 && !stale && dueDay > 0L, busy = busy, error = issue) {
        ProductValue("已选 $count 项", M5Format.yuan(selectedTotal), "已扣除退款，已并账或已还期次不再列出。")
        M13Fields {
            M6DateField(dueDay, { dueDay = it; error = null }, label = "到期日")
            @Composable fun option(label: String, checked: Boolean, toggle: (Boolean) -> Unit) {
                val optionShape = RoundedCornerShape(10.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(optionShape)
                    .m5Toggleable(checked, enabled = !busy, role = Role.Checkbox, shape = optionShape, onValueChange = toggle),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = c.brand,
                        uncheckedColor = c.muted, checkmarkColor = c.onBrand))
                    Text(label, color = c.ink, fontSize = 14.sp, lineHeight = 21.sp)
                }
            }
            Column {
                for (u in items) {
                    val title = u.tx.merchant?.ifBlank { null } ?: u.tx.category ?: "信用消费"
                    option("$title · ${M5Format.dateTimeShort(u.tx.occurredAt)} · ${M5Format.yuan(u.remainingCents)}",
                        u.tx.id in selected) {
                        selected = if (it) selected + u.tx.id else selected - u.tx.id
                        error = null
                    }
                }
                for (per in periods) {
                    option("${per.planTitle} · 第 ${product.planNumber(per)} 期 · ${M5Format.yuan(per.effectiveDueCents)}",
                        per.period.id in selectedPeriods) {
                        selectedPeriods = if (it) selectedPeriods + per.period.id else selectedPeriods - per.period.id
                        error = null
                    }
                }
                if (stale) M13Fact("清空失效选择") {
                    selected = emptySet()
                    selectedPeriods = emptySet()
                }
            }
        }
        if (product.unallocatedCents > 0L) M13Hint("待分配 ${M5Format.yuan(product.unallocatedCents)} 会抵减近期应还。")
        M13Hint("当前应还预留范围 ${state.coverageDays} 天。入账后按到期日重算。")
    }
}

// ================================================================== repayment records (改分配 / 撤销)

private fun repaymentBreakdown(rows: List<CreditRepaymentAllocation>): String {
    val bill = rows.filter { it.kind == RepaymentAllocationKind.BILL }.sumExactOf { it.amountCents }
    val period = rows.filter { it.kind == RepaymentAllocationKind.PERIOD }.sumExactOf { it.amountCents }
    val unalloc = rows.filter { it.kind == RepaymentAllocationKind.UNALLOCATED }.sumExactOf { it.amountCents }
    val extra = rows.filter { it.kind == RepaymentAllocationKind.EXTRA }.sumExactOf { it.amountCents }
    return buildList {
        if (bill > 0L) add("已还账单 ${M5Format.yuan(bill)}")
        if (period > 0L) add("已还期次 ${M5Format.yuan(period)}")
        if (unalloc > 0L) add("待分配 ${M5Format.yuan(unalloc)}")
        if (extra > 0L) add("溢缴 ${M5Format.yuan(extra)}")
    }.joinToString(" · ").ifBlank { "无活动分配" }
}

@Composable
internal fun ProductRepaymentSheet(productId: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    if (product == null) {
        M5DataChildPage("还款记录", close) {
            M5EmptyState("credit", "信用产品已不存在", sub = "返回信用管理查看现有产品。")
        }
        return
    }
    val allocations = product.activeAllocations.groupBy { it.txId }
    var limit by rememberSaveable(productId) { mutableStateOf(12) }
    var headers by remember(productId) { mutableStateOf<List<RepaymentHeader>?>(null) }
    var failed by remember(productId) { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(productId, allocations.keys, limit, retry) {
        failed = false
        runCatching { repo.activeRepayments(productId, limit) }
            .onSuccess { headers = it }
            .onFailure { if (it !is kotlinx.coroutines.CancellationException) failed = true }
    }
    val cashNames = state.accounts.associate { it.id to it.name }
    fun openAction(id: Long, replace: Boolean) {
        ui.sheet.showForm(if (replace) "撤销并重记" else "仅撤销还款") { done ->
            val current by repo.dashboard.collectAsState()
            var detail by remember(id) { mutableStateOf<TxDetailView?>(null) }
            var error by remember(id) { mutableStateOf(false) }
            LaunchedEffect(id) {
                detail = runCatching { repo.txDetail(id) }.getOrNull()
                error = detail == null
            }
            val entry = detail
            val active = current.credit?.products?.firstOrNull { it.accountId == productId }
                ?.activeAllocations?.any { it.txId == id } == true
            when {
                error || !active || entry?.voided == true -> M5EmptyState("ledger", "原还款已失效", sub = "关闭后查看最新记录。")
                entry == null -> M13Hint("正在读取原还款…", Modifier.padding(18.dp))
                replace -> RepayReplaceSheet(entry, current, repo, scope, ui, done) { retry++ }
                else -> ReverseSheet(entry, repo, scope, ui, done) { retry++ }
            }
        }
    }
    M5DataChildPage("还款记录", close, footer = {
        M13Footer {
            M13FooterAction("记录还款") {
                ui.sheet.showForm("记录还款") { done -> M6RealRepaySheetContent(productId, repo, scope, ui, done) }
            }
        }
    }) {
        M13Hint("信用账户 · ${product.name}", Modifier.padding(vertical = 11.dp))
        when {
            failed -> M13Panel { M13Fact("读取失败，重试", first = true) { retry++ } }
            headers == null -> M13Hint("正在读取还款记录…")
            allocations.isEmpty() -> M5EmptyState("ledger", "没有活动还款记录", sub = "已撤销的还款可在账本中查看。")
            headers.isNullOrEmpty() -> M13Hint("分配与流水不一致，请到数据检查核对。")
        }
        for (header in headers.orEmpty()) {
            val txId = header.id
            val rows = allocations[txId] ?: continue
            fun sum(kind: RepaymentAllocationKind) = rows.filter { it.kind == kind }.sumExactOf { it.amountCents }
            val amount = rows.sumExactOf { it.amountCents }
            val extra = sum(RepaymentAllocationKind.EXTRA)
            val payer = cashNames[header.cashAccountId]
            val stamp = M5Format.dateTimeShort(header.occurredAt)
            M13Panel {
                M13Fact("#$txId ${product.name}还款", M5Format.yuan(amount),
                    listOfNotNull("还款", stamp, payer).joinToString(" · "), first = true, minHeight = 64.dp) {
                    ui.go(M5Route.TxDetail(txId))
                }
                M13Hint(repaymentBreakdown(rows), Modifier.padding(bottom = 8.dp))
                M13Fact("未分配", M5Format.yuan(sum(RepaymentAllocationKind.UNALLOCATED)), minHeight = 38.dp)
                M13Fact("溢缴", M5Format.yuan(extra), minHeight = 38.dp, first = true)
                if (extra == 0L) M13Fact("修改分配") {
                    ui.sheet.showForm("还款改分配") { done ->
                        ProductReallocateSheet(productId, txId, repo, scope, ui, done)
                    }
                } else M13Hint("含溢缴的还款需先撤销再重记。")
                M13Fact("仅撤销还款") { openAction(txId, false) }
                M13Fact("撤销并重记") { openAction(txId, true) }
            }
        }
        if (allocations.size > limit && headers.orEmpty().size == limit) {
            M13Panel { M13Fact("加载更多", "$limit / ${allocations.size}", first = true) { limit += 12 } }
        }
        M13Panel { M13Fact("查看全部还款", product.name, first = true) { ui.openLedgerFilter("repay/$productId") } }
    }
}

// ================================================================== reallocate repayment sheet

private data class ProductAllocTarget(
    val key: String,
    val label: String,
    val kind: RepaymentAllocationKind,
    val billId: Long? = null,
    val periodId: Long? = null
)

@Composable
private fun ProductReallocateSheet(
    productId: Long,
    txId: Long,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    onFinished: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null
) {
    val c = LocalM5Colors.current
    val state by repo.dashboard.collectAsState()
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    val rows = product?.activeAllocations?.filter { it.txId == txId }.orEmpty()
    val amount = rows.sumExactOf { it.amountCents }
    fun back() { if (onCancel != null) onCancel() else close() }
    if (product == null || rows.isEmpty()) {
        Text("这笔还款已不存在或已撤销，无法改分配。", color = c.muted, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        M5Button("返回还款记录", { back() }, kind = M5ButtonKind.SECONDARY)
        return
    }
    if (rows.any { it.kind == RepaymentAllocationKind.EXTRA }) {
        Text("这笔还款含溢缴。调整金额请用撤销并重记。", color = c.sub, fontSize = 12.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(10.dp))
        M5Button("返回还款记录", { back() }, kind = M5ButtonKind.SECONDARY)
        return
    }
    // 目标与 M4 改分配一致：所有未作废账单 + 未并入账单的独立期次（含已结清，便于把分配移走）+ 暂不分配。
    val activePlanIds = product.plans.filter { !it.voided }.map { it.plan.id }.toSet()
    val targets = buildList {
        product.bills.filter { it.bill.status != CreditBillStatus.VOIDED }.sortedBy { it.bill.dueDate }.forEach { b ->
            add(
                ProductAllocTarget(
                    key = "bill:${b.bill.id}",
                    label = "账单 #${b.bill.id} · ${M5Format.shortDate(b.bill.dueDate)} · " +
                        if (b.outstandingCents > 0L) "未还 ${M5Format.yuan(b.outstandingCents)}" else "已结清（有效 ${M5Format.yuan(b.effectiveDueCents)}）",
                    kind = RepaymentAllocationKind.BILL, billId = b.bill.id
                )
            )
        }
        product.periods
            .filter { part -> !part.includedInBill && part.period.planId in activePlanIds &&
                part.period.status != InstallmentPeriodStatus.VOIDED &&
                (!part.needsReview || rows.any { it.periodId == part.period.id }) }
            .sortedBy { it.period.dueDate }
            .forEach { per ->
                add(
                    ProductAllocTarget(
                        key = "period:${per.period.id}",
                        label = "${per.planTitle} · 第 ${product.planNumber(per)} 期 · ${M5Format.shortDate(per.period.dueDate)} · " +
                            if (per.outstandingCents > 0L) "未还 ${M5Format.yuan(per.outstandingCents)}" else "已结清（有效 ${M5Format.yuan(per.effectiveDueCents)}）",
                        kind = RepaymentAllocationKind.PERIOD, periodId = per.period.id
                    )
                )
            }
        add(ProductAllocTarget(key = "unalloc", label = "暂不分配（待分配）", kind = RepaymentAllocationKind.UNALLOCATED))
    }
    val allocValues = remember(txId) {
        mutableStateMapOf<String, String>().apply {
            fun addTo(key: String, cents: Long) {
                val prev = M5Format.parseYuan(this[key] ?: "") ?: 0L
                this[key] = creditPlainYuan(prev + cents)
            }
            rows.forEach { row ->
                when (row.kind) {
                    RepaymentAllocationKind.BILL -> row.billId?.let { addTo("bill:$it", row.amountCents) }
                    RepaymentAllocationKind.PERIOD -> row.periodId?.let { addTo("period:$it", row.amountCents) }
                    else -> addTo("unalloc", row.amountCents)
                }
            }
        }
    }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val values = targets.map { target -> Money.parseYuan(allocValues[target.key].orEmpty().trim().ifEmpty { "0" }) }
    val limits = targets.map { target ->
        val initial = rows.filter { it.kind == target.kind && it.billId == target.billId && it.periodId == target.periodId }
            .sumExactOf { it.amountCents }
        val remaining = when (target.kind) {
            RepaymentAllocationKind.BILL -> product.bills.firstOrNull { it.bill.id == target.billId }?.outstandingCents
            RepaymentAllocationKind.PERIOD -> product.periods.firstOrNull { it.period.id == target.periodId }
                ?.let { if (it.needsReview) 0L else it.outstandingCents }
            else -> null
        }
        remaining?.let { SafeMoneyMath.addExact(it, initial) }
    }
    val invalid = values.any { it == null }
    val overLimit = values.indices.any { (values[it] ?: 0L) > (limits[it] ?: Long.MAX_VALUE) }
    val original = remember(txId) { product }
    val changed = original != product
    val total = values.filterNotNull().fold(java.math.BigInteger.ZERO) { a, v -> a + v.toBigInteger() }
    val delta = amount.toBigInteger() - total
    val difference = if (SafeMoneyMath.isWithinLongRange(delta)) M5Format.signedMoney(delta.toLong()) else "金额超限"
    val issue = when {
        changed -> "还款或目标已变化，请关闭后重新核对"
        invalid -> "请输入正确金额，最多两位小数"
        overLimit -> "请核对超过上限的分配金额"
        delta.signum() != 0 -> "分配差额 $difference"
        else -> error
    }
    M13Form("更改还款分配", {
        if (!busy && !changed && !invalid && !overLimit && delta.signum() == 0) {
            val requests = targets.mapIndexedNotNull { i, t ->
                val value = values[i] ?: 0L
                if (value == 0L) null else RepaymentAllocationRequest(t.billId, t.periodId, t.kind, value)
            }
            busy = true
            error = null
            scope.launch {
                runCatching { repo.reallocateRepayment(txId, requests, reviewed = original) }
                    .onSuccess {
                        busy = false
                        close()
                        ui.toast("已修改还款分配")
                        onFinished?.invoke()
                    }
                    .onFailure { error = it.message ?: "改分配失败，请重试"; busy = false }
            }
        }
    }, enabled = !changed && !invalid && !overLimit && delta.signum() == 0, busy = busy, error = issue) {
        ProductValue("原还款 #$txId", M5Format.yuan(amount), "差额 $difference")
        M13Fields {
            for ((index, target) in targets.withIndex()) {
                if (index > 0) M5Divider()
                val max = limits[index]
                val above = max != null && (values[index] ?: 0L) > max
                M5Input(allocValues[target.key].orEmpty(), { text -> allocValues[target.key] = text; error = null },
                    label = if (max == null) "暂不分配" else target.label.substringBefore(" · 未还").substringBefore(" · 已结清") +
                        " · 上限 ${M5Format.yuan(max)}", placeholder = "0.00", keyboardType = KeyboardType.Decimal,
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, error = if (above) "超过该项可分配金额" else null)
            }
            M13Hint("留空视为 0。仅调整原还款的归属，现金不变。")
            M13Fact("逐月核对") { if (!busy) { close(); ui.go(M5Route.InstallmentMonths(productId)) } }
            M13Fact("取消", onClick = ::back)
        }
    }
}
