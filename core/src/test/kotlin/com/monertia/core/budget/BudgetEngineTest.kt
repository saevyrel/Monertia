package com.monertia.core.budget

import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class BudgetEngineTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.of(2026, 12, 14).toEpochDay()
    private val dayStart = TimeX.at(day, 0, 0, zone)
    private val anchor = dayStart - 3_600_000

    private fun at(hour: Int, minute: Int = 0, d: Long = day): Long = TimeX.at(d, hour, minute, zone)

    private fun fixture(
        emergency: Long = 20_000,
        reserve: Long = 0,
        fixedCosts: List<FixedCost> = emptyList()
    ): Triple<List<Account>, List<BalanceSnapshot>, BudgetCycle> {
        val accounts = listOf(
            Account(1, "微信零钱", AccountKind.CASH),
            Account(2, "银行卡", AccountKind.CASH),
            Account(3, "花呗", AccountKind.CREDIT)
        )
        val snapshots = listOf(
            BalanceSnapshot(1, 1, anchor, 200_000, SnapshotReason.INITIAL),
            BalanceSnapshot(2, 2, anchor, 0, SnapshotReason.INITIAL),
            BalanceSnapshot(3, 3, anchor, 0, SnapshotReason.INITIAL)
        )
        val cycle = BudgetCycle(1, day, day + 9)
        return Triple(accounts, snapshots, cycle)
    }

    private fun evaluate(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        txs: List<LedgerTransaction>,
        cycle: BudgetCycle,
        emergency: EmergencyState = EmergencyState(20_000, 20_000, anchor),
        fixedCosts: List<FixedCost> = emptyList(),
        existingPlan: DayPlan? = null,
        forcedResetAt: Long? = null,
        now: Long
    ): BudgetSnapshot = BudgetEngine.evaluate(
        BudgetEngine.Inputs(
            accounts, snapshots, txs, emergency, fixedCosts, cycle,
            existingPlan, forcedResetAt, now, zone
        )
    )

    @Test
    fun planUsesDayStartBaselineNotCurrentAvailable() {
        val (accounts, snapshots, cycle) = fixture()
        val tx = Transactions.expenseCash(
            5_000, 1, listOf(Transactions.dailyAllocation(5_000)), at(10)
        )
        val budget = evaluate(accounts, snapshots, listOf(tx), cycle, now = at(12))
        assertEquals(18_000L, budget.planCents)
        assertEquals(5_000L, budget.spentCents)
        assertEquals(13_000L, budget.remainingCents)
    }

    @Test
    fun incomeAfterBaselineDoesNotChangeTodayPlan() {
        val (accounts, snapshots, cycle) = fixture()
        val expense = Transactions.expenseCash(5_000, 1, listOf(Transactions.dailyAllocation(5_000)), at(10))
        val income = Transactions.income(10_000, 1, at(11))
        val budget = evaluate(accounts, snapshots, listOf(expense, income), cycle, now = at(12))
        assertEquals(18_000L, budget.planCents)
        assertEquals(13_000L, budget.remainingCents)
    }

    @Test
    fun refundRestoresTodayRemainingImmediately() {
        val (accounts, snapshots, cycle) = fixture()
        val expense = Transactions.expenseCash(5_000, 1, listOf(Transactions.dailyAllocation(5_000)), at(10))
        val refund = Transactions.refund(expense, 2_000, at(11))
        val budget = evaluate(accounts, snapshots, listOf(expense, refund), cycle, now = at(12))
        assertEquals(18_000L, budget.planCents)
        assertEquals(3_000L, budget.spentCents)
        assertEquals(15_000L, budget.remainingCents)
    }

    @Test
    fun creditExpenseReducesFuturePlanButRepaymentDoesNotDoubleCount() {
        val (accounts, snapshots, cycle) = fixture()
        val credit = Transactions.expenseCredit(30_000, 3, listOf(Transactions.dailyAllocation(30_000)), at(10))
        val repay = Transactions.repayment(30_000, 2, 3, at(11))
        val today = evaluate(accounts, snapshots, listOf(credit, repay), cycle, now = at(12))
        assertEquals(18_000L, today.planCents)
        assertEquals(30_000L, today.spentCents)
        val tomorrow = evaluate(accounts, snapshots, listOf(credit, repay), cycle, now = at(12, 0, day + 1))
        assertEquals(16_666L, tomorrow.planCents)
    }

    @Test
    fun fixedReserveIsExcludedAndPaymentDoesNotChangeTodayRemaining() {
        val (accounts, snapshots, cycle) = fixture()
        val cost = FixedCost(1, 1, "房租", 60_000)
        val budgetBefore = evaluate(accounts, snapshots, emptyList(), cycle, fixedCosts = listOf(cost), now = at(10))
        assertEquals(12_000L, budgetBefore.planCents)
        val allocation = listOf(
            Transactions.reserveAllocation(60_000, 1)
        )
        val payment = Transactions.expenseCash(60_000, 1, allocation, at(11), merchant = "房租")
        val paidCost = cost.copy(paidAt = at(11), paidTxId = 1, actualPaidCents = 60_000)
        val budgetAfter = evaluate(
            accounts, snapshots, listOf(payment), cycle, fixedCosts = listOf(paidCost),
            existingPlan = DayPlan(
                1, 1, day, dayStart, 10, 200_000, 20_000, 60_000, 120_000, 12_000
            ),
            now = at(12)
        )
        assertEquals(12_000L, budgetAfter.planCents)
        assertEquals(0L, budgetAfter.spentCents)
        assertEquals(12_000L, budgetAfter.remainingCents)
    }

    @Test
    fun negativeFreeFundsProduceNegativePlanWithoutClamping() {
        val (accounts, snapshots, cycle) = fixture(reserve = 300_000)
        val cost = FixedCost(1, 1, "大额预留", 300_000)
        val budget = evaluate(accounts, snapshots, emptyList(), cycle, fixedCosts = listOf(cost), now = at(12))
        assertEquals(-12_000L, budget.planCents)
        assertTrue(budget.freeCents < 0)
    }

    @Test
    fun cycleEndedAndNotStartedHaveExplicitStatus() {
        val (accounts, snapshots, cycle) = fixture()
        val ended = evaluate(accounts, snapshots, emptyList(), cycle, now = at(12, 0, day + 20))
        assertEquals(BudgetStatus.CYCLE_ENDED, ended.status)
        assertEquals(0, ended.daysLeft)
        val notStarted = evaluate(accounts, snapshots, emptyList(), cycle.copy(startEpochDay = day + 2), now = at(12))
        assertEquals(BudgetStatus.NOT_STARTED, notStarted.status)
    }

    @Test
    fun lateTransactionBeforeBaselineMarksRecalcRequired() {
        val (accounts, snapshots, cycle) = fixture()
        val plan = DayPlan(
            1, 1, day, dayStart, 10, 200_000, 20_000, 0, 180_000, 18_000,
            createdAt = at(8)
        )
        val late = Transactions.expenseCash(
            5_000, 1, listOf(Transactions.dailyAllocation(5_000)), dayStart - 60_000
        ).copy(createdAt = at(12))
        val budget = evaluate(accounts, snapshots, listOf(late), cycle, existingPlan = plan, now = at(13))
        assertTrue(budget.recalcRequired)
    }

    @Test
    fun forcedResetRebaselinesToday() {
        val (accounts, snapshots, cycle) = fixture()
        val snapshot = BalanceSnapshot(10, 1, at(12), 100_000, SnapshotReason.CALIBRATION)
        val budget = evaluate(
            accounts, snapshots + snapshot, emptyList(), cycle,
            forcedResetAt = at(12), now = at(13)
        )
        assertEquals(at(12), budget.plan?.baselineAt)
        assertEquals(8_000L, budget.planCents)
        assertTrue(budget.planIsNew)
    }

    @Test
    fun firstDayWithoutEarlierSnapshotClampsBaselineToFirstSnapshot() {
        val accounts = listOf(Account(1, "现金", AccountKind.CASH))
        val snapshots = listOf(BalanceSnapshot(1, 1, at(10), 100_000, SnapshotReason.INITIAL))
        val cycle = BudgetCycle(1, day, day + 9)
        val budget = evaluate(
            accounts, snapshots, emptyList(), cycle,
            emergency = EmergencyState(0, 0, at(10)), now = at(11)
        )
        assertEquals(at(10), budget.plan?.baselineAt)
        assertEquals(10_000L, budget.planCents)
    }

    @Test
    fun emergencyAndReserveConservationInPlan() {
        val (accounts, snapshots, cycle) = fixture()
        val cost = FixedCost(1, 1, "房租", 60_000)
        val budget = evaluate(accounts, snapshots, emptyList(), cycle, fixedCosts = listOf(cost), now = at(12))
        assertEquals(200_000L - 20_000 - 60_000, budget.freeCents)
        assertEquals(
            budget.availableCents,
            budget.emergencyCents + budget.reserveCents + budget.freeCents
        )
        assertEquals(12_000L, budget.planCents)
    }
}
