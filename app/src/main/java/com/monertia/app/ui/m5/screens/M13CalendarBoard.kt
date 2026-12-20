package com.monertia.app.ui.m5.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.FundsCalendar
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.M5Format.signedMoney
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.core.budget.*
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.launch

private fun LocalDate.shortStamp() = monthValue.toString().padStart(2,'0') + "/" + dayOfMonth.toString().padStart(2,'0')

@Composable
private fun CalendarDot(kind: String) {
    val c = LocalM5Colors.current
    val dot = Modifier.size(5.dp)
    Box(when (kind) {
        "收入" -> dot.background(c.positive, CircleShape)
        "待付" -> dot.background(if (c.dark) Color(0xFFCEADFD) else Color(0xFF9470CB), RoundedCornerShape(1.dp))
        else -> dot.border(1.dp, c.sub, CircleShape)
    })
}

@Composable
internal fun CalendarBoard(
    state: DashboardState, cal: FundsCalendar, path: List<BalancePoint>?,
    month: YearMonth, day: LocalDate?, summary: String, choose: (CashEvent) -> Unit, list: LazyListState,
    onMonth: (Int) -> Unit, onDate: (LocalDate?) -> Unit,
    rules: () -> Unit, history: () -> Unit, runway: () -> Unit
) {
    val c = LocalM5Colors.current
    val scale = LocalDensity.current.fontScale
    val first = month == YearMonth.from(cal.today)
    val end = minOf(month.atEndOfMonth(), cal.until)
    val through = path.orEmpty().filter { it.event.date <= end }
    val visible = through.filter {
        (first || it.event.date >= month.atDay(1)) && (it.event.date >= cal.today || it.event.delta != 0L)
    }
    val filtered = visible.filter { day == null || maxOf(cal.today, it.event.date) == day }
    val cash = state.budget?.cashCents
    val opening = if (first) cash else through.lastOrNull { it.event.date < month.atDay(1) }?.balance ?: cash
    val start = month.atDay(1).dayOfWeek.value - 1
    val marks = visible.groupBy { maxOf(cal.today, it.event.date) }
    val scope = rememberCoroutineScope()
    val motion = rememberM6MotionEnv().activeMode()
    fun showDate(date: LocalDate?) {
        onDate(date)
        scope.launch {
            if (motion == M5Motion.FULL) list.animateScrollToItem(1)
            else list.scrollToItem(1)
        }
    }
    LazyColumn(state = list, contentPadding = PaddingValues(top = 6.dp, bottom = 18.dp)) {
        item {
            Column(Modifier.fillMaxWidth().m13Hero().padding(horizontal = 19.dp, vertical = 16.dp)) {
                if (path != null && cash != null && opening != null && !cal.damaged) {
                    val low = visible.minByOrNull { it.balance }?.takeIf { it.balance < opening }
                    val lowDay = low?.event?.date?.coerceAtLeast(cal.today) ?: maxOf(month.atDay(1),cal.today)
                    val minimum = low?.balance ?: opening
                    val gap = visible.firstOrNull { it.balance < 0 }
                    val suffix = if (end == month.atEndOfMonth()) "月末预计" else "月${end.dayOfMonth}日预计"
                    Text("${end.year} 年 ${end.monthValue.toString().padStart(2,'0')} $suffix", color = c.heroInk,
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    M13Amount(signedMoney(through.lastOrNull()?.balance ?: cash), Modifier.padding(vertical = 6.dp),
                        color = c.heroInk)
                    Text("实际现金 ${signedMoney(cash)}", color = c.heroInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    M5Divider(Modifier.padding(top = 12.dp, bottom = 6.dp))
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val lowShape = RoundedCornerShape(10.dp)
                        Column(Modifier.weight(1f).heightIn(min=48.dp).clip(lowShape).m5Pressable(shape = lowShape) { showDate(lowDay) },
                            verticalArrangement = Arrangement.Center) {
                            Text("最低余额 · ${lowDay.shortStamp()}", color = c.heroInk, fontSize = 12.sp)
                            Text(signedMoney(minimum), color = if (minimum < 0) c.overInk else c.heroInk,
                                fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        val gapDay = when {
                            opening < 0L -> maxOf(month.atDay(1), cal.today)
                            gap != null -> maxOf(gap.event.date, cal.today)
                            else -> null
                        }
                        if (gapDay == null) Text("暂无缺口", color = c.heroInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        else {
                            val gapShape = RoundedCornerShape(10.dp)
                            Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(gapShape).m5Pressable(shape = gapShape) { showDate(gapDay) },
                                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.End) {
                                Text("首次缺口 · ${gapDay.shortStamp()}", color = c.heroInk, fontSize = 12.sp)
                                M13Amount(signedMoney(if (opening < 0) opening else gap!!.balance), size = 16f, color = c.overInk)
                            }
                        }
                    }
                } else Text(summary, color = c.overInk)
            }
            if (cal.stale.isNotEmpty()) M5Banner("有 ${cal.stale.size} 笔失效关联待核对", kind = M5BannerKind.WARN)
            Spacer(Modifier.height(14.dp))
        }
        item {
            Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    if (!first) M13TitleAction("arrow", "上月") { onMonth(-1) } else Spacer(Modifier.width(48.dp))
                    Text("${month.year} 年 ${month.monthValue.toString().padStart(2,'0')} 月", color=c.ink,
                        fontWeight=FontWeight.Bold,fontSize = 15.sp)
                    if (month < YearMonth.of(2200, 12)) M13TitleAction("chev","下月") { onMonth(1) } else Spacer(Modifier.width(48.dp))
                }
                Row { "一二三四五六日".forEach {
                    Box(Modifier.weight(1f).height(28.dp),contentAlignment=Alignment.Center) {
                        Text("$it",color=c.sub,fontSize=12.sp)
                    }
                } }
                repeat((start + month.lengthOfMonth() + 6) / 7) { week ->
                    Row {
                        repeat(7) { col ->
                            val n = week * 7 + col - start + 1
                            if (n !in 1..month.lengthOfMonth()) Spacer(Modifier.weight(1f))
                            else {
                                val date = month.atDay(n)
                                val points = marks[date].orEmpty()
                                val isSelected = day == date
                                val kinds = buildList {
                                    if (points.any { it.event.delta > 0 }) add("收入")
                                    if (points.any { it.event.delta < 0 }) add("待付")
                                    if (points.any { it.event.delta == 0L }) add("已处理")
                                }
                                val cell by animateColorAsState(
                                    if (isSelected || date == cal.today) c.softSurface else c.surface,
                                    tween(if (motion == M5Motion.STATIC) 0 else 170), label = "calendar date")
                                Column(Modifier.weight(1f).heightIn(min = 41.dp).clip(M13Style.field)
                                    .background(cell)
                                    .then(if (isSelected) Modifier.border(1.5.dp, c.brand, M13Style.field) else Modifier)
                                    .semantics {
                                        contentDescription = "$date " + points.joinToString {
                                            it.event.caption(state) + " " + it.event.statusLabel() +
                                                if (it.event.delta != 0L) " " + it.event.deltaText() else ""
                                        }
                                        selected = isSelected
                                    }.m5Pressable(enabled = date <= end, shape = M13Style.field) { showDate(if (isSelected) null else date) },
                                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                    Text("$n", color = when {
                                        isSelected -> c.brand
                                        date > end -> c.muted
                                        else -> c.ink
                                    }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                    Row(Modifier.height(7.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                        kinds.forEach { CalendarDot(it) }
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical=9.dp), horizontalArrangement=Arrangement.spacedBy(14.dp,Alignment.CenterHorizontally)) {
                    listOf("收入","待付","已处理").forEach {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CalendarDot(it)
                            Text(it, Modifier.padding(start = 4.dp), color=c.sub,fontSize=12.sp)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 5.dp, top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text((day?.shortStamp() ?: "本月安排") + " · ${filtered.size} 项", Modifier.weight(1f), color = c.ink,
                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                M5Link("全部日期", { onDate(null) }, icon = null)
            }
        }
        if (filtered.isEmpty()) item { M5EmptyState("calendar", if (path == null) "无法预测" else "暂无安排") }
        itemsIndexed(filtered) { i, point ->
            val event = point.event
            val incoming = event.delta > 0
            val stacked = scale > 1.18f || event.deltaText().length > 11 || m13CompactViewport()
            val shape = androidx.compose.foundation.shape.RoundedCornerShape(
                topStart = if (i == 0) 21.dp else 0.dp, topEnd = if (i == 0) 21.dp else 0.dp,
                bottomStart = if (i == filtered.lastIndex) 21.dp else 0.dp, bottomEnd = if (i == filtered.lastIndex) 21.dp else 0.dp)
            Column(Modifier.fillMaxWidth().background(c.surface, shape).padding(horizontal = 14.dp)) {
                if (i > 0) M5Divider(Modifier.padding(start = 45.dp))
                val rowShape = RoundedCornerShape(10.dp)
                Row(Modifier.fillMaxWidth().clip(rowShape).m5Pressable(shape = rowShape) { choose(event) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    M13Spot(when {
                        event.origin is CashOrigin.Bill -> "credit"
                        event.origin is CashOrigin.Installment -> "layers"
                        incoming -> "salary"
                        else -> "calendar"
                    }, if (incoming) M13Tone.Mint else M13Tone.Violet)
                    Column(Modifier.weight(1f)) {
                        Text(event.caption(state), color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("${event.date} · ${event.statusLabel()}", color = c.sub, fontSize = 12.sp, lineHeight = 18.sp)
                        if (event.delta != 0L) Text("预计 ${signedMoney(point.balance)}",
                            color = if (point.balance < 0) c.danger else c.sub, fontSize = 12.sp)
                        if (stacked && event.delta != 0L) Text(event.deltaText(),
                            color = if (incoming) c.positive else c.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    if (!stacked && event.delta != 0L) Text(event.deltaText(), color = if (incoming) c.positive else c.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                        modifier = Modifier.widthIn(max = 132.dp))
                    M5Icon("chev", c.sub, 14.dp)
                }
            }
        }
        item {
            Spacer(Modifier.height(12.dp))
            M13Group {
                M13Row("clock", "核对记录", first = true, tone = M13Tone.Mint, minHeight = 61.dp, onClick = history)
                M13Row("layers", "管理规则与暂停", tone = M13Tone.Mint, minHeight = 61.dp, onClick = rules)
                M13Row("chart", "资金跑道", "独立消费试算", tone = M13Tone.Mint, minHeight = 65.dp, onClick = runway)
            }
            val beyond = if (end >= cal.today.plusYears(1)) "含一年以外的预演。" else ""
            Text(beyond + "逾期按今天计算，同日先付后收。含固定待付和已知还款，不含日常消费、未出账及待核期次。", color = c.sub,
                fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 12.dp))
        }
    }
}
