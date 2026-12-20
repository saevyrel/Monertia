package com.monertia.app.ui.m5

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.foundation.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.theme.LocalM5Colors

/** The task sheet supplies its own header. Only the fields scroll, including above the IME. */
@Composable
internal fun M13Form(
    submit: String,
    onSubmit: () -> Unit,
    enabled: Boolean = true,
    busy: Boolean = false,
    error: String? = null,
    destructive: Boolean = false,
    secondary: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = LocalM5Colors.current
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg)) {
        val short = maxHeight.value / LocalDensity.current.fontScale < 246
        val button: @Composable () -> Unit = {
            M5Button(submit, onSubmit, Modifier.heightIn(min = 52.dp), enabled = enabled && !busy,
                loading = busy, destructive = destructive)
        }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp).padding(top = 10.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                content()
                if (short) {
                    M13FormError(error)
                    secondary?.invoke(this)
                    button()
                }
            }
            if (!short) M13Footer {
                M13FormError(error)
                secondary?.invoke(this)
                button()
            }
        }
    }
}

@Composable
internal fun M13FormError(message: String?) {
    if (!message.isNullOrBlank()) {
        Text(message, Modifier.fillMaxWidth().heightIn(max = 86.dp).verticalScroll(rememberScrollState())
            .semantics { liveRegion = LiveRegionMode.Polite },
            color = LocalM5Colors.current.danger, fontSize = 13.sp, lineHeight = 19.sp)
    }
}

@Composable
internal fun M13Fields(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 16.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
}

@Composable
internal fun M13Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = LocalM5Colors.current.sub, fontSize = 13.sp, lineHeight = 19.sp)
}

/** The account and first-use cards have a circular highlight, separate from the ledger ribbon. */
@Composable
internal fun Modifier.m13Arc(welcome: Boolean = false): Modifier {
    val c = LocalM5Colors.current
    return clip(RoundedCornerShape(23.dp)).drawWithCache {
        val w = size.width
        val h = size.height
        // Welcome uses a 55% circle inset by −12% at the top and right of the card.
        val r = if (welcome) w * .275f else h * .85f
        val mid = if (welcome) Offset(w * 1.12f - r, r - h * .12f) else Offset(w * 1.30f - r, h * .4f)
        val delta = Offset(.866f, .5f) * ((w * .866f + h * .5f) / 2f)
        val center = Offset(w / 2, h / 2)
        val bg = Brush.linearGradient(listOf(c.soft, c.glow), center - delta, center + delta)
        val arc = if (welcome) Brush.radialGradient(listOf(c.hero, c.hero.copy(alpha = 0f)),
            mid + Offset(.4f * r, -.2f * r), r * 1.38f)
        else Brush.linearGradient(listOf(c.hero.copy(alpha = 0f), c.hero),
            mid + Offset(-r, r), mid + Offset(r, -r))
        val light = Color.White
        onDrawBehind {
            drawRect(bg)
            if (welcome) {
                drawCircle(light.copy(alpha = .16f), r + 10.dp.toPx(), mid, style = Stroke(20.dp.toPx()))
            } else {
                drawCircle(light.copy(alpha = .08f), r + 22.dp.toPx(), mid, style = Stroke(16.dp.toPx()))
                drawCircle(light.copy(alpha = .14f), r + 7.dp.toPx(), mid, style = Stroke(14.dp.toPx()))
            }
            drawCircle(arc, r, mid)
            drawCircle(light.copy(alpha = .58f), r, mid, style = Stroke(1.3.dp.toPx()))
        }
    }
}

@Composable
internal fun M13Disclosure(
    title: String, expanded: Boolean, toggle: () -> Unit, modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = LocalM5Colors.current
    val motion = LocalM5ControlMotion.current
    val expandMs = when (motion) {
        com.monertia.app.ui.m5.theme.M5Motion.FULL -> 245
        com.monertia.app.ui.m5.theme.M5Motion.SIMPLE -> 140
        com.monertia.app.ui.m5.theme.M5Motion.STATIC -> 0
    }
    val fadeMs = when (motion) {
        com.monertia.app.ui.m5.theme.M5Motion.FULL -> 180
        com.monertia.app.ui.m5.theme.M5Motion.SIMPLE -> 110
        com.monertia.app.ui.m5.theme.M5Motion.STATIC -> 0
    }
    Column(modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 14.dp)) {
        val headerShape = androidx.compose.ui.graphics.RectangleShape
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).m13FullBleed(14.dp).clip(headerShape)
            .m5Pressable(shape = headerShape, onClick = toggle).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            M5Icon(if (expanded) "down" else "chev", c.ink, 16.dp, if (expanded) "收起" else "展开")
            Text(title, Modifier.weight(1f).padding(start = 6.dp), color = c.ink,
                fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(expandMs)) + fadeIn(tween(fadeMs)),
            exit = shrinkVertically(tween(if (motion == com.monertia.app.ui.m5.theme.M5Motion.FULL) 210 else expandMs)) +
                fadeOut(tween(if (motion == com.monertia.app.ui.m5.theme.M5Motion.STATIC) 0 else 100))
        ) {
            // AnimatedVisibility uses a Box scope; wrap in Column so multiple children stack vertically instead of overlapping at (0,0).
            Column(Modifier.fillMaxWidth()) {
                M5Divider()
                CompositionLocalProvider(LocalM13CardPad provides 14.dp) {
                    content()
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

/** Inline picker for a form already hosted by a sheet. Keeps the underlying draft and scroll state. */
@Composable
internal fun M13PickerRow(
    icon: String, label: String, value: String, items: List<Pair<String, String>>,
    selected: String?, enabled: Boolean = true, choose: (String) -> Unit
) {
    val c = LocalM5Colors.current
    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Box {
        val rowShape = RoundedCornerShape(12.dp)
        BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 59.dp).clip(rowShape)
            .m5Pressable(enabled && items.isNotEmpty(), shape = rowShape) { open = true }.padding(vertical = 9.dp)) {
            val stacked = maxWidth.value / LocalDensity.current.fontScale < 260 || value.length > 18
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                M5Icon(icon, c.ink, 20.dp)
                Column(Modifier.weight(1f)) {
                    Text(label, fontSize = 15.sp, lineHeight = 21.sp, color = c.ink)
                    if (stacked) Text(value, color = c.ink, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
                }
                if (!stacked) Text(value, Modifier.widthIn(max = this@BoxWithConstraints.maxWidth * .61f),
                    color = c.ink, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
                M5Icon("down", c.sub, 15.dp)
            }
        }
        androidx.compose.material3.DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false },
            containerColor = c.surface, shape = RoundedCornerShape(16.dp)) {
            items.forEach { (key, option) ->
                androidx.compose.material3.DropdownMenuItem(text = {
                    Text(option, color = c.ink, fontSize = 15.sp, lineHeight = 21.sp,
                        fontWeight = if (selected == key) FontWeight.Bold else FontWeight.Normal)
                }, trailingIcon = {
                    if (selected == key) M5Icon("check", c.brand, 17.dp, "已选")
                }, onClick = { open = false; choose(key) })
            }
        }
    }
}

@Composable
internal fun M13ChangeRow(label: String, before: String, after: String) {
    val c = LocalM5Colors.current
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(vertical = 5.dp)) {
        val narrow = maxWidth.value / LocalDensity.current.fontScale < 282f || before.length + after.length > 24
        Column {
            if (narrow) M13Hint(label)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val align = androidx.compose.ui.text.style.TextAlign.End
                if (!narrow) Text(label, Modifier.weight(.8f), color = c.ink, fontSize = 14.sp)
                Text(before, Modifier.weight(1f), textAlign = align, color = c.sub, fontSize = 14.sp)
                M5Icon("arrowRight", c.sub, 15.dp, "变为")
                Text(after, Modifier.weight(1f), textAlign = align, color = c.brand, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
    }
}

internal fun confirmChange(
    ui: M5Ui, action: String, title: String, note: String,
    danger: Boolean = false, work: suspend () -> Unit, done: () -> Unit = {}
) {
    ui.sheet.show(action) { close ->
        val scope = rememberCoroutineScope()
        val c = LocalM5Colors.current
        var busy by remember { mutableStateOf(false) }
        var issue by remember { mutableStateOf<String?>(null) }
        BackHandler(busy) {}
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = c.ink)
            M13Hint(note)
            M13FormError(issue)
            M5Button("确认$action", {
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            work()
                            close()
                            done()
                            ui.toast("已保存")
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { issue = e.message ?: "请重新核对" }
                        finally { busy = false }
                    }
                }
            }, enabled = !busy, loading = busy, destructive = danger)
            M5Button("取消", close, enabled = !busy, kind = M5ButtonKind.SECONDARY)
        }
    }
}

/** Shared header and safe area for multi-step forms. Each step owns its own scrolling body. */
@Composable
internal fun M13TaskFrame(
    title: String, ui: M5Ui, back: () -> Unit, sheet: Boolean = false, busy: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = LocalM5Colors.current
    val close = { if (!busy) back() }
    BackHandler(ui.sheet.title == null, close)
    val top = if (sheet) Modifier.background(androidx.compose.ui.graphics.lerp(c.bg, c.ink, .08f))
        .padding(top = m5TopInsetPadding(12.dp)).clip(RoundedCornerShape(topStart = 27.dp, topEnd = 27.dp))
        else Modifier
    Column(Modifier.fillMaxSize().then(top).background(c.bg).imePadding()) {
        if (sheet) M13SheetHeader(title, close) else M5FixedTopBar(title, close)
        key(title) { content() }
    }
}

@Composable
internal fun M13CheckLine(
    text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit
) {
    val c = LocalM5Colors.current
    val checkShape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(checkShape)
        .m5Toggleable(checked, enabled = enabled, role = Role.Checkbox, shape = checkShape, onValueChange = onChange)
        .padding(horizontal = 6.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(checked, null, enabled = enabled, colors = CheckboxDefaults.colors(
            checkedColor = c.brand, uncheckedColor = c.sub, checkmarkColor = c.onBrand))
        Text(text, color = if (enabled) c.ink else c.muted, fontSize = 14.sp, lineHeight = 20.sp)
    }
}
