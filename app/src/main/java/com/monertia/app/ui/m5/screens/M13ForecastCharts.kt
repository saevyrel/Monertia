package com.monertia.app.ui.m5.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.*
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.math.ceil

@Composable
internal fun HorizonLabels(start: String, end: String, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(start, Modifier.weight(1f), color = c.sub, fontSize = 13.sp, lineHeight = 19.sp)
        Text(end, Modifier.weight(1f), textAlign = TextAlign.End, color = c.sub, fontSize = 13.sp, lineHeight = 19.sp)
    }
}

@Composable
internal fun HorizonDays(title: String, note: String? = null) {
    val c = LocalM5Colors.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stack = maxWidth.value / LocalDensity.current.fontScale < 272f || title.length > 8
        @Composable fun chip() {
            if (note != null) Text(note, Modifier.clip(RoundedCornerShape(16.dp))
                .background(c.softSurface).padding(horizontal = 11.dp, vertical = 6.dp),
                color = c.brand, fontSize = 13.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold)
        }
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, color = c.brand, fontSize = 34.sp, lineHeight = 44.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = (-1).sp, modifier = Modifier.weight(1f))
                if (!stack) chip()
            }
            if (stack) chip()
        }
    }
}

/** Projection in days only. Markers are dates, never a second debit. */
@Composable
internal fun RunwayChart(
    funds: Long, baseline: Long, daily: Long, cycleDays: Int, dueDays: List<Int>,
    duration: Int, today: Long
) {
    val c = LocalM5Colors.current
    if (funds <= 0 || baseline <= 0 || daily <= 0) return
    val slow = when {
        baseline > 3000 -> baseline - 3000
        baseline > 2000 -> baseline - 2000
        else -> baseline
    }
    val limit = maxOf(1, cycleDays, ceil(funds.toDouble() / slow).toInt()).coerceAtMost(36500)
    val mode = rememberM6MotionEnv().activeMode()
    val endPoint by animateFloatAsState(
        targetValue = (funds.toDouble() / daily / limit).toFloat().coerceIn(0f, 1f),
        animationSpec = tween(when (mode) { M5Motion.STATIC -> 0; M5Motion.SIMPLE -> 125; else -> 285 }),
        label = "runwayDuration"
    )
    val due = dueDays.filter { it in 1..limit }.distinct()
    val markers = due.joinToString("、") { M5Format.shortDate(today + it - 1) }
    val description = "每日 ${M5Format.yuan(daily)}，预计可用 $duration 天，周期剩余 $cycleDays 天。" +
        if (markers.isEmpty()) "" else "还款日 $markers。"
    Canvas(Modifier.fillMaxWidth().aspectRatio(320f / 125f).semantics { contentDescription = description }) {
        val unit = size.width / 320f
        val left = 8 * unit
        val w = 304 * unit
        val top = 14 * unit
        val bottom = 106 * unit
        fun x(fraction: Float) = left + fraction.coerceIn(0f, 1f) * w
        val start = Offset(left, top)
        val end = Offset(x(endPoint), bottom)
        val grid = PathEffect.dashPathEffect(floatArrayOf(2 * unit, 3 * unit))
        listOf(14,60,106).forEach { y ->
            drawLine(c.line, Offset(left, y * unit), Offset(x(1f), y * unit), unit)
        }
        drawPath(Path().apply {
            moveTo(start.x, start.y)
            lineTo(end.x, end.y)
            lineTo(left, bottom)
            close()
        }, Brush.verticalGradient(listOf(c.glow.copy(alpha = .68f), c.glow.copy(alpha = .04f)), top, bottom))
        drawLine(c.muted, start, Offset(x((funds.toDouble() / baseline / limit).toFloat()), bottom),
            1.4f * unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4 * unit, 4 * unit)))
        val axis = x(cycleDays.toFloat() / limit)
        drawLine(c.muted, Offset(axis, 6 * unit), Offset(axis, 112 * unit), unit, pathEffect = grid)
        drawLine(c.brand, start, end, 3 * unit, StrokeCap.Round)
        due.forEach { d ->
            val fraction = d.toFloat() / limit
            val pos = x(fraction)
            val y = top + (bottom - top) * (fraction / endPoint.coerceAtLeast(.000001f)).coerceAtMost(1f)
            drawLine(c.muted, Offset(pos, y), Offset(pos, 110 * unit), unit, pathEffect = grid)
            drawRoundRect(c.accent, Offset(pos - 3 * unit, 113 * unit), Size(6 * unit, 6 * unit), CornerRadius(unit))
        }
        drawCircle(c.brand, 4 * unit, start)
        drawCircle(c.brand, 6.5f * unit, end)
        drawCircle(c.surface, 3.5f * unit, end)
    }
}

@Composable
internal fun ObservedCash(values: List<Long>, today: Long) {
    val c = LocalM5Colors.current
    if (values.isEmpty()) return
    val max = values.maxOf { it.toBigInteger().abs() }.coerceAtLeast(java.math.BigInteger.ONE).toDouble()
    val scale = LocalDensity.current.fontScale
    val cells = values.map { BigDecimal.valueOf(it, 2).stripTrailingZeros().toPlainString().replace('-', '−') }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        val enough = maxWidth.value / values.size / scale >= maxOf(30f, cells.maxOf { it.length } * 6.8f)
        if (!enough) {
            Column {
                values.forEachIndexed { i, n ->
                    M13Fact(M5Format.shortDate(today - values.lastIndex + i), M5Format.signedMoney(n),
                        first = i == 0, minHeight = 38.dp)
                }
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            values.forEachIndexed { i, amount ->
                val height = (48 * kotlin.math.abs(amount.toDouble()) / max).toFloat().coerceAtLeast(2f)
                val date = LocalDate.ofEpochDay(today - values.lastIndex + i)
                val paint = if (amount < 0L) c.positive else if (amount == 0L) c.glow else c.brand
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(cells[i], color = if (amount < 0) c.positive else c.ink,
                        fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold)
                    Box(Modifier.width(17.dp).height(height.dp).clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp))
                        .background(paint))
                    Text("${date.dayOfMonth}日", color = c.sub, fontSize = 12.sp, lineHeight = 17.sp)
                }
            }
        }
    }
}
