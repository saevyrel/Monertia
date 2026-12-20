package com.monertia.app.ui.m5.screens

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.data.scan.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.M5Format.yuan
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

private val SCAN_PRODUCT_TYPE_OPTIONS = listOf(
    "BAITIAO" to "京东白条",
    "HUABEI" to "花呗",
    "MEITUAN" to "美团月付",
    "CUSTOM" to "其他信用产品"
)

private fun scanTypeLabel(key: String): String =
    SCAN_PRODUCT_TYPE_OPTIONS.firstOrNull { it.first == key }?.second ?: "其他信用产品"



/** “上次导入”撤销入口的一项；absorbedShell=已被补录明细吸收的 0 元聚合壳（撤销仍有效，见 ScanStateMapping）。 */
private data class ScanUndoEntry(
    val ref: ScanProductRef,
    val planId: Long,
    val absorbedShell: Boolean
)

/**
 * M6 截图导入（路由 M5Route.Scan）。
 *
 * 真实本地 OCR（开源 PP-OCRv5 Mobile ONNX + ONNX Runtime，SAF 只读选图，不联网不上传）→ 纯解析/按年月合并 → 总额验算 →
 * 预览新增/替换/冲突 → 确认/撤销；手填月份与金额共用同一验算、预览、确认与撤销流程。
 * 隐私：不保留原图、不记录敏感原文/商户/订单；只保留结构化月份金额与脱敏诊断。
 * 账务：只调用 `importCreditSchedule`（只解释已有欠款、不新增消费、不改现金）；重复导入零新增；冲突不写库。
 *
 * 固定签名供 M5Root 接线：M6ScanScreen(state, repo, scope, ui)。
 */
@Composable
internal fun M6ScanScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui, single: Boolean, session: ScanSession
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val today = LocalDate.now()
    val parseOptions = remember(today) { ScanParseOptions(anchorYear = today.year, anchorMonth = today.monthValue) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val products = state.credit?.products.orEmpty().filter { p -> state.accounts.any { it.id == p.accountId && !it.archived } }
    val refs = remember(products) { ScanStateMapping.productRefs(products) }

    // ---------------- 页面状态（仅内存；原图/原始 OCR 文本不进入状态） ----------------
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var route by session.route
    var merged by remember { mutableStateOf<ScanMergeResult?>(null) }
    var source by remember { mutableStateOf(ScanDraftSource.OCR) }
    var conflictChoices by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var totalOverride by remember { mutableStateOf<Long?>(null) }
    var showManual by remember { mutableStateOf(false) }
    var reviewFinal by remember { mutableStateOf(false) }
    var previewAttempt by remember { mutableIntStateOf(0) }
    var manualText by remember { mutableStateOf("") }
    var forceNew by remember { mutableStateOf(false) }
    var selectedProductId by remember { mutableStateOf<Long?>(null) }
    var newProductName by remember { mutableStateOf("") }
    var newProductTypeKey by remember { mutableStateOf("") }
    var lastOutcome by remember { mutableStateOf<ScanApplyOutcome?>(null) }
    var batchPlan by remember { mutableStateOf<ScanBatchPlan?>(null) }
    var activeBatchGroupId by remember { mutableStateOf<String?>(null) }
    var acknowledgedBatchGroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    /** DIFF 月的处理选择：缺省为空 = KEEP（保留现有）；用户点“按导入校正”才写入 CORRECT。 */
    var diffActions by remember { mutableStateOf<Map<String, ScanDiffAction>>(emptyMap()) }

    // ---------------- 派生结果（全部为纯函数） ----------------
    val hint: ScanProductHint? = merged?.productHint
    val resolved = remember(merged, conflictChoices) {
        merged?.let { ScheduleMerger.resolveMonthConflicts(it, conflictChoices) }
    }
    val hasParsed = resolved != null && (resolved.months.isNotEmpty() || resolved.totalCandidates.isNotEmpty())
    val match = remember(refs, hint, selectedProductId, forceNew) {
        ScanProductMatcher.match(refs, hint, if (forceNew) null else selectedProductId)
    }
    val needsProductChoice = hasParsed && !forceNew && selectedProductId == null && match.selected == null
    val selectedRef = remember(refs, selectedProductId, forceNew, match) {
        when {
            forceNew -> null
            selectedProductId != null -> refs.firstOrNull { it.accountId == selectedProductId }
            else -> match.selected
        }
    }
    val existingDebt: Long? = selectedRef?.debtCents
    val existingSchedule = remember(products, selectedRef?.accountId) {
        selectedRef?.let { ref ->
            products.firstOrNull { it.accountId == ref.accountId }?.let { ScanStateMapping.existingScheduleOf(it) }
        }
    }
    val verification = remember(resolved, existingDebt, totalOverride, source) {
        resolved?.let { ScheduleVerifier.verify(it, existingDebtCents = existingDebt, overrideTotalCents = totalOverride, fromScreenshot = source == ScanDraftSource.OCR) }
    }
    val dueDay = remember(resolved, selectedRef?.accountId, selectedRef?.repaymentDay) {
        inferredDueDay(resolved ?: ScanMergeResult.EMPTY, selectedRef?.repaymentDay)
    }
    val preview: ScanPreview? = remember(resolved, verification, existingSchedule, existingDebt, dueDay, diffActions) {
        if (resolved != null && verification != null) {
            ScanPreviewBuilder.build(
                merged = resolved,
                verification = verification,
                existing = existingSchedule,
                existingDebtCents = existingDebt,
                targetDueDay = dueDay,
                diffActions = diffActions
            )
        } else null
    }
    val resolvedDiffActions: Map<String, ScanDiffAction> = preview?.diffActions ?: emptyMap()
    val importTitle = if (source == ScanDraftSource.MANUAL) "手填月度排期" else "账单截图导入"
    val effectiveNewTypeKey = newProductTypeKey.ifBlank { hint?.productTypeKey ?: "CUSTOM" }
    val defaultNewName = scanDefaultName(effectiveNewTypeKey)
    val absorbedShellIds = remember(products) { ScanStateMapping.absorbedAggregateShellIds(products) }
    val activeImports = remember(products, refs, absorbedShellIds) {
        refs.mapNotNull { ref ->
            products.firstOrNull { it.accountId == ref.accountId }?.let { p ->
                ScanStateMapping.activeImportedPlanIds(listOf(p)).maxOrNull()?.let { pid ->
                    ScanUndoEntry(ref, pid, pid in absorbedShellIds)
                }
            }
        }
    }

    // 自动匹配产品：仅唯一候选时自动选中；多个相似账户不取第一个，交人工选择。
    LaunchedEffect(merged, forceNew) {
        val draft = merged ?: return@LaunchedEffect
        if (forceNew) return@LaunchedEffect
        if (selectedProductId == null) {
            val m = ScanProductMatcher.match(refs, draft.productHint, null)
            if (!m.ambiguous && m.selected != null) selectedProductId = m.selected.accountId
        }
    }

    // 草稿/冲突选择/目标产品变化时，重置差异动作选择为默认 KEEP（避免旧选择套到新月/新目标上）。
    LaunchedEffect(merged, conflictChoices, totalOverride, selectedProductId, forceNew) {
        diffActions = emptyMap()
    }

    // A new input immediately invalidates the previous transaction preview, before any effects run.
    val request = listOf(selectedRef, verification, resolvedDiffActions, dueDay, importTitle,
        state.loadedAt, preview?.noWrite, previewAttempt)
    var remotePreview by remember(request) { mutableStateOf<ScheduleImportPreview?>(null) }
    var remoteChecking by remember(request) { mutableStateOf(selectedRef != null && verification?.canConfirm == true) }
    LaunchedEffect(request) {
        val ref = selectedRef
        val v = verification
        if (ref != null && v != null && v.canConfirm && v.rows.isNotEmpty() && preview?.blocked != true && preview?.noWrite != true) {
            remotePreview = ScanImportOps.previewImport(repo, ref.accountId, v.baseTotalCents ?: 0L,
                v.rows, importTitle, dueDay, resolvedDiffActions)
        }
        remoteChecking = false
    }
    LaunchedEffect(selectedProductId, state.credit) { reviewFinal = false }

    // ---------------- 动作 ----------------
    fun resetDraftState(clearBatchPlan: Boolean = true) {
        reviewFinal = false
        session.installmentName = null
        session.chosenCredit = null
        conflictChoices = emptyMap()
        totalOverride = null
        selectedProductId = null
        forceNew = false
        newProductName = ""
        newProductTypeKey = ""
        lastOutcome = null
        if (clearBatchPlan) {
            batchPlan = null
            activeBatchGroupId = null
            acknowledgedBatchGroups = emptySet()
        }
        remotePreview = null
        diffActions = emptyMap()
    }

    // 仅在当前页面持有选择器 URI，补图重跑同一批次，避免覆盖草稿后重复写账。
    var draftUris by remember { mutableStateOf(emptyList<Uri>()) }
    fun startOcr(uris: List<Uri>, supplement: Boolean = false) {
        if (busy) return
        busy = true
        val prior = merged
        val priorId = selectedProductId
        val wasNew = forceNew
        val oldName = newProductName
        val oldType = newProductTypeKey
        error = null
        notice = null
        statusText = "正在本地识别 ${uris.size} 张图片…"
        scope.launch {
            val outcome = ScanOcrEngine.analyzeUris(
                context = context,
                uris = uris,
                options = parseOptions,
                onProgress = { done, total ->
                    mainHandler.post { statusText = "正在本地识别 $done/$total…" }
                }
            )
            when (outcome) {
                is ScanOcrOutcome.Success -> {
                    val m = outcome.merged
                    val rejectedMixedBatch = uris.size > 1 && (
                        outcome.route.kind == ScreenshotKind.UNKNOWN ||
                            (outcome.route.warning != null && m.months.isEmpty() &&
                                m.totalCandidates.isEmpty() && outcome.route.detail == null &&
                                outcome.route.installment == null && outcome.route.receipt == null)
                        )
                    if (single && outcome.route.kind in setOf(ScreenshotKind.DETAIL, ScreenshotKind.ITEM,
                            ScreenshotKind.BILL_PLAN, ScreenshotKind.SCHEDULE)) {
                        busy = false
                        statusText = null
                        error = "请从「月表与分期」选择该截图"
                        if (session.receipt != null) ui.toast(requireNotNull(error))
                        return@launch
                    }
                    if (session.receipt != null && outcome.route.receipt == null) {
                        busy = false
                        statusText = null
                        ui.toast(outcome.route.warning ?: "请重新选择单笔收付凭证")
                        return@launch
                    }
                    if (supplement && prior != null && (outcome.route.kind != ScreenshotKind.SCHEDULE ||
                            m.months.isEmpty() || prior.months.any { old -> m.months.none { it.periodKey == old.periodKey } })) {
                        error = "补图未能与原月表合并，已保留原草稿"
                        busy = false
                        statusText = null
                        return@launch
                    }
                    route = outcome.route
                    merged = null
                    draftUris = emptyList()
                    session.receipt = null
                    resetDraftState()
                    batchPlan = outcome.batchPlan?.takeIf {
                        it.isMixed || it.imageCount != it.pagesWithText ||
                            outcome.route.kind == ScreenshotKind.UNKNOWN && it.groups.isNotEmpty()
                    }
                    activeBatchGroupId = null
                    acknowledgedBatchGroups = emptySet()
                    showManual = false
                    if (batchPlan != null) {
                        notice = "已识别 ${outcome.batchPlan?.groups?.size ?: 0} 组内容，请逐组确认；系统不会自动合并或重复记账。"
                    } else if (outcome.route.kind != ScreenshotKind.SCHEDULE) {
                        notice = outcome.route.warning ?: when (outcome.route.kind) {
                            ScreenshotKind.DETAIL, ScreenshotKind.CASH, ScreenshotKind.ITEM, ScreenshotKind.BILL_PLAN -> null
                            ScreenshotKind.REFUND -> "请到账本找到原消费并登记退款，避免误记为收入。"
                            ScreenshotKind.REPAYMENT -> "请在信用管理中登记还款，避免重复计入支出。"
                            ScreenshotKind.SUMMARY -> "额度和当期待还不能代表全部欠款，请选择全部待还月表。"
                            else -> "这类明细不能当作现金收支或完整还款计划。请改选月度待还账单。"
                        }
                        if (rejectedMixedBatch) {
                            error = outcome.mixedBatchMessage()
                            notice = outcome.route.warning ?: "本批次没有导入任何账目。"
                            ui.toast(error!!)
                        }
                    } else if (m.months.isEmpty() && m.totalCandidates.isEmpty()) {
                        error = "未从截图中解析出账单月份或全部待还金额。请重选更清晰的截图，或点击下方“手填月份与金额”。"
                        notice = "本地识别完成：${outcome.imageCount} 张图片、${outcome.pagesWithText} 张有文字；未上传、未保留原图与原文。"
                    } else {
                        draftUris = uris
                        manualText = ""
                        showManual = false
                        if (supplement && prior != null) {
                            selectedProductId = priorId
                            forceNew = wasNew
                            newProductName = oldName
                            newProductTypeKey = oldType
                        }
                        source = ScanDraftSource.OCR
                        merged = m
                        notice = buildString {
                            append("已合并 ${outcome.pagesWithText} 张截图")
                            outcome.warnings.forEach { w -> append(" ").append(w) }
                        }
                    }
                }
                is ScanOcrOutcome.Failure -> {
                    error = outcome.message
                    if (session.receipt != null) ui.toast(outcome.message)
                }
            }
            busy = false
            statusText = null
        }
    }

    fun openManual() {
        error = null
        reviewFinal = false
        val draft = resolved
        if (draft != null) manualText = draft.editText(verification?.chosenTotalCents ?: draft.parsedTotalCents)
        showManual = true
    }

    fun applyManual() {
        if (busy) return
        val m = runCatching { readManualSchedule(manualText, parseOptions, resolved) }.getOrElse {
            error = if (it is IllegalArgumentException && it.message?.firstOrNull()?.let { ch -> ch in '一'..'鿿' } == true)
                it.message else "请核对月份、金额及总额"
            return
        }
        error = null
        notice = "手填月表 · ${m.months.size} 个月"
        route = null
        draftUris = emptyList()
        merged = m
        source = ScanDraftSource.MANUAL
        conflictChoices = emptyMap()
        totalOverride = null
        lastOutcome = null
        diffActions = emptyMap()
        reviewFinal = false
        showManual = false
    }

    fun confirmImport() {
        if (busy) return
        val v = verification ?: return
        val r = resolved ?: return
        if (!reviewFinal || (!forceNew && selectedRef == null)) return
        if (needsProductChoice) {
            error = "发现多个相似产品：请先选择要更新的产品，或明确选择“新建信用产品”。"
            return
        }
        if (!v.canConfirm) {
            error = "当前验算未通过：请先解决月份/总额冲突，或改用手填修正。"
            return
        }
        val p = preview
        if (p?.blocked == true) {
            error = p.blockedReasons.joinToString("；").ifBlank { "差异月份无法原地校正，请改选“保留现有”或先到分期/账单页处理。" }
            return
        }
        if (p?.noWrite == true) {
            error = if (p.allMatched) "已与现有排期一致，无需导入。" else "按当前选择无需导入：差异月份保留现有；如需更新，请把差异改为“按导入校正”。"
            return
        }
        val remote = remotePreview
        if (selectedRef != null && (remote == null || remote.basis == null || remote.noWrite || remote.duplicate)) {
            error = "请先核对该产品的月表"
            return
        }
        if (remote != null && remote.conflict) {
            error = remote.conflictReason ?: "预检发现会与已有分期/账单叠加冲突，未写入任何账目；请先核对/撤销现有明细。"
            return
        }
        if (remote != null && !remote.allowed) {
            error = remote.blockers.joinToString("；").ifBlank { "预检未通过，未写入任何账目。" }
            return
        }
        busy = true
        error = null
        notice = null
        lastOutcome = null
        statusText = "正在校验并导入…"
        scope.launch {
            runCatching {
                ScanImportOps.apply(
                    repo = repo,
                    verification = v,
                    selectedProduct = selectedRef,
                    newProductName = newProductName,
                    newProductTypeKey = effectiveNewTypeKey,
                    productHint = r.productHint,
                    dueDay = dueDay,
                    title = importTitle,
                    diffActions = resolvedDiffActions, expected = remote
                )
            }.onSuccess { outcome ->
                if (outcome.conflict || outcome.blocked) {
                    reviewFinal = false
                    error = outcome.conflictReason ?: outcome.message.ifBlank { "与已有分期/账单冲突，未写入任何账目；请先核对/撤销现有明细。" }
                } else if (outcome.noWrite) {
                    lastOutcome = outcome
                    notice = outcome.message.ifBlank { "现有排期已解释本次月份，未写入任何账目。" }
                } else {
                    lastOutcome = outcome
                    if (outcome.createdProductId != null) {
                        forceNew = false
                        selectedProductId = outcome.createdProductId
                        newProductName = ""
                        newProductTypeKey = ""
                    }
                    notice = null
                    reviewFinal = false
                }
            }.onFailure { e ->
                reviewFinal = false
                previewAttempt++
                error = e.message ?: "导入失败，请重新核对"
            }
            busy = false
            statusText = null
        }
    }

    fun undoImport(planId: Long?, undoToken: String?, productId: Long?, productName: String) {
        if (busy) return
        busy = true
        error = null
        notice = null
        statusText = "正在撤销本次导入…"
        scope.launch {
            runCatching {
                ScanImportOps.undo(repo = repo, planId = planId, undoToken = undoToken, productId = productId)
            }
                .onSuccess { res ->
                    if (!res.undone) {
                        error = res.message.ifBlank { "撤销未完成，未修改账目" }
                    } else {
                        resetDraftState()
                        route = null
                        merged = null
                        manualText = ""
                        draftUris = emptyList()
                        notice = res.message.ifBlank {
                            "已撤销「$productName」本次导入；恢复被调整的金额/到期日与期初应还，不改消费、现金与欠款总额。"
                        }
                        ui.toast("已撤销本次导入")
                    }
                }
                .onFailure { e ->
                    error = e.message ?: "撤销失败，未修改账目"
                }
            busy = false
            statusText = null
        }
    }

    val receiptPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { startOcr(listOf(it)) }
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (single && uris.size>1) error="单笔收支只选一张截图" else if (!uris.isNullOrEmpty()) startOcr(uris)
    }

    val supplementPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) startOcr((draftUris + uris).distinct(), supplement = true)
    }


    fun pick(append: Boolean = false) {
        if (busy) return
        runCatching {
            val launcher = if (append) supplementPicker else if (single) receiptPicker else imagePicker
            launcher.launch(arrayOf("image/*"))
        }.onFailure { error = "请先安装系统文件选择器" }
    }
    fun closeDraft(message: String? = null) {
        route = null
        session.receipt = null
        merged = null
        showManual = false
        draftUris = emptyList()
        manualText = ""
        resetDraftState()
        error = null
        notice = message
    }

    fun finishBatchGroup(message: String? = null) {
        val groupId = activeBatchGroupId
        if (groupId == null) {
            closeDraft(message)
            return
        }
        acknowledgedBatchGroups = acknowledgedBatchGroups + groupId
        route = null
        session.receipt = null
        merged = null
        showManual = false
        draftUris = emptyList()
        manualText = ""
        resetDraftState(clearBatchPlan = false)
        activeBatchGroupId = null
        error = null
        notice = message ?: "已处理这一组。未处理的组仍保留在批次清单中。"
    }

    fun selectBatchGroup(group: ScanBatchGroup) {
        resetDraftState(clearBatchPlan = false)
        activeBatchGroupId = group.id
        error = null
        notice = "已选择「${group.platform} · ${group.label}」，请继续核对后确认。"
        route = group.route
        merged = group.schedule
        source = ScanDraftSource.OCR
        if (group.schedule == null && group.route.kind == ScreenshotKind.SCHEDULE) {
            error = "该组未能形成完整月表，请重新选择同一平台的月表截图。"
        }
    }
    fun acknowledgeBatchGroup(group: ScanBatchGroup) {
        acknowledgedBatchGroups = acknowledgedBatchGroups + group.id
        activeBatchGroupId = null
        route = null
        session.receipt = null
        merged = null
        error = null
        notice = "已确认「${group.platform} · ${group.label}」的识别结果，未写入账本。"
    }
    fun requestUndo(plan: Long?, token: String?, id: Long?, name: String) {
        if (busy) return
        ui.sheet.show("撤销月表导入？") { close ->
            M13Hint("还原「$name」本次月表和调整过的期次，保留信用账户和欠款总额。")
            Spacer(Modifier.height(12.dp))
            M5Button("确认撤销", { close(); undoImport(plan, token, id, name) }, destructive = true)
            M5Link("取消", close, icon = null)
        }
    }

    val page = route
    batchPlan?.takeIf { activeBatchGroupId == null }?.let { plan ->
        M13TaskFrame("批量识别结果", ui, { closeDraft() }, busy = busy) {
            M13Form("重新选择截图", { closeDraft(); pick() }, busy = busy, error = error) {
                M13Fields {
                    val readText = "已读取 ${plan.pagesWithText}/${plan.imageCount} 张图片"
                    val skipped = plan.emptyImageCount + plan.failedImageCount
                    M13Hint("$readText，识别为 ${plan.groups.size} 组。每组单独核对，分期与月度账单不会自动相加。" +
                        if (skipped > 0) " 有 $skipped 张图片没有形成可识别页面。" else "")
                    plan.warnings.forEach { warning -> M13FormError(warning) }
                }
                plan.groups.forEachIndexed { index, group ->
                    val acknowledged = group.id in acknowledgedBatchGroups
                    M13Group {
                        M13Fact("${index + 1}. ${group.platform} · ${group.label}",
                            buildString {
                                append(group.pageCount).append(" 张截图")
                                group.amountCents?.let { append(" · ").append(yuan(it)) }
                                if (group.itemCount > 0) append(" · ").append(group.itemCount).append(" 项")
                                if (acknowledged) append(" · 已处理")
                            }, group.relation ?: group.unavailableReason ?: "等待确认", first = index == 0)
                        if (group.relation != null) {
                            M13Hint("关联置信度 ${(group.relationConfidence * 100).toInt()}% · 不会自动合并")
                        }
                        if (!acknowledged && group.isReviewable) {
                            M13TaskRow("核对这一组", "进入该组的月表/分期/明细确认", enabled = !busy) {
                                selectBatchGroup(group)
                            }
                        } else if (!acknowledged) {
                            M13TaskRow("确认此分类", group.unavailableReason ?: "只做识别，不写入账本", enabled = !busy) {
                                acknowledgeBatchGroup(group)
                            }
                        } else {
                            M13TaskRow("重新查看这一组", "再次进入核对页面", enabled = !busy) {
                                selectBatchGroup(group)
                            }
                        }
                    }
                }
            }
        }
        return
    }
    val activeBatchGroup = batchPlan?.groups?.firstOrNull { it.id == activeBatchGroupId }
    if (activeBatchGroup != null && !activeBatchGroup.isReviewable) {
        M13TaskFrame("批次项目", ui, { finishBatchGroup("已返回批次清单") }, busy = busy) {
            M13Form("确认识别结果", { acknowledgeBatchGroup(activeBatchGroup) }, busy = busy, error = error) {
                M13Fields {
                    M13Fact("${activeBatchGroup.platform} · ${activeBatchGroup.label}",
                        "${activeBatchGroup.pageCount} 张截图", first = true)
                    M13FormError(activeBatchGroup.unavailableReason ?: "该组暂不能导入")
                    activeBatchGroup.relation?.let { M13Hint(it) }
                    M13Hint("确认后只会标记为已核对，不会新增、修改或冲销任何账目。")
                }
            }
        }
        return
    }
    page?.receipt?.let { draft ->
        val form = session.receipt ?: ReceiptForm(draft).also { session.receipt = it }
        ReceiptReview(form, state, repo, ui, busy, { busy = it },
            discard = { if (activeBatchGroupId == null) closeDraft() else finishBatchGroup() },
            reselect = { pick() },
            onComplete = { if (activeBatchGroupId == null) ui.back() else finishBatchGroup() })
        return
    }
    page?.detail?.let { draft ->
        DetailReviewCard(draft, state, repo, busy, { busy = it }, ui, session) {
            if (activeBatchGroupId == null) closeDraft(it) else finishBatchGroup(it)
        }
        return
    }
    page?.installment?.let { draft ->
        InstallmentReview(draft, state, repo, busy, { busy = it }, ui, session) {
            if (activeBatchGroupId == null) closeDraft(it) else finishBatchGroup(it)
        }
        return
    }

    if (showManual) {
        val title = if (resolved != null) "修正月份" else "手填月份"
        M13TaskFrame(title, ui, { showManual = false; error = null }, sheet = true, busy = busy) {
            M13Form("解析并核对", ::applyManual, enabled = manualText.isNotBlank(), error = error) {
                M13Fields {
                    M13Hint("每行填写月份和应还额，无需还款填 0。同月多行相加。")
                    M5Input(manualText, { manualText = it; error = null }, "逐月数据",
                        "2027-01 420.00\n2027-02 0\n2027-03 360.00\n全部待还 780.00", singleLine = false)
                    M13Hint("可另写全部待还。也支持 2027年1月 和 2027-01-22。")
                }
            }
        }
        return
    }
    val outcome = lastOutcome
    if (outcome != null) {
        val name = products.firstOrNull { it.accountId == outcome.productId }?.name ?: "信用产品"
        val title = when {
            outcome.noWrite || outcome.duplicate -> "月表已存在"
            outcome.correctedMonths > 0 -> "已校正 ${outcome.correctedMonths} 个月"
            else -> "已导入 ${outcome.importedMonths} 个月"
        }
        M13TaskFrame("导入结果", ui,
            { if (activeBatchGroupId == null) closeDraft() else finishBatchGroup() }, busy = busy) {
            M13Form("完成", if (activeBatchGroupId == null) ui.back else { { finishBatchGroup() } }, busy = busy, error = error) {
                ScanHeading(name, title, if (outcome.noWrite || outcome.duplicate) "没有新增记录" else "现金和今日消费不变")
                M13Group {
                    if (outcome.createdProductId != null) M13Fact("已创建信用产品", name, first = true)
                    M13Fact("排期合计", yuan(outcome.scheduleCents), first = outcome.createdProductId == null)
                    M13Fact("新增欠款", yuan(outcome.newDebtCents))
                    M13Fact("未拆余额", yuan(outcome.unsplitCents))
                    if (outcome.absorbedOpeningCents > 0) M13Fact("冲减期初应还", yuan(outcome.absorbedOpeningCents))
                    outcome.replacedPriorPlanId?.let { M13Fact("替换旧月表", "#$it") }
                    M13Fact("月份处理", "${outcome.importedMonths} 个月", "一致 ${outcome.matchedMonths} · 保留 ${outcome.keptMonths} · 校正 ${outcome.correctedMonths}")
                    if (outcome.undoable && !outcome.conflict && !outcome.blocked) {
                        M13TaskRow(if (outcome.duplicate || outcome.noWrite) "撤销上次导入" else "撤销本次导入",
                            "保留账户和欠款总额", danger = true, enabled = !busy) {
                            requestUndo(outcome.planId, outcome.undoToken, outcome.productId, name)
                        }
                    }
                    M13TaskRow("继续导入", enabled = !busy) {
                        if (activeBatchGroupId == null) closeDraft() else finishBatchGroup()
                    }
                }
            }
        }
        return
    }

    if (resolved != null && verification != null && hasParsed) {
        val v = verification
        val remote = remotePreview
        val fromImage = source == ScanDraftSource.OCR
        val review = reviewFinal
        val target = selectedRef?.name ?: if (forceNew) "新建 · ${newProductName.ifBlank { defaultNewName }}" else "请选择信用账户"
        val missingTarget = !forceNew && selectedRef == null
        val blocked = when {
            error != null -> error
            fromImage && hint == null -> "请选择截图所属产品"
            !v.canConfirm -> v.incompleteReason ?: v.checks.firstOrNull { it.level == ScanCheckLevel.BLOCK }?.message ?: "请补齐月表"
            missingTarget -> if (match.ambiguous) "有多个相似产品，请选择信用账户" else "请选择信用账户或新建产品"
            forceNew && state.accounts.any { it.name == newProductName.trim().ifBlank { defaultNewName } } -> "已有同名账户，请选择已有产品或更换名称"
            preview?.blocked == true -> preview.blockedReasons.joinToString("，").ifBlank { "请核对存在差异的月份" }
            preview?.noWrite == true -> if (preview.allMatched || preview.diffCount == 0) "月表已存在，无需重复导入" else "差异均保留原值，无需导入"
            remoteChecking -> "正在核对已有月表…"
            !forceNew && (remote == null || remote.basis == null && remote.allowed) -> "预览未完成，请重新核对"
            remote?.conflict == true || remote?.blocked == true || remote?.allowed == false ->
                remote?.conflictReason ?: remote?.blockers.orEmpty().joinToString("，").ifBlank { "当前月表无法导入" }
            remote?.duplicate == true || remote?.noWrite == true -> "月表已存在，无需重复导入"
            else -> null
        }
        val back = {
            error = null
            if (review) reviewFinal = false else closeDraft()
        }
        M13TaskFrame(if (review) "导入核验" else "核对月表", ui, back, sheet = review, busy = busy) {
            M13Form(if (review) "导入月表" else "预览导入", {
                if (blocked == null) {
                    if (review) confirmImport() else reviewFinal = true
                }
            }, enabled = blocked == null, busy = busy, error = blocked) {
                ScanAmountCard(resolved, v, fromImage, target)
                if (review) {
                    if (remote != null) ScheduleImpact(remote, preview, dueDay)
                    else if (forceNew) M13Group {
                        M13Fact("新建产品", newProductName.trim().ifBlank { defaultNewName }, scanTypeLabel(effectiveNewTypeKey), first = true)
                        M13Fact("新增欠款", yuan(v.newDebtCents))
                        M13Fact("每月还款日", "${dueDay} 日", "短月取月末")
                    }
                    M13Group {
                        M13Fact("今日消费变化", yuan(0L), first = true)
                        M13Fact("现金变化", yuan(0L))
                        M13Fact("未拆余额", yuan(v.unsplitCents))
                        M13TaskRow("返回修改", enabled = !busy, onClick = back)
                    }
                } else {
                    M13Group {
                        if (fromImage) M13PickerRow("picture", "所属产品", hint?.displayName ?: "请选择",
                            ScanProductHint.entries.map { it.name to it.displayName }, hint?.name, !busy) {
                            val chosen = ScanProductHint.valueOf(it)
                            if (hint != chosen) {
                                selectedProductId = null
                                forceNew = false
                                newProductTypeKey = ""
                                newProductName = ""
                                merged = merged?.copy(productHint = chosen)
                                route = page?.copy(platform = chosen.displayName, hint = chosen)
                                error = null
                            }
                        }
                        if (fromImage) M5Divider()
                        M13PickerRow("credit", "导入到", target, refs.map { it.accountId.toString() to "${it.name} · ${yuan(it.debtCents)}" } +
                            ("NEW" to "新建信用产品"),
                            if (forceNew) "NEW" else selectedRef?.accountId?.toString(), !busy) { key ->
                            forceNew = key == "NEW"
                            selectedProductId = key.toLongOrNull()
                            error = null
                        }
                        if (forceNew) {
                            M5Divider()
                            M13PickerRow("layers", "产品类型", scanTypeLabel(effectiveNewTypeKey), SCAN_PRODUCT_TYPE_OPTIONS, effectiveNewTypeKey, !busy) {
                                newProductTypeKey = it
                                error = null
                            }
                            M5Input(newProductName, { newProductName = it.take(48); error = null }, "产品名称", defaultNewName, enabled = !busy)
                            M13Fact("将新增欠款", yuan(v.newDebtCents), "每月 ${dueDay} 日还款", first = true, color = c.warning)
                        } else if (selectedRef != null) {
                            M13Fact("已有欠款", yuan(selectedRef.debtCents), "每月 ${dueDay} 日 · 只更新月表")
                        }
                    }
                }
                ScanMonthList(resolved, preview, v, fromImage, review, !busy, dueDay,
                    { totalOverride = it; error = null },
                    { key, value -> conflictChoices = conflictChoices + (key to value); error = null },
                    { key, action -> diffActions = diffActions + (key to action); error = null }) { added ->
                    merged = resolved.copy(months = (resolved.months + added).sortedBy { it.periodKey })
                    manualText = ""
                    error = null
                }
                if (!review) {
                    M13Group {
                        if (fromImage) M13TaskRow("补充完整截图", first = true, enabled = !busy) { pick(true) }
                        M13TaskRow("手填修正月份", first = !fromImage, enabled = !busy, onClick = ::openManual)
                        if (resolved.refunds.isNotEmpty() || resolved.hasConsumptionDetailPage) {
                            M13Fact("已还与退款", "${resolved.refunds.size} 笔",
                                "退款合计 ${yuan(resolved.refundPendingCents)} · 全退或取消 ${resolved.fullRefundCount} 笔。仅核对，不再扣减。")
                        }
                        if (error != null || selectedRef != null && !remoteChecking && remote == null && v.canConfirm && preview?.noWrite != true) {
                            M13TaskRow("重新核对", enabled = !busy) { error = null; previewAttempt++ }
                        }
                        M13TaskRow("重新选择截图", enabled = !busy) { pick() }
                    }
                }
                if (preview?.removedPriorMonths?.isNotEmpty() == true && !review) {
                    M13FormError("将移除上次月表中的 ${preview.removedPriorMonths.joinToString("、")}")
                }
                var expanded by remember(resolved, v) { mutableStateOf(false) }
                M13Disclosure("核对依据", expanded, { expanded = !expanded }) {
                    notice?.let { M13Hint(it) }
                    if (resolved.duplicateRowsDropped > 0) M13Hint("已合并 ${resolved.duplicateRowsDropped} 条重复记录")
                    v.checks.forEach { check ->
                        Text(check.message, Modifier.padding(vertical = 5.dp),
                            color = when (check.level) { ScanCheckLevel.OK -> c.sub; ScanCheckLevel.WARN -> c.warning; ScanCheckLevel.BLOCK -> c.danger },
                            fontSize = 13.sp, lineHeight = 19.sp)
                    }
                    if (preview?.predictedConflict == true && remote?.allowed != true) M13Hint(preview.predictedConflictMessage)
                }
            }
        }
        return
    }

    val label = if (single) "单笔收支截图" else "截图导入"
    M13TaskFrame(label, ui, ui.back, busy = busy) {
        M13Form(if (single) "选择一张收付凭证" else "选择账单截图", { pick() }, busy = busy, error = error) {
            ScanHeading("本地识别", if (single) "选择收付凭证" else "月表与分期",
                if (single) "付款或收款成功的单笔详情" else "一次选择同一平台、同一类型的账单截图；不同类型请分批识别")
            if (busy) M13Hint(statusText ?: "正在处理…")
            if (page != null && !busy) {
                M13Group {
                    M13Fact(page.title, sub = notice.orEmpty(), first = true)
                    if (page.kind == ScreenshotKind.REFUND) {
                        M13TaskRow("在账本查找原消费") { ui.switchTab(1) }
                    } else if (page.kind == ScreenshotKind.REPAYMENT || page.kind == ScreenshotKind.CREDIT) {
                        M13TaskRow("信用管理") { ui.go(M5Route.Credit) }
                    }
                }
            } else notice?.let { M13Hint(it) }
            if (!single) {
                M13Group {
                    M13TaskRow("手填月份", "按原账单核对总额与每月应还", first = true, enabled = !busy, onClick = ::openManual)
                    M13TaskRow("商品或账单分期", "选择一张完整的分期详情", enabled = !busy) { pick() }
                    M13TaskRow("花呗消费明细", "按顺序多选，相邻图重叠一笔交易及日期", enabled = !busy) { pick() }
                }
                if (activeImports.isNotEmpty()) {
                    M13Section("已导入的月表")
                    M13Group {
                        activeImports.forEachIndexed { i, entry ->
                            val ref = entry.ref
                            M13TaskRow("撤销「${ref.name}」上次导入",
                                if (entry.absorbedShell) "已由明细承接，保留补录明细与欠款总额" else "保留信用账户和欠款总额",
                                danger = true, first = i == 0, enabled = !busy) {
                                requestUndo(entry.planId, null, ref.accountId, ref.name)
                            }
                        }
                    }
                }
                if (!busy) SavedInstallments(repo, state, resume = {
                    route = ScreenshotRoute(ScreenshotKind.DETAIL, "花呗", detail = it)
                    notice = null
                })
            }
            M13Hint("只读取所选图片，识别后不保存原图和原文。")
        }
    }
}
