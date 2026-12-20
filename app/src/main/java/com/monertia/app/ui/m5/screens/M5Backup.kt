package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.*
import com.monertia.app.data.*
import com.monertia.app.data.backup.*

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.Alignment
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.AppGraph
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.RAW_NOTIFICATION_RETENTION_DAYS
import com.monertia.app.data.RawNotificationStats
import com.monertia.app.data.backup.BackupCrypto
import com.monertia.app.data.backup.BackupException
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.backup.createLocalSnapshotNow
import com.monertia.app.data.backup.ensureDailyLocalSnapshot
import com.monertia.app.data.backup.exportEncryptedBackup
import com.monertia.app.data.backup.restoreEncryptedBackup
import com.monertia.app.data.backup.restoreLocalSnapshotBackup
import com.monertia.app.data.clearAllRawNotifications
import com.monertia.app.data.cleanupExpiredRawNotifications
import com.monertia.app.data.rawNotificationStats
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

private fun displayNameOf(context: android.content.Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx) ?: ""
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "备份文件"
}

private fun backupTime(at: Long): String {
    val t = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    return "%04d-%02d-%02d %02d:%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
}

private fun reasonLabel(reason: String, ordinal: Int? = null): String = when {
    reason.startsWith("daily") -> "每日自动"
    reason.startsWith("manual") -> "手动创建"
    reason.startsWith("pre-restore") -> "恢复前自动"
    reason.startsWith("legacy-review") -> ordinal?.let { "旧账核对快照 #${it + 1}" } ?: "旧账核对快照"
    else -> "本机快照"
}

private fun countsBrief(counts: Map<String, Long>): String {
    val tx = counts["transactions"] ?: 0L
    val acc = counts["accounts"] ?: 0L
    val rev = counts["transaction_revisions"] ?: 0L
    val imports = counts["import_batches"] ?: 0L
    return "交易 $tx · 账户 $acc · 修订 $rev · 导入批次 $imports"
}

@Composable
private fun M5PasswordInput(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String,
    error: String? = null
) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth()) {
        Text(label, color = c.sub, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 6.dp))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            textStyle = TextStyle(color = c.ink, fontSize = 14.sp, lineHeight = 20.sp),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                androidx.compose.foundation.layout.Box(
                    Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(12.dp))
                        .background(c.bg).border(1.dp, if (error != null) c.danger else c.line, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 13.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, color = c.muted.copy(alpha = 0.75f), fontSize = 14.sp)
                    inner()
                }
            }
        )
        if (error != null) Text(error, color = c.danger, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 5.dp))
    }
}

@Composable
fun M5BackupScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui
) {
    val context = LocalContext.current
    val c = LocalM5Colors.current
    var snapshots by remember { mutableStateOf<List<BackupManager.LocalSnapshotInfo>?>(null) }
    var rawStats by remember { mutableStateOf<RawNotificationStats?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<BackupManager.ExportResult?>(null) }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(tick) {
        if (tick == 0) {
            runCatching { repo.ensureDailyLocalSnapshot(context) }
            runCatching { repo.refresh() }
        }
        runCatching { withContext(Dispatchers.IO) { BackupManager.listLocalSnapshots(context) } }
            .onSuccess { snapshots = it }
            .onFailure { error = it.message ?: "读取本机快照失败" }
        runCatching { repo.rawNotificationStats() }.onSuccess { rawStats = it }
            .onFailure { error = it.message ?: "读取通知统计失败" }
    }

    fun begin(): Boolean {
        if (busy) return false
        error = null
        notice = null
        return true
    }

    fun openRestore(snapshot: BackupManager.LocalSnapshotInfo?) {
        if (!begin()) return
        ui.sheet.showForm(if (snapshot == null) "从文件恢复" else "恢复本地快照") { close ->
            RestoreCheck(repo, snapshot, close) { block ->
                if (!busy) {
                    busy = true
                    close()
                    scope.launch {
                        try {
                            val result = AppGraph.replaceLedger(context, repo, block)
                            Toast.makeText(context.applicationContext, result.message, Toast.LENGTH_LONG).show()
                        } catch (e: Exception) {
                            error = e.message ?: "恢复失败，请核对账本"
                            Toast.makeText(context.applicationContext, error, Toast.LENGTH_LONG).show()
                        } finally {
                            busy = false
                            tick++
                        }
                    }
                }
            }
        }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val payload = pendingExport
        pendingExport = null
        if (uri == null || payload == null) {
            busy = false
            if (uri == null) notice = "已取消导出" else error = "导出已中断，请重新导出"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(payload.bytes) }
                        ?: throw BackupException("无法写入，请重新选择位置")
                }
                notice = "已导出加密备份 · ${payload.bytes.size / 1024} KB\n${countsBrief(payload.meta.tableCounts)}"
                ui.toast("已导出加密备份")
            } catch (e: Exception) {
                error = "导出失败，文件可能不完整。${e.message.orEmpty()}"
            } finally {
                busy = false
                tick++
            }
        }
    }

    fun export() {
        if (!begin()) return
        ui.sheet.showForm("导出加密备份") { close ->
            ExportBackupSheetContent({ pass ->
                if (!busy) {
                    busy = true
                    close()
                    scope.launch {
                        try {
                            val result = repo.exportEncryptedBackup(context, pass)
                            pendingExport = result
                            exporter.launch(result.fileName)
                        } catch (e: Exception) {
                            pendingExport = null
                            busy = false
                            error = e.message ?: "导出失败，请重试"
                        }
                    }
                }
            }, close)
        }
    }

    fun createSnapshot() {
        if (!begin()) return
        busy = true
        scope.launch {
            try {
                val snapshot = repo.createLocalSnapshotNow(context, "manual")
                notice = "已创建本机快照 · ${snapshot.sizeBytes / 1024} KB\n${countsBrief(snapshot.tableCounts)}"
                ui.toast("已创建本地快照")
                tick++
            } catch (e: Exception) {
                error = e.message ?: "创建本机快照失败"
            } finally {
                busy = false
            }
        }
    }

    fun clean(all: Boolean, close: () -> Unit) {
        if (!begin()) return
        busy = true
        close()
        scope.launch {
            try {
                val result = if (all) repo.clearAllRawNotifications() else repo.cleanupExpiredRawNotifications()
                notice = result.message
                tick++
                runCatching { repo.refresh() }
            } catch (e: Exception) {
                error = e.message ?: "清理失败"
            } finally {
                busy = false
            }
        }
    }

    fun privacy() {
        if (!begin()) return
        ui.sheet.showPage("通知原文清理") { close ->
            val stats = rawStats
            var all by remember { mutableStateOf<Boolean?>(null) }
            Spacer(Modifier.height(10.dp))
            M13Metric("默认保留 ${stats?.retentionDays ?: RAW_NOTIFICATION_RETENTION_DAYS} 天",
                stats?.let { "${it.recordsWithRawText} 条原文" } ?: "读取中…",
                stats?.let { "已过期 ${it.expiredWithRawText} 条 · 共 ${it.totalRecords} 条通知记录" }.orEmpty())
            val target = all
            if (target == null) {
                M13Group {
                    for (clearAll in listOf(false, true)) {
                        if (clearAll) M5Divider()
                        val rowShape = RoundedCornerShape(10.dp)
                        Row(Modifier.fillMaxWidth().clip(rowShape).m5Pressable(shape = rowShape) { all = clearAll }.padding(vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(if (clearAll) "清理全部" else "清理过期", color = c.danger, fontSize = 15.sp)
                                M13Hint(if (clearAll) "包括待核对记录中的原文" else "保留待核对记录中的原文")
                            }
                            M5Icon("chev", c.danger, 16.dp)
                        }
                    }
                    M13Fact("取消", onClick = close)
                }
                stats?.let {
                    M13Hint("待核对 ${it.openPending} 条，其中 ${it.openPendingWithRawText} 条含原文。", Modifier.padding(top = 12.dp))
                }
                M13Hint("清理后保留流水、修订、导入记录和结构化凭证。本机已有快照仍可能含原文。")
            } else {
                M13Fields {
                    Text(if (target) "清理全部通知原文？" else "清理过期通知原文？",
                        color = c.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    M13Hint(if (target) "将清空通知和待办原文，无法撤销。交易和去重信息保留。"
                        else "将清空过期通知及已处理待办的过期原文，无法撤销。")
                    M5Button("确认清理", { clean(target, close) }, destructive = true)
                    M5Button("取消", { all = null }, kind = M5ButtonKind.SECONDARY)
                }
            }
        }
    }

    M5DataChildPage("备份与隐私", ui.back, footer = {
        M13Footer { M13FooterAction("创建本地快照", enabled = !busy, onClick = ::createSnapshot) }
    }) {
        Spacer(Modifier.height(6.dp))
        val local = snapshots
        Column(Modifier.fillMaxWidth().m13Paper().padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("本机快照", Modifier.weight(1f), color = c.ink, fontSize = 15.sp)
                M13Spot("shield", M13Tone.Mint)
            }
            Row(Modifier.padding(vertical = 7.dp), verticalAlignment = Alignment.Bottom) {
                Text(local?.size?.toString() ?: "—", color = c.brand, fontSize = 38.sp, fontWeight = FontWeight.Bold)
                Text(" / ${BackupManager.KEEP_SNAPSHOTS}", Modifier.padding(bottom = 4.dp),
                    color = c.brand, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                M13Hint("最多保留 ${BackupManager.MAX_SNAPSHOT_AGE_DAYS} 天", Modifier.weight(1f))
                M13Hint("始终保留最新一份")
            }
        }
        Spacer(Modifier.height(12.dp))
        if (busy) M13Hint("处理中…")
        error?.let { M13FormError(it) }
        notice?.let { M5Banner(it, Modifier.padding(bottom = 12.dp)) }
        M13Group {
            M13Fact("从文件恢复", sub = "选择并校验副本", first = true, minHeight = 62.dp) { openRestore(null) }
            M13Row("shield", "导出加密备份", "不含通知原文", tone = M13Tone.Mint, minHeight = 65.dp, onClick = ::export)
            M13Row("layers", "原文保留与清理", rawStats?.let { "${it.recordsWithRawText} 条" } ?: "读取中…",
                tone = M13Tone.Mint, minHeight = 65.dp, onClick = ::privacy)
        }
        Spacer(Modifier.height(8.dp))
        M13Section("快照记录")
        M13Group {
            when {
                local == null -> M13Hint("读取中…", Modifier.padding(vertical = 16.dp))
                local.isEmpty() -> M13Hint("暂无本机快照", Modifier.padding(vertical = 16.dp))
                else -> local.forEachIndexed { index, info ->
                    val tx = info.tableCounts["transactions"]?.let { " · $it 笔流水" }.orEmpty()
                    M13Row("clock", reasonLabel(info.reason, index), M5Format.dateTimeShort(info.createdAt) + tx,
                        "${info.sizeBytes / 1024} KB", M13Tone.Mint, first = index == 0, minHeight = 65.dp) { openRestore(info) }
                }
            }
        }
    }
}

@Composable
private fun RestoreCheck(
    repo: MonertiaRepository, snapshot: BackupManager.LocalSnapshotInfo?, close: () -> Unit,
    restore: (suspend () -> BackupManager.RestoreResult) -> Unit
) {
    val context = LocalContext.current
    val worker = rememberCoroutineScope()
    val fileMode = snapshot == null
    var name by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<ByteArray?>(null) }
    var pass by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf<BackupManager.RestorePreview?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        reading = true
        checked = null
        pass = ""
        file = null
        name = ""
        error = null
        worker.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0 || output.size().toLong() + read > BackupCrypto.MAX_DB_BYTES + 10L * 1024 * 1024)
                                throw BackupException("备份文件过大或无法读取")
                            output.write(buffer, 0, read)
                        }
                        output.toByteArray()
                    } ?: throw BackupException("无法读取所选文件")
                    if (bytes.isEmpty()) throw BackupException("文件为空，请重新选择")
                    displayNameOf(context, uri) to bytes
                }
                name = result.first
                file = result.second
            } catch (e: Exception) {
                error = e.message ?: "读取失败，请重新选择"
            } finally {
                reading = false
            }
        }
    }

    val reviewed = checked
    val data = file
    val ready = !fileMode || (data != null && pass.length >= BackupCrypto.MIN_PASSPHRASE)
    val status = when {
        reading -> "读取中…"
        checking -> "校验中…"
        reviewed != null -> "校验通过"
        error != null -> "校验未完成"
        else -> "等待校验"
    }
    fun submit() {
        if (checking || reading || !ready) return
        val password = pass
        if (reviewed != null) {
            restore {
                if (snapshot != null) repo.restoreLocalSnapshotBackup(context, snapshot, reviewed = reviewed)
                else repo.restoreEncryptedBackup(context, requireNotNull(data), password, reviewed = reviewed)
            }
            return
        }
        checking = true
        error = null
        worker.launch {
            try {
                checked = if (snapshot != null) BackupManager.previewLocal(context, repo.db, snapshot)
                    else BackupManager.previewEncrypted(context, repo.db, requireNotNull(data), password)
            } catch (e: Exception) {
                error = e.message ?: "无法校验备份"
            } finally {
                checking = false
            }
        }
    }
    M13Form(if (reviewed == null) "校验并查看差异" else "确认恢复", ::submit, ready,
        busy = checking || reading, error = error, destructive = reviewed != null) {
        val info = snapshot?.let { "${reasonLabel(it.reason)} · ${backupTime(it.createdAt)}" }
            ?: name.ifBlank { "加密备份" }
        val note = when {
            reviewed != null -> "${backupTime(reviewed.exportedAt)} · v${reviewed.originalVersion}" +
                reviewed.appVersion?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            fileMode -> data?.let { "${it.size / 1024} KB · 不含通知原文" } ?: "选择 .mnbackup 文件"
            else -> "仅限本机 · 可能包含通知原文"
        }
        M13CheckHeader(info, status, note)
        if (reviewed == null && fileMode) M13Fields {
            M13Fact(if (data == null) "选择备份文件" else "更换文件", first = true, onClick =
                if (checking || reading) null else ({
                    try { picker.launch(arrayOf("*/*")) }
                    catch (_: android.content.ActivityNotFoundException) { error = "未找到系统文件选择器" }
                }))
            M5Divider()
            M5PasswordInput(pass, { if (!checking && !reading) { pass = it; error = null } },
                "备份口令", "输入导出时设置的口令")
            M13Hint("校验通过后可查看余额和记录数的变化。")
        }
        if (reviewed != null) {
            val from = reviewed.current
            val to = reviewed.replacement
            fun cash(value: Long?) = value?.let { M5Format.signedMoney(it) } ?: "超出金额范围"
            M13Group {
                M13Fact("可用现金", "${cash(from.cashCents)} → ${cash(to.cashCents)}", first = true)
                M13Fact("流水记录", "${from.transactions} → ${to.transactions}")
                M13Fact("全部账户", "${from.accounts} → ${to.accounts}")
                M13Fact("修订记录", "${from.revisions} → ${to.revisions}")
                M13Fact("导入批次", "${from.imports} → ${to.imports}")
            }
            M5Banner("恢复会替换当前账本。替换前自动保存本机快照，完成后重新加载。", kind = M5BannerKind.WARN)
        }
        M13Group { M13Fact("取消恢复", first = true, onClick = close) }
    }
}

@Composable
private fun ExportBackupSheetContent(onExport: (String) -> Unit, close: () -> Unit) {
    var pass by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val invalid = when {
        pass.isNotEmpty() && pass.length < BackupCrypto.MIN_PASSPHRASE -> "口令至少 ${BackupCrypto.MIN_PASSPHRASE} 个字符"
        repeat.isNotEmpty() && pass != repeat -> "两次口令不一致"
        else -> null
    }
    M13Form("选择位置并导出", { onExport(pass) }, pass.isNotEmpty() && pass == repeat && invalid == null,
        error = invalid) {
        M13Fields {
            M13Hint("跨设备恢复时需要口令。口令只由你保管，遗失后无法找回。")
            M5PasswordInput(pass, { pass = it }, "备份口令", "至少 ${BackupCrypto.MIN_PASSPHRASE} 个字符")
            M5Divider()
            M5PasswordInput(repeat, { repeat = it }, "再次输入", "确认口令")
            M5Divider()
            M13Hint("包含账本、信用、预算、导入和修订记录，不含通知原文。")
            M13Fact("取消导出", first = true, onClick = close)
        }
    }
}
