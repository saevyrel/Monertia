package com.monertia.core.ledger

import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf

/** 交易构造：只负责生成结构正确的 postings/allocations，不写库、不改变状态。 */
object Transactions {

    fun expenseCash(
        amountCents: Long,
        cashAccountId: Long,
        allocations: List<Allocation>,
        occurredAt: Long,
        merchant: String? = null,
        channel: String? = null,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction = finish(
        LedgerTransaction(
            type = TxType.EXPENSE_CASH, amountCents = amountCents, occurredAt = occurredAt,
            merchant = merchant, channel = channel, note = note, source = source,
            postings = listOf(
                Posting(accountId = cashAccountId, amountCents = -amountCents, role = PostingRole.CASH_LEG)
            ),
            allocations = allocations
        )
    )

    fun expenseCredit(
        amountCents: Long,
        creditAccountId: Long,
        allocations: List<Allocation>,
        occurredAt: Long,
        merchant: String? = null,
        channel: String? = null,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction = finish(
        LedgerTransaction(
            type = TxType.EXPENSE_CREDIT, amountCents = amountCents, occurredAt = occurredAt,
            merchant = merchant, channel = channel, note = note, source = source,
            postings = listOf(
                Posting(accountId = creditAccountId, amountCents = -amountCents, role = PostingRole.CREDIT_LEG)
            ),
            allocations = allocations
        )
    )

    /**
     * M2 信用消费：完整金额入账，`prepaidAppliedCents` 仅记录应用溢缴，不生成非现金分录；
     * 资金归属使用 `CREDIT_DEFERRED`（不进现金预算占用）。
     */
    fun creditExpense(
        amountCents: Long,
        creditAccountId: Long,
        prepaidAppliedCents: Long,
        occurredAt: Long,
        merchant: String? = null,
        channel: String? = null,
        category: String? = null,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction {
        require(amountCents > 0) { "金额必须为正" }
        require(prepaidAppliedCents >= 0 && prepaidAppliedCents <= amountCents) {
            "prepaidAppliedCents 必须在 0..金额"
        }
        return finish(
            LedgerTransaction(
                type = TxType.EXPENSE_CREDIT, amountCents = amountCents, occurredAt = occurredAt,
                merchant = merchant, channel = channel, category = category, note = note, source = source,
                fundingAccountId = creditAccountId,
                fundingStatus = FundingStatus.CONFIRMED,
                prepaidAppliedCents = prepaidAppliedCents,
                postings = listOf(
                    Posting(accountId = creditAccountId, amountCents = -amountCents, role = PostingRole.CREDIT_LEG)
                ),
                allocations = listOf(Allocation(funding = Funding.CREDIT_DEFERRED, amountCents = amountCents))
            )
        )
    }

    /** M2 信用退款：完整金额反向分录；退款调整/分摊由 Repository 在持久化时追加。 */
    fun creditRefund(
        original: LedgerTransaction,
        amountCents: Long = original.amountCents,
        occurredAt: Long,
        merchant: String? = original.merchant,
        channel: String? = original.channel,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction {
        require(original.type == TxType.EXPENSE_CREDIT || original.type == TxType.REFUND_CREDIT) {
            "只有信用支出/信用退款可以再退款"
        }
        require(amountCents > 0 && amountCents <= original.amountCents) { "退款金额必须 1..原交易金额" }
        val creditLeg = original.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }
            ?: error("信用交易缺少信用分录")
        return finish(
            LedgerTransaction(
                type = TxType.REFUND_CREDIT, amountCents = amountCents, occurredAt = occurredAt,
                merchant = merchant, channel = channel, note = note, source = source,
                refundOfTxId = original.id,
                fundingAccountId = creditLeg.accountId,
                fundingStatus = FundingStatus.CONFIRMED,
                postings = listOf(Posting(accountId = creditLeg.accountId, amountCents = amountCents, role = PostingRole.CREDIT_LEG)),
                allocations = listOf(Allocation(funding = Funding.CREDIT_DEFERRED, amountCents = amountCents))
            )
        )
    }

    fun income(
        amountCents: Long,
        cashAccountId: Long,
        occurredAt: Long,
        merchant: String? = null,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction = finish(
        LedgerTransaction(
            type = TxType.INCOME, amountCents = amountCents, occurredAt = occurredAt,
            merchant = merchant, note = note, source = source,
            postings = listOf(
                Posting(accountId = cashAccountId, amountCents = amountCents, role = PostingRole.CASH_LEG)
            ),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = amountCents))
        )
    )

    fun repayment(
        amountCents: Long,
        cashAccountId: Long,
        creditAccountId: Long,
        occurredAt: Long,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction = finish(
        LedgerTransaction(
            type = TxType.REPAYMENT, amountCents = amountCents, occurredAt = occurredAt,
            note = note, source = source,
            postings = listOf(
                Posting(accountId = cashAccountId, amountCents = -amountCents, role = PostingRole.CASH_LEG),
                Posting(accountId = creditAccountId, amountCents = amountCents, role = PostingRole.CREDIT_LEG)
            ),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = amountCents))
        )
    )

    fun transfer(
        amountCents: Long,
        fromAccountId: Long,
        toAccountId: Long,
        occurredAt: Long,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction = finish(
        LedgerTransaction(
            type = TxType.TRANSFER, amountCents = amountCents, occurredAt = occurredAt,
            note = note, source = source,
            postings = listOf(
                Posting(accountId = fromAccountId, amountCents = -amountCents, role = PostingRole.TRANSFER_OUT),
                Posting(accountId = toAccountId, amountCents = amountCents, role = PostingRole.TRANSFER_IN)
            ),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = amountCents))
        )
    )

    /** 退款：postings 与原始支出相反；allocations 默认按原交易同额冲减（用于恢复 DAILY/EMERGENCY 桶）。 */
    fun refund(
        original: LedgerTransaction,
        amountCents: Long = original.amountCents,
        occurredAt: Long,
        merchant: String? = original.merchant,
        channel: String? = original.channel,
        note: String = "",
        source: TxSource = TxSource.MANUAL
    ): LedgerTransaction {
        require(amountCents > 0 && amountCents <= original.amountCents) { "退款金额必须 1..原交易金额" }
        val allocations = scaleAllocations(original.allocations, amountCents)
        val cashLeg = original.postings.firstOrNull { it.role == PostingRole.CASH_LEG }
        val creditLeg = original.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }
        val type: TxType
        val postings: List<Posting>
        when {
            original.type == TxType.EXPENSE_CASH || original.type == TxType.REFUND_CASH -> {
                requireNotNull(cashLeg)
                type = TxType.REFUND_CASH
                postings = listOf(Posting(accountId = cashLeg.accountId, amountCents = amountCents, role = PostingRole.CASH_LEG))
            }
            original.type == TxType.EXPENSE_CREDIT || original.type == TxType.REFUND_CREDIT -> {
                requireNotNull(creditLeg)
                type = TxType.REFUND_CREDIT
                postings = listOf(Posting(accountId = creditLeg.accountId, amountCents = amountCents, role = PostingRole.CREDIT_LEG))
            }
            else -> throw IllegalArgumentException("只有支出/退款可以再退款")
        }
        return finish(
            LedgerTransaction(
                type = type, amountCents = amountCents, occurredAt = occurredAt,
                merchant = merchant, channel = channel, note = note, source = source,
                refundOfTxId = original.id, postings = postings, allocations = allocations
            )
        )
    }

    fun withId(tx: LedgerTransaction, id: Long): LedgerTransaction = tx.copy(
        id = id,
        postings = tx.postings.map { it.copy(txId = id) },
        allocations = tx.allocations.map { it.copy(txId = id) }
    )

    fun dailyAllocation(amountCents: Long): Allocation = Allocation(funding = Funding.DAILY, amountCents = amountCents)

    fun emergencyAllocation(amountCents: Long): Allocation =
        Allocation(funding = Funding.EMERGENCY, amountCents = amountCents)

    fun reserveAllocation(amountCents: Long, fixedCostId: Long): Allocation =
        Allocation(funding = Funding.FIXED_RESERVE, amountCents = amountCents, fixedCostId = fixedCostId)

    private fun finish(tx: LedgerTransaction): LedgerTransaction {
        val errors = LedgerEngine.validate(tx)
        require(errors.isEmpty()) { "非法交易：${errors.joinToString("；")}" }
        return tx
    }

    private fun scaleAllocations(original: List<Allocation>, target: Long): List<Allocation> {
        if (original.isEmpty()) return listOf(Allocation(funding = Funding.DAILY, amountCents = target))
        if (original.sumExactOf { it.amountCents } == target) {
            return original.map { it.copy(id = 0, txId = 0) }
        }
        val total = original.sumExactOf { it.amountCents }
        require(total > 0)
        require(target in 1..total && original.all { it.amountCents >= 0 })
        // 按剩余可退资金同比例分配。乘积可能超过 Long，尾差优先日常且不超过每项余额。
        val scaled = original.map {
            val share = it.amountCents.toBigInteger() * target.toBigInteger() / total.toBigInteger()
            it.copy(id = 0, txId = 0, amountCents = share.toLong())
        }.toMutableList()
        var remainder = target - scaled.sumExactOf { it.amountCents }
        for (index in original.indices.sortedBy { original[it].funding != Funding.DAILY }) {
            if (remainder == 0L) break
            val add = minOf(remainder, original[index].amountCents - scaled[index].amountCents)
            scaled[index] = scaled[index].copy(amountCents = scaled[index].amountCents + add)
            remainder -= add
        }
        check(remainder == 0L)
        return scaled
    }
}

/** 资金分配校验/守恒辅助。 */
object Allocations {
    fun total(allocations: List<Allocation>): Long = allocations.sumExactOf { it.amountCents }

    fun daily(allocations: List<Allocation>): Long =
        allocations.filter { it.funding == Funding.DAILY }.sumExactOf { it.amountCents }

    fun emergency(allocations: List<Allocation>): Long =
        allocations.filter { it.funding == Funding.EMERGENCY }.sumExactOf { it.amountCents }

    fun reserve(allocations: List<Allocation>): Long =
        allocations.filter { it.funding == Funding.FIXED_RESERVE }.sumExactOf { it.amountCents }

    fun validateSum(amountCents: Long, allocations: List<Allocation>): Boolean {
        var remaining = amountCents
        for (part in allocations) {
            if (part.amountCents !in 0L..remaining) return false
            remaining -= part.amountCents
        }
        return remaining == 0L
    }
}
