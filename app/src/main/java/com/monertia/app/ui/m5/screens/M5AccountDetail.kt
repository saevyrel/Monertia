package com.monertia.app.ui.m5.screens

import com.monertia.app.data.*
import com.monertia.app.data.backup.*
import com.monertia.app.ui.m5.*

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.AccountDetailView
import com.monertia.app.data.DashboardState
import com.monertia.app.data.LedgerFilter
import com.monertia.app.data.ManageAccountType
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.TxListItem
import com.monertia.app.data.accountDetailView
import com.monertia.app.data.archiveAccount
import com.monertia.app.data.ledgerPage
import com.monertia.app.data.renameAccount
import com.monertia.app.data.setDefaultCashAccount
import com.monertia.app.data.unarchiveAccount
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Chip
import com.monertia.app.ui.m5.M5Divider
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Input
import com.monertia.app.ui.m5.M5KV
import com.monertia.app.ui.m5.M5Link
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SectionHeader
import com.monertia.app.ui.m5.M5Tag
import com.monertia.app.ui.m5.M5TxRow
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun M5AccountDetailScreen(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    accountId: Long
) {
    val c = LocalM5Colors.current
    val today = remember { M5Format.epochDay() }
    var detail by remember { mutableStateOf<AccountDetailView?>(null) }
    var recent by remember { mutableStateOf<List<TxListItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(accountId, state.loadedAt, tick) {
        runCatching { repo.accountDetailView(accountId) }
            .onSuccess { detail = it; loadError = null }
            .onFailure { loadError = it.message ?: "读取账户失败" }
        runCatching { repo.ledgerPage(LedgerFilter(accountId = accountId), null, null, 20) }
            .onSuccess { recent = it.items }
        loaded = true
    }

    val d = detail
    val title = "账户详情"

    Column(Modifier.fillMaxSize().background(c.bg).navigationBarsPadding()) {
        M5DataTopBar(title = title, onBack = { ui.back() })
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(top = 6.dp, bottom = 24.dp)) {
            if (error != null) {
                M5Banner(error!!, kind = M5BannerKind.ERROR)
                Spacer(Modifier.height(4.dp))
            }
            if (notice != null) {
                M5Banner(notice!!, kind = M5BannerKind.INFO)
                Spacer(Modifier.height(4.dp))
            }
            if (loadError != null) {
                M5Banner(loadError!!, kind = M5BannerKind.ERROR)
                Spacer(Modifier.height(4.dp))
            }
            if (!loaded) {
                Text("正在打开…", color = c.muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 24.dp))
            } else if (d == null) {
                M5Banner("账户不存在或已被删除；请返回账户列表刷新。", kind = M5BannerKind.WARN)
            } else {
                val isCredit = d.kind == AccountKind.CREDIT.name
                val status = when {
                    d.archived -> "已归档"
                    d.isDefault -> "默认账户"
                    else -> "正常"
                }
                CashOverview(d.name, (if (isCredit) "信用" else ManageAccountType.fromKey(d.type).label) +
                    " · $status", d.balanceCents)
                Spacer(Modifier.height(16.dp))
                if (d.archived) {
                    M13Hint("${d.archivedAt?.let { M5Format.dateTimeShort(it) }.orEmpty()} 已归档，历史记录保留。")
                }
                fun changeDefault(restore: Boolean) {
                    if (busy) return
                    busy = true
                    error = null
                    notice = null
                    scope.launch {
                        runCatching {
                            if (restore) repo.unarchiveAccount(accountId)
                            else repo.setDefaultCashAccount(accountId)
                        }.onSuccess {
                            notice = if (restore) "已恢复账户" else "已设为默认资金账户"
                            tick++
                        }.onFailure { error = it.message ?: "操作失败" }
                        busy = false
                    }
                }
                M13Group {
                    if (d.archived) {
                        M13Row("refresh", "恢复账户", tone = M13Tone.Mint, first = true, minHeight = 60.dp) {
                            changeDefault(true)
                        }
                    } else {
                        M13Row("edit", "修改名称", tone = M13Tone.Mint, first = true, minHeight = 60.dp) {
                            if (!busy) openRenameSheet(d, repo, scope, ui)
                        }
                        if (isCredit) {
                            M13Row("credit", "信用管理", tone = M13Tone.Violet, minHeight = 60.dp) { ui.go(M5Route.Credit) }
                        } else {
                            M13Row("target", "核对全部余额", tone = M13Tone.Mint, minHeight = 60.dp) { ui.go(M5Route.Reconcile) }
                            if (!d.isDefault) M13Row("check", "设为默认", tone = M13Tone.Mint, minHeight = 60.dp) {
                                changeDefault(false)
                            }
                        }
                        M13Row("layers", "归档账户", tone = M13Tone.Mint, minHeight = 60.dp) {
                            if (!busy) openArchiveSheet(d, state, repo, scope, ui, onArchived = ui.back)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                M13Section("近期流水") { M13Hint("共 ${d.totalCount} 笔") }
                if (recent.isEmpty()) M13Hint("暂无流水") else M13Group {
                    recent.forEachIndexed { i, item ->
                        if (i > 0) M5Divider(Modifier.padding(start = 50.dp))
                        M5TxRow(item, d.name, { ui.go(M5Route.TxDetail(item.id)) }, todayEpochDay = today)
                    }
                }
            }
        }
        if (d != null) M13Footer {
            M13FooterAction("查看账本") { ui.openLedgerFilter("account/$accountId") }
        }
    }
}

private fun openRenameSheet(d: AccountDetailView, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    ui.sheet.showForm("修改账户名称") { close ->
        key("m5-rename-account", d.accountId) {
            RenameAccountSheetContent(d, repo, scope, ui, close)
        }
    }
}

@Composable
private fun RenameAccountSheetContent(
    d: AccountDetailView,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit
) {
    val c = LocalM5Colors.current
    var name by remember { mutableStateOf(d.name) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun submit() {
        if (busy) return
        val trimmed = name.trim()
        if (trimmed.isEmpty()) { error = "请填写账户名称"; return }
        if (trimmed.length > 20) { error = "账户名称最多 20 个字"; return }
        busy = true; error = null
        scope.launch {
            runCatching { repo.renameAccount(d.accountId, trimmed) }
                .onSuccess { busy = false; close(); ui.toast("已改名") }
                .onFailure { error = it.message ?: "改名失败，请重试"; busy = false }
        }
    }

    M13Form("保存名称", ::submit, enabled = name.isNotBlank(), busy = busy, error = error) {
        M13Fields {
            M5Input(name, { name = it.take(20); error = null }, label = "账户名称", placeholder = "最多 20 个字")
            M13Hint("历史记录会沿用新名称。")
        }
    }
}

private fun openArchiveSheet(
    d: AccountDetailView,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    onArchived: () -> Unit
) {
    ui.sheet.showForm("归档账户") { close ->
        key("m5-archive-account", d.accountId) {
            ArchiveAccountSheetContent(d, state, repo, scope, ui, close, onArchived)
        }
    }
}

@Composable
private fun ArchiveAccountSheetContent(
    d: AccountDetailView,
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    close: () -> Unit,
    onArchived: () -> Unit
) {
    val c = LocalM5Colors.current
    val isCredit = d.kind == AccountKind.CREDIT.name
    val otherCash = state.accountViews.filter { it.kind == AccountKind.CASH && !it.archived && it.id != d.accountId }
    var moveToId by remember { mutableStateOf(otherCash.firstOrNull()?.id) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val needMove = !isCredit && d.balanceCents > 0
    val blockedNoTarget = needMove && otherCash.isEmpty()
    val negativeCash = !isCredit && d.balanceCents < 0

    fun submit() {
        if (busy) return
        if (blockedNoTarget) { error = "没有其他有效现金账户可接收余额；请先添加一个现金账户，或把余额花掉/对账后再归档。"; return }
        if (needMove && moveToId == null) { error = "请选择要转入余额的其他现金账户"; return }
        busy = true; error = null
        scope.launch {
            runCatching { repo.archiveAccount(d.accountId, if (needMove) moveToId else null) }
                .onSuccess {
                    busy = false
                    close()
                    ui.toast("账户已归档，历史流水仍保留可查")
                    onArchived()
                }
                .onFailure { error = it.message ?: "归档失败，账户状态未改变"; busy = false }
        }
    }

    val blocker = when {
        negativeCash -> "余额为负，请先核对或补足余额"
        !isCredit && otherCash.isEmpty() -> "请先添加另一个现金账户"
        blockedNoTarget -> "请选择转入账户"
        else -> null
    }
    M13Form("归档账户", ::submit, enabled = blocker == null, busy = busy, error = error ?: blocker, destructive = true) {
        CashOverview(d.name, if (isCredit) "信用" else if (d.isDefault) "默认账户" else "现金账户", d.balanceCents)
        M13Fields {
            if (needMove && otherCash.isNotEmpty()) {
                M5SelectField("余额转入", otherCash.find { it.id == moveToId }?.balanceOption().orEmpty(),
                    otherCash.map { it.id.toString() to it.balanceOption() }, { moveToId = it.toLong(); error = null })
                M13Hint("生成内部转账，现金合计不变。")
            }
            if (isCredit) M13Hint("待还、溢缴、账单及分期需先结清。")
            if (d.isDefault && otherCash.isNotEmpty()) {
                val next = otherCash.firstOrNull { it.id == moveToId } ?: otherCash.first()
                M13Hint("归档后，${next.name} 将成为默认账户。")
                M13Fact("去账户列表更换默认账户", first = true) { if (!busy) { close(); ui.back() } }
            }
            M13Hint("归档后停用该账户，保留历史流水。可在归档账户中恢复。")
        }
    }
}
