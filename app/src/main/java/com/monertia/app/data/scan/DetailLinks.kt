package com.monertia.app.data.scan

import androidx.room.withTransaction
import com.monertia.app.data.*
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val PREFIX = "scan_detail_v1:"

internal data class DetailLink(val account: Long, val plan: Long, val period: Long,
    val draft: MonthlyDetail, val revision: String = UUID.randomUUID().toString()) {
    val key get() = "$PREFIX$account:${draft.due}"
    fun encode() = JSONObject().apply {
        put("account",account)
        put("plan",plan)
        put("period",period)
        put("due",draft.due.toString())
        put("total",draft.total)
        put("revision",revision)
        put("rows",JSONArray().also { list ->
            draft.rows.forEach { r ->
                list.put(JSONArray().put(r.date?.toString().orEmpty()).put(r.title)
                    .put(r.cents).put(r.index).put(r.count).put(r.credit?.name.orEmpty()))
            }
        })
    }.toString()
}

internal suspend fun MonertiaRepository.detailLinks() = db.appMetaDao().getAll()
    .filter { it.key.startsWith(PREFIX) && it.value.isNotEmpty() }.map {
        val obj = JSONObject(it.value)
        val list = obj.getJSONArray("rows")
        val rows = List(list.length()) { i ->
            val row = list.getJSONArray(i)
            DetailRow(row.getString(0).takeIf(String::isNotEmpty)?.let(LocalDate::parse),
                row.getString(1),row.getLong(2),row.getInt(3),row.getInt(4),
                row.optString(5,"").takeIf(String::isNotEmpty)?.let(DetailCredit::valueOf))
        }
        DetailLink(obj.getLong("account"),obj.getLong("plan"),obj.getLong("period"),
            MonthlyDetail(LocalDate.parse(obj.getString("due")),obj.getLong("total"),rows),
            obj.getString("revision"))
    }

internal data class DetailReview(val account: Long, val name: String, val plan: Long,
    val period: Long, val draft: MonthlyDetail, val evidence: List<String>,
    val revisions: List<String>, val pending: DetailLink?, val credits: List<PeriodCredit>) {
    val refunded get() = credits.filter { it.kind == DetailCredit.REFUND }.sumExactOf { it.amount }
    val paid get() = credits.filter { it.kind == DetailCredit.PAYMENT }.sumExactOf { it.amount }
    val outstanding get() = draft.gross - refunded - paid
}

internal data class PeriodCredit(val kind: DetailCredit, val record: Long, val txId: Long,
    val original: Long?, val date: LocalDate, val amount: Long)

// 只计算本期有效分配。纠错、未分配信用与其他期次不能当作本期退款。
private suspend fun MonertiaRepository.periodCredits(account: Long, period: Long, paid: Long): List<PeriodCredit> {
    val entries = mutableListOf<PeriodCredit>()
    suspend fun append(kind: DetailCredit, record: Long, txId: Long, amount: Long) {
        val tx = db.transactionDao().getById(txId)
        val refund = kind == DetailCredit.REFUND
        val expected = if (refund) TxType.REFUND_CREDIT else TxType.REPAYMENT
        require(tx != null && tx.status == TxStatus.POSTED.name && tx.type == expected.name &&
            amount in 1..tx.amountCents && (!refund || tx.refundOfTxId != null)) { "退款或还款凭证已变化，请核对。" }
        entries += PeriodCredit(kind,record,tx.id,tx.refundOfTxId,
            Instant.ofEpochMilli(tx.occurredAt).atZone(zone).toLocalDate(),amount)
    }
    for (a in db.creditAdjustmentDao().getActive().filter { it.periodId == period }) {
        require(a.creditAccountId == account && a.kind == ObligationAdjustmentKind.REFUND_PERIOD.name &&
            a.refundTxId != null) { "本期有纠错或不明调整，请单独核对。" }
        append(DetailCredit.REFUND,a.id,a.refundTxId,a.amountCents)
    }
    for (a in db.creditAllocationDao().getActive().filter { it.periodId == period }) {
        require(a.kind == RepaymentAllocationKind.PERIOD.name) { "还款分配类型异常。" }
        append(DetailCredit.PAYMENT,a.id,a.txId,a.amountCents)
    }
        require(entries.filter { it.kind == DetailCredit.PAYMENT }.sumExactOf { it.amount } == paid) {
        "本期已还金额与有效分配不一致。"
    }
    return entries.sortedWith(compareBy({ it.kind },{ it.record }))
}

internal fun DetailRow.matchesPart(amount: Long, number: Int, total: Int) =
    installment && cents == amount && index == number && count == total

private suspend fun MonertiaRepository.checkDetail(id: Long, draft: MonthlyDetail, current: DetailLink?): DetailReview {
    draft.validate()
    val account = db.accountDao().getById(id)
    require(account != null && !account.archived && account.currency == "CNY" &&
        account.kind == AccountKind.CREDIT.name &&
        db.creditProfileDao().getByAccount(id)?.productType == CreditProductType.HUABEI.name) {
        "请选择有效的花呗账户。"
    }
    val saved = detailLinks()
    require(saved.none { it != current && it.account != 0L &&
        (it.draft == draft || it.account == id && it.draft.due == draft.due) }) {
        "该明细或本期账单已有归属，请查看原记录。更正前请先解除。"
    }
    val plan = m6AggregatePlans(id).filter { it.totalDueCents > 0 }.singleOrNull()
        ?: error("请先导入或核对该账户唯一的月度待还账单。")
    val p = db.creditPeriodDao().getByPlan(plan.id).singleOrNull {
        it.status != "VOIDED" && it.dueDate == draft.due.toEpochDay()
    } ?: error("没有唯一匹配的还款日，请核对月表。")
    require(p.includedInBillId == null) { "该期已并入账单，请在原账单核对。" }
    require(p.totalDueCents == draft.gross) { "原始应还与消费及分期合计不符，请核对退款前金额。" }
    val credits = periodCredits(id,p.id,p.paidCents)
    require(credits.sumExactOf { it.amount } <= draft.gross) { "还款与退款超过原始应还。" }
    val available = credits.toMutableList()
    val links = savedInstallments().filter { it.link.plan == plan.id && it.link.parts.any { row -> row.period == p.id } }
    val remaining = draft.rows.toMutableList()
    fun matches(row: DetailRow, saved: SavedLink): Boolean {
        val link = saved.link
        val i = link.parts.indexOfFirst { it.period == p.id }
        return !link.bill && !saved.stale && row.matchesPart(link.parts[i].amount,
            link.paid+i+1,link.paid+link.parts.size)
    }
    // 每个合同只能解释一行。相同期号和金额的多笔不按顺序推定商品。
    for (link in links) {
        val i = remaining.indexOfFirst { matches(it,link) }
        require(i >= 0) { "已有分期与明细的期号、金额或数量冲突，请先核对分期归属。" }
        remaining.removeAt(i)
    }
    val transactions = db.transactionDao().getAll().filter { it.status == TxStatus.POSTED.name &&
        it.type in setOf(TxType.EXPENSE_CASH.name,TxType.EXPENSE_CREDIT.name) }
    val pending = db.pendingDao().getAll().filter { it.status !in setOf("CONFIRMED","DISMISSED","EXPIRED") }
    val evidence = draft.rows.map { row ->
        if (row.credit != null) {
            val hits = credits.filter { it.kind == row.credit && it.date == row.date && it.amount == row.cents }
            val hit = hits.firstOrNull { it in available }
                ?: error("图中抵扣未找到同日同额的本期分配，请先核对账本。")
            available.remove(hit)
            if (hits.size > 1) "同日同额多笔，仅核对数量和金额"
            else hit.original?.let { "本期退款 #${hit.txId} · 原消费 #$it" } ?: "本期还款 #${hit.txId}"
        } else if (row.installment) {
            val hits = links.filter { matches(row,it) }
            when {
                hits.isEmpty() -> "待补分期详情"
                hits.size > 1 || draft.rows.count { matches(it,hits.single()) } > 1 -> "同期同额多笔，商品待核对"
                else -> "分期候选 · ${hits.single().link.title}，请核对商品"
            }
        } else {
            fun sameDay(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate() == row.date
            val found = transactions.filter { it.amountCents == row.cents && sameDay(it.occurredAt) }.map { "流水 #${it.id}" } +
                pending.filter { it.knownAmountCents == row.cents && sameDay(it.occurredAt) }.map { "待确认 #${it.id}" }
            if (found.isEmpty()) "仅解释本期消费" else "同日同额待核对 · " + found.joinToString()
        }
    }
    return DetailReview(id,account.name,plan.id,p.id,draft,evidence,links.map { it.link.revision },
        saved.singleOrNull { it.account == 0L && it.draft == draft },credits)
}

internal suspend fun MonertiaRepository.previewDetail(id: Long, draft: MonthlyDetail) =
    db.withTransaction { checkDetail(id,draft,null) }

internal suspend fun MonertiaRepository.confirmDetail(review: DetailReview) = db.withTransaction {
    require(checkDetail(review.account,review.draft,null) == review) { "账本已变化，请重新核对。" }
    val link = DetailLink(review.account,review.plan,review.period,review.draft)
    review.pending?.let { setMeta(it.key,"") }
    setMeta(link.key,link.encode())
    link
}

internal suspend fun MonertiaRepository.holdDetail(draft: MonthlyDetail) = db.withTransaction {
    draft.validate()
    require(detailLinks().none { it.draft == draft || it.account == 0L && it.draft.due == draft.due }) {
        "已有相同明细或同日暂存，请先查看原记录。"
    }
    val link = DetailLink(0,0,0,draft)
    setMeta(link.key,link.encode())
}

internal suspend fun MonertiaRepository.removeDetail(link: DetailLink) = db.withTransaction {
    require(link in detailLinks()) { "记录已变化，请刷新。" }
    setMeta(link.key,"")
}

internal suspend fun MonertiaRepository.savedDetails(planId: Long?) = db.withTransaction {
    detailLinks().filter { planId == null || it.plan == planId }.map { link ->
        val review = if (link.account == 0L) null else try {
            checkDetail(link.account,link.draft,link).takeIf { it.plan == link.plan && it.period == link.period }
        } catch (_: IllegalArgumentException) { null }
          catch (_: IllegalStateException) { null }
        link to review
    }
}
