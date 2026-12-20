package com.monertia.app.ui.m5

import com.monertia.app.data.DashboardState
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupMotionTest {
    private val frames = object : MonotonicFrameClock {
        private var nanos = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            delay(16)
            nanos += 16_000_000L
            return onFrame(nanos)
        }
    }

    @Test fun deepPullDefaultsToAutoReturn() = runTest(frames) {
        val pull = HomePull(this, false).apply { height = 1000 }
        pull.onPostScroll(Offset.Zero, Offset(0f, 210f), NestedScrollSource.UserInput)
        pull.onPreFling(Velocity.Zero)
        delay(350)
        assertEquals(1f, pull.fraction, .001f)
        delay(1200)
        assertEquals(0f, pull.fraction, .001f)
    }

    @Test fun pinnedOnlyAfterDeepPullAndUpwardScrollStillWorks() = runTest(frames) {
        val pull = HomePull(this, true).apply { height = 1000 }
        val drag = NestedScrollSource.UserInput
        pull.onPostScroll(Offset.Zero, Offset(0f, 400f), NestedScrollSource.SideEffect)
        assertEquals(0f, pull.fraction, 0f)
        pull.onPostScroll(Offset.Zero, Offset(0f, 100f), drag)
        pull.onPreFling(Velocity.Zero)
        delay(700)
        assertEquals(0f, pull.fraction, .001f)
        pull.onPostScroll(Offset.Zero, Offset(0f, 250f), drag)
        pull.onPreFling(Velocity.Zero)
        delay(2000)
        assertEquals(1f, pull.fraction, .001f)
        assertEquals(Offset.Zero, pull.onPreScroll(Offset(0f, -20f), drag))
        delay(500)
        assertEquals(1f, pull.fraction, .001f)
        pull.bottomRelease()
        assertTrue(pull.armed)
        delay(1600)
        assertTrue(!pull.armed)
        pull.bottomRelease()
        pull.disarm()
        pull.bottomRelease()
        assertTrue(pull.armed)
        assertEquals(1f, pull.fraction, .001f)
        pull.bottomRelease()
        delay(700)
        assertEquals(0f, pull.fraction, .001f)
    }

    @Test fun retainedFillSurvivesNavigationAndOrdinaryUpwardScroll() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(false)
        fun enter() = HomePull(this, true, retained).apply { height = 1000 }
        val first = enter()
        first.onPostScroll(Offset.Zero, Offset(0f, 220f), NestedScrollSource.UserInput)
        first.onPreFling(Velocity.Zero)
        first.reset() // Leave before the expansion animation finishes.
        val next = enter()
        assertEquals(1f, next.fraction, 0f)
        assertEquals(0f, HomePull(this, false, retained).fraction, 0f)
        next.onPreScroll(Offset(0f, -16f), NestedScrollSource.UserInput)
        assertEquals(1f, next.fraction, 0f)
        next.bottomRelease()
        next.reset()
        assertTrue(!enter().armed)
        enter().fold()
        delay(700)
        assertEquals(0f, enter().fraction, 0f)
    }

    @Test fun onlyLoadedNewAccountsSeeStart() {
        val empty = DashboardState()
        assertEquals(InitialPage.LOADING, initialPage(empty, false))
        assertEquals(InitialPage.RETRY, initialPage(empty, true))
        assertEquals(InitialPage.START, initialPage(empty.copy(loadedAt = 1), false))
        val existing = empty.copy(loadedAt = 1, onboarded = true)
        assertEquals(InitialPage.HOME, initialPage(existing, false))
        assertEquals(InitialPage.HOME, initialPage(existing, true))
    }

    @Test fun lightPullCannotLatchEvenWithRetentionEnabled() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(false)
        val pull = HomePull(this, true, retained).apply { height = 1000; subtle = true }
        pull.onPostScroll(Offset.Zero, Offset(0f, 600f), NestedScrollSource.UserInput)
        assertTrue(pull.fraction in .01f.. .1f)
        pull.onPreFling(Velocity.Zero)
        delay(260)
        assertEquals(0f, pull.fraction, 0f)
        assertEquals(false, retained.value)
    }

    @Test fun menuCancellationPreservesSettledGradient() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(true)
        val pull = HomePull(this, true, retained).apply { height = 1000 }
        assertEquals(1f, pull.fraction, 0f)
        pull.bottomRelease()
        assertTrue(pull.armed)
        pull.reset()
        assertEquals(1f, pull.fraction, 0f)
        assertTrue(retained.value)
        assertTrue(!pull.armed)
    }

    @Test fun accessibilityToggleFillsAndRetains() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(false)
        val pull = HomePull(this, true, retained).apply { height = 1000 }
        assertTrue(pull.toggle())
        delay(700)
        assertEquals(1f, pull.fraction, .001f)
        assertTrue(retained.value)
        pull.toggle()
        delay(500)
        assertEquals(0f, pull.fraction, .001f)
        assertTrue(!retained.value)
    }

    @Test fun pressRequiresReleaseBeyondTheThresholdAndTeachesOnce() = runTest(frames) {
        val pull = HomePull(this, true, androidx.compose.runtime.mutableStateOf(true))
        pull.startPush(atBottom = false, x = .15f)
        assertTrue(pull.teach)
        pull.push(46f, 46f)
        assertTrue(pull.ready && pull.pinned)
        assertEquals(1f, pull.resistance, .002f)
        pull.push(0f, 46f)
        pull.releaseAmount(still = true)
        assertTrue(pull.pinned && !pull.showButton && !pull.hold)
        pull.startPush(atBottom = false, x = .15f)
        pull.releaseAmount(still = true)
        assertTrue(pull.showButton && pull.pinned)
        pull.startPush(atBottom = false, x = .15f)
        pull.push(47f, 46f)
        pull.releaseAmount(still = false)
        assertTrue(!pull.pinned && !pull.showButton)
        assertEquals(.225f, pull.anchor, .001f)
        delay(225)
        assertEquals(.5f, pull.fraction, .04f)
        delay(230)
        assertTrue(pull.toggle())
        delay(600)
        pull.startPush(atBottom = false, x = .8f)
        assertTrue(pull.hold && !pull.teach)
        pull.disarm()
    }

    @Test fun bottomReboundAndCancellationKeepTheSurfacePinned() = runTest(frames) {
        val pull = HomePull(this, true, androidx.compose.runtime.mutableStateOf(true))
        pull.startPush(atBottom = true, x = .9f)
        pull.push(64f, 64f)
        assertTrue(!pull.ready && pull.bottomDrag)
        pull.bottomRelease()
        delay(125)
        assertTrue(pull.resistance < 0f && pull.armed && pull.pinned)
        delay(300)
        assertEquals(0f, pull.resistance, 0f)
        assertTrue(pull.armed && pull.pinned)
        pull.startPush(atBottom = true, x = .9f)
        pull.push(66f, 64f, second = true)
        assertTrue(pull.ready)
        pull.reset()
        assertTrue(!pull.ready && !pull.bottomDrag && !pull.armed && pull.pinned)
        delay(1600)
        assertTrue(pull.pinned)
    }

    @Test fun glintRunsOnlyOnFirstRetainedFillAndStopsOnPause() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(false)
        val pull = HomePull(this, true, retained)
        assertTrue(pull.toggle())
        assertTrue(!pull.toggle())
        delay(720)
        assertTrue(pull.glint > 0f)
        pull.subtle = true
        pull.reset()
        assertEquals(0f, pull.glint, 0f)
        assertTrue(retained.value && !pull.pinned && !pull.toggle())
        pull.subtle = false
        pull.reset()
        assertTrue(pull.pinned)
        pull.fold()
        delay(500)
        assertTrue(pull.toggle())
        delay(720)
        assertEquals(0f, pull.glint, 0f)
        assertTrue(pull.pinned)
    }

    @Test fun foldingKeepsTheVisualArcUntilTheGradientSettles() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(true)
        val pull = HomePull(this, true, retained).apply { height = 1000 }
        pull.fold(.72f)
        assertTrue(pull.folding)
        assertTrue(!pull.pinned)
        delay(225)
        assertTrue(pull.fraction in .38f.. .62f)
        assertTrue(pull.folding)
        delay(250)
        assertEquals(0f, pull.fraction, .001f)
        assertTrue(!pull.folding)
        assertTrue(!retained.value)
    }

    @Test fun bottomFoldDoesNotLeaveAnAmountArcOrHalfFoldAfterInterrupt() = runTest(frames) {
        val retained = androidx.compose.runtime.mutableStateOf(true)
        val pull = HomePull(this, true, retained).apply { height = 1000 }
        pull.startPush(atBottom = true, x = .82f)
        pull.push(64f, 64f)
        pull.bottomRelease(second = false)
        assertTrue(pull.armed)
        pull.startPush(atBottom = true, x = .82f)
        pull.push(70f, 64f, second = true)
        pull.bottomRelease(second = true)
        assertTrue(pull.folding)
        assertTrue(pull.foldingFromBottom)
        assertTrue(!pull.pinned)
        pull.cancelTransient()
        assertTrue(!pull.folding)
        assertTrue(!pull.foldingFromBottom)
        assertEquals(0f, pull.fraction, .001f)
        assertEquals(0f, pull.resistance, .001f)
        assertTrue(!retained.value)
    }
}
