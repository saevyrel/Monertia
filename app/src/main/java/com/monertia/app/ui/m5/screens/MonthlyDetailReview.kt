package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.scan.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.CreditProductType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun DetailRows(draft: MonthlyDetail, review: DetailReview?) {
    val c = LocalM5Colors.current
    Text("${draft.month} 入账 · ${draft.due} 归还", color = c.ink, fontWeight = FontWeight.Bold)
    M5KV("普通消费 · ${draft.rows.count { !it.installment }} 笔", M5Format.yuan(draft.ordinary))
    M5KV("分期 · ${draft.rows.count { it.installment }} 笔", M5Format.yuan(draft.parts))
    M5KV("消费与分期合计", M5Format.yuan(draft.gross))
    if (draft.refunds > 0) M5KV("图中退款", M5Format.yuan(draft.refunds))
    if (draft.payments > 0) M5KV("图中已还", M5Format.yuan(draft.payments))
    M5KV("截图合计", M5Format.yuan(draft.total))
    if (review != null) {
        M5Divider()
        M5KV("账本已冲抵退款", M5Format.yuan(review.refunded))
        M5KV("账本已还", M5Format.yuan(review.paid))
        M5KV("本期剩余应还", M5Format.yuan(review.outstanding), valueColor = c.brand)
        if (review.credits.isNotEmpty()) Text("按账本有效分配计算，图中退款和还款不再扣一次。",color = c.sub,fontSize = 13.sp)
        review.credits.forEach { entry ->
            val label = entry.original?.let { "退款 · 原消费 #$it" } ?: "还款"
            Text("${entry.date} $label · 流水 #${entry.txId} · ${M5Format.yuan(entry.amount)}",color = c.sub,fontSize = 13.sp)
        }
    }
    draft.rows.forEachIndexed { i, row ->
        M5Divider()
        Text(row.title, color = c.ink, fontSize = 14.sp)
        M5KV(row.label, (if (row.credit == null) "" else "−") + M5Format.yuan(row.cents))
        review?.let { Text(it.evidence[i], color = c.sub, fontSize = 13.sp) }
    }
}

@Composable
internal fun DetailReviewCard(draft: MonthlyDetail, state: DashboardState, repo: MonertiaRepository,
    busy: Boolean, setBusy: (Boolean) -> Unit, ui: M5Ui, session: ScanSession, close: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val c = LocalM5Colors.current
    var account by remember(draft) { mutableStateOf(session.chosenCredit) }
    var review by remember(draft,account) { mutableStateOf<DetailReview?>(null) }
    var error by remember(draft,account) { mutableStateOf<String?>(null) }
    fun work(block: suspend () -> Unit) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                error = null
                block()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                review = null
                error = e.message ?: "请重新核对月表。"
            } finally { setBusy(false) }
        }
    }
    val products = state.credit?.products.orEmpty().filter { p ->
        p.profile?.productType == CreditProductType.HUABEI && state.accounts.any { it.id == p.accountId && !it.archived }
    }
    val chosen = products.firstOrNull { it.accountId == account }
    val check = review
    val back = {
        if (check == null) close("已关闭预览") else { review = null; error = null }
    }
    M13TaskFrame("花呗消费明细", ui, back, busy = busy) {
        M13Form(if (check == null) "与月表核对" else "关联原月表", {
            work {
                if (check == null) review = repo.previewDetail(requireNotNull(account), draft)
                else {
                    repo.confirmDetail(check)
                    close("已关联到${check.name}，可查看或解除。")
                }
            }
        }, enabled = chosen != null, busy = busy,
            error = error ?: if (products.isEmpty()) "请先导入花呗月表" else if (chosen == null) "请选择花呗账户" else null) {
            M13Group {
                M13Fact("${draft.month} · 合计", M5Format.yuan(draft.total),
                    "消费 ${M5Format.yuan(draft.gross)} · 退款 ${M5Format.yuan(draft.refunds)}", first = true)
                M13PickerRow("credit", "信用账户", chosen?.name ?: "待选择", products.map { it.accountId.toString() to it.name },
                    chosen?.accountId?.toString(), enabled = !busy) {
                    account = it.toLongOrNull()
                    session.chosenCredit = account
                }
                M13TaskRow("导入月表", enabled = !busy) { ui.go(M5Route.Scan) }
                if (check == null) M13TaskRow("暂存明细", "稍后关联，不增加欠款", enabled = !busy) {
                    work { repo.holdDetail(draft); close("已暂存，导入月表后可继续核对。") }
                }
                M13TaskRow("放弃本次关联", enabled = !busy) { close("已关闭预览") }
            }
            M13Hint(if (check == null) "分期已含在本期合计中。关联仅保存明细，不改变欠款、现金或预算。"
                else "${check.name} · 原始应还相符，请核对日期、商品和同额记录。")
            M13Fields { DetailRows(draft, review) }
        }
    }
}

@Composable
internal fun SavedDetails(repo: MonertiaRepository, state: DashboardState, planId: Long?,
    version: Int, resume: ((MonthlyDetail) -> Unit)?) {
    val c = LocalM5Colors.current
    val scope = rememberCoroutineScope()
    var data by remember(planId) { mutableStateOf(emptyList<Pair<DetailLink,DetailReview?>>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var ask by remember { mutableStateOf<DetailLink?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state,planId,version,refresh) {
        try { data = repo.savedDetails(planId) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "明细读取失败，请重新打开。" }
    }
    data.forEach { (link,review) ->
        val pending = link.account == 0L
        val name = state.accounts.firstOrNull { it.id == link.account }?.name ?: "原账户"
        M5FlatCard(Modifier.fillMaxWidth().padding(vertical = 8.dp), padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (pending) "花呗 · 暂存明细" else "$name · 月度对账", color = c.ink, fontWeight = FontWeight.Bold)
                if (!pending && review == null) M5Banner("原月表或还款状态已变化，以下为关联时明细，请重新核对。",kind = M5BannerKind.WARN)
                DetailRows(link.draft,review)
                if (pending && resume != null) M5Button("继续核对",onClick = { resume(link.draft) })
                if (ask == link) M5Button("确认移除明细，保留原账单",onClick = {
                    ask = null
                    scope.launch {
                        try { repo.removeDetail(link); error = null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "明细已变化，请重新核对。" }
                        refresh++
                    }
                })
                M5Button(if (ask == link) "取消" else if (pending) "删除暂存" else "解除明细关联",
                    kind = M5ButtonKind.SECONDARY,onClick = { ask = if (ask == link) null else link })
            }
        }
    }
    error?.let { M5Banner(it,kind = M5BannerKind.ERROR) }
}
