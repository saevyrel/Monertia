package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.service.NotificationCenter
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.*
import kotlinx.coroutines.CoroutineScope

@Composable
fun M5AppearanceScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    fun refreshSurfaces() {
        runCatching { NotificationCenter.refreshAll(context) }
    }
    fun pickMode() {
        ui.sheet.show("显示模式") { close ->
            M13Group {
                M5Mode.entries.forEachIndexed { i, mode ->
                    M13Fact(mode.label, if (M5Prefs.mode == mode) "已选" else "", first = i == 0) {
                        M5Prefs.updateMode(mode)
                        M5Prefs.syncLaunchMode(context)
                        refreshSurfaces()
                        close()
                    }
                }
            }
        }
    }
    fun pickMotion() {
        ui.sheet.show("动态效果") { close ->
            M13Group {
                M5Motion.entries.forEachIndexed { i, option ->
                    M13Fact(option.label, if (M5Prefs.motion == option) "已选" else "", option.subtitle, first = i == 0) {
                        M5Prefs.updateMotion(option)
                        refreshSurfaces()
                    }
                }
            }
            M5Divider()
            Spacer(Modifier.height(18.dp))
            M6MotionPreview(env = rememberM6MotionEnv())
            M13Hint("跟随系统的减少动态效果设置。", Modifier.padding(vertical = 12.dp))
            M5Button("完成", close)
        }
    }
    M5DataChildPage("主题与显示", ui.back, footer = {
        M13Footer { M13FooterAction("预览首页") { ui.switchTab(0) } }
    }) {
        Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 14.dp)
            .clip(RoundedCornerShape(22.dp)).background(Brush.linearGradient(listOf(c.soft, c.glow))).padding(20.dp)) {
            Text("六套配色", color = c.heroInk, fontSize = 13.sp, lineHeight = 19.sp)
            Text(c.name, Modifier.padding(top = 4.dp), color = c.heroInk, fontSize = 29.sp, lineHeight = 38.sp,
                fontWeight = FontWeight.Bold)
        }
        M13Group {
            M5Themes.forEachIndexed { index, theme ->
                val current = M5Prefs.themeIndex == index
                if (index > 0) M5Divider()
                val themeShape = RoundedCornerShape(12.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 59.dp).clip(themeShape).semantics { selected = current }
                    .m5Pressable(role = Role.RadioButton, shape = themeShape) {
                        M5Prefs.updateTheme(index)
                        refreshSurfaces()
                    }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(24.dp).clip(CircleShape).background(Color(theme.hero)))
                    Text(theme.name, Modifier.weight(1f), color = c.ink, fontSize = 15.sp,
                        fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal)
                    M5Icon(if (current) "check" else "chev", c.sub, 17.dp)
                }
            }
            Spacer(Modifier.height(3.dp))
            M13Fact("浅色 · 深色", M5Prefs.mode.label, onClick = ::pickMode)
            M13Fact("动态效果", M5Prefs.motion.label, onClick = ::pickMotion)
            if (M5Prefs.motion == M5Motion.FULL) {
                M5Divider()
                M5SwitchRow("铺满后保留", "", M5Prefs.keepPull, M5Prefs::updateKeepPull)
            }
        }
        if (M5Prefs.motion == M5Motion.FULL && M5Prefs.keepPull)
            M13Hint("按住首页金额上推，或在页底连续上推两次收起渐变。", Modifier.padding(top = 12.dp))
        M13Hint("桌面组件随主题更新。通知栏与锁屏使用系统样式。", Modifier.padding(top = 10.dp))
    }
}
