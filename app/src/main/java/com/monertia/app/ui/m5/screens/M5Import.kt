package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import com.monertia.app.ui.m5.*
import com.monertia.app.data.*

import android.net.Uri
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.CancellationException
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.BoxWithConstraints
import com.monertia.app.ui.m5.m5Toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.AccountView
import com.monertia.app.data.DashboardState
import com.monertia.app.data.ImportApplyResult
import com.monertia.app.data.ImportConfig
import com.monertia.app.data.ImportPreview
import com.monertia.app.data.ImportResolution
import com.monertia.app.data.undoStatementImport
import com.monertia.app.data.ImportPreviewRow
import com.monertia.app.data.ImportRecordView
import com.monertia.app.data.ImportRowAction
import com.monertia.app.data.ManageAccountType
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.applyStatementImport
import com.monertia.app.data.importRecords
import com.monertia.app.data.previewStatementImport
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5EmptyState
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5Input
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SwitchRow
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.importing.ParsedStatement
import com.monertia.core.importing.StatementChannel
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementParser
import com.monertia.core.importing.StatementRow
import com.monertia.core.model.AccountKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

private val importTitles = listOf("统一导入", "文件与账户", "核对导入余额", "逐行预览", "导入批次")

private fun fileNameOf(context: android.content.Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx) ?: ""
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "账单文件"
}

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

internal fun parseAnchorYuan(text: String): Long? {
    val t = text.trim()
    if (t.isEmpty() || t == "-" || t == "." || t == "-.") return null
    val neg = t.startsWith("-")
    val body = if (neg) t.substring(1) else t
    val v = M5Format.parseYuan(body) ?: return null
    return if (neg) -v else v
}

private fun isBankMethod(payMethod: String?): Boolean {
    val p = payMethod?.trim().orEmpty()
    if (p.isEmpty()) return false
    return listOf("储蓄卡", "银行卡", "借记卡", "银行", "信用卡").any { p.contains(it) }
}

private fun dirText(direction: StatementDirection): String = when (direction) {
    StatementDirection.EXPENSE -> "支出"
    StatementDirection.INCOME -> "收入"
    StatementDirection.REFUND -> "退款"
    StatementDirection.TRANSFER -> "转账/划转"
    StatementDirection.CREDIT -> "信用消费"
    StatementDirection.REPAYMENT -> "还款"
    StatementDirection.REPAYMENT_CREDIT -> "信用还款"
    StatementDirection.IGNORE -> "不记账"
}

private fun rowAmountText(row: StatementRow): String = when (row.direction) {
    StatementDirection.INCOME, StatementDirection.REFUND -> "+${M5Format.yuan(row.amountCents)}"
    else -> "−${M5Format.yuan(row.amountCents)}"
}

private fun rowTitleOf(row: StatementRow): String =
    row.counterparty?.takeIf { it.isNotBlank() } ?: row.merchant?.takeIf { it.isNotBlank() } ?: dirText(row.direction)

private fun fmtDayTime(at: Long): String {
    val t = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    return "%02d-%02d %02d:%02d".format(t.monthValue, t.dayOfMonth, t.hour, t.minute)
}

private fun fmtDateTime(at: Long): String {
    val t = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    return "%04d-%02d-%02d %02d:%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
}

private fun sourceSystemLabel(sourceSystem: String): String = when (sourceSystem) {
    "wechat" -> "微信"
    "alipay" -> "支付宝"
    "own" -> "本应用导出"
    else -> sourceSystem.ifBlank { "账单" }
}

/** 默认建议：银行名匹配或唯一银行卡；仅作建议，用户可在映射步骤改。 */
private fun guessBankAccount(payMethod: String, cashAccounts: List<AccountView>, bankAccounts: List<AccountView>): Long? {
    val bankName = payMethod.substringBefore("储蓄卡").substringBefore("银行卡").substringBefore("借记卡")
        .substringBefore("(").substringBefore("（").trim()
    if (bankName.isNotBlank()) {
        cashAccounts.firstOrNull { it.name.contains(bankName, ignoreCase = true) || bankName.contains(it.name, ignoreCase = true) }?.let { return it.id }
    }
    return if (bankAccounts.size == 1) bankAccounts.first().id else null
}

private fun skipReasonOf(r: ImportPreviewRow): String = when {
    r.action == ImportRowAction.SKIP -> r.reason.ifBlank { "按规则跳过" }
    r.action == ImportRowAction.NEED_ACCOUNT -> r.reason.ifBlank { "待选账户/待填余额，未导入" }
    else -> "本次未勾选"
}

private fun skipTagOf(r: ImportPreviewRow): String = when (r.action) {
    ImportRowAction.NEED_ACCOUNT -> "待选账户"
    ImportRowAction.SKIP -> "跳过"
    else -> "未勾选"
}

// Kept only while this route is on the back stack. Statement rows never enter the saved state bundle.
internal class ImportDraft {
    val step = mutableIntStateOf(0)
    val fileName = mutableStateOf("")
    val fileHash = mutableStateOf<String?>(null)
    val parsed = mutableStateOf<ParsedStatement?>(null)
    val fileError = mutableStateOf<String?>(null)
    val defaultCashId = mutableStateOf<Long?>(null)
    val unassigned = mutableStateOf<Set<String>>(emptySet())
    val bankMappings = mutableStateOf<Map<String, Long>>(emptyMap())
    val anchorTexts = mutableStateOf<Map<Long, String>>(emptyMap())
    val overrides = mutableStateOf<Map<Int, Long>>(emptyMap())
    val importCreditHistory = mutableStateOf(true)
    val preview = mutableStateOf<ImportPreview?>(null)
    val previewConfig = mutableStateOf<ImportConfig?>(null)
    val decisions = mutableStateOf<Map<Int, ImportResolution>>(emptyMap())
    val selected = mutableStateOf<Set<Int>>(emptySet())
    val rowFilter = mutableStateOf("all")
    val error = mutableStateOf<String?>(null)
    val result = mutableStateOf<ImportApplyResult?>(null)
    val lastPreview = mutableStateOf<ImportPreview?>(null)
    val appliedSelected = mutableStateOf<Set<Int>>(emptySet())
    val ignoredSkips = mutableStateOf<Set<Int>>(emptySet())
    val resultTab = mutableStateOf("skip")
}

@Composable
internal fun M5ImportScreen(
    session: ImportDraft,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val listState = rememberLazyListState()

    var step by session.step
    var fileName by session.fileName
    var fileHash by session.fileHash
    var parsed by session.parsed
    var fileError by session.fileError
    var reading by remember { mutableStateOf(false) }
    var defaultCashId by session.defaultCashId
    var bankMappings by session.bankMappings
    var unassigned by session.unassigned
    var anchorTexts by session.anchorTexts
    var overrides by session.overrides
    var importCreditHistory by session.importCreditHistory
    var preview by session.preview
    var previewConfig by session.previewConfig
    var decisions by session.decisions
    var selected by session.selected
    var rowFilter by session.rowFilter
    var error by session.error
    var busy by remember { mutableStateOf(false) }
    var result by session.result
    var lastPreview by session.lastPreview
    var appliedSelected by session.appliedSelected
    var ignoredSkips by session.ignoredSkips
    var resultTab by session.resultTab
    var records by remember { mutableStateOf<List<ImportRecordView>>(emptyList()) }
    var recordsError by remember { mutableStateOf<String?>(null) }
    var recordsLoaded by remember { mutableStateOf(false) }

    val cashAccounts = state.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
    val bankAccounts = cashAccounts.filter { it.type == ManageAccountType.BANK }
    val selectedDefault = cashAccounts.firstOrNull { it.id == defaultCashId }

    val bankGroups: List<Pair<String, Int>> = remember(parsed) {
        parsed?.rows
            ?.filter { row ->
                row.direction in setOf(StatementDirection.EXPENSE, StatementDirection.INCOME, StatementDirection.REFUND, StatementDirection.REPAYMENT_CREDIT) &&
                    isBankMethod(row.payMethod)
            }
            ?.groupBy { it.payMethod!!.trim() }
            ?.map { (k, v) -> k to v.size }
            ?.sortedBy { it.first }
            ?: emptyList()
    }

    val requiredAnchorIds: List<Long> = buildList {
        defaultCashId?.let { id -> if (cashAccounts.any { it.id == id }) add(id) }
        bankMappings.values.forEach { id ->
            if (cashAccounts.any { it.id == id } && id !in this) add(id)
        }
    }
    val otherAnchorAccounts = cashAccounts.filter { it.id !in requiredAnchorIds }

    // ---- session-only view of rows that were not imported (no import_skipped_rows / Schema v7) ----
    val skippedPreviewRows: List<ImportPreviewRow> = remember(lastPreview, appliedSelected) {
        val pv = lastPreview
        if (pv == null) emptyList()
        else pv.rows.filter { r ->
            r.action == ImportRowAction.SKIP || r.action == ImportRowAction.NEED_ACCOUNT ||
                ((r.action == ImportRowAction.IMPORT || r.action == ImportRowAction.CREDIT_HISTORY) && r.index !in appliedSelected)
        }
    }
    val skipGroups: List<Pair<String, List<ImportPreviewRow>>> = remember(skippedPreviewRows) {
        skippedPreviewRows.groupBy { skipReasonOf(it) }.toList()
    }
    val pendingSkipCount = skippedPreviewRows.count { it.index !in ignoredSkips }
    val appliedPreviewRows: List<ImportPreviewRow> = remember(lastPreview, appliedSelected) {
        lastPreview?.rows?.filter { it.index in appliedSelected } ?: emptyList()
    }
    val ruleSkippedCount = skippedPreviewRows.count { it.action == ImportRowAction.SKIP || it.action == ImportRowAction.NEED_ACCOUNT }
    val unselectedCount = skippedPreviewRows.count { it.action == ImportRowAction.IMPORT || it.action == ImportRowAction.CREDIT_HISTORY }

    fun loadRecords() {
        scope.launch {
            runCatching { repo.importRecords() }
                .onSuccess { records = it; recordsError = null; recordsLoaded = true }
                .onFailure { recordsError = it.message ?: "读取导入记录失败"; recordsLoaded = true }
        }
    }


    LaunchedEffect(step, resultTab) {
        if (step == 4) loadRecords()
    }
    LaunchedEffect(step, resultTab) {
        runCatching { listState.scrollToItem(0) }
    }

    fun resetForNewFile() {
        step = 0
        fileName = ""; fileHash = null; parsed = null
        preview = null; previewConfig = null; decisions = emptyMap(); selected = emptySet()
        result = null; lastPreview = null; appliedSelected = emptySet(); ignoredSkips = emptySet()
        error = null; fileError = null
        defaultCashId = null; bankMappings = emptyMap(); unassigned = emptySet(); anchorTexts = emptyMap(); overrides = emptyMap()
        rowFilter = "all"; resultTab = "skip"
    }

    fun confirmUndo(token: String) {
        if (busy) return
        ui.sheet.show("撤销最近一次导入？") { close ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("撤回此次新增流水、来源关联和对账余额，恢复待确认及修正前的金额和账户。账本或待确认已变化时会停止撤销。", color = c.sub)
                M5Button(text = "确认撤销", modifier = Modifier.fillMaxWidth(), onClick = {
                    close()
                    busy = true
                    scope.launch {
                        runCatching { repo.undoStatementImport(token) }
                            .onSuccess { resetForNewFile(); loadRecords(); ui.toast("已撤销本次导入") }
                            .onFailure { ui.toast(it.message ?: "撤销失败") }
                        busy = false
                    }
                })
                M5Link("取消", { close() }, icon = null)
            }
        }
    }

    var sourceHint by rememberSaveable { mutableStateOf<StatementChannel?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            reading = true
            error = null; fileError = null; result = null; lastPreview = null; appliedSelected = emptySet(); ignoredSkips = emptySet()
            preview = null; previewConfig = null; decisions = emptyMap(); selected = emptySet(); overrides = emptyMap()
            defaultCashId = null; bankMappings = emptyMap(); unassigned = emptySet(); anchorTexts = emptyMap(); rowFilter = "all"
            try {
                val name = withContext(Dispatchers.IO) { fileNameOf(context, uri) }
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("无法读取文件，请重新选择")
                }
                val p = withContext(Dispatchers.Default) { StatementParser.parse(bytes, name) }
                fileName = name
                fileHash = withContext(Dispatchers.Default) { sha256Hex(bytes) }
                parsed = p
                when {
                    p.error == null && p.channel != StatementChannel.UNKNOWN && sourceHint != null && p.channel != sourceHint -> {
                        parsed = null; fileHash = null
                        fileError="账单与所选来源不符，请核对文件或改选来源"
                        step=0
                    }
                    p.error != null -> {
                        // 诊断增强：读取字节数 + 解析器 warning，帮助区分“文件选错/读不完整/格式不支持”。
                        fileError = p.error + "（读取 ${bytes.size} 字节" + (p.warnings.firstOrNull()?.let { "；$it" } ?: "") + "）"
                        step = 0
                    }
                    p.rows.isEmpty() -> {
                        fileError = "没有识别到账单明细行；请确认文件是微信 XLSX 或支付宝 CSV 的官方导出账单。"
                        step = 0
                    }
                    else -> step = 1
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                parsed = null; fileHash = null; fileName = ""
                fileError = e.message ?: "读取文件失败，请重试"
                step = 0
            } finally {
                reading = false
            }
        }
    }

    LaunchedEffect(parsed, state.accountViews) {
        val p = parsed ?: return@LaunchedEffect
        val cash = state.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
        if (cash.isEmpty()) return@LaunchedEffect
        if (defaultCashId == null || cash.none { it.id == defaultCashId }) {
            val preferred = when (p.channel) {
                StatementChannel.WECHAT -> cash.firstOrNull { it.type == ManageAccountType.WECHAT }
                StatementChannel.ALIPAY -> cash.firstOrNull { it.type == ManageAccountType.ALIPAY }
                else -> null
            }
            defaultCashId = (preferred ?: cash.firstOrNull { it.id == state.defaultAccountId } ?: cash.first()).id
        }
        val bankLikeGroups = p.rows.filter {
            it.direction in setOf(StatementDirection.EXPENSE, StatementDirection.INCOME, StatementDirection.REFUND, StatementDirection.REPAYMENT_CREDIT) &&
                isBankMethod(it.payMethod)
        }.map { it.payMethod!!.trim() }.distinct()
        val bankList = cash.filter { it.type == ManageAccountType.BANK }
        val next = bankMappings.filterValues { id -> cash.any { it.id == id } }.toMutableMap()
        anchorTexts = anchorTexts.filterKeys { id -> cash.any { it.id == id } }
        overrides = overrides.filterValues { id -> cash.any { it.id == id } }
        for (g in bankLikeGroups) {
            val existing = next[g]
            if (g !in unassigned && (existing == null || cash.none { it.id == existing })) {
                guessBankAccount(g, cash, bankList)?.let { next[g] = it }
            }
        }
        if (next != bankMappings) bankMappings = next
    }

    fun buildConfig(): ImportConfig? {
        val p = parsed ?: return null
        val hash = fileHash ?: return null
        val defId = defaultCashId ?: run { error = "请选择默认现金账户"; return null }
        val defBalance = parseAnchorYuan(anchorTexts[defId].orEmpty())
        if (defBalance == null) {
            error = "请填写默认现金账户在导入时点的实际余额（不会自动用账面余额代替）"
            return null
        }
        val anchors = mutableMapOf<Long, Long>()
        anchors[defId] = defBalance
        for ((id, text) in anchorTexts) {
            if (id == defId || text.isBlank()) continue
            val v = parseAnchorYuan(text)
            if (v == null) {
                error = "「${cashAccounts.firstOrNull { it.id == id }?.name ?: "某账户"}」的余额格式不正确（最多两位小数）"
                return null
            }
            anchors[id] = v
        }
        val mapping = bankMappings.filter { (_, id) -> cashAccounts.any { it.id == id } }
        return ImportConfig(
            fileName = fileName,
            fileHash = hash,
            defaultCashAccountId = defId,
            payMethodAccountMap = mapping,
            anchorBalances = anchors,
            rowAccountOverrides = overrides.filter { (idx, id) -> idx in p.rows.indices && cashAccounts.any { it.id == id } },
            anchorAt = System.currentTimeMillis(),
            importCreditHistory = importCreditHistory
        )
    }

    /** Step-2 validation: default anchor + every mapped bank account must have a user-confirmed actual balance. */
    fun validateAnchors(): Boolean {
        val defId = defaultCashId ?: run { error = "请选择默认现金账户"; return false }
        val def = cashAccounts.firstOrNull { it.id == defId } ?: run { error = "默认现金账户不可用，请重新选择"; return false }
        if (parseAnchorYuan(anchorTexts[defId].orEmpty()) == null) {
            error = "请填写「${def.name}」在导入时点的实际余额（不会自动用账面余额代替）"
            return false
        }
        for (id in requiredAnchorIds) {
            if (id == defId) continue
            val acc = cashAccounts.firstOrNull { it.id == id } ?: continue
            val text = anchorTexts[id]
            if (text.isNullOrBlank()) {
                error = "请填写「${acc.name}」在导入时点的实际余额（本账单有该账户的银行卡/映射行）"
                return false
            }
            if (parseAnchorYuan(text) == null) {
                error = "「${acc.name}」的余额格式不正确（最多两位小数）"
                return false
            }
        }
        for ((id, text) in anchorTexts) {
            if (text.isBlank()) continue
            if (parseAnchorYuan(text) == null) {
                error = "「${cashAccounts.firstOrNull { it.id == id }?.name ?: "某账户"}」的余额格式不正确（最多两位小数）"
                return false
            }
        }
        return true
    }

    /** Step 2 → 3: validate anchors, generate preview, and advance only when preview has no fatal error. */
    fun buildPreviewAndAdvance() {
        if (busy || reading) return
        error = null
        if (!validateAnchors()) return
        val config = buildConfig() ?: return
        val p = parsed ?: return
        busy = true
        scope.launch {
            runCatching { repo.previewStatementImport(p, config) }
                .onSuccess { pv ->
                    preview = pv
                    previewConfig = config
                    decisions = emptyMap()
                    if (pv.error != null) {
                        error = pv.error
                    } else {
                        selected = pv.rows.filter { it.preselected }.map { it.index }.toSet()
                        rowFilter = "all"
                        error = null
                        step = 3
                    }
                }
                .onFailure { error = it.message ?: "生成预览失败，请重试" }
            busy = false
        }
    }

    fun rebuildAfterOverride(rowIndex: Int, accountId: Long?) {
        if (busy) return
        val p = parsed ?: return
        val previous = preview ?: return
        val before = selected
        val review = decisions
        previewConfig = null
        overrides = if (accountId == null) overrides - rowIndex else overrides + (rowIndex to accountId)
        error = null
        val config = buildConfig() ?: return
        busy = true
        scope.launch {
            runCatching { repo.previewStatementImport(p, config) }
                .onSuccess { pv ->
                    val (kept, reviewed) = retainedImportSelection(previous.rows, pv.rows, before, review)
                    selected = kept
                    decisions = reviewed
                    preview = pv
                    previewConfig = config
                    error = pv.error
                    if (pv.error == null && kept.size < before.size) {
                        ui.toast("已取消选择 ${before.size - kept.size} 行，请重新核对")
                    }
                    val updated = pv.rows.getOrNull(rowIndex)
                    if (updated != null && !updated.matchesFilter(rowFilter)) rowFilter = "all"
                }
                .onFailure { error = it.message ?: "生成预览失败，请重试" }
            busy = false
        }
    }

    fun applyImport() {
        if (busy) return
        val p = parsed ?: return
        val pv = preview ?: return
        val cfg = previewConfig ?: return
        if (busy || pv.error != null || selected.isEmpty()) return
        val chosen = selected
        val review = decisions
        error = null
        busy = true
        scope.launch {
            runCatching { repo.applyStatementImport(p, cfg, chosen, preview = pv, resolutions = review) }
                .onSuccess { r ->
                    result = r
                    lastPreview = pv.copy(rows = pv.rows.map { row ->
                        val decision = review[row.index] ?: return@map row
                        val action = when {
                            decision.correct -> "已修正流水 #${decision.transactionId}"
                            decision.transactionId != null -> "关联已有流水"
                            else -> "新增流水"
                        }
                        row.copy(label = "$action · ${row.accountName} · 处理待确认 ${decision.pendingIds.size} 条")
                    })
                    decisions = emptyMap()
                    appliedSelected = chosen
                    ignoredSkips = emptySet()
                    preview = null
                    previewConfig = null
                    selected = emptySet()
                    resultTab = "history"
                    error = null
                    step = 4
                    ui.toast("新增 ${r.imported} 笔，关联 ${r.linked} 笔，修正 ${r.corrected} 笔")
                }
                .onFailure { error = it.message ?: "导入失败，本次没有写入任何数据" }
            busy = false
        }
    }

    fun pickDefaultAccount() {
        ui.sheet.show("默认现金账户") { close ->
            Column(Modifier.fillMaxWidth()) {
                Text(
                    "用于零钱、余额等收支。银行卡扣款可单独指定账户。",
                    color = c.muted, fontSize = 12.sp, lineHeight = 18.sp
                )
                Spacer(Modifier.height(8.dp))
                cashAccounts.forEach { acc ->
                    AccountOptionRow(
                        acc = acc,
                        selected = acc.id == defaultCashId,
                        subtitle = "${acc.type.label} · 账面 ${M5Format.yuan(acc.balanceCents)}" + if (acc.isDefault) " · 默认" else "",
                        onClick = { defaultCashId = acc.id; error = null; close() }
                    )
                }
                Spacer(Modifier.height(8.dp))
                M5Button(text = "取消", kind = M5ButtonKind.SECONDARY, onClick = { close() }, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    fun pickBankAccount(group: String) {
        val count = bankGroups.firstOrNull { it.first == group }?.second ?: 0
        ui.sheet.show("选择扣款账户") { close ->
            Column(Modifier.fillMaxWidth()) {
                Text("「$group」共 $count 笔", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "请选择实际扣款账户。暂不映射的行可在预览中逐笔选择。",
                    color = c.muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp)
                )
                Spacer(Modifier.height(8.dp))
                cashAccounts.forEach { acc ->
                    AccountOptionRow(
                        acc = acc,
                        selected = bankMappings[group] == acc.id,
                        subtitle = "${acc.type.label} · 账面 ${M5Format.yuan(acc.balanceCents)}" + if (acc.isDefault) " · 默认" else "",
                        onClick = { unassigned = unassigned - group; bankMappings = bankMappings + (group to acc.id); error = null; close() }
                    )
                }
                val noneSelected = bankMappings[group] == null
                val noneShape = RoundedCornerShape(13.dp)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(noneShape)
                        .then(if (noneSelected) Modifier.background(c.softSurface) else Modifier)
                        .m5Pressable(shape = noneShape) { unassigned = unassigned + group; bankMappings = bankMappings - group; error = null; close() }
                        .padding(horizontal = 10.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("暂不映射", color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                        Text("这些行在预览里标记为待选账户，不会导入", color = c.warning, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(top = 2.dp))
                    }
                    if (noneSelected) M5Icon("check", tint = c.accent, size = 18.dp)
                }
                Spacer(Modifier.height(8.dp))
                M5Button(text = "取消", kind = M5ButtonKind.SECONDARY, onClick = { close() }, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    fun openOverrideSheet(r: ImportPreviewRow) {
        ui.sheet.show("更改这一行账户") { close ->
            Column(Modifier.fillMaxWidth()) {
                Text("第 ${r.index + 1} 行 · ${rowTitleOf(r.row)}", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "${rowAmountText(r.row)} · 选择实际收付账户后重新核对。请先在上一步填写该账户余额。",
                    color = c.muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp)
                )
                Spacer(Modifier.height(8.dp))
                cashAccounts.forEach { acc ->
                    val anchored = anchorTexts[acc.id]?.takeIf { it.isNotBlank() }?.let { parseAnchorYuan(it) }
                    AccountOptionRow(
                        acc = acc,
                        selected = overrides[r.index] == acc.id,
                        subtitle = "${acc.type.label} · 账面 ${M5Format.yuan(acc.balanceCents)}" + if (anchored == null) " · 未填导入余额" else " · 导入余额 ${M5Format.yuan(anchored)}",
                        warn = anchored == null,
                        onClick = { close(); rebuildAfterOverride(r.index, acc.id) }
                    )
                }
                Spacer(Modifier.height(4.dp))
                M5Link(
                    text = "恢复按支付方式默认映射",
                    onClick = { close(); rebuildAfterOverride(r.index, null) },
                    icon = "refresh"
                )
                Spacer(Modifier.height(8.dp))
                M5Button(text = "取消", kind = M5ButtonKind.SECONDARY, onClick = { close() }, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    fun openHistory() {
        if (busy) return
        result = null
        lastPreview = null
        appliedSelected = emptySet()
        ignoredSkips = emptySet()
        error = null
        resultTab = "history"
        step = 4
    }

    fun handleBack() {
        if (busy || reading) return
        error = null
        when (step) {
            0 -> ui.back()
            1 -> resetForNewFile()
            4 -> if (resultTab != "history") resultTab = "history" else resetForNewFile()
            3 -> {
                preview = null; previewConfig = null; decisions = emptyMap(); selected = emptySet(); rowFilter = "all"; step = 2
            }
            else -> step -= 1
        }
    }

    fun pickFile(channel: StatementChannel?) {
        if (reading || busy) return
        sourceHint = channel
        error = null
        fileError = null
        runCatching { launcher.launch(arrayOf("*/*")) }.onFailure {
            fileError = "请先安装文件选择器"
        }
    }

    fun reviewSelection() {
        val pv = preview ?: return
        if (busy || reading || selected.isEmpty() || pv.error != null) return
        val chosen = selected
        val review = decisions
        val visible = pv.rows.filter { it.matchesFilter(rowFilter) }.map { it.index }.toHashSet()
        val hidden = chosen.count { it !in visible }
        val updates = review.filterValues { it.correct }
        val touched = pv.accountsToReconcile(chosen, review)
        ui.sheet.show("确认导入") { close ->
            M13Group {
                M13Fact(pv.channelLabel, "已选 ${chosen.size} 行", first = true)
                M13Fact("新增流水", "${chosen.size - review.values.count { it.transactionId != null }} 笔")
                M13Fact("关联已有", "${review.values.count { it.transactionId != null && !it.correct }} 笔")
                M13Fact("修正原流水", "${updates.size} 笔")
                M13Fact("处理待确认", "${review.values.sumOf { it.pendingIds.size }} 条")
                if (hidden > 0) M13FormError("其中 $hidden 行在当前筛选之外")
                updates.forEach { (index, choice) ->
                    val r = pv.rows.first { it.index == index }
                    val diff = r.differences.first { it.id == choice.transactionId && it.correction != null }
                    val option = requireNotNull(diff.correction)
                    M13ChangeRow("#${diff.id}", "${option.oldAccount} ${M5Format.yuan(requireNotNull(diff.cents))}",
                        "${option.newAccount} ${M5Format.yuan(r.row.amountCents)}")
                }
                if (pv.alreadyAnchored) M13Hint("本批次已有对账余额，本次沿用。")
                if (touched.isNotEmpty()) {
                    M13Hint("本次按以下实际余额对账", Modifier.padding(top = 8.dp))
                    touched.forEach { id ->
                        val account = cashAccounts.firstOrNull { it.id == id }
                        M13Fact(account?.name ?: "账户不可用", pv.anchorBalances[id]?.let(M5Format::signedMoney) ?: "待填")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            M5Button("确认导入 ${chosen.size} 行", {
                if (!busy && preview === pv && chosen == selected && review == decisions) {
                    close()
                    applyImport()
                } else {
                    close()
                    error = "选择已变化，请重新核对"
                }
            }, enabled = !busy)
            M5Button("返回核对", close, kind = M5ButtonKind.SECONDARY)
        }
    }

    val fileTitle = when (parsed?.channel) {
        StatementChannel.WECHAT -> "微信 XLSX"
        StatementChannel.ALIPAY -> "支付宝 CSV"
        else -> "兼容账单"
    }
    val title = when {
        step == 4 && resultTab == "skip" -> "跳过与差异"
        step == 4 && resultTab == "done" -> "已处理记录"
        else -> importTitles[step]
    }
    M13TaskFrame(title, ui, ::handleBack, sheet = step == 3, busy = busy || reading) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 18.dp)
        ) {
            if (step in 1..3) item(key = "steps") { ImportSteps(step) }
            when (step) {
                0 -> item(key = "pick-file") {
                    ImportSources(ui, !reading && !busy, ::pickFile, ::openHistory)
                    if (reading) M13Hint("正在读取账单…", Modifier.padding(top = 10.dp))
                    M13FormError(fileError)
                }
                1 -> {
                    item(key = "mapping") {
                        M13Fields {
                            ImportTitle(fileTitle, fileName, parsed)
                            if (cashAccounts.isEmpty()) M13FormError("请先添加现金账户")
                            else {
                                ImportAccount("默认现金账户", selectedDefault, ::pickDefaultAccount)
                                if (bankGroups.isNotEmpty()) {
                                    M13Hint(if (bankAccounts.isEmpty()) "暂无银行卡账户，未选账户的行将跳过。"
                                        else "未选扣款账户的银行卡流水将跳过。")
                                    bankGroups.forEach { (group, count) ->
                                        M5Divider()
                                        ImportAccount("$group · $count 笔", cashAccounts.firstOrNull { it.id == bankMappings[group] }) {
                                            pickBankAccount(group)
                                        }
                                    }
                                } else M13Hint("没有银行卡扣款行，零钱和余额收支计入默认账户。")
                                M5Divider()
                                M5SwitchRow("信用消费与还款仅补历史", "不改变信用待还和预算", importCreditHistory,
                                    onChange = { importCreditHistory = it })
                            }
                            Column {
                                M13TaskRow("账户与对账", first = true, enabled = !busy && !reading) { ui.go(M5Route.Accounts) }
                                M13TaskRow("重新选择文件", enabled = !busy && !reading) { pickFile(sourceHint) }
                            }
                        }
                        if (reading) M13Hint("正在读取账单…")
                        M13FormError(fileError)
                    }
                }
                2 -> {
                    item(key = "balances") {
                        Column(Modifier.fillMaxWidth().m13Ticket(false).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(fileTitle, color = c.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            M13Hint("填写现在的实际余额，历史金额不重复扣减。")
                        }
                        Spacer(Modifier.height(12.dp))
                        M13Fields {
                            val accounts = requiredAnchorIds.mapNotNull { id -> cashAccounts.firstOrNull { it.id == id } } + otherAnchorAccounts
                            accounts.forEachIndexed { i, acc ->
                                val required = acc.id in requiredAnchorIds
                                val text = anchorTexts[acc.id].orEmpty()
                                if (i > 0) M5Divider()
                                M5Input(text, { v ->
                                    if (v.length <= 32) anchorTexts = anchorTexts + (acc.id to v)
                                    error = null
                                }, "${acc.name} · 账面 ${M5Format.signedMoney(acc.balanceCents)}" +
                                    (if (required) "（必填）" else "（选填）"),
                                    keyboardType = KeyboardType.Decimal, enabled = !busy,
                                    error = if (text.isNotBlank() && parseAnchorYuan(text) == null) "请输入有效金额，最多两位小数" else null)
                            }
                            M13TaskRow("修改账户映射", first = true, enabled = !busy) { handleBack() }
                        }
                    }
                }

                // ============================================================ 3 核对预览
                3 -> {
                    val pv = preview
                    val cfg = previewConfig
                    if (busy && cfg == null && pv == null) {
                        item { M13Hint("正在核对账户…") }
                    } else if (pv == null || (cfg == null && !busy)) {
                        item(key = "preview-missing") {
                            M5Banner("预览数据已失效，请返回上一步重新生成预览。", kind = M5BannerKind.WARN)
                            Spacer(Modifier.height(8.dp))
                            M5Button(text = "返回余额确认", kind = M5ButtonKind.SECONDARY, onClick = { if (!busy) { error = null; step = 2 } }, modifier = Modifier.fillMaxWidth())
                        }
                    } else {
                        val missing = pv.rows.filter { it.check == StatementCheck.MISSING }
                        val differences = pv.rows.count { it.check == StatementCheck.DIFFERENCE }
                        val recorded = pv.rows.count { it.check == StatementCheck.RECORDED }
                        val same = pv.rows.count { it.check == StatementCheck.REVIEW }
                        val importCount = pv.rows.count { it.action == ImportRowAction.IMPORT }
                        val importableTotal = importCount + pv.historicalCount
                        item(key = "preview-head") {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    M13Hint(fileTitle)
                                    Text("已选 ${selected.size} / ${pv.rows.size} 行", color = c.ink,
                                        fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                                }
                                M13TitleAction("more", "导入核对说明与操作") {
                                    ui.sheet.show("导入核对") { close ->
                                        M13Group {
                                            M13Fact(pv.fileName, "${pv.rows.size} 行", first = true)
                                            M13Fact("可新增", "$importCount 笔", "另有 ${pv.historicalCount} 笔仅补历史")
                                            M13Fact("对账时点", fmtDateTime(pv.anchorAt))
                                            pv.usedCashAccountIds.forEach { id ->
                                                val acc = cashAccounts.firstOrNull { it.id == id }
                                                val bal = pv.anchorBalances[id]
                                                M13Fact(acc?.name ?: "账户不可用", bal?.let(M5Format::signedMoney) ?: "待填")
                                            }
                                            M13Fact("重复 / 待选账户", "${pv.duplicateCount} / ${pv.needAccountCount}")
                                            if (missing.isNotEmpty()) {
                                                val expense = missing.filter { it.row.direction == StatementDirection.EXPENSE }.sumExactOf { it.row.amountCents }
                                                val income = missing.filter { it.row.direction == StatementDirection.INCOME }.sumExactOf { it.row.amountCents }
                                                M13TaskRow("只勾选疑似漏记", "支出 ${M5Format.yuan(expense)} · 收入 ${M5Format.yuan(income)}\n清除其他选择") {
                                                    if (!busy) {
                                                        decisions = emptyMap()
                                                        selected = missing.map { it.index }.toSet()
                                                        rowFilter = "missing"
                                                        close()
                                                    }
                                                }
                                            }
                                            M13TaskRow("返回修改账户或余额", enabled = !busy) { close(); handleBack() }
                                        }
                                        M13Hint("同订单核对已入账记录，普通收支匹配前后 2 分钟，待确认匹配前后 3 分钟。修改账户后，匹配结果有变化的行需重新核对。",
                                            Modifier.padding(top = 12.dp))
                                        M13Hint("历史行不重复扣款，未匹配退款不计收入。今日现金 ${pv.todayCashCount} 笔。")
                                        if (pv.rows.any { r -> r.differences.any { it.correction != null } }) {
                                            M13Hint("按账单修正会沿用原交易时间，撤销时同时撤回该批其他操作。")
                                        }
                                    }
                                }
                            }
                            if (pv.alreadyImported) M13Hint(pv.existingBatchMessage)
                            if (busy && cfg == null) M13Hint("正在更新账户匹配…")
                            if (pv.needAccountCount > 0) M13FormError("${pv.needAccountCount} 行待选账户或填写余额")
                            if (pv.hasCreditRowsWithoutProduct) M13FormError("已跳过未匹配产品的信用行，可在信用管理补充产品。")
                            M13FormError(pv.error)
                            ImportFilters(listOf(
                                "all" to "全部 ${pv.rows.size}",
                                "difference" to "有差异 $differences",
                                "missing" to "疑似漏记 ${missing.size}",
                                "review" to "同额待核对 $same",
                                "recorded" to "已入账 $recorded",
                                "import" to "可导入 $importableTotal",
                                "skip" to "跳过 ${pv.skipCount}",
                                "issue" to "重复或待选 ${pv.duplicateCount + pv.needAccountCount}"
                            ), rowFilter) { rowFilter = it }
                        }
                        val visibleRows = if (rowFilter == "all") pv.rows else pv.rows.filter { it.matchesFilter(rowFilter) }
                        if (rowFilter == "skip" && visibleRows.isNotEmpty()) {
                            // "跳过" view: grouped by the real reason text from ImportPreview.rows.
                            val grouped = visibleRows.groupBy { it.reason.ifBlank { "未写明的跳过原因" } }
                            grouped.entries.forEachIndexed { gIdx, entry ->
                                val reason = entry.key
                                val list = entry.value
                                item(key = "skip-group-$gIdx") {
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Box(Modifier.padding(top = 5.dp).size(6.dp).clip(RoundedCornerShape(50)).background(c.warning))
                                        Column(Modifier.weight(1f)) {
                                            Text(reason, color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 17.sp)
                                            Text("${list.size} 笔 · 不会导入", color = c.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 1.dp))
                                        }
                                    }
                                }
                                items(list, key = { "skip-row-${it.index}" }) { r ->
                                    PreviewRowItem(r, false, false)
                                }
                            }
                        } else if (visibleRows.isEmpty()) {
                            item(key = "preview-empty") {
                                M5EmptyState(
                                    icon = if (rowFilter == "skip") "check" else "search",
                                    title = if (rowFilter == "skip") "没有按规则跳过的行" else "没有匹配的行",
                                    sub = if (rowFilter == "skip") "未匹配退款、转账/还款等会自动跳过；可在其他筛选里查看。" else "换一个筛选看看。"
                                )
                            }
                        } else {
                            items(visibleRows, key = { "preview-row-${it.index}" }) { r ->
                                val repayment = r.row.direction == StatementDirection.REPAYMENT_CREDIT
                                val canChange = r.action == ImportRowAction.IMPORT ||
                                    r.action == ImportRowAction.NEED_ACCOUNT || r.needsReview ||
                                    (repayment && r.action == ImportRowAction.CREDIT_HISTORY)
                                PreviewRowItem(r, r.index in selected, !busy,
                                    account = if (repayment) cashAccounts.firstOrNull { it.id == r.cashAccountId }?.name.orEmpty() else r.accountName,
                                    change = if (canChange) ({ openOverrideSheet(r) }) else null,
                                    reset = if (r.index in overrides) ({ rebuildAfterOverride(r.index, null) }) else null,
                                    onToggle = if (r.preselected) ({ on ->
                                        selected = if (on) selected + r.index else selected - r.index
                                    }) else null,
                                    decision = decisions[r.index],
                                    choose = { choice ->
                                        if (!busy) {
                                            decisions = if (choice == null) decisions - r.index else decisions + (r.index to choice)
                                            selected = if (choice == null) selected - r.index else selected + r.index
                                        }
                                    })
                            }
                        }
                    }
                }

                // ============================================================ 4 导入结果
                4 -> {
                    val r = result
                    if (r != null && resultTab == "history") {
                        item(key = "result-summary") {
                            Column(Modifier.fillMaxWidth().padding(top = 10.dp).m13Ticket().padding(17.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                M13Hint(fileName)
                                Text("已处理 ${r.imported + r.linked + r.corrected} 行", color = c.ink,
                                    fontSize = 25.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                                M13Hint("新增 ${r.imported} 笔 · 关联 ${r.linked} 笔 · 修正 ${r.corrected} 笔")
                                M13Hint("历史 ${r.historical} 笔 · 今日现金 ${r.todayCash} 笔 · 处理待确认 ${r.resolved} 条")
                                M13Hint("重复 ${r.duplicates} 行 · 跳过或待选 $ruleSkippedCount 行 · 未勾选 $unselectedCount 行")
                                if (r.anchorAt != null) M13Hint("已按 ${fmtDateTime(r.anchorAt)} 确认的实际余额对账")
                                else M13Hint("本次未调整对账余额")
                            }
                        }
                    }
                    item(key = "manage-batch") {
                        M13Group(Modifier.padding(vertical = 10.dp)) {
                            if (resultTab == "history") {
                                M13TaskRow("再导入一份", first = true, enabled = !busy) { resetForNewFile() }
                                M13TaskRow("刷新批次", enabled = !busy) { loadRecords() }
                                if (r != null) {
                                    M13TaskRow("跳过与差异", "待查看 $pendingSkipCount 行") { resultTab = "skip" }
                                    M13TaskRow("已处理记录", "${appliedPreviewRows.size} 行") { resultTab = "done" }
                                    r.undoToken?.let { token ->
                                        M13TaskRow("撤销本次导入", danger = true, enabled = !busy) { confirmUndo(token) }
                                    }
                                }
                                if (recordsLoaded && records.none { it.undoToken != null } && r?.undoToken == null) {
                                    M13Hint("没有可撤销的导入", Modifier.padding(vertical = 10.dp))
                                }
                            } else if (resultTab == "skip") {
                                M13TaskRow("恢复本次已忽略项", first = true, enabled = ignoredSkips.isNotEmpty()) {
                                    ignoredSkips = emptySet()
                                }
                            } else M13Hint("仅显示本次已处理的记录", Modifier.padding(vertical = 12.dp))
                        }
                    }
                    when (resultTab) {
                        "skip" -> {
                            if (lastPreview == null) {
                                item(key = "skip-none-session") {
                                    M5EmptyState(icon = "inbox", title = "本次会话没有跳过记录", sub = "跳过/待选/未勾选的行会显示在这里；历史导入批次可在「导入记录」查看。")
                                }
                            } else if (skippedPreviewRows.isEmpty()) {
                                item(key = "skip-none") {
                                    M5EmptyState(icon = "check", title = "没有跳过的行", sub = "本次账单中的所有行都已导入或被判为重复；没有需要留意的跳过记录。")
                                }
                            } else {
                                item(key = "skip-session-note") {
                                    M13Hint("清单仅在本次导入中保留。忽略只隐藏该行，可重新导入未处理的记录。")
                                }
                                skipGroups.forEachIndexed { gIdx, (reason, list) ->
                                    val visible = list.filter { it.index !in ignoredSkips }
                                    item(key = "result-skip-head-$gIdx") {
                                        Row(
                                            Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp),
                                            verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(Modifier.padding(top = 5.dp).size(6.dp).clip(RoundedCornerShape(50)).background(c.warning))
                                            Column(Modifier.weight(1f)) {
                                                Text(reason, color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 17.sp)
                                                Text("${list.size} 笔" + if (list.size != visible.size) " · 已忽略 ${list.size - visible.size} 笔" else "", color = c.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 1.dp))
                                            }
                                        }
                                    }
                                    items(visible, key = { "result-skip-${it.index}" }) { row ->
                                        SkipResultRow(
                                            r = row,
                                            reason = skipReasonOf(row),
                                            onIgnore = { ignoredSkips = ignoredSkips + row.index }
                                        )
                                    }
                                }
                                item(key = "result-skip-footer") {
                                    Spacer(Modifier.height(8.dp))
                                    if (skippedPreviewRows.any { it.row.direction == StatementDirection.REFUND }) {
                                        M13Hint("未匹配的退款可在原消费下补记，也可连同原消费重新导入。")
                                    }
                                }
                            }
                        }
                        "done" -> {
                            if (result == null) {
                                item(key = "done-none") {
                                    M5EmptyState(icon = "inbox", title = "本次会话尚未执行导入", sub = "本次导入已入账的行会显示在这里；历史批次可在「导入记录」查看。")
                                }
                            } else if (appliedPreviewRows.isEmpty()) {
                                item(key = "done-empty") {
                                    M5EmptyState(icon = "inbox", title = "本次没有已导入的行", sub = "请查看「跳过」或「导入记录」。")
                                }
                            } else {
                                item(key = "done-note") {
                                    M5Banner(
                                        result!!.message,
                                        kind = M5BannerKind.INFO
                                    )
                                    Spacer(Modifier.height(4.dp))
                                }
                                items(appliedPreviewRows, key = { "done-${it.index}" }) { row ->
                                    AppliedRowItem(row)
                                }
                            }
                        }
                        else -> {
                            if (recordsError != null) {
                                item(key = "records-error-4") { M5Banner(recordsError!!, kind = M5BannerKind.ERROR) }
                            }
                            if (records.isEmpty()) {
                                item(key = "records-empty-4") {
                                    Text(if (!recordsLoaded) "正在读取导入记录…" else "暂无导入记录。", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 10.dp))
                                }
                            } else {
                                items(records, key = { "result-record-${it.id}" }) { rec ->
                                    ImportRecordCard(rec, showUndo = r?.undoToken != rec.undoToken, undo = ::confirmUndo)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (step == 0) Spacer(Modifier.navigationBarsPadding())
        else M13Footer {
            val incomplete = step == 2 && (selectedDefault == null ||
                requiredAnchorIds.any { parseAnchorYuan(anchorTexts[it].orEmpty()) == null } ||
                anchorTexts.values.any { it.isNotBlank() && parseAnchorYuan(it) == null })
            M13FormError(error ?: if (incomplete) "请填写所涉账户当前的实际余额" else null)
            val enabled = !busy && !reading
            when (step) {
                1 -> M13FooterAction("核对余额", enabled = enabled && selectedDefault != null) {
                    error = null
                    step = 2
                }
                2 -> M13FooterAction("预览流水", enabled = enabled && !incomplete, loading = busy,
                    onClick = ::buildPreviewAndAdvance)
                3 -> {
                    val count = selected.size
                    val hidden = preview?.rows.orEmpty().count { it.index in selected && !it.matchesFilter(rowFilter) }
                    M13Hint("已选 $count 行" + (if (hidden > 0) " · 含筛选外 $hidden 行" else ""),
                        Modifier.align(Alignment.CenterHorizontally))
                    M13FooterAction("导入所选记录", enabled = enabled && count > 0 && previewConfig != null &&
                        preview != null && preview?.error == null, loading = busy, onClick = ::reviewSelection)
                }
                4 -> M13FooterAction(if (resultTab == "history") "完成" else "返回批次", enabled = enabled) {
                    if (resultTab == "history") ui.back() else resultTab = "history"
                }
            }
        }
    }
}

// ------------------------------------------------------------------ small composables

@Composable
private fun AccountOptionRow(
    acc: AccountView,
    selected: Boolean,
    subtitle: String,
    warn: Boolean = false,
    onClick: () -> Unit
) {
    val c = LocalM5Colors.current
    val itemShape = RoundedCornerShape(13.dp)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(itemShape)
            .then(if (selected) Modifier.background(c.softSurface) else Modifier)
            .m5Pressable(shape = itemShape, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(acc.name, color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = if (warn) c.warning else c.muted, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(top = 2.dp))
        }
        if (selected) M5Icon("check", tint = c.accent, size = 18.dp)
    }
}

@Composable
private fun DifferenceDetails(
    row: ImportPreviewRow, decision: ImportResolution? = null, choose: ((ImportResolution?) -> Unit)? = null
) {
    if (row.differences.isEmpty()) return
    val c = LocalM5Colors.current
    for (item in row.differences) {
        val source = if (item.pending) "待确认" else "流水"
        val amount = item.cents?.let { cents ->
            val diff = row.row.amountCents - cents
            val comparison = when {
                diff > 0 -> "，账单多 ${M5Format.yuan(diff)}"
                diff < 0 -> "，账单少 ${M5Format.yuan(-diff)}"
                else -> ""
            }
            " · ${M5Format.yuan(cents)}$comparison"
        }.orEmpty()
        Text("${item.reason} · $source #${item.id}$amount", color = c.warning, fontSize = 13.sp, lineHeight = 18.sp)
        if (item.at > 0) Text("${fmtDateTime(item.at)} · ${item.description}", color = c.sub, fontSize = 12.sp)
        val option = item.correction
        if (option != null && choose != null) {
            val active = decision?.correct == true && decision.transactionId == item.id
            val from = M5Format.yuan(requireNotNull(item.cents))
            val to = M5Format.yuan(row.row.amountCents)
            Text("${option.oldAccount} $from → ${option.newAccount} $to", color = c.ink, fontSize = 13.sp)
            if (option.oldCovered || option.newCovered) {
                val covered = when {
                    option.oldCovered && option.newCovered -> "当前余额不变"
                    option.oldCovered -> "原账户当前余额不变，目标账户按新金额重算"
                    else -> "原账户撤回旧金额，目标账户当前余额不变"
                }
                Text("余额快照覆盖了交易时间。$covered。", color = c.sub, fontSize = 12.sp)
            }
            ImportChoice(if (active) "已选修正 #${item.id}" else "按账单修正 #${item.id}", active, Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                choose(if (active) null else ImportResolution(transactionId = item.id, correct = true))
            }
        }
    }
    val hint = when {
        row.differences.any { it.correction != null } -> "确认是同一笔后再修正。提交会更新原流水并关联订单，不新增流水。"
        row.recordedId != null -> "已有订单，此项不能直接修正。请在账本核对原流水。"
        else -> "此差异不能直接修正。请先核对账户或处理收件箱中的待确认。"
    }
    Text(hint, color = c.sub, fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
private fun PreviewRowItem(
    r: ImportPreviewRow, checked: Boolean, enabled: Boolean, change: (() -> Unit)? = null,
    reset: (() -> Unit)? = null, onToggle: ((Boolean) -> Unit)? = null,
    decision: ImportResolution? = null, account: String = r.accountName, choose: (ImportResolution?) -> Unit = {}
) {
    val note = listOfNotNull(
        r.row.occurredAt.takeIf { it > 0 }?.let(::fmtDayTime), dirText(r.row.direction),
        r.row.payMethod?.takeIf { it.isNotBlank() && it != "/" },
        r.accountName.takeIf { (change == null || r.row.direction == StatementDirection.REPAYMENT_CREDIT) && it.isNotBlank() },
        r.recordedId?.let { "流水 #$it" }
    ).joinToString(" · ")
    ImportLine(r, rowTitleOf(r.row), rowAmountText(r.row), note, checked, enabled, onToggle, change, reset, account) {
        if (r.needsReview) ImportReview(r, decision, enabled, choose)
        else {
            DifferenceDetails(r)
            if (!r.preselected && r.reason.isNotBlank()) {
                if (r.action == ImportRowAction.NEED_ACCOUNT) M13FormError(r.reason)
                else M13Hint(r.reason)
            }
        }
    }
}

@Composable
private fun ImportReview(
    row: ImportPreviewRow, decision: ImportResolution?, enabled: Boolean, choose: (ImportResolution?) -> Unit
) {
    val c = LocalM5Colors.current
    val current = decision?.takeUnless { it.correct } ?: ImportResolution()
    DifferenceDetails(row, decision, choose)
    val single = row.candidates.singleOrNull()?.takeUnless { it.pending }
    if (single != null) {
        M13Hint("同额 · ${single.description} #${single.id} · ${fmtDayTime(single.at)}")
    } else if (row.candidates.isNotEmpty()) {
        M13Hint("同额同向，时间接近。可关联一笔已有流水，并选择一并处理的待确认。")
        for (item in row.candidates) {
            val active = if (item.pending) item.id in current.pendingIds else current.transactionId == item.id
            val candidateShape = RoundedCornerShape(10.dp)
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(candidateShape).m5Toggleable(active, enabled = enabled, role = Role.Checkbox, shape = candidateShape) {
                val next = if (item.pending) current.copy(pendingIds =
                    if (active) current.pendingIds - item.id else current.pendingIds + item.id)
                else current.copy(transactionId = if (active) null else item.id)
                choose(next.takeUnless { it == ImportResolution() })
            }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(active, null, enabled = enabled, colors = CheckboxDefaults.colors(checkedColor = c.brand))
                Text("${if (item.pending) "一并确认" else "关联已有"} · ${item.description} #${item.id}\n${fmtDateTime(item.at)} · ${rowAmountText(row.row)}",
                    color = c.ink, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
        val stacked = maxWidth.value / LocalDensity.current.fontScale < if (single == null) 180 else 266
        val options: @Composable (Modifier, Modifier) -> Unit = { normal, link ->
            ImportChoice("暂不处理", decision == null, normal, enabled) { choose(null) }
            if (single != null) {
                ImportChoice("关联已有 #${single.id}", current.transactionId == single.id, link, enabled) {
                    choose(ImportResolution(transactionId = single.id))
                }
            }
            if (row.recordedId == null) {
                ImportChoice("保留两笔", decision == ImportResolution(), normal, enabled) { choose(ImportResolution()) }
            }
        }
        if (stacked) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            options(Modifier.fillMaxWidth(), Modifier.fillMaxWidth())
        } else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options(Modifier.weight(1f), Modifier.weight(1.42f))
        }
    }
    val summary = when {
        decision == null -> null
        decision.correct -> "修正 #${decision.transactionId}" + if (row.recordedId == null) " 并关联此订单" else "，沿用原订单"
        decision == ImportResolution() -> "单独新增一笔，已有记录不变"
        else -> (if (current.transactionId == null) "新增一笔" else "关联 #${current.transactionId}，不新增流水") +
            if (current.pendingIds.isEmpty()) "" else " · 一并处理 ${current.pendingIds.size} 条待确认"
    }
    if (summary != null) M13Hint(summary)
}

@Composable
private fun SkipResultRow(r: ImportPreviewRow, reason: String, onIgnore: () -> Unit) {
    M13Group(Modifier.padding(vertical = 5.dp)) {
        M13Fact("${r.index + 1}  ${rowTitleOf(r.row)}", rowAmountText(r.row),
            listOfNotNull(skipTagOf(r), r.row.occurredAt.takeIf { it > 0 }?.let(::fmtDayTime),
                dirText(r.row.direction), r.row.payMethod?.takeIf { it.isNotBlank() }).joinToString(" · "), first = true)
        M13Hint(reason)
        M5Link("本次忽略", onIgnore, icon = null)
    }
}

@Composable
private fun AppliedRowItem(row: ImportPreviewRow) {
    val c = LocalM5Colors.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                rowTitleOf(row.row), color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                listOfNotNull(
                    fmtDayTime(row.row.occurredAt),
                    dirText(row.row.direction),
                    row.label.takeIf { it.isNotBlank() }
                ).joinToString(" · "),
                color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            rowAmountText(row.row),
            color = if (row.row.direction == StatementDirection.INCOME || row.row.direction == StatementDirection.REFUND) c.positive else c.ink,
            fontSize = 13.5.sp, fontWeight = FontWeight.Bold,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
        )
    }
}

@Composable
private fun ImportRecordCard(rec: ImportRecordView, showUndo: Boolean, undo: (String) -> Unit) {
    M13Group(Modifier.padding(bottom = 10.dp)) {
        M13Fact(rec.fileName.ifBlank { "账单文件" }, "新增 ${rec.importedCount} 笔",
            "${sourceSystemLabel(rec.sourceSystem)} · ${fmtDateTime(rec.createdAt)}", first = true)
        M13Hint("共 ${rec.rowCount} 行 · 重复 ${rec.duplicateCount} · 跳过或待选 ${rec.skippedCount} · 历史 ${rec.historicalCount}",
            Modifier.padding(bottom = 10.dp))
        if (rec.anchorAt != null) M13Fact("对账时间", fmtDateTime(rec.anchorAt),
            rec.anchorBalanceCents?.let { "默认账户 ${M5Format.signedMoney(it)}" }.orEmpty())
        if (showUndo) rec.undoToken?.let { M13TaskRow("撤销最近一次导入", danger = true) { undo(it) } }
    }
}
