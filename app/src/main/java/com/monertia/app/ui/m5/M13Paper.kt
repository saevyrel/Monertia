package com.monertia.app.ui.m5

import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.layout
import com.monertia.app.ui.m5.theme.LocalM5Colors

internal val LocalM13CardPad = compositionLocalOf { 0.dp }

/**
 * Expands a row's press surface to the card edges while keeping inner content
 * aligned with the card's horizontal padding (0px resting layout shift).
 */
internal fun Modifier.m13FullBleed(horizontal: Dp): Modifier = if (horizontal <= 0.dp) this else layout { measurable, constraints ->
    val extra = horizontal.roundToPx()
    val childConstraints = constraints.copy(
        minWidth = constraints.minWidth + extra * 2,
        maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + extra * 2 else androidx.compose.ui.unit.Constraints.Infinity
    )
    val placeable = measurable.measure(childConstraints)
    layout((placeable.width - extra * 2).coerceAtLeast(0), placeable.height) {
        placeable.place(-extra, 0)
    }
}

internal object M13Style {
    val paper = RoundedCornerShape(22.dp)
    val field = RoundedCornerShape(14.dp)
    val gutter = 18.dp
    val gap = 12.dp
}

@Composable
internal fun Modifier.m13Paper(glow: Boolean = true): Modifier {
    val c = LocalM5Colors.current
    val shape = M13Style.paper
    return clip(shape).background(c.surface).drawBehind {
        if (glow && size.height > 0 && size.width > 0) {
            val center = Offset(size.width * .90f, 0f)
            val radius = size.width * .75f
            val mist = c.glow.copy(alpha = if (c.dark) .16f else .24f)
            withTransform({ scale(1f, size.height * .72f / radius, center) }) {
                drawCircle(Brush.radialGradient(listOf(mist, mist.copy(alpha = 0f)), center, radius), radius, center)
            }
        }
    }.then(if (c.dark) Modifier.border(1.dp, c.line.copy(alpha=.38f),shape) else Modifier)
}

@Composable
internal fun M13Panel(modifier: Modifier = Modifier, glow: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val pad = 16.dp
    Column(modifier.fillMaxWidth().padding(bottom=M13Style.gap).m13Paper(glow)
        .padding(horizontal=pad,vertical=9.dp)) {
        CompositionLocalProvider(LocalM13CardPad provides pad) { content() }
    }
}

@Composable
internal fun M13Metric(label: String, value: String, caption: String, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    Column(modifier.fillMaxWidth().padding(bottom=12.dp).m13Paper().padding(18.dp)) {
        Text(label,color=c.sub,fontSize=13.sp,fontWeight=FontWeight.Medium)
        Text(value, style=androidx.compose.ui.text.TextStyle(fontFeatureSettings="tnum"),
            color=c.brand,fontSize=if(value.length>14) 23.sp else 30.sp,fontWeight=FontWeight.Bold,
            modifier=Modifier.padding(vertical=6.dp))
        if (caption.isNotBlank()) Text(caption,color=c.sub,fontSize=12.sp,lineHeight=18.sp)
    }
}

// The prototype uses a 244 × 168 drawing with xMaxYMid slice. The two hero
// layouts share its paths but have different placement and rotation.
private object FoldArtwork {
    private fun path(data: String) = PathParser().parsePathString(data).toPath()
    val back = path("M-5 153 C66 149 71 14 145 18 C192 21 194 119 259 49 L264 167 H-5Z")
    val inner = path("M70 135 C137 116 106 -5 161 23 C195 44 187 112 262 28 L252 177 H64Z")
    val front = path("M55 180 C160 180 174 -11 274 -36 L273 195Z")
    val trim = path("M57 177 C162 177 174 -11 274 -36 M-5 153 C66 149 71 14 145 18 C192 21 194 119 259 49")
    val tip = path("M92 188 C174 167 206 17 273 15 L275 193Z")
    val lines = path("M108 186 Q186 156 242 57 M121 188 Q199 158 255 59 M135 190 Q213 160 269 61")
}

// SVG gradients are projected in normalized objectBoundingBox coordinates. Applying
// the rectangle scale to both endpoints directly rotates the gradient on wide paths.
private fun Rect.svgGradient(x: Float, y: Float, endX: Float, endY: Float, vararg stops: Pair<Float, Color>): Brush {
    val start = Offset(left + width * x, top + height * y)
    val axis = Offset(endX - x, endY - y)
    val normal = Offset(axis.x / width, axis.y / height)
    val end = start + normal * (axis.getDistanceSquared() / normal.getDistanceSquared())
    return Brush.linearGradient(*stops, start = start, end = end)
}

@Composable
internal fun Modifier.m13Hero(plan: Boolean = false, strength: Float = 1f): Modifier {
    val c = LocalM5Colors.current
    val a = c.soft
    val b = c.hero
    val g = c.glow
    val opacity = strength * if (LocalDensity.current.fontScale > 1.18f) .46f else 1f
    return clip(RoundedCornerShape(25.dp)).drawWithCache {
        val w = size.width
        val h = size.height
        val center = Offset(w / 2, h / 2)
        val length = w * .81915f + h * .57358f
        val delta = Offset(length * .40958f, length * .28679f)
        val base = Brush.linearGradient(0f to a, .43f to lerp(a,b,.44f), 1f to g,
            start = center - delta, end = center + delta)
        val veil = Brush.linearGradient(listOf(a,a.copy(alpha=0f)), Offset.Zero, Offset(w*.73f,h*.035f))
        val artWidth = w * if (plan) .71f else .66f
        val artHeight = h * 1.26f
        val factor = maxOf(artWidth / 244f, artHeight / 168f)
        val right = w * if (plan) 1.12f else 1.10f
        val top = h * if (plan) -.21f else -.10f
        val white = Color.White
        fun trim(start: Float, end: Float) = Brush.horizontalGradient(
            0f to white.copy(alpha=0f), .68f to white.copy(alpha=.84f), 1f to white.copy(alpha=.23f),
            startX=start, endX=end)
        val edge = trim(-5f, 274f)
        val linesBrush = trim(108f, 269f)
        // Tight Bézier bounds, excluding control points outside the painted paths.
        fun under(box: Rect) = box.svgGradient(.13f, .85f, .92f, .16f,
            0f to g.copy(alpha=.04f), .65f to g, 1f to c.brand.copy(alpha=.44f))
        val back = Rect(-5f, 17.913f, 264f, 167f).svgGradient(.06f, .8f, .96f, .16f,
            0f to b.copy(alpha=0f), .53f to b, 1f to white.copy(alpha=.79f))
        val front = Rect(55f, -36f, 274f, 195f).svgGradient(.18f, .1f, .97f, .92f, 0f to a, .55f to b, 1f to g)
        val inner = under(Rect(64f, 18.816f, 262f, 177f))
        val tip = under(Rect(92f, 15f, 275f, 193f))
        onDrawBehind {
            drawRect(base)
            withTransform({
                if (plan) rotate(12f, Offset(right - artWidth / 2, top + artHeight / 2))
                translate(right - factor * 244, top + (artHeight - factor * 168) / 2)
                scale(factor, factor, Offset.Zero)
            }) {
                with(FoldArtwork) {
                    drawPath(this.back, back, opacity)
                    drawPath(this.inner, inner, opacity)
                    drawPath(this.front, front, opacity)
                    drawPath(this.trim, edge, opacity, style=Stroke(1.6f))
                    drawPath(this.tip, tip, opacity)
                    drawPath(lines, linesBrush, opacity, style=Stroke(1.15f))
                }
            }
            drawRect(veil)
        }
    }
}

/** Two translucent, overlapping cards on the credit dashboard. */
@Composable
internal fun Modifier.m13CreditCover(): Modifier {
    val c = LocalM5Colors.current
    val alpha = if (c.dark) .16f else 1f
    return clip(RoundedCornerShape(24.dp)).drawWithCache {
        val center = Offset(size.width / 2f, size.height / 2f)
        val delta = Offset(.81915f, .57358f) * ((size.width * .81915f + size.height * .57358f) / 2)
        val fill = Brush.linearGradient(0f to c.soft, .48f to c.hero, 1f to c.glow, start = center - delta, end = center + delta)
        val extent = androidx.compose.ui.geometry.Size(156.dp.toPx(), 240.dp.toPx())
        val radius = androidx.compose.ui.geometry.CornerRadius(41.dp.toPx())
        val rim = Stroke(1.dp.toPx())
        val white = Color.White
        val first = Offset(size.width - 108.dp.toPx(), -90.dp.toPx())
        val second = Offset(size.width - 160.dp.toPx(), -122.dp.toPx())
        val front = Brush.linearGradient(0f to white.copy(alpha = .89f), .78f to white.copy(alpha = .01f),
            start = first, end = first + Offset(extent.width, extent.height))
        val back = Brush.horizontalGradient(listOf(white.copy(alpha = .016f), white.copy(alpha = .33f)),
            second.x, second.x + extent.width)
        onDrawBehind {
            drawRect(fill)
            fun card(top: Offset, degrees: Float, light: Brush) {
                withTransform({ rotate(degrees, top + Offset(extent.width / 2, extent.height / 2)) }) {
                    drawRoundRect(light, top, extent, radius, alpha = alpha)
                    drawRoundRect(white, top, extent, radius, alpha = alpha * .70f, style = rim)
                }
            }
            card(first, 36f, front)
            card(second, 48f, back)
        }
    }
}
