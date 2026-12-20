package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import java.time.LocalDate

@Composable
fun M5RunwayScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val b = state.budget
    val cycle = state.cycle
    val active = b != null && cycle != null && cycle.status == BudgetCycleStatus.ACTIVE &&
        b.status in setOf(BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED)
    val unknown = state.creditCompleteness == CreditCompleteness.UNKNOWN ||
        (state.creditCompleteness in listOf(CreditCompleteness.LEGACY, CreditCompleteness.INCOMPLETE) &&
            state.credit?.products?.any { it.deltaCents != 0L } == true)
    val series = b?.runwayDailyCents.orEmpty()
    val count = series.count { it > 0L }
    val observed = series.size
    val cashNet = series.fold(java.math.BigInteger.ZERO) { sum, amount -> sum + amount.toBigInteger() }
    val note = when {
        state.calendar?.damaged == true || state.preferences.damaged -> "计划数据待检查"
        cycle == null -> "尚未设置周期"
        cycle.status == BudgetCycleStatus.CLOSED || b?.status == BudgetStatus.CYCLE_ENDED -> "本期已结束"
        !active || b == null -> "当前没有进行中的周期"
        unknown -> "信用情况待核对"
        b.runwayFundsCents <= 0L -> "日常资金不足"
        cashNet.signum() <= 0 -> "近期现金净支出不足"
        count < 3 -> "还需 ${3 - count} 天现金日常消费"
        b.runwayDays == null -> "观察数据不足"
        else -> null
    }
    val (action, destination) = when {
        state.calendar?.damaged == true || state.preferences.damaged -> "检查账本" to M5Route.LedgerHealth
        !active -> "周期记录" to M5Route.Cycles
        unknown -> "信用管理" to M5Route.Credit
        else -> (if (note != null) "资金日历" else "查看资金日历") to M5Route.Calendar
    }
    val dues = remember(state.credit) { m5Dues(state) }
    M5DataChildPage("资金跑道", ui.back, footer = {
        M13Footer { M13FooterAction(action) { ui.go(destination) } }
    }) {
        Spacer(Modifier.height(4.dp))
        if (note != null) {
            val c = LocalM5Colors.current
            Row(Modifier.fillMaxWidth().m13Paper(false).padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                M13Spot("clock", M13Tone.Mint, 44.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    M13Hint("预计可用")
                    Text(note, color = c.ink, fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                    M13Hint(if (active) "近 $observed 天中有 $count 天现金日常消费" else
                        b?.cashCents?.let { "现金余额 ${M5Format.signedMoney(it)}" } ?: "请先核对当前周期。")
                }
            }
        } else if (b != null && b.runwayDays != null) {
            RunwayScenario(state, b, count, dues, repo)
        }
        if (active && b != null) {
            M13Section("现金日常消费")
            Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 16.dp, vertical = 9.dp)) {
                ObservedCash(series, b.epochDay)
                val mean = if (observed == 0) null else Math.floorDiv(SafeMoneyMath.toLongExact(cashNet, "现金净额"), observed.toLong())
                M13Fact("现金日均", mean?.let(M5Format::signedMoney) ?: "—", first = true, minHeight = 40.dp)
                M13Fact("含信用趋势", M5Format.signedMoney(b.trendDailySpendCents), minHeight = 40.dp)
            }
        }
        val end = b?.m6WindowEndEpochDay?.takeIf { it > 0L } ?: cycle?.endEpochDay
        val planned = state.calendar?.rows.orEmpty().filter {
            !it.rule.income && it.remaining > 0L && !it.skip && end != null && it.date.toEpochDay() <= end
        }.sortedBy { it.date }
        val costs = state.fixedCosts.filter { it.cycleId == cycle?.id &&
            it.status in setOf(FixedCostStatus.PARTIAL, FixedCostStatus.PLANNED) && it.paidCents < it.plannedCents }
            .sortedBy { it.dueAt ?: Long.MAX_VALUE }
        M13Section("近期安排")
        M13Group {
            var first = true
            for (row in planned.take(12)) {
                M13Row("home", row.rule.name, row.date.toString(), M5Format.yuan(row.remaining),
                    M13Tone.Mint, first = first, minHeight = 60.dp) {
                    ui.go(M5Route.ScheduleItem(row.rule.id, row.original))
                }
                first = false
            }
            if (planned.size > 12) M13Fact("全部周期支出", "${planned.size} 期") { ui.go(M5Route.Calendar) }
            for (due in dues) {
                M13Row("credit", if (due.kind == "分期") "${due.productName} · ${due.title}" else due.productName,
                    LocalDate.ofEpochDay(due.dueEpochDay).toString() + if (due.overdue) " · 逾期" else "",
                    M5Format.yuan(due.amountCents), M13Tone.Mint, first = first, minHeight = 60.dp) {
                    ui.go(
                        if (due.billId != null) M5Route.Product(due.productId, billId = due.billId)
                        else if (due.periodId != null) M5Route.Product(due.productId, periodId = due.periodId)
                        else M5Route.Product(due.productId)
                    )
                }
                first = false
            }
            for (cost in costs) {
                M13Row("file", cost.name, cost.dueAt?.let { "固定支出 · ${M5Format.shortDate(M5Format.epochDay(it))}" } ?: "固定支出",
                    M5Format.yuan(cost.plannedCents - cost.paidCents), M13Tone.Mint, first = first, minHeight = 60.dp) {
                    showFixed(cost.id, repo, scope, ui)
                }
                first = false
            }
            if (first) M13Hint("近期没有待付款项", Modifier.padding(vertical = 16.dp))
        }
        Spacer(Modifier.height(12.dp))
        M13Group {
            M13Row("credit", "信用情况", if (unknown) "待核对" else b?.m6CoverageRangeLabel.orEmpty(),
                tone = M13Tone.Mint, first = true, minHeight = 58.dp) { ui.go(M5Route.Credit) }
            M13Row("clock", "周期记录", tone = M13Tone.Mint, minHeight = 56.dp) { ui.go(M5Route.Cycles) }
        }
    }
}

@Composable
private fun RunwayScenario(
    state: DashboardState, b: BudgetSnapshot, count: Int, dues: List<M5Due>, repo: MonertiaRepository
) {
    val c = LocalM5Colors.current
    val today = b.epochDay
    val base = b.runwayDays ?: return
    val paces = listOf(-3000L, -2000L, 0L, 2000L, 3000L)
    val amounts = listOf(0L, 4000L, 8000L, 15000L)
    var pace by rememberSaveable(b.cycleId, today) { mutableStateOf(0L) }
    var oneOff by rememberSaveable(b.cycleId, today) { mutableStateOf(0L) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val cash = state.accounts.filter { it.kind == AccountKind.CASH && !it.archived && it.includeInAvailable }
    val accountId = cash.firstOrNull { it.id == state.defaultAccountId }?.id ?: cash.firstOrNull()?.id
    var adjustment by remember(b, pace) { mutableStateOf<RunwayPacePreview?>(null) }
    var error by remember(b, pace) { mutableStateOf<String?>(null) }
    var once by remember(b, oneOff, accountId) { mutableStateOf<QuickAddPreview?>(null) }
    var onceError by remember(b, oneOff, accountId) { mutableStateOf<String?>(null) }
    LaunchedEffect(b, pace) {
        if (pace == 0L) return@LaunchedEffect
        try {
            adjustment = repo.previewRunwayPace(pace)
            if (adjustment == null) error = "调整后日均不大于零，保留原估计。"
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { error = e.message ?: "暂时无法试算" }
    }
    LaunchedEffect(b, oneOff, accountId) {
        if (oneOff == 0L) return@LaunchedEffect
        try {
            if (accountId != null) once = repo.previewQuickAdd("EXPENSE", oneOff, accountId)
            if (once == null) onceError = "请先核对现金账户。"
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { onceError = e.message ?: "暂时无法试算" }
    }
    val duration = adjustment?.runwayDays ?: base
    val daily = adjustment?.burnDailyCents ?: b.runwayBurnDailyCents
    val delta = duration - b.daysLeft
    val endDay = today + (duration - 1L).coerceAtLeast(0L)
    Column(Modifier.fillMaxWidth().m13Paper().padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        HorizonLabels("预计可用", "近 ${b.runwayDailyCents.size} 天 · $count 天有消费")
        HorizonDays(if (duration > 0) "约 $duration 天" else "不足 1 天", when {
            delta > 0 -> "多出 $delta 天"
            delta < 0 -> "差 ${-delta} 天"
            else -> "与周期同步"
        })
        HorizonLabels("用于日常 ${M5Format.yuan(b.runwayFundsCents)}", "至 ${LocalDate.ofEpochDay(endDay)}")
        RunwayChart(b.runwayFundsCents, b.runwayBurnDailyCents, daily, b.daysLeft,
            dues.map { (it.dueEpochDay - today + 1).toInt() }, duration, today)
        HorizonLabels("■ 还款日", "┊ 周期结束 ${LocalDate.ofEpochDay(today + b.daysLeft - 1)}")
    }
    Spacer(Modifier.height(12.dp))
    Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("每天调整", Modifier.weight(1f), color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            M5Button("重置", { pace = 0; oneOff = 0 }, kind = M5ButtonKind.LINK, modifier = Modifier.widthIn(min = 48.dp))
        }
        M13Segments(listOf("−30", "−20", "原额", "+20", "+30"), paces.indexOf(pace), inset = true) { pace = paces[it] }
        if (error != null) M13FormError(error)
        else HorizonLabels("日均 ${M5Format.yuan(daily)}", if (pace == 0L) "按现金消费估算" else "原本 $base 天")
        Text("今天额外消费", color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        M13Segments(listOf("不模拟", "¥40", "¥80", "¥150"), amounts.indexOf(oneOff), inset = true) { oneOff = amounts[it] }
        val result = once
        when {
            oneOff == 0L -> M13Hint("两种情景分别试算，实际余额不变。")
            onceError != null -> M13FormError(onceError)
            result == null -> M13Hint("正在试算…")
            else -> {
                val days = result.runwayAfterDays
                Column {
                    M13Fact("单独试算", when {
                        days == null -> "观察数据不足"
                        days <= 0 -> "不足 1 天"
                        else -> "约 $days 天 · 至 ${LocalDate.ofEpochDay(today + days - 1)}"
                    }, first = true, minHeight = 42.dp)
                    M13Fact("今日剩余", M5Format.signedMoney(result.remainingAfterCents), minHeight = 42.dp)
                }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    M13Disclosure("日常资金怎么算", expanded, { expanded = !expanded }) {
        M13Fact("账户现金", M5Format.signedMoney(b.cashCents), first = true)
        val forward = b.forward
        if (forward == null) {
            M13Fact("应急金", M5Format.yuan(b.emergencyCents))
            M13Fact("固定预留", M5Format.yuan(b.reserveCents))
            M13Fact("信用预留", M5Format.yuan(b.qBudgetCents))
        } else {
            M13Fact("固定与计划支出待付", M5Format.yuan(b.m6FixedReservedCents))
            M13Fact(if (b.m6FullReserve) "信用全额预留" else "信用应还", M5Format.yuan(b.m6CreditReservedCents))
            M13Fact("未出账", M5Format.yuan(b.m6UnbilledReservedCents))
            M13Fact("临时预留追加", M5Format.yuan(b.m6TempReservedCents),
                if (b.m6TempOverlapCents > 0L) "已扣除重叠 ${M5Format.yuan(b.m6TempOverlapCents)}" else "")
            M13Fact("应急金", M5Format.yuan(b.m6EmergencyReservedCents))
            M13Fact("保护金", M5Format.yuan(forward.settings.protection))
            if (forward.outsideLimit > 0) M13Fact("额度外资金", M5Format.yuan(forward.outsideLimit))
            M13Fact("跨期准备", M5Format.yuan(forward.extra))
        }
        M13Fact("日常可用", M5Format.signedMoney(b.runwayFundsCents))
        M13Hint("现金日均按观察期内的日常净支出计算。信用消费只影响趋势，已预留款项不重复扣减。")
    }
}
