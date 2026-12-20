package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.insights.Metric
import com.monertia.core.insights.Span
import com.monertia.core.insights.Window
import com.monertia.core.insights.facts
import com.monertia.core.model.*

internal val TxDetailView.voided get() = tx.status == TxStatus.REVERSED ||
    (tx.reversalOfTxId == null && reversedBy != null)

internal val TxDetailView.primaryName: String
    get() {
        val leg = listOf(PostingRole.CASH_LEG,PostingRole.CREDIT_LEG,PostingRole.TRANSFER_OUT)
            .firstNotNullOfOrNull { role -> tx.postings.firstOrNull { it.role == role }?.accountId }
        return accountNames[leg ?: tx.fundingAccountId] ?: "—"
    }

@Composable
internal fun TxTicket(d: TxDetailView) {
    val c = LocalM5Colors.current
    val tx = d.tx
    val reversal = tx.reversalOfTxId != null
    val amount = if (reversal) "+" + M5Format.yuan(tx.amountCents) else M5Format.txSigned(tx.type,tx.amountCents)
    val status = when {
        reversal -> "反向冲销"
        d.voided -> "已撤销"
        tx.historicalOnly -> "历史记录"
        else -> "已入账"
    }
    Column(Modifier.fillMaxWidth().m13Ticket().padding(horizontal=20.dp,vertical=19.dp),
        verticalArrangement=Arrangement.spacedBy(if (m13CompactViewport()) 14.dp else 20.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(41.dp).clip(RoundedCornerShape(15.dp))
                .background(Brush.linearGradient(listOf(c.soft,c.glow))),contentAlignment=Alignment.Center) {
                M5Icon(m5CatStyle(tx.category, tx.type).icon,c.heroInk,22.dp)
            }
            Text(if (reversal) "撤销还款" else tx.merchant?.takeIf { it.isNotBlank() }
                ?: tx.category?.takeIf { it.isNotBlank() } ?: m5TypeLabel(tx.type),
                Modifier.weight(1f),color=c.ink,fontSize=16.sp,fontWeight=FontWeight.Bold)
            Text(status,color=if (d.voided) c.danger else c.sub,fontSize=13.sp)
        }
        M13Amount(amount,Modifier.fillMaxWidth(),42f,
            if (d.voided) c.sub else if (amount.startsWith("+")) c.positive else c.brand)
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(if (reversal) "撤销还款" else m5TypeLabel(tx.type),Modifier.weight(1f),
                color=c.ink,fontSize=14.sp,lineHeight=20.sp)
            Text(M5Format.isoDateTime(tx.occurredAt) + "   #${tx.id}",Modifier.widthIn(max=183.dp),
                color=c.sub,fontSize=12.sp,lineHeight=17.sp)
        }
    }
}

@Composable
internal fun TxFacts(d: TxDetailView) {
    val tx=d.tx
    fun account(role: PostingRole) = d.accountNames[tx.postings.firstOrNull { it.role == role }?.accountId] ?: "—"
    M13Group {
        when (tx.type) {
            TxType.TRANSFER -> {
                M13Fact("转出账户",account(PostingRole.TRANSFER_OUT),first=true)
                M13Fact("转入账户",account(PostingRole.TRANSFER_IN))
            }
            TxType.REPAYMENT -> {
                M13Fact("付款账户",account(PostingRole.CASH_LEG),first=true)
                M13Fact("信用产品",account(PostingRole.CREDIT_LEG))
            }
            else -> M13Fact("账户",d.primaryName,first=true)
        }
        tx.category?.takeIf { it.isNotBlank() }?.let { M13Fact("分类",it) }
        val internalLabel = d.fixedPaymentId?.let { "fixed cost #$it" }
        val memo = if (internalLabel != null && (tx.note == internalLabel || tx.note.startsWith("$internalLabel ")))
            tx.note.removePrefix(internalLabel).trimStart() else tx.note
        if (memo.isNotBlank()) M13Fact("备注", memo)
        tx.channel?.takeIf { it.isNotBlank() }?.let { M13Fact("支付渠道",it) }
        tx.reversalOfTxId?.let { original ->
            M13Fact("冲销原还款",d.reversalOf?.let { "#${it.txId} · ${M5Format.dateTimeShort(it.occurredAt)}" } ?: "#$original")
        }
        d.reversedBy?.let { M13Fact("撤销交易","#${it.txId} · ${M5Format.dateTimeShort(it.occurredAt)}") }
    }
}

/** Derive the caption with the actual statistics rule, including refund attribution. */
@Composable
internal fun TxInsight(d: TxDetailView,state: DashboardState,ui: M5Ui) {
    val c=LocalM5Colors.current
    val fact=remember(d,state.loadedAt) {
        val source = d.tx.refundOfTxId?.let { id -> state.calendar?.transactions?.find { it.id == id } }
        facts(listOfNotNull(d.tx,source), System.currentTimeMillis(),java.time.ZoneId.systemDefault(),
            fees = state.feeTxIds).find { it.tx.id == d.tx.id }
    }
    if (fact == null) {
        Text(if (d.voided) "已撤销 · 原记录保留" else if (d.tx.reversalOfTxId != null) "冲销还款 · 已退回原账户"
            else "不计入收支统计",Modifier.padding(12.dp),color=c.sub,fontSize=13.sp)
    } else {
        val metric = if (fact.income) Metric.IN else Metric.OUT
        val rowShape = RoundedCornerShape(10.dp)
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clip(rowShape).m5Pressable(shape = rowShape) {
            ui.go(M5Route.Stats(StatsView(null,state.hideAmounts).also {
                it.window=Window.at(Span.DAY,fact.date)
                it.metric=metric
            }))
        }.padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            M5Icon("trend",c.sub,17.dp)
            Text((if (fact.refund) "冲减支出" else "计入" + metric.title) + " · " + fact.category,
                Modifier.weight(1f,fill=false),color=c.sub,fontSize=13.sp)
            Text(M5Format.yuan(d.tx.amountCents),color=c.sub,fontSize=13.sp,fontWeight=FontWeight.Bold)
        }
    }
}

@Composable
internal fun TxTask(d: TxDetailView, error: String?, footer: @Composable ColumnScope.() -> Unit,
                    content: @Composable ColumnScope.() -> Unit) {
    val c=LocalM5Colors.current
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp,8.dp),
            verticalArrangement=Arrangement.spacedBy(14.dp)) {
            TxTicket(d)
            content()
        }
        M13Footer {
            if (error != null) Text(error,Modifier.padding(bottom=4.dp),color=c.danger,fontSize=13.sp)
            footer()
        }
    }
}

