package com.monertia.app.ui.m5

import androidx.compose.runtime.State
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.monertia.app.ui.m5.theme.M5Motion

/** Geometry for the quick-entry reveal. Values are in the root drawing coordinate space. */
internal data class M13QuickRevealGeometry(
    val bounds: Rect,
    val radius: Float,
    val bottomRadius: Float = radius
)

/**
 * Interpolate the prototype's bottom-add-button reveal into the full sheet.
 * At zero progress this is a circular 47dp source, then it expands to the whole
 * sheet while retaining the sheet's 27dp top corners.
 */
internal fun m13QuickRevealGeometry(
    size: Size,
    origin: Offset?,
    progress: Float,
    sourceRadius: Float = 23.5f,
    finalRadius: Float = 27f
): M13QuickRevealGeometry? {
    if (origin == null) return null
    val f = progress.coerceIn(0f, 1f)
    val start = Rect(
        left = origin.x - sourceRadius,
        top = origin.y - sourceRadius,
        right = origin.x + sourceRadius,
        bottom = origin.y + sourceRadius
    )
    val end = Rect(0f, 0f, size.width, size.height)
    fun lerp(a: Float, b: Float) = a + (b - a) * f
    val bounds = Rect(lerp(start.left, end.left), lerp(start.top, end.top),
        lerp(start.right, end.right), lerp(start.bottom, end.bottom))
    return M13QuickRevealGeometry(bounds, lerp(sourceRadius, finalRadius), lerp(sourceRadius, 0f))
}

internal fun M13QuickRevealGeometry.path(): Path = Path().apply {
    // The source is circular, while the final quick-entry sheet remains flush
    // with the navigation area. Only its top corners retain the sheet radius.
    val maxX = bounds.width / 2f
    val maxY = bounds.height / 2f
    val top = radius.coerceIn(0f, minOf(maxX, maxY))
    val bottom = bottomRadius.coerceIn(0f, minOf(maxX, maxY))
    moveTo(bounds.left + top, bounds.top)
    lineTo(bounds.right - top, bounds.top)
    quadraticBezierTo(bounds.right, bounds.top, bounds.right, bounds.top + top)
    lineTo(bounds.right, bounds.bottom - bottom)
    quadraticBezierTo(bounds.right, bounds.bottom, bounds.right - bottom, bounds.bottom)
    lineTo(bounds.left + bottom, bounds.bottom)
    quadraticBezierTo(bounds.left, bounds.bottom, bounds.left, bounds.bottom - bottom)
    lineTo(bounds.left, bounds.top + top)
    quadraticBezierTo(bounds.left, bounds.top, bounds.left + top, bounds.top)
    close()
}

/**
 * Full motion uses the add-button source point. SIMPLE intentionally falls back
 * to a short fade, while STATIC has no transition at all. This mirrors the
 * prototype's reduced-motion behavior and keeps the editor path source-free.
 */
@Composable
internal fun Modifier.m13QuickReveal(
    mode: M5Motion,
    progress: State<Float>,
    revealOriginInRoot: Offset?
): Modifier {
    val density = LocalDensity.current
    val sourceRadius = with(density) { 23.5f.dp.toPx() }
    val finalRadius = with(density) { 27f.dp.toPx() }
    return when {
        mode == M5Motion.STATIC -> this
        mode == M5Motion.SIMPLE || revealOriginInRoot == null ->
            graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) }
        else -> drawWithContent {
            val geometry = m13QuickRevealGeometry(
                size, revealOriginInRoot, progress.value, sourceRadius, finalRadius
            )
            if (geometry == null || progress.value >= 0.999f) {
                drawContent()
            } else {
                clipPath(geometry.path()) { this@drawWithContent.drawContent() }
            }
        }
    }
}
