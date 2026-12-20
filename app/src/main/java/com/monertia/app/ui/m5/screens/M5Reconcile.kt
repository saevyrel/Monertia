package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import com.monertia.core.model.SafeMoneyMath
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

private fun diffText(diff: Long): String = (if (diff > 0) "+" else "") + M5Format.signedMoney(diff)

internal fun parseBalanceInput(text: String): Long? {
    val t = text.trim().replace('−', '-')
    if (!Regex("-?[0-9]+([.][0-9]{0,2})?").matches(t)) return null
    return runCatching { t.toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
        ?.takeIf { SafeMoneyMath.isWithinCeiling(it) }
}

@Composable
fun M5ReconcileScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val cash = state.accountViews.filter { it.kind == AccountKind.CASH && !it.archived }
    val book = cash.associate { it.id to it.balanceCents }
    var texts by remember { mutableStateOf(mapOf<Long, String>()) }
    // Only edited fields are drafts. A refresh must not overwrite a partially typed amount.
    val values = book.mapValues { (id, amount) -> parseBalanceInput(texts[id] ?: plainYuan(amount)) }
    val valid = values.values.none { it == null }
    val actual = values.mapNotNull { (id, amount) -> amount?.let { id to it } }.toMap()
    val before = runCatching { book.values.sumExactOf { it } }.getOrNull()
    val after = if (valid) runCatching { actual.values.sumExactOf { it } }.getOrNull() else null
    val diff = if (after == null || before == null) null else runCatching { Math.subtractExact(after, before) }.getOrNull()
    var previewBook by remember { mutableStateOf<Map<Long, Long>?>(null) }
    var previewActual by remember { mutableStateOf<Map<Long, Long>?>(null) }
    var projected by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val preview = previewBook != null && previewBook == book && previewActual == actual
    val changed = cash.count { it.balanceCents != values[it.id] }
    val money: (Long?) -> String = { it?.let(M5Format::signedMoney) ?: "—" }

    fun edit() { previewBook = null; previewActual = null; error = null }
    val back = { if (!busy) { if (preview) edit() else ui.back() } }
    BackHandler(enabled = preview || busy, onBack = back)
    LaunchedEffect(book) {
        if (!busy && previewBook != null && !preview) {
            edit()
            error = "账面余额已变化，请重新核对"
        }
    }

    fun advance() {
        if (busy || diff == null || book.isEmpty()) return
        val confirm = preview
        busy = true
        error = null
        scope.launch {
            try {
                if (confirm) {
                    repo.reconcileCash(book, actual)
                    ui.toast(if (changed == 0) "已核对，余额一致" else "已校准 $changed 个账户")
                    ui.back()
                } else {
                    projected = repo.previewReconciliation(actual)
                    previewBook = book
                    previewActual = actual
                }
            } catch (e: Exception) {
                edit()
                error = e.message ?: "请重新核对余额"
                runCatching { repo.refresh() }
            } finally { busy = false }
        }
    }
    M5DataChildPage(if (preview) "核对预览" else "余额核对", back, footer = {
        if (cash.isNotEmpty()) M13Footer {
            M13FormError(error ?: if (valid && diff == null) "合计金额超出范围，请核对输入" else null)
            M13FooterAction(when {
                !preview -> "预览差异"
                changed == 0 -> "确认核对并保存"
                else -> "确认校准 $changed 个账户"
            }, enabled = diff != null && !busy, loading = busy, onClick = ::advance)
        }
    }) {
        if (cash.isEmpty()) {
            M5EmptyState("wallet", "还没有现金账户")
            M5Button("去账户与对账", { ui.go(M5Route.Accounts) })
            return@M5DataChildPage
        }
        Spacer(Modifier.height(6.dp))
        Column(Modifier.fillMaxWidth().m13Paper().padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                M13Hint("合计差额", Modifier.weight(1f))
                M13Hint("账面合计 ${money(before)}")
            }
            M13Amount(diff?.let(::diffText) ?: "—", Modifier.padding(vertical = 10.dp), 36f)
            M13Fact("校准后现金", money(after), first = true)
            if (preview) {
                val today = state.budget?.let { if (it.forward != null) it.m6TodayRemainingCents else it.remainingCents }
                if (projected != null) M13Fact("今天剩余", "${money(today)} → ${money(projected)}")
                M13Hint(if (changed == 0) "余额一致，仅记录本次核对。" else "$changed 个账户有变化。校准后重算预算，不计收支。")
            }
        }
        if (preview) {
            M13Section("逐户核对") { M5Link("返回修改", { if (!busy) edit() }, icon = null) }
            M13Group {
                cash.forEachIndexed { i, acc ->
                    val amount = actual.getValue(acc.id)
                    M13Fact(acc.name, diffText(amount - acc.balanceCents),
                        "${money(acc.balanceCents)} → ${money(amount)}", first = i == 0,
                        color = if (amount < acc.balanceCents) c.danger else c.ink)
                }
            }
        } else {
            cash.forEach { acc ->
                key(acc.id) {
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 16.dp, vertical = 14.dp)) {
                        Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(acc.name, Modifier.weight(1f), color = c.sub, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            M13Hint("账面 ${money(acc.balanceCents)}", Modifier.widthIn(max = 178.dp))
                        }
                        M5Input(texts[acc.id] ?: plainYuan(acc.balanceCents), {
                            texts = texts + (acc.id to it)
                            error = null
                        }, "实际余额", keyboardType = KeyboardType.Decimal, fontSize = 20.sp,
                            enabled = !busy, error = if (values[acc.id] == null) "请输入有效余额，最多两位小数" else null)
                        M13Fact("差额", actual[acc.id]?.let { diffText(it - acc.balanceCents) } ?: "—", first = true)
                    }
                }
            }
        }
        M13Group(Modifier.padding(top = 12.dp)) {
            M13Fact("核对日期", LocalDate.now().toString(), state.lastReconcileAt?.let { "上次核对 · ${M5Format.dateTimeShort(it)}" }.orEmpty(), first = true)
            M13Hint("按当前时点校准，可填负余额。", Modifier.padding(bottom = 12.dp))
        }
    }
}
