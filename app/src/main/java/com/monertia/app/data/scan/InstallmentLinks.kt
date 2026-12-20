package com.monertia.app.data.scan

import androidx.room.withTransaction
import com.monertia.app.data.*
import com.monertia.core.model.AccountKind
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject

// 月表归属只解释现有期次。随本地账本备份，不修改本金、应还、还款分配或现金流水。
private const val LINK = "scan_installment_v1:"
internal data class LinkedPart(val period: Long, val day: Long, val amount: Long)
internal data class InstallmentLink(
    val key: String, val account: Long, val plan: Long, val title: String,
    val parts: List<LinkedPart>, val paid: Int, val principal: Long, val fee: Long,
    val discount: Long?, val bill: Boolean, val origin: String, val revision: String
) {
    fun encode(): String = JSONObject().apply {
        put("account",account); put("plan",plan); put("title",title); put("paid",paid)
        put("principal",principal); put("fee",fee); put("discount",discount); put("bill",bill)
        put("origin",origin); put("revision",revision)
        put("parts",JSONArray().also { list -> parts.forEach {
            list.put(JSONArray().put(it.period).put(it.day).put(it.amount))
        } })
    }.toString()
}

private fun decode(key: String, value: String): InstallmentLink {
    val obj = JSONObject(value)
    val list = obj.getJSONArray("parts")
    val parts = List(list.length()) { i ->
        val p = list.getJSONArray(i)
        LinkedPart(p.getLong(0),p.getLong(1),p.getLong(2))
    }
    return InstallmentLink(key,obj.getLong("account"),obj.getLong("plan"),obj.getString("title"),
        parts,obj.getInt("paid"),obj.getLong("principal"),obj.getLong("fee"),
        if (obj.has("discount")) obj.getLong("discount") else null,
        obj.getBoolean("bill"),obj.getString("origin"),obj.getString("revision"))
}

internal data class LinkReview(val account: Long, val draft: PartDraft, val plan: Long,
    val parts: List<LinkedPart>, val residual: List<Long>, val accountName: String,
    val coverage: List<String?>)

internal data class SavedLink(val link: InstallmentLink, val stale: Boolean)

private suspend fun MonertiaRepository.links() = db.appMetaDao().getAll()
    .filter { it.key.startsWith(LINK) && it.value.isNotEmpty() }.map { decode(it.key,it.value) }

internal suspend fun MonertiaRepository.savedInstallments(): List<SavedLink> = db.withTransaction {
    val saved = links()
    if (saved.isEmpty()) return@withTransaction emptyList()
    val periods = db.creditPeriodDao().getAll().associateBy { it.id }
    val totals = saved.flatMap { it.parts }.groupBy { it.period }.mapValues { it.value.sumExactOf { p -> p.amount } }
    val active = saved.map { it.account }.distinct().flatMap { m6AggregatePlans(it) }.map { it.id }.toSet()
    saved.map { link ->
        SavedLink(link, link.plan !in active || link.parts.any { row ->
            val p = periods[row.period]
            p == null || p.planId != link.plan || p.dueDate != row.day || p.status == "VOIDED" ||
                p.totalDueCents - activePeriodAdjustment(row.period) < totals.getValue(row.period)
        })
    }
}

private suspend fun MonertiaRepository.checkParts(accountId: Long, draft: PartDraft): LinkReview {
    val account = db.accountDao().getById(accountId)
    require(account != null && !account.archived && account.kind == AccountKind.CREDIT.name && account.currency == "CNY") {
        "请选择有效信用账户"
    }
    require(draft.open.isNotEmpty() && draft.open.all { it.cents > 0 } &&
        draft.rows.sumExactOf { it.cents } == draft.principal + draft.fee &&
        draft.rows.map { it.day }.distinct().size == draft.rows.size) { "期次或金额不完整，无法关联" }
    val saved = savedInstallments()
    require(saved.none { it.link.key == LINK + draft.identity }) { "同一分期已关联，请查看已关联明细。" }
    val plans = m6AggregatePlans(accountId).filter { it.totalDueCents > 0 }
    require(plans.size == 1) { "需要一份有效的月度待还账单，请先导入或核对该账户的月表。" }
    val plan = plans.single()
    val used = saved.filter { it.link.plan == plan.id }
    require(used.none { it.stale }) { "该月表有失效归属，请先解除并核对。" }
    val periods = db.creditPeriodDao().getByPlan(plan.id).filter { it.status != "VOIDED" }
    val details = detailLinks().filter { it.account == accountId }
    val coverage = mutableListOf<String?>()
    val residual = mutableListOf<Long>()
    val parts = draft.open.map { row ->
        val day = row.day.toEpochDay()
        val p = periods.singleOrNull { it.dueDate == day }
            ?: error("${row.day} 没有唯一匹配的还款日，请核对月表。")
        require(p.includedInBillId == null && p.paidCents == 0L) { "${row.day} 已出账或有还款，请先核对。" }
        val taken = used.flatMap { it.link.parts }.filter { it.period == p.id }.sumExactOf { it.amount }
        val left = p.totalDueCents - activePeriodAdjustment(p.id) - taken - row.cents
        require(left >= 0) { "${row.day} 剩余可关联金额不足，请检查重复或退款。" }
        val sheet = details.singleOrNull { it.draft.due == row.day }
        if (sheet != null) {
            require(sheet.plan == plan.id && sheet.period == p.id && p.totalDueCents == sheet.draft.total &&
                activePeriodAdjustment(p.id) == 0L) { "月度明细已失效，请先核对或解除。" }
            val slots = sheet.draft.rows.count { it.matchesPart(row.cents,row.index,draft.rows.size) }
            val takenSlots = used.count { saved ->
                val link = saved.link
                val i = link.parts.indexOfFirst { it.period == p.id }
                i >= 0 && link.parts[i].amount == row.cents && link.paid+i+1 == row.index &&
                    link.paid+link.parts.size == draft.rows.size
            }
            require(!draft.bill && slots > takenSlots) { "本期消费明细没有对应的可用分期，请核对金额和期号。" }
        }
        coverage += sheet?.revision
        residual += if (sheet == null) left else 0L
        LinkedPart(p.id,day,row.cents)
    }
    return LinkReview(accountId,draft,plan.id,parts,residual,account.name,coverage)
}

internal suspend fun MonertiaRepository.previewInstallment(accountId: Long, draft: PartDraft) =
    db.withTransaction { checkParts(accountId,draft) }

internal suspend fun MonertiaRepository.linkInstallment(review: LinkReview, title: String) = db.withTransaction {
    require(title.trim().length in 1..60) { "请填写分期名称" }
    val d = review.draft
    require(checkParts(review.account,d) == review) { "月表已变化，请重新预览。" }
    val link = InstallmentLink(LINK+d.identity,review.account,review.plan,title.trim(),review.parts,
        d.rows.size-d.open.size,d.principal,d.fee,d.discount,d.bill,d.origin,java.util.UUID.randomUUID().toString())
    setMeta(link.key,link.encode())
    link
}

internal suspend fun MonertiaRepository.unlinkInstallment(link: InstallmentLink) = db.withTransaction {
    require(links().any { it == link }) { "关联已变化，请刷新后重试。" }
    setMeta(link.key,"")
}
