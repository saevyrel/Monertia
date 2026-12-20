package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.budget.CashEvent
import com.monertia.core.budget.CashOrigin
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal fun CashEvent.caption(state: DashboardState): String = when (val source = origin) {
    is CashOrigin.Bill -> {
        val name = state.credit?.products?.firstOrNull { it.accountId == source.accountId }?.name
        if (name == null) title else "$name · 账单 #${source.billId}"
    }
    is CashOrigin.Fixed -> state.fixedCosts.firstOrNull { it.id == source.costId }?.name ?: title
    else -> title
}

internal fun CashEvent.statusLabel(): String = when {
    item?.skip == true -> "已跳过"
    delta == 0L -> "已结清"
    origin is CashOrigin.Fixed -> "固定支出 · 已预留"
    origin is CashOrigin.Bill -> "信用还款"
    origin is CashOrigin.Installment -> "分期还款"
    item?.paid != null && item!!.paid > 0 -> if (delta > 0) "部分到账" else "部分已付"
    delta > 0 -> "待收"
    else -> "待付"
}

internal fun CashEvent.deltaText(): String =
    if (delta > 0L) "+${M5Format.yuan(delta)}" else M5Format.signedMoney(delta)

@Composable
internal fun PlanAgenda(
    state: DashboardState, today: LocalDate, upcoming: List<CashEvent>, notice: String?,
    warning: Boolean, openCalendar: () -> Unit, choose: (CashEvent) -> Unit
) {
    val c = LocalM5Colors.current
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var expanded by rememberSaveable(filter) { mutableStateOf(false) }
    val filtered = upcoming.filter { when (filter) { 1 -> it.delta < 0; 2 -> it.delta > 0; else -> true } }
    val compact = m13CompactViewport()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (state.cycle == null) "近期收付" else "本期收付", Modifier.weight(1f), color = c.ink,
            fontSize = 17.sp, fontWeight = FontWeight.Bold)
        val actionShape = RoundedCornerShape(10.dp)
        Row(Modifier.heightIn(min = 48.dp).clip(actionShape).m5Pressable(shape = actionShape, onClick = openCalendar), verticalAlignment = Alignment.CenterVertically) {
            Text("资金日历", color = c.brand, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            M5Icon("chev", c.brand, 16.dp)
        }
    }
    if (upcoming.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(bottom = if (compact) 1.dp else 6.dp)) {
            listOf("全部 ${upcoming.size}", "待付 ${upcoming.count { it.delta < 0 }}",
                "待收 ${upcoming.count { it.delta > 0 }}").forEachIndexed { index, label ->
                val active = filter == index
                val tabShape = RoundedCornerShape(10.dp)
                Box(Modifier.widthIn(min = 68.dp).heightIn(min = 48.dp).clip(tabShape).semantics { selected = active }
                    .m5Pressable(role = Role.Tab, shape = tabShape) { filter = index; expanded = false }.padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center) {
                    Text(label, color = if (active) c.ink else c.sub, fontSize = 13.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                    if (active) Box(Modifier.align(Alignment.BottomCenter).height(4.dp).width(27.dp)
                        .background(c.brand, CircleShape))
                }
            }
        }
        M13Group {
            val shown = if (expanded) filtered else filtered.take(3)
            shown.forEachIndexed { index, event ->
                val days = ChronoUnit.DAYS.between(today, event.date)
                val due = when {
                    days < 0 -> "逾期 ${-days} 天"
                    days == 0L -> "今天"
                    else -> "$days 天后"
                }
                val incoming = event.delta > 0L
                val amount = event.deltaText()
                val stack = LocalDensity.current.fontScale > 1.13f || amount.length > 12
                val eventShape = RoundedCornerShape(10.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 49.dp else 54.dp).clip(eventShape)
                    .m5Pressable(shape = eventShape) { choose(event) }.drawBehind {
                        val x = 62.dp.toPx()
                        val y = size.height / 2
                        if (index > 0) drawLine(c.line, Offset(x, 0f), Offset(x, y), 1.dp.toPx())
                        if (index < shown.lastIndex) drawLine(c.line, Offset(x, y), Offset(x, size.height), 1.dp.toPx())
                        drawCircle(c.softSurface, 8.dp.toPx(), Offset(x,y))
                        drawCircle(if (days < 0) c.danger else c.brand, 5.dp.toPx(), Offset(x,y))
                    }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.width(50.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("${event.date.monthValue}/${event.date.dayOfMonth.toString().padStart(2,'0')}",
                            color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Text(due, color = if (days < 0L) c.danger else c.sub, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    Spacer(Modifier.width(29.dp))
                    Column(Modifier.weight(1f).padding(end = 5.dp)) {
                        Text(event.caption(state), color = c.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 21.sp)
                        Text(event.statusLabel(), color = c.sub, fontSize = 12.5.sp, lineHeight = 18.sp)
                        if (stack) Text(amount, color = if (incoming) c.positive else c.ink, fontWeight = FontWeight.Bold)
                    }
                    if (!stack) Text(amount, color = if (incoming) c.positive else c.ink, fontSize = 16.sp,
                        fontWeight = FontWeight.Bold)
                }
            }
            if (filtered.isEmpty()) Text("暂无安排", color = c.sub, modifier = Modifier.padding(vertical = 15.dp))
            if (filtered.size > 3) {
                M5Divider()
                val expandShape = RoundedCornerShape(10.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(expandShape).m5Pressable(shape = expandShape) { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Text(if (expanded) "收起" else "全部 ${filtered.size} 项", color = c.brand,
                        fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    if (!expanded) M5Icon("down", c.brand, 16.dp)
                }
            }
        }
    }
    if (notice != null || upcoming.isEmpty()) {
        val emptyShape = RoundedCornerShape(10.dp)
        Text(notice ?: "本期暂无待收付", Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(emptyShape)
            .m5Pressable(shape = emptyShape, onClick = openCalendar).padding(vertical = 12.dp),
            color = if (warning) c.danger else c.sub, fontSize = 13.sp)
    }
    Spacer(Modifier.height(if (compact) 7.dp else 10.dp))
}
