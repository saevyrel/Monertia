package com.monertia.app.ui.m5

import com.monertia.app.ui.m5.theme.M5Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 动效纯策略测试：档位/时长（470 / 150 / 0）、系统减少动态强制静态、金额与进度同 fraction 同步插值、
 * 超支刻度淡入、简化短淡入、外观预览进度几何。合成数据，无真实账单。
 */
class M6MotionSpecTest {
    private fun bar(ink: Float, over: Float = 0f, marker: Float? = null) = M6BarGeometry(ink, over, marker)

    @Test fun effectiveMotion_systemReducedAlwaysWins() {
        assertEquals(M5Motion.STATIC, M6MotionSpec.effective(M5Motion.FULL, true))
        assertEquals(M5Motion.STATIC, M6MotionSpec.effective(M5Motion.SIMPLE, true))
        assertEquals(M5Motion.STATIC, M6MotionSpec.effective(M5Motion.STATIC, true))
        assertEquals(M5Motion.FULL, M6MotionSpec.effective(M5Motion.FULL, false))
        assertEquals(M5Motion.SIMPLE, M6MotionSpec.effective(M5Motion.SIMPLE, false))
        assertEquals(M5Motion.STATIC, M6MotionSpec.effective(M5Motion.STATIC, false))
    }

    @Test fun durations_matchDesign_470_150_0() {
        assertEquals(470, M6MotionSpec.durationMs(M5Motion.FULL))
        assertEquals(150, M6MotionSpec.durationMs(M5Motion.SIMPLE))
        assertEquals(0, M6MotionSpec.durationMs(M5Motion.STATIC))
        assertEquals(470, M6MotionSpec.FULL_DURATION_MS)
        assertEquals(150, M6MotionSpec.SIMPLE_DURATION_MS)
        assertEquals(0, M6MotionSpec.STATIC_DURATION_MS)
        assertTrue(M6MotionSpec.durationMs(M5Motion.FULL) in 440..520)
        assertTrue(M6MotionSpec.SIMPLE_DURATION_MS < M6MotionSpec.FULL_DURATION_MS)
    }

    @Test fun modeCapabilities_fadeOnlySimple() {
        assertFalse(M6MotionSpec.usesFade(M5Motion.FULL))
        assertTrue(M6MotionSpec.usesFade(M5Motion.SIMPLE))
        assertFalse(M6MotionSpec.usesFade(M5Motion.STATIC))
        assertEquals(M6Easing.EMPHASIZED_DECELERATE, M6MotionSpec.easing(M5Motion.FULL))
        assertEquals(M6Easing.LINEAR, M6MotionSpec.easing(M5Motion.SIMPLE))
        assertEquals(M6Easing.LINEAR, M6MotionSpec.easing(M5Motion.STATIC))
    }

    @Test fun amountAndBar_areDrivenBySameFraction() {
        val from = M6BudgetTarget(amountCents = 6_750L, bar = bar(0.325f))
        val to = M6BudgetTarget(amountCents = 2_950L, bar = bar(0.705f))
        val start = M6MotionSpec.frame(from, to, 0f, M5Motion.FULL)
        assertEquals(6_750L, start.amountCents)
        assertEquals(0.325f, start.inkRatio, 0.0001f)
        assertEquals(0f, start.overRatio, 0.0001f)
        assertNull(start.markerRatio)
        assertEquals(1f, start.alpha, 0.0001f)
        assertTrue(start.animating)

        val mid = M6MotionSpec.frame(from, to, 0.5f, M5Motion.FULL)
        assertEquals(4_850L, mid.amountCents)
        assertEquals(0.515f, mid.inkRatio, 0.0001f)
        assertEquals(1f, mid.alpha, 0.0001f)

        val end = M6MotionSpec.frame(from, to, 1f, M5Motion.FULL)
        assertEquals(2_950L, end.amountCents)
        assertEquals(0.705f, end.inkRatio, 0.0001f)
        assertFalse(end.animating)
    }

    @Test fun overTransition_markerFadesInAndOverRegionGrows() {
        val from = M6BudgetTarget(amountCents = 1_000L, bar = bar(0.9f))
        val to = M6BudgetTarget(amountCents = 5_000L, bar = bar(2f / 3f, 1f / 3f, 2f / 3f))
        val start = M6MotionSpec.frame(from, to, 0f, M5Motion.FULL)
        assertEquals(0.9f, start.inkRatio, 0.0001f)
        assertEquals(0f, start.overRatio, 0.0001f)
        assertEquals(2f / 3f, start.markerRatio!!, 0.0001f)
        assertEquals(0f, start.markerAlpha, 0.0001f) // 刻度随过渡淡入

        val mid = M6MotionSpec.frame(from, to, 0.5f, M5Motion.FULL)
        assertEquals(0.9f + (2f / 3f - 0.9f) * 0.5f, mid.inkRatio, 0.0001f)
        assertEquals(1f / 6f, mid.overRatio, 0.0001f)
        assertEquals(0.5f, mid.markerAlpha, 0.0001f)

        val end = M6MotionSpec.frame(from, to, 1f, M5Motion.FULL)
        assertEquals(2f / 3f, end.inkRatio, 0.0001f)
        assertEquals(1f / 3f, end.overRatio, 0.0001f)
        assertEquals(1f, end.markerAlpha, 0.0001f)
    }

    @Test fun overToNormal_markerDisappearsAndOverShrinks() {
        val from = M6BudgetTarget(amountCents = 5_000L, bar = bar(2f / 3f, 1f / 3f, 2f / 3f))
        val to = M6BudgetTarget(amountCents = 9_000L, bar = bar(0.9f))
        val mid = M6MotionSpec.frame(from, to, 0.5f, M5Motion.FULL)
        assertNull(mid.markerRatio)
        assertEquals(0f, mid.markerAlpha, 0.0001f)
        assertEquals(1f / 6f, mid.overRatio, 0.0001f)
        assertEquals(0.9f - (0.9f - 2f / 3f) * 0.5f, mid.inkRatio, 0.0001f)
        val end = M6MotionSpec.frame(from, to, 1f, M5Motion.FULL)
        assertNull(end.markerRatio)
        assertEquals(0f, end.overRatio, 0.0001f)
        assertEquals(0.9f, end.inkRatio, 0.0001f)
    }

    @Test fun skipTarget_hidesBarAndStillTweensAmount() {
        val from = M6BudgetTarget(amountCents = 6_750L, bar = bar(0.325f))
        val to = M6BudgetTarget(amountCents = 3_250L, bar = null)
        val mid = M6MotionSpec.frame(from, to, 0.5f, M5Motion.FULL)
        assertEquals(5_000L, mid.amountCents)
        assertEquals(0f, mid.inkRatio, 0.0001f)
        assertEquals(0f, mid.overRatio, 0.0001f)
        assertNull(mid.markerRatio)
    }

    @Test fun simpleMode_fadesAmountInOver150ms() {
        val from = M6BudgetTarget(amountCents = 10_000L, bar = bar(0f))
        val to = M6BudgetTarget(amountCents = 6_200L, bar = bar(0.38f))
        assertEquals(0.42f, M6MotionSpec.fadeAlpha(M5Motion.SIMPLE, 0f), 0.0001f)
        assertEquals(1f, M6MotionSpec.fadeAlpha(M5Motion.SIMPLE, 1f), 0.0001f)
        assertEquals(0.71f, M6MotionSpec.fadeAlpha(M5Motion.SIMPLE, 0.5f), 0.0001f)
        assertEquals(1f, M6MotionSpec.fadeAlpha(M5Motion.FULL, 0f), 0.0001f)
        assertEquals(1f, M6MotionSpec.fadeAlpha(M5Motion.STATIC, 0f), 0.0001f)
        val start = M6MotionSpec.frame(from, to, 0f, M5Motion.SIMPLE)
        assertEquals(0.42f, start.alpha, 0.0001f)
        assertEquals(10_000L, start.amountCents)
        val end = M6MotionSpec.frame(from, to, 1f, M5Motion.SIMPLE)
        assertEquals(1f, end.alpha, 0.0001f)
        assertEquals(6_200L, end.amountCents)
        assertEquals(0.38f, end.inkRatio, 0.0001f)
    }

    @Test fun restingFrame_isImmediateTargetForStaticMode() {
        val target = M6BudgetTarget(amountCents = 6_200L, bar = bar(0.38f))
        val f = M6MotionSpec.resting(target, M5Motion.STATIC)
        assertEquals(6_200L, f.amountCents)
        assertEquals(0.38f, f.inkRatio, 0.0001f)
        assertEquals(1f, f.alpha, 0.0001f)
        assertFalse(f.animating)
        // 静态模式直接切换：frame 在 fraction 0 也已经是目标值（没有缓动中间态）。
        val zero = M6MotionSpec.frame(target, target, 0f, M5Motion.STATIC)
        assertEquals(6_200L, zero.amountCents)
        assertEquals(1f, zero.alpha, 0.0001f)
    }

    @Test fun lerpTarget_continuesFromCurrentFrameWhenTargetChangesMidAnimation() {
        val from = M6BudgetTarget(amountCents = 6_750L, bar = bar(0.325f))
        val to = M6BudgetTarget(amountCents = 2_950L, bar = bar(0.705f))
        val current = M6MotionSpec.lerpTarget(from, to, 0.5f)
        assertEquals(4_850L, current.amountCents)
        assertEquals(0.515f, current.bar!!.inkRatio, 0.0001f)
        assertEquals(0f, current.bar!!.overRatio, 0.0001f)
        assertNull(current.bar!!.markerRatio)

        val overTarget = M6BudgetTarget(amountCents = 5_000L, bar = bar(2f / 3f, 1f / 3f, 2f / 3f))
        val currentOver = M6MotionSpec.lerpTarget(from, overTarget, 0.5f)
        assertEquals(1f / 6f, currentOver.bar!!.overRatio, 0.0001f)
        assertEquals(2f / 3f, currentOver.bar!!.markerRatio!!, 0.0001f)
    }

    @Test fun previewBarGeometry_matchesBudgetVisualSemantics() {
        val empty = m6PreviewBar(0L, 10_000L)
        assertEquals(0f, empty.inkRatio, 0.0001f)
        assertEquals(0f, empty.overRatio, 0.0001f)
        assertNull(empty.markerRatio)

        val paid = m6PreviewBar(3_800L, 10_000L)
        assertEquals(0.38f, paid.inkRatio, 0.0001f)
        assertEquals(0f, paid.overRatio, 0.0001f)
        assertNull(paid.markerRatio)

        val exhausted = m6PreviewBar(10_000L, 10_000L)
        assertEquals(1f, exhausted.inkRatio, 0.0001f)
        assertEquals(0f, exhausted.overRatio, 0.0001f)
        assertEquals(1f, exhausted.markerRatio!!, 0.0001f)

        val over = m6PreviewBar(11_000L, 10_000L)
        assertEquals(10f / 11f, over.inkRatio, 0.0001f)
        assertEquals(1f / 11f, over.overRatio, 0.0001f)
        assertEquals(10f / 11f, over.markerRatio!!, 0.0001f)
    }
}
