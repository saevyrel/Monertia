@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.m13Hero
import androidx.compose.ui.draw.drawBehind
import android.app.DatePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import java.time.LocalDate

/**
 * M6 信用/月付/分期/纠错/试算共用的小组件（沿用 M5 主题与组件，不另起设计体系）。
 */

/** 产品徽标：花 / JD / 月 / 首字；语义色键映射到当前主题（浅色/深色自动适配）。 */
@Composable
fun M6CreditBadgeBox(badge: M6CreditBadge, size: Dp = 40.dp) {
    val c = LocalM5Colors.current
    val (bg, fg) = when (badge.tone) {
        M6CreditBadge.TONE_BLUE -> c.catTransitBg to c.catTransitFg
        M6CreditBadge.TONE_RED -> c.danger.copy(alpha = 0.13f) to c.danger
        M6CreditBadge.TONE_YELLOW -> c.catFoodBg to c.catFoodFg
        M6CreditBadge.TONE_PURPLE -> c.catCoffeeBg to c.catCoffeeFg
        M6CreditBadge.TONE_GREEN -> c.catShoppingBg to c.catShoppingFg
        else -> c.softSurface to c.accent
    }
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.34f)).background(bg),
        contentAlignment = Alignment.Center
    ) {
        Text(
            badge.text, color = fg,
            fontSize = if (badge.text.length >= 2) (size.value * 0.37f).sp else (size.value * 0.43f).sp,
            fontWeight = FontWeight.Bold, maxLines = 1
        )
    }
}

/** 通用可点列表行：徽标 + 标题/副标题 + 右侧金额/说明 + 箭头（对应 credit.png 的产品行与核对行）。 */
@Composable
fun M6CreditListRow(
    badge: M6CreditBadge,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingText: String? = null,
    trailingColor: Color = LocalM5Colors.current.brand,
    trailingEmphasis: Boolean = false,
    icon: String? = null,
    showChevron: Boolean = true,
    titleTag: String? = null,
    subtitleColor: Color = LocalM5Colors.current.muted,
    enabled: Boolean = true
) {
    val c = LocalM5Colors.current
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 60.dp).clip(rowShape)
            .m5Pressable(enabled = enabled, role = Role.Button, shape = rowShape, onClick = onClick)
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        if (badge.text.isNotBlank()) {
            M6CreditBadgeBox(badge)
        } else if (icon != null) {
            Box(Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(c.softSurface), contentAlignment = Alignment.Center) {
                M5Icon(icon, tint = c.accent, size = 20.dp)
            }
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    title, color = c.ink, fontSize = 14.5.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                )
                if (titleTag != null) M6Pill(titleTag, tone = M6PillTone.NEUTRAL)
            }
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle, color = subtitleColor, fontSize = 12.sp, lineHeight = 17.sp,
                    modifier = Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (trailingText != null) {
            Text(
                trailingText, color = trailingColor,
                fontSize = if (trailingEmphasis) 15.sp else 13.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, textAlign = TextAlign.End
            )
        }
        if (showChevron) M5Icon("chev", tint = c.muted, size = 15.dp)
    }
}

/** 圆角胶囊芯片（jd.png 的「12 月无需还款」、核对状态标签等）。 */
enum class M6PillTone { NEUTRAL, ACTIVE, DANGER, SUCCESS, WARNING }

@Composable
fun M6Pill(text: String, modifier: Modifier = Modifier, tone: M6PillTone = M6PillTone.NEUTRAL) {
    val c = LocalM5Colors.current
    val (bg, fg) = when (tone) {
        M6PillTone.NEUTRAL -> c.softSurface to c.sub
        M6PillTone.ACTIVE -> c.accent.copy(alpha = 0.12f) to c.accent
        M6PillTone.DANGER -> c.danger.copy(alpha = 0.12f) to c.danger
        M6PillTone.SUCCESS -> c.positive.copy(alpha = 0.13f) to c.positive
        M6PillTone.WARNING -> c.warning.copy(alpha = 0.14f) to c.warning
    }
    Box(
        modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Bold, lineHeight = 14.sp, maxLines = 1)
    }
}

/** 顶部两块并排的操作瓦片（截图导入 / 记录还款）。 */
@Composable
fun M6ActionTile(
    icon: String,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val c = LocalM5Colors.current
    val chipShape = RoundedCornerShape(16.dp)
    Row(
        modifier.heightIn(min = 52.dp).clip(chipShape).background(c.softSurface)
            .m5Pressable(enabled = enabled, role = Role.Button, shape = chipShape, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        M5Icon(icon, tint = c.brand, size = 19.dp)
        Spacer(Modifier.width(7.dp))
        Text(label, color = c.brand, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** 与设计稿一致的浅色信息卡（扁平 softSurface 圆角卡）。 */
@Composable
fun M6TintCard(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val c = LocalM5Colors.current
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.softSurface).padding(padding),
        content = content
    )
}

/** 标题小字（卡片内标签，如「信用待还合计」「花呗 · 当前欠款」）。 */
@Composable
fun M6Overline(text: String, color: Color = LocalM5Colors.current.sub, modifier: Modifier = Modifier) {
    Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp, modifier = modifier)
}

/** 大金额（hero 主数字）。 */
@Composable
fun M6HeroAmount(text: String, color: Color = LocalM5Colors.current.brand, fontSize: Int = 38) {
    Text(
        text, color = color, fontSize = fontSize.sp, fontWeight = FontWeight.Bold,
        letterSpacing = (-1.0).sp, lineHeight = (fontSize + 10).sp, maxLines = 1
    )
}

/** 分区标题 + 右侧文字操作（M5Link 语义；无操作时右侧可放说明）。 */
@Composable
fun M6Section(
    title: String,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
    actionEnabled: Boolean = true,
    trailing: String? = null
) {
    val c = LocalM5Colors.current
    M5SectionHeader(title, modifier = Modifier.padding(top = 4.dp)) {
        when {
            trailing != null -> Text(trailing, color = c.muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
            actionText != null && onAction != null -> {
                val actionShape = RoundedCornerShape(8.dp)
                Box(Modifier.heightIn(min = 36.dp).clip(actionShape).m5Pressable(enabled = actionEnabled, role = Role.Button, shape = actionShape, onClick = onAction).padding(horizontal = 2.dp), contentAlignment = Alignment.Center) {
                    Text(
                        actionText,
                        color = if (actionEnabled) c.accent else c.muted.copy(alpha = 0.6f),
                        fontSize = 13.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/** 关键/值行（用于试算结果、预览卡片）：左标签，右加粗值（金额可带变化箭头）。 */
@Composable
fun M6ResultRow(
    label: String,
    value: String,
    valueColor: Color = LocalM5Colors.current.ink,
    modifier: Modifier = Modifier
) {
    val c = LocalM5Colors.current
    Row(
        modifier.fillMaxWidth().heightIn(min = 32.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = c.sub, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        Text(value, color = valueColor, fontSize = 13.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End, modifier = Modifier.weight(1.4f))
    }
}

/** 说明小字。 */
@Composable
fun M6Note(text: String, modifier: Modifier = Modifier, color: Color = LocalM5Colors.current.muted) {
    Text(text, color = color, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = modifier)
}

/** 日期选择按钮（点开系统 DatePicker；不引入额外依赖）。 */
@Composable
fun M6DateField(
    valueEpochDay: Long,
    onPick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    placeholder: String = "请选择日期",
    latestDay: Long? = null,
    earliestDay: Long? = null,
    hasDate: Boolean = valueEpochDay > 0L
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    Column(modifier) {
        if (label.isNotBlank()) {
            Text(label, color = c.sub, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 6.dp))
        }
        val fieldShape = RoundedCornerShape(12.dp)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(fieldShape)
                .m5Pressable(role = Role.Button, shape = fieldShape, onClick = {
                    val d = LocalDate.ofEpochDay(if (hasDate) valueEpochDay else M5Format.epochDay())
                    DatePickerDialog(
                        context,
                        { _, year, month, day ->
                            onPick(LocalDate.of(year, month + 1, day).toEpochDay())
                        },
                        d.year, d.monthValue - 1, d.dayOfMonth
                    ).apply {
                        if (earliestDay != null) datePicker.minDate = LocalDate.ofEpochDay(earliestDay)
                            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                        if (latestDay != null) datePicker.maxDate = LocalDate.ofEpochDay(latestDay)
                            .atTime(23,59).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }.show()
                })
                .clip(RoundedCornerShape(14.dp)).background(c.bg)
                .border(1.dp, c.line, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (hasDate) m6FullDateText(valueEpochDay) else placeholder,
                color = if (hasDate) c.ink else c.muted,
                fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            M5Icon("calendar", tint = c.muted, size = 17.dp)
        }
    }
}

/** 打开“补录已有分期”弹层（信用管理、月付、分期页共用；普通函数，可在 onClick 中调用）。 */
fun m6OpenBackfillSheet(
    initialProductId: Long?,
    repo: com.monertia.app.data.MonertiaRepository,
    scope: kotlinx.coroutines.CoroutineScope,
    ui: com.monertia.app.ui.m5.M5Ui,
    onDone: (() -> Unit)? = null
) {
    ui.sheet.showScene("补录已有分期") { close ->
        M6BackfillSheetContent(
            initialProductId = initialProductId, repo = repo, scope = scope, ui = ui, close = close,
            onDone = onDone
        )
    }
}

/** 小号“返回/取消”按钮行（弹层内使用）。 */
@Composable
fun M6SheetFooterNote(text: String) {
    Text(
        text, color = LocalM5Colors.current.muted, fontSize = 11.sp, lineHeight = 16.sp,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp), textAlign = TextAlign.Start
    )
}

@Composable
internal fun M7CreditSummary(content: @Composable () -> Unit) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth().m13Hero().padding(18.dp)) { content() }
}
