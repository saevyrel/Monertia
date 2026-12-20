package com.monertia.app.ui.m5.screens

import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.insights.*
import com.monertia.core.model.Money
import kotlinx.coroutines.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.abs

private fun percent(a: Long,b: Long) = if (b <= 0) "—" else
    a.toBigDecimal().movePointRight(2).divide(b.toBigDecimal(),1,java.math.RoundingMode.HALF_UP).toPlainString()+"%"

@Composable
internal fun StatNote(text: String) {
    Text(text,color=LocalM5Colors.current.muted,fontSize=13.sp,lineHeight=19.sp)
}

@Composable
internal fun StatLine(title: String,value: String,action: (() -> Unit)? = null) {
    val c = LocalM5Colors.current
    val rowShape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).then(if (action == null) Modifier else
        Modifier.clip(rowShape).m5Pressable(role=Role.Button, shape = rowShape, onClick=action)),verticalAlignment=Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),color=c.ink,fontSize=14.sp)
        Text(value,Modifier.widthIn(max=156.dp),color=c.brand,fontWeight=FontWeight.Bold,fontSize=15.sp)
        if (action != null) M5Icon("chev",c.muted,16.dp)
    }
}

@Composable
internal fun StatGroup(title: String,content: @Composable ColumnScope.() -> Unit) {
    M5Card(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(title,color=LocalM5Colors.current.ink,fontWeight=FontWeight.Bold,fontSize=17.sp)
            content()
        }
    }
}

@Composable
internal fun StatChoices(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).heightIn(min=48.dp),
        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically,content=content)
}

private fun Window.range() = if (start == end) start.toString() else "$start – $end"
private fun LocalDate.monthDay() = "$monthValue/$dayOfMonth"
private fun Window.shortRange() = when {
    start==end -> start.toString()
    start.year!=end.year -> start.year.toString().takeLast(2) + "/" + start.monthDay() + " – " + end.year.toString().takeLast(2) + "/" + end.monthDay()
    else -> "${start.year} · ${start.monthDay()} – ${end.monthDay()}"
}

private fun selectRange(ui: M5Ui, current: Window, today: LocalDate, select: (Window) -> Unit) {
    ui.sheet.show("日期范围") { close ->
        val c=LocalM5Colors.current
        var custom by remember { mutableStateOf(current.span == Span.CUSTOM) }
        var draft by remember { mutableStateOf(if (custom) current else Window.at(Span.CUSTOM,today)) }
        if (custom) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DateButton("从",draft.start) { date ->
                    val start=minOf(date,today)
                    draft=Window(Span.CUSTOM,start,draft.end.coerceIn(start,start.plusDays(365)))
                }
                DateButton("至",draft.end) { date ->
                    val end=minOf(date,today)
                    draft=Window(Span.CUSTOM,draft.start.coerceIn(end.minusDays(365),end),end)
                }
                StatNote("最长 366 天，超出时另一端随选中日期移动")
                M5Button("应用日期",{ select(draft); close() })
                M5Link("其他范围",{ custom=false },icon=null)
            }
        } else Span.entries.forEachIndexed { i, span ->
            M13Fact(span.title,if (current.span==span) "当前" else "",first=i==0,color=c.brand) {
                if (span==Span.CUSTOM) custom=true
                else { select(Window.at(span,today));close() }
            }
        }
    }
}

private fun chooseAxis(ui:M5Ui, axis:Axis?, skip:Set<Axis> = emptySet(), select:(Axis)->Unit) {
    ui.sheet.show("选择维度") { close ->
        Axis.entries.filterNot { it in skip }.forEachIndexed { i,a ->
            M13Fact(a.title,if (a==axis) "当前" else "",first=i==0) { select(a);close() }
        }
    }
}

@Composable
private fun StatPicker(label:String,icon:String?=null,action:()->Unit) {
    val c=LocalM5Colors.current
    val pickerShape = RoundedCornerShape(16.dp)
    Row(Modifier.clip(pickerShape).background(c.surface).heightIn(min=48.dp)
        .m5Pressable(shape = pickerShape, onClick=action).padding(horizontal=12.dp,vertical=6.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        if (icon!=null) M5Icon(icon,c.ink,18.dp)
        Text(label,color=c.ink,fontSize=14.sp,fontWeight=FontWeight.Bold)
        M5Icon("down",c.ink,16.dp)
    }
}

private fun Slice.display() = when {
    future -> "未来"
    rows.isEmpty() -> "无记录"
    else -> m6SignedYuan(amount)
}

private fun Insights.motionToken(prefix: String): String = buildString {
    append(prefix).append('|').append(window.start).append('|').append(window.end)
        .append('|').append(metric).append('|').append(total.amount).append(':').append(total.rows.size)
    bars.forEach { append('|').append(it.label).append('=').append(it.amount).append(':').append(it.rows.size) }
}

@Composable
private fun Chart(s: Insights,v: StatsView,range:()->Unit) {
    val c = LocalM5Colors.current
    val w=s.window
    val today=s.now.toLocalDate()
    val scale=androidx.compose.ui.platform.LocalDensity.current.fontScale
    val next=w.shift(1)
    val max=s.bars.maxOf { abs(it.amount) }.coerceAtLeast(1)
    val negative=s.bars.any { it.amount < 0 }
    val zone=if (negative) 56.dp else if (m13CompactViewport()) 99.dp else 112.dp
    Column(Modifier.fillMaxWidth().m13Ticket(false)
        .m13LocalChange(s.motionToken("chart|parts=${v.parts}"), bounce = true)
        .padding(14.dp,10.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            M13TitleAction("arrow","上期") { v.window=w.shift(-1) }
            val rangeShape = RoundedCornerShape(12.dp)
            Row(Modifier.weight(1f).heightIn(min=48.dp).clip(rangeShape).m5Pressable(shape = rangeShape, onClick=range),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp,Alignment.CenterHorizontally)) {
                Text(w.shortRange(),Modifier.weight(1f,false),color=c.ink,fontSize=14.sp,
                    lineHeight=20.sp,fontWeight=FontWeight.Bold,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                M5Icon("down",c.ink,17.dp)
            }
            if (next.start<=today && (w.span!=Span.CUSTOM || next.end<=today))
                M13TitleAction("forward","下期") { v.window=next }
            else Box(Modifier.width(48.dp),contentAlignment=Alignment.Center) { StatNote("本期") }
        }
        val totalShape = RoundedCornerShape(12.dp)
        Row(Modifier.fillMaxWidth().heightIn(min=54.dp).clip(totalShape).m5Pressable(shape = totalShape) { v.drill() }.padding(start=4.dp),
            verticalAlignment=Alignment.CenterVertically) {
            M13Amount(m6SignedYuan(s.total.amount),Modifier.weight(1f,false),39f)
            M5Icon("chev",c.brand,17.dp)
        }
        val focus=s.bars.indexOfLast { it.rows.isNotEmpty() }.takeIf { it>=0 } ?: s.bars.indexOfLast { !it.future }
        val all=s.bars.size
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val col=if (all<=7 && maxWidth.value/scale>=all*38f) maxWidth / all else
                (if (s.bars.any { it.label.length>6 }) 86.dp else 49.dp) * scale.coerceAtLeast(1f)
            val state=rememberLazyListState(if (all<=7) 0 else (focus-4).coerceAtLeast(0))
            LazyRow(state=state) {
                itemsIndexed(s.bars) { i,bin ->
                    val h=if (bin.amount==0L) 0.dp else maxOf(3.dp,zone * (abs(bin.amount.toDouble())/max).toFloat())
                    val tint=if (bin.amount<0) c.danger else c.brand
                    val peak=bin.amount>0 && bin.amount==max
                    val number=when {
                        bin.future -> ""
                        bin.rows.isEmpty() -> "—"
                        else -> java.math.BigDecimal.valueOf(bin.amount,2).stripTrailingZeros().toPlainString()
                    }
                    val barShape = RoundedCornerShape(10.dp)
                    Column(Modifier.width(col).clip(barShape).semantics(mergeDescendants=true) { contentDescription=bin.label+" "+bin.display() }
                        .m5Pressable(!bin.future, shape = barShape) { v.drill(SliceFilter(SliceKind.BAR,i)) }.padding(vertical=6.dp),
                        horizontalAlignment=Alignment.CenterHorizontally) {
                        val compactLabel = if (number.length<=6) number else (if (bin.amount<0) "−" else "") +
                            (if (abs(bin.amount)>=1000000L) (abs(bin.amount)/1000000).toString()+"万" else (abs(bin.amount)/100).toString())
                        Box(Modifier.fillMaxWidth().height(31.dp*scale),contentAlignment=Alignment.Center) {
                            Text(compactLabel,color=if (peak) c.brand else if (bin.rows.isEmpty()) c.sub else c.ink,
                                fontSize=if (compactLabel.length<=4) 12.sp else 10.sp,fontWeight=if (peak) FontWeight.Bold else FontWeight.Medium)
                        }
                        Box(Modifier.height(zone),contentAlignment=Alignment.BottomCenter) {
                            if (bin.amount>0) {
                                val shape=RoundedCornerShape(topStart=6.dp,topEnd=6.dp)
                                val fill=if (peak) listOf(c.hero,c.glow) else listOf(tint,tint.copy(alpha=.62f))
                                Box(Modifier.width(23.dp).height(h).background(Brush.verticalGradient(fill),shape)
                                    .border(1.dp,tint.copy(alpha=.32f),shape))
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
                        if (negative) Box(Modifier.height(zone)) {
                            if (bin.amount<0) Box(Modifier.width(23.dp).height(h).background(tint,
                                RoundedCornerShape(bottomStart=6.dp,bottomEnd=6.dp)))
                        }
                        Text(if (all<=7 && '/' in bin.label) bin.label.substringAfter('/')+"日" else bin.label,
                            Modifier.padding(top=6.dp),color=if (bin.rows.isEmpty()) c.sub else c.ink,
                            fontSize=12.5.sp, lineHeight=18.sp)
                    }
                }
            }
        }
        StatNote("— 无记录" + (if (all>7) "　横滑查看更多" else "") + if (negative) "　向下为负值" else "")
    }
}

@Composable
private fun Overview(s: Insights,v: StatsView,ui: M5Ui) {
    val c=LocalM5Colors.current
    val today=s.now.toLocalDate()
    val openRange={ selectRange(ui,s.window,today) { v.window=it } }
    LazyColumn(Modifier.fillMaxWidth(),state=v.step.list,contentPadding=PaddingValues(18.dp,6.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                StatPicker(s.window.span.title,"calendar",openRange)
                M5Link("回到今天",{ v.window=Window.at(s.window.span,today) },icon=null)
            }
        }
        item { M13Segments(Metric.entries.map { it.title },s.metric.ordinal) { v.metric=Metric.entries[it] } }
        if (s.window.span==Span.DAY) item {
            M13Segments(listOf("按小时","早午晚"),if (v.parts) 1 else 0) { v.parts=it==1 }
        }
        item { Chart(s,v,openRange) }
        item {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact=maxWidth.value/androidx.compose.ui.platform.LocalDensity.current.fontScale<320f
                @Composable fun jump(icon:String, title:String, sub:String, pane:StatsPane, modifier:Modifier) {
                    Row(modifier.m13Paper(false).heightIn(min=66.dp).m5Pressable(shape = RoundedCornerShape(22.dp)) { v.push(pane) }.padding(10.dp,8.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                        M13Spot(icon,if (pane==StatsPane.HEAT) M13Tone.Mint else M13Tone.Violet,32.dp)
                        Column(Modifier.weight(1f)) {
                            Text(title,color=c.ink,fontSize=14.sp,fontWeight=FontWeight.Bold,lineHeight=19.sp)
                            Text(sub,color=c.sub,fontSize=12.sp,lineHeight=17.sp)
                        }
                        M5Icon("chev",c.sub,15.dp)
                    }
                }
                val sub=when (s.window.span) { Span.DAY -> "按时"; Span.YEAR -> "按月"; else -> "按日" } + " · " + s.metric.title
                val rank=s.window.span.title+" · "+s.metric.title
                if (compact) Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    jump("menu","收支热力图",sub,StatsPane.HEAT,Modifier.fillMaxWidth())
                    jump("filter","多维排行",rank,StatsPane.RANK,Modifier.fillMaxWidth())
                } else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    jump("menu","收支热力图",sub,StatsPane.HEAT,Modifier.weight(1f))
                    jump("filter","多维排行",rank,StatsPane.RANK,Modifier.weight(1f))
                }
            }
        }
        item {
            M13Group(Modifier.m13LocalChange(s.motionToken("overview"))) {
                val peak=s.peak
                if (peak!=null) M13Row("trend","最高合计 · "+peak.label,tail=peak.display(),first=true) {
                    v.drill(SliceFilter(SliceKind.BAR,s.bars.indexOf(peak)))
                }
                M13Row("clock","上期同期",tail=s.previous.display(),first=peak==null) {
                    v.drill(SliceFilter(SliceKind.PREVIOUS))
                }
                s.largest?.let { M13Row("chart","最大单笔",tail=it.display()) { v.drill(SliceFilter(SliceKind.LARGEST)) } }
                s.mainShift?.let { (name,amount) ->
                    M13Row("layers","分类变化 · $name",tail=M5Format.signedMoney(amount)) {
                        v.drill(SliceFilter(SliceKind.CATEGORY,facets=listOf(Axis.CATEGORY to name)))
                    }
                }
            }
        }
        item {
            M13Group(Modifier.m13LocalChange(s.motionToken("insight-actions"))) {
                M13Row("pie","退款、固定占比及费用",tone=M13Tone.Mint,first=true) { v.push(StatsPane.PARTS) }
                M13Row("wallet","本日预算与还款",tone=M13Tone.Blue) { v.push(StatsPane.PARTS); v.step.expanded=true }
            }
        }
        item {
            StatNote("上期同期　" + s.previousWindow.start + " 至 " + s.cutoff.toLocalDate() +
                if (s.cutoff.toLocalTime()==LocalTime.MAX) "" else " "+s.cutoff.toLocalTime().withNano(0).withSecond(0))
            if (s.total.rows.isNotEmpty() && s.previous.rows.isNotEmpty()) {
                val diff=s.total.amount-s.previous.amount
                StatNote("环比变化 "+m6SignedYuan(diff)+if (s.previous.amount>0) " · "+percent(diff,s.previous.amount) else "")
            }
        }
    }
}

@Composable
private fun StatHead(name:String, amount:Long, detail:String) {
    val c=LocalM5Colors.current
    Column(Modifier.fillMaxWidth().m13Hero().padding(18.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(name,color=c.heroInk,fontWeight=FontWeight.Bold,fontSize=15.sp)
        M13Amount(m6SignedYuan(amount),Modifier.fillMaxWidth(),38f,c.heroInk)
        Text(detail,color=c.heroInk,fontSize=13.sp,fontWeight=FontWeight.Medium)
    }
}

@Composable
private fun Heat(s:Insights,v:StatsView,ui:M5Ui) {
    val c=LocalM5Colors.current
    val w=s.window
    val max=s.cells.maxOf { abs(it.amount) }
    val n=if (w.span==Span.YEAR || w.span==Span.DAY) 4 else 7
    val offset=if (n==7) w.start.dayOfWeek.value-1 else 0
    val live=s.cells.withIndex().filter { it.value.rows.isNotEmpty() }
    val top=live.maxByOrNull { it.value.amount }
    val page=v.step
    val scale=androidx.compose.ui.platform.LocalDensity.current.fontScale
    val title=when (w.span) {
        Span.MONTH -> "${w.start.year} 年 ${w.start.monthValue} 月"
        Span.YEAR -> "${w.start.year} 年"
        else -> w.shortRange()
    }
    val palette=listOf(c.softSurface,androidx.compose.ui.graphics.lerp(c.surface,c.glow,.32f),
        androidx.compose.ui.graphics.lerp(c.surface,c.glow,.73f),c.hero,c.brand)
    LazyColumn(state=page.list,contentPadding=PaddingValues(18.dp,6.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(title+" · "+s.metric.title,Modifier.weight(1f),color=c.ink,fontSize=16.sp,fontWeight=FontWeight.Bold)
                M5Link("切换日期范围",{ selectRange(ui,w,s.now.toLocalDate()) { v.heatWindow=it } },icon=null)
            }
            M13Amount(m6SignedYuan(s.total.amount),Modifier.padding(top=5.dp),color=c.ink)
        }
        item {
            M13Group(Modifier.m13LocalChange(s.motionToken("heat-grid"))) {
                if (n==7) Row(Modifier.fillMaxWidth().padding(vertical=10.dp)) {
                    "一二三四五六日".forEach { Box(Modifier.weight(1f),contentAlignment=Alignment.Center) { StatNote(it.toString()) } }
                }
                Column(Modifier.padding(vertical=4.dp)) {
                    repeat((s.cells.size+offset+n-1)/n) { row ->
                        Row(Modifier.fillMaxWidth()) {
                            repeat(n) { col ->
                                val i=row*n+col-offset
                                val bin=s.cells.getOrNull(i)
                                if (bin==null) Spacer(Modifier.weight(1f)) else {
                                    val ratio=abs(bin.amount.toDouble()) / max.coerceAtLeast(1)
                                    val level=when {
                                        bin.rows.isEmpty() -> 0
                                        ratio>=.99 -> 4
                                        ratio>=.5 -> 3
                                        ratio>=.14 -> 2
                                        else -> 1
                                    }
                                    val fg=when (level) { 0 -> c.sub; 4 -> c.onBrand; else -> c.ink }
                                    val num=if (n==7 && w.span==Span.MONTH) bin.label.substringAfter('/') else bin.label
                                    val marker=when {
                                        bin.rows.isEmpty() -> ""
                                        bin.amount<0 -> "−"
                                        bin.amount==0L -> "0"
                                        else -> "•"
                                    }
                                    val cellShape = RoundedCornerShape(11.dp)
                                    Column(Modifier.weight(1f).heightIn(min=48.dp).semantics(mergeDescendants=true) {
                                        contentDescription=bin.label+" "+bin.display()
                                    }.padding(2.dp).clip(cellShape)
                                        .m5Pressable(!bin.future, shape = cellShape) { v.drill(SliceFilter(SliceKind.CELL,i)) }
                                        .background(if (level>0) palette[level] else c.surface).padding(vertical=5.dp),
                                        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                                        Text(num,color=fg,fontSize=if (num.length>3 || scale>1.2f) 12.sp else 14.sp,
                                            lineHeight=18.sp,fontWeight=if (level==0) FontWeight.Normal else FontWeight.Bold)
                                        if (marker.isNotEmpty()) Text(marker,color=fg,fontSize=12.sp,lineHeight=13.sp,fontWeight=FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical=11.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(4.dp,Alignment.End)) {
                    Text("灰字无记录或区间外",color=c.sub,fontSize=12.sp,modifier=Modifier.weight(1f))
                    palette.forEach { Box(Modifier.size(13.dp,10.dp).background(it,RoundedCornerShape(3.dp))) }
                    Text(M5Format.yuan(max),color=c.sub,fontSize=12.sp,modifier=Modifier.widthIn(max=105.dp))
                }
            }
        }
        top?.let { bin -> item {
            M13Group {
                M13Row("trend","最高 · "+bin.value.label,tail=bin.value.display(),first=true) {
                    v.drill(SliceFilter(SliceKind.CELL,bin.index))
                }
            }
        } }
        item {
            M13Group {
                M13Fact(if (page.expanded) "收起明细" else "逐项查看","${live.size} 项",first=true) {
                    page.expanded=!page.expanded
                }
            }
        }
        if (page.expanded) items(live) { (i,b) ->
            M13Group { M13Fact(b.label,b.display(),first=true) { v.drill(SliceFilter(SliceKind.CELL,i)) } }
        }
    }
}

@Composable
private fun Rank(s:Insights,v:StatsView,ui:M5Ui) {
    val c=LocalM5Colors.current
    val ranks=remember(s,v.axis) { s.ranks(v.axis) }
    val max=ranks.maxOfOrNull { abs(it.amount) }?.coerceAtLeast(1) ?: 1L
    val proportional=ranks.all { it.amount>=0L } && s.total.amount>0L
    LazyColumn(state=v.step.list,contentPadding=PaddingValues(18.dp,8.dp)) {
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(s.metric.title+" · "+s.total.rows.size+" 笔",Modifier.weight(1f),
                    color=c.ink,fontWeight=FontWeight.Bold,fontSize=16.sp)
                StatPicker(v.axis.title) { chooseAxis(ui,v.axis) { v.axis=it } }
            }
            StatNote(s.window.range())
            M13Amount(m6SignedYuan(s.total.amount),Modifier.padding(top=6.dp,bottom=12.dp),color=c.ink)
            if (ranks.isEmpty()) M5EmptyState("trend","本期无记录")
        }
        itemsIndexed(ranks,key={ _,bin -> "${v.axis}|${bin.label}" }) { i,bin ->
            val top=if (i==0) 22.dp else 0.dp
            val bottom=if (i==ranks.lastIndex) 22.dp else 0.dp
            val share=(abs(bin.amount.toDouble())/if (proportional) s.total.amount else max).toFloat()
            val rankShape = RoundedCornerShape(top,top,bottom,bottom)
            Column(Modifier.fillMaxWidth().clip(rankShape).background(c.surface)
                .m13LocalChange("rank|${v.axis}|${bin.label}|${bin.amount}|${bin.rows.size}")
                .m5Pressable(shape = rankShape) { v.drill(SliceFilter(facets=listOf(v.axis to bin.label))) }.padding(horizontal=14.dp)) {
                if (i>0) M5Divider()
                Row(Modifier.fillMaxWidth().padding(top=15.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(bin.label,Modifier.weight(1f),color=c.ink,fontSize=15.sp,fontWeight=FontWeight.Bold)
                    Text(bin.display(),color=c.ink,fontSize=15.sp,fontWeight=FontWeight.Bold,modifier=Modifier.widthIn(max=154.dp))
                }
                Row(Modifier.fillMaxWidth().padding(top=8.dp,bottom=15.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(50)).background(c.softSurface)) {
                        val tint=if (bin.amount<0) c.danger else c.brand
                        Box(Modifier.fillMaxHeight().fillMaxWidth(share).clip(RoundedCornerShape(50)).background(
                            if (i==0 && bin.amount>0) Brush.horizontalGradient(listOf(c.hero,c.glow))
                            else Brush.horizontalGradient(listOf(tint,tint))))
                    }
                    StatNote("${bin.rows.size} 笔" + if (proportional) " · " + percent(bin.amount,s.total.amount) else "")
                }
            }
        }
    }
}

@Composable
private fun Parts(s:Insights,v:StatsView,state:DashboardState,ui:M5Ui) {
    val c=LocalM5Colors.current
    val b=state.budget
    val credit=state.credit
    val step=v.step
    LaunchedEffect(step) { if (step.expanded) { step.list.scrollToItem(3); step.expanded=false } }
    LazyColumn(state=v.step.list,contentPadding=PaddingValues(18.dp,8.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item { StatHead("净支出",s.spending.amount,s.window.range()) }
        item {
            M13Group {
                M13Row("shopping","消费原额","${s.gross.rows.size} 笔",M5Format.yuan(s.gross.amount),M13Tone.Mint,
                    first=true,tailColor=c.ink) { v.drill(SliceFilter(SliceKind.GROSS)) }
                M13Row("refund","退款冲减","${s.refunds.rows.size} 笔",m6SignedYuan(s.refunds.amount),M13Tone.Violet,
                    tailColor=c.ink) { v.drill(SliceFilter(SliceKind.REFUNDS)) }
                M13Row("trend","净支出","${s.spending.rows.size} 笔",m6SignedYuan(s.spending.amount),M13Tone.Mint,
                    tailColor=c.ink) { v.drill(SliceFilter(SliceKind.SPENDING)) }
            }
        }
        item {
            M13Section("消费构成")
            M13Group {
                M13Row("house","固定支出","占原额 "+percent(s.fixed.amount,s.gross.amount),M5Format.yuan(s.fixed.amount),
                    M13Tone.Mint,first=true,tailColor=c.ink) { v.drill(SliceFilter(SliceKind.FIXED)) }
                M13Row("credit","信用费用","${s.fees.rows.size} 笔",m6SignedYuan(s.fees.amount),M13Tone.Mint,
                    tailColor=c.ink) { v.drill(SliceFilter(SliceKind.FEES)) }
                if (s.median==null) Text("前 90 天支出不足 10 笔",Modifier.padding(vertical=10.dp),color=c.sub,fontSize=13.sp)
                else M13Row("chart","较大支出 · ${s.unusual.rows.size} 笔",
                    "超过前 90 天单笔中位数 "+Money.format(requireNotNull(s.median))+" 的 3 倍",
                    s.unusual.display()) { v.drill(SliceFilter(SliceKind.UNUSUAL)) }
            }
            Text("含历史导入，转账与还款本金不计入支出。",Modifier.padding(top=10.dp),color=c.sub,fontSize=12.5.sp)
        }
        item {
            M13Group {
                if (b==null || state.budgetSkipped) M13Fact("日额度","尚未设置",first=true)
                else {
                    M13Row("trend","日额度","资金跑道",m6SignedYuan(b.m6ReferenceQuotaCents),
                        M13Tone.Mint,first=true,tailColor=c.ink) { ui.go(M5Route.Runway) }
                    M13Fact("今日承担",m6SignedYuan(b.forward?.charge?.today ?: b.m6TodaySpentCents))
                    M13Fact("今天剩余",m6SignedYuan(b.m6TodayRemainingCents))
                }
                if (credit!=null) {
                    M13Row("credit","信用负债",if (credit.dataComplete) "信用管理" else "资料待补齐",
                        M5Format.yuan(credit.totals.debtCents),M13Tone.Violet) { ui.go(M5Route.Credit) }
                    M13Row("clock","近期应还","还款试算 · ${credit.hDays} 天",
                        M5Format.yuan(credit.totals.qEffCents),M13Tone.Blue) { ui.go(M5Route.RepayTrial) }
                } else M13Fact("信用管理","暂无信用数据") { ui.go(M5Route.Credit) }
            }
        }
    }
}

@Composable
private fun Drill(s:Insights,v:StatsView,ui:M5Ui) {
    val c=LocalM5Colors.current
    val page=v.step
    val filter=page.filter
    val bin=remember(s,filter) { filter.resolve(s) }
    if (bin == null) { StatNote("流水已变更，请返回重选"); return }
    val fmt=remember { DateTimeFormatter.ofPattern("HH:mm") }
    val groups=remember(bin) { bin.rows.groupBy { it.date } }
    val axis=page.axis
    val skip=filter.facets.map { it.first }.toSet()
    val slices=remember(bin,axis) {
        if (axis == null) emptyList() else bin.rows.groupBy { it.label(axis) }.map { (name,rows) ->
            Slice(name,rows,bin.metric)
        }.sortedByDescending { it.amount }
    }
    LazyColumn(state=page.list,contentPadding=PaddingValues(18.dp,8.dp)) {
        item {
            val range=if (filter.kind==SliceKind.PREVIOUS) s.previousWindow.start.toString()+" – "+s.cutoff.toLocalDate() else s.window.range()
            StatHead(bin.label,bin.amount,range+" · "+bin.rows.size+" 笔")
            if (bin.rows.isEmpty()) M5EmptyState("ledger","此范围内没有流水")
            else if (skip.size<Axis.entries.size) Row(Modifier.fillMaxWidth().padding(top=12.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                StatPicker(if (axis==null) "按维度细分" else "按"+axis.title+"细分","filter") {
                    chooseAxis(ui,axis,skip) { page.axis=it }
                }
                if (axis!=null) M5Link("按日期",{ page.axis=null },icon=null)
            }
        }
        if (axis!=null) items(slices,key={ "${filter.facets}|${axis}|${it.label}" }) { part ->
            M13Group(Modifier.padding(top=8.dp)
                .m13LocalChange("drill|${filter.facets}|${axis}|${part.label}|${part.amount}|${part.rows.size}")) {
                M13Fact(part.label,part.display(),"${part.rows.size} 笔",true) {
                    v.drill(filter.copy(facets=filter.facets+(axis to part.label)))
                }
            }
        } else groups.forEach { (date,rows) ->
            item {
                Row(Modifier.fillMaxWidth().padding(vertical=9.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(date.toString(),Modifier.weight(1f),color=c.ink,fontSize=15.sp,fontWeight=FontWeight.Bold)
                    StatNote("${rows.size} 笔")
                }
            }
            itemsIndexed(rows,key={ _,f -> f.tx.id }) { i,f ->
                val top=if (i==0) 22.dp else 0.dp
                val bottom=if (i==rows.lastIndex) 22.dp else 0.dp
                val txShape = RoundedCornerShape(top,top,bottom,bottom)
                Column(Modifier.fillMaxWidth().clip(txShape).background(c.surface)
                    .m13LocalChange("tx|${filter.facets}|${f.tx.id}|${f.tx.amountCents}|${f.tx.status}")
                    .m5Pressable(shape = txShape) { ui.go(M5Route.TxDetail(f.tx.id)) }.padding(horizontal=14.dp)) {
                    if (i>0) M5Divider(Modifier.padding(start=48.dp))
                    Row(Modifier.fillMaxWidth().heightIn(min=62.dp).padding(vertical=9.dp),
                        horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                        M5CatIcon(if (f.store in setOf("水电","房租")) f.store else f.category,f.tx.type,37.dp)
                        Column(Modifier.weight(1f)) {
                            Text(if (f.store=="未知商户") f.category else f.store,color=c.ink,fontWeight=FontWeight.Bold,
                                fontSize=15.sp,lineHeight=21.sp)
                            Text(listOf(f.time.format(fmt),f.account.substringBefore(" · #"),
                                if (f.fixed && !f.refund && !f.income) "固定支出" else m5TypeShort(f.tx.type)).joinToString(" · "),
                                color=c.sub,fontSize=12.sp,lineHeight=18.sp)
                        }
                        Text(M5Format.txSigned(f.tx.type,f.tx.amountCents),Modifier.widthIn(max=145.dp),
                            color=if (f.income || f.refund) c.positive else c.ink,fontSize=15.sp,
                            lineHeight=20.sp,fontWeight=FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
internal fun StatsScreen(state:DashboardState,ui:M5Ui,v:StatsView) {
    val c=LocalM5Colors.current
    val focusManager = LocalFocusManager.current
    val step=v.step
    val main=step.pane==StatsPane.MAIN
    Column(Modifier.fillMaxSize().background(c.bg)) {
        M5FixedTopBar(step.pane.title,ui.back) {
            if (main || v.privateMode) M5Link(if (v.privateMode) "显示" else "隐藏",{ v.privateMode=!v.privateMode },icon=null)
        }
        if (v.privateMode) {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                M5EmptyState("shield","统计已隐藏")
                M5Button("显示金额",{ v.privateMode=false })
            }
            return@Column
        }
        val w=v.heatWindow ?: v.window
        val m=v.metric
        val parts=v.parts
        val zone=ZoneId.systemDefault()
        // Keep the previous result while a new range/metric is calculated. This lets
        // m13LocalChange animate the changed chart/grid in place instead of remounting
        // the whole statistics page on every filter tap.
        val query = remember(state.loadedAt,w,m,parts,zone.id) {
            StatsQueryKey.create(state.loadedAt,w,m,parts,zone)
        }
        var computation by remember { mutableStateOf<StatsComputation?>(null) }
        LaunchedEffect(query) {
            val now=System.currentTimeMillis()
            val value=withContext(Dispatchers.Default) {
                try {
                    Result.success(Insights(w,m,state.insightFacts(now,zone),LocalDateTime.ofInstant(Instant.ofEpochMilli(now),zone),parts))
                } catch (e: ArithmeticException) { Result.failure(e) }
            }
            computation=StatsComputation(query,value)
        }
        val result = computation?.value
        val s=result?.getOrNull()
        val current = computation?.query == query
        LaunchedEffect(current) {
            if (!current) focusManager.clearFocus(force = true)
        }
            if (result==null || (s==null && !current)) Spacer(Modifier.fillMaxSize())
            else if (s==null) Column(Modifier.padding(18.dp)) {
                StatNote("合计超出可显示范围，请缩小日期范围")
                StatPicker(w.span.title,"calendar") {
                    selectRange(ui,w,LocalDate.now()) { if (v.heatWindow!=null) v.heatWindow=it else v.window=it }
                }
            } else {
                Box(Modifier.weight(1f).pageEntry("stats/"+v.steps.size, v.direction, false)) {
                    Box(Modifier.fillMaxSize()) {
                        // The old result remains visible while the worker computes,
                        // but it must be absent from accessibility and keyboard focus.
                        val staleContent = if (!current) Modifier
                            .clearAndSetSemantics { }
                            .focusProperties { canFocus = false }
                        else Modifier
                        Box(Modifier.fillMaxSize().then(staleContent)) {
                        when (step.pane) {
                            StatsPane.MAIN -> Overview(s,v,ui)
                            StatsPane.HEAT -> Heat(s,v,ui)
                            StatsPane.RANK -> Rank(s,v,ui)
                            StatsPane.PARTS -> Parts(s,v,state,ui)
                            StatsPane.ROWS -> Drill(s,v,ui)
                        }
                        }
                        if (!current) {
                            // Keep the previous result visible while recalculating, but
                            // consume all touches so a stale row cannot open the wrong
                            // transaction or drill into the old date range.
                            Box(Modifier.fillMaxSize().pointerInput(query) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        event.changes.forEach { if (it.pressed) it.consume() }
                                    }
                                }
                            })
                        }
                    }
                }
                M13Footer {
                    when (step.pane) {
                        StatsPane.MAIN,StatsPane.HEAT -> M13FooterAction("查看流水", enabled=current) { v.drill() }
                        StatsPane.PARTS -> M13FooterAction("查看预算", enabled=current) { ui.switchTab(2) }
                        else -> M13FooterAction("返回统计", enabled=current) { v.home() }
                    }
                }
            }
    }
}
