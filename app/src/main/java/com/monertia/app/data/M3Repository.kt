package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

/**
 * M3 账本/纠错/账户服务。
 * 所有财务修改在 Room 事务内：重新计划 → 校验 → 原子执行 → 修订/审计 → 刷新。
 * 预览与提交共用同一个 Planner（preview 只读，apply 在事务内重算）。
 */

// ------------------------------------------------------------------ 账本查询

/** 还款列表只查时间和付款账户。核对、撤销时才加载流水详情。 */
internal suspend fun MonertiaRepository.activeRepayments(product: Long, limit: Int): List<RepaymentHeader> {
    require(limit > 0)
    return db.transactionDao().activeRepayments(product, limit)
}

private fun escapeLike(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

private suspend fun MonertiaRepository.toListItem(entity: TransactionEntity): TxListItem? {
    val tx = loadTransaction(entity.id) ?: return null
    val sources = db.txSourceDao().getForTx(entity.id)
    // M6.1：冲销配对（撤销还款保留原还款 POSTED + 反向交易）。原记录可在任意页，这里按 id 补查。
    val reversalOf = tx.reversalOfTxId?.let { db.transactionDao().getById(it) }
    val reversedBy = if (tx.reversalOfTxId == null) db.transactionDao().getReversalOf(entity.id) else null
    return TxListItem(
        id = tx.id, type = tx.type, amountCents = tx.amountCents, merchant = tx.merchant,
        channel = tx.channel, category = tx.category, occurredAt = tx.occurredAt,
        status = tx.status, fundingLabels = tx.allocations.map { it.funding.name }.distinct(),
        sourceCount = sources.size, note = tx.note, historicalOnly = tx.historicalOnly,
        editedAt = tx.editedAt, source = tx.source.name,
        reversalOfTxId = tx.reversalOfTxId,
        reversalOfOccurredAt = reversalOf?.occurredAt,
        reversalOfType = reversalOf?.type?.let { runCatching { TxType.valueOf(it) }.getOrNull() },
        reversedByTxId = reversedBy?.id,
        reversedByOccurredAt = reversedBy?.occurredAt
    )
}

/**
 * 全历史分页：keyset（occurredAt DESC, id DESC），筛选/搜索在 SQL 完成。
 * includeReversed=true 时已撤销记录也显示（带"已撤销"标记），便于追溯。
 */
suspend fun MonertiaRepository.ledgerPage(
    filter: LedgerFilter = LedgerFilter(),
    beforeAt: Long? = null,
    beforeId: Long? = null,
    limit: Int = 40
): LedgerPage {
    require(limit in 1..200) { "分页大小不合法" }
    val kw = filter.keyword.trim().takeIf { it.isNotEmpty() }?.let { "%${escapeLike(it)}%" }
    val rows = db.transactionDao().queryPage(
        type = filter.type?.name,
        typesCsv = filter.types?.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name },
        accountId = filter.accountId,
        from = filter.from,
        to = filter.to,
        minAmount = filter.minAmountCents,
        maxAmount = filter.maxAmountCents,
        includeReversed = filter.includeReversed,
        includeHistorical = filter.includeHistorical,
        keyword = kw,
        lastAt = beforeAt,
        lastId = beforeId,
        limit = limit + 1
    )
    val hasMore = rows.size > limit
    val page = rows.take(limit)
    val items = page.mapNotNull { toListItem(it) }
    val last = page.lastOrNull()
    return LedgerPage(
        items = items,
        hasMore = hasMore,
        nextBeforeAt = if (hasMore) last?.occurredAt else null,
        nextBeforeId = if (hasMore) last?.id else null
    )
}

suspend fun MonertiaRepository.txDetail(txId: Long): TxDetailView? {
    val entity = db.transactionDao().getById(txId) ?: return null
    val tx = loadTransaction(txId) ?: return null
    val accounts = db.accountDao().getAll().associate { it.id to it.name }
    val sources = db.txSourceDao().getForTx(txId).map { it.toDomain() }
    val revisions = db.transactionRevisionDao().forTx(txId).map { r ->
        TxRevisionView(
            seq = r.seq, at = r.at, kind = r.kind, reason = r.reason,
            changes = parseChanges(r.beforeJson, r.afterJson).ifEmpty { listOf(r.reason.ifBlank { "已修改" }) }
        )
    }
    val related = mutableListOf<String>()
    db.creditPlanDao().getByPurchaseTx(txId)?.let { related.add("分期计划：${it.title}（${it.totalPeriods} 期）") }
    db.creditBillItemDao().getActiveByTx(txId)?.let { item ->
        db.creditBillDao().getById(item.billId)?.let { bill ->
            related.add("已并入账单：${formatDay(bill.dueDate)} 到期")
        }
    }
    db.creditFeeLinkDao().getAll().filter { it.txId == txId }.forEach { link ->
        related.add("分期手续费（关联计划 #${link.planId}）")
    }
    db.creditAllocationDao().getByTx(txId).filter { it.status == CreditRecordStatus.ACTIVE.name }.forEach { a ->
        when (a.kind) {
            RepaymentAllocationKind.BILL.name -> related.add("还款分配：账单 #${a.billId} ${Money.format(a.amountCents)}")
            RepaymentAllocationKind.PERIOD.name -> related.add("还款分配：期次 #${a.periodId} ${Money.format(a.amountCents)}")
            RepaymentAllocationKind.UNALLOCATED.name -> related.add("还款待分配 ${Money.format(a.amountCents)}")
            RepaymentAllocationKind.EXTRA.name -> related.add("还款溢缴 ${Money.format(a.amountCents)}")
        }
    }
    db.creditAdjustmentDao().getActive().filter { it.refundTxId == txId || it.reversedAt == null && it.refundTxId == txId }.forEach { adj ->
        related.add(
            when (adj.kind) {
                ObligationAdjustmentKind.CORRECTION_BILL.name, ObligationAdjustmentKind.CORRECTION_PERIOD.name ->
                    "纠错调整 ${Money.format(adj.amountCents)}"
                else -> "退款调整 ${Money.format(adj.amountCents)}"
            }
        )
    }
    db.creditAdjustmentDao().getActive().filter { it.note.contains("tx=$txId") }.forEach { adj ->
        related.add("纠错调整 ${Money.format(adj.amountCents)}")
    }
    val refunds = db.transactionDao().getAll().filter { it.refundOfTxId == txId && it.status == "POSTED" }
    if (refunds.isNotEmpty()) related.add("退款 ${refunds.size} 笔，共 ${Money.format(refunds.sumExactOf { it.amountCents })}")
    val fixed = db.fixedCostDao().forPayment(txId)
    fixed?.let { fc ->
        related.add("固定支出：${fc.name}（计划 ${Money.format(fc.plannedCents)}，已付 ${Money.format(fc.paidCents)}）")
    }
    val original = tx.refundOfTxId?.let { id -> db.transactionDao().getById(id) }
    if (original != null) related.add("原交易：${original.merchant ?: original.type} ${Money.format(original.amountCents)}")
    // M6.1：冲销关系由 TxDetailView.reversalOf / reversedBy 与详情 KV 明确展示，避免“两笔扣款”歧义。
    val reversalOfEntity = tx.reversalOfTxId?.let { id -> db.transactionDao().getById(id) }
    val reversedByEntity = if (tx.reversalOfTxId == null) db.transactionDao().getReversalOf(txId) else null
    if (tx.reversalOfTxId == null && reversedByEntity != null) related.add("已被撤销还款 #${reversedByEntity.id} 冲销")
    val pending = db.pendingDao().getAll().firstOrNull { it.relatedTxId == txId || it.resolvedTxId == txId }
    if (pending != null) related.add("来源：待确认「${pending.title.ifBlank { pending.text.take(24) }}」")
    val notification = db.notificationDao().getByLinkedTx(txId).firstOrNull()
    return TxDetailView(
        fixedPaymentId = fixed?.id,
        tx = tx,
        accountNames = accounts,
        sources = sources,
        revisions = revisions,
        related = related,
        originalNotificationText = notification?.let { "${it.title} ${it.text}".trim() },
        pendingSourceId = pending?.id,
        reversalOf = reversalOfEntity?.let {
            TxReversalLink(txId = it.id, occurredAt = it.occurredAt, type = runCatching { TxType.valueOf(it.type) }.getOrDefault(TxType.REPAYMENT))
        },
        reversedBy = reversedByEntity?.let {
            TxReversalLink(txId = it.id, occurredAt = it.occurredAt, type = runCatching { TxType.valueOf(it.type) }.getOrDefault(TxType.REPAYMENT))
        }
    )
}

private fun parseChanges(beforeJson: String, afterJson: String): List<String> {
    if (beforeJson.isBlank() || afterJson.isBlank()) return emptyList()
    return runCatching {
        val before = JSONObject(beforeJson)
        val after = JSONObject(afterJson)
        val out = mutableListOf<String>()
        val labels = mapOf(
            "amount" to "金额", "occurredAt" to "时间", "merchant" to "商户", "category" to "分类",
            "note" to "备注", "accountId" to "账户", "funding" to "资金归属"
        )
        for ((key, label) in labels) {
            if (before.opt(key) == null && after.opt(key) == null) continue
            if (before.opt(key)?.toString() != after.opt(key)?.toString()) {
                val b = before.opt(key)?.toString().orEmpty().ifBlank { "（空）" }
                val a = after.opt(key)?.toString().orEmpty().ifBlank { "（空）" }
                out.add("$label：$b → $a")
            }
        }
        out
    }.getOrDefault(emptyList())
}

// ------------------------------------------------------------------ 修订/审计辅助

internal suspend fun MonertiaRepository.insertRevision(
    txId: Long,
    kind: String,
    reason: String,
    before: JSONObject,
    after: JSONObject,
    impact: List<String>,
    at: Long
) {
    val seq = db.transactionRevisionDao().nextSeq(txId)
    db.transactionRevisionDao().insert(
        TransactionRevisionEntity(
            txId = txId, seq = seq, at = at, kind = kind, reason = reason,
            beforeJson = before.toString(), afterJson = after.toString(),
            impactJson = JSONArray(impact).toString()
        )
    )
}

internal suspend fun MonertiaRepository.bumpRevision(txId: Long, at: Long) {
    val entity = db.transactionDao().getById(txId) ?: return
    db.transactionDao().update(
        entity.copy(
            editedAt = at,
            revisionCount = entity.revisionCount + 1
        )
    )
}

internal fun txSnapshot(tx: LedgerTransaction, accountNames: Map<Long, String>): JSONObject {
    val obj = JSONObject()
    obj.put("type", tx.type.name)
    obj.put("amount", Money.format(tx.amountCents))
    obj.put("occurredAt", formatDateTime(tx.occurredAt))
    obj.put("merchant", tx.merchant ?: "")
    obj.put("category", tx.category ?: "")
    obj.put("note", tx.note)
    obj.put("accountId", tx.postings.joinToString("/") { accountNames[it.accountId] ?: "#${it.accountId}" })
    obj.put("funding", tx.allocations.joinToString("/") { it.funding.name })
    return obj
}

private fun formatDay(epochDay: Long): String {
    val d = java.time.LocalDate.ofEpochDay(epochDay)
    return "%02d-%02d".format(d.monthValue, d.dayOfMonth)
}

private fun formatDateTime(at: Long): String {
    val d = java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    return "%04d-%02d-%02d %02d:%02d".format(d.year, d.monthValue, d.dayOfMonth, d.hour, d.minute)
}

private fun formatTime(at: Long): String {
    val d = java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    return "%02d:%02d".format(d.hour, d.minute)
}

// ------------------------------------------------------------------ 纠错 Planner

private data class EditPlan(
    val allowed: Boolean,
    val error: String? = null,
    val updatedTx: LedgerTransaction? = null,
    val newPostings: List<Posting>? = null,
    val newAllocations: List<Allocation>? = null,
    val adjustments: List<CreditObligationAdjustmentEntity> = emptyList(),
    val changes: List<String> = emptyList(),
    val impact: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val kind: String = "FINANCIAL"
)

private fun fail(msg: String): EditPlan = EditPlan(allowed = false, error = msg)

private fun newPosting(accountId: Long, amountCents: Long, role: PostingRole): Posting =
    Posting(accountId = accountId, amountCents = amountCents, role = role)

private fun rebuiltAllocations(tx: LedgerTransaction, newAmount: Long): List<Allocation> {
    if (tx.allocations.isEmpty()) return listOf(Allocation(funding = Funding.NONE, amountCents = newAmount))
    if (tx.allocations.size == 1) return listOf(tx.allocations.first().copy(id = 0, txId = 0, amountCents = newAmount))
    val total = tx.allocations.sumExactOf { it.amountCents }
    if (total == 0L) return listOf(Allocation(funding = tx.allocations.first().funding, amountCents = newAmount))
    val out = tx.allocations.map { it.copy(id = 0, txId = 0) }.toMutableList()
    val first = out.first()
    out[0] = first.copy(
        amountCents = SafeMoneyMath.addExact(first.amountCents, SafeMoneyMath.subExact(newAmount, total))
    )
    return out
}

private fun moneyText(cents: Long): String = "${Money.format(cents)}"

private suspend fun MonertiaRepository.planEdit(txId: Long, req: TxEditRequest, now: Long): EditPlan {
    val entity = db.transactionDao().getById(txId) ?: return fail("交易不存在")
    val tx = loadTransaction(txId) ?: return fail("交易不存在")
    if (tx.status != TxStatus.POSTED) return fail("这笔记录已撤销/删除，不能再修改")
    val data = loadAll()
    val accounts = data.accounts
    val accountNames = accounts.associate { it.id to it.name }
    val snapshots = data.snapshots
    val allTx = data.transactions

    val merchantNew = if (req.merchant != null) req.merchant.trim().ifEmpty { null } else tx.merchant
    val noteNew = req.note ?: tx.note
    val categoryNew = if (req.category != null) req.category.trim().ifEmpty { null } else tx.category
    val amountNew = req.amountCents ?: tx.amountCents
    val occurredNew = req.occurredAt ?: tx.occurredAt
    if (amountNew <= 0) return fail("金额必须大于 0")
    if (occurredNew > now + 5 * 60_000L) return fail("交易时间不能晚于现在")

    val metadataChanged = merchantNew != tx.merchant || noteNew != tx.note || categoryNew != tx.category
    val financialChanged = amountNew != tx.amountCents || occurredNew != tx.occurredAt ||
        req.accountId != null || req.fromAccountId != null || req.toAccountId != null
    if (!metadataChanged && !financialChanged) return EditPlan(allowed = false, error = "没有修改任何内容")

    fun metadataOnlyPlan(): EditPlan {
        val updated = tx.copy(merchant = merchantNew, note = noteNew, category = categoryNew)
        val changes = buildList {
            if (merchantNew != tx.merchant) add("商户：${tx.merchant ?: "（空）"} → ${merchantNew ?: "（空）"}")
            if (categoryNew != tx.category) add("分类：${tx.category ?: "（空）"} → ${categoryNew ?: "（空）"}")
            if (noteNew != tx.note) add("备注：${tx.note.ifBlank { "（空）" }} → ${noteNew.ifBlank { "（空）" }}")
        }
        return EditPlan(
            allowed = true, updatedTx = updated, changes = changes,
            impact = listOf("只修改展示信息，不影响余额、今日额度或信用义务"),
            kind = "METADATA"
        )
    }

    if (!financialChanged) return metadataOnlyPlan()

    // 固定/应急关联的现金交易：金额/时间/账户涉及预留与应急事件，交由对应入口处理。
    val fixedLinkedTx = db.fixedCostDao().forPayment(txId)
    if (fixedLinkedTx != null && financialChanged) {
        return fail(
            "这笔是固定支出的支付记录（${if (tx.type == TxType.EXPENSE_CREDIT) "信用" else "现金"}支付）；" +
                "金额/时间/扣款账户请在「计划→固定支出」中处理；这里只支持改商户/分类/备注"
        )
    }
    val linkedFunding = tx.allocations.filter {
        it.funding == Funding.FIXED_RESERVE || it.funding == Funding.EMERGENCY
    }
    if (linkedFunding.isNotEmpty() && financialChanged) {
        return fail(
            if (linkedFunding.any { it.funding == Funding.FIXED_RESERVE })
                "这笔是固定支出支付，金额/时间/扣款账户请在「计划→固定支出」中处理；这里只支持改商户/分类/备注"
            else
                "这笔涉及应急金，金额/时间/扣款账户请在「计划→应急金」中处理；这里只支持改商户/分类/备注"
        )
    }

    val accountNamesForJson = accountNames
    val beforeJson = txSnapshot(tx, accountNamesForJson)

    fun finishPlan(
        updated: LedgerTransaction,
        postings: List<Posting>? = null,
        allocations: List<Allocation>? = null,
        adjustments: List<CreditObligationAdjustmentEntity> = emptyList(),
        changes: List<String>,
        impact: List<String>,
        warnings: List<String> = emptyList(),
        kind: String = "FINANCIAL"
    ): EditPlan {
        val candidate = updated.copy(
            postings = postings ?: updated.postings,
            allocations = allocations ?: updated.allocations
        )
        val errors = LedgerEngine.validate(candidate)
        if (errors.isNotEmpty()) return fail("修改后账务校验失败：${errors.joinToString("；")}")
        return EditPlan(
            allowed = true, updatedTx = candidate, newPostings = postings, newAllocations = allocations,
            adjustments = adjustments, changes = changes, impact = impact, warnings = warnings, kind = kind
        )
    }

    when (tx.type) {
        TxType.EXPENSE_CASH, TxType.INCOME, TxType.REFUND_CASH, TxType.TRANSFER -> {
            if (tx.postings.any { it.role != PostingRole.CASH_LEG && it.role != PostingRole.TRANSFER_OUT && it.role != PostingRole.TRANSFER_IN }) {
                return fail("该记录含非现金分录，请在对应模块处理")
            }
            val newPostings: List<Posting>
            val newAllocations: List<Allocation>
            val changes = mutableListOf<String>()
            if (tx.type == TxType.TRANSFER) {
                val outPosting = tx.postings.firstOrNull { it.role == PostingRole.TRANSFER_OUT } ?: return fail("转账缺少转出分录")
                val inPosting = tx.postings.firstOrNull { it.role == PostingRole.TRANSFER_IN } ?: return fail("转账缺少转入分录")
                val fromId = req.fromAccountId ?: outPosting.accountId
                val toId = req.toAccountId ?: inPosting.accountId
                if (fromId == toId) return fail("转出和转入账户不能相同")
                val fromAcc = accounts.firstOrNull { it.id == fromId } ?: return fail("转出账户不存在")
                val toAcc = accounts.firstOrNull { it.id == toId } ?: return fail("转入账户不存在")
                if (fromAcc.kind != AccountKind.CASH || toAcc.kind != AccountKind.CASH) return fail("转账只在现金账户之间")
                if (fromAcc.archived || toAcc.archived) return fail("已归档账户不能用于转账；请先恢复账户")
                newPostings = listOf(
                    newPosting(fromId, -amountNew, PostingRole.TRANSFER_OUT),
                    newPosting(toId, amountNew, PostingRole.TRANSFER_IN)
                )
                newAllocations = listOf(Allocation(funding = Funding.NONE, amountCents = amountNew))
                if (fromId != outPosting.accountId) changes.add("转出账户：${accountNames[outPosting.accountId] ?: "#${outPosting.accountId}"} → ${fromAcc.name}")
                if (toId != inPosting.accountId) changes.add("转入账户：${accountNames[inPosting.accountId] ?: "#${inPosting.accountId}"} → ${toAcc.name}")
            } else {
                val leg = tx.postings.firstOrNull { it.role == PostingRole.CASH_LEG } ?: return fail("现金交易缺少现金分录")
                val accId = req.accountId ?: leg.accountId
                val acc = accounts.firstOrNull { it.id == accId } ?: return fail("账户不存在")
                if (acc.kind != AccountKind.CASH) return fail("支出/收入/退款只能记到现金账户")
                if (acc.archived) return fail("已归档账户不能记账；请先恢复账户")
                val signed = when (tx.type) {
                    TxType.EXPENSE_CASH -> -amountNew
                    else -> amountNew
                }
                newPostings = listOf(newPosting(accId, signed, PostingRole.CASH_LEG))
                newAllocations = when (tx.type) {
                    TxType.INCOME -> listOf(Allocation(funding = Funding.NONE, amountCents = amountNew))
                    else -> {
                        if (tx.allocations.any { it.funding != Funding.DAILY && it.funding != Funding.CREDIT_DEFERRED }) {
                            return fail("这笔含特殊资金归属，金额请在对应入口修改")
                        }
                        listOf(Allocation(funding = Funding.DAILY, amountCents = amountNew))
                    }
                }
                if (accId != leg.accountId) {
                    if (tx.type == TxType.EXPENSE_CASH && allTx.any {
                            it.refundOfTxId == txId && it.status == TxStatus.POSTED
                        }) return fail("本笔已有退款，请先处理退款再修改扣款账户")
                    changes.add("账户：${accountNames[leg.accountId] ?: "#${leg.accountId}"} → ${acc.name}")
                }
            }
            if (amountNew != tx.amountCents) {
                changes.add("金额：${moneyText(tx.amountCents)} → ${moneyText(amountNew)}")
                if (tx.type == TxType.EXPENSE_CASH && allTx.any {
                        it.refundOfTxId == txId && it.status == TxStatus.POSTED
                    }) return fail("本笔已有退款，请先处理退款再修改原金额")
                if (tx.type == TxType.REFUND_CASH) {
                    val original = tx.refundOfTxId?.let { loadTransaction(it) }
                    if (original != null) {
                        val otherRefundsList = allTx.filter {
                            it.id != tx.id && it.status == TxStatus.POSTED && it.refundOfTxId == original.id
                        }
                        val otherRefunds = otherRefundsList.sumExactOf { it.amountCents }
                        if (amountNew > original.amountCents - otherRefunds) {
                            return fail("退款合计不能超过原交易金额 ${moneyText(original.amountCents)}（其他退款 ${Money.format(otherRefunds)}）")
                        }
                        // R11: 校验日常分摊桶上限，避免纯 DAILY 退款编辑透支混合原交易的 DAILY 桶
                        val origDaily = original.allocations.filter { it.funding == Funding.DAILY }.sumExactOf { it.amountCents }
                        val otherDaily = otherRefundsList.flatMap { it.allocations }
                            .filter { it.funding == Funding.DAILY }
                            .sumExactOf { it.amountCents }
                        if (amountNew > origDaily - otherDaily) {
                            return fail("日常退款合计不能超过原交易日常分摊 ${moneyText(origDaily)}（其他日常退款 ${Money.format(otherDaily)}）")
                        }
                    }
                }
            }
            if (occurredNew != tx.occurredAt) changes.add("时间：${formatDateTime(tx.occurredAt)} → ${formatDateTime(occurredNew)}")
            if (merchantNew != tx.merchant) changes.add("商户：${tx.merchant ?: "（空）"} → ${merchantNew ?: "（空）"}")
            if (categoryNew != tx.category) changes.add("分类：${tx.category ?: "（空）"} → ${categoryNew ?: "（空）"}")
            if (noteNew != tx.note) changes.add("备注：${tx.note.ifBlank { "（空）" }} → ${noteNew.ifBlank { "（空）" }}")

            val impact = mutableListOf<String>()
            val updated = tx.copy(
                amountCents = amountNew, occurredAt = occurredNew, merchant = merchantNew,
                category = categoryNew, note = noteNew, fundingAccountId = newPostings.firstOrNull()?.accountId
            )
            val simulated = allTx.map { if (it.id == tx.id) updated.copy(postings = newPostings, allocations = newAllocations) else it }
            val affectedAccounts = (tx.postings.map { it.accountId } + newPostings.map { it.accountId }).distinct()
            for (accId in affectedAccounts) {
                val before = LedgerEngine.balanceAt(accId, snapshots, allTx, now)
                val after = LedgerEngine.balanceAt(accId, snapshots, simulated, now)
                if (before != after) {
                    impact.add("${accountNames[accId] ?: "账户"} 当前余额：${moneyText(before)} → ${moneyText(after)}")
                }
            }
            val dayStart = com.monertia.core.model.TimeX.at(com.monertia.core.model.TimeX.epochDay(now, zone), 0, 0, zone)
            val touchToday = occurredNew >= dayStart || tx.occurredAt >= dayStart
            if (touchToday && tx.type != TxType.TRANSFER) {
                impact.add("今天还能花会按最新金额/时间自动重算；保存前显示的是结果预览")
            } else if (!touchToday && tx.type != TxType.TRANSFER) {
                impact.add("这是过去日期的修改：不影响今天已花；会按最新余额摊入本周期剩余天数")
                val snap = snapshots.filter { it.accountId in affectedAccounts }.maxOfOrNull { it.asOf }
                if (snap != null && snap >= occurredNew) {
                    impact.add("该记录发生在余额核对之前：只改历史流水与统计，当前余额不变")
                }
            }
            if (impact.isEmpty()) impact.add("余额不变（交易在快照之前或改后净额不变）")
            return finishPlan(updated, newPostings, newAllocations, changes = changes, impact = impact)
        }

        TxType.EXPENSE_CREDIT -> {
            val creditLeg = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG } ?: return fail("信用消费缺少信用分录")
            val oldAccountId = creditLeg.accountId
            val targetAccountId = req.accountId ?: oldAccountId
            val targetAccount = accounts.firstOrNull { it.id == targetAccountId } ?: return fail("信用账户不存在")
            if (targetAccount.kind != AccountKind.CREDIT) return fail("信用消费只能改到信用账户")
            if (targetAccount.archived) return fail("已归档信用账户不能记账")
            if (req.fromAccountId != null || req.toAccountId != null) return fail("信用消费不支持转账账户字段")

            val engineBefore = creditEngineAt(now)
            val productBefore = engineBefore.products.firstOrNull { it.accountId == oldAccountId }
            val linkedPlan = db.creditPlanDao().getByPurchaseTx(txId)
            val linkedBillItem = db.creditBillItemDao().getActiveByTx(txId)
            val feeLink = db.creditFeeLinkDao().getAll().firstOrNull { it.txId == txId }
            if (feeLink != null) return fail("这是分期手续费记录，请在分期模块处理，不能直接改金额/账户")
            val refunds = allTx.filter { it.refundOfTxId == txId && it.status == TxStatus.POSTED }
            val refunded = refunds.sumExactOf { it.amountCents }
            val linkedBillIds = productBefore?.bills?.filter { txId in it.linkedTxIds }?.map { it.bill.id }.orEmpty()
            if (linkedPlan == null && linkedBillItem == null && linkedBillIds.isEmpty() && refunds.isNotEmpty()) {
                // 无账单/计划的退款：只有原消费仍作为未出账净额时才可改；退款调整存在时保守拒绝。
                val hasAdjustments = productBefore?.refundAdjustments?.any { it.refundTxId in refunds.map { r -> r.id } } == true
                if (hasAdjustments) return fail("这笔消费已有退款调整；请先在信用页处理退款改分配/调整后再改")
            }
            if (amountNew < tx.prepaidAppliedCents) {
                return fail("这笔消费已使用溢缴 ${moneyText(tx.prepaidAppliedCents)}，修改后金额不能低于已用溢缴")
            }
            if (amountNew < refunded) {
                return fail("这笔消费已退款 ${moneyText(refunded)}，修改后金额不能低于已退款；请先处理退款")
            }
            if (targetAccountId != oldAccountId) {
                if (linkedPlan != null || linkedBillItem != null || linkedBillIds.isNotEmpty() || refunds.isNotEmpty() || tx.prepaidAppliedCents > 0) {
                    return fail("这笔消费已关联账单/分期/退款/溢缴，不能更换信用产品；请先处理关联或改记到正确产品")
                }
            }
            val creditSnapshots = snapshots.filter { it.accountId == oldAccountId }
            val latestSnap = creditSnapshots.maxOfOrNull { it.asOf }
            val oldIncluded = latestSnap == null || tx.occurredAt > latestSnap
            val newIncluded = latestSnap == null || occurredNew > latestSnap
            val amountChanging = amountNew != tx.amountCents
            if (amountChanging) {
                if (!oldIncluded || !newIncluded) {
                    return fail("这笔消费发生在信用余额核对（快照）之前或修改后会落到核对之前；修改金额会破坏对账，请通过信用调整/补录处理")
                }
            }
            if (occurredNew != tx.occurredAt && oldIncluded != newIncluded) {
                return fail("修改时间会跨过信用余额核对（快照），导致当前待还不一致；请选择核对之后的日期")
            }
            if (targetAccountId != oldAccountId) {
                val targetSnap = snapshots.filter { it.accountId == targetAccountId }.maxOfOrNull { it.asOf }
                if (targetSnap != null && occurredNew <= targetSnap) {
                    return fail("目标信用账户有余额核对快照；这笔消费日期在核对之前，无法直接转入该产品")
                }
            }
            // 关联义务：为金额差写 CORRECTION 调整
            val adjustments = mutableListOf<CreditObligationAdjustmentEntity>()
            val impact = mutableListOf<String>()
            val delta = amountNew - tx.amountCents
            if (delta != 0L) {
                val product = productBefore
                if (product == null && linkedPlan == null && linkedBillItem == null && linkedBillIds.isEmpty()) {
                    // 未出账、无关联：直接改交易金额，U/D 自动变化；无需调整。
                } else if (product != null) {
                    data class Target(val billId: Long?, val periodId: Long?, val dueDate: Long, val outstanding: Long, val planId: Long?)
                    val targets = mutableListOf<Target>()
                    if (linkedPlan != null) {
                        val planState = product.plans.firstOrNull { it.plan.id == linkedPlan.id }
                        if (planState == null) {
                            // 引擎里找不到（可能作废/异常）：保守拒绝
                            return fail("该分期计划当前不可用，无法安全修正金额；请在分期模块处理")
                        }
                        for (p in planState.periods.sortedBy { it.period.dueDate }) {
                            val billId = p.period.includedInBillId
                            if (billId != null) {
                                if (targets.none { it.billId == billId }) {
                                    val billState = product.bills.firstOrNull { it.bill.id == billId }
                                    if (billState != null) {
                                        targets.add(Target(billId, null, billState.bill.dueDate, billState.outstandingCents, null))
                                    }
                                }
                            } else {
                                targets.add(Target(null, p.period.id, p.period.dueDate, p.outstandingCents, linkedPlan.id))
                            }
                        }
                    } else {
                        for (billId in linkedBillIds) {
                            val billState = product.bills.firstOrNull { it.bill.id == billId }
                            if (billState != null) targets.add(Target(billId, null, billState.bill.dueDate, billState.outstandingCents, null))
                        }
                        if (targets.isEmpty() && linkedBillItem != null) {
                            val billState = product.bills.firstOrNull { it.bill.id == linkedBillItem.billId }
                            if (billState != null) targets.add(Target(billState.bill.id, null, billState.bill.dueDate, billState.outstandingCents, null))
                        }
                    }
                    if (targets.isEmpty()) {
                        return fail("这笔消费已关联信用义务，但当前找不到可修正的账单/期次；请先在信用页核对后处理")
                    }
                    val sorted = targets.sortedByDescending { it.dueDate }
                    if (delta < 0) {
                        var remaining = -delta
                        for (t in sorted) {
                            if (remaining <= 0) break
                            val take = minOf(remaining, t.outstanding)
                            if (take <= 0) continue
                            adjustments.add(
                                CreditObligationAdjustmentEntity(
                                    creditAccountId = oldAccountId, planId = t.planId,
                                    billId = t.billId, periodId = t.periodId,
                                    kind = if (t.billId != null) ObligationAdjustmentKind.CORRECTION_BILL.name else ObligationAdjustmentKind.CORRECTION_PERIOD.name,
                                    amountCents = take, refundTxId = null, status = CreditRecordStatus.ACTIVE.name,
                                    note = "correction tx=$txId", createdAt = now
                                )
                            )
                            remaining -= take
                        }
                        if (remaining > 0) {
                            return fail(
                                "改小 ${moneyText(-delta)} 中只有 ${moneyText(-delta - remaining)} 是未还部分；" +
                                    "剩余 ${moneyText(remaining)} 会低于已还金额。请先撤销/改分配相关还款，再修改金额"
                            )
                        }
                    } else {
                        val last = sorted.first()
                        adjustments.add(
                            CreditObligationAdjustmentEntity(
                                creditAccountId = oldAccountId, planId = last.planId,
                                billId = last.billId, periodId = last.periodId,
                                kind = if (last.billId != null) ObligationAdjustmentKind.CORRECTION_BILL.name else ObligationAdjustmentKind.CORRECTION_PERIOD.name,
                                amountCents = -delta, refundTxId = null, status = CreditRecordStatus.ACTIVE.name,
                                note = "correction tx=$txId", createdAt = now
                            )
                        )
                    }
                    impact.add("信用 ${product.name} 当前待还将随金额变化 ${moneyText(delta)}；对应账单/期次的剩余应还由系统自动修正（不是退款）")
                }
            }
            val newPostings = listOf(newPosting(targetAccountId, -amountNew, PostingRole.CREDIT_LEG))
            if (tx.allocations.any { it.funding != Funding.DAILY && it.funding != Funding.CREDIT_DEFERRED }) {
                return fail("这笔信用消费含特殊资金归属，无法直接修改金额")
            }
            val newAllocations = if (tx.allocations.any { it.funding == Funding.DAILY }) {
                // 历史 M1 信用消费保留 DAILY；重建时保持原 funding 集合。
                listOf(Allocation(funding = Funding.DAILY, amountCents = amountNew))
            } else {
                listOf(Allocation(funding = Funding.CREDIT_DEFERRED, amountCents = amountNew))
            }
            val changes = buildList {
                if (amountNew != tx.amountCents) add("金额：${moneyText(tx.amountCents)} → ${moneyText(amountNew)}")
                if (occurredNew != tx.occurredAt) add("时间：${formatDateTime(tx.occurredAt)} → ${formatDateTime(occurredNew)}")
                if (merchantNew != tx.merchant) add("商户：${tx.merchant ?: "（空）"} → ${merchantNew ?: "（空）"}")
                if (categoryNew != tx.category) add("分类：${tx.category ?: "（空）"} → ${categoryNew ?: "（空）"}")
                if (noteNew != tx.note) add("备注：${tx.note.ifBlank { "（空）" }} → ${noteNew.ifBlank { "（空）" }}")
                if (targetAccountId != oldAccountId) add("信用账户：${accountNames[oldAccountId] ?: "#$oldAccountId"} → ${targetAccount.name}")
            }
            if (amountNew != tx.amountCents) {
                impact.add("今天还能花：普通信用消费不占今日现金额度；若已出账/进入近期应还，额度会按新的近期应还自动重算")
            }
            if (impact.isEmpty()) impact.add("只修改展示信息，不影响余额、今日额度或信用义务")
            val updated = tx.copy(
                amountCents = amountNew, occurredAt = occurredNew, merchant = merchantNew,
                category = categoryNew, note = noteNew, fundingAccountId = targetAccountId
            )
            return finishPlan(updated, newPostings, newAllocations, adjustments, changes, impact, kind = "FINANCIAL")
        }

        TxType.REPAYMENT -> {
            if (tx.reversalOfTxId != null || allTx.any { it.reversalOfTxId == tx.id && it.status == TxStatus.POSTED }) {
                return fail("已撤销的还款或冲销记录不能修改账户或时间")
            }
            if (amountNew != tx.amountCents) {
                return fail(
                    "还款金额变更需要重新分配已还目标，不能只改交易金额；" +
                        "请先「撤销还款」再按新金额重新记录（系统会保留撤销记录，不会留下半改状态）"
                )
            }
            val cashPost = tx.postings.firstOrNull { it.role == PostingRole.CASH_LEG } ?: return fail("还款缺少扣款分录")
            val creditPost = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG } ?: return fail("还款缺少信用分录")
            val newCashId = req.accountId ?: cashPost.accountId
            val acc = accounts.firstOrNull { it.id == newCashId } ?: return fail("扣款账户不存在")
            if (acc.kind != AccountKind.CASH) return fail("还款扣款账户必须是现金账户")
            if (acc.archived) return fail("已归档账户不能用于还款")
            if (newCashId == cashPost.accountId && occurredNew == tx.occurredAt) return metadataOnlyPlan()
            val creditSnap = LedgerEngine.latestSnapshot(snapshots, creditPost.accountId, now)?.asOf
            if (creditSnap != null && ((tx.occurredAt <= creditSnap) != (occurredNew <= creditSnap))) {
                return fail("不能把还款时间移跨信用余额核对快照，否则会破坏信用对账守恒")
            }
            val newPostings = listOf(
                newPosting(newCashId, -tx.amountCents, PostingRole.CASH_LEG),
                newPosting(creditPost.accountId, tx.amountCents, PostingRole.CREDIT_LEG)
            )
            val changes = buildList {
                if (newCashId != cashPost.accountId) add("扣款账户：${accountNames[cashPost.accountId] ?: "#${cashPost.accountId}"} → ${acc.name}")
                if (occurredNew != tx.occurredAt) add("时间：${formatDateTime(tx.occurredAt)} → ${formatDateTime(occurredNew)}")
                if (merchantNew != tx.merchant) add("商户：${tx.merchant ?: "（空）"} → ${merchantNew ?: "（空）"}")
                if (noteNew != tx.note) add("备注：${tx.note.ifBlank { "（空）" }} → ${noteNew.ifBlank { "（空）" }}")
            }
            val updated = tx.copy(
                occurredAt = occurredNew, merchant = merchantNew, note = noteNew,
                fundingAccountId = newCashId
            )
            val impact = mutableListOf<String>()
            val simulated = allTx.map { if (it.id == tx.id) updated.copy(postings = newPostings) else it }
            for (accId in listOf(cashPost.accountId, newCashId).distinct()) {
                val before = LedgerEngine.balanceAt(accId, snapshots, allTx, now)
                val after = LedgerEngine.balanceAt(accId, snapshots, simulated, now)
                if (before != after) impact.add("${accountNames[accId] ?: "账户"} 当前余额：${moneyText(before)} → ${moneyText(after)}")
            }
            if (impact.isEmpty()) impact.add("还款金额与分配不变；不改变信用待还/近期应还")
            return finishPlan(updated, newPostings, tx.allocations, changes = changes, impact = impact)
        }

        TxType.REFUND_CREDIT -> {
            return fail(
                "信用退款已生成退款调整，不能直接改金额/账户；请在信用页使用「退款改分配」处理归属，" +
                    "如需重记请先撤销退款（若可用）后重新记录"
            )
        }

        else -> return fail("该交易类型暂不支持修改")
    }
}

suspend fun MonertiaRepository.previewEditTransaction(txId: Long, req: TxEditRequest): EditPreview {
    var tx = 0L
    val plan = try {
        planEdit(txId, req, System.currentTimeMillis())
    } catch (e: Exception) {
        return EditPreview(allowed = false, error = e.message ?: "无法修改")
    }
    return EditPreview(
        allowed = plan.allowed, error = plan.error, changes = plan.changes,
        impact = plan.impact, warnings = plan.warnings, revisionKind = plan.kind
    )
}

/**
 * 原子提交修改：同一事务内重新计算 Plan → 更新交易/分录/分配 → 写信用修正调整 → 对账义务 → 修订/审计。
 * 预览与提交共用 planEdit；任何校验失败整体回滚。
 */
suspend fun MonertiaRepository.editTransaction(
    txId: Long,
    req: TxEditRequest,
    reason: String = "修改交易",
    now: Long = System.currentTimeMillis()
): EditResult {
    val result = db.withTransaction {
        val plan = planEdit(txId, req, now)
        if (!plan.allowed || plan.updatedTx == null) {
            throw IllegalArgumentException(plan.error ?: "无法修改这笔记录")
        }
        val beforeEntity = db.transactionDao().getById(txId) ?: error("交易不存在")
        val accounts = db.accountDao().getAll().associate { it.id to it.name }
        val beforeJson = txSnapshot(loadTransaction(txId)!!, accounts)
        val updated = plan.updatedTx
        val updatedEntity = beforeEntity.copy(
            amountCents = updated.amountCents,
            occurredAt = updated.occurredAt,
            merchant = updated.merchant,
            category = updated.category,
            note = updated.note,
            fundingAccountId = updated.fundingAccountId,
            editedAt = now
        )
        db.transactionDao().update(updatedEntity)
        if (plan.newPostings != null) {
            db.transactionDao().deletePostings(txId)
            db.transactionDao().insertPostings(plan.newPostings.map { it.copy(txId = txId).toEntity() })
        }
        if (plan.newAllocations != null) {
            db.transactionDao().deleteAllocations(txId)
            db.transactionDao().insertAllocations(plan.newAllocations.map { it.copy(txId = txId).toEntity() })
        }
        for (adj in plan.adjustments) db.creditAdjustmentDao().insert(adj)
        if (plan.adjustments.isNotEmpty()) reconcileObligations(now)
        val afterJson = txSnapshot(loadTransaction(txId)!!, accounts)
        insertRevision(txId, plan.kind, reason, beforeJson, afterJson, plan.impact, now)
        bumpRevision(txId, now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "transaction", entityId = txId,
                detail = "edit ${plan.kind}: ${plan.changes.joinToString("; ").take(400)}"
            )
        )
        EditResult(txId = txId, revisionSeq = db.transactionRevisionDao().forTx(txId).lastOrNull()?.seq ?: 1, changes = plan.changes, impact = plan.impact)
    }
    refreshWithReason(reason, now)
    return result
}

/**
 * 删除/撤销一笔记录。
 * - 普通现金/收入/转账/退款：VOID 式标记 REVERSED（不删数据、保留来源与修订），余额自动恢复；
 * - 还款：走 M2 reverseRepayment（保留原记录+反向交易+活动分配 REVERSED）；
 * - 未出账信用消费：仅无关联/无退款/无溢缴时允许；
 * - 已入账单/分期、固定/应急支付、信用退款：明确拒绝并给出处理路径，不做半删。
 */
suspend fun MonertiaRepository.deleteTransaction(txId: Long, reason: String = "删除记录", now: Long = System.currentTimeMillis()): EditResult {
    val entityCheck = db.transactionDao().getById(txId) ?: throw IllegalArgumentException("交易不存在")
    if (entityCheck.status != TxStatus.POSTED.name) throw IllegalArgumentException("这笔记录已撤销/删除")
    if (entityCheck.type == TxType.REFUND_CREDIT.name) {
        // M4：信用退款可撤销；撤销会在同一事务里回退退款调整并校验信用守恒，失败即整笔回滚。
        return reverseCreditRefund(txId, reason, now)
    }
    val result = db.withTransaction {
        val entity = db.transactionDao().getById(txId) ?: throw IllegalArgumentException("交易不存在")
        if (entity.status != TxStatus.POSTED.name) throw IllegalArgumentException("这笔记录已撤销/删除")
        val tx = loadTransaction(txId) ?: throw IllegalArgumentException("交易不存在")
        when (tx.type) {
            TxType.REPAYMENT -> {
                reverseRepaymentInTx(txId, reason, now)
                val accounts = db.accountDao().getAll().associate { it.id to it.name }
                insertRevision(txId, "DELETE", reason, txSnapshot(tx, accounts), JSONObject(), listOf("已撤销还款：保留原记录与反向交易，分配已回退"), now)
                bumpRevision(txId, now)
                db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.REVERSE.name, entityType = "transaction", entityId = txId, detail = "delete repayment: $reason"))
                EditResult(txId, 1, listOf("已撤销还款"), listOf("还款分配已回退；信用待还/近期应还会自动重算"))
            }
            TxType.EXPENSE_CREDIT -> {
                if (db.fixedCostDao().forPayment(txId) != null) {
                    throw IllegalArgumentException("这是固定支出的信用支付记录；请先在「计划→固定支出」中处理，不能直接从账本删除，避免固定预留与信用待还脱节")
                }
                val linkedPlan = db.creditPlanDao().getByPurchaseTx(txId)
                val linkedFee = db.creditFeeLinkDao().getByTx(txId)?.takeIf { it.status == CreditRecordStatus.ACTIVE.name }
                val linkedBill = db.creditBillItemDao().getActiveByTx(txId)
                val billIds = db.creditBillDao().getAll().filter { bill ->
                    db.creditBillItemDao().getAll().any { it.txId == txId && it.billId == bill.id && it.status == "ACTIVE" }
                }.map { it.id }
                val refunds = db.transactionDao().getAll().filter { it.refundOfTxId == txId && it.status == "POSTED" }
                if (linkedPlan != null || linkedFee != null || linkedBill != null || billIds.isNotEmpty()) {
                    throw IllegalArgumentException("这笔消费已进入账单/分期（含分期手续费）；请先在信用页作废相关账单/计划或移出明细，再删除消费，避免留下无来源的义务")
                }
                if (refunds.isNotEmpty()) throw IllegalArgumentException("这笔消费已有退款 ${moneyText(refunds.sumExactOf { it.amountCents })}；请先处理退款，再删除消费")
                if (tx.prepaidAppliedCents > 0) throw IllegalArgumentException("这笔消费使用了溢缴 ${moneyText(tx.prepaidAppliedCents)}；请先处理溢缴/退款，再删除")
                val creditPost = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG } ?: throw IllegalArgumentException("信用消费缺少信用分录")
                val snap = db.snapshotDao().getAll().filter { it.accountId == creditPost.accountId }.maxOfOrNull { it.asOf }
                if (snap != null && tx.occurredAt <= snap) {
                    throw IllegalArgumentException("这笔消费在信用余额核对之前；删除会破坏对账，请通过信用调整/补录处理")
                }
                val accounts = db.accountDao().getAll().associate { it.id to it.name }
                val before = txSnapshot(tx, accounts)
                db.transactionDao().updateStatus(txId, TxStatus.REVERSED.name, now)
                insertRevision(txId, "DELETE", reason, before, JSONObject(), listOf("未出账信用消费已撤销；待还与未出账自动减少"), now)
                bumpRevision(txId, now)
                db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.REVERSE.name, entityType = "transaction", entityId = txId, detail = "delete credit expense: $reason"))
                EditResult(txId, 1, listOf("已删除未出账信用消费"), listOf("信用待还/未出账自动减少；今日现金额度不受影响"))
            }
            else -> {
                val linkedFunding = tx.allocations.filter { it.funding == Funding.FIXED_RESERVE || it.funding == Funding.EMERGENCY }
                if (linkedFunding.isNotEmpty()) {
                    throw IllegalArgumentException(
                        if (linkedFunding.any { it.funding == Funding.FIXED_RESERVE })
                            "这是固定支出支付记录；请先在「计划→固定支出」中处理（取消/更正），不能直接从账本删除，避免预留与支付脱节"
                        else "这笔涉及应急金；请先在「计划→应急金」中处理，不能直接从账本删除，避免应急余额与支出脱节"
                    )
                }
                if (tx.type == TxType.EXPENSE_CASH) requireNoCashRefunds(txId)
                val accounts = db.accountDao().getAll().associate { it.id to it.name }
                val before = txSnapshot(tx, accounts)
                db.transactionDao().updateStatus(txId, TxStatus.REVERSED.name, now)
                insertRevision(txId, "DELETE", reason, before, JSONObject(), listOf("记录已标记为已删除；余额与统计自动恢复，记录与来源保留可查"), now)
                bumpRevision(txId, now)
                db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.REVERSE.name, entityType = "transaction", entityId = txId, detail = "delete: $reason"))
                EditResult(txId, 1, listOf("已删除这笔记录"), listOf("余额/今日额度/信用（如适用）已按最新状态自动重算；记录仍可在账本中查看"))
            }
        }
    }
    refreshWithReason("删除记录", now)
    return result
}

/**
 * M4：撤销信用退款。
 * - 退款交易标记 REVERSED，所有 refundTxId=该交易的调整（REFUND_BILL/REFUND_PERIOD/UNALLOCATED_REFUND）标记 REVERSED；
 *   这样原消费的可退金额、账单/期次有效应还、未出账贡献与待分配 A 都按引擎公式自动恢复；
 * - 撤销前后必须满足信用守恒（Δ 不变）；若用户已用退款产生的待分配额度做了后续操作导致不平衡，整笔回滚并给出原因；
 * - 保留原退款记录、修订与审计，可追溯；之后可重新退款（金额按最新可退额校验）。
 */
suspend fun MonertiaRepository.reverseCreditRefund(
    txId: Long,
    reason: String = "撤销信用退款",
    now: Long = System.currentTimeMillis()
): EditResult {
    val entity = db.transactionDao().getById(txId) ?: throw IllegalArgumentException("退款记录不存在")
    require(entity.type == TxType.REFUND_CREDIT.name) { "只有信用退款可以撤销退款" }
    require(entity.status == TxStatus.POSTED.name) { "这笔退款已撤销/不可重复撤销" }
    val refund = loadTransaction(txId) ?: throw IllegalArgumentException("退款记录不存在")
    val productId = refund.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
        ?: throw IllegalArgumentException("退款记录缺少信用分录，无法安全撤销")
    val result = db.withTransaction {
        val accounts = db.accountDao().getAll().associate { it.id to it.name }
        val before = txSnapshot(refund, accounts)
        val beforeDelta = creditEngineAt(now).products.firstOrNull { it.accountId == productId }?.deltaCents ?: 0L
        val activeAdj = db.creditAdjustmentDao().getActive().filter { it.refundTxId == txId }
        val reversedAdj = activeAdj.sumExactOf { it.amountCents }
        for (adj in activeAdj) {
            db.creditAdjustmentDao().update(
                adj.copy(status = CreditRecordStatus.REVERSED.name, reversedAt = now)
            )
        }
        db.transactionDao().updateStatus(txId, TxStatus.REVERSED.name, now)
        // 恢复原消费的可退额/账单期次余额后，清理无来源的待分配（reconcile 会按守恒调整，若仍有断链则下面校验会拒绝）。
        reconcileObligations(now)
        val productAfter = creditEngineAt(now).products.firstOrNull { it.accountId == productId }
        val afterDelta = productAfter?.deltaCents ?: 0L
        if (afterDelta != beforeDelta) {
            throw IllegalArgumentException(
                "撤销退款后信用账目校验未通过（待核对差额 ${Money.format(afterDelta)}）；" +
                    "通常是因为退款产生的待分配/溢缴已被后续还款、账单或分期使用。请先在信用页撤销相关分配/还款后再撤销退款，本次操作已整体回滚"
            )
        }
        val impact = buildList {
            add("原消费可退金额恢复 ${moneyText(refund.amountCents)}；退款调整回退 ${moneyText(reversedAdj)}")
            add("信用待还、未出账、近期应还与额度自动按最新状态重算")
        }
        insertRevision(txId, "REVERSE_REFUND", reason, before, JSONObject(), impact, now)
        bumpRevision(txId, now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.REVERSE.name, entityType = "credit_refund",
                entityId = txId,
                detail = "reverse credit refund ${moneyText(refund.amountCents)}; adjustments=$reversedAdj; reason=$reason"
            )
        )
        EditResult(txId, 1, listOf("已撤销信用退款 ${moneyText(refund.amountCents)}"), impact)
    }
    refreshWithReason("撤销信用退款", now)
    return result
}

/**
 * M4：撤销固定支出的最后一笔支付（支付更正 = 撤销上一笔后按正确金额重付）。
 * - 只允许撤销“最近一笔”支付；之前若有多笔支付，自动回退到上一笔的 paidTxId/已付金额（不丢历史）；
 * - 现金支付：交易标记 REVERSED → 现金余额恢复、固定预留/日常超付自动恢复；不伪造退款/收入；
 * - 信用支付：仅限尚未出账、未转分期、未退款、且撤销后信用账目仍守恒的未出账消费；撤销后未出账/待还自动减少，
 *   曾用溢缴抵扣的支付会恢复溢缴（若溢缴已被后续消费占用，守恒校验失败并整体回滚）；
 *   已出账/已分期时给出“先移出账单/作废分期”的明确路径并拒绝（不半改）；
 * - 撤销前后校验支付记录与已付金额一致、信用 Δ 守恒；失败整笔回滚；保留修订/审计，之后可重新支付。
 */
suspend fun MonertiaRepository.reverseFixedPayment(
    fixedCostId: Long,
    reason: String = "撤销固定支付",
    now: Long = System.currentTimeMillis(),
    reviewed: FixedCost? = null
): FixedCostReverseResult {
    val result = db.withTransaction {
        val cost = db.fixedCostDao().getById(fixedCostId)?.toDomain() ?: throw IllegalArgumentException("固定支出不存在")
        require(
            cost.status == FixedCostStatus.PLANNED || cost.status == FixedCostStatus.PARTIAL ||
                cost.status == FixedCostStatus.PAID || cost.status == FixedCostStatus.CYCLE_CLOSED
        ) { "已取消/已结转的固定支出不能撤销支付" }
        val paidTxId = cost.paidTxId ?: throw IllegalArgumentException("这笔固定支出没有可撤销的支付记录")
        val entity = db.transactionDao().getById(paidTxId) ?: throw IllegalArgumentException("支付记录不存在")
        require(entity.status == TxStatus.POSTED.name) { "这笔支付记录已撤销，不能重复撤销" }
        val tx = loadTransaction(paidTxId) ?: throw IllegalArgumentException("支付记录不存在")
        require(reviewed == null || cost == reviewed) { "支付记录已变化，请重新核对" }
        val owner = db.cycleDao().latest()
        require(owner?.id == cost.cycleId) { "这笔支付所属周期已完成交接，请核对结算记录" }
        val linked = db.fixedCostDao().payments(cost.id).filter { it.status == TxStatus.POSTED.name }
        require(linked.firstOrNull()?.id == paidTxId) { "只能撤销最近一笔支付" }
        val anchored = tx.allocations.any { it.fixedCostId == cost.id } ||
            db.auditDao().forEntity("transaction", paidTxId).any {
                it.action == AuditAction.CREATE.name && it.detail.startsWith("fixed cost credit payment #${cost.id} actual=")
            }
        require(anchored) { "支付记录与固定支出不匹配，请先核对流水" }
        val prior = linked.drop(1)
        val priorSum = prior.fold(0L) { sum, item -> Math.addExact(sum, item.amountCents) }
        val expectedPaid = minOf(cost.plannedCents, Math.addExact(priorSum, tx.amountCents))
        require(cost.paidCents == expectedPaid) {
            "已付金额与支付记录不一致（记录 ${moneyText(cost.paidCents)}，应为 ${moneyText(expectedPaid)}），请勿直接撤销，先核对支付记录"
        }
        val refunds = db.transactionDao().getAll().filter {
            it.refundOfTxId == paidTxId && it.status == TxStatus.POSTED.name
        }
        require(refunds.isEmpty()) { "这笔支付已有退款/退回记录，不能直接撤销；请先处理退款" }
        val viaCredit = tx.type == TxType.EXPENSE_CREDIT
        var creditAccountId: Long? = null
        if (viaCredit) {
            val creditPost = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
                ?: throw IllegalArgumentException("信用支付缺少信用分录")
            creditAccountId = creditPost
            require(db.creditPlanDao().getByPurchaseTx(paidTxId) == null) {
                "这笔信用支付已转为分期；请先在信用页作废分期（或撤销分期）后再撤销固定支付"
            }
            require(db.creditBillItemDao().getActiveByTx(paidTxId) == null) {
                "这笔信用支付已进入账单；请先在信用页把该笔移出账单/作废账单后再撤销固定支付"
            }
        } else {
            require(tx.type == TxType.EXPENSE_CASH) { "不支持的固定支出支付类型" }
        }
        val beforeCreditDelta = if (viaCredit) {
            creditEngineAt(now).products.firstOrNull { it.accountId == creditAccountId }?.deltaCents ?: 0L
        } else 0L
        val accounts = db.accountDao().getAll().associate { it.id to it.name }
        val before = txSnapshot(tx, accounts)
        db.transactionDao().updateStatus(paidTxId, TxStatus.REVERSED.name, now)
        val newPaid = minOf(cost.plannedCents, priorSum)
        val newStatus = when {
            newPaid >= cost.plannedCents -> FixedCostStatus.PAID
            owner?.status == BudgetCycleStatus.CLOSED.name -> FixedCostStatus.CYCLE_CLOSED
            newPaid <= 0L -> FixedCostStatus.PLANNED
            else -> FixedCostStatus.PARTIAL
        }
        val previousPayment = prior.maxByOrNull { it.id }
        db.fixedCostDao().update(
            cost.toEntity().copy(
                paidCents = newPaid,
                status = newStatus.name,
                paidTxId = previousPayment?.id,
                paidAt = if (newStatus == FixedCostStatus.PAID) cost.paidAt else null,
                actualPaidCents = previousPayment?.amountCents,
                updatedAt = now
            )
        )
        if (viaCredit) {
            reconcileObligations(now)
            val afterDelta = creditEngineAt(now).products.firstOrNull { it.accountId == creditAccountId }?.deltaCents ?: 0L
            if (afterDelta != beforeCreditDelta) {
                val prepaidHint = if (tx.prepaidAppliedCents > 0L) {
                    "；这笔支付曾使用溢缴 ${moneyText(tx.prepaidAppliedCents)}，撤销会恢复溢缴并减少欠款，但溢缴可能已被后续信用消费/还款占用，当前无法保持信用账目平衡，请先核对相关信用记录后再撤销"
                } else ""
                throw IllegalArgumentException(
                    "撤销固定信用支付后信用账目校验未通过（待核对差额 ${Money.format(afterDelta)}）$prepaidHint；本次操作已整体回滚"
                )
            }
        }
        val remaining = (cost.plannedCents - newPaid).coerceAtLeast(0L)
        val impact = buildList {
            add("已撤销${if (viaCredit) "信用" else "现金"}支付 ${moneyText(tx.amountCents)}；这笔交易标记为已撤销，保留可查")
            add("固定支出回到 ${fixedStatusLabel(newStatus)}；剩余待付 ${moneyText(remaining)}，预留按最新状态自动恢复")
            if (viaCredit) add("未出账信用消费同步减少；现金余额不变")
            else add("现金余额恢复 ${moneyText(tx.amountCents)}；固定预留/日常超付按原分摊自动恢复")
        }
        insertRevision(paidTxId, "REVERSE_FIXED_PAYMENT", reason, before, JSONObject(), impact, now)
        bumpRevision(paidTxId, now)
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.REVERSE.name, entityType = "fixed_cost", entityId = fixedCostId,
                detail = "reverse fixed payment tx=$paidTxId amount=${tx.amountCents} viaCredit=$viaCredit newPaid=$newPaid status=${newStatus.name} reason=$reason"
            )
        )
        FixedCostReverseResult(
            fixedCostId = fixedCostId,
            reversedTxId = paidTxId,
            paidCents = newPaid,
            status = newStatus.name,
            viaCredit = viaCredit,
            remainingCents = remaining,
            message = "已撤销支付；剩余 ${Money.format(remaining)} 可重新支付或取消"
        )
    }
    refreshWithReason("撤销固定支付", now)
    return result
}

private fun fixedStatusLabel(status: FixedCostStatus): String = when (status) {
    FixedCostStatus.PLANNED -> "待付"
    FixedCostStatus.PARTIAL -> "部分已付"
    FixedCostStatus.PAID -> "已付清"
    FixedCostStatus.CANCELLED -> "已取消"
    FixedCostStatus.CARRIED -> "已带入新周期"
    FixedCostStatus.CYCLE_CLOSED -> "周期已结束待承接"
}
