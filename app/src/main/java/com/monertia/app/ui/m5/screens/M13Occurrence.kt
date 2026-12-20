package com.monertia.app.ui.m5.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.M5Format.signedMoney
import com.monertia.app.ui.m5.M5Format.yuan
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.budget.Frequency
import com.monertia.core.budget.Occurrence
import com.monertia.core.model.AccountKind
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

private enum class ReviewStep(val label: String) {
    SUMMARY("本期收付核对"), MATCH("匹配流水"), ACTUAL("新增实际收付")
}

@Composable
internal fun OccurrenceScreen(state: DashboardState, repo: MonertiaRepository, ui: M5Ui, route: M5Route.ScheduleItem) {
    val cal = state.calendar
    val row = remember(cal, route) {
        cal?.takeUnless { it.damaged }?.let {
            it.throughMonth(route.original).rows.firstOrNull { r ->
                r.rule.id == route.ruleId && r.original == route.original
            }
        }
    }
    val c = LocalM5Colors.current
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.lerp(c.bg, c.ink, .08f))
        .padding(top = m5TopInsetPadding(12.dp))) {
        Column(Modifier.fillMaxSize().clip(RoundedCornerShape(topStart = 27.dp, topEnd = 27.dp))
            .background(c.bg).imePadding()) {
            if (row == null || cal == null) {
                M13SheetHeader("本期收付核对", ui.back)
                M13Form("返回", ui.back) {
                    M5EmptyState("calendar", if (cal?.damaged == true) "计划数据异常" else "本期已失效",
                        sub = "返回资金日历查看最新安排。")
                }
            } else key(row.rule.id, row.original, row.rule.revision, row.paid) {
                PaymentPanel(state, repo, cal, row, ui)
            }
        }
    }
}

@Composable
private fun PaymentPanel(
    state: DashboardState, repo: MonertiaRepository, cal: FundsCalendar, row: Occurrence, ui: M5Ui
) {
    val rule = row.rule
    val links = rule.exceptions[row.original]?.links.orEmpty()
    val stale = links.keys.any { it in cal.stale }
    val canPay = !stale && !row.skip && row.remaining > 0
    var step by rememberSaveable { mutableStateOf(ReviewStep.SUMMARY) }
    var fromMatch by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    fun back() {
        step = when {
            step == ReviewStep.SUMMARY -> return ui.back()
            step == ReviewStep.ACTUAL && fromMatch -> ReviewStep.MATCH
            else -> ReviewStep.SUMMARY
        }
    }
    BackHandler(step != ReviewStep.SUMMARY && ui.sheet.title == null) { back() }
    val current = if (canPay) step else ReviewStep.SUMMARY
    M13SheetHeader(current.label, ::back)
    val status = when {
        stale -> "待核对"
        row.skip -> "已跳过"
        row.remaining == 0L -> "已结清"
        rule.income -> "待收"
        else -> "待付"
    }
    val hero: @Composable () -> Unit = {
        M13PlanAmount("${rule.name} · $status", if (row.skip) "—" else yuan(row.remaining),
            "原定 ${row.original} · 已结 ${yuan(row.paid)}" +
                if (row.date != row.original) "\n延期至 ${row.date}" else "")
    }
    pages.SaveableStateProvider(current.name) {
        when (current) {
            ReviewStep.SUMMARY -> M13Form(if (canPay) "核对已有流水" else "完成", {
                if (canPay) step = ReviewStep.MATCH else ui.back()
            }) {
                hero()
                if (stale) M13FormError("流水已变更或撤销，请先解除失效关联。")
                M13Group {
                    for ((id, amount) in links) {
                        val tx = cal.transactions.firstOrNull { it.id == id }
                        val message = if (id in cal.stale) " · 关联已失效" else ""
                        M13TaskRow("查看流水 #$id", yuan(amount) + message,
                            first = id == links.keys.first(), enabled = tx != null) { ui.go(M5Route.TxDetail(id)) }
                        M13TaskRow("解除关联 #$id", "${rule.name} · 保留实际流水", danger = true) {
                            confirmChange(ui, "解除关联", "${rule.name} · 流水 #$id · ${yuan(amount)}",
                                "实际流水保留。本期待收付将重新计算。", danger = true,
                                work = { repo.unlinkPayment(row, id) })
                        }
                    }
                    if (canPay) M13TaskRow("新增实际收付", first = links.isEmpty()) {
                        fromMatch = false
                        step = ReviewStep.ACTUAL
                    }
                    if (links.isEmpty()) {
                        val action = if (row.skip) "恢复本期" else "跳过本期"
                        M13TaskRow(action, "${rule.name} · ${row.original}", first = !canPay) {
                            confirmChange(ui, action, "${rule.name} · ${row.original} · ${yuan(row.amount)}",
                                if (row.skip) "本期重新计入预测。" else "本期不再计入预测，后续期次保留。",
                                work = { repo.adjustItem(row, skip = !row.skip) })
                        }
                    }
                }
                if (!row.skip) AdjustmentFields(row, cal.today, repo, ui)
                M13Group {
                    M13TaskRow("查看日历", first = true) {
                        ui.calendarFocus = row.date
                        ui.go(M5Route.Calendar)
                    }
                }
            }
            ReviewStep.MATCH -> {
                var limit by rememberSaveable { mutableIntStateOf(6) }
                val matches = remember(cal, row, state.loadedAt) {
                    cal.transactions.filter { it.id !in cal.claimed && it.amountCents <= row.remaining &&
                        it.eligible(rule, it.amountCents, state.loadedAt) }.sortedByDescending { it.occurredAt }
                }
                M13Form("尚未记账，新增实际收付", {
                    fromMatch = true
                    step = ReviewStep.ACTUAL
                }) {
                    hero()
                    M13Hint("仅列同向、未占用且金额不超余量的现金流水。")
                    M13Group {
                        if (matches.isEmpty()) M13Hint("没有可关联的流水", Modifier.padding(vertical = 15.dp))
                        matches.take(limit).forEachIndexed { i, tx ->
                            val stamp = Instant.ofEpochMilli(tx.occurredAt).atZone(repo.zone).toLocalDate()
                            val accountId = tx.fundingAccountId ?: tx.postings.firstOrNull()?.accountId
                            val account = state.accounts.firstOrNull { it.id == accountId }?.name
                            val note = listOfNotNull(tx.merchant?.takeIf { it.isNotBlank() }, account, stamp)
                                .joinToString(" · ")
                            M13TaskRow("关联 #${tx.id} · ${yuan(tx.amountCents)}", "$note，不新增流水", first = i == 0) {
                                confirmChange(ui, "关联", "${rule.name} · #${tx.id} · ${yuan(tx.amountCents)}",
                                    "$note\n结算后剩余 ${yuan(row.remaining - tx.amountCents)}，现金不变。",
                                    work = { repo.settleItem(row, tx.amountCents, existingId = tx.id, reviewedTx = tx) })
                            }
                        }
                        if (limit < matches.size) M13TaskRow("更多流水") { limit += 20 }
                    }
                }
            }
            ReviewStep.ACTUAL -> ActualPayment(state, row, repo, ui, hero) { step = ReviewStep.MATCH }
        }
    }
}

@Composable
private fun AdjustmentFields(row: Occurrence, today: LocalDate, repo: MonertiaRepository, ui: M5Ui) {
    var price by rememberSaveable { mutableStateOf(BigDecimal.valueOf(row.amount, 2).toPlainString()) }
    var due by rememberSaveable { mutableStateOf(row.date) }
    val amount = M5Format.parseYuan(price) ?: 0
    val linked = row.rule.exceptions[row.original]?.links?.values?.sum() ?: 0L
    val issue = when {
        amount !in 1..99_999_999_999L -> "金额须大于零且低于十亿元"
        amount < linked -> "不能低于已关联金额 ${yuan(linked)}"
        due < row.original -> "不能早于原定日期"
        else -> null
    }
    fun adjust(onward: Boolean) {
        val reviewedDate = due
        val reviewedAmount = amount
        confirmChange(ui, if (onward) "调整后续金额" else "修改本期",
            "${row.rule.name} · $reviewedDate · ${yuan(reviewedAmount)}",
            if (onward) "延期仅影响本期，已单独调整或关联的期次保留原金额。" else "其他期次保持不变。",
            work = { repo.adjustItem(row, due = reviewedDate, amount = reviewedAmount, onward = onward) })
    }
    M13Fields {
        Spacer(Modifier.height(1.dp))
        M5Input(price, { if (it.length <= 18) price = it }, "计划总额", keyboardType = KeyboardType.Decimal)
        M5Divider()
        M6DateField(due.toEpochDay(), { due = LocalDate.ofEpochDay(it) }, label = "本期日期",
            earliestDay = row.original.toEpochDay(), latestDay = LocalDate.of(2200, 12, 31).toEpochDay(), hasDate = true)
        M13FormError(issue)
        Column {
            M13TaskRow("仅修改本期", if (issue == null) "$due · ${yuan(amount)}" else "",
                first = true, enabled = issue == null) { adjust(false) }
            if (row.original >= today && row.rule.frequency != Frequency.ONCE) {
                M13TaskRow("金额应用到本期及以后", "延期只改本期，保留已调整和已关联期次", enabled = issue == null) {
                    adjust(true)
                }
            }
        }
    }
}

@Composable
private fun ActualPayment(
    state: DashboardState, row: Occurrence, repo: MonertiaRepository, ui: M5Ui,
    hero: @Composable () -> Unit, match: () -> Unit
) {
    val accounts = state.accountViews.filter { view -> view.kind == AccountKind.CASH && !view.archived &&
        state.accounts.any { it.id == view.id && it.includeInAvailable } }
    var accountId by rememberSaveable {
        mutableStateOf(accounts.firstOrNull { it.isDefault }?.id ?: accounts.firstOrNull()?.id)
    }
    val account = accounts.firstOrNull { it.id == accountId }
    var price by rememberSaveable { mutableStateOf(BigDecimal.valueOf(row.remaining, 2).toPlainString()) }
    val cents = M5Format.parseYuan(price) ?: 0
    val income = row.rule.income
    val action = if (income) "记入到账" else "记录付款"
    val after = account?.let {
        runCatching { Math.addExact(it.balanceCents, if (income) cents else -cents) }.getOrNull()
    }
    val issue = when {
        cents !in 1..row.remaining -> "本次金额应大于零且不超过 ${yuan(row.remaining)}"
        account == null -> "请选择可用现金账户"
        after == null -> "金额超出范围"
        else -> null
    }
    M13Form(action, {
        if (issue == null && account != null && after != null) {
            confirmChange(ui, action, "${row.rule.name} · ${account.name} · ${yuan(cents)}",
                "账户余额 ${signedMoney(account.balanceCents)} → ${signedMoney(after)}\n本期剩余 ${yuan(row.remaining - cents)}",
                work = { repo.settleItem(row, cents, account.id, reviewedBalance = account.balanceCents) })
        }
    }, enabled = issue == null, error = issue) {
        hero()
        M13Fields {
            Spacer(Modifier.height(1.dp))
            M5Input(price, { if (it.length <= 18) price = it }, "本次实际金额", keyboardType = KeyboardType.Decimal)
            M5Divider()
            M13PickerRow("wallet", "现金账户",
                account?.let { "${it.name} · ${signedMoney(it.balanceCents)}" } ?: "请选择账户",
                accounts.map { it.id.toString() to "${it.name} · ${signedMoney(it.balanceCents)}" },
                account?.id?.toString()) { accountId = it.toLong() }
            M13Fact("结算后剩余", if (issue == null) yuan(row.remaining - cents) else "—", first = true)
            if (after != null && after < 0 && issue == null) M13FormError("付款后该账户余额为 ${signedMoney(after)}")
            M13Hint("按当前时间入账。已记过请关联已有流水。")
            M13TaskRow("核对已有流水", first = true, onClick = match)
        }
    }
}
