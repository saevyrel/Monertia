package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.m13Paper
import com.monertia.app.data.*
import androidx.compose.ui.text.input.KeyboardType
import com.monertia.app.ui.m5.QuickAddRequest
import com.monertia.app.data.backup.*
import com.monertia.app.ui.m5.*

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.TxDetailView
import com.monertia.app.data.m5RefundableCents
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5EmptyState
import com.monertia.app.ui.m5.M5Evidence
import com.monertia.app.ui.m5.M5FlatCard
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5IconButton
import com.monertia.app.ui.m5.M5Input
import com.monertia.app.ui.m5.M5KV
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SelectField
import com.monertia.app.ui.m5.M5Tag
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5CatStyle
import com.monertia.app.ui.m5.m5SourceLabel
import com.monertia.app.ui.m5.m5TypeLabel
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.PostingRole
import com.monertia.core.model.TxSource
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import com.monertia.app.data.setNecessary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun M5DetailScreen(txId: Long, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    var detail by remember { mutableStateOf<TxDetailView?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var sheetMode by remember { mutableStateOf<String?>(null) }
    var refundable by remember { mutableLongStateOf(0L) }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(txId, state.loadedAt, tick) {
        loading = true
        loadError = null
        runCatching { repo.txDetail(txId) }
            .onSuccess { d ->
                detail = d
                if (d == null) loadError = "交易不存在或已删除"
            }
            .onFailure { loadError = it.message ?: "读取交易失败" }
        refundable = runCatching { repo.m5RefundableCents(txId) }.getOrDefault(0L)
        loading = false
    }

    // Sheet launcher: called from effects, never during composition.
    LaunchedEffect(sheetMode, detail) {
        val mode = sheetMode ?: return@LaunchedEffect
        val d = detail ?: run { sheetMode = null; return@LaunchedEffect }
        sheetMode = null
        when (mode) {
            "refund" -> ui.sheet.showForm("记录退款") { close ->
                RefundSheet(d, refundable, repo, scope, ui, close) { tick++ }
            }
            "reverse" -> ui.sheet.showForm(if (d.tx.type == TxType.REPAYMENT) "仅撤销还款" else "撤销记录") { close ->
                ReverseSheet(d, repo, scope, ui, close) { tick++ }
            }
            "repayReplace" -> ui.sheet.showForm("撤销并重记") { close ->
                RepayReplaceSheet(d, state, repo, scope, ui, close) { tick++ }
            }
            "more" -> ui.sheet.show("更多") { close ->
                MoreSheet(d, close)
            }
        }
    }

    Column(Modifier.fillMaxSize().background(c.bg).navigationBarsPadding()) {
        // fixed top bar (stays visible while content scrolls)
        M5FixedTopBar(
            title = "交易详情", onBack = { ui.back() },
            action = { M13TitleAction("more","更多") { sheetMode = "more" } }
        )

        val d = detail
        when {
            loading && d == null -> Column(Modifier.fillMaxSize().padding(24.dp)) {
                Text("正在读取交易…", color = c.muted, fontSize = 13.sp)
            }
            d == null -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                M5EmptyState("warning", "交易不可用", sub = loadError ?: "交易不存在或已删除", modifier = Modifier.padding(top = 40.dp))
                M5Button("返回账本", onClick = { ui.back() }, kind = M5ButtonKind.SECONDARY, modifier = Modifier.padding(horizontal = 24.dp))
            }
            else -> Column(Modifier.fillMaxSize()) {
                val tx = d.tx
                val reversed = tx.status == TxStatus.REVERSED
                // M6.1：撤销还款 = 原还款保留（POSTED）+ 反向交易（reversalOfTxId 指向原还款）。
                val isReversal = tx.reversalOfTxId != null
                // 原还款虽仍为 POSTED，但已被反向交易冲销（d.reversedBy 来自仓库查询）。
                val originalReversedByReversal = tx.reversalOfTxId == null && d.reversedBy != null
                val originalReversed = reversed || originalReversedByReversal
                val actionAllowed = !reversed && !originalReversedByReversal && !isReversal
                val expense = tx.type == TxType.EXPENSE_CASH || tx.type == TxType.EXPENSE_CREDIT
                val refund = tx.type == TxType.REFUND_CASH || tx.type == TxType.REFUND_CREDIT
                val repayment = tx.type == TxType.REPAYMENT
                val necessary = tx.id in state.preferences.necessary
                var marking by remember(txId) { mutableStateOf(false) }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp,8.dp)) {
                    TxTicket(d)
                    TxInsight(d,state,ui)
                    TxFacts(d)
                    if (actionAllowed && !refund) {
                        Spacer(Modifier.height(14.dp))
                        M13Group {
                            if (expense) {
                                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                    @Composable fun action(label: String, help: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
                                        val actShape = RoundedCornerShape(12.dp)
                                        Column(modifier.heightIn(min=70.dp).clip(actShape).m5Pressable(enabled, shape = actShape, onClick=onClick)
                                            .padding(8.dp,12.dp),verticalArrangement=Arrangement.Center) {
                                            Text(label,color=if (enabled) c.brand else c.sub,fontSize=15.sp,
                                                lineHeight=21.sp,fontWeight=FontWeight.Bold)
                                            Text(help,color=c.sub,fontSize=12.5.sp,lineHeight=18.sp,
                                                modifier=Modifier.padding(top=3.dp))
                                        }
                                    }
                                    action("记录退款","可退 " + M5Format.yuan(refundable),
                                        Modifier.weight(1f),refundable > 0 && !loading) { sheetMode = "refund" }
                                    Box(Modifier.width(1.dp).height(40.dp).background(c.line))
                                    action(if (necessary) "取消必要支出" else "标为必要支出",
                                        if (tx.historicalOnly) "历史记录" else "不改变现金",
                                        Modifier.weight(1f),!marking && !loading) {
                                        marking = true
                                        scope.launch {
                                            try {
                                                repo.setNecessary(tx.id,!necessary)
                                                ui.toast(if (necessary) "已取消必要支出" else "已标为必要支出")
                                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                            catch (e: Exception) { ui.toast(e.message ?: "无法修改标记") }
                                            finally { marking = false }
                                        }
                                    }
                                }
                                M5Divider()
                            }
                            val fixedId = d.fixedPaymentId
                            if (fixedId != null) {
                                val row = state.fixedCosts.firstOrNull { it.id == fixedId }
                                val latest = row?.paidTxId == tx.id && row.cycleId == state.cycle?.id &&
                                    row.status.name !in setOf("CANCELLED", "CARRIED")
                                M13TaskRow(if (latest) "核对或撤销固定支付" else "查看固定支出", row?.name.orEmpty(),
                                    first = true, enabled = !loading) { showFixed(fixedId, repo, scope, ui) }
                            } else {
                                val revShape = RoundedCornerShape(12.dp)
                                Box(Modifier.fillMaxWidth().heightIn(min=50.dp).clip(revShape).m5Pressable(!loading, shape = revShape) { sheetMode = "reverse" },
                                    contentAlignment=Alignment.Center) {
                                    Text(if (repayment) "仅撤销还款" else "撤销交易",color=c.danger,fontSize=15.sp)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    M13Group {
                        M13Fact("记账依据",first=true) {
                            ui.sheet.showPage("记账依据") {
                                TransactionEvidence(d)
                            }
                        }
                        M13Fact("修订记录",if (d.revisions.isEmpty()) "" else "${d.revisions.size} 次") {
                            ui.sheet.showPage("修订记录") {
                                TxTicket(d)
                                Spacer(Modifier.height(12.dp))
                                TxFacts(d)
                    // revisions
                    Column(Modifier.padding(vertical = 14.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("修改历史", color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            if (d.revisions.isNotEmpty()) M5Tag("${d.revisions.size} 次", color = c.accent, background = c.softSurface)
                        }
                        if (d.revisions.isEmpty()) {
                            Text("暂无修改记录", color = c.muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 8.dp))
                        } else {
                            d.revisions.sortedByDescending { it.at }.forEach { rev ->
                                Column(Modifier.fillMaxWidth().padding(top = 9.dp).clip(RoundedCornerShape(13.dp)).background(c.softSurface).padding(13.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            when {
                                                rev.kind == "METADATA" -> "展示信息已修改"
                                                rev.changes.any { it.contains("金额") } -> "金额或账户已修改"
                                                rev.reason.contains("撤销") || rev.reason.contains("删除") -> "已撤销记录"
                                                else -> "记录已修订"
                                            },
                                            color = c.ink, fontSize = 12.5.sp, fontWeight = FontWeight.Bold
                                        )
                                        Text(M5Format.dateTimeShort(rev.at), color = c.muted, fontSize = 10.5.sp)
                                    }
                                    if (rev.reason.isNotBlank()) Text(rev.reason, color = c.sub, fontSize = 11.5.sp, modifier = Modifier.padding(top = 3.dp))
                                    rev.changes.forEach { ch -> Text("· $ch", color = c.sub, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 3.dp)) }
                                }
                            }
                        }
                    }

                            }
                        }
                        if (d.related.isNotEmpty()) M13Fact("关联记录","${d.related.size} 条") { sheetMode="more" }
                        M13Fact("查看账本") { ui.switchTab(1) }
                    }
                    Spacer(Modifier.height(16.dp))
                }
                if (actionAllowed) M13Footer {
                    when {
                        repayment -> M13FooterAction("撤销并重记",!loading) { sheetMode = "repayReplace" }
                        refund -> M13FooterAction("撤销退款",!loading,outlined=true) { sheetMode = "reverse" }
                        else -> M13FooterAction("修改记录",!loading) { ui.openQuickAdd(QuickAddRequest(editTxId = txId)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RefundSheet(d: TxDetailView, refundable: Long, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit, onDone: () -> Unit) {
    val c = LocalM5Colors.current
    val tx = d.tx
    var amountText by remember { mutableStateOf(com.monertia.core.model.Money.formatPlain(refundable)) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    TxTask(d,error,footer={
        M5Button("确认退款", onClick = {
            if (busy) return@M5Button
            val cents = M5Format.parseYuan(amountText)
            if (cents == null || cents <= 0) { error = "请输入大于 0 的退款金额"; return@M5Button }
            if (cents > refundable) { error = "退款金额不能超过可退金额 ${M5Format.yuan(refundable)}"; return@M5Button }
            busy = true
            scope.launch {
                runCatching { repo.refundTransaction(tx.id, cents) }
                    .onSuccess {
                        busy = false
                        ui.toast("已记录退款 ${M5Format.yuan(cents)}")
                        close()
                        onDone()
                    }
                    .onFailure { error = it.message ?: "退款失败，请重试"; busy = false }
            }
        }, enabled = !busy, loading = busy, modifier=Modifier.heightIn(min=52.dp))
    }) {
        M13Group {
            M13Fact("可退",M5Format.yuan(refundable),first=true)
            M5Input(amountText, { amountText = it.filter { ch -> ch.isDigit() || ch == '.' }.take(12); error = null },
                label = "退款金额", keyboardType = KeyboardType.Decimal)
            val amount = M5Format.parseYuan(amountText)
            M13Fact("剩余可退",if (amount != null && amount in 0..refundable) M5Format.yuan(refundable-amount) else "—",first=true)
            Text(if (tx.type == TxType.EXPENSE_CREDIT) "退回 " + d.primaryName + "，按账单和期次重新分配"
                else "退回原付款账户 " + d.primaryName + "，同步恢复关联预留",color=c.sub,fontSize=13.sp,
                lineHeight=19.sp,modifier=Modifier.padding(bottom=14.dp))
        }
        M5Link("取消",close,icon=null)
    }
}

@Composable
internal fun ReverseSheet(d: TxDetailView, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit, onDone: () -> Unit) {
    val c = LocalM5Colors.current
    val tx = d.tx
    val isRepay = tx.type == TxType.REPAYMENT
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    TxTask(d,error,footer={
        M5Button(if (isRepay) "确认仅撤销还款" else "确认撤销", onClick = {
            if (busy) return@M5Button
            busy = true
            scope.launch {
                runCatching {
                    if (isRepay) repo.reverseRepayment(tx.id, "用户在交易详情撤销还款")
                    else repo.deleteTransaction(tx.id, "用户在交易详情撤销")
                }.onSuccess {
                    busy = false
                    ui.toast(if (isRepay) "已撤销还款，信用义务已回退" else "已撤销记录，原记录保留可查")
                    close()
                    onDone()
                }.onFailure { error = it.message ?: "撤销失败"; busy = false }
            }
        }, kind = M5ButtonKind.PRIMARY, modifier=Modifier.heightIn(min=52.dp), destructive=true, enabled = !busy, loading = busy)
    }) {
        TxFacts(d)
        M13Group {
            Text(when {
                isRepay -> "退回原付款账户，重算待还金额。已使用的溢缴可能阻止撤销。"
                tx.type == TxType.REFUND_CREDIT -> "撤销后恢复原消费可退金额。已使用的溢缴可能阻止撤销。"
                tx.type == TxType.EXPENSE_CREDIT -> "已出账、已分期或已使用溢缴的消费需在信用管理中核对。"
                tx.type == TxType.EXPENSE_CASH && d.related.any { it.contains("固定") || it.contains("应急") } ->
                    "关联固定支出或应急金，请到计划核对。"
                else -> "原记录会保留。撤销后，余额与预算将重新计算。"
            }, color=c.sub,fontSize=13.sp,lineHeight=20.sp,modifier=Modifier.padding(vertical=14.dp))
            M13Fact("再想想",first=true) { if (!busy) close() }
        }
    }
}

@Composable
internal fun RepayReplaceSheet(
    d: TxDetailView, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit, onDone: () -> Unit
) {
    val c = LocalM5Colors.current
    val tx = d.tx
    val productId = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
    val oldCashId = tx.postings.firstOrNull { it.role == PostingRole.CASH_LEG }?.accountId
    val cashAccounts = state.accountViews.filter { it.kind.name == "CASH" && !it.archived }
    val defaultCashId = oldCashId?.takeIf { id -> cashAccounts.any { it.id == id } }
    var amountText by remember { mutableStateOf(java.math.BigDecimal.valueOf(tx.amountCents, 2).toPlainString()) }
    var cashId by remember { mutableStateOf(defaultCashId) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val product = state.credit?.products?.firstOrNull { it.accountId == productId }
    val oldCashName = state.accounts.firstOrNull { it.id == oldCashId }?.name ?: "—"
    val selectedCash = cashAccounts.firstOrNull { it.id == cashId }
    // V3.2 §6.2：新付款账户可用 = 当前余额 + 原还款退回（仅当新账户与原还款账户相同）。
    val refundBack = if (cashId != null && cashId == oldCashId) tx.amountCents else 0L
    val available = selectedCash?.let { runCatching { Math.addExact(it.balanceCents, refundBack) }.getOrNull() }
    val cents = quickAmount(amountText)
    val issue = when {
        productId == null || product == null -> "原还款对应的信用产品不可用"
        selectedCash == null -> "请选择付款账户"
        available == null -> "账户余额超出范围"
        cents == null -> "请输入大于 0 的新还款金额"
        cents > available -> "付款账户余额不足，可用 ${M5Format.signedMoney(available)}"
        else -> error
    }
    M13Form("确认撤销并重记", {
        if (!busy && cents != null && productId != null && product != null && selectedCash != null && available != null && cents <= available) {
            busy = true
            error = null
            scope.launch {
                runCatching {
                    repo.reverseAndRebookRepayment(oldTxId = tx.id, productId = productId, cashAccountId = selectedCash.id,
                        newCents = cents, occurredAt = System.currentTimeMillis(), reviewed = RepaymentReview(product, selectedCash))
                }.onSuccess { newId ->
                    busy = false
                    close()
                    ui.toast("已重记还款 ${M5Format.yuan(cents)}")
                    onDone()
                    ui.go(M5Route.TxDetail(newId))
                }.onFailure { error = it.message ?: "撤销并重记失败"; busy = false }
            }
        }
    }, enabled = cents != null && available != null && cents <= available && productId != null && product != null,
        busy = busy, error = issue, destructive = true) {
        TxTicket(d)
        M13Fields {
            M5Input(amountText, { amountText = it; error = null }, "新还款金额", leading = "¥",
                keyboardType = KeyboardType.Decimal, modifier = Modifier.fillMaxWidth(), enabled = !busy)
            M13PickerRow("bank", "付款账户", selectedCash?.name ?: "请选择",
                cashAccounts.map { it.id.toString() to (it.name + " · " + M5Format.signedMoney(it.balanceCents)) },
                cashId?.toString(), !busy) { cashId = it.toLongOrNull(); error = null }
            M5Divider()
            if (available != null) M13Fact("本次可用", M5Format.signedMoney(available), first = true)
            if (cents != null && cents != tx.amountCents) M13Fact("还款差额", M5Format.signedMoney(cents - tx.amountCents))
            if (available != null && cents != null && cents <= available) {
                M13ChangeRow("付款账户", M5Format.signedMoney(selectedCash.balanceCents), M5Format.signedMoney(available - cents))
            }
            if (cashId != oldCashId) M13Hint("原还款将退回 $oldCashName。")
            M13Hint("新还款按到期顺序自动分配。撤销与重记同时生效。")
            M13Fact("取消", onClick = close)
        }
    }
}

@Composable
private fun MoreSheet(d: TxDetailView, close: () -> Unit) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxWidth()) {
        M5KV("记录编号", "#${d.tx.id}")
        M5KV("创建时间", M5Format.dateTimeFull(d.tx.createdAt))
        if (d.tx.editedAt != null) M5KV("最近修改", M5Format.dateTimeFull(d.tx.editedAt!!))
        if (d.sources.isNotEmpty()) M5KV("来源记录", "${d.sources.size} 条")
        if (d.pendingSourceId != null) M5KV("关联待确认", "#${d.pendingSourceId}")
        if (d.related.isNotEmpty()) {
            Text("关联信息", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            d.related.forEach { r -> Text("· $r", color = c.sub, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp)) }
        } else {
            Text("这笔记录暂无更多关联信息。", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        }
        Spacer(Modifier.height(12.dp))
        M5Button("关闭", onClick = close, kind = M5ButtonKind.SECONDARY)
    }
}

@Composable
internal fun TransactionEvidence(d: TxDetailView) {
    val tx = d.tx
    val c = LocalM5Colors.current
    TxTicket(d)
    val primaryName = d.primaryName
    Column(Modifier.padding(vertical = 14.dp)) {
        Text("记账依据", color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        when (tx.source) {
            TxSource.AUTO -> {
                M5Evidence("note", "自动记账", "由支付通知与扣款账户证据生成。结构化记录保留在本机")
                M5Evidence("credit", "付款账户已匹配", "$primaryName · ${M5Format.yuan(tx.amountCents)}" + if (tx.channel?.isNotBlank() == true) " · ${tx.channel}" else "")
            }
            TxSource.IMPORT -> M5Evidence("file", "账单导入", "由导入的账单文件生成" + if (tx.historicalOnly) "。历史记录只入账本，不计入当前余额/预算/信用义务" else "")
            TxSource.PENDING_CONFIRM -> M5Evidence("inbox", "待确认入账", "由待确认记录经你确认后生成。确认前不影响额度")
            else -> M5Evidence("edit", "手动记账", "由你手动记录。记录保留在本机")
        }
        if (tx.historicalOnly) {
            M5Evidence("info", "历史记录", "只进入账本用于回顾，不计入当前余额、预算、跑道或信用义务")
        }
        val raw = d.originalNotificationText
        if (!raw.isNullOrBlank()) {
            Column(Modifier.fillMaxWidth().padding(top = 9.dp).clip(RoundedCornerShape(13.dp)).background(c.softSurface).padding(13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M5Icon("note", tint = c.accent, size = 17.dp)
                    Text("通知原文（保留期内）", color = c.ink, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    M5Tag("仅存本机", color = c.muted, background = c.surface)
                }
                Text(raw, color = c.sub, fontSize = 11.5.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 6.dp))
                Text("原文默认保留 7 天用于核对。之后只保留结构化记录。", color = c.muted, fontSize = 10.5.sp, lineHeight = 15.sp, modifier = Modifier.padding(top = 5.dp))
            }
        }
        if (d.sources.isNotEmpty() && tx.source == TxSource.AUTO) {
            Text("来源记录 ${d.sources.size} 条。匹配置信度 ${d.sources.firstOrNull()?.matchConfidence ?: "—"}%", color = c.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
