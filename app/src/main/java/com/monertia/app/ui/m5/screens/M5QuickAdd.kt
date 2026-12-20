package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardActions
import com.monertia.core.model.Money
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import com.monertia.app.ui.m5.m13Paper
import com.monertia.app.ui.m5.activeMode
import com.monertia.app.ui.m5.entryProgress
import com.monertia.app.ui.m5.rememberM6MotionEnv
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.graphics.graphicsLayer
import com.monertia.app.ui.m5.quickEntryEntrance
import com.monertia.app.ui.m5.m13QuickReveal
import com.monertia.app.data.*
import com.monertia.app.data.backup.*
import com.monertia.app.ui.m5.*

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.EditPreview
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.QuickAddPreview
import com.monertia.app.data.TxDetailView
import com.monertia.app.data.TxEditRequest
import com.monertia.app.ui.m5.M5Banner
import com.monertia.app.ui.m5.M5BannerKind
import com.monertia.app.ui.m5.M5Button
import com.monertia.app.ui.m5.M5ButtonKind
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M5Icon
import com.monertia.app.ui.m5.M5IconButton
import com.monertia.app.ui.m5.M5Input
import com.monertia.app.ui.m5.M5Route
import com.monertia.app.ui.m5.M5SelectField
import com.monertia.app.ui.m5.M5Ui
import com.monertia.app.ui.m5.m5Pressable
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal data class M5Cat(val key: String, val label: String, val icon: String)
private val m5Cats = listOf(
    M5Cat("food", "餐饮", "food"), M5Cat("coffee", "咖啡", "coffee"), M5Cat("shopping", "购物", "shopping"),
    M5Cat("transit", "交通", "transit"), M5Cat("book", "学习", "book"), M5Cat("more", "其他", "more")
)

internal fun pickDateTime(context: android.content.Context, initial: Long, onPicked: (Long) -> Unit) {
    val zone = ZoneId.systemDefault()
    val zdt = Instant.ofEpochMilli(initial).atZone(zone)
    val dateDialog = DatePickerDialog(
        context, { _, y, m, d ->
            val timeDialog = TimePickerDialog(
                context, { _, h, min ->
                    val picked = LocalDate.of(y, m + 1, d).atTime(LocalTime.of(h, min)).atZone(zone).toInstant().toEpochMilli()
                    onPicked(picked)
                }, zdt.hour, zdt.minute, true
            )
            timeDialog.show()
        }, zdt.year, zdt.monthValue - 1, zdt.dayOfMonth
    )
    dateDialog.datePicker.maxDate = System.currentTimeMillis()
    dateDialog.show()
}

/**
 * V3.2 quick-add sheet, wired to real repository writes and real engine previews.
 * `request.editTxId` opens in edit mode (previewEditTransaction → editTransaction).
 */
@Composable
fun M5QuickAddSheet(
    state: DashboardState,
    repo: MonertiaRepository,
    scope: CoroutineScope,
    ui: M5Ui,
    request: QuickAddRequest,
    onDismiss: () -> Unit,
    onSaved: (Long?) -> Unit,
    revealOriginInRoot: Offset? = null
) {
    val c = LocalM5Colors.current
    val context = LocalContext.current
    val editId = request.editTxId
    val editing = editId != null
    val cashAccounts = state.accountViews.filter { it.kind.name == "CASH" && !it.archived }
    val creditAccounts = state.accountViews.filter { it.kind.name == "CREDIT" && !it.archived }

    var loading by remember { mutableStateOf(editing) }
    var original by remember { mutableStateOf<TxDetailView?>(null) }
    var kind by rememberSaveable { mutableStateOf("EXPENSE") } // EXPENSE / CREDIT / INCOME / TRANSFER / META
    var metaType by rememberSaveable { mutableStateOf<String?>(null) }
    var amountText by rememberSaveable { mutableStateOf(request.prefillAmountCents?.let { Money.formatPlain(it) }.orEmpty()) }
    var categoryText by rememberSaveable { mutableStateOf("") }
    var lastExpense by rememberSaveable { mutableStateOf("") }
    var lastIncome by rememberSaveable { mutableStateOf("收入") }
    var merchantText by rememberSaveable { mutableStateOf("") }
    var occurredAt by rememberSaveable { mutableStateOf(System.currentTimeMillis()) }
    var accountId by rememberSaveable { mutableStateOf<Long?>(null) }
    var toAccountId by rememberSaveable { mutableStateOf<Long?>(null) }
    var draftHydrated by rememberSaveable { mutableStateOf(false) }
    var editHydrated by rememberSaveable { mutableStateOf(false) }
    var lastDefaultKind by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reviewed by remember(kind, accountId, toAccountId, amountText, occurredAt) {
        mutableStateOf<MonertiaRepository.TransferReview?>(null)
    }
    val motion = rememberM6MotionEnv().activeMode()
    var saving by remember { mutableStateOf(false) }
    var exitAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val busy = saving || exitAction != null
    val progress = entryProgress(motion, exitAction != null) { exitAction?.invoke() }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    fun finish(action: () -> Unit) {
        if (exitAction != null) return
        focus.clearFocus(force = true)
        exitAction = action
    }
    var necessary by rememberSaveable { mutableStateOf(false) }
    var preview by remember { mutableStateOf<QuickAddPreview?>(null) }
    var editPreview by remember { mutableStateOf<EditPreview?>(null) }
    var previewing by remember { mutableStateOf(false) }
    val today = remember { M5Format.epochDay() }
    val inset = WindowInsets.navigationBars.getBottom(androidx.compose.ui.platform.LocalDensity.current).toFloat()
    var sheetPositionInRoot by remember { mutableStateOf(Offset.Zero) }

    val choice = remember { M5SheetController() }
    BackHandler(choice.title == null) { if (!saving) finish(onDismiss) }

    // Load edit target
    LaunchedEffect(editId) {
        if (editId == null) {
            if (!draftHydrated) {
                accountId = request.prefillAccountId ?: state.defaultAccountId ?: cashAccounts.firstOrNull()?.id
                toAccountId = cashAccounts.firstOrNull { it.id != accountId }?.id
                draftHydrated = true
            }
            loading = false
            return@LaunchedEffect
        }
        val d = runCatching { repo.txDetail(editId) }.getOrNull()
        if (d == null) {
            error = "交易不存在或已删除"
            loading = false
            return@LaunchedEffect
        }
        original = d
        if (editHydrated) {
            loading = false
            return@LaunchedEffect
        }
        val tx = d.tx
        amountText = String.format(java.util.Locale.US, "%.2f", tx.amountCents / 100.0)
        merchantText = tx.merchant ?: tx.note
        categoryText = tx.category.orEmpty()
        occurredAt = tx.occurredAt
        when (tx.type) {
            TxType.EXPENSE_CASH -> {
                kind = "EXPENSE"
                accountId = tx.postings.firstOrNull { it.role.name == "CASH_LEG" }?.accountId ?: tx.fundingAccountId
            }
            TxType.EXPENSE_CREDIT -> {
                kind = "CREDIT"
                accountId = tx.postings.firstOrNull { it.role.name == "CREDIT_LEG" }?.accountId ?: tx.fundingAccountId
            }
            TxType.INCOME -> {
                kind = "INCOME"
                accountId = tx.postings.firstOrNull { it.role.name == "CASH_LEG" }?.accountId ?: tx.fundingAccountId
            }
            TxType.TRANSFER -> {
                kind = "TRANSFER"
                accountId = tx.postings.firstOrNull { it.role.name == "TRANSFER_OUT" }?.accountId
                toAccountId = tx.postings.firstOrNull { it.role.name == "TRANSFER_IN" }?.accountId
            }
            else -> {
                kind = "META"
                metaType = when (tx.type) {
                    TxType.REPAYMENT -> "信用还款"
                    TxType.REFUND_CASH, TxType.REFUND_CREDIT -> "退款"
                    else -> "记录"
                }
            }
        }
        editHydrated = true
        loading = false
    }

    // Default account when switching kind (new record only)
    LaunchedEffect(kind, cashAccounts.size, creditAccounts.size) {
        if (editing || kind == "META") return@LaunchedEffect
        if (lastDefaultKind == kind) return@LaunchedEffect
        if (kind == "CREDIT") {
            accountId = creditAccounts.firstOrNull()?.id
        } else if (kind == "EXPENSE" || kind == "INCOME" || kind == "TRANSFER") {
            if (accountId == null || cashAccounts.none { it.id == accountId }) {
                accountId = cashAccounts.firstOrNull { it.id == state.defaultAccountId }?.id ?: cashAccounts.firstOrNull()?.id
            }
            if (kind == "TRANSFER" && (toAccountId == null || toAccountId == accountId)) {
                toAccountId = cashAccounts.firstOrNull { it.id != accountId }?.id
            }
        }
        lastDefaultKind = kind
    }

    fun buildEditRequest(): TxEditRequest? {
        val d = original ?: return null
        val tx = d.tx
        val cents = quickAmount(amountText)
        val canFinancial = kind != "META"
        val newMerchant = merchantText.trim()
        val noteOnly = tx.merchant == null && (tx.note.isNotBlank() || tx.type == TxType.TRANSFER)
        val merchant = newMerchant.takeIf { !noteOnly && it != tx.merchant.orEmpty().trim() }
        val category = if (categoryText != tx.category.orEmpty()) categoryText else null
        val note = newMerchant.takeIf { noteOnly && it != tx.note.trim() }
        val amount = if (canFinancial && cents != null && cents != tx.amountCents) cents else null
        val occurred = if (canFinancial && occurredAt != tx.occurredAt) occurredAt else null
        val oldAccount = when (tx.type) {
            TxType.EXPENSE_CASH, TxType.INCOME -> tx.postings.firstOrNull { it.role.name == "CASH_LEG" }?.accountId
            TxType.EXPENSE_CREDIT -> tx.postings.firstOrNull { it.role.name == "CREDIT_LEG" }?.accountId
            else -> null
        }
        val oldFrom = tx.postings.firstOrNull { it.role.name == "TRANSFER_OUT" }?.accountId
        val oldTo = tx.postings.firstOrNull { it.role.name == "TRANSFER_IN" }?.accountId
        val req = TxEditRequest(
            merchant = merchant,
            note = note,
            category = category,
            amountCents = amount,
            occurredAt = occurred,
            accountId = if (canFinancial && tx.type != TxType.TRANSFER && accountId != null && accountId != oldAccount) accountId else null,
            fromAccountId = if (canFinancial && tx.type == TxType.TRANSFER && accountId != null && accountId != oldFrom) accountId else null,
            toAccountId = if (canFinancial && tx.type == TxType.TRANSFER && toAccountId != null && toAccountId != oldTo) toAccountId else null
        )
        val noChange = req.merchant == null && req.note == null && req.category == null && req.amountCents == null &&
            req.occurredAt == null && req.accountId == null && req.fromAccountId == null && req.toAccountId == null
        return if (noChange) null else req
    }

    // Live preview: real engine dry-run (new) or real edit planner preview (edit)
    LaunchedEffect(
        editId, loading, kind, necessary, amountText, categoryText, merchantText, occurredAt, accountId, toAccountId,
        state.loadedAt
    ) {
        preview = null
        editPreview = null
        previewing = true
        if (loading) return@LaunchedEffect
        delay(180)
        if (editing) {
            val req = buildEditRequest()
            if (req == null) {
                editPreview = null
                previewing = false
                return@LaunchedEffect
            }
            previewing = true
            editPreview = try { repo.previewEditTransaction(editId!!, req) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "无法预演修改"; null }
            previewing = false
        } else {
            val cents = quickAmount(amountText)
            val acc = accountId
            if (cents == null || cents <= 0 || acc == null || kind == "META") {
                preview = null
                previewing = false
                return@LaunchedEffect
            }
            if (kind == "TRANSFER" && (toAccountId == null || toAccountId == acc)) {
                preview = null
                previewing = false
                return@LaunchedEffect
            }
            previewing = true
            preview = try {
                repo.previewQuickAdd(
                    kind = kind, amountCents = cents, accountId = acc, occurredAt = occurredAt,
                    toAccountId = if (kind == "TRANSFER") toAccountId else null, necessary = necessary
                )
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            previewing = false
        }
    }

    val cents = quickAmount(amountText)
    val numericError = amountText.isNotEmpty() && cents == null && kind != "META"
    val typeOptions = listOf("EXPENSE", "CREDIT", "INCOME", "TRANSFER")
    val typeNames = listOf("支出", "信用消费", "收入", "转账")
    val accounts = if (kind == "CREDIT") creditAccounts else cashAccounts
    val targetChoices = cashAccounts.filter { it.id != accountId }
    val valid = if (editing) original != null && (kind == "META" || cents != null) &&
        buildEditRequest() != null && editPreview?.allowed == true
    else cents != null && accounts.any { it.id == accountId } &&
        (kind != "TRANSFER" || targetChoices.any { it.id == toAccountId })
    val p = preview?.takeIf { it.kind == kind && it.amountCents == cents }
    val impact = when {
        numericError -> "请输入正数，最多两位小数"
        kind == "META" -> "此记录仅可修改说明和分类"
        editing -> "保存后保留修改记录"
        M5Format.epochDay(occurredAt) != today -> "补记至 ${M5Format.shortDate(M5Format.epochDay(occurredAt))}"
        kind == "TRANSFER" -> "账户间转账不计入消费"
        kind == "CREDIT" && p != null -> "信用消费  ${M5Format.yuan(p.amountCents)} · 核对预留"
        kind == "INCOME" && p != null -> "入账  ${M5Format.yuan(p.amountCents)}"
        p != null -> "今天剩余   ${M5Format.signedMoney(p.remainingBeforeCents)} → ${M5Format.signedMoney(p.remainingAfterCents)}"
        previewing && cents != null -> "正在试算…"
        cents != null -> "暂无预算试算"
        state.budget != null && state.budget!!.daysLeft > 0 -> "今天剩余   ${M5Format.signedMoney(state.budget!!.m6TodayRemainingCents)}"
        else -> "输入金额"
    }
    Box(Modifier.fillMaxSize().then(
        if (revealOriginInRoot != null) Modifier.m13QuickReveal(motion, progress, revealOriginInRoot)
        else Modifier
    )) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = progress.value }
            .background(androidx.compose.ui.graphics.lerp(c.bg, c.ink, .08f)).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                if (!busy) finish(onDismiss)
            })
        val revealOriginInSheet = revealOriginInRoot?.let { it - sheetPositionInRoot }
        val revealModifier = if (revealOriginInSheet != null) {
            Modifier.m13QuickReveal(motion, progress, revealOriginInSheet)
        } else {
            Modifier.quickEntryEntrance(motion, progress, inset)
        }
        Column(Modifier.fillMaxSize().padding(top = m5TopInsetPadding(12.dp)).then(revealModifier)
            .onGloballyPositioned { sheetPositionInRoot = it.positionInRoot() }
            .clip(RoundedCornerShape(topStart = 27.dp, topEnd = 27.dp)).background(c.bg)
            .imePadding()) {
            M13SheetHeader(if (editing) "修改记录" else "记一笔", { if (!busy) finish(onDismiss) }, metaType)
            if (loading) {
                Text("正在读取记录…", color = c.muted, fontSize = 13.sp, modifier = Modifier.padding(24.dp))
                return@Column
            }
            val scroll = rememberScrollState()
            Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 18.dp).padding(top = 6.dp, bottom = 14.dp)) {
                if (kind != "META") {
                    M13Segments(typeNames, typeOptions.indexOf(kind), wide = 1, enabled = !busy && !editing) { i ->
                        val key = typeOptions[i]
                        if (kind == "INCOME") lastIncome = categoryText else if (kind != "TRANSFER") lastExpense = categoryText
                        categoryText = if (key == "INCOME") lastIncome else lastExpense
                        kind = key
                        error = null
                    }
                    Spacer(Modifier.height(14.dp))
                }
                val cats = remember(original, kind, categoryText) {
                    val base = if (kind == "INCOME") listOf("收入","工资","奖金","兼职","利息","其他").mapIndexed { i, label ->
                        M5Cat("in$i", label, listOf("wallet","salary","target","clock","bank","more")[i])
                    } else m5Cats
                    val extra = listOfNotNull(original?.tx?.category,categoryText).distinct().filter { label ->
                        label.isNotBlank() && base.none { it.label == label }
                    }.map { M5Cat("custom", it, "more") }
                    (base + extra).distinctBy { it.label }
                }
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(23.dp)).background(c.surface)) {
                    QuickAmountField(if (kind == "META") "交易金额" else typeNames[typeOptions.indexOf(kind)] + "金额",
                        amountText, kind != "META" && !busy, impact, { amountText = it; error = null }, numericError,
                        p?.let { result -> { focus.clearFocus(); choice.show("记账后预计") { QuickImpact(result) } } })
                    if (kind != "TRANSFER") QuickCategory(cats, categoryText, kind == "INCOME", !busy, choice) {
                        categoryText = it
                        error = null
                    }
                }
                Spacer(Modifier.height(14.dp))
                Column(Modifier.fillMaxWidth().m13Paper(false).padding(horizontal = 16.dp, vertical = 4.dp)) {
                    if (kind != "META") {
                        val accountLabel = when (kind) {
                            "CREDIT" -> "信用产品"
                            "TRANSFER" -> "转出账户"
                            "INCOME" -> "入账账户"
                            else -> "付款账户"
                        }
                        QuickAccount(accountLabel, accounts, accountId, !busy, choice) { id ->
                            accountId = id
                            if (kind == "TRANSFER" && toAccountId == id) toAccountId = null
                            error = null
                        }
                        if (kind == "TRANSFER") {
                            M5Divider()
                            QuickAccount("转入账户", targetChoices, toAccountId, !busy, choice) { id -> toAccountId = id; error = null }
                        }
                        if (accounts.isEmpty() || (kind == "TRANSFER" && targetChoices.isEmpty())) {
                            M5Button(if (kind == "CREDIT") "去添加信用产品" else "去添加现金账户", {
                                finish { onDismiss(); ui.go(if (kind == "CREDIT") M5Route.Credit else M5Route.Accounts) }
                            }, kind = M5ButtonKind.LINK)
                        }
                        M5Divider()
                    }
                    val noteLabel = if (kind == "TRANSFER" || (editing && original?.tx?.merchant == null &&
                            !original?.tx?.note.isNullOrBlank())) "备注" else "商户或备注"
                    var focused by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(noteLabel, color = c.ink, fontSize = 15.sp)
                        BasicTextField(merchantText, { merchantText = it.take(40); error = null }, enabled = !busy, singleLine = true,
                            cursorBrush = SolidColor(c.accent), textStyle = TextStyle(color = c.ink, fontSize = 15.sp, textAlign = TextAlign.End),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                            modifier = Modifier.weight(1f).onFocusChanged { focused = it.isFocused }.semantics { contentDescription = noteLabel }
                                .border(1.dp, if (focused) c.brand else Color.Transparent, RoundedCornerShape(11.dp)),
                            decorationBox = { inner ->
                                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 6.dp), contentAlignment = Alignment.CenterEnd) {
                                    if (merchantText.isEmpty() && !focused) Text("选填", color = c.sub, fontSize = 14.sp)
                                    inner()
                                }
                            })
                    }
                    if (state.habits.enabled && kind in listOf("EXPENSE","CREDIT","INCOME") && !busy) {
                        QuickSuggestion(state,merchantText,kind=="INCOME",editId,categoryText) { categoryText=it }
                    }
                    M5Divider()
                    val dateShape = RoundedCornerShape(12.dp)
                    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(dateShape).m5Pressable(enabled = kind != "META" && !busy, shape = dateShape) {
                        focus.clearFocus()
                        pickDateTime(context, occurredAt) { picked ->
                            if (picked > System.currentTimeMillis()) error = "交易时间不能晚于现在"
                            else { occurredAt = picked; error = null }
                        }
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("交易时间", color = c.ink, fontSize = 15.sp)
                        val date = Instant.ofEpochMilli(occurredAt).atZone(ZoneId.systemDefault()).toLocalDate()
                        Text(date.toString().replace('-', '/') + " " + M5Format.time(occurredAt), Modifier.weight(1f),
                            color = if (kind == "META") c.sub else c.ink, fontSize = 14.sp, textAlign = TextAlign.End)
                        if (kind != "META") M5Icon("calendar", c.sub, 17.dp)
                    }
                    if (!editing && kind in listOf("EXPENSE","CREDIT")) {
                        M5Divider()
                        M5SwitchRow("必要支出", if (necessary) "按预算模式分摊，原账金额不变" else "",
                            necessary, { if (!busy) necessary = it })
                    }
                }
                Spacer(Modifier.height(12.dp))
                // preview card
                if (editing) {
                    val ep = editPreview
                    when {
                        ep == null -> if (merchantText != (original?.tx?.merchant ?: "") || categoryText != (original?.tx?.category ?: "") || amountText != String.format(java.util.Locale.US, "%.2f", (original?.tx?.amountCents ?: 0L) / 100.0)) {
                            // waiting/short
                        }
                        !ep.allowed -> M5Banner(ep.error ?: "这笔记录当前不能这样修改", kind = M5BannerKind.ERROR)
                        else -> {
                            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(c.softSurface).padding(12.dp)) {
                                Text("修改预演", color = c.sub, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                ep.changes.take(4).forEach { Text("· $it", color = c.ink, fontSize = 11.5.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 4.dp)) }
                                if (ep.impact.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    ep.impact.take(3).forEach { Text(it, color = c.accent, fontSize = 11.sp, lineHeight = 16.sp) }
                                }
                                if (ep.warnings.isNotEmpty()) {
                                    Spacer(Modifier.height(3.dp))
                                    ep.warnings.take(2).forEach { Text(it, color = c.warning, fontSize = 11.sp, lineHeight = 16.sp) }
                                }
                            }
                        }
                    }
                }
            }
            M13Footer {
                if (error != null) Text(error!!, color = c.danger, fontSize = 13.sp, lineHeight = 18.sp)
                M5Button(
                text = if (editing) "保存修改" else if (reviewed != null) "确认补记转账" else "保存",
                onClick = {
                    if (saving || exitAction != null) return@M5Button
                    error = null
                    if (editing) {
                        val req = buildEditRequest()
                        if (req == null) {
                            error = "没有修改任何内容"
                            return@M5Button
                        }
                        saving = true
                        scope.launch {
                            runCatching {
                                val pp = repo.previewEditTransaction(editId!!, req)
                                if (!pp.allowed) error(pp.error ?: "这笔记录当前不能修改")
                                repo.editTransaction(editId, req)
                            }.onSuccess {
                                saving = false
                                finish { onSaved(editId) }
                            }.onFailure {
                                error = it.message ?: "保存失败，请重试"
                                saving = false
                            }
                        }
                    } else {
                        val cents = quickAmount(amountText)
                        if (cents == null || cents <= 0) {
                            error = "请输入大于 0 的有效金额"
                            return@M5Button
                        }
                        val acc = accountId
                        if (kind != "META" && acc == null) {
                            error = if (kind == "CREDIT") "请先选择或添加信用产品" else "请先选择或添加现金账户"
                            return@M5Button
                        }
                        if (kind == "TRANSFER" && (toAccountId == null || toAccountId == acc)) {
                            error = "请选择不同的转入账户"
                            return@M5Button
                        }
                        if (occurredAt > System.currentTimeMillis() + 5 * 60_000L) {
                            error = "交易时间不能晚于现在"
                            return@M5Button
                        }
                        saving = true
                        scope.launch {
                            runCatching {
                                when (kind) {
                                    "EXPENSE" -> repo.addManualExpense(cents, acc!!, occurredAt, merchantText.trim().ifBlank { null }, "", categoryText.ifBlank { null }, necessary = necessary)
                                    "INCOME" -> repo.addManualIncome(cents, acc!!, occurredAt, merchantText.trim().ifBlank { null }, "", categoryText.ifBlank { "收入" })
                                    "CREDIT" -> repo.recordCreditExpense(acc!!, cents, occurredAt, merchantText.trim().ifBlank { null }, null, categoryText.ifBlank { null }, "", necessary = necessary)
                                    "TRANSFER" -> repo.addManualTransfer(cents, acc!!, toAccountId!!, occurredAt, note = merchantText.trim(), checkCashAccounts = true, reviewed = reviewed)
                                    else -> error("不支持的记录类型")
                                }
                            }.onSuccess { id ->
                                saving = false
                                finish { onSaved(id) }
                            }.onFailure {
                                reviewed = (it as? MonertiaRepository.ReviewTransfer)?.review
                                error = it.message ?: "保存失败，请检查金额和账户"
                                saving = false
                            }
                        }
                    }
                },
                enabled = !busy && !previewing && valid, loading = saving, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                )
            }
        }
        M5SheetLayer(choice)
    }
}
