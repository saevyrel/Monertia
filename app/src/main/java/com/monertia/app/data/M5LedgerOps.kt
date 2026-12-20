package com.monertia.app.data

import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import com.monertia.core.model.SafeMoneyMath.sumExactOf

/** M5 ledger month header summary (display-only aggregation; excludes reversed, follows V3.2: 支出含信用 / 收入). */
data class M5LedgerSummary(
    val expenseCents: Long,
    val incomeCents: Long,
    val count: Int
)

/** Refundable amount for a posted expense: original amount minus already-posted refunds of it. */
suspend fun MonertiaRepository.m5RefundableCents(txId: Long): Long {
    val tx = db.transactionDao().getById(txId) ?: return 0L
    if (tx.status != TxStatus.POSTED.name) return 0L
    if (tx.type != TxType.EXPENSE_CASH.name && tx.type != TxType.EXPENSE_CREDIT.name) return 0L
    val refunded = db.transactionDao().getAll()
        .filter { it.refundOfTxId == txId && it.status == TxStatus.POSTED.name }
        .sumExactOf { it.amountCents }
    return (tx.amountCents - refunded).coerceAtLeast(0L)
}

suspend fun MonertiaRepository.m5LedgerSummary(from: Long?, to: Long?): M5LedgerSummary {
    val rows = db.transactionDao().getAll()
    var expense = 0L
    var income = 0L
    var count = 0
    for (tx in rows) {
        if (tx.status != TxStatus.POSTED.name) continue
        if (from != null && tx.occurredAt < from) continue
        if (to != null && tx.occurredAt >= to) continue
        count += 1
        when (tx.type) {
            TxType.EXPENSE_CASH.name, TxType.EXPENSE_CREDIT.name -> expense = Math.addExact(expense, tx.amountCents)
            TxType.INCOME.name -> income = Math.addExact(income, tx.amountCents)
            else -> Unit
        }
    }
    return M5LedgerSummary(expense, income, count)
}
