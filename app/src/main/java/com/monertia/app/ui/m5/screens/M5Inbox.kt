package com.monertia.app.ui.m5.screens

import com.monertia.app.ui.m5.M13Panel
import com.monertia.app.ui.m5.M13Style
import androidx.compose.runtime.saveable.rememberSaveable
import com.monertia.app.data.*
import com.monertia.app.data.backup.*
import com.monertia.app.ui.m5.*

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.AccountView
import com.monertia.app.data.DashboardState
import com.monertia.app.data.LedgerFilter
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.PENDING_CLEARED_OPEN_TITLE
import com.monertia.app.data.PendingConfirmRequest
import com.monertia.app.data.PendingView
import com.monertia.app.data.TxListItem
import com.monertia.app.data.CreditDiscoveryConfirmRequest
import com.monertia.app.data.confirmFundingReclass
import com.monertia.app.data.ledgerPage
import com.monertia.app.data.reopenPending
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Card
import com.monertia.app.ui.m5.M5Chip
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5EmptyState
import com.monertia.app.ui.m5.M5Evidence
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5IconButton
import com.monertia.app.ui.m5.M5Input
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.QuickAddRequest
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.M5SettingRow
import com.monertia.app.ui.m5.M5Tag
import com.monertia.app.ui.m5.M5TxRow
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import com.monertia.core.model.TxSource
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import com.monertia.core.notification.WechatTransfer
import com.monertia.core.notification.wechatTransfer
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.CreditPendingMeta
import com.monertia.core.notification.CreditPendingScene
import com.monertia.core.notification.creditProductHintFromNote
import com.monertia.core.notification.creditSourceSummary
import com.monertia.core.notification.PendingClassification
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import com.monertia.core.notification.TxKindHint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// ------------------------------------------------------------------ shared child-page helpers
// m5-data-owned helpers (prefixed to avoid collisions with other screen files in this package).

/** Child page top bar: unified with [M5FixedTopBar] (44dp back target, 22sp title, optional trailing action); no bottom nav. */
@Composable
internal fun M5DataTopBar(
    title: String,
    onBack: () -> Unit,
    action: (@Composable () -> Unit)? = null
) {
    M5FixedTopBar(
        title = title, onBack = onBack,
        action = action?.let { a -> { a() } }
    )
}

/** Scrollable child page container with top bar; callers add content padding. */
@Composable
internal fun M5DataChildPage(
    title: String,
    onBack: () -> Unit,
    action: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val c = LocalM5Colors.current
    Column(Modifier.fillMaxSize().background(c.bg).navigationBarsPadding()) {
        M5DataTopBar(title = title, onBack = onBack, action = action)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = M13Style.gutter).padding(bottom = 36.dp)) {
            content()
        }
        footer?.invoke()
    }
}

// ------------------------------------------------------------------ pending helpers

internal fun plainYuan(cents: Long): String {
    val abs = kotlin.math.abs(cents)
    val whole = abs / 100
    val frac = (abs % 100).toString().padStart(2, '0')
    val sign = if (cents < 0) "-" else ""
    return "$sign$whole.$frac"
}

private fun PendingView.isSentTransfer() = kind == PendingKind.WECHAT_TRANSFER_PENDING &&
    wechatTransfer(sourcePackage, title, text) == WechatTransfer.SENT

private fun pendingDesc(p: PendingView): String {
    if (p.isSentTransfer() && p.status != PendingStatus.WAITING_FOR_CLAIM) {
        return "微信转出 · 请核对用途，转给自己的账户可选内部转账"
    }
    if (isRefundPending(p)) return "退款需要关联原消费"
    return when (p.kind) {
        PendingKind.WECHAT_TRANSFER_PENDING, PendingKind.WECHAT_RED_PACKET -> "微信转账/红包提示不等于已到账，先确认到账"
        PendingKind.AMOUNT_MISSING_PAYMENT -> "识别到支付通知，但缺少金额"
        PendingKind.AMOUNT_MISSING_INCOME -> "识别到到账通知，但缺少金额"
        PendingKind.AMBIGUOUS_MATCH -> "识别到支付与扣款通知，归属/性质待你确认"
        PendingKind.SUSPECTED_DUPLICATE -> "这条通知尚未入账。请核对付款记录，确有另一笔再新增，重复提醒可忽略。"
        PendingKind.FUNDING_RECLASS -> "银行证据显示扣款账户可能不同，确认后只改扣款账户"
        PendingKind.SELF_TRANSFER -> "疑似本人银行卡/钱包之间的内部划转（如零钱充值/提现）；确认后记为内部转账，不计入收入/支出"
        PendingKind.CREDIT_PRODUCT_DISCOVERY -> "发现一笔新的信用消费，确认后记入该产品；不推算历史欠款"
        PendingKind.CREDIT_REPAYMENT_PENDING -> "识别到还款成功，请选择要还的信用产品"
        else -> "识别到一条需要你确认的记录"
    }
}

internal fun isRefundPending(p: PendingView): Boolean =
    p.directionHint == DirectionHint.REFUND || p.title.contains("退款") || p.text.contains("退款")

internal fun isSelfTransferPending(p: PendingView): Boolean = p.kind == PendingKind.SELF_TRANSFER

internal fun isCreditDiscoveryPending(p: PendingView): Boolean = p.kind == PendingKind.CREDIT_PRODUCT_DISCOVERY

internal fun creditPendingMeta(p: PendingView): CreditPendingMeta? = CreditPendingMeta.decode(p.note)

/** 待确认是否带“信用消费”语义（自动发现/缺金额信用消费）：确认时按信用消费入账到所选信用账户。 */
internal fun isCreditExpensePending(p: PendingView): Boolean {
    val meta = creditPendingMeta(p)
    val hint = meta?.product ?: creditProductHintFromNote(p.note)
    return hint != null && p.directionHint == DirectionHint.EXPENSE
}

/** Inbox 待确认标签：SELF_TRANSFER 单独标为内部划转；其余保持原标签语义。 */
private fun inboxKindLabel(p: PendingView): String = when {
    isSelfTransferPending(p) -> "内部划转待确认"
    isRefundPending(p) -> "退款待确认"
    p.kind == PendingKind.FUNDING_RECLASS -> "扣款账户待确认"
    p.kind == PendingKind.CREDIT_PRODUCT_DISCOVERY -> "自动发现"
    p.kind == PendingKind.CREDIT_REPAYMENT_PENDING ||
        (creditPendingMeta(p)?.scene == CreditPendingScene.REPAYMENT && p.directionHint == DirectionHint.REPAYMENT) -> "还款待确认"
    creditPendingMeta(p)?.product != null && p.directionHint == DirectionHint.EXPENSE -> "信用消费待确认"
    else -> "支付待确认"
}

internal fun pendingStatusText(status: PendingStatus): String = when (status) {
    PendingStatus.DETECTED -> "刚发现"
    PendingStatus.WAITING_FOR_CLAIM -> "待到账确认"
    PendingStatus.WAITING_FOR_AMOUNT -> "待补金额"
    PendingStatus.WAITING_FOR_CLASSIFICATION -> "待选用途"
    PendingStatus.READY_TO_CONFIRM -> "待确认入账"
    PendingStatus.CONFIRMED -> "已入账"
    PendingStatus.DISMISSED -> "已忽略"
    PendingStatus.EXPIRED -> "已过期"
}

private fun sourceAppLabel(pkg: String): String = when {
    pkg.contains("tencent.mm") -> "微信支付"
    pkg.contains("alipay", ignoreCase = true) -> "支付宝"
    pkg.contains("sms", ignoreCase = true) || pkg.contains("mms", ignoreCase = true) -> "短信"
    pkg.contains("unionpay", ignoreCase = true) -> "云闪付"
    listOf("icbc", "bank", "cmb", "ccb", "abchina", "boc", "psbc", "spdb", "citic", "cib", "cebbank", "cmbc")
        .any { pkg.contains(it, ignoreCase = true) } -> "银行通知"
    pkg.isBlank() -> "系统通知"
    else -> "通知"
}

private fun pendingHeading(p: PendingView): String {
    val meta = creditPendingMeta(p)
    if (meta?.scene == CreditPendingScene.DISCOVERY && !meta.product.isNullOrBlank()) return meta.product!!
    if (meta?.scene == CreditPendingScene.REPAYMENT && !meta.product.isNullOrBlank()) return "${meta.product}还款"
    p.counterparty?.takeIf { it.isNotBlank() }?.let { return it }
    if (p.isSentTransfer()) return "微信转出"
    if (p.kind == PendingKind.WECHAT_RED_PACKET) return "微信红包"
    if (p.kind == PendingKind.WECHAT_TRANSFER_PENDING) return "微信收款"
    if (isRefundPending(p) && p.title in setOf("微信支付", "支付宝")) return "${p.title}退款"
    return when {
        p.title == PENDING_CLEARED_OPEN_TITLE || (p.title.isBlank() && p.text.isBlank()) -> "待处理记录（原文已清理）"
        p.title.isNotBlank() -> p.title
        p.text.isNotBlank() -> p.text.take(24)
        else -> "待确认交易"
    }
}

// ------------------------------------------------------------------ 收件箱

@Composable
fun M5InboxScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui
) {
    val c = LocalM5Colors.current
    val today = remember { M5Format.epochDay() }
    val pending = state.pending
    val autoPosted = state.recentTransactions.filter { it.source == TxSource.AUTO.name && it.status != TxStatus.REVERSED }.take(3)
    val closed = setOf(PendingStatus.CONFIRMED, PendingStatus.DISMISSED, PendingStatus.EXPIRED)
    val history = state.pendingHistory.filter { it.status in closed }.sortedByDescending { it.discoveredAt }
    var error by remember { mutableStateOf<String?>(null) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var historyFilter by rememberSaveable { mutableIntStateOf(0) }
    val selected = if (showHistory) historyFilter else filter
    val all = if (showHistory) history else pending
    val rows = all.filter { selected == 0 || it.inboxKind().group == selected }
    val savedList = androidx.compose.foundation.lazy.rememberLazyListState()
    val savedHistory = androidx.compose.foundation.lazy.rememberLazyListState()
    val list = if (showHistory) savedHistory else savedList
    fun openReview(p: PendingView) { ui.go(M5Route.InboxItem(p.id)) }
    M5DataOnResume { scope.launch { runCatching { repo.refresh() } } }
    androidx.activity.compose.BackHandler(showHistory && ui.sheet.title==null) { showHistory=false }
    Column(Modifier.fillMaxSize().background(c.bg)) {
        M5FixedTopBar(if (showHistory) "处理历史" else "收件箱",{
            if (showHistory) showHistory=false else ui.back()
        })
        Row(Modifier.fillMaxWidth().heightIn(min=58.dp).padding(horizontal=22.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text((if (showHistory) "已处理 " else "待核对 ") + all.size,Modifier.weight(1f),
                color=c.ink,fontSize=20.sp,fontWeight=FontWeight.Bold)
            M5Link(if (showHistory) "返回收件箱" else "处理历史",{ error=null;showHistory=!showHistory })
        }
        M13Segments(listOf("全部","支付","转账","信用"),selected,Modifier.padding(18.dp,12.dp)) {
            if (showHistory) historyFilter=it else filter=it
            scope.launch { list.scrollToItem(0) }
        }
        LazyColumn(Modifier.weight(1f),state=list,contentPadding=PaddingValues(18.dp,2.dp)) {
            error?.let { item { M5Banner(it,kind=M5BannerKind.ERROR) } }
            if (rows.isEmpty()) item {
                M13Group {
                    Text(if (showHistory) "暂无处理记录" else if (pending.isEmpty()) "没有待核对的交易" else "这类提醒已处理完",
                        Modifier.padding(10.dp,20.dp),color=c.sub,fontSize=14.sp)
                }
            }
            itemsIndexed(rows,key={ _,p -> p.id }) { i,p ->
                val top=if (i==0) 22.dp else 0.dp
                val bottom=if (i==rows.lastIndex) 22.dp else 0.dp
                val shape=RoundedCornerShape(top,top,bottom,bottom)
                Column(Modifier.fillMaxWidth().clip(shape).background(c.surface).padding(horizontal=14.dp)) {
                    if (showHistory) {
                        if (i>0) M5Divider()
                        HistoryRow(p,today,{ ui.go(M5Route.TxDetail(it)) }) {
                            scope.launch {
                                runCatching { repo.reopenPending(p.id) }
                                    .onSuccess { error=null;showHistory=false;filter=0;ui.toast("已放回收件箱") }
                                    .onFailure { error=it.message ?: "重新处理失败" }
                            }
                        }
                    } else {
                        val kind=p.inboxKind()
                        val amount=p.amountCents?.let { M5Format.yuan(it) } ?: "待补金额"
                        M13Row(kind.icon,pendingHeading(p),p.inboxNote(),amount,kind.tone,first=i==0, minHeight=64.dp,
                            tailColor=if (p.amountCents==null) c.warning else c.ink,extent=37.dp,shape=shape) { openReview(p) }
                    }
                }
            }
            if (showHistory) {
                val recent=rows.firstOrNull { isCreditDiscoveryPending(it) && it.status==PendingStatus.CONFIRMED &&
                    creditPendingMeta(it)?.undone!=true }
                if (recent!=null) item {
                    M13Section("最近关联的信用产品")
                    ConfirmedDiscoveryCard(recent,repo,scope,ui,{ ui.switchTab(1) },{ ui.go(M5Route.TxDetail(it)) })
                }
                item {
                    M13Group(Modifier.padding(vertical=13.dp)) {
                        M13Row("transfer","误记收支改转账","账本 · 账务纠正",tone=M13Tone.Mint,first=true) { ui.switchTab(1) }
                    }
                }
            } else {
                item {
                    M13Group(Modifier.padding(top=14.dp)) {
                        M13Row("bell","扫描通知栏找漏记",tone=M13Tone.Blue,first=true) { ui.go(M5Route.RecoverNotifications) }
                        M13Row("edit","手动补录",tone=M13Tone.Mint) { ui.openQuickAdd(QuickAddRequest()) }
                        M13Row("download","导入账单",tone=M13Tone.Violet) { ui.go(M5Route.Import) }
                        M13Row("auto","自动记账","来源与授权",tone=M13Tone.Blue) { ui.go(M5Route.Capture) }
                    }
                }
                item {
                    M13Section("最近自动入账") { M5Link("全部",{ ui.switchTab(1) }) }
                    M13Group {
                        if (autoPosted.isEmpty()) Text("暂无自动入账",Modifier.padding(14.dp),color=c.sub,fontSize=13.sp)
                        autoPosted.forEach { item ->
                            M5TxRow(item,"",{ ui.go(M5Route.TxDetail(item.id)) },todayEpochDay=today)
                        }
                    }
                    if (state.reminderMinimumCents>0) StatNote("提醒起点 " + M5Format.yuan(state.reminderMinimumCents) +
                        "，小额交易仍在这里保留。")
                    StatNote("通知原文默认保留 7 天，记账依据与交易记录继续保留。")
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        if (!showHistory) M13Footer {
            if (rows.isNotEmpty()) M13FooterAction("核对第一条") { openReview(rows.first()) }
            else M13FooterAction("查看账本") { ui.switchTab(1) }
        } else Spacer(Modifier.navigationBarsPadding())
    }
}

private enum class InboxKind(val title:String,val group:Int,val icon:String,val tone:M13Tone) {
    PAYMENT("核对收付",1,"wallet",M13Tone.Mint),
    REFUND("退款配对",1,"refund",M13Tone.Mint),
    FUNDING("扣款账户",1,"bank",M13Tone.Mint),
    CLAIM("确认收款",2,"salary",M13Tone.Blue),
    SENT("核对转出",2,"wallet",M13Tone.Blue),
    SELF("本人转账",2,"transfer",M13Tone.Blue),
    TRANSFER("核对收付",2,"transfer",M13Tone.Blue),
    CREDIT("选择信用账户",3,"credit",M13Tone.Violet),
    DISCOVERY("信用发现",3,"layers",M13Tone.Violet)
}

private fun PendingView.inboxKind() = when {
    isCreditDiscoveryPending(this) -> InboxKind.DISCOVERY
    isSelfTransferPending(this) -> InboxKind.SELF
    isRefundPending(this) -> InboxKind.REFUND
    kind==PendingKind.FUNDING_RECLASS -> InboxKind.FUNDING
    status==PendingStatus.WAITING_FOR_CLAIM -> InboxKind.CLAIM
    isSentTransfer() -> InboxKind.SENT
    kind==PendingKind.CREDIT_REPAYMENT_PENDING || isCreditExpensePending(this) ||
        creditPendingMeta(this)?.scene==CreditPendingScene.REPAYMENT -> InboxKind.CREDIT
    kind in setOf(PendingKind.WECHAT_TRANSFER_PENDING,PendingKind.WECHAT_RED_PACKET) -> InboxKind.TRANSFER
    else -> InboxKind.PAYMENT
}

private fun PendingView.inboxNote() = when {
    kind==PendingKind.SUSPECTED_DUPLICATE -> "支付提醒 · 疑似重复"
    status==PendingStatus.WAITING_FOR_CLAIM -> "到账待确认"
    isSentTransfer() -> "转出待核对"
    isCreditDiscoveryPending(this) -> "产品待识别"
    isSelfTransferPending(this) -> if (evidenceCount>1) "两端凭证待核对" else "账户间划转"
    amountCents==null -> "金额待补"
    directionHint==DirectionHint.INCOME -> "收款待核对"
    else -> inboxKindLabel(this)
}

/** A review belongs to a route, so opening a transaction never swaps in another
 * pending item. No notification text or entered amount goes into the saved state. */
internal class InboxSession {
    var event: PendingView? by mutableStateOf(null)
    var editing by mutableStateOf(false)
    var merchant by mutableStateOf("")
    var showMerchant by mutableStateOf(false)
    var amount by mutableStateOf("")
    var cashId by mutableStateOf<Long?>(null)
    var creditId by mutableStateOf<Long?>(null)
    var fromId by mutableStateOf<Long?>(null)
    var toId by mutableStateOf<Long?>(null)
    var purpose by mutableStateOf<PendingClassification?>(null)
    var refundId by mutableStateOf<Long?>(null)
    var productId by mutableStateOf<Long?>(null)
    var existing by mutableStateOf(false)
    var day by mutableStateOf("8")
    var fundingId by mutableStateOf<Long?>(null)

    fun begin(p: PendingView, state: DashboardState) {
        val cash = state.cashOptions()
        val credit = state.creditOptions()
        event = p
        amount = p.amountCents?.let(::plainYuan).orEmpty()
        merchant = p.counterparty.orEmpty()
        editing = false
        purpose = defaultClassification(p)
        cashId = cash.firstOrNull { it.id == p.suggestedAccountId }?.id
            ?: cash.firstOrNull { it.id == state.defaultAccountId }?.id ?: cash.singleOrNull()?.id
        val candidates = (creditPendingMeta(p)?.candidateAccountIds.orEmpty() + listOfNotNull(p.suggestedAccountId)).distinct()
        creditId = credit.singleOrNull { it.id in candidates }?.id
            ?: credit.singleOrNull()?.takeIf { candidates.isEmpty() && p.inboxKind() == InboxKind.CREDIT }?.id
        val recipient = p.counterparty?.takeIf { it.isNotBlank() }
        val wallet = cash.singleOrNull { recipient != null && (it.name == recipient || it.name.contains(recipient) || recipient.contains(it.name)) }
            ?: cash.singleOrNull { correctionIsWalletLike(it) }
        val bank = cash.singleOrNull { it.id != wallet?.id && correctionIsBankLike(it) }
            ?: cash.singleOrNull { it.id != wallet?.id }
        fromId = bank?.id
        toId = wallet?.id ?: cash.singleOrNull { it.id != bank?.id }?.id
        refundId = null
        productId = null
        existing = false
        day = "8"
        fundingId = null
    }
}

private fun DashboardState.options(kind: AccountKind) = accountViews.filter { v ->
    v.kind == kind && !v.archived && accounts.any { it.id == v.id && it.currency == "CNY" }
}
private fun DashboardState.cashOptions() = options(AccountKind.CASH)
private fun DashboardState.creditOptions() = options(AccountKind.CREDIT)

@Composable
internal fun InboxReviewPage(
    id: Long, state: DashboardState, repo: MonertiaRepository, ui: M5Ui, session: InboxSession
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val current = state.pending.firstOrNull { it.id == id }
    val past = state.pendingHistory.firstOrNull { it.id == id }
    val original = session.event
    var error by remember { mutableStateOf<String?>(null) }
    var reopening by remember { mutableStateOf(false) }
    M5DataOnResume { scope.launch { runCatching { repo.refresh() } } }
    LaunchedEffect(current) {
        if (current != null && original == null) session.begin(current, state)
    }
    if (current == null || current != original) {
        val title = if (current == null) "处理记录" else "核对提醒"
        M13TaskFrame(title, ui, ui.back, busy = reopening) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                M13Group {
                    when {
                        current != null && original == null -> M13Fact("正在核对…", first = true)
                        current != null -> M13TaskRow("重新核对", "这条提醒已更新", first = true) { session.begin(current, state) }
                        past == null -> M13Fact("未找到记录 #$id", sub = "请返回查看最新状态", first = true)
                        else -> {
                            val undone = creditPendingMeta(past)?.undone == true
                            M13Fact(pendingHeading(past), if (undone) "已撤销" else pendingStatusText(past.status),
                                M5Format.dateTimeShort(past.occurredAt), first = true)
                            past.resolvedTxId?.let { tx ->
                                M13TaskRow("查看流水 #$tx") { ui.go(M5Route.TxDetail(tx)) }
                            }
                            if (past.status == PendingStatus.DISMISSED || past.status == PendingStatus.EXPIRED) {
                                M13TaskRow("重新处理", enabled = !reopening) {
                                    reopening = true
                                    scope.launch {
                                        runCatching { repo.reopenPending(id) }
                                            .onSuccess { session.event = null; error = null }
                                            .onFailure { error = it.message ?: "重新处理失败" }
                                        reopening = false
                                    }
                                }
                            }
                        }
                    }
                }
                if (past != null && past.status == PendingStatus.CONFIRMED && isCreditDiscoveryPending(past) &&
                    creditPendingMeta(past)?.undone != true) {
                    ConfirmedDiscoveryCard(past, repo, scope, ui, { ui.switchTab(1) }, { ui.go(M5Route.TxDetail(it)) })
                }
                M13FormError(error)
            }
        }
        return
    }
    val close = ui.back
    key(current.id, current.status, session.editing) {
        when {
            session.editing -> PendingConfirmSheetContent(current, state, repo, scope, ui, close, session)
            else -> when (current.inboxKind()) {
                InboxKind.DISCOVERY -> AutoDiscoveryCard(current, state, repo, scope, ui, close, session)
                InboxKind.SELF -> PendingSelfTransferSheetContent(current, repo, scope, ui, close, session)
                InboxKind.REFUND -> PendingRefundSheetContent(current, state, repo, scope, ui, close, session)
                InboxKind.FUNDING -> PendingFundingSheetContent(current, state, repo, scope, ui, close, session)
                InboxKind.CLAIM -> PendingClaimSheetContent(current, state, repo, scope, ui, close, session)
                else -> PendingConfirmSheetContent(current, state, repo, scope, ui, close, session)
            }
        }
    }
}

@Composable
private fun InboxTask(
    p: PendingView, repo: MonertiaRepository, ui: M5Ui, close: () -> Unit, busy: Boolean, error: String?,
    action: String, ready: Boolean, confirm: () -> Unit, dismiss: (() -> Unit)?,
    session: InboxSession, edit: Boolean = false, delayLabel: String = "稍后处理", ignoreLabel: String = "忽略",
    content: @Composable ColumnScope.() -> Unit
) {
    val c = LocalM5Colors.current
    val kind = p.inboxKind()
    var proof by rememberSaveable(p.id) { mutableStateOf(false) }
    val title = if (session.editing) "核对收付" else kind.title
    val returnToTask = { if (session.editing) session.editing = false else close() }
    if (proof) {
        M13TaskFrame("记账依据", ui, { proof = false }) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                M13Group {
                    p.relatedTxId?.let { id -> M13TaskRow("查看原流水 #$id", first = true) { ui.go(M5Route.TxDetail(id)) } }
                    M13Fact("来源", sourceAppLabel(p.sourcePackage), first = p.relatedTxId == null)
                    M13Fact("时间", M5Format.dateTimeShort(p.occurredAt))
                    M13Fact("金额", p.amountCents?.let { M5Format.yuan(it) } ?: "待补")
                    if (p.evidenceCount > 1) M13Fact("合并来源", "${p.evidenceCount} 条")
                }
                M13Hint(pendingDesc(p))
                var expanded by remember { mutableStateOf(false) }
                M13Disclosure("通知与凭证", expanded, { expanded = !expanded }) {
                    SelfTransferEvidenceRows(p, repo, p.amountCents)
                    if (p.note.isNotBlank() && creditPendingMeta(p) == null) M13Hint(p.note)
                }
                M13Group {
                    M13TaskRow("原文清理", first = true) { ui.go(M5Route.Backup) }
                }
            }
        }
        return
    }
    M13TaskFrame(title, ui, returnToTask, busy = busy) {
        M13Form(action, confirm, enabled = ready, busy = busy, error = error) {
            Column(Modifier.fillMaxWidth().m13Ticket(false).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    M13Spot(kind.icon, M13Tone.Neutral, 34.dp)
                    Text(pendingHeading(p), Modifier.weight(1f), color = c.ink, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold)
                    Text(p.inboxNote(), Modifier.widthIn(max = 116.dp), color = c.sub, fontSize = 12.sp, lineHeight = 18.sp)
                }
                M13Amount(p.amountCents?.let { M5Format.yuan(it) } ?: "待补金额", Modifier.fillMaxWidth(), 36f)
            }
            content()
            M13Group {
                M13Row("shield", "查看依据", sourceAppLabel(p.sourcePackage), tone = M13Tone.Mint,
                    first = true, minHeight = 64.dp) { if (!busy) proof = true }
                if (edit) M13TaskRow("改一改", enabled = !busy) {
                    if (session.purpose == PendingClassification.REFUND || isSelfTransferPending(p)) session.purpose = null
                    session.editing = true
                }
                M13TaskRow(delayLabel, enabled = !busy, onClick = close)
                if (dismiss != null) M13TaskRow(ignoreLabel, "可在处理历史中重新处理", enabled = !busy, onClick = dismiss)
            }
        }
    }
}


/**
 * 自动发现确认卡（设计 inbox 页）：展示产品/金额/来源合并说明；设置次月还款日；
 * “添加 {产品}并记账”（新建产品，仅记这一笔）或“关联 {已有产品}并记账”；多相似账户列为候选由用户选择；
 * 可“暂时保留，稍后确认”或“忽略”。确认一次后写入产品映射，后续同产品通知/短信自动复用。
 */
@Composable
private fun AutoDiscoveryCard(
    pending: PendingView,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    session: InboxSession
) {
    val meta = creditPendingMeta(pending)
    val product = meta?.product?.takeIf { it.isNotBlank() } ?: "信用产品"
    val amount = pending.amountCents
    val labels = meta?.sourceLabels.orEmpty()
    val sourceSummary = creditSourceSummary(labels)
    val mergedCount = maxOf(labels.size, meta?.mergedCount ?: 1, pending.evidenceCount)
    val creditAccounts = state.creditOptions()
    val candidateIds = meta?.candidateAccountIds.orEmpty()
    val candidateAccounts = creditAccounts.sortedByDescending { it.id in candidateIds }
    var linkAccountId by session::productId
    var dayText by session::day
    var busy by remember(pending.id) { mutableStateOf(false) }
    var localError by remember(pending.id) { mutableStateOf<String?>(null) }
    val selectedLink = creditAccounts.firstOrNull { it.id == linkAccountId }
    val rule = state.credit?.products?.firstOrNull { it.accountId == selectedLink?.id }?.profile?.repaymentDay
    val needsDay = !session.existing || rule == null

    fun confirm() {
        if (busy) return
        if (amount == null || amount <= 0L) {
            localError = "金额未知，暂时不能记账；请手动补记或忽略这条"
            return
        }
        val day = if (needsDay) dayText.trim().toIntOrNull() else rule
        if (day == null || day !in 1..31) {
            localError = "次月还款日需为 1–31 的整数"
            return
        }
        busy = true
        localError = null
        scope.launch {
            runCatching {
                repo.confirmCreditDiscovery(
                    pending.id,
                    CreditDiscoveryConfirmRequest(repaymentDay = day, linkAccountId = linkAccountId)
                )
            }.onSuccess { res ->
                busy = false
                close()
                if (res.linkedExisting || repo.dashboard.value.allowsReminder(amount)) ui.toast(
                    if (res.linkedExisting) "已关联到已有记录，未重复记账"
                    else "已记入${res.productName}消费 ${amount.let { M5Format.yuan(it) }}，计入今天"
                )
            }.onFailure { e ->
                busy = false
                localError = e.message ?: "确认失败，请重试；当前账本未改变"
            }
        }
    }

    fun dismiss() {
        if (busy) return
        busy = true
        localError = null
        scope.launch {
            runCatching { repo.dismissPending(pending.id) }
                .onSuccess { busy = false; close(); ui.toast("已忽略，不会记账") }
                .onFailure { e -> busy = false; localError = e.message ?: "忽略失败，请重试" }
        }
    }

    var existing by session::existing
    val issue = when {
        amount == null || amount <= 0 -> "请核实金额后手动补记"
        existing && selectedLink == null -> "请选择已有信用产品"
        needsDay && dayText.toIntOrNull() !in 1..31 -> "还款日为 1 至 31 日"
        !existing && creditAccounts.any { it.name.trim() == product } -> "已有同名产品，请选择关联现有"
        else -> null
    }
    InboxTask(pending, repo, ui, close, busy, localError ?: issue,
        if (existing) "关联并记账" else "添加产品并记账", issue == null, ::confirm, ::dismiss, session) {
        if (candidateAccounts.isNotEmpty()) M13Segments(listOf("关联现有","添加产品"), if (existing) 0 else 1, enabled = !busy) {
            existing = it == 0
            if (!existing) linkAccountId = null
            localError = null
        }
        M13Fields {
            if (existing) {
                AccountField("信用产品", candidateAccounts, linkAccountId, !busy) { linkAccountId = it; localError = null }
            } else M13Fact("产品名称", product, first = true)
            M5Divider()
            if (needsDay) M5Input(dayText, { v -> dayText = v.filter { it.isDigit() }.take(2); localError = null },
                label = "次月还款日", keyboardType = KeyboardType.Number, suffix = "日", enabled = !busy)
            else M13Fact("还款日", "每月 $rule 日", first = true)
            M13TaskRow("产品列表", enabled = !busy) { ui.go(M5Route.Credit) }
        }
        if (mergedCount > 1) M13Hint("$sourceSummary · 合并 $mergedCount 条来源")
    }
}

/** 已关联提示卡：确认一次后的反馈 + 去账本/查看这笔消费 + 撤销记账（退款回退并保留审计）。 */
@Composable
private fun ConfirmedDiscoveryCard(
    pending: PendingView,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    onGoLedger: () -> Unit,
    onGoTx: (Long) -> Unit
) {
    val meta = creditPendingMeta(pending)
    val product = meta?.product?.takeIf { it.isNotBlank() } ?: "信用产品"
    val amount = pending.amountCents
    val txId = pending.resolvedTxId ?: pending.relatedTxId
    var busy by remember(pending.id) { mutableStateOf(false) }
    var error by remember(pending.id) { mutableStateOf<String?>(null) }
    M13Group(Modifier.padding(bottom = 12.dp)) {
        M13Fact(product, amount?.let { M5Format.yuan(it) }.orEmpty(),
            if (meta?.linkedExisting == true) "已关联已有消费" else "已记入信用消费", first = true)
        meta?.sourceLabels?.takeIf { it.isNotEmpty() }?.let { M13Hint(creditSourceSummary(it)) }
        if (txId != null) M13TaskRow("查看这笔消费 #$txId", enabled = !busy) { onGoTx(txId) }
        M13TaskRow("查看账本", enabled = !busy, onClick = onGoLedger)
        val linked = meta?.linkedExisting == true
        val action = if (linked) "取消关联" else "撤销记账"
        M13TaskRow(action, if (linked) "保留原消费" else "退回剩余可退金额，保留原记录",
            danger = true, enabled = !busy) {
            ui.sheet.show("$action？") { done ->
                M13Hint("$product · ${amount?.let { M5Format.yuan(it) }.orEmpty()}")
                Spacer(Modifier.height(12.dp))
                M5Button("确认$action", {
                    if (busy) return@M5Button
                    done()
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { repo.undoCreditDiscovery(pending.id) }
                            .onSuccess { res ->
                                ui.toast(when {
                                    res.refunded -> "已撤销信用消费"
                                    res.reopened -> "已取消关联，已恢复待确认"
                                    else -> "已撤销"
                                })
                            }.onFailure { error = it.message ?: "撤销失败，请重试" }
                        busy = false
                    }
                }, destructive = true)
                M5Link("取消", done, icon = null)
            }
        }
        M13FormError(error)
    }
}

@Composable
private fun HistoryRow(pending: PendingView, today: Long, onDetail: (Long) -> Unit, onReopen: () -> Unit) {
    val c = LocalM5Colors.current
    val meta = creditPendingMeta(pending)
    val discovery = isCreditDiscoveryPending(pending)
    val undone = discovery && meta?.undone == true
    val confirmed = pending.status == PendingStatus.CONFIRMED && !undone
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(
                pendingHeading(pending), color = if (confirmed) c.ink else c.sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                listOfNotNull(
                    if (undone) "已撤销" else pendingStatusText(pending.status),
                    M5Format.relativeTime(pending.discoveredAt, today),
                    pending.amountCents?.let { M5Format.yuan(it) }
                ).joinToString(" · "),
                color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp), maxLines = 2
            )
        }
        when {
            confirmed && pending.resolvedTxId != null -> M5Link("查看与纠错", { onDetail(pending.resolvedTxId) })
            confirmed -> M5Tag(if (discovery) "已关联" else "已入账", color = c.positive, background = c.positive.copy(alpha = 0.12f))
            undone -> M5Link("重新处理", onClick = onReopen, icon = null)
            else -> M5Link("重新处理", onClick = onReopen, icon = null)
        }
    }
}

@Composable
private fun AccountField(
    label: String, accounts: List<AccountView>, id: Long?, enabled: Boolean, onSelect: (Long) -> Unit
) {
    fun AccountView.label() = if (kind == AccountKind.CASH) "$name · ${M5Format.signedMoney(balanceCents)}" else name
    M5SelectField(label, accounts.firstOrNull { it.id == id }?.label().orEmpty(),
        accounts.map { it.id.toString() to it.label() }, { onSelect(it.toLong()) },
        enabled = accounts.isNotEmpty() && enabled,
        placeholder = if (accounts.isEmpty()) "暂无可用账户" else "请选择")
}

private fun defaultClassification(p: PendingView): PendingClassification? =
    if (isSelfTransferPending(p)) PendingClassification.INTERNAL_TRANSFER
    else if (p.isSentTransfer()) PendingClassification.EXPENSE
    else if (p.kind == PendingKind.CREDIT_REPAYMENT_PENDING) PendingClassification.REPAYMENT
    else when (p.directionHint) {
        DirectionHint.EXPENSE -> PendingClassification.EXPENSE
        DirectionHint.INCOME -> PendingClassification.INCOME
        DirectionHint.REFUND -> PendingClassification.REFUND
        DirectionHint.REPAYMENT -> PendingClassification.REPAYMENT
        else -> null
    }

private fun refundFailureMessage(raw: String?): String {
    val msg = raw ?: "退款入账失败，当前账本未改变"
    return if (msg.contains("无法完成入账") || msg.contains("缺少账户或关联交易")) {
        "没有找到金额一致的原消费，退款未入账；请先补记或修正原消费（金额需一致），或忽略这条退款。当前账本未改变。"
    } else msg
}

/** 确认/改一改：金额、用途、账户全部可改；确认后调用真实 repo.confirmPending。 */
@Composable
private fun PendingConfirmSheetContent(
    pending: PendingView,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    session: InboxSession
) {
    val cashAccounts = state.cashOptions()
    val creditAccounts = state.creditOptions()
    val meta = creditPendingMeta(pending)
    val creditMode = pending.inboxKind() == InboxKind.CREDIT
    val sentTransfer = pending.isSentTransfer()
    var merchant by session::merchant
    var amount by session::amount
    var classification by session::purpose
    var cashId by session::cashId
    var creditId by session::creditId
    var fromId by session::fromId
    var toId by session::toId
    val typed = M5Format.parseYuan(amount)?.takeIf { it > 0L }
    var busy by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var error by remember(typed) { mutableStateOf<String?>(null) }
    var review by remember(typed, state.loadedAt, retry) { mutableStateOf<PendingReview?>(null) }
    var target by remember(review) { mutableStateOf<Long?>(null) }
    var separate by remember(review) { mutableStateOf(false) }
    LaunchedEffect(typed, state.loadedAt, retry) {
        if (typed == null) return@LaunchedEffect
        if (typed != pending.amountCents) kotlinx.coroutines.delay(180)
        try { review = repo.previewPendingReview(pending.id, typed) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "核对失败，请重试" }
    }
    val choices = buildList {
        if (sentTransfer) {
            add(PendingClassification.INTERNAL_TRANSFER to "内部转账")
            add(PendingClassification.EXPENSE to "消费")
            add(PendingClassification.REPAYMENT to "还款")
        }
        add(PendingClassification.INCOME to "收入")
        if (!sentTransfer) add(PendingClassification.EXPENSE to "消费")
        add(PendingClassification.PERSONAL_TRANSFER to if (sentTransfer) "收到往来款" else "资金往来")
        add(PendingClassification.LOAN_REPAYMENT to if (sentTransfer) "收到还款" else "借款归还")
        if (!sentTransfer) {
            add(PendingClassification.REPAYMENT to "还款")
            add(PendingClassification.INTERNAL_TRANSFER to "内部转账")
        }

    }

    fun confirm() {
        if (busy) return
        val cents = M5Format.parseYuan(amount)
        if (cents == null || cents <= 0) { error = "请输入大于 0 的金额"; return }
        val chosen = classification ?: run { error = "请选择这笔钱是什么"; return }
        if (chosen == PendingClassification.INTERNAL_TRANSFER && (fromId == null || toId == null || fromId == toId)) {
            error = "请选择不同的转出/转入账户"; return
        }
        if (chosen == PendingClassification.REPAYMENT && (creditId == null || cashId == null)) {
            error = "请选择还款现金账户和信用账户"; return
        }
        val creditExpense = chosen == PendingClassification.EXPENSE && creditMode
        if (creditExpense && creditId == null) {
            error = "请选择要记入的信用账户"; return
        }
        if (!creditExpense && chosen !in setOf(PendingClassification.INTERNAL_TRANSFER, PendingClassification.REFUND) && cashId == null) {
            error = "请选择现金账户"; return
        }
        busy = true; error = null
        scope.launch {
            runCatching {
                repo.confirmPending(
                    pending.id,
                    PendingConfirmRequest(
                        amountCents = cents,
                        classification = chosen,
                        cashAccountId = if (chosen == PendingClassification.INTERNAL_TRANSFER || chosen == PendingClassification.REFUND || creditExpense) null else cashId,
                        creditAccountId = if (chosen == PendingClassification.REPAYMENT || creditExpense) creditId else null,
                        txKind = if (creditExpense) TxKindHint.CREDIT_EXPENSE else null,
                        fromCashAccountId = if (chosen == PendingClassification.INTERNAL_TRANSFER) fromId else null,
                        toCashAccountId = if (chosen == PendingClassification.INTERNAL_TRANSFER) toId else null,
                        merchant = merchant.trim().takeIf { it.isNotBlank() },
                        note = when {
                            chosen == PendingClassification.INTERNAL_TRANSFER -> SELF_TRANSFER_CONFIRM_NOTE
                            // 结构化 M6CREDIT 元数据不作为交易备注展示/落库到交易说明里
                            meta != null -> ""
                            else -> pending.note
                        }
                    ),
                    review = review
                )
            }.onSuccess {
                busy = false
                close()
                if (repo.dashboard.value.allowsReminder(cents)) ui.toast("已确认入账 ${M5Format.yuan(cents)}")
            }.onFailure { e ->
                val msg = e.message ?: "入账失败，请检查金额和账户"
                error = if (chosen == PendingClassification.REFUND) refundFailureMessage(msg) else msg
                busy = false
            }
        }
    }

    fun dismiss() {
        if (busy) return
        busy = true; error = null
        scope.launch {
            runCatching { repo.dismissPending(pending.id) }
                .onSuccess { busy = false; close(); ui.toast("已忽略，不影响账本") }
                .onFailure { error = it.message ?: "忽略失败，请重试"; busy = false }
        }
    }

    val snapshot = review
    val matching = snapshot?.candidates?.isNotEmpty() == true
    val linking = matching && !separate
    val validCash = cashAccounts.any { it.id == cashId }
    val validCredit = creditAccounts.any { it.id == creditId }
    val eligible = when (classification) {
        PendingClassification.INTERNAL_TRANSFER -> fromId != toId && cashAccounts.any { it.id == fromId } && cashAccounts.any { it.id == toId }
        PendingClassification.REPAYMENT -> validCash && validCredit
        PendingClassification.EXPENSE -> if (creditMode) validCredit else validCash
        null, PendingClassification.REFUND -> false
        else -> validCash
    }
    fun submit() {
        if (busy || snapshot == null) return
        if (!linking) { confirm(); return }
        val id = target ?: return
        busy = true
        scope.launch {
            runCatching { repo.linkPendingReview(snapshot, id) }
                .onSuccess { close(); ui.toast("已补充凭证，余额不变") }
                .onFailure { error = it.message ?: "关联失败，请重新核对"; retry++ }
            busy = false
        }
    }
    val label = when {
        linking && target != null -> "关联已有 #$target"
        matching -> "单独入账"
        classification == PendingClassification.INTERNAL_TRANSFER -> "确认本人转账"
        classification == PendingClassification.REPAYMENT -> "确认还款"
        classification == PendingClassification.EXPENSE && creditMode -> "确认信用消费"
        sentTransfer && classification == PendingClassification.EXPENSE -> "确认转出"
        else -> "确认入账"
    }
    val hint = when {
        typed == null -> "请填写有效金额，最多两位小数"
        snapshot == null -> "正在核对已有流水…"
        linking && target == null -> "请先核对同额流水"
        !linking && classification == null -> "请选择用途"
        !linking && !eligible -> "请核对账户"
        else -> null
    }
    InboxTask(pending, repo, ui, close, busy, error ?: hint, label, hint == null, ::submit, ::dismiss, session) {
        if (snapshot != null && matching) {
            M13Section("同额流水")
            M13Group {
                snapshot.candidates.forEachIndexed { i, item ->
                    M13TaskRow("#${item.id} ${item.description} · ${M5Format.yuan(requireNotNull(typed))}",
                        M5Format.dateTimeShort(item.at), first = i == 0, enabled = !busy) { ui.go(M5Route.TxDetail(item.id)) }
                    if (snapshot.canLink) M13Fact("关联已有 #${item.id}", if (target == item.id) "已选" else "",
                        "保留一笔，现金不变") {
                        if (!busy) { target = item.id; separate = false; error = null }
                    }
                }
                if (!snapshot.canLink) M13Hint("所填金额与通知不同，不能直接关联。")
                M5Divider()
                M13CheckLine("这是另一笔，单独记账", separate, !busy) { target = null; separate = it; error = null }
            }
        }
        val primary = when {
            sentTransfer -> listOf(PendingClassification.EXPENSE, PendingClassification.INTERNAL_TRANSFER)
            creditMode -> listOf(PendingClassification.REPAYMENT, PendingClassification.EXPENSE)
            else -> listOf(PendingClassification.EXPENSE, PendingClassification.INCOME)
        }
        val labels = primary.map { choice ->
            when (choice) {
                PendingClassification.EXPENSE -> if (creditMode) "信用消费" else "支出"
                PendingClassification.REPAYMENT -> "信用还款"
                PendingClassification.INTERNAL_TRANSFER -> "本人转账"
                else -> "收入"
            }
        }
        fun purpose(value: PendingClassification) {
            if (value == PendingClassification.INTERNAL_TRANSFER && isSelfTransferPending(pending)) session.editing = false
            classification = value
            target = null
            error = null
        }
        M13Segments(labels, primary.indexOf(classification), enabled = !busy) { purpose(primary[it]) }
        M13Fields {
            val useCredit = classification == PendingClassification.REPAYMENT || classification == PendingClassification.EXPENSE && creditMode
            if (useCredit) {
                AccountField("信用产品", creditAccounts, creditId, !busy) { creditId = it; error = null }
                if (!validCredit && (meta?.candidateAccountIds?.size ?: 0) > 1) M13Hint("有多个相似信用产品，请选择。")
                M5Divider()
            }
            if (!creditMode && !sentTransfer) {
                M5Input(merchant, { merchant = it.take(80) }, label = "商户或对方", placeholder = "选填", enabled = !busy)
                M5Divider()
            }
            M5Input(amount, { amount = it.take(16); error = null }, label = if (sentTransfer) "实际金额" else "金额",
                keyboardType = KeyboardType.Decimal, enabled = !busy)
            M5Divider()
            when {
                classification == PendingClassification.INTERNAL_TRANSFER -> {
                    M5CashAccountPairSection(repo, scope, ui, fromId, toId,
                        { fromId = it; error = null }, { toId = it; error = null }, "转出账户", "转入账户")
                    M13Hint("本人转账只记一次，总现金不变。")
                }
                classification == PendingClassification.EXPENSE && creditMode -> M13Hint("记入消费和产品欠款，现金不变。")
                else -> {
                    val title = when (classification) {
                        PendingClassification.REPAYMENT -> "扣款账户"
                        PendingClassification.EXPENSE -> if (sentTransfer) "转出账户" else "扣款账户"
                        else -> "入账账户"
                    }
                    AccountField(title, cashAccounts, cashId, !busy) { cashId = it; error = null }
                    if (cashAccounts.isEmpty()) M13TaskRow("账户与对账", enabled = !busy) { ui.go(M5Route.Accounts) }
                    if (classification in setOf(PendingClassification.PERSONAL_TRANSFER, PendingClassification.LOAN_REPAYMENT))
                        M13Hint("只记录到账，不计入收入和消费。")
                }
            }
            if (useCredit) ProductActions(repo, scope, ui, busy)
            if (creditMode || sentTransfer) {
                M13Disclosure("商户或对方", session.showMerchant, { session.showMerchant = !session.showMerchant }) {
                    M5Input(merchant, { merchant = it.take(80) }, null, "选填", enabled = !busy)
                }
            }
            var more by remember { mutableStateOf(false) }
            val extras = choices.filter { it.first !in primary }
            M13Fact("其他用途", extras.firstOrNull { it.first == classification }?.second.orEmpty()) { more = !more }
            if (more) extras.forEach { (k, title) ->
                M13Fact(title, if (classification == k) "已选" else "") {
                    if (!busy) { purpose(k); more = false }
                }
            }
            if (error != null && typed != null) M13TaskRow("重新核对", enabled = !busy) { error = null; retry++ }
        }
    }
}

@Composable
private fun ProductActions(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, busy: Boolean) {
    Column {
        M13TaskRow("产品列表", enabled = !busy) { ui.go(M5Route.Credit) }
        M13TaskRow("添加产品", enabled = !busy) {
            ui.sheet.showForm("添加信用产品") { done -> CreditAddProductSheet(repo, scope, ui, done) }
        }
    }
}

@Composable
private fun PendingRefundSheetContent(
    pending: PendingView,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    session: InboxSession
) {
    val amount = M5Format.parseYuan(session.amount)?.takeIf { it > 0L }
    var options by remember(state.loadedAt) { mutableStateOf<List<PendingRefundTarget>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(pending.id, state.loadedAt, retry) {
        options = null
        try {
            options = repo.pendingRefundOptions(pending.id)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取原消费失败" }
    }
    val rows = options.orEmpty()
    val exact = rows.filter { it.amount == amount && it.remainingCents == amount }
    val chosen = session.refundId
    val target = if (chosen == null) exact.singleOrNull() else rows.singleOrNull { it.id == chosen }
    val issue = when {
        options == null -> "正在读取原消费…"
        amount == null -> "请填写退款金额"
        rows.isEmpty() -> "没有可退款的现金支出"
        target == null && chosen != null -> "原消费已变化，请重新选择"
        target == null && exact.size > 1 -> "有多笔同额消费，请选择原消费"
        target == null -> "请选择原消费"
        amount > target.remainingCents -> "最多可退 ${M5Format.yuan(target.remainingCents)}"
        else -> null
    }
    fun choose() {
        ui.sheet.showForm("选择原消费") { done ->
            var query by remember { mutableStateOf("") }
            val visible = remember(query, options, amount) {
                rows.filter { row ->
                    query.trim().let { q ->
                        q.isEmpty() || q in row.merchant || q in row.accountName || q in "#${row.id}" ||
                            q in M5Format.yuan(row.amount) || q in M5Format.dateTimeShort(row.at)
                    }
                }.sortedBy { if (it in exact) 0 else if (amount == null || it.remainingCents >= amount) 1 else 2 }
            }
            Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = 18.dp)) {
                M5Input(query, { query = it.take(60) }, placeholder = "商户、金额、时间或流水号")
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
                    if (visible.isEmpty()) item { M13Hint("未找到可退的现金支出") }
                    itemsIndexed(visible, key = { _, row -> row.id }) { i, row ->
                        M13TaskRow("#${row.id} ${row.merchant} · ${M5Format.yuan(row.amount)}",
                            "${M5Format.dateTimeShort(row.at)} · ${row.accountName} · 可退 ${M5Format.yuan(row.remainingCents)}",
                            first = i == 0, enabled = amount == null || amount <= row.remainingCents) {
                            session.refundId = row.id
                            error = null
                            done()
                        }
                    }
                }
            }
        }
    }
    fun link() {
        if (busy || issue != null || amount == null || target == null) return
        busy = true
        scope.launch {
            runCatching {
                repo.confirmPending(pending.id, PendingConfirmRequest(amount, PendingClassification.REFUND,
                    merchant = pending.counterparty, note = pending.note, refundTarget = target),
                    review = repo.previewPendingReview(pending.id, amount))
            }.onSuccess {
                close()
                if (state.allowsReminder(amount)) ui.toast("已关联退款 ${M5Format.yuan(amount)}")
            }.onFailure { error = it.message ?: "退款未完成，请重新核对"; retry++ }
            busy = false
        }
    }
    fun dismiss() {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { repo.dismissPending(pending.id) }
                .onSuccess { close(); ui.toast("已忽略退款") }.onFailure { error = it.message ?: "忽略失败" }
            busy = false
        }
    }
    InboxTask(pending, repo, ui, close, busy, error ?: issue, "关联退款", issue == null, ::link, ::dismiss,
        session, edit = true, ignoreLabel = "忽略退款") {
        M13Fields {
            if (target != null) {
                M13TaskRow("#${target.id} ${target.merchant} · ${M5Format.yuan(target.amount)}",
                    "现金支出 · ${M5Format.dateTimeShort(target.at)} · ${target.accountName}", first = true, enabled = !busy) {
                    ui.go(M5Route.TxDetail(target.id))
                }
                M13Fact("可退", M5Format.yuan(target.remainingCents))
            }
            M5Input(session.amount, { session.amount = it.take(16); error = null },
                "退款金额", keyboardType = KeyboardType.Decimal, enabled = !busy)
            if (target != null) M13Fact("退入账户", target.accountName, "原付款账户")
            M13TaskRow(if (target == null) "选择原消费" else "更换原消费", enabled = rows.isNotEmpty() && !busy, onClick = ::choose)
            if (error != null) M13TaskRow("重新核对", enabled = !busy) { retry++; error = null }
            if (rows.isEmpty() && options != null) M13TaskRow("核对账本", enabled = !busy) { ui.switchTab(1) }
        }
    }
}

@Composable
private fun PendingFundingSheetContent(
    pending: PendingView, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui,
    close: () -> Unit, session: InboxSession
) {
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var review by remember(state.loadedAt) { mutableStateOf<FundingReview?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val accounts = state.cashOptions()
    LaunchedEffect(pending.id, state.loadedAt, retry) {
        try {
            val current = repo.previewFundingReview(pending.id)
            review = current
            if (session.fundingId == null) session.fundingId = current.originalId
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "无法读取扣款账户" }
    }
    val basis = review
    val tx = basis?.transaction
    val original = accounts.firstOrNull { it.id == basis?.originalId }
    val suggested = accounts.firstOrNull { it.id == pending.suggestedAccountId }
    val selected = accounts.firstOrNull { it.id == session.fundingId }
    fun submit(ignore: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching {
                if (ignore) repo.dismissPending(pending.id)
                else repo.confirmFundingReclass(pending.id, targetId = requireNotNull(selected).id, expected = requireNotNull(basis))
            }.onSuccess {
                close()
                ui.toast(if (ignore) "已忽略" else "已核对扣款账户")
            }.onFailure { error = it.message ?: "确认失败，请重新核对"; retry++ }
            busy = false
        }
    }
    InboxTask(pending, repo, ui, close, busy, error ?: if (selected == null && basis != null) "请选择实际扣款账户" else null,
        if (original != null && selected == original) "保留原账户" else "确认扣款账户",
        selected != null && basis != null, { submit(false) }, { submit(true) }, session) {
        M13Fields {
            if (tx != null) {
                M13TaskRow("#${tx.id} ${tx.merchant.orEmpty()} · ${M5Format.yuan(tx.amountCents)}",
                    M5Format.dateTimeShort(tx.occurredAt), first = true, enabled = !busy) { ui.go(M5Route.TxDetail(tx.id)) }
                M13Fact("原账户", original?.name ?: "账户已停用")
                M13Fact("凭证提示", suggested?.name ?: "建议账户不可用")
                AccountField("实际扣款账户", accounts, selected?.id, !busy) { session.fundingId = it; error = null }
                M13Hint("仅更改原流水的扣款账户，总现金不变。")
            } else pending.relatedTxId?.let { id ->
                M13TaskRow("查看原流水 #$id", first = true) { ui.go(M5Route.TxDetail(id)) }
            }
            if (error != null) M13TaskRow("重新核对", enabled = !busy) { retry++; error = null }
        }
    }
}

/** A claim records receipt of the money only. Posting still requires an explicit classification. */
@Composable
private fun PendingClaimSheetContent(
    pending: PendingView, state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope,
    ui: M5Ui, close: () -> Unit, session: InboxSession
) {
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var arrived by remember(pending.id) { mutableStateOf(false) }
    var transfer by remember(pending.id) { mutableStateOf(false) }
    val accounts = state.cashOptions()
    val account = accounts.firstOrNull { it.id == session.cashId }
    fun claimed() {
        if (busy || !arrived) return
        busy = true
        scope.launch {
            runCatching { repo.markPendingClaimed(pending.id) }.onSuccess {
                val next = repo.dashboard.value.pending.firstOrNull { it.id == pending.id }
                if (next != null) {
                    session.begin(next, repo.dashboard.value)
                    session.cashId = account?.id
                    session.purpose = if (transfer) PendingClassification.INTERNAL_TRANSFER else PendingClassification.INCOME
                    if (transfer && account != null) {
                        session.toId = account.id
                        if (session.fromId == account.id) session.fromId = null
                    }
                    ui.toast("已标记到账，请核对用途")
                } else close()
            }.onFailure { error = it.message ?: "操作失败，请稍后重试" }
            busy = false
        }
    }
    fun dismiss() {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { repo.dismissPending(pending.id) }.onSuccess { close(); ui.toast("已忽略") }
                .onFailure { error = it.message ?: "操作失败" }
            busy = false
        }
    }
    InboxTask(pending, repo, ui, close, busy, error ?: if (!arrived) "到账后再确认" else null,
        "确认到账", arrived, ::claimed, ::dismiss, session, delayLabel = "还没到账") {
        M13Fields {
            M13CheckLine("已确认到账", arrived, !busy) { arrived = it; error = null }
            M5Divider()
            AccountField("入账账户", accounts, account?.id, !busy) { session.cashId = it }
            M13CheckLine("本人账户之间", transfer, !busy) { transfer = it }
            if (accounts.isEmpty()) M13TaskRow("账户与对账") { ui.go(M5Route.Accounts) }
        }
    }
}

@Composable
private fun SelfTransferEvidenceRows(
    pending: PendingView,
    repo: MonertiaRepository,
    amount: Long?
) {
    val c = LocalM5Colors.current
    var notes by remember { mutableStateOf<List<PendingEvidenceNote>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(pending.id, pending.evidenceCount) {
        loading = true
        runCatching { repo.pendingEvidenceNotes(pending.id) }.onSuccess { notes = it }
        loading = false
    }
    if (notes.isNotEmpty()) {
        notes.forEach { note ->
            val icon = when {
                note.appLabel.contains("银行") -> "shield"
                note.appLabel.contains("微信") || note.appLabel.contains("支付宝") -> "wallet"
                else -> "note"
            }
            val sub = if (note.title.isBlank() && note.text.isBlank()) {
                "原文已清理；金额 ${note.amountCents?.let { M5Format.yuan(it) } ?: "待补"} 与来源 ${note.appLabel} 仍保留。"
            } else {
                listOfNotNull(
                    note.title.takeIf { it.isNotBlank() && it != note.appLabel }?.let { "「$it」" },
                    note.text.takeIf { it.isNotBlank() },
                    note.amountCents?.let { "金额 ${M5Format.yuan(it)}" }
                ).joinToString(" · ")
            }
            M5Evidence(icon = icon, title = "${note.appLabel} · ${note.sourceLabel}", sub = sub)
        }
    } else if (loading) {
        Text("正在读取通知证据…", color = c.muted, fontSize = 11.5.sp, modifier = Modifier.padding(top = 8.dp))
    } else {
        val basis = buildList {
            if (pending.title.isNotBlank()) add("「${pending.title}」")
            if (pending.text.isNotBlank()) add(pending.text)
            if (amount != null) add("金额 ${M5Format.yuan(amount)}")
        }.joinToString(" · ").ifBlank {
            "暂无可展示的通知原文；金额 ${amount?.let { M5Format.yuan(it) } ?: "待补"} 仍保留。"
        }
        M5Evidence(icon = "note", title = "通知依据 · ${sourceAppLabel(pending.sourcePackage)}", sub = basis)
    }
}

/**
 * SELF_TRANSFER 待确认：记为内部转账（选择转出/转入现金账户；可内联新增账户）。
 * - 若账本里已存在同金额、±10 分钟内的自动支出/收入（银行先到、钱包后到的顺序），
 *   用 repo.findSelfTransferReplacementCandidate 发现并展示；确认走原子
 *   repo.confirmSelfTransferReplacingTx（确认待确认 + 撤销旧自动记录 + 生成一笔转账，不重复记账）；
 * - 没有可替换记录时走现有 repo.confirmPending(INTERNAL_TRANSFER)；忽略走 repo.dismissPending。
 * 不提供假的“拆为收入+支出”按钮；如确为真实收支，请关闭后点卡片上的「改一改」逐笔确认。
 */
@Composable
private fun PendingSelfTransferSheetContent(
    pending: PendingView,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    session: InboxSession
) {
    val live by repo.dashboard.collectAsState()
    val accounts = live.cashOptions()
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var fromId by session::fromId
    var toId by session::toId
    val cents = pending.amountCents ?: M5Format.parseYuan(session.amount)?.takeIf { it > 0L }
    var rows by remember(cents, live.loadedAt, retry) { mutableStateOf<List<SelfTransferReplaceCandidate>?>(null) }
    var choice by remember(rows) { mutableStateOf<Long?>(null) }
    var separate by remember(rows) { mutableStateOf(false) }
    LaunchedEffect(cents, live.loadedAt, retry) {
        if (cents == null) return@LaunchedEffect
        if (pending.amountCents == null) kotlinx.coroutines.delay(180)
        try { rows = repo.selfTransferCandidates(pending.id, amountOverride = cents) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "核对失败，请重试" }
    }
    val candidates = rows
    val selected = candidates?.firstOrNull { it.txId == choice }
    val from = accounts.firstOrNull { it.id == fromId }
    val to = accounts.firstOrNull { it.id == toId }
    var preview by remember(from, to, selected, retry) { mutableStateOf<TransferCorrectionPreview?>(null) }
    LaunchedEffect(from, to, selected, retry) {
        if (selected == null || from == null || to == null || from == to) return@LaunchedEffect
        try { preview = repo.previewSelfTransferReplacement(pending.id, selected.txId, from.id, to.id, cents) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "无法预览合并，请重新核对" }
    }
    val issue = when {
        cents == null -> "请填写有效金额"
        candidates == null -> "正在核对相近流水…"
        candidates.isNotEmpty() && selected == null && !separate -> "请核对同额流水"
        from == null || to == null || from == to -> "请选择不同的转出和转入账户"
        selected != null && preview == null -> "正在计算合并后的变化…"
        else -> null
    }
    fun submit(ignore: Boolean) {
        if (busy) return
        busy = true
        error = null
        val expected = preview
        scope.launch {
            runCatching {
                if (ignore) repo.dismissPending(pending.id)
                else {
                    val f = requireNotNull(from).id
                    val t = requireNotNull(to).id
                    val rowsSeen = requireNotNull(candidates)
                    val amount = requireNotNull(cents)
                    if (selected != null) {
                        repo.confirmSelfTransferReplacingTx(pending.id, f, t, selected.txId, amount,
                            expected = requireNotNull(expected), candidates = rowsSeen)
                    } else {
                        repo.confirmPending(pending.id, PendingConfirmRequest(amountCents = amount,
                            classification = PendingClassification.INTERNAL_TRANSFER,
                            fromCashAccountId = f, toCashAccountId = t, merchant = pending.counterparty,
                            note = SELF_TRANSFER_CONFIRM_NOTE, transferCandidates = rowsSeen))
                    }
                }
            }.onSuccess {
                close()
                ui.toast(when {
                    ignore -> "已忽略"
                    selected != null -> "已合并为一笔本人转账"
                    else -> "已记为本人转账"
                })
            }.onFailure { error = it.message ?: "操作失败，请重新核对"; retry++ }
            busy = false
        }
    }
    InboxTask(pending, repo, ui, close, busy, error ?: issue,
        if (selected == null) "确认本人转账" else "合并为本人转账", issue == null,
        { submit(false) }, { submit(true) }, session, edit = true) {
        M13Fields {
            if (pending.amountCents == null) {
                M5Input(session.amount, { session.amount = it.take(16); error = null },
                    "金额", keyboardType = KeyboardType.Decimal, enabled = !busy)
                M5Divider()
            }
            Column {
                M5CashAccountPairSection(repo, scope, ui, fromId, toId,
                    { fromId = it; error = null }, { toId = it; error = null }, "转出账户", "转入账户")
            }
            if (error != null) M13TaskRow("重新核对", enabled = !busy) { error = null; retry++ }
        }
        if (!candidates.isNullOrEmpty()) {
            M13Section("同额自动收支")
            M13Group {
                candidates.forEachIndexed { i, row ->
                    M13TaskRow("#${row.txId} ${row.title} · ${M5Format.yuan(row.amountCents)}",
                        "${row.accountName} · ${M5Format.dateTimeShort(row.occurredAt)}", first = i == 0, enabled = !busy) {
                        ui.go(M5Route.TxDetail(row.txId))
                    }
                    M13Fact("与 #${row.txId} 合并", if (choice == row.txId) "已选" else "",
                        "撤销原自动收支，只保留一笔转账") {
                        if (!busy) { choice = row.txId; separate = false; error = null }
                    }
                }
                M5Divider()
                M13CheckLine("这是另一笔，单独记账", separate, !busy) {
                    separate = it; choice = null; error = null
                }
            }
            preview?.let { M13Fields { CorrectionPreviewBlock(it) } }
        }
    }
}
