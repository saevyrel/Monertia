package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.AuditEventEntity
import com.monertia.core.model.AuditAction
import com.monertia.core.model.PostingRole
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType

/**
 * 撤销并重记还款（原子）：
 *
 * 在同一 Room 事务内完成两步：
 * 1. 撤销原还款（复用 [reverseRepaymentInTx] 的全部校验与回退规则：原交易须为 POSTED 的还款、有活动分配、
 *    形成的溢缴未被后续消费使用、目标账单/期次可回退；原交易保留、活动分配 REVERSED、追加重记反向交易与审计）；
 * 2. 按新内容重记一笔还款（复用 [recordCreditRepaymentInTx] 的校验与默认自动分配规则：只分配到逾期与近期；
 *    超出近期范围记待分配，超出全部欠款记溢缴）。
 *
 * 任一步失败（新金额 ≤ 0、现金/信用账户无效、原还款不可撤销等）都会整体回滚：
 * 原还款、原分配、账单/期次、现金/信用余额与审计保持调用前状态，不会留下“已撤销但未重记”的半成品。
 * 成功后两笔交易各自保留：原还款仍为 POSTED 历史行，由反向交易（reversalOfTxId=原交易）冲销；
 * 新还款为新交易；额外写入一条关联两笔交易的审计。
 *
 * 交互确认时在同一事务复核原产品、余额与同账户退款。无预览的历史调用保留原余额语义。
 *
 * @param oldTxId 原还款交易 id（须为 POSTED 的 REPAYMENT，且有活动分配）
 * @param productId 新还款记入的信用产品；M5 界面固定传原还款的信用产品。允许与旧产品不同（等价于撤销后重记到另一产品）
 * @param cashAccountId 新还款的扣款现金账户
 * @param newCents 新还款金额（分，必须 > 0）
 * @param occurredAt 新还款的发生时间
 * @param now 事务内统一使用的当前时间（撤销/审计/分配时间）
 * @return 新还款交易 id
 */
suspend fun MonertiaRepository.reverseAndRebookRepayment(
    oldTxId: Long,
    productId: Long,
    cashAccountId: Long,
    newCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    now: Long = System.currentTimeMillis(),
    reviewed: RepaymentReview? = null
): Long {
    require(newCents > 0) { "新还款金额必须大于 0" }
    val newTxId = db.withTransaction {
        val old = db.transactionDao().getById(oldTxId) ?: error("交易不存在")
        require(old.type == TxType.REPAYMENT.name) { "只有还款交易可以撤销并重记" }
        require(old.status == TxStatus.POSTED.name) { "交易已撤销或不可重记" }
        if (reviewed != null) {
            val postings = db.transactionDao().postingsFor(oldTxId)
            val original = postings.singleOrNull { it.role == PostingRole.CASH_LEG.name }
                ?: error("原还款缺少现金分录")
            require(postings.singleOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId == productId) {
                "原还款的信用产品已变化"
            }
            reviewRepayment(productId, cashAccountId, newCents, occurredAt, now, reviewed,
                returning = if (cashAccountId == original.accountId) old.amountCents else 0L)
        }
        // 1) 撤销原还款。失败时事务内尚未产生任何变更（校验全部发生在写入之前，或由事务回滚）。
        reverseRepaymentInTx(oldTxId, "撤销并重记：撤销原还款", now)
        // 2) 重记新还款。若此步失败（账户无效/分配校验失败等），同一事务回滚第 1 步的全部写入。
        val newId = recordCreditRepaymentInTx(
            creditAccountId = productId,
            cashAccountId = cashAccountId,
            amountCents = newCents,
            occurredAt = occurredAt,
            autoAllocate = true,
            allocations = null,
            note = "",
            includeFuture = false,
            now = now
        )
        // 3) 关联审计，与上述写入同事务。
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "credit_repayment",
                entityId = newId,
                detail = "reverse-and-rebook old=$oldTxId new=$newId product=$productId cash=$cashAccountId amount=$newCents"
            )
        )
        newId
    }
    refresh(now)
    return newTxId
}
