package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.monertia.app.data.*
import com.monertia.app.data.backup.ensureDailyLocalSnapshot
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth

private fun LegacyReviewResult.rows(id: Long) = (findings + reviewable).filter { it.productId == id }
private fun creditMoney(cents: Long) = M5Format.yuan(cents)

/** The backup covers the whole ledger. The header, findings and write target refer to the selected product. */
@Composable
fun M6LegacyReviewScreen(
    state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui,
    initialProduct: Long? = null, initialTx: Long? = null
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    var selected by rememberSaveable(initialProduct) { mutableStateOf(initialProduct) }
    var requested by rememberSaveable(initialTx) { mutableStateOf(initialTx) }
    var visited by rememberSaveable { mutableStateOf(false) }
    var rebuild by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<LegacyReviewResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var daily by remember { mutableStateOf(false) }
    val day = state.calendar?.today?.toEpochDay() ?: M5Format.epochDay()
    fun scan(create: Boolean = false) {
        rebuild = create
        retry++
    }
    fun open(row: LegacyReviewFinding, report: LegacyReviewResult) {
        ui.sheet.showScene("旧账差异") { close ->
            LegacyFinding(row,report.backup,repo,scope,ui,close,{ scan() }) { updated -> result = updated }
        }
    }
    LaunchedEffect(retry,state.loadedAt,day) {
        loading = true
        error = null
        val create = rebuild || !visited
        try {
            val report = repo.legacyReview(context,createBackup = create,previous = repo.legacySnapshotProof?.info)
            result = report
            if (selected == null) selected = report.findings.firstOrNull()?.productId ?: report.products.firstOrNull()?.accountId
            visited = true
            rebuild = false
            if (create && report.backup != null && retry > 0) ui.toast("已重建本地快照")
            requested?.let { tx ->
                val row = report.rows(selected ?: -1L).singleOrNull { it.txId == tx }
                requested = null
                if (row != null) open(row,report) else ui.toast("该项已处理或记录已变化")
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "读取旧账失败，请重试" }
        finally { loading = false }
    }
    val report = result
    val products = report?.products ?: state.credit?.products.orEmpty()
    val product = products.singleOrNull { it.accountId == selected }
    val busy = daily || loading
    key(selected) {
        M5DataChildPage("旧账核对",ui.back) {
            if (error != null || report == null) {
                M13Group {
                    if (error != null) M13Fact("重新扫描",sub = error.orEmpty(),first = true) { scan() }
                    else M13Hint("正在核对本地账本…",Modifier.padding(vertical = 16.dp))
                }
                return@M5DataChildPage
            }
            if (products.size > 1 || (product == null && products.isNotEmpty())) M13Group(Modifier.padding(bottom = 10.dp)) {
                M13PickerRow("credit","信用账户",product?.name ?: "请选择",
                    products.map { it.accountId.toString() to it.name },selected?.toString(),!busy) {
                    selected = it.toLong()
                }
            } else product?.let { M13Hint("信用账户 · ${it.name}",Modifier.padding(vertical = 4.dp)) }
            if (product == null) {
                M5EmptyState("credit",if (products.isEmpty()) "还没有信用产品" else "所选账户已变化")
                M13Group {
                    M13Fact("信用管理",first = true) { ui.go(M5Route.Credit) }
                    M13Fact("备份与恢复") { ui.go(M5Route.Backup) }
                    M13Fact("重新扫描") { if (!busy) scan() }
                }
                return@M5DataChildPage
            }
            val id = product.accountId
            val backup = report.backup
            val month = YearMonth.from(LocalDate.ofEpochDay(day))
            ProductValue("核对旧账",when {
                loading -> "正在核对"
                backup != null -> "已备份"
                else -> "需要本地快照"
            }, when {
                loading -> "正在核对本地快照和账本"
                backup != null -> "${M5Format.dateTimeShort(backup.createdAt)} · 本地快照"
                else -> report.backupError ?: "可先查看差异，撤回前需有效快照。"
            })
            Spacer(Modifier.height(12.dp))
            M13Panel {
                M13Fact("待还合计",creditMoney(product.debtCents),first = true,minHeight = 32.dp)
                M13Fact("未出账",creditMoney(product.unbilledCents),first = true,minHeight = 32.dp)
                M13Fact("已录入应还",creditMoney(product.obligationCents),first = true,minHeight = 32.dp)
                M13Fact("当月待还",creditMoney(product.legacyCalendarMonthDue(month)),first = true,minHeight = 32.dp)
                M13Fact("待核差额",M5Format.signedMoney(product.deltaCents),first = true,minHeight = 32.dp,
                    color = if (product.deltaCents != 0L) c.warning else c.ink)
                if (product.deltaCents != 0L) M13Hint("核对期初应还、分期和消费后，差额会随账本更新。")
            }
            val rows = report.rows(id)
            val plans = rows.filter { it.planId != null && it.txId == null }
            val findings = report.findings.filter { it.productId == id && it.txId != null }
            val others = report.reviewable.filter { it.productId == id && it.txId != null }
            M13Group {
                M13Fact("创建或重建快照",first = true) { if (!busy) scan(true) }
                M13Fact("备份与恢复") { ui.go(M5Route.Backup) }
                M13Fact("重新扫描") { if (!busy) scan() }
                M13Fact("查看分期") { ui.go(M5Route.CreditInstallments(id)) }
                M13Fact("纠正错账") { ui.go(M5Route.FixErrors(id)) }
                plans.forEach { row ->
                    val plan = product.plans.singleOrNull { it.plan.id == row.planId } ?: return@forEach
                    val name = plan.plan.title.ifBlank { "分期 #${plan.plan.id}" }
                    val block = m6PlanCorrectBlockReason(product,plan)
                    M13Fact("$name · 核对剩余期数",creditMoney(row.amountCents),
                        if (plan.needsReview) "历史期次待核 · 暂不计逾期" else "已补录分期") {
                        ui.go(M5Route.InstallmentDetail(id,plan.plan.id))
                    }
                    if (block == null) M13Fact("按已核对排期修正") {
                        if (!busy) ui.sheet.showScene("安全纠正排期") { close ->
                            M6ScheduleFormSheet(M6ScheduleFormMode.CORRECT,id,plan.plan.id,repo,scope,ui,close) { scan() }
                        }
                    } else M13Fact("按已核对排期修正",sub = block)
                    if (row.keepable) M13Fact("保留并忽略 $name",sub = "保留分期与原欠款") {
                        if (!busy) showKeep(row,repo,scope,ui) { scan() }
                    }
                }
            }
            if (findings.isNotEmpty()) {
                M13Label("待核对 · ${findings.size} 笔")
                LegacyPurchases(product,findings,true,!busy) { open(it,report) }
            }
            if (others.isNotEmpty()) {
                M13Label("逐笔核对 · 未出账")
                LegacyPurchases(product,others,false,!busy) { open(it,report) }
            }
            if (rows.isEmpty()) M13Hint("没有待核对的记录",Modifier.padding(vertical = 12.dp))
            var detail by rememberSaveable(id) { mutableStateOf(false) }
            M13Disclosure("快照与核对范围",detail,{ detail = !detail },Modifier.padding(top = 12.dp)) {
                backup?.let {
                    M13Fact("本地快照","${it.sizeBytes / 1024} KB",it.fileName,first = true)
                }
                M13Fact("近期应还",creditMoney(product.qRawCents),"按还款窗口统计",first = backup == null)
                M13Fact("全部信用账户",creditMoney(report.debtCents),"${products.size} 个账户 · ${report.findings.size} 项差异") {
                    ui.go(M5Route.Credit)
                }
                M13Fact("检查每日快照") {
                    if (!busy && !daily) {
                        daily = true
                        scope.launch {
                            try {
                                val made = repo.ensureDailyLocalSnapshot(context)
                                ui.toast(if (made == null) "今日快照已存在" else "已创建今日快照")
                                scan()
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { ui.toast("每日快照未生成") }
                            finally { daily = false }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LegacyPurchases(
    product: CreditProductState, rows: List<LegacyReviewFinding>, flagged: Boolean,
    enabled: Boolean, open: (LegacyReviewFinding) -> Unit
) {
    var limit by rememberSaveable(product.accountId,flagged) { mutableIntStateOf(16) }
    M13Group {
        rows.take(limit).forEachIndexed { i,row ->
            val tx = product.unbilled.firstOrNull { it.tx.id == row.txId }?.tx
            val name = tx?.merchant?.takeIf { it.isNotBlank() } ?: tx?.category ?: "信用消费"
            val note = if (flagged) row.kind.label else tx?.let { M5Format.dateTimeShort(it.occurredAt) }.orEmpty()
            M13Fact("#${row.txId} $name",creditMoney(row.amountCents),note,first = i == 0,
                onClick = if (enabled) ({ open(row) }) else null)
        }
        if (rows.size > limit) M13Fact("查看更多","还剩 ${rows.size - limit} 笔") { limit += 16 }
    }
}

private fun showKeep(
    row: LegacyReviewFinding, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, done: () -> Unit
) {
    ui.sheet.showForm("保留并忽略") { close ->
        M5ConfirmActionSheet("保留「${row.title}」和原欠款，不再提示这一项。","确认保留","用户确认保留",
            onConfirm = { reason ->
                val result = repo.applyLegacyFinding(row.id,LegacyFindingAction.KEEP,reason,reviewed = row)
                require(result.applied || result.alreadyApplied) { result.message }
                done()
                "已保留原记录"
            },ui = ui,scope = scope,close = close,destructive = false)
    }
}

private enum class LegacyStep { CHECK, PROOF, KEEP, CONFIRM }

@Composable
private fun LegacyFinding(
    row: LegacyReviewFinding, original: LegacyReviewBackup?, repo: MonertiaRepository,
    scope: CoroutineScope, ui: M5Ui, close: () -> Unit, refresh: () -> Unit,
    onReviewed: (LegacyReviewResult) -> Unit
) {
    val context = LocalContext.current
    val state by repo.dashboard.collectAsState()
    val id = row.productId
    val product = state.credit?.products?.singleOrNull { it.accountId == id }
    val tx = product?.unbilled?.singleOrNull { it.tx.id == row.txId }?.tx
    val name = tx?.merchant?.takeIf { it.isNotBlank() } ?: tx?.category ?: "信用消费"
    var step by remember { mutableStateOf(LegacyStep.CHECK) }
    var backup by remember { mutableStateOf(original) }
    var preview by remember { mutableStateOf<CreditCorrectionPreview?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var rebuilding by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var valid by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(true) }
    var stale by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val pending = busy || rebuilding
    LaunchedEffect(retry,state.loadedAt) {
        reading = true
        valid = false
        error = null
        preview = null
        try {
            val current = repo.legacyReview(context,createBackup = rebuilding,previous = backup)
            backup = current.backup
            onReviewed(current)
            stale = row !in current.rows(id)
            if (!stale && tx != null) {
                val pv = repo.previewCreditCorrection(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,purchaseTxId = tx.id)
                require(pv.productId == id && pv.purchaseTxId == tx.id) { "原交易已变化" }
                preview = pv
                valid = current.backup != null
                if (rebuilding && valid) ui.toast("快照已重建，请重新核对")
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "读取失败，请重新扫描" }
        finally { reading = false; rebuilding = false }
    }
    fun back() {
        if (pending) return
        if (step == LegacyStep.CHECK) close()
        else { step = LegacyStep.CHECK; error = null }
    }
    BackHandler { back() }
    M13SheetHeader(when (step) {
        LegacyStep.PROOF -> "记账依据"
        LegacyStep.KEEP -> "保留并忽略"
        LegacyStep.CONFIRM -> "确认撤回"
        LegacyStep.CHECK -> "旧账差异"
    },::back)
    if (tx == null || stale) {
        M13Group(Modifier.padding(18.dp)) {
            M13Hint("这笔记录或关联信息已变化",Modifier.padding(vertical = 14.dp))
            M13Fact("重新扫描") { if (!pending) { close(); refresh() } }
        }
        return
    }
    val pv = preview
    val problem = when {
        error != null -> error
        reading -> null
        !row.retractable -> row.reasons.firstOrNull() ?: "请先核对关联记录"
        pv == null || pv.alreadyApplied -> "记录已变化，请重新扫描"
        !pv.allowed -> pv.blockers.firstOrNull() ?: "请先核对关联记录"
        !valid || backup == null -> "请先创建有效快照"
        else -> null
    }
    val ready = !pending && !reading && problem == null
    fun apply(action: LegacyFindingAction) {
        if (busy || rebuilding || reading || (action == LegacyFindingAction.RETRACT && !ready)) return
        busy = true
        error = null
        scope.launch {
            try {
                val outcome = repo.applyLegacyFinding(row.id,action,reviewed = row,backup = backup,preview = pv)
                if (outcome.applied || outcome.alreadyApplied) {
                    close()
                    refresh()
                    ui.toast(when {
                        outcome.alreadyApplied -> "这笔记录已处理"
                        action == LegacyFindingAction.KEEP -> "已保留原流水"
                        else -> "已撤回 #${tx.id}"
                    })
                } else {
                    valid = false
                    error = outcome.message
                    step = LegacyStep.CHECK
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                error = "保存失败，请重新扫描"
                valid = false
                step = LegacyStep.CHECK
            } finally { busy = false }
        }
    }
    fun go(route: M5Route) {
        if (!pending) { close(); ui.go(route) }
    }
    @Composable fun entry() {
        M13Fact("#${tx.id} $name",creditMoney(row.amountCents),
            "信用消费 · ${M5Format.dateTimeShort(tx.occurredAt)} · ${product.name}",first = true) {
            go(M5Route.TxDetail(tx.id))
        }
    }
    key(step) {
        when (step) {
            LegacyStep.PROOF -> LegacyProof(tx.id,repo)
            LegacyStep.KEEP -> M13Form("确认保留",{ apply(LegacyFindingAction.KEEP) },!pending && !reading,busy,error) {
                M13Group {
                    entry()
                    M13Hint("保留原流水和欠款，不再提示这一项。",Modifier.padding(vertical = 12.dp))
                    M13Fact("取消",onClick = ::back)
                }
            }
            LegacyStep.CONFIRM -> M13Form("确认撤回",{ apply(LegacyFindingAction.RETRACT) },ready,busy,problem,
                destructive = true) {
                M13Group { entry() }
                if (pv != null) LegacyImpact(pv,product,true)
                M13Group {
                    M13Hint("撤回后保留修订记录。如需回退，可恢复撤回前的本地快照。",Modifier.padding(vertical = 12.dp))
                    M13Fact("取消",onClick = ::back)
                }
            }
            LegacyStep.CHECK -> M13Form("撤回旧记录",{ if (ready) step = LegacyStep.CONFIRM },ready,
                pending,problem,destructive = true) {
                M13Group {
                    entry()
                    val note = when (row.kind) {
                        LegacyFindingKind.DUPLICATE_UNBILLED_PURCHASE -> "同日有 ${row.relatedTxIds.size} 笔相同金额和商户或备注的消费。"
                        LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE -> "关联分期已作废，原消费仍在未出账中。"
                        else -> row.description
                    }
                    M13Hint(note,Modifier.padding(vertical = 9.dp))
                    M13Fact("查看凭证") { if (!pending) step = LegacyStep.PROOF }
                    M13Fact("按排期核对") { go(M5Route.FixErrors(id)) }
                    if (row.keepable) M13Fact("保留并忽略",sub = "保留原流水") {
                        if (!pending) step = LegacyStep.KEEP
                    }
                    M13Fact("备份并重新核对") {
                        if (!reading && !busy && !rebuilding) { rebuilding = true; retry++ }
                    }
                    if (error != null || stale) M13Fact("重新扫描") { if (!pending) { close(); refresh() } }
                }
                val others = row.relatedTxIds.filterNot { it == tx.id }
                if (others.isNotEmpty() || row.relatedPlanIds.isNotEmpty()) M13Group {
                    others.forEachIndexed { i,other ->
                        val item = product.unbilled.singleOrNull { it.tx.id == other }
                        M13Fact("对照流水 #$other",item?.let { creditMoney(it.remainingCents) }.orEmpty(),
                            item?.let { M5Format.dateTimeShort(it.tx.occurredAt) }.orEmpty(),first = i == 0) {
                            go(M5Route.TxDetail(other))
                        }
                    }
                    row.relatedPlanIds.forEachIndexed { i,plan ->
                        M13Fact("关联分期 #$plan",first = i == 0 && others.isEmpty()) {
                            go(M5Route.InstallmentDetail(id,plan))
                        }
                    }
                }
                if (pv != null) {
                    if (pv.allowed) LegacyImpact(pv,product,false)
                    else CorrectionLinks(product,pv,ui,close)
                } else if (reading) M13Hint("正在核对撤回影响…")
            }
        }
    }
}

@Composable
private fun LegacyProof(id: Long,repo: MonertiaRepository) {
    var detail by remember { mutableStateOf<TxDetailView?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry,id) {
        failed = false
        try { detail = repo.txDetail(id); failed = detail == null }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    Column(Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(18.dp)) {
        val item = detail
        if (item != null) TransactionEvidence(item)
        else if (failed) M13Group { M13Fact("读取凭证失败","重试",first = true) { retry++ } }
        else M13Hint("正在读取凭证…")
    }
}

@Composable
private fun LegacyImpact(pv: CreditCorrectionPreview,product: CreditProductState,confirm: Boolean) {
    M13Group {
        M13Label("撤回后")
        M13ChangeRow("待还合计",creditMoney(pv.debtBeforeCents),creditMoney(pv.debtAfterCents))
        M13ChangeRow("未出账",creditMoney(pv.unbilledBeforeCents),creditMoney(pv.unbilledAfterCents))
        if (pv.deltaBeforeCents != pv.deltaAfterCents || confirm)
            M13ChangeRow("待核差额",M5Format.signedMoney(pv.deltaBeforeCents),M5Format.signedMoney(pv.deltaAfterCents))
        if (pv.cashDeltaCents == 0L) M13Fact("实际现金",creditMoney(pv.cashBeforeCents) + " · 不变",first = true)
        else M13ChangeRow("实际现金",creditMoney(pv.cashBeforeCents),creditMoney(pv.cashAfterCents))
    }
    var expanded by remember { mutableStateOf(false) }
    M13Disclosure("完整对比",expanded,{ expanded = !expanded }) {
        m6FixPreviewRows(product,pv).forEachIndexed { i,entry -> M13Fact(entry.first,entry.second,first = i == 0) }
    }
}
