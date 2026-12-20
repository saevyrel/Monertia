package com.monertia.core

import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.ledger.Allocations
import com.monertia.core.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * M8.13 核心账务引擎可靠性、边界与反例回归测试：
 * - L7 / L12: 同时间戳余额快照按 (asOf, id) 全序消歧（与 DAO 排序及加载顺序无关）；
 * - L13 / L14: LedgerEngine.validate 精确大数校验分录求和，防止 64 位溢出回绕绕过，并校验同账户还款/同号转账；
 * - L15: Money.format(Long.MIN_VALUE) 与 Money.parseYuan 溢出拒绝；
 * - C13 / C14: CreditEngine 过滤 historicalOnly / occurredAt > now / occurredAt <= latestSnapshot.asOf，并排除 VOIDED 期次；
 * - 月度周期与闰年/短月/十年/极端金额边界。
 */
class M813CoreReliabilityTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun l7_equalTimestampSnapshots_alwaysSelectNewestRegardlessOfListOrder() {
        val account = Account(id = 1, name = "默认现金", kind = AccountKind.CASH)
        val t = 1_750_000_000_000L
        val older = BalanceSnapshot(id = 1, accountId = 1, asOf = t, balanceCents = 0L, reason = SnapshotReason.INITIAL, createdAt = t)
        val newer = BalanceSnapshot(id = 2, accountId = 1, asOf = t, balanceCents = 150_000L, reason = SnapshotReason.CALIBRATION, createdAt = t)

        // Room SnapshotDao.getAll() returns ORDER BY asOf ASC -> [older(id=1), newer(id=2)]
        assertEquals(
            "升序排列时同刻快照必须选较新的 id=2 快照，不能回退到旧快照",
            150_000L,
            LedgerEngine.balanceAt(account.id, listOf(older, newer), emptyList(), t)
        )
        // Reverse order [newer(id=2), older(id=1)] must yield identical result (order independence L12)
        assertEquals(
            "降序排列时同刻快照必须与升序结果一致",
            150_000L,
            LedgerEngine.balanceAt(account.id, listOf(newer, older), emptyList(), t)
        )
    }

    @Test
    fun l13_validateRejects64BitPostingSumOverflowAndMalformedTransferOrRepayment() {
        // Long.MAX_VALUE + Long.MAX_VALUE + 2 wraps to 0L in 64-bit signed arithmetic!
        val wrapTransfer = LedgerTransaction(
            id = 1,
            type = TxType.TRANSFER,
            amountCents = 2L,
            occurredAt = 1000L,
            postings = listOf(
                Posting(accountId = 1, amountCents = Long.MAX_VALUE, role = PostingRole.TRANSFER_OUT),
                Posting(accountId = 2, amountCents = Long.MAX_VALUE, role = PostingRole.TRANSFER_IN),
                Posting(accountId = 3, amountCents = 2L, role = PostingRole.TRANSFER_IN)
            ),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = 2L))
        )
        val wrapErrs = LedgerEngine.validate(wrapTransfer)
        assertTrue("64位溢出回绕的转账分录必须被拒绝，实际=$wrapErrs", wrapErrs.isNotEmpty())

        // Same-account repayment must be rejected
        val selfRepay = LedgerTransaction(
            id = 2,
            type = TxType.REPAYMENT,
            amountCents = 500L,
            occurredAt = 1000L,
            postings = listOf(
                Posting(accountId = 1, amountCents = -500L, role = PostingRole.CASH_LEG),
                Posting(accountId = 1, amountCents = 500L, role = PostingRole.CREDIT_LEG)
            ),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = 500L))
        )
        val selfErrs = LedgerEngine.validate(selfRepay)
        assertTrue("同账户还款必须被拒绝，实际=$selfErrs", selfErrs.isNotEmpty())
    }

    @Test
    fun l15_moneyFormatMinValueAndParseYuanOverflow() {
        val formatted = Money.format(Long.MIN_VALUE)
        assertEquals("-¥92233720368547758.08", formatted)
        assertFalse("不得出现双负号或负分：$formatted", formatted.contains("--") || formatted.contains(".-"))

        // Huge yuan string must NOT silently truncate/wrap to bogus Long
        assertNull("超出 Long 范围的金额字符串必须返回 null", Money.parseYuan("99999999999999999999999.99"))
        assertEquals(123_45L, Money.parseYuan("123.45"))
        assertEquals(0L, Money.parseYuan("0"))
    }

    @Test
    fun c13_c14_creditEngineFiltersHistoricalFutureAndPreSnapshotAndVoidedPeriods() {
        val tSnap = 1_750_000_000_000L
        val now = tSnap + 10_000L
        val creditAcc = Account(id = 2, name = "花呗", kind = AccountKind.CREDIT)
        val snap = BalanceSnapshot(id = 1, accountId = 2, asOf = tSnap, balanceCents = 0L, reason = SnapshotReason.INITIAL, createdAt = tSnap)

        val preSnapExp = Transactions.creditExpense(5000L, 2L, prepaidAppliedCents = 0L, occurredAt = tSnap).copy(id = 10)
        val historicalExp = Transactions.creditExpense(3000L, 2L, prepaidAppliedCents = 0L, occurredAt = tSnap + 1000L).copy(id = 11, historicalOnly = true)
        val futureExp = Transactions.creditExpense(7000L, 2L, prepaidAppliedCents = 0L, occurredAt = now + 60_000L).copy(id = 12)
        val validExp = Transactions.creditExpense(2000L, 2L, prepaidAppliedCents = 0L, occurredAt = tSnap + 2000L).copy(id = 13)

        val plan = CreditInstallmentPlan(
            id = 1, creditAccountId = 2, purchaseTxId = 99, title = "测试分期",
            principalCents = 1000, feeTotalCents = 0, totalDueCents = 1000,
            totalPeriods = 1, startEpochDay = 20_000L, status = InstallmentPlanStatus.ACTIVE
        )
        val voidedPeriod = CreditInstallmentPeriod(id = 1, planId = 1, creditAccountId = 2, periodIndex = 1, dueDate = 20_000L, totalDueCents = 1000, paidCents = 0, status = InstallmentPeriodStatus.VOIDED)

        val res = CreditEngine.evaluate(
            CreditInputs(
                accounts = listOf(creditAcc),
                snapshots = listOf(snap),
                transactions = listOf(preSnapExp, historicalExp, futureExp, validExp),
                profiles = emptyList(),
                bills = emptyList(),
                plans = listOf(plan),
                periods = listOf(voidedPeriod),
                allocations = emptyList(),
                billItems = emptyList(),
                feeLinks = emptyList(),
                adjustments = emptyList(),
                todayEpochDay = 20_000L,
                daysLeft = 30,
                now = now
            )
        )
        val p = res.products.single()
        assertEquals("仅有效消费计入债务", 2000L, p.debtCents)
        assertEquals("仅有效消费计入未出账，排除快照前/historicalOnly/未来交易", 2000L, p.unbilledCents)
        assertEquals("信用 Δ 必须守恒为 0", 0L, p.deltaCents)
        assertEquals("VOIDED 期次不得计入 planState.outstandingCents", 0L, res.plans.single().outstandingCents)
    }

    @Test
    fun dateAndExtremeAmountBoundaries_leapYearsShortMonthsAndLargeCash() {
        // Leap day 2024-02-29 + 12 months -> 2025-02-28; + 48 months -> 2028-02-29
        val leap = LocalDate.of(2024, 2, 29)
        assertEquals(LocalDate.of(2025, 2, 28), leap.plusMonths(12))
        assertEquals(LocalDate.of(2028, 2, 29), leap.plusMonths(48))

        // MonthlyCreditSchedule clamping on Feb 29 (leap) vs Feb 28 (non-leap) and April 30
        val feb2024 = MonthlyCreditSchedule.clampDay(2024, 2, 31)
        val feb2025 = MonthlyCreditSchedule.clampDay(2025, 2, 31)
        val apr2025 = MonthlyCreditSchedule.clampDay(2025, 4, 31)
        assertEquals(LocalDate.of(2024, 2, 29), feb2024)
        assertEquals(LocalDate.of(2025, 2, 28), feb2025)
        assertEquals(LocalDate.of(2025, 4, 30), apr2025)

        // Large safe cash (1e15 cents = 10 trillion yuan) in CashflowBudgetEngine: no overflow
        val bigCash = 1_000_000_000_000_000L
        val acc = Account(id = 1, name = "现金", kind = AccountKind.CASH)
        val snap = BalanceSnapshot(id = 1, accountId = 1, asOf = 1000L, balanceCents = bigCash, reason = SnapshotReason.INITIAL, createdAt = 1000L)
        val cycle = BudgetCycle(id = 1, startEpochDay = 20_000L, endEpochDay = 20_029L)
        val nowMs = LocalDate.ofEpochDay(20_000L).atStartOfDay(zone).toInstant().toEpochMilli() + 1000L
        val creditInputs = CreditInputs(
            accounts = listOf(acc),
            snapshots = listOf(snap),
            transactions = emptyList(),
            profiles = emptyList(),
            bills = emptyList(),
            plans = emptyList(),
            periods = emptyList(),
            allocations = emptyList(),
            billItems = emptyList(),
            feeLinks = emptyList(),
            adjustments = emptyList(),
            todayEpochDay = 20_000L,
            daysLeft = 30,
            now = nowMs
        )
        val b = CashflowBudgetEngine.evaluate(
            CashflowBudgetEngine.Inputs(
                accounts = listOf(acc),
                snapshots = listOf(snap),
                transactions = emptyList(),
                emergency = EmergencyState(targetCents = 0L, initialBalanceCents = 0L, initialAt = 0L),
                fixedCosts = emptyList(),
                cycle = cycle,
                credit = creditInputs,
                now = nowMs,
                zone = zone
            )
        )
        assertEquals(bigCash, b.cashCents)
        assertEquals(bigCash, b.m6AvailableCents)
        assertEquals(bigCash / 30L, b.m6ReferenceQuotaCents)
    }

    @Test
    fun overflowGovernance_balanceAtAndSumExactNeverSilentlyWrap64Bit() {
        val acc1 = Account(id = 1, name = "A", kind = AccountKind.CASH)
        val acc2 = Account(id = 2, name = "B", kind = AccountKind.CASH)
        val halfMax = Long.MAX_VALUE / 2 + 1000L // 2 * halfMax > Long.MAX_VALUE

        // 1. 中间过程超过 Long.MAX_VALUE 但随后被抵消回 64 位安全区间时，BigInteger 精确累加必须返回准确值而不回绕
        // （直接构造历史/异常 LedgerTransaction 绕过输入上限，专项验证底层引擎层 BigInteger 防护）
        val snap = BalanceSnapshot(id = 1, accountId = 1, asOf = 100L, balanceCents = halfMax, reason = SnapshotReason.INITIAL, createdAt = 100L)
        val txAdd = LedgerTransaction(
            id = 1, type = TxType.INCOME, amountCents = halfMax, occurredAt = 200L,
            postings = listOf(Posting(accountId = 1, amountCents = halfMax, role = PostingRole.CASH_LEG)),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = halfMax))
        )
        val txSub = LedgerTransaction(
            id = 2, type = TxType.EXPENSE_CASH, amountCents = halfMax, occurredAt = 300L,
            postings = listOf(Posting(accountId = 1, amountCents = -halfMax, role = PostingRole.CASH_LEG)),
            allocations = listOf(Allocation(funding = Funding.DAILY, amountCents = halfMax))
        )
        assertEquals(
            "中间过程超 Long.MAX_VALUE 后抵消，balanceAt 必须精确等于原值而不回绕",
            halfMax,
            LedgerEngine.balanceAt(1L, listOf(snap), listOf(txAdd, txSub), 400L)
        )

        // 2. 净余额确实超出 64 位范围时必须显式抛出 ArithmeticException，绝不静默回绕为负数
        try {
            LedgerEngine.balanceAt(1L, listOf(snap), listOf(txAdd), 400L)
            fail("净余额超出 Long.MAX_VALUE 时必须抛出 ArithmeticException")
        } catch (_: ArithmeticException) {
            // expected
        }

        // 3. 多账户总现金汇总超出 Long.MAX_VALUE 时必须显式抛出 ArithmeticException，绝不静默回绕
        val snap1 = BalanceSnapshot(id = 1, accountId = 1, asOf = 100L, balanceCents = halfMax, reason = SnapshotReason.INITIAL, createdAt = 100L)
        val snap2 = BalanceSnapshot(id = 2, accountId = 2, asOf = 100L, balanceCents = halfMax, reason = SnapshotReason.INITIAL, createdAt = 100L)
        try {
            LedgerEngine.cashCents(listOf(acc1, acc2), listOf(snap1, snap2), emptyList(), 200L)
            fail("多账户现金累加超 64 位必须抛出 ArithmeticException")
        } catch (_: ArithmeticException) {
            // expected
        }

        // 4. 金额安全上限：单笔与 parseYuan 均限制在 MAX_SAFE_AMOUNT_CENTS (10^15 分 = 10万亿元) 以内
        assertNotNull(Money.parseYuan("10000000000000.00")) // 10^15 分，合法上限
        assertNull("超过 10万亿元 安全上限的输入必须被拒绝", Money.parseYuan("10000000000000.01"))
        val overAmt = SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS + 1L
        try {
            Transactions.income(overAmt, 1L, occurredAt = 200L)
            fail("Transactions.income 必须拒绝超安全上限金额")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val overCeilingTx = LedgerTransaction(
            id = 3, type = TxType.INCOME, amountCents = overAmt, occurredAt = 200L,
            postings = listOf(Posting(accountId = 1, amountCents = overAmt, role = PostingRole.CASH_LEG)),
            allocations = listOf(Allocation(funding = Funding.NONE, amountCents = overAmt))
        )
        assertTrue("超安全上限交易必须被 LedgerEngine.validate 拒绝", LedgerEngine.validate(overCeilingTx).isNotEmpty())

        // 5. API 26 兼容的 BigInteger -> Long 精确范围转换与跨项净值 (cash + prepaid - debt) 防中间溢出
        assertEquals(Long.MAX_VALUE, SafeMoneyMath.toLongExact(java.math.BigInteger.valueOf(Long.MAX_VALUE)))
        assertEquals(Long.MIN_VALUE, SafeMoneyMath.toLongExact(java.math.BigInteger.valueOf(Long.MIN_VALUE)))
        try {
            SafeMoneyMath.toLongExact(java.math.BigInteger.valueOf(Long.MAX_VALUE).add(java.math.BigInteger.ONE))
            fail("超过 Long.MAX_VALUE 必须抛出 ArithmeticException")
        } catch (_: ArithmeticException) {
            // expected
        }
        try {
            SafeMoneyMath.toLongExact(java.math.BigInteger.valueOf(Long.MIN_VALUE).subtract(java.math.BigInteger.ONE))
            fail("低于 Long.MIN_VALUE 必须抛出 ArithmeticException")
        } catch (_: ArithmeticException) {
            // expected
        }
        // cash + prepaid 超出 Long.MAX_VALUE 但减去 debt 后落回 Long 范围内，netExact 必须返回精确值不回绕
        assertEquals(
            halfMax,
            SafeMoneyMath.netExact(a = halfMax, plus = halfMax, minus = halfMax)
        )
    }

    @Test
    fun deepAudit_timeWindowsAndAllocationAggregatesNeverWrap() {
        val radii = listOf(0L, 1L, 120_000L, Long.MAX_VALUE)
        val values = listOf(Long.MIN_VALUE, Long.MIN_VALUE + 1L, -1L, 0L, 1L, Long.MAX_VALUE - 1L, Long.MAX_VALUE)
        for (a in values) for (b in values) for (radius in radii) {
            val expected = java.math.BigInteger.valueOf(a)
                .subtract(java.math.BigInteger.valueOf(b)).abs() <= java.math.BigInteger.valueOf(radius)
            assertEquals("TimeX.withinMillis($a,$b,$radius)", expected, TimeX.withinMillis(a, b, radius))
        }
        assertEquals(Long.MAX_VALUE, TimeX.distanceSaturated(Long.MIN_VALUE, Long.MAX_VALUE))
        assertEquals(Long.MIN_VALUE, TimeX.minusClamped(Long.MIN_VALUE, 1L))
        assertEquals(Long.MAX_VALUE, TimeX.plusClamped(Long.MAX_VALUE, 1L))

        val tooManySafeAmounts = List(10_000) { Allocation(funding = Funding.DAILY, amountCents = SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS) }
        try {
            Allocations.total(tooManySafeAmounts)
            fail("合法单项金额的超大聚合不得静默回绕")
        } catch (_: ArithmeticException) {
            // expected
        }
    }
}
