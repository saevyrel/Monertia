package com.monertia.app.data.update

import android.content.Context
import com.monertia.app.BuildConfig
import com.monertia.core.update.ReleaseVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Releases 正式版检查器（全应用唯一联网模块）。
 *
 * 隐私边界：
 * - 仅向公开接口发送 HTTPS GET 请求，读取 tag_name / name / body / html_url / published_at；
 * - 不携带任何账本、通知、账户、设备 ID 或 Cookie；
 * - 可在「关于 -> 检查更新」中随时关闭自动检查；
 * - 仅跳转系统浏览器打开 Release 页面，不申请 REQUEST_INSTALL_PACKAGES。
 */
internal object AppUpdateManager {
    const val GITHUB_REPO_URL = "https://github.com/saevyrel/Monertia"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/saevyrel/Monertia/releases/latest"
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60_000L
    const val MANUAL_CHECK_COOLDOWN_MS = 10L * 60_000L

    private const val PREFS_NAME = "monertia_update_prefs"
    private const val KEY_AUTO = "auto_check_enabled"
    private const val KEY_LAST_CHECK = "last_check_at"
    private const val KEY_TAG = "latest_tag"
    private const val KEY_NAME = "latest_name"
    private const val KEY_BODY = "latest_body"
    private const val KEY_URL = "latest_url"
    private const val KEY_PUBLISHED = "latest_published_at"
    private const val KEY_DISMISSED = "dismissed_tag"
    private const val KEY_STATUS = "last_check_status"

    enum class UpdateCheckStatus {
        UNKNOWN,
        UP_TO_DATE,
        UPDATE_AVAILABLE,
        NO_PUBLIC_RELEASE,
        FAILED
    }

    data class UpdateUiState(
        val autoCheckEnabled: Boolean = true,
        val checking: Boolean = false,
        val lastCheckedAt: Long = 0L,
        val latestTag: String? = null,
        val latestName: String? = null,
        val latestBody: String = "",
        val latestUrl: String = GITHUB_REPO_URL,
        val latestPublishedAt: String = "",
        val dismissedTag: String? = null,
        val message: String? = null,
        val hasUpdate: Boolean = false,
        val checkStatus: UpdateCheckStatus = UpdateCheckStatus.UNKNOWN
    ) {
        val showBadge: Boolean
            get() = hasUpdate && !latestTag.isNullOrBlank() && latestTag != dismissedTag
    }

    internal data class ParsedRelease(
        val tagName: String,
        val name: String,
        val body: String,
        val htmlUrl: String,
        val publishedAt: String,
        val draft: Boolean,
        val preRelease: Boolean
    )

    internal data class HttpResponse(
        val code: Int,
        val body: String,
        val remaining: Int? = null,
        val resetEpochSeconds: Long? = null,
        val retryAfterSeconds: Long? = null
    )

    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()
    @Volatile private var loaded = false

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            loaded = true
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val tag = prefs.getString(KEY_TAG, null)?.takeIf { it.isNotBlank() }
            val hasUpdate = tag != null && ReleaseVersion.isNewerFormalRelease(BuildConfig.VERSION_NAME, tag)
            val savedStatus = prefs.getString(KEY_STATUS, null)?.let { name ->
                runCatching { UpdateCheckStatus.valueOf(name) }.getOrNull()
            } ?: if (hasUpdate) UpdateCheckStatus.UPDATE_AVAILABLE else UpdateCheckStatus.UNKNOWN
            val effectiveStatus = if (hasUpdate) UpdateCheckStatus.UPDATE_AVAILABLE
                else if (savedStatus == UpdateCheckStatus.UPDATE_AVAILABLE) UpdateCheckStatus.UP_TO_DATE
                else savedStatus
            _state.value = UpdateUiState(
                autoCheckEnabled = prefs.getBoolean(KEY_AUTO, true),
                lastCheckedAt = prefs.getLong(KEY_LAST_CHECK, 0L),
                latestTag = tag,
                latestName = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() },
                latestBody = prefs.getString(KEY_BODY, "").orEmpty(),
                latestUrl = sanitizeReleaseUrl(prefs.getString(KEY_URL, null)),
                latestPublishedAt = prefs.getString(KEY_PUBLISHED, "").orEmpty(),
                dismissedTag = prefs.getString(KEY_DISMISSED, null)?.takeIf { it.isNotBlank() },
                hasUpdate = hasUpdate,
                checkStatus = effectiveStatus
            )
        }
    }

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        init(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_AUTO, enabled).apply()
        _state.value = _state.value.copy(autoCheckEnabled = enabled)
    }

    fun dismissLatest(context: Context) {
        init(context)
        val tag = _state.value.latestTag ?: return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_DISMISSED, tag).apply()
        _state.value = _state.value.copy(dismissedTag = tag)
    }

    /** 前台启动时调用：开启自动检查且距上次成功/尝试检查已满 24 小时才静默请求，失败零打扰。 */
    suspend fun checkIfDue(context: Context, nowMs: Long = System.currentTimeMillis()) {
        init(context)
        val current = _state.value
        if (!current.autoCheckEnabled || current.checking) return
        if (current.lastCheckedAt > 0L && nowMs >= current.lastCheckedAt &&
            nowMs - current.lastCheckedAt < AUTO_CHECK_INTERVAL_MS) return
        checkNow(context, manual = false, nowMs = nowMs)
    }

    suspend fun checkNow(
        context: Context,
        manual: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): UpdateUiState = withContext(Dispatchers.IO) {
        init(context)
        val app = context.applicationContext
        if (_state.value.checking) return@withContext _state.value
        val previousCheck = _state.value.lastCheckedAt
        if (manual && previousCheck > 0L && nowMs >= previousCheck &&
            nowMs - previousCheck < MANUAL_CHECK_COOLDOWN_MS) {
            return@withContext _state.value.copy(message = "\u521a\u521a\u5df2\u7ecf\u68c0\u67e5\u8fc7\uff0c\u8bf7\u7a0d\u540e\u518d\u8bd5")
        }
        _state.value = _state.value.copy(checking = true, message = if (manual) "正在检查正式版本…" else null)
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        try {
            val response = fetchLatestReleaseJson()
            val code = response.code
            val body = response.body
            when (code) {
                200 -> {
                    val parsed = parseReleaseJson(body)
                    if (parsed == null || parsed.draft || parsed.preRelease) {
                        prefs.edit()
                            .putLong(KEY_LAST_CHECK, nowMs)
                            .putString(KEY_STATUS, UpdateCheckStatus.NO_PUBLIC_RELEASE.name)
                            .apply()
                        _state.value = _state.value.copy(
                            checking = false,
                            lastCheckedAt = nowMs,
                            hasUpdate = false,
                            checkStatus = UpdateCheckStatus.NO_PUBLIC_RELEASE,
                            message = if (manual) "暂无已发布的正式版本" else null
                        )
                    } else {
                        val newer = ReleaseVersion.isNewerFormalRelease(
                            currentVersion = BuildConfig.VERSION_NAME,
                            candidateTag = parsed.tagName,
                            isDraft = parsed.draft,
                            isPreRelease = parsed.preRelease
                        )
                        val safeUrl = sanitizeReleaseUrl(parsed.htmlUrl)
                        val status = if (newer) UpdateCheckStatus.UPDATE_AVAILABLE else UpdateCheckStatus.UP_TO_DATE
                        prefs.edit()
                            .putLong(KEY_LAST_CHECK, nowMs)
                            .putString(KEY_TAG, parsed.tagName)
                            .putString(KEY_NAME, parsed.name)
                            .putString(KEY_BODY, parsed.body.take(8000))
                            .putString(KEY_URL, safeUrl)
                            .putString(KEY_PUBLISHED, parsed.publishedAt)
                            .putString(KEY_STATUS, status.name)
                            .apply()
                        _state.value = _state.value.copy(
                            checking = false,
                            lastCheckedAt = nowMs,
                            latestTag = parsed.tagName,
                            latestName = parsed.name,
                            latestBody = parsed.body.take(8000),
                            latestUrl = safeUrl,
                            latestPublishedAt = parsed.publishedAt,
                            hasUpdate = newer,
                            checkStatus = status,
                            message = when {
                                newer -> "发现新正式版 ${parsed.tagName}"
                                manual -> "当前已是最新正式版"
                                else -> null
                            }
                        )
                    }
                }
                404 -> {
                    prefs.edit()
                        .putLong(KEY_LAST_CHECK, nowMs)
                        .putString(KEY_STATUS, UpdateCheckStatus.NO_PUBLIC_RELEASE.name)
                        .apply()
                    _state.value = _state.value.copy(
                        checking = false,
                        lastCheckedAt = nowMs,
                        hasUpdate = false,
                        checkStatus = UpdateCheckStatus.NO_PUBLIC_RELEASE,
                        message = if (manual) "暂无已发布的正式版本" else null
                    )
                }
                403, 429 -> {
                    prefs.edit().putLong(KEY_LAST_CHECK, nowMs).putString(KEY_STATUS, UpdateCheckStatus.FAILED.name).apply()
                    _state.value = _state.value.copy(
                        checking = false,
                        lastCheckedAt = nowMs,
                        checkStatus = UpdateCheckStatus.FAILED,
                        message = if (manual) rateLimitMessage(response, nowMs) else null
                    )
                }
                else -> {
                    prefs.edit().putLong(KEY_LAST_CHECK, nowMs).putString(KEY_STATUS, UpdateCheckStatus.FAILED.name).apply()
                    _state.value = _state.value.copy(
                        checking = false,
                        lastCheckedAt = nowMs,
                        checkStatus = UpdateCheckStatus.FAILED,
                        message = if (manual) "检查失败（HTTP $code），请稍后再试" else null
                    )
                }
            }
        } catch (_: IOException) {
            prefs.edit().putLong(KEY_LAST_CHECK, nowMs).putString(KEY_STATUS, UpdateCheckStatus.FAILED.name).apply()
            _state.value = _state.value.copy(
                checking = false,
                lastCheckedAt = nowMs,
                checkStatus = UpdateCheckStatus.FAILED,
                message = if (manual) "无法连接 GitHub，请检查网络或稍后重试" else null
            )
        } catch (_: Exception) {
            prefs.edit().putLong(KEY_LAST_CHECK, nowMs).putString(KEY_STATUS, UpdateCheckStatus.FAILED.name).apply()
            _state.value = _state.value.copy(
                checking = false,
                lastCheckedAt = nowMs,
                checkStatus = UpdateCheckStatus.FAILED,
                message = if (manual) "解析更新信息失败，请稍后重试" else null
            )
        }
        _state.value
    }

    internal fun parseReleaseJson(raw: String): ParsedRelease? {
        if (raw.isBlank()) return null
        val obj = JSONObject(raw)
        val tag = obj.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val name = obj.optString("name").trim().ifEmpty { tag }
        val body = obj.optString("body").orEmpty().trim()
        val url = obj.optString("html_url").trim()
        val published = obj.optString("published_at").trim().take(10)
        return ParsedRelease(
            tagName = tag,
            name = name,
            body = body,
            htmlUrl = sanitizeReleaseUrl(url),
            publishedAt = published,
            draft = obj.optBoolean("draft", false),
            preRelease = obj.optBoolean("prerelease", false)
        )
    }

    internal fun sanitizeReleaseUrl(raw: String?): String {
        val u = raw?.trim().orEmpty()
        return if (u.startsWith("$GITHUB_REPO_URL/") || u == GITHUB_REPO_URL) u else GITHUB_REPO_URL
    }

    internal fun rateLimitMessage(response: HttpResponse, nowMs: Long): String {
        if (response.code == 403 && response.remaining == 0) {
            val resetMs = response.resetEpochSeconds?.let { it * 1_000L }
            if (resetMs != null && resetMs > nowMs) {
                val minutes = ((resetMs - nowMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                return "GitHub API \u914d\u989d\u5df2\u7528\u5c3d\uff0c\u9884\u8ba1 ${minutes} \u5206\u949f\u540e\u6062\u590d"
            }
            return "GitHub API \u914d\u989d\u5df2\u7528\u5c3d\uff0c\u8bf7\u7a0d\u540e\u518d\u8bd5"
        }
        if (response.code == 429) {
            val seconds = response.retryAfterSeconds
            return if (seconds != null && seconds > 0) {
                "GitHub \u8bf7\u6c42\u8fc7\u591a\uff0c\u8bf7 ${((seconds + 59) / 60).coerceAtLeast(1)} \u5206\u949f\u540e\u518d\u8bd5"
            } else "GitHub \u8bf7\u6c42\u8fc7\u591a\uff0c\u8bf7\u7a0d\u540e\u518d\u8bd5"
        }
        return "GitHub \u8fd4\u56de\u4e86\u62d2\u7edd\u8bf7\u6c42\uff08HTTP ${response.code}\uff09\uff0c\u8bf7\u7a0d\u540e\u518d\u8bd5"
    }

    private fun fetchLatestReleaseJson(): HttpResponse {
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 8_000
            useCaches = false
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Monertia/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(
                code = code,
                body = text,
                remaining = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull(),
                resetEpochSeconds = conn.getHeaderField("X-RateLimit-Reset")?.toLongOrNull(),
                retryAfterSeconds = conn.getHeaderField("Retry-After")?.toLongOrNull()
            )
        } finally {
            conn.disconnect()
        }
    }
}
