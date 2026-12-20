package com.monertia.app.ui.m5.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.BuildConfig
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.update.AppSigningInfo
import com.monertia.app.data.update.AppUpdateManager
import com.monertia.app.data.update.AppUpdateManager.UpdateCheckStatus
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun copyText(context: Context, label: String, text: String, ui: M5Ui, toast: String) {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    ui.toast(toast)
}

private fun openUrl(context: Context, url: String, ui: M5Ui) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        copyText(context, "Monertia URL", url, ui, "未找到浏览器，已复制链接")
    }
}

private data class LegalDocSection(
    val path: String,
    val isPlainText: Boolean,
    val reflowPlain: Boolean = false
)

/**
 * 离线法律与隐私文档阅读页：
 * - 仅保留顶部返回，让长文档获得完整自然的滚动阅读区域；
 * - Markdown 文档按结构渲染标题、段落、加粗、行内代码、列表与表格；
 * - GPL 原文保持等宽纯文本，不改写任何法律措辞。
 */
@Composable
private fun LegalAssetPage(title: String, sections: List<LegalDocSection>, onBack: () -> Unit) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    var loaded by remember(sections) { mutableStateOf<List<Pair<LegalDocSection, String>>?>(null) }
    var failed by remember(sections) { mutableStateOf(false) }

    LaunchedEffect(sections) {
        failed = false
        loaded = withContext(Dispatchers.IO) {
            runCatching {
                sections.map { sec ->
                    val text = context.assets.open(sec.path).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                    sec to text
                }
            }.onFailure {
                failed = true
            }.getOrNull()
        }
    }

    M5DataChildPage(title, onBack) {
        when {
            failed -> {
                M13Panel(Modifier.padding(top = 8.dp)) {
                    Text(
                        "读取文档失败，请重新安装应用或前往 GitHub 仓库查看。",
                        modifier = Modifier.padding(vertical = 8.dp),
                        color = c.sub,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp
                    )
                }
            }
            loaded == null -> {
                M13Panel(Modifier.padding(top = 8.dp)) {
                    Text(
                        "正在加载…",
                        modifier = Modifier.padding(vertical = 8.dp),
                        color = c.sub,
                        fontSize = 13.5.sp
                    )
                }
            }
            else -> {
                loaded!!.forEachIndexed { idx, (sec, text) ->
                    M13Panel(Modifier.padding(top = if (idx == 0) 8.dp else 12.dp)) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            if (sec.isPlainText) {
                                LegalPlainTextView(text, reflow = sec.reflowPlain)
                            } else {
                                LegalMarkdownView(text)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppInfoAndSigningPage(onBack: () -> Unit, ui: M5Ui) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val certSha256 = remember { AppSigningInfo.readSigningCertSha256(context) }
    val officialMatch = AppSigningInfo.matchesOfficialFingerprint(certSha256)
    val (archLabel, archValue) = remember { AppSigningInfo.readArchLabelAndValue(context) }

    M5DataChildPage("应用信息与签名", onBack) {
        M13Label("应用信息")
        M13Panel {
            M13Fact("应用名称", "Monertia", first = true)
            M13Fact("包名", BuildConfig.APPLICATION_ID)
            M13Fact("版本号", BuildConfig.VERSION_NAME)
            M13Fact("构建号", BuildConfig.VERSION_CODE.toString())
            M13Fact("构建类型", BuildConfig.BUILD_TYPE)
            M13Fact(archLabel, archValue)
            M13Fact("数据库版本", MonertiaDatabase.SCHEMA_VERSION.toString())
        }
        M13Label("签名信息")
        M13Panel {
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    officialMatch -> "与官方签名指纹一致"
                    certSha256 != null -> "与官方签名指纹不同（测试或第三方签名包）"
                    else -> "无法读取签名信息"
                },
                color = if (officialMatch) c.positive else c.warning,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.softSurface)
                    .padding(12.dp)
            ) {
                SelectionContainer {
                    Text(
                        certSha256?.let { AppSigningInfo.formatFingerprintLines(it) } ?: "不可用",
                        color = c.ink,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 19.sp
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (certSha256 != null) {
                M5Button("复制指纹", {
                    copyText(context, "Monertia SHA-256", certSha256, ui, "已复制签名指纹")
                }, Modifier.fillMaxWidth(), kind = M5ButtonKind.SECONDARY)
            }
            Spacer(Modifier.height(6.dp))
            M13Hint("Monertia 名称与 Logo 的品牌权利归 Saevyrel 所有，独立于 GPL-3.0-only 源代码许可证。")
            Spacer(Modifier.height(6.dp))
        }
    }
}

internal fun updateRowStatusLabel(update: AppUpdateManager.UpdateUiState): String = when {
    update.checking -> "检查中…"
    update.showBadge -> "发现新版"
    update.hasUpdate -> update.latestTag.orEmpty()
    update.checkStatus == UpdateCheckStatus.UP_TO_DATE -> "已是最新"
    update.checkStatus == UpdateCheckStatus.NO_PUBLIC_RELEASE -> "暂无发布"
    update.checkStatus == UpdateCheckStatus.FAILED -> "检查失败"
    else -> ""
}

internal fun updateSheetLatestLabel(update: AppUpdateManager.UpdateUiState): String = when {
    update.hasUpdate && !update.latestTag.isNullOrBlank() -> update.latestTag
    update.checkStatus == UpdateCheckStatus.UP_TO_DATE && !update.latestTag.isNullOrBlank() -> update.latestTag
    update.checkStatus == UpdateCheckStatus.NO_PUBLIC_RELEASE -> "暂无公开版本"
    update.checkStatus == UpdateCheckStatus.FAILED -> update.latestTag ?: "检查失败"
    else -> "尚未检查"
}

@Composable
fun M5AboutScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val update by AppUpdateManager.state.collectAsState()
    var subPage by rememberSaveable { mutableStateOf("") }

    BackHandler(enabled = subPage.isNotEmpty()) { subPage = "" }
    LaunchedEffect(Unit) { AppUpdateManager.init(context) }

    when (subPage) {
        "appinfo" -> {
            AppInfoAndSigningPage(onBack = { subPage = "" }, ui = ui)
            return
        }
        "gpl" -> {
            LegalAssetPage(
                title = "开源许可证",
                sections = listOf(LegalDocSection("legal/LICENSE-GPL-3.0.txt", isPlainText = true, reflowPlain = true)),
                onBack = { subPage = "" }
            )
            return
        }
        "thirdparty" -> {
            LegalAssetPage(
                title = "第三方许可证",
                sections = listOf(LegalDocSection("legal/THIRD_PARTY_LICENSES.md", isPlainText = false)),
                onBack = { subPage = "" }
            )
            return
        }
        "privacy" -> {
            LegalAssetPage(
                title = "隐私政策",
                sections = listOf(LegalDocSection("legal/PRIVACY.md", isPlainText = false)),
                onBack = { subPage = "" }
            )
            return
        }
    }

    fun openUpdateSheet() {
        ui.sheet.show("检查更新") { close ->
            val current by AppUpdateManager.state.collectAsState()
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                M13Panel {
                    M13Fact("当前版本", BuildConfig.VERSION_NAME, first = true)
                    M13Fact(
                        "最新正式版",
                        updateSheetLatestLabel(current),
                        color = when {
                            current.hasUpdate -> c.brand
                            current.checkStatus == UpdateCheckStatus.FAILED -> c.warning
                            else -> c.ink
                        }
                    )
                    if (current.latestPublishedAt.isNotBlank() && current.checkStatus != UpdateCheckStatus.NO_PUBLIC_RELEASE) {
                        M13Fact("发布日期", current.latestPublishedAt)
                    }
                    if (current.lastCheckedAt > 0L) {
                        M13Fact("上次检查", M5Format.dateTimeShort(current.lastCheckedAt))
                    }
                }
                if (current.hasUpdate) {
                    Text("更新内容", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Box(
                        Modifier.fillMaxWidth().heightIn(max = 220.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(c.softSurface)
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp)
                    ) {
                        LegalMarkdownView(current.latestBody.ifBlank { "详见 GitHub Release 页面。" })
                    }
                } else {
                    val hint = current.message ?: when (current.checkStatus) {
                        UpdateCheckStatus.UP_TO_DATE -> "当前已是最新正式版。"
                        UpdateCheckStatus.NO_PUBLIC_RELEASE -> "仓库暂无已发布的正式版本。"
                        UpdateCheckStatus.FAILED -> "上次检查失败，请检查网络或稍后重试。"
                        else -> null
                    }
                    hint?.let { M13Hint(it) }
                }
                M13Group {
                    M5SwitchRow(
                        title = "启动时自动检查更新",
                        subtitle = "每 24 小时最多检查一次，仅向 GitHub 查询最新版本信息，不上传账本数据。",
                        checked = current.autoCheckEnabled,
                        onChange = { AppUpdateManager.setAutoCheckEnabled(context, it) }
                    )
                }
                if (current.hasUpdate) {
                    M5Button("前往下载", {
                        openUrl(context, current.latestUrl, ui)
                    }, Modifier.fillMaxWidth())
                    if (current.showBadge) {
                        M5Button("忽略此版本", {
                            AppUpdateManager.dismissLatest(context)
                            ui.toast("已忽略 ${current.latestTag}")
                            close()
                        }, Modifier.fillMaxWidth(), kind = M5ButtonKind.SECONDARY)
                    }
                }
                M5Button(
                    text = if (current.checking) "检查中…" else "立即检查",
                    onClick = {
                        if (!current.checking) {
                            scope.launch {
                                val next = AppUpdateManager.checkNow(context, manual = true)
                                next.message?.let { ui.toast(it) }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = if (current.hasUpdate) M5ButtonKind.OUTLINE else M5ButtonKind.PRIMARY,
                    enabled = !current.checking,
                    loading = current.checking
                )
                M13Hint("下载将在系统浏览器中打开 GitHub Release 页面。")
            }
        }
    }

    M5DataChildPage("关于 Monertia", ui.back) {
        Column(
            Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier.size(80.dp).clip(RoundedCornerShape(19.dp)).background(
                    Brush.linearGradient(listOf(Color(0xFFE6FA99), Color(0xFF9CE4D4)))
                ),
                contentAlignment = Alignment.Center
            ) {
                M5Mark(54.dp, Color(0xFF253369))
            }
            Text("Monertia", Modifier.padding(top = 14.dp), color = c.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(
                "版本 ${BuildConfig.VERSION_NAME}",
                Modifier.padding(top = 4.dp),
                color = c.sub,
                fontSize = 13.5.sp
            )
        }
        M13Panel(Modifier.padding(top = 4.dp)) {
            M13Fact(
                label = "检查更新",
                value = updateRowStatusLabel(update),
                color = when {
                    update.showBadge -> c.brand
                    update.checkStatus == UpdateCheckStatus.FAILED -> c.warning
                    else -> c.ink
                },
                minHeight = 52.dp,
                first = true,
                showDot = update.showBadge,
                onClick = ::openUpdateSheet
            )
            M13Fact("应用信息与签名", minHeight = 52.dp) {
                subPage = "appinfo"
            }
            M13Fact("开发者", value = AppSigningInfo.DEVELOPER_NAME, minHeight = 52.dp) {
                openUrl(context, AppSigningInfo.DEVELOPER_URL, ui)
            }
            M13Fact("源代码", value = "GitHub", minHeight = 52.dp) {
                openUrl(context, AppUpdateManager.GITHUB_REPO_URL, ui)
            }
            M13Fact("开源许可证", value = "GPL-3.0-only", minHeight = 52.dp) {
                subPage = "gpl"
            }
            M13Fact("第三方许可证", minHeight = 52.dp) {
                subPage = "thirdparty"
            }
            M13Fact("隐私政策", minHeight = 52.dp) {
                subPage = "privacy"
            }
            M13Fact("诊断信息", minHeight = 52.dp) { ui.go(M5Route.Diagnostics) }
        }
    }
}
