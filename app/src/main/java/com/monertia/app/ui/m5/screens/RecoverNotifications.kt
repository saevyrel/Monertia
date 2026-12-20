package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.service.CaptureHealth
import com.monertia.app.service.VisibleNotifications
import com.monertia.app.service.VisiblePreview
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun RecoverNotificationsScreen(repo: MonertiaRepository, ui: M5Ui) {
    val c = LocalM5Colors.current
    val scope = rememberCoroutineScope()
    val connected by CaptureHealth.connected.collectAsState()
    var preview by remember { mutableStateOf<VisiblePreview?>(null) }
    var applying by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var request by remember { mutableIntStateOf(0) }
    val busy = scanning || applying
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }

    // Only presentation state survives a return. Re-read the visible notifications on
    // re-entry, reconnect, and explicit refresh. Cancelling a scan must not cancel a write.
    M5DataOnResume { if (!applying) request++ }
    LaunchedEffect(connected, request) {
        preview = null
        error = null
        if (!connected || applying) return@LaunchedEffect
        scanning = true
        try {
            preview = VisibleNotifications.preview(repo)
            com.monertia.app.service.ReconnectReview.hint.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "无法读取通知，请检查通知使用权和连接状态"
        } finally {
            scanning = false
        }
    }

    fun confirm(snapshot: VisiblePreview, row: RecoveryRow, target: ImportCandidate?) {
        if (busy) return
        val action = when {
            target == null -> "转入待确认"
            target.pending -> "补充待确认凭证"
            else -> "关联已有流水"
        }
        ui.sheet.show(action) { close ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(row.title(), color = c.ink, fontWeight = FontWeight.Bold)
                Text(notificationTime(row.time), color = c.sub, fontSize = 13.sp)
                if (target != null) {
                    Text("关联到 ${target.description} #${target.id} · ${notificationTime(target.at)}", color = c.ink)
                    Text("请核实是同一笔交易。只补充凭证，不新增流水或修改余额。", color = c.sub)
                } else {
                    if (row.candidates.isNotEmpty()) Text("发现相近记录。只有确定是另一笔交易时才单独恢复。", color = c.warning)
                    Text("通知将进入收件箱，确认后才入账。请核实交易实际发生时间和扣款账户。", color = c.sub)
                }
                Text("这条通知会保存在本机，沿用通知原文保留设置。", color = c.muted, fontSize = 12.sp)
                M5Button("确认$action", {
                    close()
                    if (busy || !connected || snapshot !== preview) {
                        ui.toast("通知列表已变化，请重新扫描")
                        return@M5Button
                    }
                    applying = true
                    result = null
                    error = null
                    scope.launch {
                        try {
                            result = VisibleNotifications.apply(repo, snapshot, row, target)
                            request++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            preview = null
                            error = e.message ?: "处理未完成，请核对收件箱后重新扫描"
                        } finally {
                            applying = false
                        }
                    }
                })
                M5Link("取消", { close() })
            }
        }
    }

    val snapshot = preview.takeIf { connected }
    val review = snapshot?.review
    val rows = review?.rows.orEmpty()
    val count = when {
        !connected -> "监听未连接"
        applying -> "处理中…"
        scanning -> "正在扫描…"
        review == null -> "待扫描"
        rows.isEmpty() -> "没有新通知"
        else -> "待核对 ${rows.size} 条"
    }

    M13TaskFrame("扫描通知栏", ui, ui.back, busy = applying) {
        LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PaddingValues(18.dp, 10.dp, 18.dp, 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item("status") {
                M13Group {
                    M13Captions("扫描结果", count, Modifier.padding(top = 14.dp))
                    if (connected) {
                        M13TaskRow("重新扫描", first = true, enabled = !busy) { result = null; request++ }
                    } else {
                        M13TaskRow("连接诊断", "检查通知使用权和监听状态", first = true, enabled = !busy) {
                            ui.go(M5Route.Diagnostics)
                        }
                    }
                    if (error != null || result != null) {
                        M13FormError(error)
                        result?.let { M13Hint(it) }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
            if (rows.groupBy { it.amount }.any { (amount, group) -> amount != null && group.size > 1 }) {
                item("same") { M13Hint("有多条同额通知。先转入一条，再核对其余通知是否属于同一笔。") }
            }
            if (snapshot != null) items(rows, key = { it.delivery }) { row ->
                M13Group {
                    M13Fact("${row.platform.label} · ${M5Format.dateTimeShort(row.time)}",
                        row.amount?.let(M5Format::yuan) ?: "待补金额", row.description, first = true)
                    if (row.candidates.isNotEmpty()) {
                        M13Hint("同额且时间相近，请核对是否为同一笔。", Modifier.padding(bottom = 8.dp))
                        for (candidate in row.candidates) {
                            val what = if (candidate.pending) "待确认凭证" else "已有流水"
                            M13TaskRow("查看$what #${candidate.id}", "${candidate.description} · ${M5Format.dateTimeShort(candidate.at)}",
                                enabled = !busy) {
                                ui.go(if (candidate.pending) M5Route.InboxItem(candidate.id) else M5Route.TxDetail(candidate.id))
                            }
                            M13TaskRow(if (candidate.pending) "补充待确认凭证" else "关联已有流水",
                                "只补充凭证，余额不变", enabled = !busy) { confirm(snapshot, row, candidate) }
                        }
                    }
                    M13TaskRow(if (row.candidates.isEmpty()) "转入待确认" else "是另一笔，单独待确认",
                        "收件箱核对后入账", enabled = !busy) { confirm(snapshot, row, null) }
                }
            }
            item("destinations") {
                M13Group {
                    M13TaskRow("去收件箱", first = true, enabled = !busy) { ui.go(M5Route.Inbox) }
                    if (connected) M13TaskRow("连接诊断", enabled = !busy) { ui.go(M5Route.Diagnostics) }
                    M13TaskRow("管理通知来源", enabled = !busy) { ui.go(M5Route.Sources) }
                    M13TaskRow("手动补录", enabled = !busy) { ui.openQuickAdd(QuickAddRequest()) }
                    M13TaskRow("统一导入", enabled = !busy) { ui.go(M5Route.Import) }
                }
            }
            if (snapshot != null && review != null) item("details") {
                var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                M13Disclosure("扫描明细", expanded, { expanded = !expanded }) {
                    M13Fact("已有记录或重复", "${review.known}", first = true)
                    M13Fact("规则跳过", "${review.ignored}")
                    M13Fact("分组摘要", "${snapshot.summaries}")
                    M13Fact("来源关闭", "${snapshot.disabled}")
                    M13Fact("无文本", "${snapshot.empty}")
                    M13Fact("读取失败", "${review.failed}")
                }
            }
            item("privacy") {
                M13Hint("仅扫描已开启来源的可见通知。扫描不保存原文，已划掉或隐藏的通知可能无法找回。")
            }
        }
    }
}

private val timeFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

private fun notificationTime(millis: Long): String =
    java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault()).format(timeFormat)

private fun RecoveryRow.title() =
    "${platform.label} · $description · ${amount?.let { M5Format.yuan(it) } ?: "金额待补"}"
