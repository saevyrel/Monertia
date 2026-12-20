package com.monertia.app.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdateManagerTest {

    @Test
    fun parsesGithubLatestReleaseJsonAndSanitizesForeignUrls() {
        val raw = """
            {
              "tag_name": "v1.0.0",
              "name": "Monertia 1.0",
              "body": "- 修复问题\n- 新增特性",
              "html_url": "https://github.com/saevyrel/Monertia/releases/tag/v1.0.0",
              "published_at": "2026-12-20T06:00:00Z",
              "draft": false,
              "prerelease": false
            }
        """.trimIndent()
        val parsed = AppUpdateManager.parseReleaseJson(raw)
        assertNotNull(parsed)
        assertEquals("v1.0.0", parsed!!.tagName)
        assertEquals("2026-12-20", parsed.publishedAt)
        assertFalse(parsed.draft)
        assertFalse(parsed.preRelease)
        assertEquals("https://github.com/saevyrel/Monertia/releases/tag/v1.0.0", parsed.htmlUrl)

        assertEquals(
            AppUpdateManager.GITHUB_REPO_URL,
            AppUpdateManager.sanitizeReleaseUrl("https://evil.example/fake.apk")
        )
        assertEquals(
            AppUpdateManager.GITHUB_REPO_URL,
            AppUpdateManager.sanitizeReleaseUrl("javascript:alert(1)")
        )
    }

    @Test
    fun badgeReflectsHasUpdateAndDismissedTag() {
        val state = AppUpdateManager.UpdateUiState(
            hasUpdate = true,
            latestTag = "v1.0.0",
            dismissedTag = null
        )
        assertTrue(state.showBadge)
        assertFalse(state.copy(dismissedTag = "v1.0.0").showBadge)
        assertTrue(state.copy(latestTag = "v1.0.1", dismissedTag = "v1.0.0").showBadge)
        assertFalse(state.copy(hasUpdate = false).showBadge)
    }

    @Test
    fun statusLabelsNeverClaimUpToDateWithoutSuccessfulCheck() {
        val unknown = AppUpdateManager.UpdateUiState(
            lastCheckedAt = 123L,
            checkStatus = AppUpdateManager.UpdateCheckStatus.UNKNOWN
        )
        assertEquals("", com.monertia.app.ui.m5.screens.updateRowStatusLabel(unknown))
        assertEquals("尚未检查", com.monertia.app.ui.m5.screens.updateSheetLatestLabel(unknown))

        val noRelease = unknown.copy(checkStatus = AppUpdateManager.UpdateCheckStatus.NO_PUBLIC_RELEASE)
        assertEquals("暂无发布", com.monertia.app.ui.m5.screens.updateRowStatusLabel(noRelease))
        assertEquals("暂无公开版本", com.monertia.app.ui.m5.screens.updateSheetLatestLabel(noRelease))

        val failed = unknown.copy(checkStatus = AppUpdateManager.UpdateCheckStatus.FAILED)
        assertEquals("检查失败", com.monertia.app.ui.m5.screens.updateRowStatusLabel(failed))
        assertEquals("检查失败", com.monertia.app.ui.m5.screens.updateSheetLatestLabel(failed))

        val upToDate = unknown.copy(
            latestTag = "v0.13.9",
            checkStatus = AppUpdateManager.UpdateCheckStatus.UP_TO_DATE
        )
        assertEquals("已是最新", com.monertia.app.ui.m5.screens.updateRowStatusLabel(upToDate))
        assertEquals("v0.13.9", com.monertia.app.ui.m5.screens.updateSheetLatestLabel(upToDate))
    }

    @Test
    fun exhaustedGithubQuotaProducesResetAwareMessage() {
        val now = 1_797_770_000_000L
        val message = AppUpdateManager.rateLimitMessage(
            AppUpdateManager.HttpResponse(
                code = 403,
                body = "",
                remaining = 0,
                resetEpochSeconds = now / 1_000L + 61
            ),
            now
        )
        assertTrue(message.contains("API"))
        assertTrue(message.contains("2"))
    }

    @Test
    fun nonExhaustedForbiddenAndTooManyRequestsAreDistinguished() {
        val forbidden = AppUpdateManager.rateLimitMessage(
            AppUpdateManager.HttpResponse(code = 403, body = "", remaining = 10), 0L
        )
        val tooMany = AppUpdateManager.rateLimitMessage(
            AppUpdateManager.HttpResponse(code = 429, body = "", retryAfterSeconds = 61), 0L
        )
        assertTrue(forbidden.contains("HTTP 403"))
        assertTrue(tooMany.contains("2"))
    }

    @Test
    fun manualCooldownIsLongerThanDuplicateClickWindow() {
        assertEquals(600_000L, AppUpdateManager.MANUAL_CHECK_COOLDOWN_MS)
        assertTrue(AppUpdateManager.AUTO_CHECK_INTERVAL_MS > AppUpdateManager.MANUAL_CHECK_COOLDOWN_MS)
    }
}
