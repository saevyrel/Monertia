package com.monertia.app.ui.m5

import com.monertia.app.ui.m5.theme.M5Motion
import org.junit.Assert.*
import org.junit.Test

class M8MotionTest {
    @Test fun modeAndLifecycleRespectReducedMotion() {
        for (mode in M5Motion.entries) {
            assertEquals(M5Motion.STATIC, M6MotionEnv(mode, true, true).activeMode())
            assertEquals(M5Motion.STATIC, M6MotionEnv(mode, false, false).activeMode())
            assertEquals(mode, M6MotionEnv(mode, false, true).activeMode())
        }
        assertEquals(375, M5Motion.FULL.entryDuration(false))
        assertEquals(270, M5Motion.FULL.entryDuration(true))
        for (closing in listOf(true, false)) {
            assertEquals(145, M5Motion.SIMPLE.entryDuration(closing))
            assertEquals(0, M5Motion.STATIC.entryDuration(closing))
        }
    }

    @Test fun tabTargetsLeaveSpaceForAdd() {
        for (width in listOf(286f, 360f, 600f)) {
            val centers = (0..3).map { tabCenter(it, width, 66f) }
            assertEquals(width, centers.first() + centers.last(), .001f)
            assertEquals(width, centers[1] + centers[2], .001f)
            assertEquals(66f, (centers[2] - centers[1]) - (centers[1] - centers[0]), .001f)
        }
    }

    @Test fun paymentUsesOneTimelineForSpentAndRemaining() {
        val a = M6BudgetTarget(5900, spent = 0)
        val b = M6BudgetTarget(4650, spent = 1250)
        val mid = M6MotionSpec.frame(a, b, .5f, M5Motion.FULL)
        assertEquals(625L, mid.spent)
        assertEquals(5275L, mid.amountCents)
        assertEquals(625L, M6MotionSpec.lerpTarget(a,b,.5f).spent)
        assertEquals(1250L, M6MotionSpec.resting(b, M5Motion.FULL).spent)
    }
}
