package com.monertia.core.ledger

import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.math.BigInteger

/** 账户级余额重建与资金守恒计算。所有余额查询都经过这里，禁止 UI 自行计算。 */
object LedgerEngine {

    /**
     * 按 (asOf, id, createdAt) 全序选择不超过 [at] 的最新余额快照；
     * 若三条字段仍完全相同（例如纯内存 id=0 样本），以列表靠后的更新记录为准（L7/L12）。
     */
    fun latestSnapshot(
        snapshots: List<BalanceSnapshot>,
        accountId: Long,
        at: Long
    ): BalanceSnapshot? {
        var best: BalanceSnapshot? = null
        for (snap in snapshots) {
            if (snap.accountId != accountId || snap.asOf > at) continue
            val cur = best
            if (cur == null ||
                snap.asOf > cur.asOf ||
                (snap.asOf == cur.asOf && (
                    snap.id > cur.id ||
                        (snap.id == cur.id && snap.createdAt >= cur.createdAt)
                    ))
            ) {
                best = snap
            }
        }
        return best
    }

    fun balanceBigAt(
        accountId: Long,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        at: Long
    ): BigInteger {
        val snapshot = latestSnapshot(snapshots, accountId, at)
        var balance = BigInteger.valueOf(snapshot?.balanceCents ?: 0L)
        val after = snapshot?.asOf ?: Long.MIN_VALUE
        for (tx in transactions) {
            if (tx.status != TxStatus.POSTED) continue
            if (tx.historicalOnly) continue
            if (tx.occurredAt <= after || tx.occurredAt > at) continue
            for (posting in tx.postings) {
                if (posting.accountId == accountId) {
                    balance = balance.add(BigInteger.valueOf(posting.amountCents))
                }
            }
        }
        return balance
    }

    fun balanceAt(
        accountId: Long,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        at: Long
    ): Long = SafeMoneyMath.toLongExact(balanceBigAt(accountId, snapshots, transactions, at), "账户余额")

    fun cashCents(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        at: Long
    ): Long = accounts
        .filter { it.kind == AccountKind.CASH && it.includeInAvailable && !it.archived }
        .sumExactOf { balanceAt(it.id, snapshots, transactions, at) }

    fun creditNetCents(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        at: Long
    ): Long = accounts
        .filter { it.kind == AccountKind.CREDIT && it.includeInAvailable && !it.archived }
        .sumExactOf { balanceAt(it.id, snapshots, transactions, at) }

    /** A = 现金 + 信用净头寸（信用欠款为负，溢缴为正）。 */
    fun availableCents(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        at: Long
    ): Long = SafeMoneyMath.addExact(
        cashCents(accounts, snapshots, transactions, at),
        creditNetCents(accounts, snapshots, transactions, at)
    )

    fun creditViews(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        at: Long
    ): List<CreditAccountView> = accounts
        .filter { it.kind == AccountKind.CREDIT && !it.archived }
        .map { account ->
            val net = balanceAt(account.id, snapshots, transactions, at)
            CreditAccountView(
                accountId = account.id,
                name = account.name,
                netCents = net,
                outstandingCents = if (net < 0) -net else 0L,
                prepaidCents = if (net > 0) net else 0L
            )
        }

    fun reserveCents(fixedCosts: List<FixedCost>, at: Long): Long = fixedCosts
        .filter {
            (it.status == FixedCostStatus.PLANNED || it.status == FixedCostStatus.PARTIAL) &&
                (it.paidAt == null || it.paidAt > at)
        }
        .sumExactOf { SafeMoneyMath.subExact(it.plannedCents, it.paidCents).coerceAtLeast(0L) }

    fun freeCents(availableCents: Long, emergencyCents: Long, reserveCents: Long): Long =
        SafeMoneyMath.subExact(SafeMoneyMath.subExact(availableCents, emergencyCents), reserveCents)

    /** 当日净消费：支出 DAILY allocation 为正，退款 DAILY allocation 为负。 */
    fun dailyDelta(tx: LedgerTransaction): Long {
        if (tx.status != TxStatus.POSTED) return 0L
        if (tx.historicalOnly) return 0L
        val daily = tx.allocations.filter { it.funding == Funding.DAILY }.sumExactOf { it.amountCents }
        return when (tx.type) {
            TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT -> daily
            TxType.REFUND_CASH, TxType.REFUND_CREDIT -> -daily
            else -> 0L
        }
    }

    fun dailySpentBetween(transactions: List<LedgerTransaction>, fromExclusive: Long, toInclusive: Long): Long =
        transactions
            .filter { it.occurredAt > fromExclusive && it.occurredAt <= toInclusive }
            .sumExactOf { dailyDelta(it) }

    fun deltaAvailable(tx: LedgerTransaction): Long {
        if (tx.status != TxStatus.POSTED) return 0L
        return when (tx.type) {
            TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT -> -tx.amountCents
            TxType.INCOME, TxType.REFUND_CASH, TxType.REFUND_CREDIT -> tx.amountCents
            TxType.REPAYMENT, TxType.TRANSFER -> 0L
        }
    }

    fun validate(tx: LedgerTransaction): List<String> {
        val errors = mutableListOf<String>()
        if (tx.amountCents <= 0) errors.add("金额必须为正")
        if (tx.amountCents > SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS) {
            errors.add("交易金额超出安全上限（最大 ${Money.format(SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS)}）")
        }
        if (tx.currency != "CNY") errors.add("M1 仅支持 CNY")
        if (tx.postings.isEmpty()) errors.add("缺少账户分录")
        if (tx.allocations.isEmpty()) errors.add("缺少资金分配")
        if (!Allocations.validateSum(tx.amountCents, tx.allocations)) {
            errors.add("资金分配不能为负，且合计必须等于交易金额")
        }
        if (tx.postings.any { it.amountCents == 0L }) errors.add("分录金额不能为 0")
        if (tx.postings.any { !SafeMoneyMath.isWithinCeiling(it.amountCents) }) {
            errors.add("分录金额超出安全上限")
        }
        val postingSum = tx.postings.fold(BigInteger.ZERO) { acc, p -> acc + BigInteger.valueOf(p.amountCents) }
        val amountBig = BigInteger.valueOf(tx.amountCents)
        when (tx.type) {
            TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT ->
                if (postingSum != amountBig.negate()) errors.add("支出分录之和应为 -金额")
            TxType.INCOME, TxType.REFUND_CASH, TxType.REFUND_CREDIT ->
                if (postingSum != amountBig) errors.add("收入/退款分录之和应为 +金额")
            TxType.REPAYMENT, TxType.TRANSFER ->
                if (postingSum != BigInteger.ZERO) errors.add("还款/转账分录之和应为 0")
        }
        val fundingSet = tx.allocations.map { it.funding }.toSet()
        when (tx.type) {
            TxType.EXPENSE_CASH ->
                if (fundingSet.any { it == Funding.NONE || it == Funding.CREDIT_DEFERRED }) {
                    errors.add("现金支出不能使用 NONE/CREDIT_DEFERRED 资金归属")
                }
            TxType.EXPENSE_CREDIT ->
                if (fundingSet.any { it != Funding.DAILY && it != Funding.CREDIT_DEFERRED }) {
                    // 新 M2 信用消费只用 CREDIT_DEFERRED；历史 M1 信用消费可保留 DAILY。
                    errors.add("信用支出只允许 DAILY（历史）或 CREDIT_DEFERRED 资金归属")
                }
            TxType.INCOME, TxType.REPAYMENT, TxType.TRANSFER ->
                if (tx.allocations.any { it.funding != Funding.NONE }) errors.add("该交易类型只允许 NONE 分配")
            TxType.REFUND_CASH ->
                if (fundingSet.any { it == Funding.NONE || it == Funding.CREDIT_DEFERRED }) {
                    errors.add("现金退款不能使用 NONE/CREDIT_DEFERRED 资金归属")
                }
            TxType.REFUND_CREDIT ->
                if (fundingSet.any { it != Funding.DAILY && it != Funding.CREDIT_DEFERRED }) {
                    errors.add("信用退款只允许 DAILY（历史）或 CREDIT_DEFERRED 资金归属")
                }
        }
        if (tx.type == TxType.TRANSFER) {
            val accounts = tx.postings.map { it.accountId }.toSet()
            if (accounts.size != 2) errors.add("转账必须涉及两个不同账户")
            if (tx.postings.none { it.amountCents < 0 } || tx.postings.none { it.amountCents > 0 }) {
                errors.add("转账必须同时包含转出与转入分录")
            }
        }
        if (tx.type == TxType.REPAYMENT) {
            val accounts = tx.postings.map { it.accountId }.toSet()
            if (accounts.size != 2) errors.add("还款必须涉及两个不同账户")
            if (tx.postings.none { it.amountCents < 0 } || tx.postings.none { it.amountCents > 0 }) {
                errors.add("还款必须同时包含扣款与入账分录")
            }
        }
        return errors
    }

    fun conservation(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        transactions: List<LedgerTransaction>,
        emergency: EmergencyState,
        fixedCosts: List<FixedCost>,
        at: Long
    ): ConservationReport {
        val cash = cashCents(accounts, snapshots, transactions, at)
        val creditNet = creditNetCents(accounts, snapshots, transactions, at)
        val available = SafeMoneyMath.addExact(cash, creditNet)
        val emergencyCents = emergency.balanceAt(at)
        val reserve = reserveCents(fixedCosts, at)
        val free = freeCents(available, emergencyCents, reserve)
        val errors = mutableListOf<String>()
        if (emergencyCents < 0) errors.add("应急资金为负")
        if (reserve < 0) errors.add("固定预留为负")
        val expected = SafeMoneyMath.addExact(SafeMoneyMath.addExact(emergencyCents, reserve), free)
        if (available != expected) errors.add("A != E + R + U")
        return ConservationReport(at, cash, creditNet, available, emergencyCents, reserve, free, errors.isEmpty(), errors)
    }

    data class ConservationReport(
        val at: Long,
        val cashCents: Long,
        val creditNetCents: Long,
        val availableCents: Long,
        val emergencyCents: Long,
        val reserveCents: Long,
        val freeCents: Long,
        val ok: Boolean,
        val errors: List<String>
    )
}
