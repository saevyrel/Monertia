package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.budget.ForwardBudget
import com.monertia.core.model.AccountKind
import com.monertia.core.model.BudgetCycleStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate

@Composable
fun M6StartScreen(state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    M6StartForm(state, repo, scope, ui, first = false, onBack = ui.back)
}

/** Both first use and later calibration show the actual engine projection before any write. */
@Composable
internal fun M6StartForm(
    state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui,
    first: Boolean, onBack: () -> Unit
) {
    val c = LocalM5Colors.current
    val today = M5Format.epochDay()
    val closed = state.cycle?.status == BudgetCycleStatus.CLOSED
    val credit = when (state.creditCompleteness) {
        CreditCompleteness.CONFIRMED_NONE -> "无信用欠款"
        CreditCompleteness.COMPLETE -> "已核对"
        CreditCompleteness.ESTIMATED -> "估算"
        CreditCompleteness.UNKNOWN -> "待确认"
        else -> "待核对"
    }
    var cashText by rememberSaveable {
        val ids = state.accounts.filter { it.includeInAvailable && it.kind == AccountKind.CASH && !it.archived }
            .map { it.id }.toSet()
        val total = state.accountViews.filter { it.id in ids }
            .fold(java.math.BigInteger.ZERO) { sum, row -> sum + row.balanceCents.toBigInteger() }
        mutableStateOf(if (ids.isEmpty() || total.signum() < 0 || total.bitLength() > 63) "" else m6EditableYuan(total.toLong()))
    }
    var daysText by rememberSaveable {
        mutableStateOf(if (state.cycle == null) "30" else m6CurrentDays(state, today).toString())
    }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val cash = M5Format.parseYuan(cashText)
    val days = daysText.toIntOrNull()?.takeIf { it in 1..3660 }
    val valid = cash != null && days != null && !closed
    var preview by remember(cash, days, state.loadedAt, retry) { mutableStateOf<ReferenceBudgetPreview?>(null) }
    var problem by remember(cash, days, state.loadedAt, retry) { mutableStateOf<String?>(null) }
    LaunchedEffect(cash, days, state.loadedAt, retry) {
        if (cash == null || days == null || closed) return@LaunchedEffect
        delay(180)
        try {
            preview = repo.previewReferenceBudget(cash, days)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            problem = e.message ?: "预览失败，请重试"
        }
    }
    val result = preview
    val dayOptions = listOf(7, 15, 30)
    val creditUnknown = state.creditCompleteness == CreditCompleteness.UNKNOWN
    val pendingCredit = state.creditCompleteness in listOf(CreditCompleteness.INCOMPLETE, CreditCompleteness.LEGACY) &&
        (state.credit?.totals?.deltaCents ?: 0L) != 0L
    val estimate = result?.estimated == true || state.creditCompleteness in
        listOf(CreditCompleteness.LEGACY, CreditCompleteness.INCOMPLETE, CreditCompleteness.ESTIMATED)
    val mode = result?.settings?.mode ?: state.preferences.settings?.mode ?: ForwardBudget.Mode.BALANCED
    val note = when {
        closed -> "本期已结束，请从周期记录开启新周期"
        cashText.isNotBlank() && cash == null -> "请输入有效金额，最多两位小数"
        daysText.isNotBlank() && days == null -> "请输入 1 至 3660 天"
        else -> failure ?: problem
    }
    fun save(skip: Boolean) {
        if (busy || (!skip && result == null)) return
        busy = true
        failure = null
        scope.launch {
            try {
                if (skip) m6SkipFirstRun(repo)
                else if (result != null) repo.setReferenceBudget(result.cashCents, result.days, reviewed = result)
                if (!first) {
                    ui.back()
                    ui.toast("已更新参考额度")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failure = e.message ?: "保存失败，请重新核对"
                retry++
            } finally { busy = false }
        }
    }
    BackHandler(enabled = first || busy) { if (!busy) onBack() }
    Column(Modifier.fillMaxSize().background(c.bg).imePadding()) {
        M5FixedTopBar(if (first) "初次预算" else "设置参考额度", { if (!busy) onBack() })
        M13Form(if (first) "开始使用" else "保存参考额度", { save(false) },
            enabled = result != null && valid, busy = busy, error = note) {
            Column(Modifier.fillMaxWidth().m13Paper().padding(horizontal = 18.dp, vertical = 17.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    M13Hint("今日可用预览", Modifier.weight(1f))
                    M13Hint(when {
                        creditUnknown -> "信用待确认"
                        estimate -> "${mode.title} · 估算"
                        else -> mode.title
                    })
                }
                M13Amount(if (result != null && !creditUnknown && !pendingCredit) M5Format.signedMoney(result.remaining) else "—",
                    Modifier.fillMaxWidth().padding(vertical = 6.dp), 37f)
                M13Hint(when {
                    closed -> "请先开启新周期"
                    creditUnknown -> "确认信用情况后显示日额。"
                    pendingCredit -> "待核欠款 ${M5Format.signedMoney(state.credit?.totals?.deltaCents ?: 0L)}，请核对还款日。"
                    result != null -> "预计至 ${LocalDate.ofEpochDay(result.end)}"
                    valid && problem == null -> "正在试算…"
                    else -> "填写可用资金和天数，含今天。"
                })
                if (problem != null) M5Link("重新试算", { retry++ })
            }
            M13Fields {
                M5Input(cashText, { cashText = it; failure = null }, "手头可用资金", "例如 1500.00",
                    Modifier.fillMaxWidth(), KeyboardType.Decimal, enabled = !busy && !closed)
                M5Divider()
                M5Input(daysText, { daysText = it; failure = null }, "还要用多少天", "含今天",
                    Modifier.fillMaxWidth(), KeyboardType.Number, enabled = !busy && !closed)
                M13Segments(dayOptions.map { "$it 天" }, dayOptions.indexOf(days), inset = true, enabled = !busy && !closed) {
                    daysText = dayOptions[it].toString()
                    failure = null
                }
                Column {
                    val accountName = result?.accountName ?: state.accountViews.firstOrNull { it.isDefault }?.name
                        ?: MonertiaRepository.DEFAULT_CASH_NAME
                    M13Fact("$accountName 校准后", result?.let { M5Format.signedMoney(it.target) } ?: "—",
                        first = true, minHeight = 37.dp)
                    M13Fact("额外保护金", M5Format.yuan(result?.settings?.protection ?: state.preferences.settings?.protection ?: 0L),
                        minHeight = 37.dp)
                    if (result != null && result.due > 0L) M13Fact("信用预留", M5Format.yuan(result.due), minHeight = 37.dp)
                    if (result != null && result.target < 0L) {
                        Text("总资金低于其他账户合计，$accountName 将变为负余额。", color = c.danger,
                            fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)
                    }
                    M13Hint("按现金总额校准默认账户，其他账户不变。", Modifier.padding(top = 3.dp))
                }
            }
            M13Group {
                M13Row("credit", "信用情况", note = credit, tone = M13Tone.Mint, first = true, minHeight = 62.dp) {
                    if (!busy) ui.go(M5Route.Credit)
                }
                M13Row("plus", "添加信用产品", tone = M13Tone.Mint, minHeight = 58.dp) {
                    if (!busy) ui.sheet.showForm("添加信用产品") { done -> CreditAddProductSheet(repo, scope, ui, done) }
                }
                if (!first) M13Row("calendar", "调整预留", tone = M13Tone.Mint, minHeight = 58.dp) {
                    if (!busy) ui.go(M5Route.Reserve)
                }
                if (closed) M13Row("clock", "周期记录", tone = M13Tone.Mint) { ui.go(M5Route.Cycles) }
            }
            if (first) M5Button("暂不设预算", { save(true) }, Modifier.fillMaxWidth().heightIn(min = 48.dp),
                kind = M5ButtonKind.LINK, enabled = !busy)
        }
    }
}

/** Create the default cash account and publish first use together, including credit-first setup. */
internal suspend fun m6SkipFirstRun(repo: MonertiaRepository) {
    val before = repo.dashboard.value
    if (before.accounts.none { it.kind == AccountKind.CASH }) {
        repo.m6SkipOnboarding(initialBudget = ForwardBudget.Settings(), allowFirstRunCredit = true)
    } else if (!before.onboarded) {
        repo.skipOnboarding()
    }
}
