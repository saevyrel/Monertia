package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.scan.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import com.monertia.core.model.TxStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** Owned by the route. Private receipt data never goes to savedInstanceState. */
internal class ScanSession {
    val route = mutableStateOf<ScreenshotRoute?>(null)
    var receipt: ReceiptForm? = null
    var installmentName: String? = null
    var chosenCredit: Long? = null
}

internal class ReceiptForm(val original: ReceiptDraft) {
    var amount by mutableStateOf(BigDecimal.valueOf(original.cents, 2).toPlainString())
    var merchant by mutableStateOf(original.merchant)
    var clock by mutableStateOf(original.time)
    var account by mutableStateOf<Long?>(null)
    var preview by mutableStateOf<ReceiptPreview?>(null)
    var saved by mutableStateOf<Long?>(null)
}

@Composable
internal fun ReceiptReview(
    form: ReceiptForm, state: DashboardState, repo: MonertiaRepository, ui: M5Ui, busy: Boolean,
    setBusy: (Boolean) -> Unit, discard: () -> Unit, reselect: () -> Unit,
    onComplete: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val original = form.original
    val accounts = state.accountViews.filter { v ->
        v.kind == AccountKind.CASH && !v.archived && state.accounts.any { it.id == v.id && it.currency == "CNY" }
    }
    val account = accounts.firstOrNull { it.id == form.account }
    var error by remember(form, form.amount, form.clock, form.account, form.merchant) { mutableStateOf<String?>(null) }
    val check = form.preview
    var distinct by remember(check) { mutableStateOf(false) }
    var checking by remember { mutableStateOf(check != null) }
    val cents = parseReceiptCents(form.amount)
    val direction = if (original.income) "收入" else "支出"
    val c = LocalM5Colors.current
    val saved = form.saved
    val finished = saved != null
    var status by remember(saved) { mutableStateOf<TxStatus?>(null) }
    LaunchedEffect(saved, state.loadedAt) {
        if (saved != null) {
            status = try { repo.loadTransaction(saved)?.status }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (status == null) error = "未找到这笔流水，请到账本核对"
        }
    }
    val amount = M5Format.yuan(cents ?: 0L)

    // Returning from a linked transaction or pending item must not keep an old confirmation.
    LaunchedEffect(form, state.loadedAt) {
        val old = form.preview
        if (old != null && form.saved == null && !busy) {
            checking = true
            try {
                val fresh = repo.previewReceipt(old.request)
                if (form.preview === old && fresh != old) {
                    form.preview = fresh
                    distinct = false
                    ui.toast("已更新查重结果，请重新核对")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                form.preview = null
                error = "账户或账本已变化，请重新查重"
            }
        }
        checking = false
    }
    fun work(block: suspend () -> Unit) {
        if (busy || checking) return
        setBusy(true)
        error = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                form.preview = null
                error = if (e is IllegalArgumentException || e is IllegalStateException) e.message
                    else "操作未完成，请检查账本后重试"
            } finally { setBusy(false) }
        }
    }

    val back = {
        if (!finished && check != null) { form.preview = null; error = null }
        else discard()
    }
    val header = when {
        finished -> "导入结果"
        check != null -> "单笔导入预览"
        else -> "单笔收支截图"
    }
    M13TaskFrame(header, ui, back, sheet = check != null && !finished, busy = busy || checking) {
        if (saved != null) {
            M13Form("完成", onComplete ?: ui.back, busy = busy, error = error) {
                M13Fields {
                    M13Hint(when (status) {
                        TxStatus.REVERSED -> "已撤销 · $direction"
                        TxStatus.POSTED -> "已保存 · $direction"
                        null -> "核对流水 · $direction"
                    })
                    M13Amount(amount, Modifier.fillMaxWidth())
                    M13Hint(listOfNotNull(form.merchant.ifBlank { null }, form.clock, account?.name).joinToString(" · "))
                    M13TaskRow("查看流水 #$saved", first = true, enabled = !busy && status != null) { ui.go(M5Route.TxDetail(saved)) }
                    if (status == TxStatus.POSTED) M13TaskRow("撤销本笔导入", danger = true, enabled = !busy) {
                        ui.sheet.show("撤销本笔导入？") { close ->
                            M13Hint("$direction · $amount · ${account?.name.orEmpty()}")
                            Spacer(Modifier.height(14.dp))
                            M5Button("确认撤销", {
                                close()
                                work { repo.reverseTransaction(saved, "撤销截图导入"); status = TxStatus.REVERSED }
                            }, destructive = true)
                        }
                    }
                }
            }
        } else if (check == null) {
            M13Form("查重并预览", {
                work {
                    val draft = original.copy(cents = requireNotNull(cents), time = form.clock.trim(), merchant = form.merchant)
                    form.preview = repo.previewReceipt(ReceiptRequest(draft, requireNotNull(account).id))
                }
            }, enabled = cents != null && form.clock.isNotBlank() && account != null && !checking, busy = busy,
                error = error ?: when {
                    accounts.isEmpty() -> "请先添加人民币现金账户"
                    form.clock.isBlank() -> "请核对实际时间"
                    account == null -> if (original.income) "请选择到账账户" else "请选择扣款账户"
                    else -> null
                }) {
                M13Fields {
                    M13Segments(listOf("付款截图", "收款截图"), if (original.income) 1 else 0, enabled = !busy, inset = true) {
                        // Direction is determined by the evidence. A change requires another screenshot.
                        if ((it == 1) != original.income) reselect()
                    }
                    M5Input(form.amount, { form.amount = it.take(24) }, "金额", keyboardType = KeyboardType.Decimal,
                        enabled = !busy, error = if (cents == null) "请输入正数，最多两位小数" else null)
                    M5Divider()
                    Column {
                        M5Input(form.clock, { form.clock = it.take(19) }, "实际时间",
                            placeholder = "年-月-日 时:分:秒", enabled = !busy)
                        M5Link("选择日期和时间", {
                            val zone = ZoneId.systemDefault()
                            val old = runCatching { LocalDateTime.parse(form.clock, receiptClock).atZone(zone).toInstant().toEpochMilli() }
                                .getOrNull() ?: System.currentTimeMillis()
                            pickDateTime(context, old) { form.clock = Instant.ofEpochMilli(it).atZone(zone).format(receiptClock) }
                        }, icon = "calendar")
                    }
                    M5Input(form.merchant, { form.merchant = it.take(40) }, "交易对方", placeholder = "选填", enabled = !busy)
                    M5Divider()
                    M5SelectField("现金账户", account?.let { "${it.name} · ${M5Format.signedMoney(it.balanceCents)}" }.orEmpty(),
                        accounts.map { it.id.toString() to "${it.name} · ${M5Format.signedMoney(it.balanceCents)}" },
                        { form.account = it.toLongOrNull() }, enabled = !busy && accounts.isNotEmpty())
                    Column {
                        if (accounts.isEmpty()) M13TaskRow("账户与对账", first = true) { ui.go(M5Route.Accounts) }
                        M13TaskRow("重新选择截图", first = accounts.isNotEmpty(), enabled = !busy, onClick = reselect)
                        M13TaskRow("放弃本次导入", enabled = !busy, onClick = discard)
                    }
                }
            }
        } else {
            val existing = check.existingId
            val needsReview = existing == null && check.candidates.isNotEmpty() && !distinct
            val label = when {
                existing != null -> "返回修改"
                check.historical -> "补记历史$direction"
                else -> "新增现金$direction"
            }
            M13Form(label, {
                if (existing != null) back()
                else work { form.saved = repo.confirmReceipt(check, distinct) }
            }, enabled = !checking && !needsReview, busy = busy, error = error ?: when {
                checking -> "正在核对…"
                needsReview -> "请核对同额记录"
                else -> null
            }) {
                Column(Modifier.fillMaxWidth().m13Ticket(false).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    M13Hint("现金$direction")
                    M13Amount(amount, Modifier.fillMaxWidth())
                    M13Hint(listOfNotNull(form.merchant.ifBlank { null }, form.clock, check.accountName).joinToString(" · "))
                    Text(when {
                        existing != null -> "该凭证已入账"
                        check.historical -> "早于或等于余额校准时间，仅补历史，不改变当前余额与预算。"
                        else -> "账户将${if (original.income) "增加" else "减少"} $amount"
                    }, fontWeight = FontWeight.Medium, color = c.ink, fontSize = 14.sp, lineHeight = 20.sp)
                }
                M13Group {
                    if (existing != null) {
                        M13TaskRow("查看已有流水 #$existing", first = true, enabled = !busy) { ui.go(M5Route.TxDetail(existing)) }
                    } else {
                        check.candidates.forEachIndexed { index, item ->
                            M13TaskRow("${item.description} #${item.id} · $amount", item.at, first = index == 0, enabled = !busy) {
                                ui.go(if (item.pending) M5Route.InboxItem(item.id) else M5Route.TxDetail(item.id))
                            }
                        }
                        if (check.candidates.isNotEmpty()) {
                            M5Divider()
                            M13CheckLine("我已核对，这是另一笔", distinct, !busy && !checking) { distinct = it }
                        }
                        M13TaskRow("返回修改", first = check.candidates.isEmpty(), enabled = !busy, onClick = back)
                    }
                    M13TaskRow("放弃本次导入", enabled = !busy, onClick = discard)
                }
            }
        }
    }
}
