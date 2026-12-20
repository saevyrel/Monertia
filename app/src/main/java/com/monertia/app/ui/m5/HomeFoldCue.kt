package com.monertia.app.ui.m5

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.delay

private fun glow(left: Float, right: Float) = Brush.horizontalGradient(
    listOf(Color.White.copy(alpha = 0f), Color.White, Color.White.copy(alpha = 0f)), left, right
)

// The rim lives above the navigation bar or just under the amount. The full
// background stays pinned underneath it, so a strong drag never exposes a gap.
private fun DrawScope.drawRim(pull: HomePull, bottom: Boolean, ink: Color) {
    val w = size.width
    if (w <= 0f) return
    val base = size.height + if (bottom) 0f else 3.dp.toPx()
    // The prototype uses a 74% wide top arc capped at 270dp. Keep the same
    // proportions on narrow screens so the ends do not drift under the labels.
    val half = if (bottom) w / 2f else minOf(w * .37f, 135.dp.toPx())
    val inset = minOf(w / 2f, 45.dp.toPx())
    val mid = (w * pull.touchX).coerceIn(inset, w - inset)
    val x = if (bottom) mid else mid.coerceIn(half, w - half)
    val left = if (bottom) 0f else x - half
    val right = if (bottom) w else x + half
    val resistance = if (!bottom && pull.folding) pull.fraction else pull.resistance
    val peak = base - (if (bottom) 23.dp else 14.dp).toPx() * resistance
    val light = glow(left, right)
    val rim = Path().apply {
        moveTo(left, base)
        cubicTo(left + (x - left) * .6f, base, x - (x - left) * .54f, peak, x, peak)
        cubicTo(x + (x - left) * .54f, peak, right - (right - x) * .6f, base, right, base)
    }
    drawPath(rim, light, style = Stroke(3.dp.toPx()))
    val edge = base + (if (bottom) 4.dp else 3.dp).toPx()
    rim.lineTo(right, edge)
    rim.lineTo(left, edge)
    rim.close()
    drawPath(rim, light, alpha = .46f)
    if (!bottom || (!pull.armed && !pull.ready)) {
        val arrowInset = minOf(w / 2f, 65.dp.toPx())
        val tx = mid.coerceIn(arrowInset, w - arrowInset)
        val tip = Offset(tx, peak - 1.dp.toPx())
        for (side in listOf(-6f, 6f)) {
            drawLine(ink, tip, tip + Offset(side.dp.toPx(), 4.dp.toPx()),
                strokeWidth = 2.2.dp.toPx(), cap = StrokeCap.Round, alpha = .85f)
        }
    }
}

@Composable
internal fun Modifier.amountLight(pull: HomePull): Modifier {
    val ink = LocalM5Colors.current.heroInk
    return drawBehind {
        val p = pull.glint
        if (p > 0f && size.width > 0f) {
            val t = (p / .35f).coerceAtMost(1f)
            val fade = ((p - .35f) / .65f).coerceAtLeast(0f)
            val half = size.width * .36f * (.12f + .43f * t + .45f * fade)
            val center = size.width * .64f
            val start = Offset(center - half, size.height - 1.5.dp.toPx())
            val end = start.copy(x = center + half)
            drawLine(glow(start.x, end.x), start, end, strokeWidth = 3.dp.toPx(),
                alpha = .95f * t * (1f - fade), cap = StrokeCap.Round)
        }
        if (pull.folding && !pull.foldingFromBottom && size.width > 0f) {
            val phase = (1f - pull.fraction).coerceIn(0f, 1f)
            val half = size.width * (.10f + .28f * phase)
            val center = size.width * (.18f + .64f * phase)
            val start = Offset(center - half, size.height - 1.5.dp.toPx())
            val end = start.copy(x = center + half)
            drawLine(glow(start.x, end.x), start, end, strokeWidth = 3.dp.toPx(),
                alpha = .78f * (1f - phase * .45f), cap = StrokeCap.Round)
        }
        if (pull.hold || (pull.folding && !pull.foldingFromBottom)) drawRim(pull, bottom = false, ink)
    }
}

@Composable
private fun Hint(label: String, modifier: Modifier) {
    val c = LocalM5Colors.current
    AnimatedVisibility(label.isNotEmpty(), modifier = modifier,
        enter = fadeIn(tween(100)) + scaleIn(tween(140), initialScale = .92f),
        exit = fadeOut(tween(90)) + scaleOut(tween(90), targetScale = .95f)
    ) {
        var last by remember { mutableStateOf(label) }
        if (label.isNotEmpty()) SideEffect { last = label }
        Text(label.ifEmpty { last }, color = c.ink, fontSize = 13.sp, lineHeight = 18.sp,
            maxLines = 1, fontWeight = FontWeight.SemiBold, modifier = Modifier
                .background(c.surface.copy(alpha = .94f), CircleShape)
                .padding(horizontal = 8.dp, vertical = 4.dp))
    }
}

@Composable
internal fun BoxScope.FoldCue(pull: HomePull, bottom: Boolean = false) {
    if (!pull.pinned) return
    val c = LocalM5Colors.current
    if (bottom) {
        // Same 70dp dock and compact margins as M5BottomNav, with a 5dp clearance.
        val offset = if (m13CompactViewport()) 81.dp else 90.dp
        Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = offset)
            .fillMaxWidth().heightIn(min = 36.dp), contentAlignment = Alignment.BottomCenter) {
            if (pull.bottomDrag || pull.armed) {
                Canvas(Modifier.fillMaxWidth().height(36.dp)) { drawRim(pull, bottom = true, c.heroInk) }
            }
            Hint(when {
                pull.bottomDrag && pull.ready -> "松手收起"
                pull.armed -> "再上推一次"
                else -> ""
            }, Modifier.padding(bottom = 4.dp))
        }
        return
    }

    AnimatedVisibility(
        visible = pull.showButton,
        modifier = Modifier.align(Alignment.Center),
        enter = fadeIn(tween(120)) + scaleIn(tween(180), initialScale = .88f),
        exit = fadeOut(tween(100)) + scaleOut(tween(100), targetScale = .94f)
    ) {
        var focused by remember { mutableStateOf(false) }
        val accessibility = LocalAccessibilityManager.current
        LaunchedEffect(focused) {
            if (!focused) {
                delay(accessibility?.calculateRecommendedTimeoutMillis(3000L, true, true, true) ?: 3000L)
                pull.showButton = false
            }
        }
        Box(Modifier.align(Alignment.Center).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "收起首页渐变" }
            .shadow(3.dp, CircleShape).clip(CircleShape).background(c.surface, CircleShape)
            .m5Pressable(role = Role.Button, shape = CircleShape) { pull.fold() }
            .padding(horizontal = 15.dp), contentAlignment = Alignment.Center) {
            Text("收起", color = c.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
        }
    }
    if (!pull.showButton) {
        Hint(when {
            !pull.teach -> ""
            pull.ready -> "松手收起"
            else -> "向上推"
        }, Modifier.align(Alignment.Center))
    }
}
