package com.monertia.app.ui.m5

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 0.6.1 robust safe-area helper.
 *
 * On some OEM edge-to-edge builds (vivo OriginOS feedback, 0.6.0) `statusBarsPadding()` resolved to ~0,
 * so the Home brand title overlapped the system clock. We take the maximum of the real status-bar inset,
 * the display-cutout inset and the platform `status_bar_height` resource, with a 24dp floor.
 * Using max (not sum) keeps normal devices unchanged; the extra content gap is added separately by callers.
 */
@Composable
fun m5TopInsetPadding(extra: Dp = 0.dp): Dp {
    val context = LocalContext.current
    val density = LocalDensity.current
    val statusPx = WindowInsets.statusBars.getTop(density)
    val cutoutPx = WindowInsets.displayCutout.getTop(density)
    val resId = remember(context) {
        context.resources.getIdentifier("status_bar_height", "dimen", "android")
    }
    val sysPx = remember(resId) {
        if (resId > 0) runCatching { context.resources.getDimensionPixelSize(resId) }.getOrDefault(0) else 0
    }
    val floorPx = with(density) { 24.dp.toPx() }.roundToInt()
    val topPx = max(max(statusPx, cutoutPx), max(sysPx, floorPx))
    return with(density) { topPx.toDp() } + extra
}

/**
 * Unified fixed child-page top bar (0.6.1): stays visible while content scrolls, uses the robust top inset
 * above, and matches the data-page top bar style (back circle + 23sp title + optional trailing action).
 */
@Composable
fun M5FixedTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    action: (@Composable RowScope.() -> Unit)? = null
) {
    val c = LocalM5Colors.current
    val top = m5TopInsetPadding(extra = 11.dp)
    Row(
        modifier.fillMaxWidth().background(c.bg).padding(top = top).padding(horizontal = 15.dp).padding(bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        M5IconButton(icon = "arrow", onClick = onBack, tint = c.brand, background = c.softSurface, contentDescription = "返回")
        Spacer(Modifier.width(6.dp))
        Text(
            title, color = c.ink, fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
        )
        if (action != null) action()
    }
}
