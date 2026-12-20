package com.monertia.app.data

import com.monertia.core.ledger.Transactions
import com.monertia.core.ledger.Allocations
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf

// 在原写事务内检查，不能依赖详情页先前显示的可退金额。
internal suspend fun MonertiaRepository.requireNoCashRefunds(id: Long) {
    require(db.transactionDao().getAll().none { it.refundOfTxId == id && it.status == TxStatus.POSTED.name }) {
        "本笔已有退款，请先处理退款再撤销原支出。"
    }
}

internal suspend fun MonertiaRepository.allocateRemainingRefund(tx: LedgerTransaction, id: Long): LedgerTransaction {
    val original = loadTransaction(id)
    require(original != null && original.type == TxType.EXPENSE_CASH && original.status == TxStatus.POSTED) { "原支出已失效" }
    val remaining = original.allocations.toMutableList()
    var limit = original.amountCents
    require(Allocations.validateSum(limit, remaining)) { "原支出资金分配异常，请核对。" }
    val refunds = db.transactionDao().getAll().filter { it.refundOfTxId == id && it.status == TxStatus.POSTED.name }
    for (refund in refunds) {
        require(refund.amountCents in 1..limit) { "已有退款异常，请核对原支出。" }
        limit -= refund.amountCents
        val allocations = db.transactionDao().allocationsFor(refund.id).map { it.toDomain() }
        require(Allocations.validateSum(refund.amountCents, allocations)) { "已有退款资金分配异常，请核对。" }
        for (paid in allocations) {
            var left = paid.amountCents
            for ((i,part) in remaining.withIndex()) {
                if (part.funding != paid.funding || part.fixedCostId != paid.fixedCostId) continue
                val take = minOf(left,part.amountCents)
                remaining[i] = part.copy(amountCents = part.amountCents - take)
                left -= take
                if (left == 0L) break
            }
            require(left == 0L) { "历史退款与原资金来源不一致，请先核对。" }
        }
    }
    require(tx.amountCents in 1..limit && remaining.sumExactOf { it.amountCents } == limit) {
        "退款合计超过原支出或分配异常，请重新核对可退金额。"
    }
    val basis = original.copy(amountCents = limit, allocations = remaining)
    val split = Transactions.refund(basis,tx.amountCents,tx.occurredAt).allocations
    return tx.copy(allocations = split)
}
