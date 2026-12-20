package com.monertia.app.ui.m5

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterIsInstance

internal val pressEase = CubicBezierEasing(.25f, .1f, .25f, 1f)
internal val pageEase = CubicBezierEasing(.2f, 0f, 0f, 1f)
private val outEase = CubicBezierEasing(0f, 0f, .58f, 1f)

internal enum class PressTarget(val scale: Float, val millis: Int) {
    CONTROL(.982f, 115), ADD(.97f, 180), TOOL_ICON(.93f, 140)
}

internal fun PressTarget.pressScale(mode: M5Motion, progress: Float) =
    if (mode == M5Motion.FULL) 1f - (1f - scale) * progress else 1f

internal fun computePressOutline(
    shape: Shape, size: Size, layoutDirection: LayoutDirection, density: Density
): Outline = shape.createOutline(size, layoutDirection, density)

// A scrollable parent can deliver Press and Release together. Keep the impulse
// on successful taps only. Neither the animation nor its cancellation runs a click.
@Composable
internal fun Modifier.m5PressFeedback(
    source: InteractionSource,
    enabled: Boolean,
    target: PressTarget = PressTarget.CONTROL,
    shape: Shape
): Modifier {
    val mode = LocalM5ControlMotion.current
    if (!enabled || mode == M5Motion.STATIC || (target == PressTarget.TOOL_ICON && mode != M5Motion.FULL)) return this
    val tint = LocalM5Colors.current.ink
    val amount = remember(source, mode) { Animatable(0f) }
    LaunchedEffect(source, mode, target) {
        // Always start from rest so no stale tint/scale survives recomposition or cancellation.
        amount.snapTo(0f)
        // Keep the press responsive. The impulse is tied to the control type,
        // and a quick tap must not wait for a decorative release effect.
        val spec = tween<Float>(target.millis, easing = pressEase)
        var active: PressInteraction.Press? = null
        source.interactions.filterIsInstance<PressInteraction>().collectLatest { event ->
            when (event) {
                is PressInteraction.Press -> {
                    active = event
                    amount.animateTo(if (mode == M5Motion.FULL) 1f else 0f, spec)
                }
                is PressInteraction.Release -> {
                    if (event.press !== active) return@collectLatest
                    active = null
                    if (amount.value < .72f) amount.snapTo(.72f)
                    amount.animateTo(0f, spec)
                }
                is PressInteraction.Cancel -> {
                    active = null
                    amount.animateTo(0f, spec)
                }
            }
        }
    }
    return graphicsLayer {
        scaleX = target.pressScale(mode, amount.value)
        scaleY = scaleX
        if (target == PressTarget.TOOL_ICON) translationY = 1.dp.toPx() * amount.value
    }.drawWithContent {
        drawContent()
        if (amount.value > 0f && target != PressTarget.TOOL_ICON && size.width > 0f && size.height > 0f) {
            val outline = computePressOutline(shape, size, layoutDirection, this)
            drawOutline(outline = outline, color = tint, alpha = .075f * amount.value)
        }
    }
}

@Composable
internal fun Modifier.m13DockPress(onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    return clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
        .m5PressFeedback(source, true, PressTarget.ADD, CircleShape)
}

internal fun localChangeDuration(mode: M5Motion, bounce: Boolean) = when (mode) {
    M5Motion.STATIC -> 0
    M5Motion.SIMPLE -> if (bounce) 140 else 110
    M5Motion.FULL -> if (bounce) 245 else 170
}

// Keep the original subtree and scroll position. Only user-driven changes to
// the displayed slice trigger motion, including rapid successive selections.
@Composable
internal fun Modifier.m13LocalChange(token: Any?, bounce: Boolean = false): Modifier {
    val mode = LocalM5ControlMotion.current
    if (mode == M5Motion.STATIC) return this
    val progress = remember(mode) { Animatable(1f) }
    val last = remember(mode) { arrayOf(token) }
    LaunchedEffect(token, mode) {
        if (last[0] == token) return@LaunchedEffect
        last[0] = token
        progress.snapTo(0f)
        progress.animateTo(1f, tween(localChangeDuration(mode, bounce),
            easing = if (bounce) outEase else pageEase))
    }
    return graphicsLayer {
        val f = progress.value
        if (mode == M5Motion.SIMPLE) {
            alpha = 1f - (if (bounce) .26f else .30f) * (1f - f)
        } else if (bounce) {
            val a = (f / .64f).coerceAtMost(1f)
            val b = ((f - .64f) / .36f).coerceIn(0f, 1f)
            translationY = (4f - 4.5f * a + .5f * b).dp.toPx()
            scaleX = .99f + .012f * a - .002f * b
            scaleY = scaleX
            alpha = .75f + .25f * a
        } else {
            alpha = .64f + .36f * f
            translationY = 5.dp.toPx() * (1f - f)
        }
    }
}
