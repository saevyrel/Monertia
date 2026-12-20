package com.monertia.core.credit

import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class CreditEngineM2Test {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = 20_000L
    private val now = TimeX.at(today, 12, 0, zone)
    private val yesterday = TimeX.at(today - 1, 10, 0, zone)

    private fun creditAccount(id: Long = 2, name: String = "白条") =
        Account(id, name, AccountKind.CREDIT, "CREDIT")

    private fun cashAccount(id: Long = 1, name: String = "现金") =
        Account(id, name, AccountKind.CASH, "CASH")

    private fun snap(accountId: Long, balance: Long) =
        BalanceSnapshot(accountId = accountId, asOf = yesterday, balanceCents = balance, reason = SnapshotReason.INITIAL)

    private fun profile(accountId: Long = 2, name: String = "白条", legacy: Boolean = false) =
        CreditProfile(accountId = accountId, productType = CreditProductType.BAITIAO, displayName = name, legacy = legacy)

    private fun bill(
        id: Long, account: Long = 2, due: Long, amount: Long, paid: Long = 0, status: CreditBillStatus = CreditBillStatus.OPEN
    ) = CreditBill(id = id, creditAccountId = account, dueDate = due, billAmountCents = amount, paidCents = paid, status = status)

    private fun plan(
        id: Long, account: Long = 2, purchaseTx: Long? = 10, principal: Long, fee: Long = 0,
        prepaid: Long = 0, totalDue: Long, periods: Int, start: Long = today
    ) = CreditInstallmentPlan(
        id = id, creditAccountId = account, purchaseTxId = purchaseTx, title = "分期",
        principalCents = principal, feeTotalCents = fee, prepaidAppliedCents = prepaid,
        totalDueCents = totalDue, totalPeriods = periods, startEpochDay = start
    )

    private fun period(
        id: Long, planId: Long = 1, account: Long = 2, index: Int, due: Long, amount: Long,
        paid: Long = 0, included: Long? = null, status: InstallmentPeriodStatus = InstallmentPeriodStatus.PENDING
    ) = CreditInstallmentPeriod(
        id = id, planId = planId, creditAccountId = account, periodIndex = index, dueDate = due,
        totalDueCents = amount, paidCents = paid, includedInBillId = included, status = status
    )

    private fun ev(
        accounts: List<Account> = listOf(cashAccount(), creditAccount()),
        snapshots: List<BalanceSnapshot> = listOf(snap(1, 100_000), snap(2, 0)),
        txs: List<LedgerTransaction> = emptyList(),
        profiles: List<CreditProfile> = listOf(profile()),
        bills: List<CreditBill> = emptyList(),
        plans: List<CreditInstallmentPlan> = emptyList(),
        periods: List<CreditInstallmentPeriod> = emptyList(),
        allocs: List<CreditRepaymentAllocation> = emptyList(),
        items: List<CreditBillItem> = emptyList(),
        feeLinks: List<CreditPlanFeeLink> = emptyList(),
        adjustments: List<CreditObligationAdjustment> = emptyList(),
        daysLeft: Int = 10,
        coverage: Int = 30,
        nextIncome: Long? = null,
        stored: CreditState = CreditState.INCOMPLETE,
        overview: Boolean = false
    ): CreditEngineResult = CreditEngine.evaluate(
        CreditInputs(
            accounts = accounts, snapshots = snapshots, transactions = txs, profiles = profiles,
            bills = bills, plans = plans, periods = periods, allocations = allocs, billItems = items,
            feeLinks = feeLinks, adjustments = adjustments, now = now, todayEpochDay = today,
            daysLeft = daysLeft, coverageDays = coverage, nextIncomeDateEpochDay = nextIncome,
            storedCreditState = stored, overviewConfirmed = overview
        )
    )

    @Test
    fun cr01_hWindowCoversPeriodAndNextIncome() {
        val bills = listOf(
            bill(1, due = today + 15, amount = 200),
            bill(2, due = today + 45, amount = 200)
        )
        val snapshots = listOf(snap(1, 100_000), snap(2, -400))
        var r = ev(snapshots = snapshots, bills = bills)
        assertEquals(30, r.hDays)
        assertEquals(200L, r.totals.qRawCents)
        r = ev(snapshots = snapshots, bills = bills, nextIncome = today + 40)
        assertEquals(40, r.hDays)
        assertEquals(200L, r.totals.qRawCents) // 45 天后仍不纳入
        r = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, -500)),
            bills = bills + bill(3, due = today + 35, amount = 100), nextIncome = today + 40
        )
        assertEquals(300L, r.totals.qRawCents)
        assertEquals(60, ev(snapshots = snapshots, bills = bills, coverage = 60).hDays)
    }

    @Test
    fun cr02_overdueAlwaysInQ() {
        val r = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, -100)),
            bills = listOf(bill(1, due = today - 1, amount = 100))
        )
        assertEquals(100L, r.totals.qRawCents)
        assertTrue(r.bills.single().overdue)
        assertEquals(100L, r.totals.overdueCents)
        assertEquals(0L, r.totals.deltaCents)
    }

    @Test
    fun cr03_cr04_cr23_billAndPeriodOverlapRules() {
        val p1 = plan(1, principal = 4_000, totalDue = 4_000, periods = 20)
        val periods = listOf(period(1, index = 1, due = today + 5, amount = 200, included = 1))
        val bills = listOf(
            bill(1, due = today + 5, amount = 500),
            bill(2, due = today + 45, amount = 3_800)
        )
        val snapshots = listOf(snap(1, 100_000), snap(2, -4_300))
        var r = ev(
            snapshots = snapshots, bills = bills, plans = listOf(p1), periods = periods,
            items = listOf(CreditBillItem(1, 1, null, 300))
        )
        // 账单 500 含期次 200 + 其他 300；Q 只计账单 500，不叠加期次 200；另一账单 3800 在 H 外。
        assertEquals(500L, r.totals.qRawCents)
        assertEquals(4_300, r.totals.obligationCents)
        assertEquals(0L, r.totals.deltaCents)
        // CR-23：已还 100 后 Q 贡献 400，不二次扣减、不叠加期次。
        val repay = Transactions.repayment(100, 1, 2, now).copy(id = 1)
        val paidResult = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, -4_300)),
            txs = listOf(repay),
            bills = listOf(bill(1, due = today + 5, amount = 500, paid = 100), bills[1]),
            plans = listOf(p1), periods = periods,
            allocs = listOf(CreditRepaymentAllocation(txId = 1, billId = 1, amountCents = 100, kind = RepaymentAllocationKind.BILL))
        )
        assertEquals(400L, paidResult.totals.qRawCents)
        assertEquals(4_200, paidResult.totals.obligationCents)
        assertEquals(0L, paidResult.totals.deltaCents)
        // 期次独立场景：账单 500 + 期次 200（若期次 2 也在 H 内则 500+200=700）
        val independent = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, -4_500)),
            bills = listOf(bills[0], bills[1]),
            plans = listOf(p1), periods = listOf(period(2, index = 2, due = today + 5, amount = 200)),
            items = listOf(CreditBillItem(1, 1, null, 500))
        )
        assertEquals(700L, independent.totals.qRawCents)
    }

    @Test
    fun cr05_cr31_budgetPlanCAndDualMetrics() {
        val tx = Transactions.creditExpense(4_000, 2, 0, now, merchant = "分期购买")
        val plan = plan(1, purchaseTx = tx.id, principal = 4_000, totalDue = 4_000, periods = 20)
        val periods = (1..20).map { i ->
            period(i.toLong(), index = i, due = today + (i.toLong() - 1) * 30 + 5, amount = 200)
        }
        val inputs = CashflowBudgetEngine.Inputs(
            accounts = listOf(cashAccount(), creditAccount()),
            snapshots = listOf(snap(1, 10_000), snap(2, 0)),
            transactions = listOf(tx),
            emergency = EmergencyState(0, 2_000, yesterday),
            fixedCosts = listOf(FixedCost(1, 1, "房租", 1_000)),
            cycle = BudgetCycle(1, today - 1, today + 29),
            credit = CreditInputs(
                accounts = listOf(cashAccount(), creditAccount()),
                snapshots = listOf(snap(1, 10_000), snap(2, 0)),
                transactions = listOf(tx), profiles = listOf(profile()),
                bills = emptyList(), plans = listOf(plan), periods = periods,
                allocations = emptyList(), billItems = emptyList(), feeLinks = emptyList(), adjustments = emptyList(),
                now = now, todayEpochDay = today, daysLeft = 30, coverageDays = 30,
                storedCreditState = CreditState.COMPLETE, overviewConfirmed = true
            ),
            now = now, zone = zone
        )
        val b = CashflowBudgetEngine.evaluate(inputs)
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(200L, b.qBudgetCents)
        assertEquals(10_000, b.cashCents)
        assertEquals(6_000, b.availableCents) // N = C - D
        assertEquals(2_000, b.emergencyCents)
        assertEquals(1_000, b.reserveCents) // 固定预留只计固定成本，不含 Q/信用还款
        assertEquals(7_000, b.freeCents) // U = C - E - R
        assertEquals(6_800, b.aPlanCents) // U - Q
        assertEquals(226L, b.planCents) // floor(6800 / 30)
        assertEquals(4_000, b.consumptionTodayCents)
        assertEquals(0L, b.budgetUsedTodayCents)
    }

    @Test
    fun cr34_extraRepaymentCreatesPOnlyBeyondDebt() {
        val bill = bill(1, due = today + 5, amount = 500)
        val repayment = Transactions.repayment(600, 1, 2, now).copy(id = 1)
        val p = profile()
        val allocs = listOf(
            CreditRepaymentAllocation(txId = 1, billId = 1, amountCents = 500, kind = RepaymentAllocationKind.BILL),
            CreditRepaymentAllocation(txId = 1, amountCents = 100, kind = RepaymentAllocationKind.EXTRA)
        )
        val txs = listOf(repayment)
        val r = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, -500)),
            txs = txs, bills = listOf(bill.copy(paidCents = 500, status = CreditBillStatus.PAID)),
            allocs = allocs, profiles = listOf(p)
        )
        assertEquals(0L, r.totals.debtCents)
        assertEquals(100L, r.totals.prepaidCents)
        assertEquals(0L, r.totals.qRawCents)
        assertEquals(0L, r.totals.unallocatedCents)
        assertEquals(0L, r.totals.deltaCents)
        assertEquals(99_400, r.totals.cashCents)
        assertEquals(0L, r.totals.qEffCents)
    }

    @Test
    fun cr38_p300ExpenseAndInstallment() {
        val tx = Transactions.creditExpense(1_000, 2, 300, now, merchant = "购买")
        var r = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, 300)),
            txs = listOf(tx), profiles = listOf(profile())
        )
        assertEquals(1_000, tx.amountCents)
        assertEquals(300L, tx.prepaidAppliedCents)
        assertEquals(700L, r.totals.debtCents)
        assertEquals(0L, r.totals.prepaidCents)
        assertEquals(700L, r.totals.unbilledCents)
        assertEquals(0L, r.totals.obligationCents)
        assertEquals(0L, r.totals.deltaCents)
        assertTrue(r.unbilled.single().remainingCents == 700L)

        val p1 = plan(1, purchaseTx = tx.id, principal = 1_000, prepaid = 300, totalDue = 700, periods = 20)
        val periods = (1..20).map { i -> period(i.toLong(), index = i, due = today + 5 + (i - 1) * 30, amount = 35) }
        r = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, 300)),
            txs = listOf(Transactions.creditExpense(1_000, 2, 300, now)),
            bills = emptyList(), plans = listOf(p1), periods = periods,
            profiles = listOf(profile())
        )
        assertEquals(700L, r.totals.debtCents)
        assertEquals(0L, r.totals.prepaidCents)
        assertEquals(700L, r.totals.obligationCents)
        assertEquals(0L, r.totals.unbilledCents)
        assertEquals(0L, r.totals.deltaCents)
        assertEquals(35L, r.totals.qRawCents)
        assertEquals(35L, r.totals.qEffCents)
    }

    @Test
    fun cr40_refundAdjustmentsPreserveOriginalAndEffectiveObligation() {
        val p1 = plan(1, principal = 1_000, prepaid = 300, totalDue = 700, periods = 20)
        val periods = (1..20).map { i -> period(i.toLong(), index = i, due = today + 5 + (i - 1) * 30, amount = 35) }
        val adj = listOf(
            CreditObligationAdjustment(
                creditAccountId = 2, planId = 1, periodId = 20,
                kind = ObligationAdjustmentKind.REFUND_PERIOD, amountCents = 35,
                refundTxId = 5, status = CreditRecordStatus.ACTIVE
            ),
            CreditObligationAdjustment(
                creditAccountId = 2, planId = 1, periodId = 19,
                kind = ObligationAdjustmentKind.REFUND_PERIOD, amountCents = 35,
                refundTxId = 5, status = CreditRecordStatus.ACTIVE
            ),
            CreditObligationAdjustment(
                creditAccountId = 2, planId = 1, periodId = 18,
                kind = ObligationAdjustmentKind.REFUND_PERIOD, amountCents = 30,
                refundTxId = 5, status = CreditRecordStatus.ACTIVE
            )
        )
        val r = ev(
            snapshots = listOf(snap(1, 100_000), snap(2, -600)),
            plans = listOf(p1), periods = periods, adjustments = adj,
            profiles = listOf(profile())
        )
        assertEquals(700, r.plans.single().plan.totalDueCents)
        assertEquals(600, r.plans.single().effectiveTotalDueCents)
        assertEquals(600L, r.totals.obligationCents)
        assertEquals(600L, r.totals.debtCents)
        assertEquals(0L, r.totals.deltaCents)
        assertEquals(600, r.periods.sumOf { it.effectiveDueCents })
    }

    @Test
    fun cr22_cr37_aReducesQEffWithinProductOnly() {
        val repayment = Transactions.repayment(200, 1, 2, now).copy(id = 1)
        val r = ev(
            accounts = listOf(cashAccount(), creditAccount(2, "白条"), creditAccount(3, "花呗")),
            snapshots = listOf(snap(1, 100_000), snap(2, -500), snap(3, -300)),
            txs = listOf(repayment),
            bills = listOf(bill(1, account = 2, due = today + 5, amount = 500), bill(2, account = 3, due = today + 5, amount = 300)),
            allocs = listOf(CreditRepaymentAllocation(txId = 1, amountCents = 200, kind = RepaymentAllocationKind.UNALLOCATED)),
            profiles = listOf(profile(2), profile(3, "花呗"))
        )
        val bai = r.products.first { it.accountId == 2L }
        val hua = r.products.first { it.accountId == 3L }
        assertEquals(200L, bai.unallocatedCents)
        assertEquals(500L, bai.qRawCents)
        assertEquals(300L, bai.qEffCents)
        assertEquals(300L, hua.qEffCents)
        assertEquals(0L, bai.deltaCents)
        assertEquals(0L, hua.deltaCents)
        assertEquals(0L, r.totals.prepaidCents)
    }

    @Test
    fun cr24_perProductDeltaDoesNotNetOut() {
        val r = ev(
            accounts = listOf(cashAccount(), creditAccount(2, "白条"), creditAccount(3, "花呗")),
            snapshots = listOf(snap(1, 100_000), snap(2, -1_000), snap(3, -1_000)),
            bills = listOf(bill(1, account = 2, due = today + 5, amount = 900), bill(2, account = 3, due = today + 5, amount = 1_100)),
            profiles = listOf(profile(2), profile(3, "花呗")),
            overview = true
        )
        val a = r.products.first { it.accountId == 2L }
        val b = r.products.first { it.accountId == 3L }
        assertEquals(100L, a.deltaCents)
        assertEquals(-100L, b.deltaCents)
        assertEquals(0L, r.totals.deltaCents)
        assertFalse(r.dataComplete)
        assertEquals(CreditState.INCOMPLETE, r.state)
    }

    @Test
    fun cr17_cr25_cr36_confirmationAndStateMachine() {
        val accounts = listOf(cashAccount(), creditAccount(2, "白条"))
        // 有溢缴/数据：不能 CONFIRMED_NONE
        var r = ev(
            accounts = accounts, snapshots = listOf(snap(1, 100_000), snap(2, 100)),
            bills = emptyList(), profiles = listOf(profile()),
            stored = CreditState.CONFIRMED_NONE, overview = true
        )
        assertFalse(r.noneEligible)
        assertEquals(CreditState.COMPLETE, r.state)
        // 数据完整但未确认：不得 COMPLETE
        r = ev(
            accounts = accounts, snapshots = listOf(snap(1, 100_000), snap(2, 0)),
            bills = emptyList(), profiles = listOf(profile()), overview = false
        )
        assertEquals(CreditState.INCOMPLETE, r.state)
        assertTrue(r.dataComplete)
        // 确认后 COMPLETE
        r = ev(
            accounts = accounts, snapshots = listOf(snap(1, 100_000), snap(2, 0)),
            bills = emptyList(), profiles = listOf(profile()), overview = true
        )
        assertEquals(CreditState.COMPLETE, r.state)
        // 有义务但未确认 -> 不 COMPLETE；Δ≠0 自动 INCOMPLETE
        r = ev(
            accounts = accounts, snapshots = listOf(snap(1, 100_000), snap(2, -500)),
            bills = listOf(bill(1, due = today + 5, amount = 500)),
            profiles = listOf(profile()), overview = false
        )
        assertEquals(CreditState.INCOMPLETE, r.state)
        assertTrue(r.noneEligible.not())
        // 无数据且无确认 -> UNKNOWN；已确认零余额 -> INCOMPLETE/COMPLETE 由数据决定
        r = ev(
            accounts = listOf(cashAccount()), snapshots = listOf(snap(1, 100_000)),
            profiles = emptyList(), overview = false
        )
        assertEquals(CreditState.UNKNOWN, r.state)
        // ESTIMATED 仅 D>0
        r = ev(
            accounts = accounts, snapshots = listOf(snap(1, 100_000), snap(2, -500)),
            bills = emptyList(), profiles = listOf(profile()),
            stored = CreditState.ESTIMATED, overview = false
        )
        assertEquals(CreditState.ESTIMATED, r.state)
        r = ev(
            accounts = accounts, snapshots = listOf(snap(1, 100_000), snap(2, 0)),
            bills = emptyList(), profiles = listOf(profile()),
            stored = CreditState.ESTIMATED, overview = false
        )
        assertEquals(CreditState.INCOMPLETE, r.state)
    }

    @Test
    fun cr15_crossMonthWindowKeepsFutureOutsideAndDeduplicatesIncludedPeriod() {
        val dec31 = java.time.LocalDate.of(2026, 12, 31).toEpochDay()
        val jan10 = java.time.LocalDate.of(2027, 1, 10).toEpochDay()
        val jan20 = java.time.LocalDate.of(2027, 1, 20).toEpochDay()
        val feb15 = java.time.LocalDate.of(2027, 2, 15).toEpochDay()
        val p1 = plan(1, principal = 1_000, totalDue = 1_000, periods = 20, start = dec31)
        val periods = listOf(
            period(1, index = 1, due = jan10, amount = 50, included = 1),
            period(2, index = 2, due = jan20, amount = 50),
            period(3, index = 3, due = feb15, amount = 50)
        )
        val bills = listOf(
            bill(1, due = jan10, amount = 150),
            bill(2, due = feb15, amount = 200)
        )
        val r = CreditEngine.evaluate(
            CreditInputs(
                accounts = listOf(cashAccount(), creditAccount()),
                snapshots = listOf(
                    BalanceSnapshot(accountId = 1, asOf = TimeX.at(dec31 - 1, 10, 0, zone), balanceCents = 100_000, reason = SnapshotReason.INITIAL),
                    BalanceSnapshot(accountId = 2, asOf = TimeX.at(dec31 - 1, 10, 0, zone), balanceCents = -450, reason = SnapshotReason.INITIAL)
                ),
                transactions = emptyList(), profiles = listOf(profile()),
                bills = bills, plans = listOf(p1), periods = periods,
                allocations = emptyList(),
                billItems = listOf(CreditBillItem(1, 1, null, 100)),
                feeLinks = emptyList(), adjustments = emptyList(),
                now = TimeX.at(dec31, 12, 0, zone), todayEpochDay = dec31,
                daysLeft = 10, coverageDays = 30, nextIncomeDateEpochDay = null,
                storedCreditState = CreditState.COMPLETE, overviewConfirmed = true
            )
        )
        // 跨月窗口 H=30（12-31 + 30 = 01-30）：01-10 账单 150 + 01-20 独立期次 50 纳入；
        // 02-15 的账单 200/期次 50 在 H 外；已并入账单的第 1 期不重复计。
        assertEquals(200L, r.totals.qRawCents)
        assertEquals(450, r.totals.obligationCents)
        assertEquals(0, r.totals.deltaCents)
        assertEquals(450, r.totals.debtCents)
        assertEquals(150, r.bills.first { it.bill.id == 1L }.effectiveDueCents)
        // 把窗口扩到 60 天（覆盖 02-15）：Q 增加账单 200 + 独立期次 50 = 450，仍无重复
        val r60 = CreditEngine.evaluate(
            CreditInputs(
                accounts = listOf(cashAccount(), creditAccount()),
                snapshots = listOf(
                    BalanceSnapshot(accountId = 1, asOf = TimeX.at(dec31 - 1, 10, 0, zone), balanceCents = 100_000, reason = SnapshotReason.INITIAL),
                    BalanceSnapshot(accountId = 2, asOf = TimeX.at(dec31 - 1, 10, 0, zone), balanceCents = -450, reason = SnapshotReason.INITIAL)
                ),
                transactions = emptyList(), profiles = listOf(profile()),
                bills = bills, plans = listOf(p1), periods = periods,
                allocations = emptyList(),
                billItems = listOf(CreditBillItem(1, 1, null, 100)),
                feeLinks = emptyList(), adjustments = emptyList(),
                now = TimeX.at(dec31, 12, 0, zone), todayEpochDay = dec31,
                daysLeft = 10, coverageDays = 60, nextIncomeDateEpochDay = null,
                storedCreditState = CreditState.COMPLETE, overviewConfirmed = true
            )
        )
        assertEquals(450, r60.totals.qRawCents)
        assertEquals(60, r60.hDays)
    }
}
