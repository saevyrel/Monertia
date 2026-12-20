package com.monertia.app.ui.m5

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors

/** Tinted ticket used for a single object. The clipped fold never covers the text. */
@Composable
internal fun Modifier.m13Ticket(fold: Boolean = true, accent: Boolean = false): Modifier {
    val c = LocalM5Colors.current
    val mist = lerp(c.glow, c.surface, if (c.dark) .58f else .74f)
    val shade = if (c.dark) .28f else .39f
    return clip(M13Style.paper).background(c.surface).drawBehind {
        drawRect(Brush.linearGradient(if (accent) listOf(c.soft, c.hero, c.glow)
            else listOf(mist, c.surface, if (fold) c.surface else mist),
            Offset.Zero, Offset(size.width, size.height)))
        if (fold) {
            val w = minOf(size.width * .285f, 112.dp.toPx())
            val origin = Offset(size.width - w*.40f, w*.39f)
            rotate(35f, origin) {
                drawRoundRect(Brush.linearGradient(if (accent) listOf(Color.White.copy(alpha = .22f), c.glow.copy(alpha = .8f))
                    else listOf(c.hero.copy(alpha = shade), c.glow.copy(alpha = shade)),
                    origin - Offset(w, w), origin + Offset(w, w)), origin - Offset(w*.5f, w*1.07f),
                    Size(w,w*1.94f),CornerRadius(w*.32f))
            }
        }
    }
}

@Composable
internal fun M13Section(title: String, end: @Composable RowScope.() -> Unit = {}) {
    val c = LocalM5Colors.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = c.ink, fontSize = 17.sp, lineHeight = 24.sp,
            fontWeight = FontWeight.Bold)
        end()
    }
}

@Composable
internal fun M13Fact(
    label: String, value: String = "", sub: String = "", first: Boolean = false,
    color: Color = LocalM5Colors.current.ink, emphasis: Boolean = true,
    minHeight: androidx.compose.ui.unit.Dp = 48.dp,
    showDot: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val c = LocalM5Colors.current
    if (!first) M5Divider()
    val bleed = LocalM13CardPad.current
    val rowShape = if (bleed > 0.dp) RectangleShape else RoundedCornerShape(12.dp)
    BoxWithConstraints(
        Modifier.fillMaxWidth().then(
            if (onClick == null) Modifier else Modifier.m13FullBleed(bleed).clip(rowShape)
                .m5Pressable(shape = rowShape, onClick = onClick).padding(horizontal = bleed)
        )
    ) {
        val stacked = value.isNotBlank() && ((label.length + value.length) * 14f * LocalDensity.current.fontScale >
            maxWidth.value - (if (onClick != null) 28 else 10) && value.length > 8)
        @Composable fun valueText(modifier: Modifier = Modifier) = Text(value, modifier, color = color,
            fontSize = 15.sp, lineHeight = 21.sp, fontWeight = if (emphasis) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = if (stacked) TextAlign.Start else TextAlign.End)
        val limit = maxWidth * .62f
        Row(Modifier.fillMaxWidth().heightIn(min = minHeight).padding(vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(label, color = c.ink, fontSize = 15.sp, lineHeight = 21.sp)
                if (sub.isNotBlank()) Text(sub, color = c.sub, fontSize = 12.5.sp, lineHeight = 18.sp)
                if (stacked) valueText(Modifier.padding(top = 3.dp))
            }
            if (showDot) Box(Modifier.size(8.dp).clip(CircleShape).background(c.danger))
            if (!stacked && value.isNotBlank()) valueText(Modifier.widthIn(max = limit))
            if (onClick != null) M5Icon("chev",c.sub,16.dp)
        }
    }
}

@Composable
internal fun M13Pair(
    first: String, left: String, second: String, right: String,
    modifier: Modifier = Modifier, onHero: Boolean = false
) {
    val c = LocalM5Colors.current
    val fg = if (onHero) c.heroInk else c.ink
    val sub = if (onHero) c.heroInk else c.sub
    @Composable fun value(name: String, amount: String, mod: Modifier) {
        Column(mod) {
            Text(name, color = sub, fontSize = 13.sp, lineHeight = 18.sp)
            M13Amount(amount, Modifier.fillMaxWidth().padding(top = 3.dp), 18f, fg, fractional = false)
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth.value / LocalDensity.current.fontScale < 224f || maxOf(left.length, right.length) > 15) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                value(first,left, Modifier.fillMaxWidth())
                value(second,right,Modifier.fillMaxWidth())
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            value(first,left, Modifier.weight(1f))
            Box(Modifier.width(1.dp).height(39.dp).background(if (onHero) fg.copy(alpha=.18f) else c.line))
            value(second,right,Modifier.weight(1f))
        }
    }
}

internal data class M13Action(val icon: String, val title: String, val run: () -> Unit)

@Composable
internal fun M13ActionStrip(actions: List<M13Action>, modifier: Modifier = Modifier, emphasizeFirst: Boolean = false) {
    val c = LocalM5Colors.current
    if (actions.isEmpty()) return
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val stack = maxWidth.value / actions.size / LocalDensity.current.fontScale < 92f ||
            actions.any { it.title.length * 14 + 28 > maxWidth.value/actions.size/LocalDensity.current.fontScale }
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            actions.forEachIndexed { i, item ->
                if (i > 0) Box(Modifier.width(1.dp).height(21.dp).background(c.line))
                val emphasized = emphasizeFirst && i == 0
                val cell = Modifier.weight(1f).heightIn(min = 53.dp).clip(RoundedCornerShape(12.dp))
                    // The first action is the primary action. Keep its selected treatment green across
                    // light and dark themes instead of leaving it as a barely tinted navy cell.
                    .then(if (emphasized) Modifier.background(c.glow) else Modifier)
                    .m5Pressable(shape = RoundedCornerShape(12.dp), onClick = item.run).padding(horizontal = 3.dp, vertical = 7.dp)
                val actionTint = c.brand
                @Composable fun title() = Text(item.title, color = actionTint, fontWeight = FontWeight.SemiBold,
                    fontSize = if (stack) 13.sp else 14.sp, lineHeight = 19.sp, textAlign = TextAlign.Center)
                if (stack) Column(cell, horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
                    M5Icon(item.icon, tint = actionTint, size = 20.dp)
                    title()
                } else Row(cell,verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp,Alignment.CenterHorizontally)) {
                    M5Icon(item.icon, tint = actionTint, size = 19.dp)
                    title()
                }
            }
        }
    }
}



@Composable
internal fun M13CheckHeader(
    caption: String, headline: String, detail: String, alert: Boolean = false,
    below: @Composable ColumnScope.() -> Unit = {}
) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().m13Paper().padding(18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            M13Spot(if (alert) "info" else "shield", if (alert) M13Tone.Amber else M13Tone.Mint, 44.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                M13Hint(caption)
                Text(headline, color = if (alert) c.danger else c.ink, fontSize = 18.sp, lineHeight = 24.sp,
                    fontWeight = FontWeight.Bold)
                Text(detail, color = c.sub, fontSize = 12.sp, lineHeight = 18.sp)
            }
        }
        below()
    }
}
