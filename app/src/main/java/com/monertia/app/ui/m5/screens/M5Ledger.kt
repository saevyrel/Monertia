package com.monertia.app.ui.m5.screens

import com.monertia.core.model.SafeMoneyMath.sumExactOf

import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.m13Hero
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import com.monertia.app.ui.m5.m13Paper
import com.monertia.app.data.*
import com.monertia.app.data.backup.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import java.time.LocalDate
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.LedgerFilter
import com.monertia.app.data.M5LedgerSummary
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.TxListItem
import com.monertia.app.data.ledgerPage
import com.monertia.app.data.m5LedgerSummary
import com.monertia.app.ui.m5.M5Chip
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5EmptyState
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5IconButton
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SearchField
import com.monertia.app.ui.m5.M5TxRow
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

private data class M5LedgerFilter(val key: String, val label: String, val type: TxType? = null, val types: Set<TxType>? = null)

private val ledgerFilters = listOf(
    M5LedgerFilter("all", "全部"),
    M5LedgerFilter("expense", "支出", types = setOf(TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT)),
    M5LedgerFilter("income", "收入", type = TxType.INCOME),
    M5LedgerFilter("credit", "信用", type = TxType.EXPENSE_CREDIT),
    M5LedgerFilter("refund", "退款", types = setOf(TxType.REFUND_CASH, TxType.REFUND_CREDIT)),
    M5LedgerFilter("repay", "还款", type = TxType.REPAYMENT),
    M5LedgerFilter("transfer", "转账", type = TxType.TRANSFER)
)

private fun monthRange(ym: YearMonth): Pair<Long, Long> {
    val zone = ZoneId.systemDefault()
    val from = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val to = ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return from to to
}

@Composable
fun M5LedgerScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val today = remember { M5Format.epochDay() }
    val currentMonth = remember { YearMonth.now() }
    var monthKey by rememberSaveable { mutableStateOf("ALL") } // "ALL" or "YYYY-MM"
    val month = if (monthKey == "ALL") null else runCatching { YearMonth.parse(monthKey) }.getOrNull() ?: currentMonth
    val range = remember(monthKey) { month?.let { monthRange(it) } }

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var debouncedQuery by remember { mutableStateOf(query) }
    var filterKey by rememberSaveable { mutableStateOf("all") }
    var accountId by rememberSaveable { mutableStateOf<Long?>(null) }
    var limit by rememberSaveable(monthKey,filterKey,debouncedQuery,accountId) { mutableIntStateOf(40) }
    val scroll = rememberScrollState()
    var anchor by rememberSaveable { mutableIntStateOf(0) }
    var firstPage by remember { mutableStateOf(true) }
    val filter = ledgerFilters.firstOrNull { it.key == filterKey } ?: ledgerFilters.first()
    var items by remember { mutableStateOf<List<TxListItem>>(emptyList()) }
    var hasMore by remember { mutableStateOf(false) }
    var nextBeforeAt by remember { mutableStateOf<Long?>(null) }
    var nextBeforeId by remember { mutableStateOf<Long?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var summary by remember { mutableStateOf(M5LedgerSummary(0, 0, 0)) }
    var monthSheet by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<TransferCorrectionCandidate>>(emptyList()) }

    LaunchedEffect(state.loadedAt) {
        runCatching { repo.findTransferCorrectionCandidates() }.onSuccess { candidates = it }
    }

    fun openCorrection() {
        ui.sheet.show("账务纠正") { close ->
            CorrectionWizardSheetContent(repo = repo, scope = scope, ui = ui, close = close)
        }
    }

    LaunchedEffect(query) {
        delay(if (query.isBlank()) 0 else 280)
        debouncedQuery = query
    }

    LaunchedEffect(ui.ledgerFilterRequest) {
        val requested = ui.consumeLedgerFilter()
        val scopedId = requested?.substringAfter('/', "")?.toLongOrNull()?.takeIf { it > 0 }
        val type = requested?.substringBefore('/')?.let { if (it == "account") "all" else it }
        if (type != null && ledgerFilters.any { it.key == type }) {
            accountId = scopedId
            monthKey = "ALL"
            anchor = 0
            scroll.scrollTo(0)
            filterKey = type
            query = ""
            debouncedQuery = ""
        }
    }

    LaunchedEffect(monthKey, state.loadedAt) {
        runCatching { repo.m5LedgerSummary(range?.first, range?.second) }.onSuccess { summary = it }
    }

    LaunchedEffect(filterKey, monthKey, debouncedQuery, accountId, state.loadedAt) {
        if (!firstPage) anchor = scroll.value
        loading = true
        loadError = null
        runCatching {
            val spec = LedgerFilter(keyword=debouncedQuery, accountId=accountId, type=filter.type, types=filter.types,
                from=range?.first, to=range?.second, includeReversed=true, includeHistorical=true)
            var page = repo.ledgerPage(filter=spec,limit=40)
            val rows = page.items.toMutableList()
            while (page.hasMore && rows.size < limit && page.items.isNotEmpty()) {
                page = repo.ledgerPage(filter=spec,beforeAt=page.nextBeforeAt,beforeId=page.nextBeforeId,limit=40)
                rows.addAll(page.items)
            }
            page.copy(items=rows)
        }.onSuccess { page ->
            items = page.items
            hasMore = page.hasMore
            nextBeforeAt = page.nextBeforeAt
            nextBeforeId = page.nextBeforeId
        }.onFailure { loadError = it.message ?: "账本加载失败" }
        loading = false
    }

    LaunchedEffect(loading, items) {
        if (!loading && loadError == null) {
            if (firstPage) {
                androidx.compose.runtime.withFrameNanos { }
                scroll.scrollTo(anchor)
                firstPage = false
            }
            androidx.compose.runtime.snapshotFlow { scroll.value }.collect { anchor = it }
        }
    }
    val currentLedger = androidx.compose.runtime.rememberUpdatedState(Pair((Triple(monthKey,filterKey,debouncedQuery) to accountId),state.loadedAt))
    val pagingScope = rememberCoroutineScope()
    fun loadMore() {
        if (loading || loadingMore || !hasMore) return
        loadingMore = true
        val request = (Triple(monthKey,filterKey,debouncedQuery) to accountId)
        val version = state.loadedAt
        val latest = currentLedger
        pagingScope.launch {
            runCatching {
                repo.ledgerPage(
                    filter = LedgerFilter(
                        keyword = debouncedQuery,
                        accountId = accountId,
                        type = filter.type,
                        types = filter.types,
                        from = range?.first,
                        to = range?.second,
                        includeReversed = true,
                        includeHistorical = true
                    ),
                    beforeAt = nextBeforeAt,
                    beforeId = nextBeforeId,
                    limit = 40
                )
            }.onSuccess { page ->
                if (latest.value != (request to version)) return@onSuccess
                limit += page.items.size
                items = items + page.items
                hasMore = page.hasMore
                nextBeforeAt = page.nextBeforeAt
                nextBeforeId = page.nextBeforeId
            }.onFailure { loadError = it.message ?: "加载更多失败" }
            loadingMore = false
        }
    }

    val accounts = remember(state.accounts) { state.accounts.associate { it.id to it.name } }
    val txById = remember(state.calendar) { state.calendar?.transactions.orEmpty().associateBy { it.id } }

    Column(Modifier.fillMaxSize().background(c.bg)) {
        M13Heading("账本") {
            M13TitleAction(if (searching) "close" else "search", if (searching) "关闭搜索" else "搜索") {
                searching = !searching
                if (!searching) { query = ""; debouncedQuery = "" }
            }
            M13TitleAction("download", "统一导入") { ui.go(M5Route.Import) }
            M13TitleAction("more", "更多") {
                ui.sheet.show("账本工具") { close ->
                    M13Group {
                        M13Row("search", "重复排查", first = true) {
                            close()
                            ui.sheet.show("重复排查") { done -> DuplicateSheet(repo, scope, ui, done) }
                        }
                        M13Row("edit", "账务纠正") { close(); openCorrection() }
                        M13Row("calendar", "周期记录") { close(); ui.go(M5Route.Cycles) }
                    }
                }
            }
        }
        val compact = m13CompactViewport()
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 80.dp).verticalScroll(scroll)
            .padding(horizontal = 18.dp).padding(top = 2.dp, bottom = 24.dp)) {
            Column(Modifier.fillMaxWidth().m13Hero().padding(horizontal = 20.dp).padding(top = if (compact) 14.dp else 18.dp, bottom = 12.dp)) {
                Text("实际现金", color = c.heroInk, fontSize = 13.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                val cash = state.budget?.cashCents ?: state.accountViews.filter { !it.archived && it.kind.name == "CASH" }.sumExactOf { it.balanceCents }
                M13Amount(M5Format.signedMoney(cash), Modifier.padding(top = 3.dp, bottom = if (compact) 10.dp else 16.dp), color = c.heroInk)
                val period = if (month == null) "近七天" else "${month.monthValue}月"
                val statShape = RoundedCornerShape(15.dp)
                Row(Modifier.fillMaxWidth().clip(statShape)
                    .background(c.surface.copy(alpha = .51f))
                    .semantics { contentDescription = "收支统计，$period" }
                    .m5Pressable(shape = statShape) { ui.go(M5Route.Stats(StatsView(month, state.hideAmounts))) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf((if (month == null) "全部消费原额" else "本月消费原额") to summary.expenseCents,
                        "收入" to summary.incomeCents).forEach { (title, cents) ->
                        Column(Modifier.weight(1f)) {
                            Text(title, color = c.heroInk, fontSize = 13.sp, lineHeight = 20.sp)
                            M13Amount(M5Format.yuan(cents), Modifier.padding(vertical = 2.dp), size = 15.5f, fractional = false)
                        }
                    }
                    Text("统计\n$period", color = if (c.dark) c.heroInk else c.sub, fontSize = 11.sp, lineHeight = 16.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
            if (candidates.isNotEmpty()) {
                val cardShape = RoundedCornerShape(18.dp)
                M5FlatCard(
                    modifier = Modifier.fillMaxWidth().clip(cardShape).m5Pressable(shape = cardShape) { openCorrection() },
                    padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        M5Icon("edit", tint = c.accent, size = 18.dp)
                        Column(Modifier.weight(1f)) {
                            Text("账务纠正", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "发现 ${candidates.size} 对疑似误记的收入+支出，核对后可合并为一笔内部转账",
                                color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        M5Icon("chev", tint = c.accent, size = 16.dp)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            accountId?.let { id ->
                M13Group(Modifier.padding(bottom = 6.dp)) {
                    M13Fact("流水 · ${accounts[id] ?: "账户 #$id"}", "清除筛选", first = true, color = c.accent) {
                        accountId = null
                    }
                }
            }
            if (searching) M5SearchField(query, { query = it.take(40) }, placeholder = "搜索商户、备注、分类或金额")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val monthShape = RoundedCornerShape(10.dp)
                Row(Modifier.heightIn(min = 48.dp).clip(monthShape).m5Pressable(shape = monthShape) { monthSheet = true },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(if (month == null) "全部月份" else "${month.year}年${month.monthValue}月",
                        color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    M5Icon("down", c.ink, 16.dp)
                }
                Text(if (accountId == null) "${summary.count} 笔" else if (loading) "" else "${items.size}${if (hasMore) "+" else ""} 笔", color = c.sub, fontSize = 12.5.sp, modifier = Modifier.weight(1f).padding(start = 10.dp))
                val typeShape = RoundedCornerShape(10.dp)
                Row(Modifier.heightIn(min = 48.dp).clip(typeShape).m5Pressable(shape = typeShape) {
                    ui.sheet.show("交易类型") { close ->
                        M13Group {
                            ledgerFilters.forEachIndexed { i, f ->
                                M13Row(listOf("layers","shopping","salary","credit","refund","wallet","transfer")[i],
                                    if (i == 0) "全部类型" else f.label, first = i == 0,
                                    tail = if (f.key == filterKey) "已选" else "") {
                                    filterKey = f.key
                                    close()
                                }
                            }
                        }
                    }
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    M5Icon("filter", c.ink, 18.dp)
                    Text(if (filter.key == "all") "全部类型" else filter.label, color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (loadError != null) {
                Spacer(Modifier.height(8.dp))
                Text(loadError!!, color = c.danger, fontSize = 12.sp, lineHeight = 18.sp)
            }

            if (loading) {
                Text("正在读取账本…", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 28.dp))
            } else if (items.isEmpty()) {
                if (debouncedQuery.isNotBlank() || filterKey != "all" || accountId != null) {
                    M5EmptyState("search", "没有符合条件的记录", sub = "试试其他关键词或筛选条件")
                } else {
                    M5EmptyState(
                        "ledger", if (month == null) "还没有任何记录" else "这个月还没有记录",
                        sub = "点下方「＋」记一笔，或从右上角导入账单"
                    )
                }
            } else {
                val grouped = items.groupBy { M5Format.epochDay(it.occurredAt) }
                grouped.entries.forEachIndexed { index, (day, list) ->
                    Row(Modifier.fillMaxWidth().padding(top = if (compact) 5.dp else if (index == 0) 8.dp else 14.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        val label = when (day) {
                            today -> "今天"
                            today - 1 -> "昨天"
                            else -> "${LocalDate.ofEpochDay(day).year}年"
                        }
                        Text(label, color = c.ink, fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.Bold)
                        Text(M5Format.shortDate(day), color = c.sub, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        val spent = list.filter { it.status != TxStatus.REVERSED && (it.type == TxType.EXPENSE_CASH || it.type == TxType.EXPENSE_CREDIT) }.sumExactOf { it.amountCents }
                        Text("${list.size} 笔", color = c.sub, fontSize = 12.5.sp,
                            modifier = Modifier.semantics { contentDescription = "本组消费原额 ${M5Format.yuan(spent)}" })
                    }
                    M13Group {
                        list.forEachIndexed { i, item ->
                            if (i > 0) M5Divider(Modifier.padding(start = 50.dp))
                            M5TxRow(item, txById[item.id]?.let { tx ->
                                tx.postings.mapNotNull { accounts[it.accountId] }.distinct().joinToString(" → ")
                                    .ifEmpty { tx.fundingAccountId?.let(accounts::get).orEmpty() }
                            }.orEmpty(), todayEpochDay = today, showDay = false,
                                onClick = { ui.go(M5Route.TxDetail(item.id)) })
                        }
                    }
                }
                if (hasMore) {
                    Spacer(Modifier.height(12.dp))
                    M5Chip(if (loadingMore) "加载中…" else "加载更多", selected = false, onClick = { loadMore() }, modifier = Modifier.align(Alignment.CenterHorizontally))
                } else {
                    Text("已显示全部 ${items.size} 笔", color = c.muted, fontSize = 10.5.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 14.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    // month picker sheet
    LaunchedEffect(monthSheet) {
        if (!monthSheet) return@LaunchedEffect
        monthSheet = false
        val months = buildList {
            add("ALL" to "全部月份")
            for (i in 0 until 12) {
                val ym = currentMonth.minusMonths(i.toLong())
                add(ym.toString() to "${ym.year}年${ym.monthValue}月")
            }
        }
        ui.sheet.show("选择月份") { close ->
            Column(Modifier.fillMaxWidth()) {
                months.forEach { (key, label) ->
                    val rowShape = RoundedCornerShape(10.dp)
                    Row(
                        Modifier.fillMaxWidth().height(50.dp).clip(rowShape).m5Pressable(shape = rowShape) { monthKey = key; close() },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(label, color = c.ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        if (monthKey == key) M5Icon("check", contentDescription = "已选")
                    }
                }
            }
        }
    }
}

// ================================================================== M6 账务纠正（0.6.1）
// Ledger 向导与 Inbox SELF_TRANSFER 共用：现金账户选择 + 内联新增缺失账户（初始 ¥0.00，总现金不变）。

internal fun correctionIsBankLike(acc: AccountView): Boolean =
    acc.type == ManageAccountType.BANK || acc.name.contains("银行") || acc.name.contains("卡")

internal fun correctionIsWalletLike(acc: AccountView): Boolean =
    acc.type == ManageAccountType.WECHAT || acc.type == ManageAccountType.ALIPAY ||
        acc.name.contains("微信") || acc.name.contains("零钱") || acc.name.contains("支付宝")

private data class QuickAddCashOption(val name: String, val type: ManageAccountType)

private val quickAddCashOptions = listOf(
    QuickAddCashOption("微信零钱", ManageAccountType.WECHAT),
    QuickAddCashOption("银行卡", ManageAccountType.BANK),
    QuickAddCashOption("支付宝余额", ManageAccountType.ALIPAY),
    QuickAddCashOption("现金", ManageAccountType.CASH)
)

private data class CorrectionSelection(
    val incomeTxId: Long,
    val expenseTxId: Long,
    val amountCents: Long,
    val occurredAt: Long,
    val incomeLine: String,
    val expenseLine: String
)

private fun correctionGapText(gapMs: Long): String = when {
    gapMs < 60_000L -> "${(gapMs / 1000L).coerceAtLeast(1L)} 秒"
    gapMs < 3_600_000L -> "${gapMs / 60_000L} 分钟"
    else -> "%.1f 小时".format(gapMs / 3_600_000.0)
}

/**
 * 选择「转出 / 转入」两个不同现金账户；账户不足时可内联新增常用现金账户
 * （EXTERNAL 初始 0，只加账户不加钱，总现金不变）。供 Ledger 账务纠正与 Inbox SELF_TRANSFER 共用。
 */
@Composable
internal fun M5CashAccountPairSection(
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    fromId: Long?,
    toId: Long?,
    onFrom: (Long?) -> Unit,
    onTo: (Long?) -> Unit,
    fromLabel: String,
    toLabel: String,
    showMissingHint: Boolean = true
) {
    val c = LocalM5Colors.current
    val live by repo.dashboard.collectAsState()
    val cashAccounts = live.accountViews.filter { v -> v.kind == AccountKind.CASH && !v.archived &&
        live.accounts.any { it.id == v.id && it.currency == "CNY" } }
    val existingCashNames = live.accounts.filter { it.kind == AccountKind.CASH }.map { it.name }.toSet()
    val missingOptions = quickAddCashOptions.filter { it.name !in existingCashNames }
    var addingName by remember { mutableStateOf<String?>(null) }
    var addError by remember { mutableStateOf<String?>(null) }

    fun addAccount(option: QuickAddCashOption, select: (Long) -> Unit) {
        if (addingName != null) return
        addingName = option.name
        addError = null
        scope.launch {
            runCatching { repo.addAccount(option.name, option.type, 0L, AddAccountSource.EXTERNAL) }
                .onSuccess { newId ->
                    addingName = null
                    select(newId)
                    ui.toast("已新增「${option.name}」（初始 ¥0.00，不会改变总现金）")
                }
                .onFailure { e ->
                    addingName = null
                    addError = e.message ?: "新增账户失败，请重试"
                }
        }
    }

    if (cashAccounts.size < 2 && showMissingHint) {
        M13Hint("请选择两个不同的现金账户。也可在列表中新增，初始余额为 0。")
    }
    val options = cashAccounts.map { it.id.toString() to "${it.name} · ${M5Format.signedMoney(it.balanceCents)}" } +
        missingOptions.map { "new/${it.name}" to "＋ 新增${it.name}（¥0.00）" }
    fun pick(key: String, choose: (Long) -> Unit) {
        addError = null
        val id = key.toLongOrNull()
        if (id != null) choose(id)
        else missingOptions.firstOrNull { key == "new/${it.name}" }?.let { addAccount(it, choose) }
    }
    fun name(id: Long?) = options.firstOrNull { it.first == id?.toString() }?.second.orEmpty()
    M5SelectField(fromLabel, name(fromId), options, { key ->
        pick(key) { id -> onFrom(id); if (toId == id) onTo(null) }
    }, enabled = addingName == null && options.isNotEmpty())
    Spacer(Modifier.height(15.dp))
    M5SelectField(toLabel, name(toId), options, { key ->
        pick(key) { id -> onTo(id); if (fromId == id) onFrom(null) }
    }, enabled = addingName == null && options.isNotEmpty())
    if (addingName != null) M13Hint("正在新增$addingName…")
    if (addError != null) {
        Spacer(Modifier.height(6.dp))
        M5Banner(addError!!, kind = M5BannerKind.ERROR)
    }
    if (fromId != null && toId != null && fromId == toId) {
        Text("转出和转入账户不能相同；请改选一个不同的现金账户。", color = c.danger, fontSize = 11.sp, modifier = Modifier.padding(top = 5.dp))
    }
}

@Composable
private fun CorrectionPreviewLine(label: String, value: String) {
    val c = LocalM5Colors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Text(label, color = c.muted, fontSize = 12.sp, modifier = Modifier.width(70.dp))
        Text(value, color = c.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp, modifier = Modifier.weight(1f))
    }
}

private fun correctionRunwayLabel(days: Int?): String = if (days == null) "观察数据不足" else "约 $days 天"

/** 纠正前后的真实预演（来自引擎，不写库）：总现金、账户变化、今日已用、额度、今天还能花、跑道。 */
@Composable
internal fun CorrectionPreviewBlock(p: TransferCorrectionPreview) {
    val c = LocalM5Colors.current
    M5FlatCard(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(14.dp)) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("纠正后（按当前账本预演，不写库）", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (p.cashBeforeCents == p.cashAfterCents) {
                    M5Tag("总现金不变", color = c.positive, background = c.positive.copy(alpha = 0.12f))
                }
            }
            Spacer(Modifier.height(6.dp))
            CorrectionPreviewLine(
                "总现金",
                if (p.cashBeforeCents == p.cashAfterCents) "${M5Format.yuan(p.cashBeforeCents)}（不变）"
                else "${M5Format.yuan(p.cashBeforeCents)} → ${M5Format.yuan(p.cashAfterCents)}"
            )
            val accountText = if (p.accountDeltas.isEmpty()) "无账户余额变化" else p.accountDeltas.joinToString("；") { d ->
                val delta = d.afterCents - d.beforeCents
                "${d.name} ${if (delta > 0) "+" else ""}${M5Format.signedMoney(delta)}"
            }
            CorrectionPreviewLine("账户变化", accountText)
            if (p.budgetApplicable) {
                CorrectionPreviewLine("今日已用", "${M5Format.yuan(p.spentBeforeCents)} → ${M5Format.yuan(p.spentAfterCents)}")
                CorrectionPreviewLine("今日额度", "${M5Format.yuan(p.planBeforeCents)} → ${M5Format.yuan(p.planAfterCents)}")
                CorrectionPreviewLine("今天还能花", "${M5Format.yuan(p.remainingBeforeCents)} → ${M5Format.yuan(p.remainingAfterCents)}")
                CorrectionPreviewLine("资金跑道", "${correctionRunwayLabel(p.runwayDaysBefore)} → ${correctionRunwayLabel(p.runwayDaysAfter)}")
            } else {
                Spacer(Modifier.height(4.dp))
                Text(
                    "当前没有生效中的预算（需先完成信用确认/周期设置），今日已用、额度与跑道不适用；总现金与账户余额按上面重算。",
                    color = c.muted, fontSize = 11.sp, lineHeight = 16.sp
                )
            }
            if (p.warnings.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                p.warnings.forEach { w ->
                    Text("· $w", color = c.warning, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
    }
}

@Composable
private fun CorrectionCandidateCard(cand: TransferCorrectionCandidate, today: Long, onSelect: () -> Unit) {
    val c = LocalM5Colors.current
    val cardShape = RoundedCornerShape(22.dp)
    M5Card(
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(cardShape).m5Pressable(shape = cardShape) { onSelect() },
        padding = PaddingValues(14.dp)
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    M5Tag("疑似误记对", color = c.warning, background = c.warning.copy(alpha = 0.12f))
                    if (cand.incomeSourceLabel == "自动记账" || cand.expenseSourceLabel == "自动记账") M5Tag("自动记账")
                }
                Text("相隔 ${correctionGapText(cand.timeGapMs)}", color = c.muted, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                M5Icon("salary", tint = c.positive, size = 17.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        "收入 · ${cand.incomeTitle}", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        listOfNotNull(
                            cand.incomeAccountName, cand.incomeSourceLabel,
                            M5Format.relativeTime(cand.incomeOccurredAt, today),
                            cand.incomeSourceLabels.takeIf { it.isNotEmpty() }?.joinToString("/")
                        ).joinToString(" · "),
                        color = c.muted, fontSize = 10.5.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Text("+${M5Format.yuan(cand.amountCents)}", color = c.positive, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                M5Icon("shopping", tint = c.sub, size = 17.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        "支出 · ${cand.expenseTitle}", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        listOfNotNull(
                            cand.expenseAccountName, cand.expenseSourceLabel,
                            M5Format.relativeTime(cand.expenseOccurredAt, today),
                            cand.expenseSourceLabels.takeIf { it.isNotEmpty() }?.joinToString("/")
                        ).joinToString(" · "),
                        color = c.muted, fontSize = 10.5.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Text("−${M5Format.yuan(cand.amountCents)}", color = c.ink, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(c.softSurface).padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                M5Icon("transfer", tint = c.accent, size = 15.dp)
                Text(cand.suggestionReason, color = c.sub, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
            }
            cand.warning?.let { w ->
                Text("· $w", color = c.warning, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 6.dp))
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                Text("核对并纠正 ›", color = c.accent, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun CorrectionOptionRow(option: CorrectionTxOption, selected: Boolean, today: Long, onClick: () -> Unit) {
    val c = LocalM5Colors.current
    val itemShape = RoundedCornerShape(13.dp)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(itemShape)
            .background(if (selected) c.brand.copy(alpha = 0.10f) else c.softSurface)
            .m5Pressable(shape = itemShape) { onClick() }
            .border(1.dp, if (selected) c.brand else c.line.copy(alpha = 0.6f), RoundedCornerShape(13.dp))
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    option.title, color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                )
                if (selected) M5Tag("已选")
            }
            Text(
                listOfNotNull(
                    option.accountName, option.sourceLabel,
                    M5Format.relativeTime(option.occurredAt, today),
                    option.sourceLabels.takeIf { it.isNotEmpty() }?.joinToString("/")
                ).joinToString(" · "),
                color = c.muted, fontSize = 10.5.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Text(
            M5Format.txSigned(option.type, option.amountCents),
            color = if (option.type == TxType.INCOME) c.positive else c.ink,
            fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1
        )
    }
}

/**
 * 账务纠正向导（Ledger 顶部/候选横幅进入）：
 * 第 1 步：从候选误记对中选择（或手动选两笔已入账记录）；
 * 第 2 步：选择转出/转入现金账户（不足可内联新增）→ 查看 before/after 预演 → 确认纠正。
 * 所有写入都走 repo.correctCashPairToTransfer（单事务、校验失败回滚）；UI 不伪造结果。
 */
@Composable
private fun CorrectionWizardSheetContent(
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit
) {
    val c = LocalM5Colors.current
    val live by repo.dashboard.collectAsState()
    val today = remember { M5Format.epochDay() }
    var step by remember { mutableStateOf(0) }
    var candidates by remember { mutableStateOf<List<TransferCorrectionCandidate>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var manualMode by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf<CorrectionPairOptions?>(null) }
    var optionsLoading by remember { mutableStateOf(false) }
    var manualIncomeId by remember { mutableStateOf<Long?>(null) }
    var manualExpenseId by remember { mutableStateOf<Long?>(null) }
    var manualError by remember { mutableStateOf<String?>(null) }
    var manualBusy by remember { mutableStateOf(false) }
    var manualProbeKey by remember { mutableStateOf(0) }
    var selection by remember { mutableStateOf<CorrectionSelection?>(null) }
    var fromId by remember { mutableStateOf<Long?>(null) }
    var toId by remember { mutableStateOf<Long?>(null) }
    var preview by remember { mutableStateOf<TransferCorrectionPreview?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }

    LaunchedEffect(reloadKey) {
        loading = true
        loadError = null
        runCatching { repo.findTransferCorrectionCandidates() }
            .onSuccess { candidates = it }
            .onFailure { loadError = it.message ?: "读取候选失败" }
        loading = false
    }
    LaunchedEffect(manualMode, reloadKey) {
        if (!manualMode) return@LaunchedEffect
        optionsLoading = true
        manualError = null
        runCatching { repo.findCorrectionPairOptions() }
            .onSuccess { options = it }
            .onFailure { manualError = it.message ?: "读取可纠正记录失败" }
        optionsLoading = false
    }

    fun selectCandidate(cand: TransferCorrectionCandidate) {
        selection = CorrectionSelection(
            incomeTxId = cand.incomeTxId,
            expenseTxId = cand.expenseTxId,
            amountCents = cand.amountCents,
            occurredAt = cand.occurredAt,
            incomeLine = "收入 · ${cand.incomeTitle} · ${cand.incomeAccountName}",
            expenseLine = "支出 · ${cand.expenseTitle} · ${cand.expenseAccountName}"
        )
        val activeIds = live.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }.map { it.id }.toSet()
        fromId = cand.suggestedFromAccountId?.takeIf { it in activeIds }
        toId = cand.suggestedToAccountId?.takeIf { it in activeIds && it != fromId }
        error = null
        preview = null
        previewError = null
        step = 1
    }

    // 手动选好两笔后自动校验并给出建议账户；校验失败留在手选步骤并显示原因。
    LaunchedEffect(manualIncomeId, manualExpenseId, manualMode, manualProbeKey) {
        val inc = manualIncomeId
        val exp = manualExpenseId
        if (!manualMode || inc == null || exp == null || step != 0) return@LaunchedEffect
        manualBusy = true
        manualError = null
        runCatching { repo.suggestTransferCorrectionAccounts(inc, exp) }
            .onSuccess { s ->
                val opts = options
                val incOpt = opts?.incomes?.firstOrNull { it.txId == s.incomeTxId }
                val expOpt = opts?.expenses?.firstOrNull { it.txId == s.expenseTxId }
                val activeIds = live.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }.map { it.id }.toSet()
                selection = CorrectionSelection(
                    incomeTxId = s.incomeTxId,
                    expenseTxId = s.expenseTxId,
                    amountCents = s.amountCents,
                    occurredAt = s.occurredAt,
                    incomeLine = "收入 · ${incOpt?.title ?: "收入"} · ${incOpt?.accountName ?: ""}",
                    expenseLine = "支出 · ${expOpt?.title ?: "现金支出"} · ${expOpt?.accountName ?: ""}"
                )
                fromId = s.suggestedFromAccountId?.takeIf { it in activeIds }
                toId = s.suggestedToAccountId?.takeIf { it in activeIds && it != fromId }
                error = null
                preview = null
                previewError = null
                step = 1
            }
            .onFailure { e -> manualError = e.message ?: "这两笔不能合并为内部转账" }
        manualBusy = false
    }

    // 预演：进入确认步且转出/转入都已选、不同。
    LaunchedEffect(step, selection, fromId, toId) {
        if (step != 1) return@LaunchedEffect
        val sel = selection ?: return@LaunchedEffect
        val f = fromId
        val t = toId
        if (f == null || t == null || f == t) {
            preview = null
            previewError = null
            previewLoading = false
            return@LaunchedEffect
        }
        previewLoading = true
        previewError = null
        runCatching { repo.previewTransferCorrection(sel.incomeTxId, sel.expenseTxId, f, t, occurredAt = null) }
            .onSuccess { preview = it; previewError = null }
            .onFailure { preview = null; previewError = it.message ?: "无法预演这次纠正" }
        previewLoading = false
    }

    fun confirm() {
        if (busy) return
        val sel = selection ?: return
        val f = fromId
        val t = toId
        if (f == null || t == null) {
            error = "请选择转出账户和转入账户"
            return
        }
        if (f == t) {
            error = "转出和转入账户不能相同"
            return
        }
        if (preview == null || previewError != null) {
            error = previewError ?: "请等待预演完成后再确认"
            return
        }
        busy = true
        error = null
        scope.launch {
            runCatching { repo.correctCashPairToTransfer(sel.incomeTxId, sel.expenseTxId, f, t, occurredAt = null) }
                .onSuccess {
                    busy = false
                    close()
                    ui.toast("已纠正为内部转账 ${M5Format.yuan(sel.amountCents)}；原记录已撤销并保留修订")
                }
                .onFailure { e ->
                    busy = false
                    error = e.message ?: "纠正失败，当前账本未改变"
                    runCatching { repo.findTransferCorrectionCandidates() }.onSuccess { candidates = it }
                }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        if (step == 0) {
            Text(
                "把已入账的误记「收入 + 支出」合并为一笔内部转账。原两笔会标记为已撤销并保留修订记录；总现金不变，今日已用、今日额度、今天还能花与跑道按最新账本重算。只对确实是同一笔资金划转（如银行卡→微信零钱充值）的记录使用。",
                color = c.muted, fontSize = 12.sp, lineHeight = 19.sp
            )
            Spacer(Modifier.height(10.dp))
            if (manualMode) {
                Text("手动选择两笔已入账记录", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "只支持：金额相同、时间相差不超过 24 小时，且未关联退款/固定支出/应急金/信用/待处理的一笔收入和一笔现金支出。",
                    color = c.muted, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 3.dp)
                )
                Spacer(Modifier.height(4.dp))
                M5Link("返回候选列表", onClick = { manualMode = false; manualError = null }, icon = null)
                if (manualBusy) {
                    Text("正在核对这两笔记录…", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
                }
                if (manualError != null) {
                    M5Banner(manualError!!, kind = M5BannerKind.WARN)
                }
                if (optionsLoading && options == null) {
                    Text("正在读取可纠正的已入账记录…", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
                } else {
                    val opts = options
                    if (opts == null) {
                        if (!optionsLoading && manualError == null) {
                            M5Banner("没有读取到可纠正的记录；请重试或先回到账本。", kind = M5BannerKind.WARN)
                        }
                    } else {
                        Spacer(Modifier.height(6.dp))
                        if (opts.incomes.isEmpty() && opts.expenses.isEmpty()) {
                            M5Banner("账本里目前没有可纠正的已入账收入或现金支出。", kind = M5BannerKind.WARN)
                        }
                        if (opts.incomes.isNotEmpty()) {
                            Text("① 选择一笔误记为收入的记录", color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(3.dp))
                            opts.incomes.forEach { option ->
                                CorrectionOptionRow(option, selected = manualIncomeId == option.txId, today = today) {
                                    manualIncomeId = if (manualIncomeId == option.txId) null else option.txId
                                    manualError = null
                                }
                            }
                        } else {
                            Text("账本里没有可纠正的已入账收入记录。", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                        if (opts.expenses.isNotEmpty()) {
                            Text("② 选择一笔误记为现金支出的记录", color = c.sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(3.dp))
                            opts.expenses.forEach { option ->
                                CorrectionOptionRow(option, selected = manualExpenseId == option.txId, today = today) {
                                    manualExpenseId = if (manualExpenseId == option.txId) null else option.txId
                                    manualError = null
                                }
                            }
                        } else {
                            Text("账本里没有可纠正的已入账现金支出记录。", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
                        }
                        if (manualIncomeId != null && manualExpenseId != null) {
                            Spacer(Modifier.height(8.dp))
                            M5Button(
                                text = "校验并继续核对这两笔",
                                icon = "check",
                                kind = M5ButtonKind.SECONDARY,
                                onClick = { if (!manualBusy) manualProbeKey += 1 },
                                enabled = !manualBusy,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                M5Button(text = "先不处理", kind = M5ButtonKind.OUTLINE, onClick = { if (!busy) close() }, enabled = !busy, modifier = Modifier.fillMaxWidth())
            } else {
                when {
                    loading -> Text("正在查找疑似误记的收入+支出…", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 10.dp))
                    loadError != null -> {
                        M5Banner(loadError!!, kind = M5BannerKind.ERROR)
                        M5Link("重新读取", onClick = { reloadKey += 1 }, icon = "refresh")
                    }
                    candidates.isEmpty() -> {
                        M5FlatCard(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(14.dp)) {
                            Column(Modifier.fillMaxWidth()) {
                                Text("未发现可自动识别的误记对", color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    "系统只列出：金额相同、时间相差不超过 24 小时，且未关联退款/固定支出/应急金/信用/待处理的已入账收入与现金支出。\n" +
                                        "若你的误记记录不在这里：可以手动选择两笔已入账记录；也可以先忽略，在账本里手动补记一笔内部转账并撤销原记录（原记录与修订会保留）。",
                                    color = c.muted, fontSize = 11.5.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                    }
                    else -> {
                        Text(
                            "请选择要纠正的一对记录（按自动记账、银行/钱包证据与时间接近程度排序）：",
                            color = c.sub, fontSize = 12.sp, lineHeight = 18.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        candidates.forEach { cand ->
                            CorrectionCandidateCard(cand, today) { selectCandidate(cand) }
                        }
                    }
                }
                if (!loading && loadError == null) {
                    Spacer(Modifier.height(4.dp))
                    M5Link("没找到？手动选择两笔已入账记录", onClick = { manualMode = true; manualError = null }, icon = "edit")
                }
                Spacer(Modifier.height(6.dp))
                M5Button(text = "先不处理", kind = M5ButtonKind.OUTLINE, onClick = { if (!busy) close() }, enabled = !busy, modifier = Modifier.fillMaxWidth())
            }
        } else {
            val sel = selection
            if (sel != null) {
                Text("第 2 步 / 共 2 步 · 核对并选择账户", color = c.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                M5FlatCard(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(14.dp)) {
                    Column(Modifier.fillMaxWidth()) {
                        Text("将撤销这两笔误记记录", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            M5Tag("撤销", color = c.warning, background = c.warning.copy(alpha = 0.12f))
                            Text(sel.incomeLine, color = c.ink, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.weight(1f))
                            Text("+${M5Format.yuan(sel.amountCents)}", color = c.positive, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            M5Tag("撤销", color = c.warning, background = c.warning.copy(alpha = 0.12f))
                            Text(sel.expenseLine, color = c.ink, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.weight(1f))
                            Text("−${M5Format.yuan(sel.amountCents)}", color = c.ink, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                        Spacer(Modifier.height(8.dp))
                        M5Divider()
                        Spacer(Modifier.height(8.dp))
                        val fName = live.accountViews.firstOrNull { it.id == fromId }?.name
                        val tName = live.accountViews.firstOrNull { it.id == toId }?.name
                        val transferLine = if (fName != null && tName != null && fromId != toId) "（$fName → $tName）" else ""
                        Text("将生成：一笔内部转账 ${M5Format.yuan(sel.amountCents)}$transferLine", color = c.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "原记录标记为已撤销（保留修订记录）；来源记录与通知关联移到新转账；收入/支出统计不再包含原两笔；不会产生新的收入或支出。",
                            color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                M5CashAccountPairSection(
                    repo = repo, scope = scope, ui = ui,
                    fromId = fromId, toId = toId,
                    onFrom = { fromId = it; error = null },
                    onTo = { toId = it; error = null },
                    fromLabel = "转出账户（真实资金流出方，如银行卡）",
                    toLabel = "转入账户（真实资金流入方，如微信零钱）"
                )
                Spacer(Modifier.height(6.dp))
                when {
                    previewLoading -> Text("正在按最新账本预演…", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
                    previewError != null -> M5Banner(previewError!!, kind = M5BannerKind.WARN)
                    preview != null -> CorrectionPreviewBlock(preview!!)
                    fromId == null || toId == null -> Text(
                        "请选择转出与转入账户后查看纠正后的变化。",
                        color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp)
                    )
                    fromId == toId -> Text(
                        "转出和转入账户不能相同；请改选一个不同的现金账户。",
                        color = c.danger, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp)
                    )
                }
                if (error != null) {
                    Spacer(Modifier.height(6.dp))
                    M5Banner(error!!, kind = M5BannerKind.ERROR)
                }
                Spacer(Modifier.height(12.dp))
                val canConfirm = !busy && preview != null && previewError == null && fromId != null && toId != null && fromId != toId
                M5Button(
                    text = if (busy) "纠正中…" else "确认纠正为内部转账",
                    icon = "check",
                    onClick = { confirm() },
                    enabled = canConfirm,
                    loading = busy,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M5Button(
                        text = "重新选择",
                        kind = M5ButtonKind.SECONDARY,
                        onClick = { if (!busy) { error = null; step = 0 } },
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    )
                    M5Button(
                        text = "先不处理",
                        kind = M5ButtonKind.OUTLINE,
                        onClick = { if (!busy) close() },
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    )
                }
                Text(
                    "确认后不能重复纠正；旧记录仍可在账本中查看（已撤销）并在详情里查看修订记录。",
                    color = c.muted, fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}
