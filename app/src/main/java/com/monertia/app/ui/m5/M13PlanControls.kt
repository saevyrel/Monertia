package com.monertia.app.ui.m5

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors

@Composable
internal fun M13PlanAmount(label: String, amount: String, caption: String, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    Column(modifier.fillMaxWidth().m13Hero().heightIn(min = 134.dp).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
        Text(label, color = c.heroInk, fontSize = 15.sp, fontWeight = FontWeight.Bold, lineHeight = 21.sp)
        M13Amount(amount, size = if ('¥' in amount) 37f else 24f, color = c.heroInk)
        if (caption.isNotBlank()) Text(caption, color = c.heroInk, fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp, lineHeight = 19.sp)
    }
}

@Composable
internal fun M13Track(ratio: Float, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val progress = ratio.coerceIn(0f, 1f)
    Box(modifier.progressSemantics(progress).fillMaxWidth().height(8.dp).clip(CircleShape).background(c.softSurface)) {
        Box(Modifier.fillMaxWidth(progress).fillMaxHeight().clip(CircleShape)
            .background(Brush.horizontalGradient(listOf(c.hero, c.glow))))
    }
}

@Composable
internal fun M13Captions(start: String, end: String, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        M13Hint(start, Modifier.weight(1f))
        Text(end, Modifier.weight(1f), color = c.sub, fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.End)
    }
}

@Composable
internal fun M13TaskRow(
    title: String, note: String = "", danger: Boolean = false, first: Boolean = false,
    enabled: Boolean = true, shape: Shape = RoundedCornerShape(12.dp), onClick: () -> Unit
) {
    val c = LocalM5Colors.current
    val ink = when { !enabled -> c.muted; danger -> c.danger; else -> c.ink }
    if (!first) M5Divider()
    val bleed = LocalM13CardPad.current
    val pressShape = if (bleed > 0.dp) RectangleShape else shape
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).m13FullBleed(bleed).clip(pressShape)
        .m5Pressable(enabled, shape = pressShape, onClick = onClick)
        .padding(horizontal = bleed, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = ink, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium)
            if (note.isNotEmpty()) M13Hint(note)
        }
        M5Icon("chev", if (danger) ink else c.sub, 16.dp)
    }
}
