package com.monertia.app.ui.m5

import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.app.ui.m5.theme.M5Prefs
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos


/**
 * M6 动效基础设施：
 * - 完整效果：金额与进度约 470ms 同步缓动（同一 fraction），首页下拉铺色；
 * - 轻微过渡：约 150ms 短过渡 + 金额短淡入，背景保持静止；
 * - 静态模式：无动画，直接切换；
 * - 系统“减少动态效果”或 animator duration scale = 0 时强制静态；
 * - 页面不可见/后台（非 RESUMED）或离开组合时立即停止动画、不空转。
 */

/** 当前动效环境：用户档位 + 系统减少动态 + 生命周期是否可见。 */
data class M6MotionEnv(
    val user: M5Motion,
    val systemReduced: Boolean,
    val lifecycleActive: Boolean
) {
    /** 实际生效档位：系统减少动态优先，强制静态。 */
    val effective: M5Motion get() = M6MotionSpec.effective(user, systemReduced)

    /** 是否允许播放动画：仅当前台可见且非静态模式。 */
    val animate: Boolean get() = lifecycleActive && effective != M5Motion.STATIC
}

/** 读取系统“减少动态效果”：animator duration scale = 0 或系统关闭动画。 */
fun readSystemReducedMotion(context: Context): Boolean {
    val scale = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)
    val animatorsEnabled = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
    return scale == 0f || !animatorsEnabled
}

@Composable
fun rememberM6MotionEnv(): M6MotionEnv {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var lifecycleActive by remember(owner) {
        mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var systemReduced by remember { mutableStateOf(readSystemReducedMotion(context)) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, _ ->
            val active = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            lifecycleActive = active
            if (active) systemReduced = readSystemReducedMotion(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return M6MotionEnv(user = M5Prefs.motion, systemReduced = systemReduced, lifecycleActive = lifecycleActive)
}

fun M6Easing.toComposeEasing(): Easing = when (this) {
    M6Easing.EMPHASIZED_DECELERATE -> CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
    M6Easing.LINEAR -> LinearEasing
}

/**
 * 金额 + 进度条同步动画：返回当前帧；调用方用 frame.amountCents 显示金额、frame.inkRatio/overRatio/marker 画进度。
 * 首次进入/切回页面/后台恢复时直接显示目标值，不补播动画；目标在动画中途变化时从当前帧无缝接续。
 */
@Composable
fun rememberM6BudgetAnimation(target: M6BudgetTarget, env: M6MotionEnv): M6BudgetFrame {
    val from = remember { mutableStateOf(target) }
    val to = remember { mutableStateOf(target) }
    val progress = remember { Animatable(1f) }
    val animate = env.animate && env.effective != M5Motion.STATIC
    LaunchedEffect(target, animate, env.effective) {
        if (!animate) {
            // 静态 / 后台 / 不可见：直接落到目标，停止动画。
            from.value = target
            to.value = target
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        if (target == to.value) {
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        // 从当前帧接续，避免中途改目标时跳回旧值。
        from.value = M6MotionSpec.lerpTarget(from.value, to.value, progress.value)
        to.value = target
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = M6MotionSpec.durationMs(env.effective),
                easing = M6MotionSpec.easing(env.effective).toComposeEasing()
            )
        )
    }
    return if (!animate) {
        M6MotionSpec.resting(target, env.effective)
    } else {
        M6MotionSpec.frame(from.value, to.value, progress.value, env.effective)
    }
}

/**
 * 外观设置中的效果预览：¥100.00 参考额度，点击“预览支付 ¥38”后剩余额度 → ¥62.00、进度 → 38%。
 * 完整 470ms 同步缓动；简化 150ms 短过渡 + 淡入；静态直接切换；系统减少动态时按静态。
 */
@Composable
fun M6MotionPreview(env: M6MotionEnv, modifier: Modifier = Modifier) {
    val c = LocalM5Colors.current
    val start = remember { M6BudgetTarget(amountCents = 10_000L, bar = m6PreviewBar(0L, 10_000L)) }
    val end = remember { M6BudgetTarget(amountCents = 6_200L, bar = m6PreviewBar(3_800L, 10_000L)) }
    val from = remember { mutableStateOf(start) }
    val to = remember { mutableStateOf(start) }
    val progress = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    val animate = env.animate && env.effective != M5Motion.STATIC

    // 后台/不可见/静态：直接落到当前目标，停止动画。
    LaunchedEffect(env.animate, env.effective) {
        if (!animate) progress.snapTo(1f)
    }

    val frame = if (!animate) {
        M6MotionSpec.resting(to.value, env.effective)
    } else {
        M6MotionSpec.frame(from.value, to.value, progress.value, env.effective)
    }
    val usedCents = 10_000L - frame.amountCents
    val amountText = M5Format.yuan(frame.amountCents)
    val modeLine = when {
        env.systemReduced -> "系统已开启减少动态效果：预览按静态直接切换（${M6MotionSpec.STATIC_DURATION_MS}ms）。"
        env.effective == M5Motion.FULL -> "完整效果：金额与进度约 ${M6MotionSpec.FULL_DURATION_MS}ms 联动，底栏滑动、加号展开、下拉铺色。"
        env.effective == M5Motion.SIMPLE -> "轻微过渡：约 ${M6MotionSpec.SIMPLE_DURATION_MS}ms 短过渡与淡入，背景保持静止。"
        else -> "静态模式：无动画，金额与进度直接切换。"
    }

    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.softSurface).padding(horizontal = 14.dp, vertical = 13.dp)
    ) {
        M6HeroBox(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("剩余额度", color = c.heroLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text(
                        amountText, color = if (frame.amountCents < 0L) c.overInk else c.heroInk,
                        fontSize = 25.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.alpha(frame.alpha)
                    )
                }
                Spacer(Modifier.height(9.dp))
                M6ProgressBar(
                    inkRatio = frame.inkRatio, overRatio = frame.overRatio,
                    markerRatio = frame.markerRatio, markerAlpha = frame.markerAlpha,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("已花 ${M5Format.yuan(usedCents)}", color = c.heroLabel, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text("参考额度 ¥100.00", color = c.heroLabel, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        M5Button(
            text = "预览支付 ¥38",
            onClick = {
                scope.launch {
                    from.value = start
                    to.value = end
                    progress.snapTo(0f)
                    if (animate) {
                        progress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(
                                durationMillis = M6MotionSpec.durationMs(env.effective),
                                easing = M6MotionSpec.easing(env.effective).toComposeEasing()
                            )
                        )
                    } else {
                        progress.snapTo(1f)
                    }
                }
            },
            kind = M5ButtonKind.LINK,
            modifier = Modifier.align(Alignment.Start)
        )
        Text(modeLine, color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

/** 首页/外观 hero 渐变：默认青柠绿贴近设计的 #EAFF99 / #C7F773 / #8DE7CF；其它主题与深色各自协调。 */
fun m6HeroGradient(themeIndex: Int, dark: Boolean): Triple<Color, Color, Color> {
    val t = com.monertia.app.ui.m5.theme.M5Themes[themeIndex.coerceIn(0, com.monertia.app.ui.m5.theme.M5Themes.lastIndex)]
    return if (!dark) {
        if (themeIndex == 0) {
            Triple(Color(0xFFEAFF99), Color(0xFFC7F773), Color(0xFF8DE7CF))
        } else {
            Triple(Color(t.soft), Color(t.hero), Color(t.glow))
        }
    } else {
        if (themeIndex == 0) Triple(Color(0xFF14272D), Color(0xFF20372F), Color(0xFF12343B))
        else Triple(Color(t.darkHero), Color(t.darkSoft), Color(t.darkGlow))
    }
}
