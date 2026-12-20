package com.monertia.app.ui.m5

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion

internal fun M6MotionEnv.activeMode() = if (animate) effective else M5Motion.STATIC

internal fun M5Motion.entryDuration(closing: Boolean) = when (this) {
    M5Motion.FULL -> if (closing) 270 else 375
    M5Motion.SIMPLE -> 145
    M5Motion.STATIC -> 0
}

// The two pairs of destinations share the space around the fixed 56dp add button.
internal fun tabCenter(tab: Int, width: Float, centerWidth: Float): Float =
    (width - centerWidth) * (tab + .5f) / 4f + if (tab >= 2) centerWidth else 0f

@Composable
internal fun Modifier.slidingSelection(tab: Int, mode: M5Motion): Modifier {
    if (mode != M5Motion.FULL) return this
    val position by animateFloatAsState(tab.toFloat(), tween(260), label = "navigation")
    val color = LocalM5Colors.current.softSurface
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return drawBehind {
        val n = position.toInt().coerceIn(0, 3)
        val left = tabCenter(n, size.width, 56.dp.toPx())
        val right = tabCenter(minOf(n + 1, 3), size.width, 56.dp.toPx())
        val x = left + (right - left) * (position - n)
        val width = (size.width - 56.dp.toPx()) / 4f
        val height = 58.dp.toPx()
        drawRoundRect(color, Offset((if (rtl) size.width-x else x) - width/2, (size.height - height)/2),
            Size(width, height), CornerRadius(24.dp.toPx()))
    }
}

@Composable
internal fun entryProgress(mode: M5Motion, closing: Boolean, finish: () -> Unit): State<Float> {
    val value = remember { Animatable(if (mode == M5Motion.STATIC) 1f else 0f) }
    val complete by rememberUpdatedState(finish)
    LaunchedEffect(mode, closing) {
        val target = if (closing) 0f else 1f
        val duration = mode.entryDuration(closing)
        if (duration == 0) value.snapTo(target)
        else value.animateTo(target, tween(duration, easing = FastOutSlowInEasing))
        if (closing) complete()
    }
    return value.asState()
}

// Reveal the existing form without relayout or scaling its text and keyboard.
internal fun Modifier.quickEntryEntrance(mode: M5Motion, progress: State<Float>, bottomInset: Float): Modifier =
    when (mode) {
        M5Motion.STATIC -> this
        M5Motion.SIMPLE -> graphicsLayer { alpha = progress.value }
        M5Motion.FULL -> drawWithContent {
            val f = progress.value
            if (f >= 1f) drawContent()
            else {
                val radius = 28.dp.toPx()
                val center = size.height - bottomInset - 40.dp.toPx()
                val dx = (size.width / 2 - radius) * (1-f)
                val rect = Rect(dx, (center - radius)*(1-f), size.width-dx,
                    (center+radius)*(1-f) + size.height*f)
                val path = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(radius))) }
                clipPath(path) { this@drawWithContent.drawContent() }
            }
        }
    }

@Composable
internal fun SuccessTick(color: Color) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, tween(300)) }
    Canvas(Modifier.size(18.dp)) {
        val start = Offset(size.width*.12f, size.height*.51f)
        val mid = Offset(size.width*.39f, size.height*.78f)
        val end = Offset(size.width*.9f, size.height*.22f)
        val f = progress.value
        drawLine(color, start, start+(mid-start)*(f*3).coerceAtMost(1f), 2.dp.toPx(), StrokeCap.Round)
        if (f > 1f/3) drawLine(color, mid, mid+(end-mid)*((f*3-1)/2), 2.dp.toPx(), StrokeCap.Round)
    }
}
