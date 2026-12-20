package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.R
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.importing.ParsedStatement
import com.monertia.core.importing.StatementChannel
import java.time.Instant
import java.time.ZoneId

@Composable
internal fun ImportSources(ui: M5Ui, enabled: Boolean, choose: (StatementChannel) -> Unit, batches: () -> Unit) {
    val c = LocalM5Colors.current
    M13Section("账单文件")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(StatementChannel.WECHAT, StatementChannel.ALIPAY).forEach { channel ->
            val wechat = channel == StatementChannel.WECHAT
            val colors = if (wechat) listOf(c.glow.copy(alpha = .2f), c.surface)
                else listOf(c.softSurface, c.surface)
            Column(Modifier.weight(1f).clip(M13Style.paper).background(c.surface)
                .background(Brush.linearGradient(colors)).m5Pressable(enabled, shape = M13Style.paper) { choose(channel) }
                .padding(horizontal = 17.dp, vertical = 19.dp)) {
                Image(painterResource(if (wechat) R.drawable.m13_wechat else R.drawable.m13_alipay),
                    contentDescription = null, modifier = Modifier.size(44.dp).aspectRatio(1f))
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (wechat) "微信" else "支付宝", color = c.ink, fontWeight = FontWeight.Bold,
                            fontSize = 17.sp, lineHeight = 24.sp)
                        Text(if (wechat) "XLSX" else "CSV", color = c.sub, fontSize = 14.sp)
                    }
                    M5Icon("chev", c.sub, 16.dp)
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    M13Section("截图识别")
    M13Group {
        M13Row("layers", "截图 · 月表与分期", first = true, tone = M13Tone.Mint, minHeight = 54.dp) {
            if (enabled) ui.go(M5Route.Scan)
        }
        M13Row("picture", "截图 · 单笔收支", tone = M13Tone.Mint, minHeight = 54.dp) {
            if (enabled) ui.go(M5Route.Receipt)
        }
    }
    Spacer(Modifier.height(8.dp))
    M13Section("补记与记录")
    M13Group {
        M13Row("bell", "扫描通知栏", first = true, tone = M13Tone.Mint, minHeight = 54.dp) {
            if (enabled) ui.go(M5Route.RecoverNotifications)
        }
        M13Row("clock", "历史批次", tone = M13Tone.Mint, minHeight = 54.dp) { if (enabled) batches() }
    }
}

@Composable
internal fun ImportSteps(step: Int) {
    val c = LocalM5Colors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("账户", "余额", "预览").forEachIndexed { i, label ->
            val current = step == i + 1
            if (i > 0) Box(Modifier.weight(1f).height(1.dp).background(c.line))
            Box(Modifier.size(26.dp).background(if (current) c.brand else c.softSurface, CircleShape),
                contentAlignment = Alignment.Center) {
                if (step > i + 1) M5Icon("check", c.brand, 16.dp, "已完成")
                else Text((i + 1).toString(), color = if (current) c.onBrand else c.sub,
                    fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Text(label, Modifier.semantics { selected = current }, color = if (current) c.ink else c.sub,
                fontWeight = if (current) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp)
        }
    }
}

@Composable
internal fun ImportTitle(channel: String, name: String, parsed: ParsedStatement?) {
    val c = LocalM5Colors.current
    val dates = remember(parsed) {
        val times = parsed?.rows.orEmpty().mapNotNull { r -> r.occurredAt.takeIf { it > 0 } }
        fun day(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()
        if (times.isEmpty()) "" else listOf(day(times.min()), day(times.max())).distinct().joinToString(" 至 ") + " · "
    }
    Text(channel, color = c.ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    M13Hint("$dates${parsed?.rows?.size ?: 0} 行\n$name")
    if (parsed?.channel == StatementChannel.UNKNOWN) M13Hint("兼容格式，提交前请逐行核对。")
    if (!parsed?.warnings.isNullOrEmpty()) M13FormError("${parsed!!.warnings.size} 条提示 · " +
        parsed.warnings.take(2).joinToString("，").take(160))
}

@Composable
internal fun ImportAccount(label: String, account: AccountView?, choose: () -> Unit) {
    val c = LocalM5Colors.current
    val accountShape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().clip(accountShape).m5Pressable(shape = accountShape, onClick = choose)) {
        Text(label, color = c.sub, fontSize = 14.sp, lineHeight = 21.sp)
        Row(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = 50.dp).clip(M13Style.field)
            .background(c.bg).border(1.dp, c.line, M13Style.field).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(account?.let { "${it.name} · ${M5Format.signedMoney(it.balanceCents)}" } ?: "待选择",
                Modifier.weight(1f), color = c.ink, fontSize = 14.sp, lineHeight = 20.sp)
            M5Icon("down", c.sub, 16.dp)
        }
    }
}

internal fun ImportPreviewRow.matchesFilter(filter: String) = when (filter) {
    "difference" -> check == StatementCheck.DIFFERENCE
    "missing" -> check == StatementCheck.MISSING
    "review" -> check == StatementCheck.REVIEW
    "recorded" -> check == StatementCheck.RECORDED
    "import" -> action == ImportRowAction.IMPORT || action == ImportRowAction.CREDIT_HISTORY
    "skip" -> action == ImportRowAction.SKIP
    "issue" -> action == ImportRowAction.DUPLICATE || action == ImportRowAction.NEED_ACCOUNT
    else -> true
}

@Composable
internal fun ImportFilters(options: List<Pair<String, String>>, filter: String, choose: (String) -> Unit) {
    val c = LocalM5Colors.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val columns = if (maxWidth.value / LocalDensity.current.fontScale < 320f) 2 else 4
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            options.chunked(columns).forEach { group ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    group.forEach { (key, label) ->
                        val active = key == filter
                        val chipShape = RoundedCornerShape(14.dp)
                        Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(chipShape)
                            .background(if (active) c.brand else c.surface).semantics { selected = active }
                            .m5Pressable(shape = chipShape) { choose(key) }.padding(horizontal = 3.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center) {
                            Text(label, color = if (active) c.onBrand else c.ink, fontSize = 12.sp,
                                lineHeight = 17.sp, textAlign = TextAlign.Center,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}

/** An account override is local to one row. Never opt a previously declined row back in. */
internal fun retainedImportSelection(
    previous: List<ImportPreviewRow>, updated: List<ImportPreviewRow>,
    selected: Set<Int>, decisions: Map<Int, ImportResolution>
): Pair<Set<Int>, Map<Int, ImportResolution>> {
    val keep = mutableSetOf<Int>()
    val reviews = mutableMapOf<Int, ImportResolution>()
    for (row in updated) {
        if (row.index !in selected) continue
        val old = previous.getOrNull(row.index) ?: continue
        if (row.row != old.row || row.index != old.index) continue
        if (old.preselected && row.preselected) keep.add(row.index)
        else if (row.needsReview && old == row) {
            val answer = decisions[row.index] ?: continue
            keep.add(row.index)
            reviews[row.index] = answer
        }
    }
    return keep to reviews
}

@Composable
internal fun ImportLine(
    row: ImportPreviewRow, title: String, amount: String, note: String, selected: Boolean,
    enabled: Boolean, onToggle: ((Boolean) -> Unit)?, change: (() -> Unit)?, reset: (() -> Unit)?, account: String,
    extra: @Composable ColumnScope.() -> Unit
) {
    val c = LocalM5Colors.current
    val n = row.index + 1
    val tone = when {
        row.check == StatementCheck.DIFFERENCE || row.action == ImportRowAction.NEED_ACCOUNT -> c.warning
        row.check == StatementCheck.MISSING || row.action == ImportRowAction.CREDIT_HISTORY -> c.positive
        else -> c.brand
    }
    val label = row.check?.label ?: when (row.action) {
        ImportRowAction.DUPLICATE -> "重复"
        ImportRowAction.SKIP -> "跳过"
        ImportRowAction.NEED_ACCOUNT -> "待选账户"
        ImportRowAction.CREDIT_HISTORY -> "仅补历史"
        ImportRowAction.IMPORT -> if (row.historical) "历史记录" else "可导入"
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp).m13Paper(false)
        .then(if (selected) Modifier.border(1.dp, c.brand.copy(alpha = .32f), M13Style.paper) else Modifier)
        .padding(horizontal = 14.dp).padding(top = 13.dp, bottom = 8.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth.value / LocalDensity.current.fontScale < 216 || amount.length > 14
            val heading: @Composable (Modifier) -> Unit = { modifier ->
                Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(n.toString(), color = c.sub, fontSize = 13.sp)
                    Text(title, color = c.ink, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold)
                }
            }
            val money: @Composable () -> Unit = {
                Text(amount, color = if (amount.startsWith("+")) c.positive else c.ink,
                    fontSize = 17.sp, fontWeight = FontWeight.Bold, lineHeight = 23.sp,
                    style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
            }
            if (stacked) Column { heading(Modifier.fillMaxWidth()); money() }
            else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) { heading(Modifier.weight(1f)); money() }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = if (onToggle != null) 48.dp else 38.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Text(label, Modifier.clip(M13Style.field).background(tone.copy(alpha = .09f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                    color = tone, fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 16.sp)
            }
            if (onToggle != null) {
                val checkShape = RoundedCornerShape(10.dp)
                Row(Modifier.heightIn(min = 48.dp).clip(checkShape).m5Toggleable(selected, enabled = enabled,
                    role = Role.Checkbox, shape = checkShape, onValueChange = onToggle).padding(start = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Checkbox(selected, null, enabled = enabled, colors = CheckboxDefaults.colors(
                        checkedColor = c.brand, uncheckedColor = c.sub, checkmarkColor = c.onBrand))
                    Text("选中本行", color = c.ink, fontSize = 13.sp)
                }
            }
        }
        M13Hint(note, Modifier.padding(bottom = 7.dp))
        if (change != null) {
            M5Divider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val mapShape = RoundedCornerShape(10.dp)
                Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(mapShape).m5Pressable(enabled, shape = mapShape, onClick = change),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("本行账户", color = c.ink, fontSize = 13.sp)
                    Text(account.ifBlank { "待选择" }, Modifier.weight(1f), color = c.brand,
                        fontWeight = FontWeight.SemiBold, fontSize = 13.sp, textAlign = TextAlign.End)
                    M5Icon("down", c.brand, 15.dp)
                }
                Box(Modifier.size(48.dp).clip(CircleShape).m5Pressable(enabled && reset != null, shape = CircleShape) { reset?.invoke() },
                    contentAlignment = Alignment.Center) {
                    M5Icon("refund", if (reset == null) c.muted else c.ink, 18.dp, "第 $n 行恢复默认映射")
                }
            }
        }
        extra()
    }
}

@Composable
internal fun ImportChoice(
    label: String, active: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit
) {
    val c = LocalM5Colors.current
    Box(modifier.heightIn(min = 48.dp).clip(M13Style.field).background(if (active) c.brand else c.softSurface)
        .semantics { selected = active }.m5Pressable(enabled, shape = M13Style.field, onClick = onClick)
        .padding(horizontal = 6.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Text(label, color = if (active) c.onBrand else c.ink, fontSize = 13.sp, lineHeight = 18.sp,
            textAlign = TextAlign.Center, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
    }
}
