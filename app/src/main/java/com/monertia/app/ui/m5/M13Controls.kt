package com.monertia.app.ui.m5

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors

/** Keep the last visible row clear of a tall camera cutout and system navigation. */
@Composable
internal fun m13CompactViewport(): Boolean {
    val density = LocalDensity.current
    val nav = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
    val h = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
    return h - m5TopInsetPadding() - nav < 770.dp
}

/** Scale currency and cents together. A long amount may wrap, never elide its last digits. */
@Composable
internal fun M13Amount(
    text: String, modifier: Modifier = Modifier, size: Float = 38f,
    color: Color = LocalM5Colors.current.brand, align: TextAlign = TextAlign.Start,
    fractional: Boolean = true
) {
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier) {
        val available = maxWidth.value / scale
        val principal = text.indexOf('¥').let { if (it < 0) 0 else it + 1 }
        val dot = text.lastIndexOf('.').takeIf { it > principal && fractional } ?: text.length
        val units = text.indices.sumOf { i ->
            val advance = when (text[i]) {
                ',', '.' -> .29
                in '0'..'9', '¥' -> .575
                else -> 1.0
            }
            advance * if (fractional && (i < principal || i >= dot)) .69 else 1.0
        }.toFloat()
        val fs = minOf(size, (available / units.coerceAtLeast(1f)).coerceAtLeast(13f))
        val value = buildAnnotatedString {
            withStyle(SpanStyle(fontSize = (fs * if (fractional) .68f else 1f).sp)) {
                append(text.take(principal))
            }
            append(text.substring(principal, dot))
            withStyle(SpanStyle(fontSize = (fs * .68f).sp)) { append(text.substring(dot)) }
        }
        val placement = when (align) {
            TextAlign.End, TextAlign.Right -> Alignment.CenterEnd
            TextAlign.Center -> Alignment.Center
            else -> Alignment.CenterStart
        }
        Text(value, Modifier.align(placement), color = color, fontSize = fs.sp, fontWeight = FontWeight.Bold,
            lineHeight = (fs * 1.17f).sp, letterSpacing = (-fs * .027f).sp, textAlign = align,
            style = TextStyle(fontFeatureSettings = "tnum"))
    }
}

@Composable
internal fun M13Heading(title: String, actions: @Composable RowScope.() -> Unit = {}) {
    val c = LocalM5Colors.current
    val compact = m13CompactViewport()
    Row(Modifier.fillMaxWidth().background(c.bg).padding(top = m5TopInsetPadding())
        .padding(horizontal = 15.dp).heightIn(min = if (compact) 54.dp else 62.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).padding(start = 6.dp), color = c.ink, fontSize = 24.sp,
            fontWeight = FontWeight.Bold, lineHeight = 31.sp)
        actions()
    }
}

@Composable
internal fun M13TitleAction(name: String, label: String, onClick: () -> Unit) {
    M5IconButton(name, onClick, tint = LocalM5Colors.current.ink, background = Color.Transparent, contentDescription = label)
}

internal enum class M13Tone { Mint, Blue, Violet, Amber, Neutral, Theme }

@Composable
internal fun M13Spot(icon: String, tone: M13Tone = M13Tone.Neutral, extent: Dp = 34.dp) {
    val c = LocalM5Colors.current
    val fg = when (tone) {
        M13Tone.Mint -> if (c.dark) Color(0xFF88E1CD) else Color(0xFF136958)
        M13Tone.Blue -> if (c.dark) Color(0xFFAACFFF) else Color(0xFF284C91)
        M13Tone.Violet -> if (c.dark) Color(0xFFD2BCFF) else Color(0xFF6443AB)
        M13Tone.Amber -> if (c.dark) Color(0xFFFFC68F) else Color(0xFF9C4B10)
        else -> c.brand
    }
    val bg = when (tone) {
        M13Tone.Mint -> if (c.dark) lerp(c.surface,fg,.14f) else Color(0xFFE1F6EF)
        M13Tone.Blue -> if (c.dark) lerp(c.surface,fg,.14f) else Color(0xFFE9F0FE)
        M13Tone.Violet -> if (c.dark) lerp(c.surface,fg,.14f) else Color(0xFFF0EBFC)
        M13Tone.Amber -> if (c.dark) lerp(c.surface,fg,.14f) else Color(0xFFFFF0DC)
        else -> c.softSurface
    }
    val theme = tone == M13Tone.Theme
    Box(Modifier.size(extent).clip(if (theme) CircleShape else RoundedCornerShape(extent * .38f))
        .then(if (theme) Modifier.background(Brush.linearGradient(listOf(c.soft,c.hero,c.glow)))
            else Modifier.background(bg)), contentAlignment = Alignment.Center) {
        if (theme) androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            drawLine(Color.White.copy(alpha=.68f), androidx.compose.ui.geometry.Offset(0f,size.height * .85f),
                androidx.compose.ui.geometry.Offset(size.width*.85f,0f), 1.dp.toPx())
            drawLine(Color.White.copy(alpha=.56f), androidx.compose.ui.geometry.Offset(size.width*.34f,size.height),
                androidx.compose.ui.geometry.Offset(size.width,size.height*.34f), size.width * .3f)
        } else M5Icon(icon, fg, minOf(22.dp, extent * .6f))
    }
}

/** A divider starts after the icon column, the whole row stays actionable. */
@Composable
internal fun M13Row(
    icon: String, title: String, note: String = "", tail: String = "",
    tone: M13Tone = M13Tone.Neutral, first: Boolean = false, tailColor: Color = LocalM5Colors.current.sub,
    extent: Dp = 34.dp, minHeight: Dp = 48.dp, shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(12.dp),
    showDot: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val c = LocalM5Colors.current
    if (!first) M5Divider(Modifier.padding(start = extent + 10.dp))
    val bleed = LocalM13CardPad.current
    val pressShape = if (bleed > 0.dp) RectangleShape else shape
    BoxWithConstraints(
        Modifier.fillMaxWidth().then(
            if (onClick != null) Modifier.m13FullBleed(bleed).clip(pressShape)
                .m5Pressable(shape = pressShape, onClick = onClick).padding(horizontal = bleed) else Modifier
        )
    ) {
        val tailWidth = maxWidth * .44f
        val stack = (maxWidth.value / LocalDensity.current.fontScale < 246f || tail.length > 12) && tail.isNotEmpty()
        Row(Modifier.fillMaxWidth().heightIn(min = minHeight).padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            M13Spot(icon, tone, extent)
            Column(Modifier.weight(1f)) {
                Text(title, color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 21.sp)
                if (note.isNotBlank()) Text(note, color = c.sub, fontSize = 12.5.sp, lineHeight = 18.sp)
                if (stack) Text(tail, color = tailColor, fontSize = 13.sp, lineHeight = 19.sp)
            }
            if (showDot) Box(Modifier.size(8.dp).clip(CircleShape).background(c.danger))
            val monetary = '¥' in tail
            if (!stack && tail.isNotBlank()) Text(tail, color = tailColor, fontSize = if (monetary) 15.5.sp else 13.5.sp,
                fontWeight = if (monetary) FontWeight.Bold else FontWeight.Normal, lineHeight = 20.sp,
                modifier = Modifier.widthIn(max = tailWidth), textAlign = TextAlign.End,
                style = TextStyle(fontFeatureSettings = "tnum"))
            if (onClick != null) M5Icon("chev", c.muted, 16.dp)
        }
    }
}

@Composable
internal fun M13Group(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val pad = 14.dp
    Column(modifier.fillMaxWidth().m13Paper(false).padding(horizontal = pad, vertical = 1.dp)) {
        CompositionLocalProvider(LocalM13CardPad provides pad) { content() }
    }
}

@Composable
internal fun M13Label(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.padding(top = 12.dp, bottom = 6.dp), color = LocalM5Colors.current.sub,
        fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable
internal fun M13Segments(
    labels: List<String>, index: Int, modifier: Modifier = Modifier, wide: Int = -1,
    enabled: Boolean = true, inset: Boolean = false, onSelect: (Int) -> Unit
) {
    val c = LocalM5Colors.current
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).background(if (inset) c.bg else c.surface).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        labels.forEachIndexed { i, label ->
            val active = i == index
            val motion = LocalM5ControlMotion.current
            val selectedFraction by animateFloatAsState(
                if (active) 1f else 0f,
                tween(when (motion) {
                    com.monertia.app.ui.m5.theme.M5Motion.FULL -> 220
                    com.monertia.app.ui.m5.theme.M5Motion.SIMPLE -> 120
                    com.monertia.app.ui.m5.theme.M5Motion.STATIC -> 0
                },
                    easing = pressEase),
                label = "m13SegmentSelection"
            )
            val segmentColor = lerp(c.surface, c.brand, selectedFraction)
            val textColor = lerp(c.ink, c.onBrand, selectedFraction)
            val selectionMotion = if (motion == com.monertia.app.ui.m5.theme.M5Motion.FULL) {
                Modifier.graphicsLayer {
                    // The resting layout has no scale or offset. The small
                    // impulse exists only while the selection is travelling.
                    val rebound = selectedFraction * (1f - selectedFraction)
                    translationY = -2.dp.toPx() * rebound
                    scaleX = 1f + .012f * rebound
                    scaleY = scaleX
                }
            } else Modifier
            Box(Modifier.weight(if (i == wide) 1.38f else 1f).heightIn(min = 48.dp).clip(M13Style.field)
                .background(if (selectedFraction > 0f) segmentColor else Color.Transparent).semantics { selected = active }
                .then(selectionMotion)
                .m5Pressable(enabled, role = Role.Tab, shape = M13Style.field) { onSelect(i) }.padding(horizontal=2.dp, vertical=5.dp),
                contentAlignment = Alignment.Center) {
                Text(label, fontSize = 14.sp, fontWeight = if (active) FontWeight.Bold else if (inset) FontWeight.SemiBold else FontWeight.Medium,
                    textAlign = TextAlign.Center, lineHeight = 19.sp, color = textColor)
            }
        }
    }
}

@Composable
internal fun M13Footer(content: @Composable ColumnScope.() -> Unit) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().background(c.bg)) {
        M5Divider()
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal=19.dp).padding(top=10.dp, bottom=18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

@Composable
internal fun M13FooterAction(
    label: String, enabled: Boolean = true, loading: Boolean = false,
    outlined: Boolean = false, onClick: () -> Unit
) {
    M5Button(label, onClick,
        Modifier.heightIn(min=52.dp),
        if (outlined) M5ButtonKind.OUTLINE else M5ButtonKind.PRIMARY, enabled = enabled, loading = loading)
}
