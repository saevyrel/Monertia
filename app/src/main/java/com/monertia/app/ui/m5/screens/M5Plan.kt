@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import kotlinx.coroutines.CoroutineScope
import java.time.LocalDate

@Composable
fun M5PlanScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    section: M5Route? = null
) {
    val c = LocalM5Colors.current
    if (section != null) {
        when (section) {
            M5Route.FixedCosts -> FixedCostsScreen(state, repo, scope, ui)
            M5Route.Reserve -> ReserveScreen(state, repo, scope, ui)
            M5Route.Temporary -> TemporaryScreen(state, repo, scope, ui)
            else -> Unit
        }
        return
    }
    val today = M5Format.epochDay()
    val cycle = state.cycle
    val budget = state.budget
    val ended = budget?.status == BudgetStatus.CYCLE_ENDED || cycle?.status == BudgetCycleStatus.CLOSED
    val activeCycle = cycle?.status == BudgetCycleStatus.ACTIVE
    val pending = state.creditCompleteness == CreditCompleteness.UNKNOWN
    Column(Modifier.fillMaxSize().background(c.bg)) {
        M13Heading("计划") {
            if (state.calendar?.damaged == false) M13TitleAction("addRule", "新增周期收支") {
                showNewRule(state.calendar.today, repo, ui, scope)
            }
        }
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 80.dp).verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp).padding(top = 2.dp, bottom = 24.dp)) {
            if (budget != null && !pending && budget.status in setOf(BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED)) {
                    val available = budget.m6AvailableCents
                    val estimate = budget.m6Estimate || budget.status == BudgetStatus.ESTIMATED || budget.m6CoveragePartial
                    val fullReserve = budget.m6FullReserve
                    val compact = m13CompactViewport()
                    Column(Modifier.fillMaxWidth().m13Hero(plan = true)
                        .padding(horizontal = 20.dp).padding(top = if (compact) 12.dp else 18.dp, bottom = if (compact) 8.dp else 12.dp)) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("剩余可用资金", color = c.heroInk, fontSize = 13.5.sp, lineHeight = 21.sp,
                                fontWeight = FontWeight.SemiBold)
                            if (fullReserve || estimate) Text(if (fullReserve) "全额预留" else "估算",
                                color = c.heroInk, fontSize = 12.sp, modifier = Modifier.clip(M13Style.field)
                                    .background(c.surface.copy(alpha = .53f)).padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                        M13Amount(M5Format.signedMoney(available), Modifier.padding(top = 3.dp, bottom = if (compact) 8.dp else 16.dp),
                            color = if (available < 0) c.overInk else c.heroInk)
                        val until = LocalDate.ofEpochDay(cycle?.endEpochDay ?: (today + budget.daysLeft - 1))
                        Row(Modifier.fillMaxWidth().heightIn(min = 49.dp).clip(M13Style.field)
                            .background(c.surface.copy(alpha = .51f)).m5Pressable(shape = M13Style.field) { ui.go(M5Route.Cycles) }.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            M5Icon("calendar", c.heroInk, 18.dp)
                            Text("周期记录 · ${budget.daysLeft} 天", Modifier.weight(1f), color = c.heroInk, fontSize = 14.sp)
                            Text("截至 ${until.monthValue}/${until.dayOfMonth}", color = c.heroInk, fontSize = 14.sp)
                            M5Icon("chev", c.heroInk, 16.dp)
                        }
                    }
                    if (available < 0) M13Hint("资金缺口 ${M5Format.yuan(-available)}", Modifier.padding(top = 8.dp))
            } else {
                val cash = budget?.cashCents?.let(M5Format::signedMoney) ?: "—"
                val label = when {
                    cycle == null -> "设置预算周期"
                    ended -> "本期已结束"
                    pending -> "核对信用情况"
                    else -> "核对预算"
                }
                Column(Modifier.fillMaxWidth().m13Paper().padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        M13Spot("calendar", M13Tone.Mint, 44.dp)
                        Column(Modifier.weight(1f)) {
                            M13Hint("预算")
                            Text(label, color = c.ink, fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold)
                            M13Hint("现金余额 $cash")
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    when {
                        cycle == null -> M13Row("layers", "初次预算", tone = M13Tone.Mint) { ui.go(M5Route.Start) }
                        ended -> M13Row("calendar", "周期记录", tone = M13Tone.Mint) { ui.go(M5Route.Cycles) }
                        pending -> M13Row("credit", "信用管理", tone = M13Tone.Mint) { ui.go(M5Route.Credit) }
                        else -> M13Row("file", "检查账本", budget?.message.orEmpty(), tone = M13Tone.Mint) { ui.go(M5Route.LedgerHealth) }
                    }
                }
            }
            Spacer(Modifier.height(if (m13CompactViewport()) 4.dp else 8.dp))
            CalendarEntry(state, repo, ui)
            PlanTools(state, repo, ui)
            Spacer(Modifier.height(6.dp))
            M13Section("资金安排")
            M13Group {
                M13Row("clock", "临时预留", tone = M13Tone.Mint, first = true) { ui.go(M5Route.Temporary) }
                M13Row("target", "应还预留范围", tone = M13Tone.Mint) { ui.go(M5Route.Reserve) }
                M13Row("shield", "应急金", tone = M13Tone.Mint) {
                    ui.sheet.showForm("应急金") { close -> EmergencySheet(repo, scope, ui, close) }
                }
                M13Row("calendar", "资金跑道", tone = M13Tone.Mint) { ui.go(M5Route.Runway) }
            }
            Spacer(Modifier.height(12.dp))
            M13Group {
                if (activeCycle) M13Row("edit", "调整期限", tone = M13Tone.Mint, first = true) { showCycleTarget(repo, scope, ui) }
                else M13Row("calendar", "周期记录", tone = M13Tone.Mint, first = true) { ui.go(M5Route.Cycles) }
                M13Row("wallet", "设置参考额度", tone = M13Tone.Mint) { ui.go(M5Route.Start) }
            }
            if (budget != null) PlanBreakdown(budget, state, ui)
        }
    }
}

@Composable
private fun PlanBreakdown(b: BudgetSnapshot, state: DashboardState, ui: M5Ui) {
    val live = b.status in setOf(BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED)
    val credit = state.credit
    var details by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Spacer(Modifier.height(12.dp))
    M13Disclosure("现金与预算明细", details, { details = !details }) {
        M13Fact("当前现金", M5Format.signedMoney(b.cashCents), first = true)
        M13Fact("今日消费", M5Format.signedMoney(b.m6TodaySpentCents))
        if (live) {
            M13Fact("今日预算承担", M5Format.signedMoney(b.forward?.charge?.today ?: b.m6TodaySpentCents))
            M13Fact("参考额度", M5Format.signedMoney(b.m6ReferenceQuotaCents))
            M13Fact("今日剩余", M5Format.signedMoney(b.m6TodayRemainingCents))
            M13Fact("已预留", M5Format.yuan(b.m6ReservedCents))
            for ((label, value) in listOf(
                "应急金" to b.m6EmergencyReservedCents, "固定与周期支出" to b.m6FixedReservedCents,
                (if (b.m6FullReserve) "全部欠款" else "应还净额") to b.m6CreditReservedCents,
                "未出账净额" to b.m6UnbilledReservedCents, "临时预留" to b.m6TempReservedCents,
                "保护金" to (b.forward?.settings?.protection ?: 0L), "上限外资金" to (b.forward?.outsideLimit ?: 0L),
                "跨期准备" to (b.forward?.extra ?: 0L)
            )) if (value > 0) M13Fact(label, M5Format.yuan(value), minHeight = 40.dp)
            if (b.m6FutureDueCents > 0) M13Fact("更晚到期", M5Format.yuan(b.m6FutureDueCents))
            if (b.lastRecalcReason.isNotBlank()) M13Fact("变化原因", b.lastRecalcReason)
        }
        if (b.m6CoverageNote.isNotBlank()) M13Hint(b.m6CoverageNote, Modifier.padding(vertical = 8.dp))
        if (credit != null) {
            M13Fact("总欠款", if (credit.state == CreditState.UNKNOWN) "待核对" else M5Format.yuan(credit.totals.debtCents)) { ui.go(M5Route.Credit) }
            if (credit.totals.overdueCents > 0) M13Fact("逾期", M5Format.yuan(credit.totals.overdueCents))
            M13Fact("未出账", M5Format.yuan(credit.totals.unbilledCents))
            val instalments = credit.plans.filterNot { it.voided }.sumExactOf { it.outstandingCents }
            if (instalments > 0) M13Fact("分期在还", M5Format.yuan(instalments))
            credit.products.forEach { p ->
                val next = m5Dues(state).firstOrNull { it.productId == p.accountId }
                M13Fact(p.name, M5Format.yuan(p.qEffCents),
                    "近期应还" + (next?.let { " · ${M5Format.shortDate(it.dueEpochDay)}" } ?: "") +
                        (if (p.deltaCents != 0L) " · 待核 ${M5Format.signedMoney(p.deltaCents)}" else "")) {
                    ui.go(M5Route.Product(p.accountId))
                }
            }
        }
    }
}

@Composable
private fun PlanTools(state: DashboardState, repo: MonertiaRepository, ui: M5Ui) {
    val c = LocalM5Colors.current
    val stacked = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 370 ||
        androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.06f
    Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(Triple("wallet", "信用管理", M5Route.Credit), Triple("file", "固定支出", M5Route.FixedCosts),
                Triple("pie", "消费习惯", M5Route.Habits)).forEachIndexed { i, (icon, label, route) ->
                if (i > 0) Box(Modifier.width(1.dp).height(22.dp).background(c.line))
                val cell = Modifier.weight(1f).heightIn(min = 50.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .m5Pressable(pressTarget = PressTarget.TOOL_ICON, shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)) { ui.go(route) }
                if (stacked) {
                    Column(cell.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        M5Icon(icon, size = 21.dp)
                        Text(label, color = c.ink, fontSize = 13.sp)
                    }
                } else {
                    Row(cell, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                        M5Icon(icon, size = 21.dp)
                        Text(label, color = c.ink, fontSize = 14.sp)
                    }
                }
            }
        }
        M5Divider()
        @Composable fun action(icon: String, label: String, tail: String, click: () -> Unit) {
            Row(Modifier.fillMaxWidth().heightIn(min = 49.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                .m5Pressable(shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp), onClick = click)
                .padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                M5Icon(icon, size = 19.dp)
                Text(label, Modifier.weight(1f), color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                if (tail.isNotBlank()) Text(tail, color = c.sub, fontSize = 13.sp)
                M5Icon("chev", c.sub, 16.dp)
            }
        }
        action("layers", "预算模式", if (state.preferences.damaged) "需核对" else state.preferences.settings?.mode?.title ?: "原预算") {
            showBudgetModes(ui,repo)
        }
        state.budget?.forward?.let { projection ->
            M5Divider(Modifier.padding(start = 33.dp))
            action("chart", "下期压力", "") { showPressure(ui,repo,projection,state.cycle?.endEpochDay) }
        }
    }
}

// 历史 Q 口径的金额影响说明，保留旧版差分验证。三档预留直接取预算引擎。
/**
 * 固定支出信用支付的资金影响说明，按真实预算恒等式 A = C − E − R − Q 推导，不猜测：
 * - 估算态（预算预留 Q=总欠款，含未出账）：支付使固定预留释放 released、估算欠款增加 (actual−prepaid)，
 *   故本周期可用于日常变化 = released − (actual−prepaid)。标准支付（actual=remaining 且无溢缴）为 0：
 *   不是“额度下降”，也不是重复扣减；只有实付超出预留（overpay）或超付未被溢缴吸收时才减少。
 * - 完整态（Q=近期应还，未出账不计入 Q）：支付时 Q 不变、本周期可用于日常增加 released；
 *   出账并进入近期还款范围后 Q 上升 (actual−prepaid)、可用于日常下降同额（overpay 部分出账后净减少 overage−prepaid）。
 * - 溢缴抵扣会减少计入未出账/欠款的金额；估算态下相当于释放了等额预留，故可用于日常上升 prepaid。
 */
internal fun fixedCreditPolicyNotice(
    actualCents: Long,
    remainingCents: Long,
    continueRemaining: Boolean,
    prepaidCents: Long,
    estimated: Boolean
): String {
    if (actualCents <= 0L || remainingCents <= 0L) return ""
    val partial = actualCents < remainingCents
    val overpay = actualCents > remainingCents
    val released = if (partial && !continueRemaining) remainingCents else minOf(actualCents, remainingCents)
    val prepaid = prepaidCents.coerceIn(0L, actualCents)
    val debtIncrease = actualCents - prepaid
    val overage = (actualCents - remainingCents).coerceAtLeast(0L)
    return buildString {
        append("信用支付：不扣现金；")
        if (prepaid > 0L) {
            append("本次信用消费 ${M5Format.yuan(actualCents)} 中 ${M5Format.yuan(prepaid)} 由信用溢缴抵扣，仅 ${M5Format.yuan(debtIncrease)} 计入未出账与欠款；固定预留释放 ${M5Format.yuan(released)}。")
        } else {
            append("形成未出账信用消费 ${M5Format.yuan(actualCents)}；固定预留释放 ${M5Format.yuan(released)}。")
        }
        if (estimated) {
            val deltaA = released - debtIncrease
            append("当前信用情况为「按欠款估算」（估算预留按总欠款计，含未出账）：")
            when {
                debtIncrease == 0L -> append("估算欠款不增加（全部由溢缴抵扣），固定预留释放 ${M5Format.yuan(released)}，本周期可用于日常增加 ${M5Format.yuan(released)}，今日额度与今天还能花随之上升或不变（按天取整）")
                deltaA == 0L -> append("固定预留释放 ${M5Format.yuan(released)} 与估算欠款增加 ${M5Format.yuan(debtIncrease)} 相抵，本周期可用于日常、今日额度与今天还能花不变")
                deltaA > 0L -> append("固定预留释放 ${M5Format.yuan(released)} 大于估算欠款增加 ${M5Format.yuan(debtIncrease)}，本周期可用于日常增加 ${M5Format.yuan(deltaA)}，今日额度与今天还能花随之上升或不变（按天取整）")
                else -> append("估算欠款增加 ${M5Format.yuan(debtIncrease)} 大于固定预留释放 ${M5Format.yuan(released)}，本周期可用于日常减少 ${M5Format.yuan(-deltaA)}，今日额度与今天还能花随之下降或不变（按天取整）")
            }
            if (overpay) append("；实付超出剩余的 ${M5Format.yuan(overage)}，本次计入未出账与估算欠款的金额为 ${M5Format.yuan(debtIncrease)}")
            append("。出账只是把已计入估算欠款的未出账转入账单，不会再次下降；后续还款或新账单按实际变化重算。")
        } else {
            append("完整口径下近期应还（Q）暂不变（未出账不计入近期应还）；因此本周期可用于日常增加 ${M5Format.yuan(released)}，今日额度与今天还能花随之上升或不变（按天取整）。")
            if (debtIncrease > 0L) {
                append("该笔消费出账并进入近期还款范围后，近期应还（Q）上升 ${M5Format.yuan(debtIncrease)}，本周期可用于日常与今天还能花随之下降 ${M5Format.yuan(debtIncrease)}")
                if (overpay) {
                    val net = released - debtIncrease
                    when {
                        net < 0L -> append("；实付超出剩余的 ${M5Format.yuan(overage)}，出账后较支付前本周期可用于日常净减少 ${M5Format.yuan(-net)}")
                        net > 0L -> append("；实付超出剩余的 ${M5Format.yuan(overage)}，出账后较支付前本周期可用于日常仍净增加 ${M5Format.yuan(net)}")
                        else -> append("；实付超出剩余的 ${M5Format.yuan(overage)} 与溢缴抵扣相抵，出账后较支付前本周期可用于日常不变")
                    }
                }
                append("；请确保后续能还。")
            } else {
                append("本次全部由信用溢缴抵扣，不增加欠款与未出账，出账后也不会因此增加近期应还。")
            }
        }
        if (partial && continueRemaining) append("剩余 ${M5Format.yuan(remainingCents - actualCents)} 继续保留待付。")
        if (partial && !continueRemaining) append("剩余 ${M5Format.yuan(remainingCents - actualCents)} 不再支付，对应预留一并释放。")
    }
}
