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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

@Composable
internal fun InstallmentReview(
    draft: PartDraft, state: DashboardState, repo: MonertiaRepository,
    busy: Boolean, setBusy: (Boolean) -> Unit, ui: M5Ui, session: ScanSession, close: (String) -> Unit
) {
    val c = LocalM5Colors.current
    val scope = rememberCoroutineScope()
    val products = state.credit?.products.orEmpty().filter { p -> state.accounts.any { it.id == p.accountId && !it.archived } }
    var title by remember(draft) { mutableStateOf(session.installmentName ?: draft.title) }
    var account by remember(draft) { mutableStateOf(session.chosenCredit) }
    var review by remember(account, draft, title) { mutableStateOf<LinkReview?>(null) }
    var error by remember(account, draft, title) { mutableStateOf<String?>(null) }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                error = null
                action()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                review = null
                error = e.message ?: "请重新核对月表"
            } finally { setBusy(false) }
        }
    }
    val check = review
    val chosen = products.firstOrNull { it.accountId == account }
    val back = {
        if (check == null) close("已放弃本次关联") else { review = null; error = null }
    }
    val problem = when {
        draft.open.isEmpty() -> "分期已全部结清"
        products.isEmpty() -> "请先导入月表"
        chosen == null -> "请选择信用账户"
        title.isBlank() -> "请填写名称"
        else -> null
    }
    M13TaskFrame(if (draft.bill) "账单分期核对" else "商品分期核对", ui, back, busy = busy) {
        M13Form(if (check == null) "逐月核对" else "关联原月表", {
            work {
                if (check == null) review = repo.previewInstallment(requireNotNull(account), draft)
                else {
                    repo.linkInstallment(check, title)
                    close("已关联到${check.accountName}，可在分期详情查看或解除。")
                }
            }
        }, enabled = problem == null, busy = busy, error = error ?: problem) {
            M13Fields {
                M13Hint(draft.origin)
                M5Input(title, { title = it.take(60); session.installmentName = title },
                    label = if (draft.bill) "账单名称" else "商品名称", enabled = !busy)
                M5SelectField("信用账户", chosen?.name.orEmpty(),
                    products.map { it.accountId.toString() to it.name },
                    { account = it.toLongOrNull(); session.chosenCredit = account },
                    enabled = !busy && products.isNotEmpty())
                Column {
                    M13TaskRow("导入月表", first = true, enabled = !busy) { ui.go(M5Route.Scan) }
                    M13TaskRow("放弃本次关联", enabled = !busy) { close("已放弃本次关联") }
                }
            }
            M13Group {
                M13Fact("本金", M5Format.yuan(draft.principal), first = true)
                M13Fact(if (draft.bill) "已含服务费" else "已含利息", M5Format.yuan(draft.fee))
                M13Fact("分期总额", M5Format.yuan(draft.principal + draft.fee))
                draft.discount?.let { M13Fact("已减免", M5Format.yuan(it)) }
                M13Fact("剩余 ${draft.open.size} / ${draft.rows.size} 期", M5Format.yuan(draft.remaining))
            }
            M13Hint(if (draft.bill) "账单分期可能包含多笔消费，只标注原月表中的未还金额。"
                else "仅关联未还期次，欠款、余额和预算保持不变。")
            M13Group {
                draft.rows.forEachIndexed { i, row ->
                    M13Fact("第 ${row.index} 期", M5Format.yuan(row.cents), "${row.day} · ${if (row.paid) "已结清" else "待还"}",
                        first = i == 0, color = if (row.paid) c.sub else c.ink)
                }
            }
            if (check != null) {
                M13Section("${check.accountName} · 关联后仍未归属")
                M13Group {
                    check.parts.forEachIndexed { i, row ->
                        M13Fact(LocalDate.ofEpochDay(row.day).toString(), M5Format.yuan(check.residual[i]),
                            if (check.coverage[i] == null) "" else "本期已含在消费明细中。请核对金额和期号，本次仅补商品信息。", first = i == 0)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SavedInstallments(repo: MonertiaRepository, state: DashboardState, planId: Long? = null,
    resume: ((MonthlyDetail) -> Unit)? = null) {
    val c = LocalM5Colors.current
    val scope = rememberCoroutineScope()
    var saved by remember(planId) { mutableStateOf(emptyList<SavedLink>()) }
    var ask by remember { mutableStateOf<InstallmentLink?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var version by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.credit, version, planId) {
        try {
            saved = repo.savedInstallments().filter { planId == null || it.link.plan == planId }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "分期归属读取失败，请重新打开页面。" }
    }
    SavedDetails(repo, state, planId, version, resume)
    if (saved.isNotEmpty()) {
        Text("分期归属 · 关联时明细", color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(vertical = 12.dp))
        for ((link,stale) in saved) {
            val name = state.accounts.firstOrNull { it.id == link.account }?.name ?: "原信用账户"
            M5FlatCard(Modifier.fillMaxWidth().padding(bottom = 10.dp), padding = PaddingValues(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(link.title, color = c.ink, fontWeight = FontWeight.Bold)
                    Text("$name · ${if (link.bill) "账单分期" else "商品分期"} · ${link.origin}", color = c.sub, fontSize = 12.sp)
                    if (stale) M5Banner("原月表已变化，请解除后重新核对。", kind = M5BannerKind.WARN)
                    Text("本金 ${M5Format.yuan(link.principal)} · 已含费用 ${M5Format.yuan(link.fee)}", color = c.sub, fontSize = 12.sp)
                    link.discount?.let { Text("已减免 ${M5Format.yuan(it)}", color = c.sub, fontSize = 12.sp) }
                    link.parts.forEachIndexed { i, p ->
                        M5KV("第 ${link.paid+i+1} 期 · ${LocalDate.ofEpochDay(p.day)}", M5Format.yuan(p.amount))
                    }
                    if (ask == link) {
                        Text("只移除归属，原月表和欠款保持不变。", color = c.sub, fontSize = 12.sp)
                        M5Button("确认解除", onClick = {
                            ask = null
                            scope.launch {
                                try { repo.unlinkInstallment(link); error = null }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { error = "关联已变化，请核对后重试。" }
                                version++
                            }
                        })
                    }
                    M5Button(if (ask == link) "取消" else "解除关联", kind = M5ButtonKind.SECONDARY,
                        onClick = { ask = if (ask == link) null else link })
                }
            }
        }
    }
    error?.let { M5Banner(it, kind = M5BannerKind.ERROR) }
}
