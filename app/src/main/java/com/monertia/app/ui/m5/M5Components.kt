package com.monertia.app.ui.m5

import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.selected
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.R
import com.monertia.app.data.TxListItem
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType

val M5PagePadding = M13Style.gutter

private val iconMap: Map<String, Int> = mapOf(
    "home" to R.drawable.ic_m5_home, "ledger" to R.drawable.ic_m5_ledger, "plus" to R.drawable.ic_m5_plus,
    "calendar" to R.drawable.ic_m5_calendar, "settings" to R.drawable.ic_m5_settings, "inbox" to R.drawable.ic_m5_inbox,
    "credit" to R.drawable.ic_m5_credit, "wallet" to R.drawable.ic_m5_wallet, "bell" to R.drawable.ic_m5_bell,
    "arrow" to R.drawable.ic_m5_arrow, "chev" to R.drawable.ic_m5_chev, "down" to R.drawable.ic_m5_down,
    "coffee" to R.drawable.ic_m5_coffee, "shopping" to R.drawable.ic_m5_shopping, "food" to R.drawable.ic_m5_food,
    "transit" to R.drawable.ic_m5_transit, "book" to R.drawable.ic_m5_book, "salary" to R.drawable.ic_m5_salary,
    "transfer" to R.drawable.ic_m5_transfer, "search" to R.drawable.ic_m5_search, "close" to R.drawable.ic_m5_close,
    "note" to R.drawable.ic_m5_note, "chart" to R.drawable.ic_m5_chart, "check" to R.drawable.ic_m5_check,
    "scan" to R.drawable.m13_scan, "more" to R.drawable.ic_m5_more, "signal" to R.drawable.ic_m5_signal, "wifi" to R.drawable.ic_m5_wifi,
    "battery" to R.drawable.ic_m5_battery, "lock" to R.drawable.ic_m5_lock, "download" to R.drawable.ic_m5_download,
    "upload" to R.drawable.ic_m5_upload, "shield" to R.drawable.ic_m5_shield, "eye" to R.drawable.ic_m5_eye,
    "palette" to R.drawable.ic_m5_palette, "phone" to R.drawable.ic_m5_phone, "camera" to R.drawable.ic_m5_camera,
    "moon" to R.drawable.ic_m5_moon, "refresh" to R.drawable.ic_m5_refresh, "file" to R.drawable.ic_m5_file,
    "info" to R.drawable.ic_m5_info, "warning" to R.drawable.ic_m5_warning, "edit" to R.drawable.ic_m5_edit
)

@Composable
fun M5Icon(name: String, tint: Color = LocalM5Colors.current.brand, size: Dp = 21.dp, contentDescription: String? = null) {
    val path = m13Lines[name]
    if (path != null) {
        M13LineIcon(name, path, tint, size, contentDescription)
        return
    }
    val res = iconMap[name] ?: iconMap["more"]!!
    Icon(painter = painterResource(res), contentDescription = contentDescription, tint = tint, modifier = Modifier.size(size))
}

@Composable
fun M5Mark(size: Dp = 24.dp, tint: Color = LocalM5Colors.current.brand) {
    Icon(painter = painterResource(R.drawable.ic_m5_mark), contentDescription = null, tint = tint, modifier = Modifier.size(size))
}

@Composable
fun M5Logo(size: Dp, color: Color) {
    Icon(painter = painterResource(R.drawable.ic_m5_mark), contentDescription = "Monertia",
        tint = color, modifier = Modifier.size(size))
}

// M5Root resolves system and lifecycle restrictions once for the whole tree.
internal val LocalM5ControlMotion = compositionLocalOf { M5Motion.STATIC }
@Composable
internal fun Modifier.m5Pressable(
    enabled: Boolean = true,
    role: Role? = Role.Button,
    pressTarget: PressTarget = PressTarget.CONTROL,
    shape: Shape,
    onClick: () -> Unit
): Modifier {
    val source = remember { MutableInteractionSource() }
    return clickable(interactionSource = source, indication = null, enabled = enabled,
        role = role, onClick = onClick).m5PressFeedback(source, enabled, pressTarget, shape)
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun Modifier.m5Toggleable(
    checked: Boolean, enabled: Boolean = true, role: Role, shape: Shape, onValueChange: (Boolean) -> Unit
): Modifier {
    val source = remember { MutableInteractionSource() }
    return toggleable(value = checked, interactionSource = source, indication = null,
        enabled = enabled, role = role, onValueChange = onValueChange).m5PressFeedback(source, enabled, shape = shape)
}

enum class M5ButtonKind { PRIMARY, SECONDARY, OUTLINE, DANGER, LINK }

@Composable
fun M5Button(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: M5ButtonKind = M5ButtonKind.PRIMARY,
    enabled: Boolean = true,
    icon: String? = null,
    loading: Boolean = false,
    destructive: Boolean = false
) {
    val c = LocalM5Colors.current
    val shape = M13Style.field
    val (bg, fg, border) = when (kind) {
        M5ButtonKind.PRIMARY -> if (destructive) Triple(c.danger,c.onBrand,null) else Triple(c.brand, c.onBrand, null)
        M5ButtonKind.SECONDARY -> Triple(c.softSurface, c.brand, null)
        M5ButtonKind.OUTLINE -> Triple(c.surface, c.brand, c.brand)
        M5ButtonKind.DANGER -> Triple(c.danger.copy(alpha = 0.10f), c.danger, null)
        M5ButtonKind.LINK -> Triple(Color.Transparent, c.brand, null)
    }
    val active = enabled && !loading
    val pressShape = if (kind == M5ButtonKind.LINK) RoundedCornerShape(8.dp) else shape
    val base = modifier
        .then(if (kind == M5ButtonKind.LINK) Modifier else Modifier.fillMaxWidth())
        .heightIn(min = 48.dp)
        .then(if (kind == M5ButtonKind.LINK) Modifier.clip(pressShape) else Modifier.clip(shape).background(if (active) bg else bg.copy(alpha = bg.alpha * .48f)))
        .then(if (border != null) Modifier.border(1.dp, border, shape) else Modifier)
        .m5Pressable(
            enabled = active,
            pressTarget = if (kind == M5ButtonKind.PRIMARY || kind == M5ButtonKind.DANGER) PressTarget.ADD else PressTarget.CONTROL,
            shape = pressShape,
            onClick = onClick
        )
        .then(if (active || kind == M5ButtonKind.PRIMARY) Modifier else Modifier.alpha(0.6f))
        .padding(horizontal = if (kind == M5ButtonKind.LINK) 2.dp else 14.dp, vertical = if (kind == M5ButtonKind.LINK) 6.dp else 10.dp)
    Row(modifier = base, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (icon != null) {
            M5Icon(icon, tint = fg, size = 18.dp)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            if (loading) "处理中…" else text,
            color = fg,
            fontSize = if (kind == M5ButtonKind.LINK) 13.sp else 15.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun M5IconButton(
    icon: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = LocalM5Colors.current.brand,
    background: Color = LocalM5Colors.current.softSurface,
    contentDescription: String? = null,
    badge: Boolean = false
) {
    val c = LocalM5Colors.current
    Box(
        // Back, close and add-product buttons use the regular utility impulse.
        // The stronger tool-icon squash belongs to dense plan-tool cells.
        modifier = modifier.size(48.dp).clip(CircleShape).background(background)
            .m5Pressable(pressTarget = PressTarget.CONTROL, shape = CircleShape, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        M5Icon(icon, tint = tint, size = 21.dp, contentDescription = contentDescription)
        if (badge) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 8.dp).size(8.dp).clip(CircleShape)
                    .background(c.brand).border(1.dp, c.softSurface, CircleShape)
            )
        }
    }
}

@Composable
fun M5Card(modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(16.dp), content: @Composable () -> Unit) {
    val c = LocalM5Colors.current
    Box(
        modifier = modifier.m13Paper(false).padding(padding)
    ) { content() }
}

@Composable
fun M5FlatCard(modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(16.dp), content: @Composable () -> Unit) {
    val c = LocalM5Colors.current
    Box(modifier = modifier.clip(M13Style.paper).background(c.softSurface.copy(alpha=.72f)).padding(padding)) { content() }
}

@Composable
fun M5SectionHeader(title: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    val c = LocalM5Colors.current
    Row(modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, color = c.ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp)
        action?.invoke()
    }
}

@Composable
fun M5Link(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: String? = "chev") {
    val c = LocalM5Colors.current
    val linkShape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier.heightIn(min = 48.dp).clip(linkShape).m5Pressable(role = Role.Button, shape = linkShape, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = c.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        if (icon != null) {
            Spacer(Modifier.width(2.dp))
            M5Icon(icon, tint = c.accent, size = 14.dp)
        }
    }
}

@Composable
fun M5Chip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val motion = LocalM5ControlMotion.current
    val selectedFraction by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(if (motion == M5Motion.FULL) 220 else if (motion == M5Motion.SIMPLE) 120 else 0,
            easing = pressEase),
        label = "m5ChipSelection"
    )
    val source = remember { MutableInteractionSource() }
    Box(
        modifier = modifier.heightIn(min = 48.dp)
            .semantics { this.selected = selected }
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .clip(M13Style.field)
                .graphicsLayer {
                    val lift = selectedFraction * (1f - selectedFraction) * 2f
                    translationY = -lift.dp.toPx()
                    scaleX = .985f + .015f * selectedFraction
                    scaleY = scaleX
                }
                .background(androidx.compose.ui.graphics.lerp(c.softSurface, c.brand, selectedFraction))
                .m5PressFeedback(source, enabled = true, target = PressTarget.CONTROL, shape = M13Style.field)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text, color = androidx.compose.ui.graphics.lerp(c.sub, c.onBrand, selectedFraction), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
fun M5Tag(text: String, color: Color = LocalM5Colors.current.accent, background: Color = LocalM5Colors.current.softSurface, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(7.dp)).background(background).padding(horizontal = 7.dp, vertical = 4.dp)) {
        Text(text, color = color, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, lineHeight = 12.sp, maxLines = 1)
    }
}

@Composable
fun M5Banner(text: String, modifier: Modifier = Modifier, kind: M5BannerKind = M5BannerKind.INFO) {
    val c = LocalM5Colors.current
    val bg = when (kind) {
        M5BannerKind.INFO -> c.softSurface
        M5BannerKind.ERROR -> c.danger.copy(alpha = 0.10f)
        M5BannerKind.WARN -> c.warning.copy(alpha = 0.12f)
    }
    val fg = when (kind) {
        M5BannerKind.INFO -> c.sub
        M5BannerKind.ERROR -> c.danger
        M5BannerKind.WARN -> c.warning
    }
    val bar = when (kind) {
        M5BannerKind.INFO -> c.accent
        M5BannerKind.ERROR -> c.danger
        M5BannerKind.WARN -> c.warning
    }
    Row(
        modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(13.dp)).background(bg).heightIn(min = 40.dp)
    ) {
        Box(Modifier.width(3.dp).heightIn(min = 40.dp).background(bar))
        Text(text, color = fg, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp))
    }
}

enum class M5BannerKind { INFO, ERROR, WARN }

@Composable
fun M5KV(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = LocalM5Colors.current.ink) {
    val c = LocalM5Colors.current
    Row(
        modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = c.muted, fontSize = 13.sp, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(12.dp))
        Text(value, color = valueColor, fontSize = 13.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End, modifier = Modifier.weight(1f, fill = false))
    }
}

@Composable
fun M5Divider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(LocalM5Colors.current.line.copy(alpha=.65f)))
}

@Composable
fun M5Evidence(icon: String, title: String, sub: String) {
    val c = LocalM5Colors.current
    Row(
        Modifier.fillMaxWidth().padding(top = 9.dp).clip(RoundedCornerShape(13.dp)).background(c.softSurface).padding(13.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        M5Icon(icon, tint = c.accent, size = 19.dp)
        Column(Modifier.weight(1f)) {
            Text(title, color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Text(sub, color = c.muted, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
fun M5EmptyState(icon: String, title: String, modifier: Modifier = Modifier, sub: String = "") {
    val c = LocalM5Colors.current
    Column(modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        M5Icon(icon, tint = c.muted, size = 35.dp)
        Spacer(Modifier.height(12.dp))
        Text(title, color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        if (sub.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(sub, color = c.muted, fontSize = 12.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
fun M5Toggle(checked: Boolean, onChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val motion = LocalM5ControlMotion.current
    val shift = with(LocalDensity.current) { 16.dp.toPx() }
    val target = if (checked) 1f else 0f
    val progress = if (motion == M5Motion.STATIC) target else animateFloatAsState(
        target, tween(if (motion == M5Motion.FULL) 180 else 140, easing = pressEase), label = "m5Toggle"
    ).value
    val off = androidx.compose.ui.graphics.lerp(c.muted, c.surface, .18f)
    val toggleShape = RoundedCornerShape(15.dp)
    Box(
        modifier = modifier.width(44.dp).height(28.dp)
            .clip(toggleShape)
            .background(androidx.compose.ui.graphics.lerp(off, c.positive, progress))
            .then(if (onChange == null) Modifier else Modifier.m5Toggleable(checked, role=Role.Switch, shape=toggleShape, onValueChange=onChange))
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier.graphicsLayer { translationX = shift * if (motion == M5Motion.FULL) progress else target }
                .size(22.dp).clip(CircleShape).background(if (c.dark) c.bg else Color.White)
        )
    }
}

@Composable
fun M5SettingRow(
    icon: String,
    title: String,
    subtitle: String = "",
    tail: String = "",
    onClick: (() -> Unit)? = null,
    titleColor: Color = LocalM5Colors.current.ink
) {
    val c = LocalM5Colors.current
    val rowShape = RoundedCornerShape(12.dp)
    val base = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .then(if (onClick != null) Modifier.clip(rowShape).m5Pressable(shape = rowShape, onClick = onClick) else Modifier)
        .padding(vertical = 6.dp)
    Row(modifier = base, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(38.dp).clip(M13Style.field).background(c.softSurface), contentAlignment = Alignment.Center) {
            M5Icon(icon, tint = c.accent, size = 20.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = titleColor, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            if (subtitle.isNotBlank()) Text(subtitle, color = c.muted, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp))
        }
        if (tail.isNotBlank()) Text(tail, modifier=Modifier.widthIn(max=115.dp), color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        if (onClick != null) M5Icon("chev", tint = c.muted, size = 16.dp)
    }
}

@Composable
fun M5SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = LocalM5Colors.current
    val bleed = LocalM13CardPad.current
    val rowShape = if (bleed > 0.dp) RectangleShape else RoundedCornerShape(12.dp)
    Row(
        modifier.fillMaxWidth().heightIn(min = if (subtitle.isBlank()) 48.dp else 62.dp)
            .m13FullBleed(bleed).clip(rowShape).m5Toggleable(checked, role=Role.Switch, shape=rowShape, onValueChange=onChange)
            .padding(horizontal = bleed, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle.isNotBlank()) Text(subtitle, color = c.muted, fontSize = 12.5.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 2.dp))
        }
        M5Toggle(checked = checked, onChange = null)
    }
}

@Composable
fun M5Input(
    value: String,
    onChange: (String) -> Unit,
    label: String? = null,
    placeholder: String = "",
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    leading: String? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    error: String? = null,
    suffix: String? = null,
    fieldColor: Color = LocalM5Colors.current.bg,
    fontSize: androidx.compose.ui.unit.TextUnit = 15.sp
) {
    val c = LocalM5Colors.current
    val focused = remember { androidx.compose.runtime.mutableStateOf(false) }
    Column(modifier) {
        if (label != null) {
            Text(label, color = c.sub, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 6.dp))
        }
        BasicTextField(
            value = value,
            onValueChange = onChange,
            enabled = enabled,
            singleLine = singleLine,
            textStyle = TextStyle(color = c.ink, fontSize = fontSize, lineHeight = fontSize * 1.32f, fontFeatureSettings = "tnum"),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused.value = it.isFocused },
            decorationBox = { inner ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(M13Style.field)
                        .background(fieldColor).border(if (focused.value) 2.dp else 1.dp, if (error != null) c.danger else if (focused.value) c.accent else c.line, M13Style.field)
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (leading != null) {
                        Text(leading, color = c.muted, fontSize = 14.sp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = c.muted, fontSize = 14.sp)
                        inner()
                    }
                    if (suffix != null) Text(suffix, color = c.muted, fontSize = 12.sp)
                }
            }
        )
        if (error != null) Text(error, color = c.danger, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 5.dp))
    }
}

@Composable
fun M5SearchField(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String = "搜索") {
    val c = LocalM5Colors.current
    Row(
        modifier.fillMaxWidth().heightIn(min = 50.dp).clip(M13Style.field).background(c.surface)
            .border(1.dp, c.line, M13Style.field).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        M5Icon("search", tint = c.muted, size = 18.dp)
        Spacer(Modifier.width(9.dp))
        BasicTextField(
            value = value, onValueChange = onChange, singleLine = true,
            textStyle = TextStyle(color = c.ink, fontSize = 14.sp),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                if (value.isEmpty()) Text(placeholder, color = c.muted.copy(alpha = 0.8f), fontSize = 13.sp)
                inner()
            }
        )
    }
}

/** Select-like field that opens a Material dropdown; used for accounts, credit products and options. */
@Composable
fun M5SelectField(
    label: String?,
    value: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "请选择",
    enabled: Boolean = true
) {
    val c = LocalM5Colors.current
    var open by remember { mutableStateOf(false) }
    Column(modifier) {
        if (label != null) Text(label, color = c.sub, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 6.dp))
        Box {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(M13Style.field)
                    .background(c.bg).border(1.dp, c.line, M13Style.field)
                    .m5Pressable(enabled = enabled, shape = M13Style.field, onClick = { open = true })
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(value.ifBlank { placeholder }, color = if (value.isBlank()) c.muted else c.ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
                M5Icon("down", tint = c.muted, size = 17.dp)
            }
            DropdownMenu(
                expanded = open, onDismissRequest = { open = false },
                containerColor = c.surface, shape = RoundedCornerShape(14.dp)
            ) {
                options.forEach { (key, text) ->
                    DropdownMenuItem(
                        text = { Text(text, color = c.ink, fontSize = 14.sp) },
                        onClick = { open = false; onSelect(key) }
                    )
                }
            }
        }
    }
}

// ---------- category icon mapping ----------

data class M5CatStyle(val icon: String, val key: String)

@Composable
fun m5CatStyle(category: String?, type: TxType): M5CatStyle {
    val cat = category.orEmpty()
    return when {
        cat.contains("水电") -> M5CatStyle("plug", "food")
        cat.contains("房租") || cat.contains("居住") -> M5CatStyle("house", "food")
        cat.contains("咖啡") -> M5CatStyle("coffee", "coffee")
        cat.contains("餐") || cat.contains("食") || cat.contains("外卖") -> M5CatStyle("food", "food")
        cat.contains("购物") || cat.contains("超市") || cat.contains("日用") -> M5CatStyle("shopping", "shopping")
        cat.contains("交通") || cat.contains("地铁") || cat.contains("出行") || cat.contains("打车") -> M5CatStyle("transit", "transit")
        cat.contains("学习") || cat.contains("书") || cat.contains("教育") -> M5CatStyle("book", "book")
        cat.contains("收入") || cat.contains("工资") || cat.contains("薪") -> M5CatStyle("salary", "salary")
        cat.contains("还款") -> M5CatStyle("credit", "credit")
        cat.contains("转账") -> M5CatStyle("transfer", "transfer")
        type == TxType.INCOME -> M5CatStyle("salary", "salary")
        type == TxType.REPAYMENT -> M5CatStyle("credit", "credit")
        type == TxType.TRANSFER -> M5CatStyle("transfer", "transfer")
        type == TxType.REFUND_CASH || type == TxType.REFUND_CREDIT -> M5CatStyle("refresh", "refund")
        type == TxType.EXPENSE_CREDIT -> M5CatStyle("credit", "credit")
        else -> M5CatStyle("food", "food")
    }
}

@Composable
fun M5CatIcon(category: String?, type: TxType, size: Dp = 39.dp) {
    val style = m5CatStyle(category, type)
    val tone = when (style.key) {
        "food", "coffee" -> M13Tone.Amber
        "salary", "transit", "refund" -> M13Tone.Mint
        "credit", "book", "shopping" -> M13Tone.Violet
        else -> M13Tone.Neutral
    }
    M13Spot(style.icon, tone, size)
}

fun m5TypeLabel(type: TxType): String = when (type) {
    TxType.EXPENSE_CASH -> "现金支出"
    TxType.EXPENSE_CREDIT -> "信用消费"
    TxType.INCOME -> "收入"
    TxType.TRANSFER -> "转账"
    TxType.REPAYMENT -> "信用还款"
    TxType.REFUND_CASH, TxType.REFUND_CREDIT -> "退款"
    else -> "记录"
}

fun m5TypeShort(type: TxType): String = when (type) {
    TxType.EXPENSE_CASH -> "支出"
    TxType.EXPENSE_CREDIT -> "信用消费"
    TxType.INCOME -> "收入"
    TxType.TRANSFER -> "转账"
    TxType.REPAYMENT -> "还款"
    TxType.REFUND_CASH, TxType.REFUND_CREDIT -> "退款"
    else -> "记录"
}

/** M6.1：反向冲销交易（如撤销还款）的展示标题；普通交易沿用商户/分类/类型。 */
fun m5TxTitle(item: TxListItem): String =
    if (item.reversalOfTxId != null) "撤销还款"
    else item.merchant?.takeIf { it.isNotBlank() }
        ?: item.category?.takeIf { it.isNotBlank() }
        ?: m5TypeShort(item.type)

/** M6.1：是否反向冲销交易（撤销还款产生的正向交易）。 */
fun m5IsReversal(item: TxListItem): Boolean = item.reversalOfTxId != null

/** M6.1：是否被反向冲销的原记录（原还款仍为 POSTED，但已有冲销交易）。 */
fun m5IsReversedByReversal(item: TxListItem): Boolean =
    item.reversalOfTxId == null && item.reversedByTxId != null

/** M6.1：行金额文案：反向冲销显示正向 +¥x；其余沿用 txSigned。 */
fun m5TxAmountText(item: TxListItem): String =
    if (item.reversalOfTxId != null) "+${M5Format.yuan(item.amountCents)}" else M5Format.txSigned(item.type, item.amountCents)

/** M6.1：行金额是否按“正向/收入”着色（反向冲销、收入、退款）。 */
fun m5TxAmountPositive(item: TxListItem): Boolean =
    item.reversalOfTxId != null || item.type == TxType.INCOME ||
        item.type == TxType.REFUND_CASH || item.type == TxType.REFUND_CREDIT

/** M6.1：行副标题：冲销/被冲销时说明配对关系 + 时间；普通交易沿用“来源 · 时间”。 */
fun m5TxSubtitle(item: TxListItem, todayEpochDay: Long, showDay: Boolean = true): String {
    val whenText = if (showDay) M5Format.relativeTime(item.occurredAt, todayEpochDay) else M5Format.time(item.occurredAt)
    return when {
        item.reversalOfTxId != null -> "冲销原还款 #${item.reversalOfTxId} · $whenText"
        item.reversedByTxId != null -> "由撤销还款 #${item.reversedByTxId} 冲销 · $whenText"
        else -> listOfNotNull(m5SourceLabel(item), whenText).joinToString(" · ")
    }
}

@Composable
fun M5TxRow(
    item: TxListItem,
    accountName: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    todayEpochDay: Long = M5Format.epochDay(),
    showDay: Boolean = true,
    tag: String? = null
) {
    val c = LocalM5Colors.current
    val reversed = item.status == TxStatus.REVERSED
    val isReversal = item.reversalOfTxId != null
    val reversedByReversal = m5IsReversedByReversal(item)
    val originalReversed = reversed || reversedByReversal
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier.fillMaxWidth().heightIn(min = 63.dp).clip(rowShape).m5Pressable(shape = rowShape, onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        M5CatIcon(item.merchant?.takeIf { it == "水电" || it == "房租" } ?: item.category, item.type, 39.dp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    m5TxTitle(item), color = if (originalReversed) c.muted else c.ink, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold,
                    textDecoration = if (reversedByReversal) TextDecoration.LineThrough else null,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                )
                if (isReversal) M5Tag("反向冲销", color = c.accent, background = c.softSurface)
                else if (originalReversed) M5Tag("已撤销", color = c.muted, background = c.softSurface)
                else if (tag != null) M5Tag(tag)
                if (item.historicalOnly) M5Tag("历史", color = c.muted, background = c.softSurface)
            }
            Text(
                if (showDay || originalReversed || isReversal) m5TxSubtitle(item, todayEpochDay, showDay)
                else listOf(M5Format.time(item.occurredAt), accountName.ifEmpty { m5SourceLabel(item) },
                    if ("FIXED_RESERVE" in item.fundingLabels) "固定支出" else m5TypeShort(item.type)).joinToString(" · "),
                color = c.muted, fontSize = 12.5.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
        Text(
            m5TxAmountText(item),
            color = when {
                isReversal -> c.positive
                originalReversed -> c.muted
                m5TxAmountPositive(item) -> c.positive
                else -> c.ink
            },
            fontSize = if (m5TxAmountText(item).length > 12) 13.sp else 16.sp, fontWeight = FontWeight.Bold,
            style = TextStyle(fontFeatureSettings="tnum"), modifier = Modifier.widthIn(max = 156.dp),
            textAlign = TextAlign.End, textDecoration = if (reversedByReversal) TextDecoration.LineThrough else null
        )
    }
}

// ---------- slanted ruler ("斜纹尺") ----------

/** 16-segment V3.2 ruler identity. */
private const val M5_RULER_SEGMENTS = 16

/**
 * Track alpha for the ruler. The old token (white 24%) was invisible on the light lime/blue/coral hero, which made
 * the bar read as a decorative stripe. heroInk at 18% is visible on both the light and the dark hero.
 */
private const val M5_RULER_TRACK_ALPHA = 0.18f

/** Slanted quad for one ruler segment (skew −13°, same as the V3.2 prototype). */
private fun rulerQuad(x: Float, w: Float, top: Float, bottom: Float, skew: Float): Path = Path().apply {
    moveTo(x + skew, top); lineTo(x + w + skew, top); lineTo(x + w, bottom); lineTo(x, bottom); close()
}

/**
 * Fills the ruler from [from] to [to] (fractions of the segment area, 0..1) by trimming whole and partial segments,
 * so the colored area is exactly proportional to the requested fraction. Gaps are not counted as fill.
 */
private fun DrawScope.drawRulerFill(from: Float, to: Float, color: Color, segments: Int, gap: Float, skew: Float) {
    if (segments <= 0) return
    val segW = (size.width - gap * (segments - 1)) / segments
    if (segW <= 0f) return
    val lo = from.coerceIn(0f, 1f)
    val hi = to.coerceIn(0f, 1f)
    if (hi <= lo) return
    for (i in 0 until segments) {
        val segStart = i.toFloat() / segments
        val segEnd = (i + 1).toFloat() / segments
        val a = maxOf(lo, segStart)
        val b = minOf(hi, segEnd)
        if (b <= a) continue
        val x = i * (segW + gap) + (a - segStart) * segments * segW
        val w = (b - a) * segments * segW
        drawPath(rulerQuad(x, w, 0f, size.height, skew), color)
    }
}

/**
 * Generic 16-segment slanted ruler for decorative/proportional previews (e.g. the theme swatch).
 * `ratio` is clamped 0..1. Default track uses heroInk at 18% so it stays visible on light AND dark heroes.
 */
@Composable
fun M5Ruler(
    ratio: Float,
    modifier: Modifier = Modifier,
    onColor: Color = LocalM5Colors.current.heroInk,
    offColor: Color = LocalM5Colors.current.heroInk.copy(alpha = M5_RULER_TRACK_ALPHA),
    height: Dp = 19.dp,
    segments: Int = M5_RULER_SEGMENTS,
    radius: Float = 0f
) {
    val r = ratio.coerceIn(0f, 1f)
    Canvas(modifier.fillMaxWidth().height(height)) {
        val gap = 3.dp.toPx()
        val skew = height.toPx() * 0.23f
        val segW = (size.width - gap * (segments - 1)) / segments
        if (segW <= 0f) return@Canvas
        for (i in 0 until segments) {
            drawPath(rulerQuad(i * (segW + gap), segW, 0f, size.height, skew), offColor)
        }
        drawRulerFill(0f, r, onColor, segments, gap, skew)
    }
}

/**
 * State-driven budget progress bar: an unmistakable proportional 16-segment slanted ruler.
 *
 * - Track is visible on light and dark heroes (heroInk 18% alpha); ZERO_QUOTA / NO_BUDGET draw the track only
 *   (never a fake full bar).
 * - UNUSED / PARTIAL: fill = used/quota in heroInk. NEAR (>= 85%): warning color. EXHAUSTED: full warning bar with
 *   an end tick.
 * - OVER: the bar spans max(used, quota). Spent-within-quota is heroInk up to [M5BudgetVisual.quotaRatioInOver];
 *   the overdrawn remainder is overInk; a surface-colored tick marks the quota boundary at
 *   [M5BudgetVisual.quotaMarkerRatio]. Example 133.60 / 74.95: 56% quota fill, tick, 44% overflow.
 * - Privacy variants are honoured: `stateOnly()` keeps the proportion, `hidden()` draws the empty track only.
 * - All geometry/semantics come from the passed [visual]; nothing is remembered, so refunds/undo/backdate/budget
 *   changes recompose immediately.
 */
@Composable
fun M5BudgetRuler(
    visual: M5BudgetVisual,
    modifier: Modifier = Modifier,
    height: Dp = 19.dp
) {
    val c = LocalM5Colors.current
    val track = c.heroInk.copy(alpha = M5_RULER_TRACK_ALPHA)
    val fill = when (visual.state) {
        M5BudgetVisualState.NEAR, M5BudgetVisualState.EXHAUSTED -> c.warning
        else -> c.heroInk
    }
    val overColor = c.overInk
    // Tick uses the surface token: white over the light hero, deep navy over the dark hero, visible on fill, gap and track.
    val tickColor = c.surface
    val description = visual.progressStateDescription
    Canvas(
        modifier.fillMaxWidth().height(height).semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(visual.progressValue, 0f..1f)
            contentDescription = description
        }
    ) {
        val gap = 3.dp.toPx()
        val skew = size.height * 0.23f
        val segments = M5_RULER_SEGMENTS
        val segW = (size.width - gap * (segments - 1)) / segments
        if (segW <= 0f) return@Canvas
        for (i in 0 until segments) {
            drawPath(rulerQuad(i * (segW + gap), segW, 0f, size.height, skew), track)
        }
        if (!visual.progressHidden) {
            when (visual.state) {
                M5BudgetVisualState.UNUSED,
                M5BudgetVisualState.NO_BUDGET,
                M5BudgetVisualState.ZERO_QUOTA -> Unit
                M5BudgetVisualState.PARTIAL,
                M5BudgetVisualState.NEAR,
                M5BudgetVisualState.EXHAUSTED -> drawRulerFill(0f, visual.fillRatio, fill, segments, gap, skew)
                M5BudgetVisualState.OVER -> {
                    val q = visual.quotaRatioInOver.coerceIn(0f, 1f)
                    if (q > 0f) drawRulerFill(0f, q, c.heroInk, segments, gap, skew)
                    if (q < 1f) drawRulerFill(q, 1f, overColor, segments, gap, skew)
                }
            }
            val marker = when (visual.state) {
                M5BudgetVisualState.OVER -> visual.quotaMarkerRatio
                M5BudgetVisualState.EXHAUSTED -> 1f
                else -> null
            }
            if (marker != null) {
                val tickW = 2.5.dp.toPx()
                val r = marker.coerceIn(0f, 1f)
                val idx = minOf((r * segments).toInt(), segments - 1)
                val local = r * segments - idx
                val rawX = idx * (segW + gap) + local * segW
                val x = rawX.coerceIn(tickW / 2f, size.width - tickW / 2f)
                drawRoundRect(
                    color = tickColor,
                    topLeft = Offset(x - tickW / 2f, 0f),
                    size = androidx.compose.ui.geometry.Size(tickW, size.height),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(tickW / 2f, tickW / 2f)
                )
            }
        }
    }
}

/**
 * Hero state chip derived from [M5BudgetVisual]. Over uses overInk, near/exhausted warning, everything else heroInk;
 * the background is a soft tint of the same semantic color so it reads on the hero gradient in light and dark modes.
 */
@Composable
fun M5BudgetStateChip(visual: M5BudgetVisual, modifier: Modifier = Modifier) {
    if (visual.stateChip.isBlank()) return
    val c = LocalM5Colors.current
    val (fg, bg) = when (visual.state) {
        M5BudgetVisualState.OVER -> c.overInk to c.overInk.copy(alpha = 0.13f)
        M5BudgetVisualState.NEAR, M5BudgetVisualState.EXHAUSTED -> c.warning to c.warning.copy(alpha = 0.16f)
        else -> c.heroInk to c.heroInk.copy(alpha = 0.10f)
    }
    Box(
        modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(visual.stateChip, color = fg, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, lineHeight = 13.sp, maxLines = 1)
    }
}

@Composable
fun M5Progress(ratio: Float, modifier: Modifier = Modifier, color: Color = LocalM5Colors.current.accent, height: Dp = 5.dp) {
    val track = LocalM5Colors.current.line
    Canvas(modifier.fillMaxWidth().height(height)) {
        val r = height.toPx() / 2f
        drawRoundRect(color = track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        val w = size.width * ratio.coerceIn(0f, 1f)
        if (w > 0f) drawRoundRect(color = color, size = androidx.compose.ui.geometry.Size(w, size.height), cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
    }
}

/** The legacy two-glow background only needs a frame clock in full motion. */
@Composable
fun M5HeroBox(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val c = LocalM5Colors.current
    val phase = if (LocalM5ControlMotion.current == M5Motion.FULL) {
        rememberInfiniteTransition(label = "m5Hero").animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(20000, easing = LinearEasing), RepeatMode.Reverse),
            label = "m5HeroPhase"
        ).value
    } else .35f
    Box(
        modifier = modifier.drawBehind {
            drawRect(color = c.hero)
            val softCenter = Offset(size.width * (0.13f + 0.07f * phase), size.height * (0.20f + 0.06f * phase))
            drawRect(
                Brush.radialGradient(
                    colors = listOf(c.soft.copy(alpha = 0.98f), c.soft.copy(alpha = 0f)),
                    center = softCenter, radius = size.maxDimension * 0.78f
                )
            )
            val glowCenter = Offset(size.width * (0.97f - 0.07f * phase), size.height * (0.42f + 0.05f * phase))
            drawRect(
                Brush.radialGradient(
                    colors = listOf(c.glow.copy(alpha = 0.92f), c.glow.copy(alpha = 0f)),
                    center = glowCenter, radius = size.maxDimension * 0.74f
                )
            )
        },
        content = content
    )
}

// ---------- M6 今日页组件（不改变以上 M5 组件签名） ----------

@Composable
fun M6HeroBox(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val c = LocalM5Colors.current
    val (a, b, end) = m6HeroGradient(c.themeIndex, c.dark)
    Box(modifier.background(Brush.linearGradient(listOf(a, b, end))), content = content)
}

/**
 * M6 今日页进度条（圆角胶囊）：几何完全沿用 [M5BudgetVisual] 的语义——
 * - 非超支：0..inkRatio 为深蓝填充（= used/quota）；used<=0/额度为 0 时只有轨道，绝不画假满条；
 * - 超支：0..inkRatio 为额度内已用（quota / max(used, quota)），inkRatio..inkRatio+overRatio 为超支区（overInk），
 *   额度边界处画一条 [tickColor] 刻度；
 * - 用尽：整条填充 + 右端刻度；
 * - [inkRatio]/[overRatio]/[markerAlpha] 可传入动画中间帧，实现与金额同步的 480ms/150ms 过渡。
 */
@Composable
fun M6ProgressBar(
    inkRatio: Float,
    overRatio: Float,
    markerRatio: Float?,
    markerAlpha: Float,
    modifier: Modifier = Modifier,
    height: Dp = 9.dp,
    description: String? = null,
    progressValue: Float? = null,
    trackColor: Color = LocalM5Colors.current.heroInk.copy(alpha = 0.14f),
    inkColor: Color = LocalM5Colors.current.heroInk,
    overColor: Color = LocalM5Colors.current.overInk,
    tickColor: Color = LocalM5Colors.current.surface
) {
    val sem = if (description != null || progressValue != null) {
        Modifier.semantics {
            if (description != null) contentDescription = description
            if (progressValue != null) progressBarRangeInfo = ProgressBarRangeInfo(progressValue, 0f..1f)
        }
    } else Modifier
    Canvas(modifier.fillMaxWidth().height(height).then(sem)) {
        val r = size.height / 2f
        val cr = androidx.compose.ui.geometry.CornerRadius(r, r)
        val ink = inkRatio.coerceIn(0f, 1f) * size.width
        val over = overRatio.coerceIn(0f, 1f) * size.width
        val total = (ink + over).coerceAtMost(size.width)
        drawRoundRect(color = trackColor, cornerRadius = cr)
        if (total > 0f) {
            if (over > 0f) {
                // 先画整段超支色，再叠额度内深蓝：交界处连续无缺口，右端保持圆角。
                drawRoundRect(
                    color = overColor,
                    topLeft = Offset(0f, 0f),
                    size = androidx.compose.ui.geometry.Size(total, size.height),
                    cornerRadius = cr
                )
            }
            if (ink > 0f) {
                drawRoundRect(
                    color = inkColor,
                    topLeft = Offset(0f, 0f),
                    size = androidx.compose.ui.geometry.Size(ink, size.height),
                    cornerRadius = cr
                )
            }
        }
        val mr = markerRatio
        if (mr != null && markerAlpha > 0f) {
            val tickW = 2.5.dp.toPx()
            val x = (mr.coerceIn(0f, 1f) * size.width).coerceIn(tickW / 2f, size.width - tickW / 2f)
            drawRoundRect(
                color = tickColor.copy(alpha = tickColor.alpha * markerAlpha.coerceIn(0f, 1f)),
                topLeft = Offset(x - tickW / 2f, 0f),
                size = androidx.compose.ui.geometry.Size(tickW, size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(tickW / 2f, tickW / 2f)
            )
        }
    }
}

/** M6 今日页交易行：分类图标 + 商户/分类 + “渠道/来源 · 时间” + 金额 + 箭头（按 home.png）。 */
@Composable
fun M6TxRow(
    item: TxListItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    account: String = "",
    todayEpochDay: Long = M5Format.epochDay()
) {
    val c = LocalM5Colors.current
    val reversed = item.status == TxStatus.REVERSED
    val isReversal = item.reversalOfTxId != null
    val reversedByReversal = m5IsReversedByReversal(item)
    val originalReversed = reversed || reversedByReversal
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier.fillMaxWidth().heightIn(min = 60.dp).clip(rowShape).m5Pressable(shape = rowShape, onClick = onClick).padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        M13Spot(m5CatStyle(item.category,item.type).icon, M13Tone.Neutral, 38.dp)
        Column(Modifier.weight(1f)) {
            Text(
                m5TxTitle(item), color = if (originalReversed) c.muted else c.ink,
                fontSize = 15.sp, fontWeight = FontWeight.Bold, lineHeight = 19.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                if (isReversal || reversedByReversal) m5TxSubtitle(item, todayEpochDay) else M5Format.time(item.occurredAt) + " · " + account.ifBlank { item.channel ?: m5SourceLabel(item) },
                color = c.muted, fontSize = 12.5.sp, lineHeight = 16.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
            )
        }
        Text(
            m5TxAmountText(item),
            color = when {
                isReversal -> c.positive
                originalReversed -> c.muted
                m5TxAmountPositive(item) -> c.positive
                else -> c.ink
            },
            fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            textDecoration = if (reversedByReversal) TextDecoration.LineThrough else null
        )
        M5Icon("chev", tint = if (originalReversed) c.muted else c.ink, size = 15.dp)
    }
}
