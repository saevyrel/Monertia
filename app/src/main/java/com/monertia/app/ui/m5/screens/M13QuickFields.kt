package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.AccountView
import com.monertia.app.data.QuickAddPreview
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.Money

private val decimalInput = Regex("[0-9]+(?:[.][0-9]{0,2})?")
internal fun quickAmount(input: String): Long? = input.takeIf { it.length <= 18 && decimalInput.matches(it) }
    ?.let { Money.parseYuan(it) }?.takeIf { it > 0 }

@Composable
private fun Modifier.amountLight(): Modifier {
    val c = LocalM5Colors.current
    return drawWithCache {
        val base = Brush.linearGradient(listOf(lerp(c.surface, c.glow, if (c.dark) .15f else .22f), c.surface),
            Offset.Zero, Offset(size.width*.16f,size.height*.86f))
        val w = minOf(size.width * .54f, 184.dp.toPx())
        val y = 17.dp.toPx()
        val tint = if (c.dark) c.brand else c.hero
        val mint = c.glow
        val a = Offset(size.width - w*.55f, y)
        val b = Offset(size.width - w*.36f, y)
        val glowA = Brush.radialGradient(listOf(tint.copy(alpha=.28f), tint.copy(alpha=0f)), a, w*.37f)
        val glowB = Brush.radialGradient(listOf(mint.copy(alpha=.32f), mint.copy(alpha=0f)), b, w*.32f)
        onDrawBehind {
            drawRect(base)
            scale(1f, 15.dp.toPx()/(w*.37f), a) { drawCircle(glowA,w*.37f,a) }
            scale(1f, 15.dp.toPx()/(w*.32f), b) { drawCircle(glowB,w*.32f,b) }
        }
    }
}

@Composable
internal fun QuickAmountField(
    label: String, value: String, enabled: Boolean, impact: String,
    onChange: (String) -> Unit, invalid: Boolean, showImpact: (() -> Unit)?,
    compact: Boolean = false, request: FocusRequester? = null
) {
    val c = LocalM5Colors.current
    var focused by remember { mutableStateOf(false) }
    val requester = request ?: remember { FocusRequester() }
    Column(if (compact) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().amountLight().padding(horizontal = 19.dp).padding(top = 18.dp, bottom = 14.dp)) {
        Text(label, color = if (compact) c.brand else c.sub, fontSize = 13.sp, lineHeight = 20.sp, fontWeight = if (compact) FontWeight.Bold else FontWeight.Medium)
        Row(Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 62.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("¥", color = c.brand, fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end=8.dp))
            val large = LocalDensity.current.fontScale > 1.12f
            val fs = when {
                value.length > 10 -> if (large) 17 else 21
                value.length > 8 -> if (large) 21 else 25
                value.length > 6 -> if (large) 25 else 32
                else -> if (large) 35 else 43
            }
            BasicTextField(value, { onChange(it.replace('。','.').replace('．','.')) },
                enabled = enabled, singleLine = true,
                textStyle = TextStyle(color = c.brand, fontFeatureSettings="tnum", fontSize=fs.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = (-.9).sp),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f).focusRequester(requester).onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = label },
                decorationBox = { input ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 55.dp), contentAlignment = Alignment.CenterStart) {
                        if (value.isBlank()) Text("0.00", color = c.sub.copy(alpha = .63f), fontSize = fs.sp, fontWeight = FontWeight.Bold)
                        input()
                    }
                })
            if (enabled) Box(Modifier.size(48.dp).clip(RoundedCornerShape(24.dp)).m5Pressable(shape = RoundedCornerShape(24.dp)) { requester.requestFocus() },
                contentAlignment = Alignment.CenterEnd) {
                M5Icon("edit", if (focused) c.brand else c.sub, 21.dp, "输入金额")
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(when {
            invalid -> c.danger
            focused -> c.brand
            else -> Color.Transparent
        }))
        val impactShape = RoundedCornerShape(10.dp)
        if (impact.isNotBlank()) Row(Modifier.fillMaxWidth().then(if (showImpact != null) Modifier.clip(impactShape).m5Pressable(shape = impactShape, onClick = showImpact) else Modifier)
            .padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(impact, Modifier.weight(1f), color = if (invalid) c.danger else c.sub, fontSize = 13.5.sp, lineHeight = 20.sp)
            if (showImpact != null) M5Icon("chev", c.sub, 14.dp, "试算详情")
        }
    }
}

@Composable
internal fun QuickImpact(p: QuickAddPreview) {
    fun delta(a: Long, b: Long) = M5Format.signedMoney(a) +
        if (a == b) "（不变）" else " → ${M5Format.signedMoney(b)}"
    fun duration(days: Int?) = days?.let { "$it 天" } ?: "—"
    Column {
        if (p.kind == "CREDIT") M5KV("信用消费", M5Format.yuan(p.amountCents))
        if (p.kind == "TRANSFER") StatNote("账户间转账不计入消费")
        M5KV("今天剩余", delta(p.remainingBeforeCents, p.remainingAfterCents))
        M5Divider()
        M5KV("今日额度", delta(p.planBeforeCents, p.planAfterCents))
        M5Divider()
        M5KV("预计可用", duration(p.runwayBeforeDays) +
            if (p.runwayBeforeDays == p.runwayAfterDays) "（不变）" else " → ${duration(p.runwayAfterDays)}")
    }
}

@Composable
internal fun QuickAccount(
    label: String, choices: List<AccountView>, selected: Long?, enabled: Boolean,
    sheet: M5SheetController, onSelect: (Long) -> Unit
) {
    val c = LocalM5Colors.current
    val current = choices.firstOrNull { it.id == selected }
    val rowShape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(rowShape).m5Pressable(enabled && choices.isNotEmpty(), shape = rowShape) {
        sheet.show(label) { done ->
            Column {
                choices.forEachIndexed { i, account ->
                    if (i > 0) M5Divider()
                    val choiceShape = RoundedCornerShape(12.dp)
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(choiceShape).semantics { this.selected = account.id == selected }
                        .m5Pressable(shape = choiceShape) { onSelect(account.id); done() }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        M13Spot(if (account.kind.name == "CREDIT") "credit" else "wallet", M13Tone.Mint)
                        Column(Modifier.weight(1f)) {
                            Text(account.name, color = c.ink, fontWeight = FontWeight.Bold)
                            if (account.kind.name == "CASH") Text(M5Format.signedMoney(account.balanceCents), fontSize = 12.sp, color = c.sub)
                        }
                        if (account.id == selected) M5Icon("check", contentDescription = "已选")
                    }
                }
            }
        }
    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(label, color = c.ink, fontSize = 15.sp)
        Text(current?.name ?: if (choices.isEmpty()) "无可选账户" else "请选择", Modifier.weight(1f),
            textAlign = TextAlign.End, color = c.brand, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        M5Icon("chev",c.brand,16.dp)
    }
}

@Composable
internal fun QuickCategory(
    cats: List<M5Cat>, selected: String, income: Boolean,
    enabled: Boolean, sheet: M5SheetController, onSelect: (String) -> Unit
) {
    val c = LocalM5Colors.current
    val visible = if (income) cats else cats.take(4) + M5Cat("all", "更多", "more")
    val columns = if (income && (LocalDensity.current.fontScale > 1.1f || cats.size > 6 ||
            androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 350)) 3 else visible.size
    M5Divider(Modifier.padding(horizontal = 19.dp))
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(top = 8.dp, bottom = 14.dp)) {
        visible.chunked(columns).forEach { row ->
            Row {
                row.forEach { cat ->
                    val more = cat.key == "all"
                    val chosen = if (more) selected.isNotBlank() && cats.take(4).none { it.label == selected } else selected == cat.label
                    val title = if (more && chosen) selected else cat.label
                    val catShape = RoundedCornerShape(14.dp)
                    Column(Modifier.weight(1f).heightIn(min = 78.dp).clip(catShape).semantics { this.selected = chosen }
                        .m5Pressable(enabled, shape = catShape) {
                            if (!more) onSelect(cat.label)
                            else sheet.show("选择分类") { done ->
                                M13Group {
                                    cats.forEachIndexed { i, value ->
                                        M13Row(value.icon, value.label, first = i == 0,
                                            tail = if (value.label == selected) "已选" else "") {
                                            onSelect(value.label)
                                            done()
                                        }
                                    }
                                }
                            }
                        }.padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)) {
                        Box(Modifier.size(41.dp).clip(RoundedCornerShape(15.dp))
                            .then(if (chosen) Modifier.background(Brush.linearGradient(listOf(c.soft,c.glow))) else Modifier.background(c.softSurface)),
                            contentAlignment = Alignment.Center) {
                            M5Icon(if (more && chosen) cats.firstOrNull { it.label == selected }?.icon ?: "more" else cat.icon,
                                tint = if (chosen) c.heroInk else c.brand, size = 22.dp,
                                contentDescription = if (more && chosen) "更多分类" else null)
                        }
                        Text(title, fontSize = 13.5.sp, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium,
                            color = if (chosen) c.ink else c.sub, lineHeight = 19.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
