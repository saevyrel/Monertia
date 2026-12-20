package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private fun DuplicateRow.summary() =
    "#$id · $account · ${M5Format.dateTimeFull(time)}" + "\n" + label

@Composable
internal fun DuplicateSheet(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui, close: () -> Unit) {
    val c = LocalM5Colors.current
    var data by remember { mutableStateOf<DuplicateReview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var choice by remember { mutableStateOf<Pair<DuplicatePair, Long>?>(null) }
    var unlink by remember { mutableStateOf<InboxLink?>(null) }
    var undoing by remember { mutableStateOf(false) }
    var links by remember { mutableStateOf(false) }
    var limit by remember { mutableIntStateOf(10) }
    LaunchedEffect(repo) {
        runCatching { repo.duplicates() }.onSuccess { data = it }
            .onFailure { error = it.message ?: "读取失败，请重试" }
    }
    fun commit(message: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { action() }.onSuccess { close(); ui.toast(message) }
                .onFailure { error = it.message ?: "操作失败，请重新核对" }
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        error?.let { M5Banner(it, kind = M5BannerKind.ERROR) }
        val review = data
        if (review == null) {
            if (error == null) Text("正在核对现金流水…", color = c.sub)
            return@Column
        }
        val selection = choice
        val link = unlink
        val undo = review.undo
        if (selection != null || link != null || undoing) {
            when {
                selection != null -> {
                    val (pair, keep) = selection
                    val (a, b) = if (pair.first.id == keep) pair.first to pair.second else pair.second to pair.first
                    Text("保留 ${a.summary()}", color = c.ink)
                    Text("撤销 ${b.summary()}", color = c.sub)
                    val delta = if (b.covered) "此笔已包含在余额快照中，当前余额不变"
                        else "「${b.account}」余额将${if (b.income) "减少" else "增加"}${M5Format.yuan(b.cents)}"
                    M5Banner("$delta。凭证和订单将移到保留的流水，预算重新计算。仅可撤销最近一次合并。", kind = M5BannerKind.WARN)
                    M5Button("确认合并，保留 #$keep", {
                        commit("已合并，保留流水 #$keep") { repo.mergeDuplicate(pair, keep) }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                }
                link != null -> {
                    Text(link.tx.summary(), color = c.ink)
                    M5Banner("将${link.platform}的 ${link.count} 条凭证退回同一条待确认。原流水与余额不变。", kind = M5BannerKind.WARN)
                    M5Button("确认解除关联", {
                        commit("已退回收件箱") { repo.unlinkInbox(link) }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                }
                undo != null -> {
                    M5Banner("恢复流水 #${undo.drop}，从 #${undo.keep} 移回原有凭证和订单。两笔重新独立计入账本。", kind = M5BannerKind.WARN)
                    M5Button("确认撤销合并", {
                        commit("已恢复两笔流水") { repo.undoMerge(undo) }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                }
            }
            M5Button("返回核对", { choice = null; unlink = null; undoing = false },
                enabled = !busy, kind = M5ButtonKind.LINK)
            return@Column
        }
        if (undo != null) {
            if (undo.available) M5Link("撤销上次合并 · 恢复 #${undo.drop}", { undoing = true })
            else Text("上次合并的相关记录已变化，无法直接撤销。", color = c.muted, fontSize = 13.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            M5Chip("疑似重复 ${review.pairs.size}${if (review.truncated) "+" else ""}", !links, { links = false })
            M5Chip("收件箱关联 ${review.links.size}", links, { links = true })
        }
        if (links) {
            Text("仅列出从收件箱手动关联到普通现金流水的凭证。", color = c.sub, fontSize = 13.sp)
            if (review.links.isEmpty()) Text("暂无可解除的关联", color = c.muted)
            review.links.take(limit).forEach { item ->
                Text("${item.platform} · 待确认 #${item.pending} · ${M5Format.yuan(item.tx.cents)}", color = c.ink)
                Text(item.tx.summary(), color = c.sub, fontSize = 13.sp)
                M5Link("解除关联", { unlink = item })
            }
        } else {
            Text("全账本同方向、同金额、相差两分钟内的普通现金收支。请核对账户和商户，两笔都真实发生时无需操作。", color = c.sub, fontSize = 13.sp)
            if (review.pairs.isEmpty()) Text("暂无符合条件的重复流水", color = c.muted)
            review.pairs.take(limit).forEach { pair ->
                Text("${if (pair.first.income) "收入" else "支出"} · ${M5Format.yuan(pair.first.cents)}", color = c.ink)
                for (row in listOf(pair.first, pair.second)) {
                    Text(row.summary(), color = c.sub, fontSize = 13.sp)
                    M5Button("保留 #${row.id}", { choice = pair to row.id },
                        kind = M5ButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(6.dp))
            }
            if (review.truncated) Text("仅显示最近 100 组。", color = c.muted, fontSize = 12.sp)
        }
        if (limit < (if (links) review.links.size else review.pairs.size)) M5Link("显示更多", { limit += 10 })
    }
}
