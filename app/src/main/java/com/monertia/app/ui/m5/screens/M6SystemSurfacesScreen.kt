package com.monertia.app.ui.m5.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.monertia.app.R
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.service.M6LiveCopy
import com.monertia.app.service.M6NotificationDiagnostics
import com.monertia.app.service.M6WidgetRenderer
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Chip
import com.monertia.app.ui.m5.M5FlatCard
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5KV
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5Mark
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.QuickAddRequest
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5LockPrivacy
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.app.ui.m5.theme.m5Colors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * M6.1 "通知与预览" (route [M5Route.SystemSurfaces], entry: Settings → 通知与预览).
 *
 * This is an **in-app preview** page only. It shows the current app icon (the real adaptive icon layers), what
 * the budget notification / lock-screen copy / Today widget will look like with the real ledger numbers, and
 * shortcuts to the system notification / capture settings. It never claims to reproduce the system's actual
 * notification shade, lock screen or launcher widget — those are laid out by Android and the OEM; the page says
 * so explicitly and the real end-to-end evidence lives in the emulator/real-device verification notes.
 *
 * Copy rules (M6.1 design cleanup): no design-candidate comparison (B/C/B+C), no "对照稿"/"drawable"/"原生模板"
 * jargon, no "演示" as production copy — only "预览". The launcher icon itself is unchanged (current B+C adaptive
 * icon); only the current icon is shown here.
 *
 * Page-local toggles never touch the repository, the real system notification or the persisted privacy prefs:
 * - "预览锁屏隐藏金额" / "显示金额" previews the global hide-amounts copy ("今日账本已更新");
 * - the lock-screen selector previews 完整展示 / 仅展示状态 / 完全隐藏; the initial selection follows the current
 *   lock-privacy setting, and the real lock-screen behaviour is still decided by the system/OEM.
 */
@Composable
fun M6SystemSurfacesScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val today = remember { M5Format.epochDay() }
    var hidePreview by rememberSaveable { mutableStateOf(false) }
    var lockPreview by rememberSaveable { mutableIntStateOf(M5Prefs.lockPrivacy.level) }
    var diag by remember { mutableStateOf(M6NotificationDiagnostics.read(context)) }
    var refreshing by remember { mutableStateOf(false) }

    fun refreshStatus() {
        runCatching { M6NotificationDiagnostics.read(context) }.onSuccess { diag = it }
    }
    M5DataOnResume { refreshStatus() }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshStatus()
        ui.toast(if (granted) "通知权限已开启" else "未开启通知权限，可稍后在系统通知设置中开启")
    }

    // Preview overrides only: hideAmounts / hidden lock state never touch the real DashboardState or M5Prefs.
    val previewState = remember(state, hidePreview) {
        if (hidePreview) state.copy(hideAmounts = true) else state
    }
    val liveMain = remember(previewState) { M6LiveCopy.liveMain(previewState) }
    val lockCopy = remember(previewState, lockPreview) { M6LiveCopy.livePublic(previewState, lockPreview) }
    val widgetSpec = remember(previewState, today) { M6WidgetRenderer.todaySpec(previewState, today) }
    val visual = remember(state) { M6LiveCopy.visual(state) }
    // The shade/tray stamps a notification with the time it was posted; show the current clock time for the preview.
    val timeText = remember { M5Format.time(System.currentTimeMillis()) }
    val dateText = "${M5Format.monthDayText(today)} ${M5Format.weekday(today)}"

    M5DataChildPage(title = "通知与预览", onBack = { ui.back() }) {
        // ------------------------------------------------------------ current app icon (actual adaptive layers)
        M5SectionHeader("应用图标")
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(18.dp)).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                M6AppIcon(64.dp)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("当前应用图标", color = c.ink, fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                Text(
                    "系统桌面会按机型裁切图标形状与大小；通知栏也使用同一品牌图标。",
                    color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        Spacer(Modifier.height(20.dp))

        // ------------------------------------------------------------ notification + widget preview
        M5SectionHeader("通知与桌面组件", action = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PreviewTag()
                Spacer(Modifier.width(8.dp))
                M5Link(
                    text = if (refreshing) "刷新中…" else "刷新",
                    icon = null,
                    onClick = {
                        if (!refreshing) {
                            refreshing = true
                            scope.launch {
                                runCatching { repo.refresh() }
                                    .onFailure { ui.toast(it.message ?: "刷新失败") }
                                refreshing = false
                                refreshStatus()
                            }
                        }
                    }
                )
            }
        })
        val panelBrush = if (c.dark) {
            Brush.linearGradient(listOf(Color(0xFF1B2A47), Color(0xFF213E57), Color(0xFF244A4C)))
        } else {
            Brush.linearGradient(listOf(Color(0xFFDDE7F3), Color(0xFFD6E8EC), Color(0xFFC9EFE2)))
        }
        val onPanel = if (c.dark) Color(0xFFF2F6FA) else Color(0xFF19263D)
        val cardText = Color(0xFF19263D)
        val cardSub = Color(0xFF5F6F84)
        val cardAccent = m5Colors(c.themeIndex, true).heroInk
        val cardLabel = m5Colors(c.themeIndex, true).heroLabel
        val cardOver = m5Colors(c.themeIndex, true).overInk
        val cardWarn = m5Colors(c.themeIndex, true).warning

        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(panelBrush).padding(14.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(timeText, color = onPanel, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text(dateText, color = onPanel.copy(alpha = 0.72f), fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(10.dp))

            // Notification preview: real title/text from M6LiveCopy (same copy as the native system notification).
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFFFBFCFB)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                    M6AppIcon(38.dp)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        liveMain.title,
                        color = cardText, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        liveMain.collapsedText,
                        color = cardSub, fontSize = 11.5.sp, lineHeight = 16.sp,
                        modifier = Modifier.padding(top = 3.dp),
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Today widget preview: navy brand card, exact copy from M6WidgetRenderer.todaySpec.
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF314681), Color(0xFF223569), Color(0xFF132344))))
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    M5Mark(size = 16.dp, tint = Color.White)
                    Spacer(Modifier.weight(1f))
                    Text(
                        widgetSpec.eyebrow,
                        color = if (widgetSpec.over) cardOver else cardAccent,
                        fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.weight(1f)) {
                        if (widgetSpec.currency != null) {
                            Text(
                                widgetSpec.currency,
                                color = if (widgetSpec.over) cardOver else Color.White,
                                fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 4.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                        }
                        Text(
                            widgetSpec.amount,
                            color = if (widgetSpec.over) cardOver else Color.White,
                            fontSize = if (widgetSpec.currency != null) 32.sp else 22.sp,
                            fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (widgetSpec.chip != null) {
                        Text(
                            widgetSpec.chip!!,
                            color = Color.White.copy(alpha = 0.82f), fontSize = 10.5.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, modifier = Modifier.padding(bottom = 7.dp)
                        )
                    }
                }
                val bar = widgetSpec.bar
                if (bar != null && widgetSpec.currency != null) {
                    Spacer(Modifier.height(8.dp))
                    M6PreviewBar(
                        fill = bar.fill,
                        over = bar.over,
                        overMarker = bar.overMarker,
                        warn = bar.warn,
                        accent = cardAccent,
                        warnColor = cardWarn,
                        overColor = cardOver,
                        track = Color.White.copy(alpha = 0.24f)
                    )
                }
                if (widgetSpec.used != null || widgetSpec.quota != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            widgetSpec.used.orEmpty(),
                            color = cardAccent.copy(alpha = 0.96f), fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                        )
                        if (widgetSpec.quota != null) {
                            Text(
                                widgetSpec.quota,
                                color = cardLabel.copy(alpha = 0.92f), fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
                val foot = widgetSpec.hint ?: widgetSpec.foot
                if (!foot.isNullOrBlank()) {
                    Spacer(Modifier.height(5.dp))
                    Text(
                        foot,
                        color = cardLabel.copy(alpha = 0.94f), fontSize = 11.sp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            M5Button(
                text = if (hidePreview) "显示金额" else "预览锁屏隐藏金额",
                kind = M5ButtonKind.SECONDARY,
                onClick = { hidePreview = !hidePreview },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "应用内预览，不代表真机上的实际效果；真实的通知、锁屏与桌面组件由手机系统与机型决定，桌面组件会随尺寸自动排版。",
                color = onPanel.copy(alpha = 0.78f), fontSize = 11.sp, lineHeight = 16.sp,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp, end = 2.dp)
            )
        }
        if (visual.estimate && visual.coverageNote.isNotBlank()) {
            Text(
                "当前按已知支出估算。${visual.coverageNote}",
                color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp, end = 2.dp)
            )
        }
        Spacer(Modifier.height(10.dp))
        M5Button(
            text = "记一笔，看通知变化",
            icon = "plus",
            onClick = { ui.openQuickAdd(QuickAddRequest()) },
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(22.dp))

        // ------------------------------------------------------------ lock screen preview
        M5SectionHeader("锁屏通知", action = { PreviewTag() })
        M5FlatCard(padding = PaddingValues(14.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (entry in M5LockPrivacy.entries) {
                        M5Chip(
                            text = entry.label,
                            selected = lockPreview == entry.level,
                            onClick = { lockPreview = entry.level },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color(0xFFFBFCFB)).padding(11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                        M6AppIcon(34.dp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(lockCopy.title, color = cardText, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(lockCopy.collapsedText, color = cardSub, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text(
                    when {
                        hidePreview -> "已隐藏金额：锁屏只显示「今日账本已更新」，不显示金额与状态。"
                        lockPreview == M5LockPrivacy.STATE_ONLY.level -> "仅展示状态：锁屏只显示状态与已用比例，不显示金额；解锁后仍显示完整内容。"
                        lockPreview == M5LockPrivacy.HIDDEN.level -> "完全隐藏：锁屏只提示账本已更新，不显示金额或状态；解锁后仍显示完整内容。"
                        else -> "完整展示：锁屏显示完整金额与今日明细。"
                    },
                    color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 9.dp)
                )
                Text(
                    "这里只预览效果，不会改动设置里的锁屏隐私；真实锁屏由手机系统与机型决定。",
                    color = c.muted, fontSize = 10.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 5.dp)
                )
            }
        }

        Spacer(Modifier.height(22.dp))

        // ------------------------------------------------------------ shortcuts
        M5SectionHeader("快捷入口")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            M5Button(
                text = if (diag.notificationsEnabled) "通知已开启" else "开启通知权限",
                kind = if (diag.notificationsEnabled) M5ButtonKind.SECONDARY else M5ButtonKind.PRIMARY,
                icon = "bell",
                onClick = {
                    val needsRuntimePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                    when {
                        needsRuntimePermission -> permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        !M6NotificationDiagnostics.read(context).notificationsEnabled -> {
                            if (!M6NotificationDiagnostics.openAppNotificationSettings(context)) {
                                ui.toast("未找到系统通知设置入口，请手动打开系统设置")
                            }
                        }
                        else -> ui.toast("通知权限已开启")
                    }
                },
                modifier = Modifier.weight(1f)
            )
            M5Button(
                text = "系统通知设置",
                kind = M5ButtonKind.SECONDARY,
                icon = "settings",
                onClick = {
                    if (!M6NotificationDiagnostics.openAppNotificationSettings(context)) {
                        ui.toast("未找到系统通知设置入口，请手动打开系统设置")
                    }
                },
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            M5Button(
                text = "自动记账",
                kind = M5ButtonKind.OUTLINE,
                icon = "bell",
                onClick = { ui.go(M5Route.Capture) },
                modifier = Modifier.weight(1f)
            )
            M5Button(
                text = "查看账本",
                kind = M5ButtonKind.OUTLINE,
                icon = "ledger",
                onClick = { ui.switchTab(1) },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(14.dp))
        M5SectionHeader("当前通知状态")
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            M5KV(
                "系统通知",
                when {
                    !diag.notificationsEnabled -> "已关闭 · 通知与组件不会显示"
                    else -> "已允许"
                },
                valueColor = if (diag.notificationsEnabled) c.positive else c.danger
            )
            M5KV("预算通知", if (diag.livePosted) "系统已接收" else "未显示 · 可能被系统清理", valueColor = if (diag.livePosted) c.ink else c.warning)
            M5KV("通知状态", diag.channelLabel)
            M5KV("勿扰模式", if (diag.dndActive) "已开启 · 锁屏可能不显示" else "未开启", valueColor = if (diag.dndActive) c.warning else c.ink)
            M5KV("锁屏密码", if (diag.deviceSecure) "已设置 · 内容由系统控制" else "未设置 · 锁屏会直接显示通知内容")
        }
        Text(
            "本页内容来自当前账本，仅用于应用内预览，不代表真机上的实际显示效果。修改账本或记账后，通知与组件会随数据更新；实际的通知、锁屏与桌面组件由手机系统与机型决定。",
            color = c.muted, fontSize = 11.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 10.dp)
        )
        Spacer(Modifier.height(8.dp))
    }
}

/** Small "in-app preview" tag used on the notification / lock-screen / widget sections. */
@Composable
private fun PreviewTag() {
    val c = LocalM5Colors.current
    Box(
        Modifier.clip(RoundedCornerShape(50)).background(c.softSurface).padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text("应用内预览", color = c.brand, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * Current app icon drawn from the **actual** adaptive layers (`ic_launcher_background` +
 * `ic_launcher_foreground`), using the platform vector renderer so colours/shapes match the installed launcher
 * icon exactly. The rounded tile is only the preview mask — the real launcher applies the OEM's own mask.
 */
@Composable
private fun M6AppIcon(size: Dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.24f)),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx -> ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_XY } },
            update = { it.setImageResource(R.drawable.ic_launcher_background) },
            modifier = Modifier.fillMaxSize()
        )
        AndroidView(
            factory = { ctx -> ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_XY } },
            update = { it.setImageResource(R.drawable.ic_launcher_foreground) },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** Small proportional bar for the widget preview: accent fill, white track; over shows quota tick + overflow. */
@Composable
private fun M6PreviewBar(
    fill: Float,
    over: Boolean,
    overMarker: Float?,
    warn: Boolean,
    accent: Color,
    warnColor: Color,
    overColor: Color,
    track: Color
) {
    Box(
        Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)).background(track)
    ) {
        if (over && overMarker != null) {
            val marker = overMarker.coerceIn(0f, 1f)
            Row(Modifier.fillMaxSize()) {
                if (marker > 0.001f) {
                    Box(Modifier.weight(marker).fillMaxHeight().background(accent))
                }
                if (marker < 0.999f) {
                    Box(Modifier.weight(1f - marker).fillMaxHeight().background(overColor))
                }
            }
            Box(
                Modifier.fillMaxWidth(marker).height(5.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Box(Modifier.width(2.dp).fillMaxHeight().background(Color.White))
            }
        } else {
            val ratio = fill.coerceIn(0f, 1f)
            if (ratio > 0f) {
                Box(
                    Modifier.fillMaxWidth(ratio).fillMaxHeight().clip(RoundedCornerShape(50))
                        .background(if (warn) warnColor else accent)
                )
            }
        }
    }
}
