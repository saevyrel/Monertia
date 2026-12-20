package com.monertia.core.ledger

import com.monertia.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class LedgerEngineTest {
    @Test fun m812RejectNegativeAndWrappedAllocations() {
        for (parts in listOf(listOf(-1L, 2L), listOf(Long.MAX_VALUE, Long.MAX_VALUE, 3L))) {
            assertThrows(IllegalArgumentException::class.java) {
                Transactions.expenseCash(1, 1, parts.map {
                    Allocation(funding = Funding.DAILY, amountCents = it)
                }, 1)
            }
        }
    }

    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.of(2026, 12, 14).toEpochDay()
    private val dayStart = TimeX.at(day, 0, 0, zone)

    private fun at(hour: Int, minute: Int = 0): Long = TimeX.at(day, hour, minute, zone)

    private fun setup(): Triple<List<Account>, List<BalanceSnapshot>, MutableList<LedgerTransaction>> {
        val accounts = listOf(
            Account(1, "微信零钱", AccountKind.CASH),
            Account(2, "银行卡", AccountKind.CASH),
            Account(3, "花呗", AccountKind.CREDIT)
        )
        val snapshots = listOf(
            BalanceSnapshot(1, 1, dayStart - 60_000, 100_000, SnapshotReason.INITIAL),
            BalanceSnapshot(2, 2, dayStart - 60_000, 50_000, SnapshotReason.INITIAL),
            BalanceSnapshot(3, 3, dayStart - 60_000, 0, SnapshotReason.INITIAL)
        )
        return Triple(accounts, snapshots, mutableListOf())
    }

    @Test
    fun creditExpenseReducesAvailableImmediatelyAndTracksDebt() {
        val (accounts, snapshots, txs) = setup()
        val tx = Transactions.expenseCredit(
            5_000, 3, listOf(Transactions.dailyAllocation(5_000)), at(10), merchant = "瑞幸"
        )
        txs.add(tx)
        assertEquals(150_000L - 5_000, LedgerEngine.availableCents(accounts, snapshots, txs, at(11)))
        val views = LedgerEngine.creditViews(accounts, snapshots, txs, at(11))
        assertEquals(5_000L, views.single().outstandingCents)
        assertEquals(0L, views.single().prepaidCents)
        assertEquals(5_000L, LedgerEngine.dailySpentBetween(txs, dayStart - 60_000, at(11)))
    }

    @Test
    fun repaymentDoesNotCreateSecondExpense() {
        val (accounts, snapshots, txs) = setup()
        txs.add(Transactions.expenseCredit(5_000, 3, listOf(Transactions.dailyAllocation(5_000)), at(10)))
        txs.add(Transactions.repayment(5_000, 2, 3, at(11)))
        // 现金减少 5000，信用待还归零；可支配仍比初始少 5000（消费只发生一次）
        assertEquals(150_000L - 5_000, LedgerEngine.availableCents(accounts, snapshots, txs, at(12)))
        assertEquals(0L, LedgerEngine.creditViews(accounts, snapshots, txs, at(12)).single().netCents)
        assertEquals(5_000L, LedgerEngine.dailySpentBetween(txs, dayStart - 60_000, at(12)))
    }

    @Test
    fun creditPrepaidIsAssetNotNegativeDebt() {
        val (accounts, snapshots, txs) = setup()
        txs.add(Transactions.expenseCredit(5_000, 3, listOf(Transactions.dailyAllocation(5_000)), at(10)))
        txs.add(Transactions.repayment(7_000, 2, 3, at(11)))
        val view = LedgerEngine.creditViews(accounts, snapshots, txs, at(12)).single()
        assertEquals(2_000L, view.netCents)
        assertEquals(0L, view.outstandingCents)
        assertEquals(2_000L, view.prepaidCents)
        // 溢缴是资产：A = 现金 143000 + 2000
        assertEquals(145_000L, LedgerEngine.availableCents(accounts, snapshots, txs, at(12)))
    }

    @Test
    fun perAccountSnapshotAnchorsDoNotDoubleCountTransfer() {
        val accounts = listOf(
            Account(1, "A", AccountKind.CASH),
            Account(2, "B", AccountKind.CASH)
        )
        val snapshots = listOf(
            BalanceSnapshot(1, 1, at(10), 100_000, SnapshotReason.CALIBRATION),
            BalanceSnapshot(2, 2, at(12), 100, SnapshotReason.CALIBRATION)
        )
        val transfer = Transactions.transfer(10_000, 1, 2, at(11))
        val txs = listOf(transfer)
        // A 的 10:00 快照后应扣 100；B 的 12:00 快照已经包含转入，不得再加 100
        assertEquals(90_000L, LedgerEngine.balanceAt(1, snapshots, txs, at(13)))
        assertEquals(100L, LedgerEngine.balanceAt(2, snapshots, txs, at(13)))
        assertEquals(90_100L, LedgerEngine.availableCents(accounts, snapshots, txs, at(13)))
    }

    @Test
    fun transactionAtSnapshotTimestampIsAlreadyIncluded() {
        val (accounts, snapshots, txs) = setup()
        val boundary = at(10)
        val snapshot = BalanceSnapshot(9, 1, boundary, 100_000, SnapshotReason.CALIBRATION)
        val tx = Transactions.expenseCash(
            10_000, 1, listOf(Transactions.dailyAllocation(10_000)), boundary
        )
        assertEquals(100_000L, LedgerEngine.balanceAt(1, snapshots + snapshot, listOf(tx), boundary))
    }

    @Test
    fun allocationSumMustEqualTransactionAmount() {
        assertThrows(IllegalArgumentException::class.java) {
            Transactions.expenseCash(
                10_000, 1,
                listOf(Transactions.emergencyAllocation(4_000), Transactions.dailyAllocation(5_000)),
                at(10)
            )
        }
    }

    @Test
    fun emergencyAllocationOnlyCountsDailyPartInBudget() {
        val (accounts, snapshots, txs) = setup()
        val tx = Transactions.expenseCash(
            25_000, 1,
            listOf(Transactions.emergencyAllocation(20_000), Transactions.dailyAllocation(5_000)),
            at(10), merchant = "急诊"
        )
        txs.add(tx)
        assertEquals(5_000L, LedgerEngine.dailyDelta(tx))
        assertEquals(-25_000L, LedgerEngine.deltaAvailable(tx))
    }

    @Test
    fun reversedTransactionIsExcludedFromBalanceAndBudget() {
        val (accounts, snapshots, txs) = setup()
        val tx = Transactions.expenseCash(
            10_000, 1, listOf(Transactions.dailyAllocation(10_000)), at(10)
        ).copy(status = TxStatus.REVERSED)
        txs.add(tx)
        assertEquals(150_000L, LedgerEngine.availableCents(accounts, snapshots, txs, at(11)))
        assertEquals(0L, LedgerEngine.dailySpentBetween(txs, dayStart - 60_000, at(11)))
    }

    @Test
    fun transferDoesNotChangeAvailable() {
        val (accounts, snapshots, txs) = setup()
        val before = LedgerEngine.availableCents(accounts, snapshots, txs, at(9))
        txs.add(Transactions.transfer(10_000, 1, 2, at(10)))
        assertEquals(before, LedgerEngine.availableCents(accounts, snapshots, txs, at(11)))
        assertEquals(90_000L, LedgerEngine.balanceAt(1, snapshots, txs, at(11)))
        assertEquals(60_000L, LedgerEngine.balanceAt(2, snapshots, txs, at(11)))
    }

    @Test
    fun conservationReportHoldsForMixedOperations() {
        val (accounts, snapshots, txs) = setup()
        txs.add(Transactions.expenseCredit(5_000, 3, listOf(Transactions.dailyAllocation(5_000)), at(10)))
        txs.add(Transactions.income(8_000, 2, at(11)))
        txs.add(Transactions.expenseCash(3_000, 1, listOf(Transactions.dailyAllocation(3_000)), at(12)))
        val emergency = EmergencyState(0, 0, dayStart)
        val report = LedgerEngine.conservation(accounts, snapshots, txs, emergency, emptyList(), at(13))
        assertTrue(report.errors.toString(), report.ok)
        assertEquals(report.availableCents, report.emergencyCents + report.reserveCents + report.freeCents)
    }
}
