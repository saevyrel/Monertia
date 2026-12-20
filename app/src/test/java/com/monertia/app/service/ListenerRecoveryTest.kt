package com.monertia.app.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ListenerRecoveryTest {
    @Test fun m8105OnlyLatestAllowedConnectionCanPublish() = runTest {
        val hint = RecoveryHint()
        var calls = 0
        var allowed = false
        hint.schedule(this, { allowed }) { ++calls }
        testScheduler.advanceUntilIdle()
        assertEquals(0, calls)
        allowed = true
        hint.schedule(this, { allowed }) { ++calls }
        hint.schedule(this, { allowed }) { calls++; 4 }
        testScheduler.advanceTimeBy(2499)
        assertEquals(0, calls)
        testScheduler.advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(4, hint.count.value)
        hint.schedule(this, { allowed }) { ++calls }
        allowed = false
        testScheduler.advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(0, hint.count.value)
        allowed = true
        hint.schedule(this, { allowed }) { allowed = false; 7 }
        testScheduler.advanceUntilIdle()
        assertEquals(0, hint.count.value)
    }

    @Test fun noCallbackKeepsBackingOffPastThreeAttemptsAndNeverClaimsConnected() = runTest {
        val schedule = listOf(10_500L, 20_000L, 40_000L, 60_000L)
        val recovery = ListenerRecovery(this, { currentTime }, backoffScheduleMs = schedule, updateGlobalHealth = false)
        val times = mutableListOf<Long>()
        repeat(4) { recovery.start({ true }) { times.add(currentTime) } }
        // Advance through 5 attempts (>3) without invoking connected()
        advanceTimeBy(10_500L + 20_000L + 40_000L + 60_000L + 1_000L)
        assertTrue("应超过 3 次持续退避恢复，实际=${times.size}", times.size >= 5)
        assertEquals(listOf(0L, 10_500L, 30_500L, 70_500L, 130_500L), times.take(5))
        assertTrue(recovery.recovering.value)
        assertTrue(recovery.result.value.isEmpty())
        assertTrue(recovery.status.value.contains("第 5 次"))
        // 延迟连接回调 arrives on attempt 5
        recovery.connected()
        advanceUntilIdle()
        assertFalse(recovery.recovering.value)
        assertTrue(recovery.result.value.contains("已连接"))
        assertTrue(recovery.result.value.contains("5"))
        assertEquals("", recovery.status.value)
    }

    @Test fun revokedDuringWaitStopsImmediately() = runTest {
        val recovery = ListenerRecovery(this, { currentTime }, updateGlobalHealth = false)
        var granted = true
        var calls = 0
        recovery.start({ granted }) { calls++ }
        runCurrent()
        granted = false
        advanceUntilIdle()
        assertEquals(1, calls)
        assertFalse(recovery.recovering.value)
        assertEquals("", recovery.status.value)
        assertNull(recovery.lastFailureReason.value)
    }

    @Test fun connectedThenQuickDisconnectResetsAttemptsAndLastAttempt() = runTest {
        val recovery = ListenerRecovery(this, { currentTime }, updateGlobalHealth = false)
        val times = mutableListOf<Long>()
        recovery.start({ true }) { times.add(currentTime) }
        runCurrent()
        assertEquals(1, recovery.attemptCount.value)
        recovery.stop()
        assertEquals(0, recovery.attemptCount.value)
        // New round starts cleanly without waiting on old lastAttempt
        recovery.start({ true }) { times.add(currentTime) }
        advanceTimeBy(11_000L)
        recovery.stop()
        advanceUntilIdle()
        assertEquals(listOf(0L, 0L, 10_500L), times)
        assertEquals("", recovery.status.value)
    }

    @Test fun requestingIsNotProofOfConnection() = runTest {
        val recovery = ListenerRecovery(this, { currentTime }, updateGlobalHealth = false)
        var calls = 0
        recovery.start({ true }, initialDelay = 1000) { calls++ }
        advanceTimeBy(500)
        assertEquals(0, calls)
        advanceTimeBy(1000)
        assertEquals(1, calls)
        assertTrue(recovery.recovering.value)
        assertTrue(recovery.result.value.isEmpty())
        recovery.connected()
        advanceUntilIdle()
        assertEquals(1, calls)
        assertFalse(recovery.recovering.value)
        assertTrue(recovery.result.value.contains("已连接"))
        assertEquals("", recovery.status.value)
    }

    @Test fun backgroundRestartWaitsAndCancelsWhenGrantRemoved() = runTest {
        val recovery = ListenerRecovery(this, { currentTime }, updateGlobalHealth = false)
        var permitted = true
        recovery.start({ permitted }, initialDelay = 3000) { fail("授权已撤回") }
        runCurrent()
        permitted = false
        advanceUntilIdle()
        assertEquals("", recovery.status.value)
        assertEquals("", recovery.result.value)
        assertFalse(recovery.recovering.value)
    }

    @Test fun restrictedRequestsKeepBackingOffAndCanRecoverLater() = runTest {
        val recovery = ListenerRecovery(this, { currentTime }, updateGlobalHealth = false)
        var calls = 0
        recovery.start({ true }) { calls++; throw SecurityException("private") }
        advanceTimeBy(10_500L + 20_000L + 40_000L + 1_000L)
        assertTrue("受限后仍应按退避策略持续尝试，实际=$calls", calls >= 4)
        assertEquals("SecurityException", recovery.lastFailureReason.value)
        assertFalse(recovery.status.value.contains("private"))
        recovery.connected()
        assertTrue(recovery.result.value.contains("已连接"))
        assertNull(recovery.lastFailureReason.value)
        assertFalse(recovery.recovering.value)
    }

    @Test fun revocationClearsPreviousSuccessAndAutomaticReconnectDoesNotClaimARequest() = runTest {
        val recovery = ListenerRecovery(this, { currentTime }, updateGlobalHealth = false)
        var calls = 0
        recovery.start({ true }) { calls++ }
        runCurrent()
        recovery.connected()
        assertTrue(recovery.result.value.contains("本轮请求 1 次"))
        recovery.start({ false }) { calls++ }
        assertTrue(recovery.result.value.isEmpty())
        recovery.start({ true }, initialDelay = 1000) { calls++ }
        runCurrent()
        recovery.connected()
        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals("系统已自行连接", recovery.result.value)
    }

    @Test fun forceNowBreaksLongBackoffSleepRespectsCooldownAndPreservesAttempts() = runTest {
        val recovery = ListenerRecovery(
            this,
            { currentTime },
            backoffScheduleMs = listOf(300_000L),
            updateGlobalHealth = false
        )
        val times = mutableListOf<Long>()
        recovery.start({ true }) { times.add(currentTime) }
        runCurrent()
        assertEquals(1, recovery.attemptCount.value)
        // Too soon (< 3s cooldown): must NOT fire immediately
        advanceTimeBy(1_000L)
        assertFalse(recovery.start({ true }, forceNow = true) { times.add(currentTime) })
        runCurrent()
        assertEquals(listOf(0L), times)
        // After cooldown (>= 3s): immediately breaks 300s sleep and preserves attempt count (now 2)
        advanceTimeBy(3_000L)
        assertTrue(recovery.start({ true }, forceNow = true) { times.add(currentTime) })
        runCurrent()
        assertEquals(listOf(0L, 4_000L), times)
        assertEquals(2, recovery.attemptCount.value)
        assertTrue(recovery.status.value.contains("第 2 次"))
        recovery.stop()
    }
}
