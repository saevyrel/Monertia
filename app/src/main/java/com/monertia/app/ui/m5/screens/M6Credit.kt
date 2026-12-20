@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * M6 信用管理（替代原 M5Route.Credit 目标；旧 M5CreditScreen 保留供回退/旧入口）。
 *
 * 结构对照 design/m6/credit.png：
 * - 待还合计 + 本月待还说明；
 * - 截图导入 / 记录还款；
 * - 信用产品列表（花呗 / 京东白条 / 美团月付 / 自定义；副标题 + 金额；按类型进入月付 / 在还分期 / 原产品详情 / 收件箱）；
 * - 核对与调整：纠正重复记录 → FixErrors，补录正在还的分期 → 补录弹层，旧账核对 → LegacyReview，截图导入 → Scan。
 * 保留旧 M5Credit 的信用状态确认/估算入口（旧账合规模板所需），以及「添加信用产品」。
 */
@Composable
fun M6CreditScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui
) {
    val c = LocalM5Colors.current
    val today = remember { M5Format.epochDay() }
    val credit = state.credit
    val products = credit?.products.orEmpty()
    val stateKey = credit?.state ?: CreditState.UNKNOWN
    val unknown = credit == null || stateKey == CreditState.UNKNOWN
    val none = stateKey == CreditState.CONFIRMED_NONE
    val estimated = stateKey == CreditState.ESTIMATED
    val debt = credit?.totals?.debtCents ?: 0L
    val summary = remember(credit, today) { m6CreditSummary(credit, today) }
    val errors = credit?.errors.orEmpty()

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
    fun openBackfill() {
        if (products.isEmpty()) openAddProduct()
        else m6OpenBackfillSheet(products.firstOrNull()?.accountId, repo, scope, ui)
    }

    val needConfirmCard = unknown || stateKey == CreditState.LEGACY ||
        stateKey == CreditState.INCOMPLETE || stateKey == CreditState.ESTIMATED

    // 纠错页默认目标：优先有旧版排期/主消费分期/待核差额的产品；否则第一个产品。
    val issueProducts = products.filter { p ->
        p.deltaCents != 0L || p.plans.any { !it.voided && !it.plan.note.contains("M6_BACKFILL") }
    }
    val fixTarget = issueProducts.firstOrNull() ?: products.firstOrNull()
    val fixSubtitle = when {
        products.isEmpty() -> "添加信用产品后可核对重复消费、分期与旧账"
        issueProducts.isNotEmpty() -> issueProducts.joinToString("、") { it.name } + "：核对重复消费、分期与旧账"
        else -> "检查重复消费、分期与旧账"
    }
    val legacyHint = when {
        (stateKey == CreditState.LEGACY || stateKey == CreditState.INCOMPLETE) && errors.isNotEmpty() -> "旧账有 ${errors.size} 项待核对：先备份再逐项确认"
        products.any { p -> p.plans.any { it.voided || it.plan.legacy } } -> "先备份，再逐项确认现存/历史分期遗留消费"
        else -> "先备份，再逐项确认疑似重复与遗留消费"
    }

    Column(Modifier.fillMaxSize().background(c.bg)) {
        M5FixedTopBar("信用管理",ui.back)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(18.dp,8.dp)) {
            val cutoff=java.time.LocalDate.ofEpochDay(today+(credit?.hDays ?: 0))
            Column(Modifier.fillMaxWidth().m13CreditCover().padding(horizontal = 18.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text(if (credit==null) "近期应还" else "近期应还 · 截至 ${cutoff.toString().takeLast(5)}",
                        Modifier.weight(1f),color=c.heroInk,fontSize=14.sp,fontWeight=FontWeight.Medium)
                    if (stateKey!=CreditState.COMPLETE) M5Tag(when {
                        unknown -> "待确认"
                        estimated -> "估算"
                        none -> "已确认"
                        else -> "待核对"
                    },color=c.heroInk,background=c.surface.copy(alpha=.65f))
                }
                M13Amount(if (unknown) "—" else M5Format.yuan(credit?.totals?.qEffCents ?: 0L),
                    Modifier.fillMaxWidth().padding(top=3.dp,bottom=8.dp),size=35.5f,color=c.heroInk)
                Box(Modifier.fillMaxWidth().height(1.dp).background(c.heroInk.copy(alpha=.2f)))
                Row(Modifier.fillMaxWidth().padding(top=9.dp),verticalAlignment=Alignment.CenterVertically) {
                    listOf("信用负债" to debt,"溢缴余额" to (credit?.totals?.prepaidCents ?: 0L)).forEachIndexed { i,(label,amount) ->
                        Column(Modifier.weight(1f),horizontalAlignment=if (i==0) Alignment.Start else Alignment.End) {
                            Text(label,color=c.heroInk,fontSize=13.sp)
                            M13Amount(if (unknown) "—" else M5Format.yuan(amount),size=18f,color=c.heroInk,fractional=false)
                        }
                    }
                }
                if (summary.overdueCents>0L) Text("含逾期 " + M5Format.yuan(summary.overdueCents),
                    Modifier.padding(top=6.dp),color=c.overInk,fontWeight=FontWeight.Bold,fontSize=14.sp)
            }
            if (summary.unallocatedCents>0) {
                M5Banner("待分配 " + M5Format.yuan(summary.unallocatedCents) + "，进入产品详情可分配到近期或未来账单。",
                    Modifier.padding(top=8.dp),M5BannerKind.WARN)
            }
            val upcoming=products.mapNotNull { p -> m6NextDue(p,emptyList(),today)?.let { p to it } }
                .minByOrNull { it.second.dueEpochDay }
            M13Group(Modifier.padding(top=12.dp)) {
                if (upcoming!=null) {
                    val (p,next)=upcoming
                    val day=java.time.LocalDate.ofEpochDay(next.dueEpochDay)
                    val upShape = RoundedCornerShape(12.dp)
                    Row(Modifier.fillMaxWidth().heightIn(min=60.dp).clip(upShape).m5Pressable(shape = upShape) { ui.go(M5Route.Product(p.accountId)) }
                        .padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                        Text("${day.monthValue} / ${day.dayOfMonth}",Modifier.background(
                            c.glow.copy(alpha=.26f),RoundedCornerShape(12.dp)).padding(9.dp,10.dp),
                            color=c.brand,fontSize=13.sp,fontWeight=FontWeight.Bold)
                        Column(Modifier.weight(1f)) {
                            Text(p.name,color=c.ink,fontSize=15.sp,fontWeight=FontWeight.Bold)
                            Text(next.kind + if (next.overdue) " · 已逾期" else " · 待还",
                                color=if (next.overdue) c.danger else c.sub,fontSize=12.5.sp)
                        }
                        M13Amount(next.amountText,Modifier.widthIn(max=126.dp),16f,c.ink,fractional=false)
                        M5Icon("chev",c.sub,16.dp)
                    }
                    M5Divider()
                }
                M13ActionStrip(listOf(
                    M13Action("credit","记录还款") { ui.sheet.showForm("记录还款") { close -> M6RealRepaySheetContent(null,repo,scope,ui,close) } },
                    M13Action("target","还款试算") { ui.go(M5Route.RepayTrial) },
                    M13Action("layers","分期计划") { ui.go(M5Route.Installments) }
                ), emphasizeFirst = true)
            }
            M13Section("信用产品")
            M13Group {
                if (products.isEmpty()) {
                    Text(if (none) "已确认没有信用负债" else "还没有信用产品",color=c.sub,
                        modifier=Modifier.padding(12.dp,18.dp),fontSize=14.sp)
                }
                products.forEachIndexed { index,p ->
                    val row=m6CreditRow(p,m6PendingCountForProduct(p,state.pending),today)
                    val note=listOfNotNull(if (row.hasPending || p.plans.isNotEmpty() || p.profile?.repaymentDay!=null)
                        row.subtitle else null, "溢缴 " + M5Format.yuan(p.prepaidCents)).joinToString(" · ")
                    M13Row("credit",row.name,note,row.amountText,M13Tone.Violet,first=index==0,tailColor=c.ink,minHeight=62.dp) {
                        if (row.target==M6CreditTarget.INBOX) ui.go(M5Route.Inbox) else ui.go(M5Route.Product(row.productId))
                    }
                }
            }
            var showSummary by remember { mutableStateOf(false) }
            M13Group(Modifier.padding(top=10.dp)) {
                M13Fact(if (showSummary) "收起核对项" else "查看核对项",if (errors.isNotEmpty()) "${errors.size} 项" else "",first=true) {
                    showSummary=!showSummary
                }
                if (showSummary) {
                    M13Fact("本月已知待还",M5Format.yuan(summary.knownDueThisMonthCents))
                    M13Fact("未出账",M5Format.yuan(summary.unbilledCents))
                    M13Fact("逾期金额",M5Format.yuan(summary.overdueCents))
                    errors.forEach { Text(it,Modifier.padding(vertical=6.dp),color=c.warning,fontSize=13.sp) }
                    StatNote(legacyHint)
                    Text(fixSubtitle,Modifier.padding(vertical=9.dp),color=c.sub,fontSize=13.sp)
                }
            }
            if (needConfirmCard) {

                    val title = when (stateKey) {
                        CreditState.UNKNOWN -> "信用情况待确认"
                        CreditState.LEGACY -> "旧信用资料待完善"
                        CreditState.INCOMPLETE -> "信用资料待完善"
                        CreditState.ESTIMATED -> "当前按现有欠款估算"
                        else -> "信用情况待确认"
                    }
                    val desc = when (stateKey) {
                        CreditState.UNKNOWN -> "可直接添加产品，稍后再补账单。"
                        CreditState.ESTIMATED -> "当前按欠款估算。补齐账单后可改按到期金额预留。"
                        else -> "请核对账单和到期日，也可以先按欠款估算。"
                    }
                    val details = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    M13Group(Modifier.padding(top=8.dp)) {
                        M13Fact(if (details.value) "收起核对选项" else title,sub=desc,first=true) {
                            details.value=!details.value
                        }
                    }
                    if (details.value) {
                    M5FlatCard(Modifier.fillMaxWidth(), padding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                M5Icon("warning", tint = c.warning, size = 18.dp)
                                Text(title, color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(desc, color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 6.dp))
                            if (errors.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                errors.take(3).forEach { err -> Text("· $err", color = c.warning, fontSize = 11.sp, lineHeight = 16.sp) }
                                if (errors.size > 3) Text("· 另有 ${errors.size - 3} 项待核对", color = c.warning, fontSize = 11.sp, lineHeight = 16.sp)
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
                                            runAct { repo.confirmNoCredit(); "已确认没有信用负债" }
                                        }, enabled = !actionBusy, loading = actionBusy
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    M5Button("添加信用产品", { openAddProduct() }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy)
                                }
                                CreditState.LEGACY -> {
                                    if (debt > 0L) {
                                        M5Button(
                                            text = "按现有欠款估算", onClick = {
                                                runAct { repo.estimateCreditFromLegacy(); "已按现有欠款估算" }
                                            }, enabled = !actionBusy, loading = actionBusy
                                        )
                                        Spacer(Modifier.height(8.dp))
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        M5Button("补录分期", { openBackfill() }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy, modifier = Modifier.weight(1f))
                                        M5Button("旧账核对", { ui.go(M5Route.LegacyReview()) }, kind = M5ButtonKind.OUTLINE, enabled = !actionBusy, modifier = Modifier.weight(1f))
                                    }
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
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        M5Button("补录分期", { openBackfill() }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy, modifier = Modifier.weight(1f))
                                        M5Button("旧账核对", { ui.go(M5Route.LegacyReview()) }, kind = M5ButtonKind.OUTLINE, enabled = !actionBusy, modifier = Modifier.weight(1f))
                                    }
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
                                                runAct { repo.estimateCreditFromLegacy(); "已按现有欠款估算" }
                                            }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        M5Button("补录分期", { openBackfill() }, kind = M5ButtonKind.SECONDARY, enabled = !actionBusy, modifier = Modifier.weight(1f))
                                        M5Button("旧账核对", { ui.go(M5Route.LegacyReview()) }, kind = M5ButtonKind.OUTLINE, enabled = !actionBusy, modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            M13Section("账单与纠正")
            M13Group {
                M13ActionStrip(listOf(
                    M13Action("edit","补录在还分期",::openBackfill),
                    M13Action("scan","截图核对") { ui.go(M5Route.Scan) }
                ))
                M5Divider()
                M13ActionStrip(listOf(
                    M13Action("clock","旧账核对") { ui.go(M5Route.LegacyReview()) },
                    M13Action("edit","纠正错账") { ui.go(M5Route.FixErrors(fixTarget?.accountId)) }
                ))
            }
        }
        M13Footer { M13FooterAction("添加信用产品",outlined=products.isNotEmpty(),onClick=::openAddProduct) }
    }
}
