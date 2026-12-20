package com.monertia.app.ui.m5.screens

import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.monertia.app.service.LockCheck
import com.monertia.app.service.M6NotificationDiagnostics
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.delay

@Composable
private fun SourceIcon(label: String, icon: Drawable?, tint: Boolean = false) {
    val c = LocalM5Colors.current
    val bitmap = remember(icon) { runCatching { icon?.toBitmap(128, 128)?.asImageBitmap() }.getOrNull() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (bitmap != null) Image(bitmap, null, Modifier.size(30.dp),
            colorFilter = if (tint) ColorFilter.tint(c.brand) else null)
        Text(if (bitmap == null) "$label · 未读到" else label, color = c.sub, fontSize = 12.sp)
    }
}

@Composable
internal fun LockCheckPanel(status: M6NotificationDiagnostics.Status) {
    val context = LocalContext.current
    val c = LocalM5Colors.current
    var sources by remember { mutableStateOf(LockCheck.sources(context)) }
    var feedback by rememberSaveable { mutableStateOf("") }
    var running by rememberSaveable { mutableStateOf(false) }
    var checking by rememberSaveable { mutableStateOf(false) }
    M5DataOnResume {
        sources = LockCheck.sources(context)
        if (!sources.testActive && checking && !running) feedback = "测试通知已结束。锁屏时看到了吗？"
    }
    LaunchedEffect(status.livePosted, running, checking) {
        if (running) delay(550)
        sources = LockCheck.sources(context)
        if (running) {
            feedback = if (sources.testActive) "系统已接收。请在一分钟内锁屏，再点亮屏幕查看。"
                else "暂未读到测试通知，请检查应用通知和预算频道。"
            running = false
        }
    }
    LaunchedEffect(sources.testActive) {
        while (sources.testActive) {
            delay(3000)
            sources = LockCheck.sources(context)
        }
        if (checking && !running && feedback.startsWith("系统已接收"))
            feedback = "测试通知已结束。锁屏时看到了吗？"
    }
    fun end(seen: Boolean) {
        LockCheck.stop(context)
        checking = false
        running = false
        sources = LockCheck.sources(context)
        feedback = when {
            seen -> "测试通知可见。若通知栏中的预算常驻通知正常而锁屏卡片不显示，可能是 OriginOS 的持续通知限制；发生财务变动时仍会发送普通通知。"
            status.lockscreenBlocked -> "预算频道禁止了锁屏显示，请到频道设置调整。"
            status.dndActive -> "当前开启了勿扰模式，请检查勿扰与锁屏设置。"
            else -> "请检查系统的锁屏通知和预算频道。OriginOS 可能隐藏常驻通知的锁屏卡片，测试不会修改系统限制；通知栏常驻状态仍保留，财务变动普通通知仍需保持通知权限开启。"
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp).background(c.softSurface, RoundedCornerShape(18.dp)).padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("锁屏与图标检查", color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SourceIcon("应用图标", sources.application)
            SourceIcon("通知小图标", sources.small, tint = true)
        }
        Text("上方读取本机应用和当前预算通知的图标。通知中心左侧的图标由系统绘制。", color = c.sub, fontSize = 12.sp, lineHeight = 18.sp)
        if (feedback.isNotBlank()) Text(feedback, color = c.ink, fontSize = 13.sp, lineHeight = 19.sp)
        if (checking) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                M5Button("看到了", { end(true) }, modifier = Modifier.weight(1f), enabled = !running)
                M5Button("没看到", { end(false) }, modifier = Modifier.weight(1f), kind = M5ButtonKind.OUTLINE, enabled = !running)
            }
        } else if (status.channelBlocked) {
            M5Button("检查通知设置", {
                if (status.notificationsEnabled) M6NotificationDiagnostics.openChannelSettings(context)
                else M6NotificationDiagnostics.openAppNotificationSettings(context)
            }, kind = M5ButtonKind.SECONDARY)
        } else {
            M5Button("发送锁屏测试通知", {
                if (LockCheck.start(context)) {
                    feedback = "正在核对系统通知…"
                    running = true
                    checking = true
                } else feedback = "未能发送，请检查通知权限。"
            }, kind = M5ButtonKind.SECONDARY, icon = "bell")
            Text("使用预算频道，内容不含金额，60 秒后自动消失。", color = c.sub, fontSize = 12.sp)
        }
    }
}
