package com.monertia.core.budget

import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * M6 预算口径（消费/资金/清偿分离）引擎级验收：
 * - 今日普通信用消费立即计入今日已花与今日剩余；未出账/已出账/还款同一笔只扣一次；
 * - 还款本金不计今日已花，实际扣现与对应预留抵消（验收表 4 行）；
 * - 资料不全不阻断，ACTIVE + 估算标记 + 覆盖说明；手选全额预留（ESTIMATED）预留全部已知欠款；
 * - 目标日 12/30 不纳入 1/22 的 260.05，改到 1/22 纳入恰好一次；
 * - 固定/应急/还款/转账/收入/历史/分期购买/手续费不计消费；临时预留不重叠、可过期；
 * - 跨日与变化原因、skip（未设置预算仍算今日消费）。
 * 全部为合成数据；快照是当日交易发生前的期初余额，交易按发生时间叠加。
 */
class M6CashflowBudgetEngineTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 16).toEpochDay()
    private val dayStart = TimeX.at(today, 0, 0, zone)
    private val anchor = dayStart - 3_600_000L

    private fun at(hour: Int, minute: Int = 0, d: Long = today): Long = TimeX.at(d, hour, minute, zone)

    private val cash = Account(1L, "现金", AccountKind.CASH)
    private val hb = Account(2L, "花呗", AccountKind.CREDIT)
    private val bt = Account(3L, "白条", AccountKind.CREDIT)
    private val bank = Account(4L, "银行卡", AccountKind.CASH)

    private fun snap(accountId: Long, balanceCents: Long, asOf: Long = anchor) =
        BalanceSnapshot(id = accountId, accountId = accountId, asOf = asOf, balanceCents = balanceCents, reason = SnapshotReason.INITIAL)

    private fun profile(accountId: Long, name: String, type: CreditProductType = CreditProductType.HUABEI, legacy: Boolean = false) =
        CreditProfile(id = accountId, accountId = accountId, productType = type, displayName = name, legacy = legacy)

    private fun bill(id: Long, accountId: Long, dueEpochDay: Long, amountCents: Long, paidCents: Long = 0L, status: CreditBillStatus = CreditBillStatus.OPEN) =
        CreditBill(
            id = id, creditAccountId = accountId, dueDate = dueEpochDay, billAmountCents = amountCents,
            paidCents = paidCents, status = status
        )

    private fun txCredit(id: Long, accountId: Long, amountCents: Long, at: Long, prepaidApplied: Long = 0L) =
        Transactions.withId(
            Transactions.creditExpense(amountCents, accountId, prepaidApplied, occurredAt = at), id
        )

    private fun txCash(id: Long, amountCents: Long, at: Long, allocations: List<Allocation> = listOf(Transactions.dailyAllocation(amountCents))) =
        Transactions.withId(Transactions.expenseCash(amountCents, cash.id, allocations, occurredAt = at), id)

    private fun txRepay(id: Long, amountCents: Long, at: Long) =
        Transactions.withId(Transactions.repayment(amountCents, cash.id, hb.id, occurredAt = at), id)

    private fun txRefund(id: Long, original: LedgerTransaction, amountCents: Long, at: Long) =
        Transactions.withId(Transactions.refund(original, amountCents, occurredAt = at), id)

    private fun txCreditRefund(id: Long, original: LedgerTransaction, amountCents: Long, at: Long) =
        Transactions.withId(Transactions.creditRefund(original, amountCents, occurredAt = at), id)

    private fun cycle(days: Int, start: Long = today) = BudgetCycle(1L, start, start + days - 1, createdAt = dayStart)

    private fun creditInputs(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        txs: List<LedgerTransaction>,
        daysLeft: Int,
        profiles: List<CreditProfile> = accounts.filter { it.kind == AccountKind.CREDIT }.map { profile(it.id, it.name) },
        bills: List<CreditBill> = emptyList(),
        plans: List<CreditInstallmentPlan> = emptyList(),
        periods: List<CreditInstallmentPeriod> = emptyList(),
        allocations: List<CreditRepaymentAllocation> = emptyList(),
        billItems: List<CreditBillItem> = emptyList(),
        feeLinks: List<CreditPlanFeeLink> = emptyList(),
        adjustments: List<CreditObligationAdjustment> = emptyList(),
        stored: CreditState = CreditState.COMPLETE,
        overviewConfirmed: Boolean = true,
        coverageDays: Int = 30
    ) = CreditInputs(
        accounts = accounts, snapshots = snapshots, transactions = txs, profiles = profiles,
        bills = bills, plans = plans, periods = periods, allocations = allocations, billItems = billItems,
        feeLinks = feeLinks, adjustments = adjustments, now = at(12), todayEpochDay = today,
        daysLeft = daysLeft, coverageDays = coverageDays, storedCreditState = stored,
        overviewConfirmed = overviewConfirmed
    )

    private fun eval(
        accounts: List<Account>,
        snapshots: List<BalanceSnapshot>,
        txs: List<LedgerTransaction>,
        credit: CreditInputs,
        cycle: BudgetCycle? = cycle(10),
        emergency: EmergencyState = EmergencyState(0, 0, anchor),
        fixedCosts: List<FixedCost> = emptyList(),
        tempReserves: List<TempReserve> = emptyList(),
        now: Long = at(12),
        existingPlan: DayPlan? = null,
        previousTrace: BudgetTrace? = null,
        recalcReason: String = ""
    ): BudgetSnapshot = CashflowBudgetEngine.evaluate(
        CashflowBudgetEngine.Inputs(
            accounts = accounts, snapshots = snapshots, transactions = txs,
            emergency = emergency, fixedCosts = fixedCosts, cycle = cycle,
            existingPlan = existingPlan, credit = credit, now = now, zone = zone,
            recalcReason = recalcReason, tempReserves = tempReserves, previousTrace = previousTrace
        )
    )

    // ============================================================ 基础 / 资料不全 / 全额预留

    @Test
    fun completeBudgetUsesWindowOnlyAndNoEstimate() {
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, -30_000))
        val bills = listOf(bill(1, 2, today + 2, 30_000))
        val b = eval(accounts, snaps, emptyList(), creditInputs(accounts, snaps, emptyList(), 10, bills = bills))
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertFalse(b.m6Estimate)
        assertFalse(b.m6CoveragePartial)
        assertEquals("", b.m6CoverageNote)
        assertEquals(100_000L, b.cashCents)
        assertEquals(30_000L, b.m6CreditReservedCents)
        assertEquals(30_000L, b.m6ReservedCents)
        assertEquals(70_000L, b.m6AvailableCents) // 1000 − 300
        assertEquals(7_000L, b.m6ReferenceQuotaCents) // floor(700 / 10)
        assertEquals(7_000L, b.m6TodayRemainingCents)
        assertEquals(0L, b.m6TodaySpentCents)
        assertEquals(0L, b.m6FixedReservedCents)
        assertEquals(0L, b.m6UnbilledReservedCents)
        // 窗口 = max(daysLeft=10, coverage=30) = 30 天，至 1月15日；完整确认时覆盖说明为空，范围标签仍给出。
        assertEquals(30, b.m6CoverageDays)
        assertEquals(today + 30, b.m6WindowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", b.m6CoverageRangeLabel)
        assertEquals(0L, b.m6FutureDueCents)
    }

    @Test
    fun incompleteLegacyAccountsDoNotBlockAndUnknownIsNotShownAsKnownZero() {
        // 白条：完整账单排期（12/22 为 0、1/22 260.05、2/22 1000），delta=0；
        // 花呗：仅有期初待还 185，无账单/无计划/未出账 → 待核差额 185，只影响覆盖说明。
        val accounts = listOf(cash, hb, bt)
        val whiteBills = listOf(
            bill(1, 3, today + 6, 0L),
            bill(2, 3, today + 37, 26_005L),
            bill(3, 3, today + 68, 100_000L)
        )
        val whiteDebt = whiteBills.sumOf { it.billAmountCents }
        val snaps = listOf(snap(1, 150_000), snap(2, -18_500), snap(3, -whiteDebt))
        val profiles = listOf(
            profile(2, "花呗", CreditProductType.HUABEI, legacy = true),
            profile(3, "白条", CreditProductType.BAITIAO)
        )
        val credit = creditInputs(
            accounts, snaps, emptyList(), daysLeft = 15, profiles = profiles, bills = whiteBills,
            stored = CreditState.LEGACY, overviewConfirmed = false
        )
        val c = com.monertia.core.credit.CreditEngine.evaluate(credit)
        assertEquals(CreditState.LEGACY, c.state)
        assertEquals(18_500L, c.totals.debtCents - whiteDebt)
        assertEquals(18_500L, c.products.first { it.accountId == 2L }.deltaCents)
        assertEquals(0L, c.products.first { it.accountId == 2L }.unbilledCents)
        assertTrue(c.products.first { it.accountId == 3L }.dataComplete)

        val b = eval(accounts, snaps, emptyList(), credit, cycle(15))
        // 不再 PENDING 阻断：正常给出 ACTIVE 参考额度，同时标记估算与覆盖说明。
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertTrue(b.m6Estimate)
        assertTrue(b.m6CoveragePartial)
        assertTrue(b.m6CoverageNote.contains("按已知支出估算"))
        assertTrue("待核的花呗必须出现在覆盖说明", b.m6CoverageNote.contains("花呗"))
        assertTrue(b.m6CoverageNote.contains("待核差额 ¥185.00"))
        assertTrue("待核账户用用户话术", b.m6CoverageNote.contains("待核账户：花呗（待核差额 ¥185.00）"))
        assertFalse("已完整的白条不应被列为待核账户", b.m6CoverageNote.contains("待核账户：白条"))
        // 12/30 目标（hDays=max(15,30)=30）：1/22 的 260.05 不在窗口内 → 不预留；花呗 185 也不当已确认应还预留。
        assertEquals(0L, b.m6CreditReservedCents)
        assertEquals(0L, b.m6UnbilledReservedCents)
        assertEquals(0L, b.m6ReservedCents)
        assertEquals(150_000L, b.m6AvailableCents)
        assertEquals(10_000L, b.m6ReferenceQuotaCents) // floor(150000/15)
        assertEquals(10_000L, b.m6TodayRemainingCents)
        // 窗口外已知应还（白条 1/22 + 2/22）明确单列，不混进当前参考额度。
        assertEquals(26_005L + 100_000L, b.m6FutureDueCents)
        assertTrue("note=${b.m6CoverageNote}", b.m6CoverageNote.contains("已为未来 30 天（至 1月15日）内到期的应还及已发生未出账的信用消费预留"))
        assertTrue("note=${b.m6CoverageNote}", b.m6CoverageNote.contains("另有 ¥1260.05 更晚到期，未计入本次参考额度"))
        assertFalse("不再使用“窗口外/未纳入”等内部术语", b.m6CoverageNote.contains("窗口外"))
        assertEquals(30, b.m6CoverageDays)
        assertEquals(today + 30, b.m6WindowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", b.m6CoverageRangeLabel)
    }

    @Test
    fun estimatedFullReserveReservesAllKnownDebtAndSaysSo() {
        val accounts = listOf(cash, hb, bt)
        val whiteBills = listOf(bill(2, 3, today + 37, 26_005L))
        val snaps = listOf(snap(1, 150_000), snap(2, -18_500), snap(3, -26_005))
        val profiles = listOf(
            profile(2, "花呗", CreditProductType.HUABEI, legacy = true),
            profile(3, "白条", CreditProductType.BAITIAO)
        )
        val credit = creditInputs(
            accounts, snaps, emptyList(), daysLeft = 38, profiles = profiles, bills = whiteBills,
            stored = CreditState.ESTIMATED, overviewConfirmed = false
        )
        val c = com.monertia.core.credit.CreditEngine.evaluate(credit)
        assertEquals(CreditState.ESTIMATED, c.state)
        val b = eval(accounts, snaps, emptyList(), credit, cycle(38))
        assertEquals(BudgetStatus.ESTIMATED, b.status)
        assertTrue(b.m6FullReserve)
        assertTrue(b.m6Estimate)
        // 手选全额预留 = 全部已知欠款（花呗 185 + 白条 260.05）= 445.05，一次预留；不再另扣未出账。
        assertEquals(18_500L + 26_005L, b.m6CreditReservedCents)
        assertEquals(0L, b.m6UnbilledReservedCents)
        assertEquals(18_500L + 26_005L, b.m6ReservedCents)
        assertEquals(150_000L - 18_500L - 26_005L, b.m6AvailableCents)
        assertTrue(b.m6CoverageNote.contains("全额预留"))
        assertTrue(b.m6CoverageNote.contains("已预留全部已知欠款 ¥445.05"))
        assertTrue(b.m6CoverageNote.contains("花呗"))
        assertTrue("全额预留不限于目标日/窗口，说明里讲清", b.m6CoverageNote.contains("不限于未来 38 天（至 1月23日）"))
        assertFalse("全额预留已含全部欠款，不应再提示更晚到期未计入", b.m6CoverageNote.contains("更晚到期"))
        assertEquals("全额预留态不再按窗口描述范围", "全部已知欠款 · 已一次预留", b.m6CoverageRangeLabel)
        assertEquals(38, b.m6CoverageDays)
        assertEquals(today + 38, b.m6WindowEndEpochDay)
        assertEquals("全额预留已含更晚应还，对外未计入金额为 0", 0L, b.m6FutureDueCents)
    }

    @Test
    fun unknownCreditWithoutAccountsStillShowsPlanWithHonestCoverage() {
        val accounts = listOf(cash)
        val snaps = listOf(snap(1, 100_000))
        val credit = creditInputs(
            accounts, snaps, emptyList(), daysLeft = 10, profiles = emptyList(),
            stored = CreditState.UNKNOWN, overviewConfirmed = false
        )
        val b = eval(accounts, snaps, emptyList(), credit, cycle(10))
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertTrue(b.m6Estimate)
        assertTrue(b.m6CoveragePartial)
        assertTrue(b.m6CoverageNote.contains("尚未确认信用情况"))
        assertTrue(b.m6CoverageNote.contains("未知欠款未计为 0"))
        // 无信用账户时合并为一句，不在“说明”和“未覆盖”里重复“尚未确认/未知欠款未计为 0”。
        assertEquals("尚未确认信用情况：仅按已知现金与消费估算，未知欠款未计为 0（还没有信用账户）", b.m6CoverageNote)
        assertEquals(100_000L, b.m6AvailableCents)
        assertEquals(10_000L, b.m6ReferenceQuotaCents)
        assertEquals(10_000L, b.m6TodayRemainingCents)
        assertEquals(30, b.m6CoverageDays)
        assertEquals(today + 30, b.m6WindowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", b.m6CoverageRangeLabel)
    }

    // ============================================================ 12/30 vs 1/22 目标日

    @Test
    fun targetDec30ExcludesJan22AndTargetJan22IncludesItOnce() {
        // 白条：12/22 0、1/22 260.05、2/22 1000；现金 1500，起始目标 12/30（15 天）。
        val accounts = listOf(cash, bt)
        val bills = listOf(
            bill(1, 3, today + 6, 0L),
            bill(2, 3, today + 37, 26_005L),
            bill(3, 3, today + 68, 100_000L)
        )
        val debt = bills.sumOf { it.billAmountCents }
        val snaps = listOf(snap(1, 150_000), snap(3, -debt))
        val beforeCredit = creditInputs(accounts, snaps, emptyList(), daysLeft = 15, bills = bills)
        val before = eval(accounts, snaps, emptyList(), beforeCredit, cycle(15))
        assertEquals(BudgetStatus.ACTIVE, before.status)
        assertEquals(0L, before.m6CreditReservedCents)
        assertEquals(0L, before.m6ReservedCents)
        assertEquals(150_000L, before.m6AvailableCents)
        assertEquals(10_000L, before.m6ReferenceQuotaCents) // floor(150000 / 15)
        assertEquals(26_005L + 100_000L, before.m6FutureDueCents)
        assertEquals(30, before.m6CoverageDays) // 目标 12/30（15 天）但默认覆盖 30 天 → 仍按 30 天
        assertEquals("未来 30 天 · 至 1月15日", before.m6CoverageRangeLabel)

        // 目标改到 1/22（含今天 38 天）：1/22 的 260.05 进入窗口，只纳入一次；2/22 的 1000 仍在窗口外。
        val afterCredit = creditInputs(accounts, snaps, emptyList(), daysLeft = 38, bills = bills)
        val after = eval(
            accounts, snaps, emptyList(), afterCredit, cycle(38),
            now = at(12, 30), previousTrace = BudgetTrace.fromSnapshot(before),
            recalcReason = "修改周期目标日/天数"
        )
        assertEquals(26_005L, after.m6CreditReservedCents)
        assertEquals(26_005L, after.m6ReservedCents)
        assertEquals(100_000L, after.m6FutureDueCents)
        assertEquals(150_000L - 26_005L, after.m6AvailableCents)
        assertEquals(Math.floorDiv(150_000L - 26_005L, 38L), after.m6ReferenceQuotaCents)
        assertEquals(after.m6ReferenceQuotaCents, after.m6TodayRemainingCents)
        assertEquals("修改周期目标日/天数", after.lastRecalcReason)
        // 目标日 1/22（38 天）晚于默认覆盖 30 天 → 实际窗口 38 天（hDays = max(daysLeft, coverage)），至 1月23日。
        assertEquals(38, after.m6CoverageDays)
        assertEquals(today + 38, after.m6WindowEndEpochDay)
        assertEquals("未来 38 天 · 至 1月23日", after.m6CoverageRangeLabel)

        // 再刷新一次（无变化）：不得重复纳入/重复扣减。
        val again = eval(
            accounts, snaps, emptyList(), afterCredit, cycle(38),
            now = at(12, 40), existingPlan = after.plan, previousTrace = BudgetTrace.fromSnapshot(after),
            recalcReason = ""
        )
        assertEquals(26_005L, again.m6CreditReservedCents)
        assertEquals(150_000L - 26_005L, again.m6AvailableCents)
        assertEquals(after.lastRecalcReason, again.lastRecalcReason)
    }

    // ============================================================ 还款验收表 4 行

    /**
     * 验收表的一行：期初现金 cashCents、窗口内应还 billInWindow、窗口外应还 billOutsideWindow，
     * 当日实还 repayCash（先分配到窗口内账单，剩余进入 A_unallocated）。快照为期初值，还款交易发生在 10:00。
     */
    private fun tableRow(
        cashCents: Long,
        billInWindow: Long,
        billOutsideWindow: Long,
        repayCash: Long
    ): BudgetSnapshot {
        val accounts = listOf(cash, hb)
        val bills = buildList {
            if (billInWindow > 0) add(bill(1, 2, today + 2, billInWindow))
            if (billOutsideWindow > 0) add(bill(2, 2, today + 60, billOutsideWindow))
        }
        val totalDebt = billInWindow + billOutsideWindow
        val billsAfter = bills.map {
            if (it.id == 1L) it.copy(paidCents = minOf(billInWindow, repayCash)) else it
        }
        val allocated = minOf(billInWindow, repayCash)
        val unallocated = minOf(totalDebt, repayCash) - allocated
        val allocations = buildList {
            if (allocated > 0) add(
                CreditRepaymentAllocation(
                    id = 1L, txId = 10L, billId = 1L, amountCents = allocated,
                    kind = RepaymentAllocationKind.BILL, status = CreditRecordStatus.ACTIVE
                )
            )
            if (unallocated > 0) add(
                CreditRepaymentAllocation(
                    id = 2L, txId = 10L, amountCents = unallocated,
                    kind = RepaymentAllocationKind.UNALLOCATED, status = CreditRecordStatus.ACTIVE
                )
            )
        }
        // 期初快照：现金 cashCents，信用欠款 totalDebt；还款交易在 10:00 发生并叠加。
        val snaps = listOf(snap(1, cashCents), snap(2, -totalDebt))
        val txs = if (repayCash > 0) listOf(txRepay(10L, repayCash, at(10))) else emptyList()
        val credit = creditInputs(
            accounts, snaps, txs, daysLeft = 10, bills = billsAfter, allocations = allocations
        )
        return eval(accounts, snaps, txs, credit, cycle(10))
    }

    @Test
    fun acceptanceTableRepaymentFourRows() {
        // 行 1：还款前现金 1300，已预留 300，实还本金 300 → 还款后可用 1000，每日参考 100 → 100；今日消费 0。
        val r1 = tableRow(cashCents = 130_000, billInWindow = 30_000, billOutsideWindow = 0, repayCash = 30_000)
        assertEquals(0L, r1.m6TodaySpentCents)
        assertEquals(100_000L, r1.m6AvailableCents)
        assertEquals(100_000L, r1.cashCents)
        assertEquals(0L, r1.m6CreditReservedCents)
        assertEquals(10_000L, r1.m6ReferenceQuotaCents)
        assertEquals(10_000L, r1.m6TodayRemainingCents)

        // 行 2：1300 / 300 / 实还 100 → 可用 1000，每日 100 → 100，仍预留 200。
        val r2 = tableRow(cashCents = 130_000, billInWindow = 30_000, billOutsideWindow = 0, repayCash = 10_000)
        assertEquals(0L, r2.m6TodaySpentCents)
        assertEquals(100_000L, r2.m6AvailableCents)
        assertEquals(120_000L, r2.cashCents)
        assertEquals(20_000L, r2.m6CreditReservedCents)
        assertEquals(10_000L, r2.m6ReferenceQuotaCents)
        assertEquals(10_000L, r2.m6TodayRemainingCents)

        // 行 3：1300 / 100（窗口内 100，窗口外 200）/ 实还 300 → 可用 1000，每日 120 → 100；A=200 不当作可用现金。
        val r3 = tableRow(cashCents = 130_000, billInWindow = 10_000, billOutsideWindow = 20_000, repayCash = 30_000)
        assertEquals(0L, r3.m6TodaySpentCents)
        assertEquals(100_000L, r3.m6AvailableCents)
        assertEquals(100_000L, r3.cashCents)
        assertEquals(0L, r3.m6CreditReservedCents)
        assertEquals(10_000L, r3.m6ReferenceQuotaCents)
        assertEquals(10_000L, r3.m6TodayRemainingCents)

        // 行 4：1300 / 0（300 全在窗口外）/ 实还 300 → 可用 1000，每日 130 → 100。
        // 先验证“还款前”1300/0 → 130 的参考额度。
        val accounts = listOf(cash, hb)
        val bills = listOf(bill(2, 2, today + 60, 30_000))
        val snapsBefore = listOf(snap(1, 130_000), snap(2, -30_000))
        val beforeCredit = creditInputs(accounts, snapsBefore, emptyList(), daysLeft = 10, bills = bills)
        val before = eval(accounts, snapsBefore, emptyList(), beforeCredit, cycle(10))
        assertEquals(0L, before.m6CreditReservedCents)
        assertEquals(130_000L, before.m6AvailableCents)
        assertEquals(13_000L, before.m6ReferenceQuotaCents)
        val r4 = tableRow(cashCents = 130_000, billInWindow = 0, billOutsideWindow = 30_000, repayCash = 30_000)
        assertEquals(0L, r4.m6TodaySpentCents)
        assertEquals(100_000L, r4.m6AvailableCents)
        assertEquals(100_000L, r4.cashCents)
        assertEquals(0L, r4.m6CreditReservedCents)
        assertEquals(10_000L, r4.m6ReferenceQuotaCents)
        assertEquals(10_000L, r4.m6TodayRemainingCents)
    }

    // ============================================================ 花呗 38 → 还款 / 出账 / 退款

    private fun baseCreditSetup(): Triple<List<Account>, List<BalanceSnapshot>, List<CreditProfile>> {
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        return Triple(accounts, snaps, listOf(profile(2, "花呗")))
    }

    @Test
    fun sameDayCreditPurchaseThenImmediateRepayKeepsTodaySpentAndRemaining() {
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        val before = eval(accounts, snaps, emptyList(), creditInputs(accounts, snaps, emptyList(), 10))
        assertEquals(10_000L, before.m6ReferenceQuotaCents)
        assertEquals(10_000L, before.m6TodayRemainingCents)

        // 1) 花呗消费 38（未出账）
        val purchase = txCredit(1L, 2L, 3_800L, at(10))
        val b1 = eval(accounts, snaps, listOf(purchase), creditInputs(accounts, snaps, listOf(purchase), 10), cycle(10), now = at(10, 1))
        assertEquals(3_800L, b1.m6TodaySpentCents) // 已花 38
        assertEquals(10_000L, b1.m6ReferenceQuotaCents) // 额度不变
        assertEquals(6_200L, b1.m6TodayRemainingCents) // 剩余 = 额度 − 38
        assertEquals(3_800L, b1.m6UnbilledReservedCents)
        assertEquals(96_200L, b1.m6AvailableCents)
        assertEquals(0L, b1.m6CreditReservedCents)

        // 2) 同日立刻还清 38：现金 −38，未出账 38 与 A=38 相抵 → 可用资金仍 96.20；今日消费仍 38；剩余仍 62.00。
        val repay = txRepay(2L, 3_800L, at(10, 5))
        val allocs = listOf(
            CreditRepaymentAllocation(
                id = 1L, txId = 2L, amountCents = 3_800L,
                kind = RepaymentAllocationKind.UNALLOCATED, status = CreditRecordStatus.ACTIVE
            )
        )
        val credit2 = creditInputs(accounts, snaps, listOf(purchase, repay), 10, allocations = allocs)
        val c2 = com.monertia.core.credit.CreditEngine.evaluate(credit2)
        assertEquals(3_800L, c2.totals.unallocatedCents) // A 是尚未匹配义务的已还本金
        assertEquals(3_800L, c2.totals.unbilledCents)
        val b2 = eval(accounts, snaps, listOf(purchase, repay), credit2, cycle(10), now = at(10, 6))
        assertEquals(3_800L, b2.m6TodaySpentCents) // 今日消费仍为 38
        assertEquals(6_200L, b2.m6TodayRemainingCents) // 不得再次降低
        assertEquals(96_200L, b2.m6AvailableCents) // 扣现与预留抵消
        assertEquals(96_200L, b2.cashCents)
        assertEquals(0L, b2.m6ReservedCents) // 未出账已被 A 覆盖，不再重复预留
        assertEquals(10_000L, b2.m6ReferenceQuotaCents)
    }

    @Test
    fun creditPurchaseBillThenRepayCountsConsumptionExactlyOnce() {
        // 期初：现金 1000，花呗 0。
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        // 1) 消费 38（未出账）
        val purchase = txCredit(1L, 2L, 3_800L, at(10))
        val b1 = eval(accounts, snaps, listOf(purchase), creditInputs(accounts, snaps, listOf(purchase), 10), cycle(10), now = at(10, 1))
        assertEquals(3_800L, b1.m6TodaySpentCents)
        assertEquals(6_200L, b1.m6TodayRemainingCents)

        // 2) 出账：同一笔消费进入窗口内账单 → U 转 Q；已花仍 38，剩余仍 62，不重复扣。
        val billItems = listOf(CreditBillItem(id = 1L, billId = 1L, txId = 1L, amountCents = 3_800L))
        val b2 = eval(
            accounts, snaps, listOf(purchase),
            creditInputs(
                accounts, snaps, listOf(purchase), 10,
                bills = listOf(bill(1, 2, today + 2, 3_800)), billItems = billItems
            ),
            cycle(10), now = at(10, 2)
        )
        assertEquals(3_800L, b2.m6TodaySpentCents)
        assertEquals(3_800L, b2.m6CreditReservedCents)
        assertEquals(0L, b2.m6UnbilledReservedCents)
        assertEquals(96_200L, b2.m6AvailableCents)
        assertEquals(10_000L, b2.m6ReferenceQuotaCents)
        assertEquals(6_200L, b2.m6TodayRemainingCents)

        // 3) 还款 38（分配到已出账账单）：现金 −38，Q 释放 38 → 可用仍 96.20；已花仍 38；剩余仍 62。
        val repay = txRepay(2L, 3_800L, at(10, 5))
        val paidBill = bill(1, 2, today + 2, 3_800, paidCents = 3_800)
        val allocs = listOf(
            CreditRepaymentAllocation(
                id = 1L, txId = 2L, billId = 1L, amountCents = 3_800L,
                kind = RepaymentAllocationKind.BILL, status = CreditRecordStatus.ACTIVE
            )
        )
        val credit3 = creditInputs(
            accounts, snaps, listOf(purchase, repay), 10,
            bills = listOf(paidBill), billItems = billItems, allocations = allocs
        )
        val b3 = eval(accounts, snaps, listOf(purchase, repay), credit3, cycle(10), now = at(10, 6))
        assertEquals(3_800L, b3.m6TodaySpentCents)
        assertEquals(6_200L, b3.m6TodayRemainingCents)
        assertEquals(96_200L, b3.m6AvailableCents)
        assertEquals(0L, b3.m6CreditReservedCents)
        assertEquals(0L, b3.m6UnbilledReservedCents)
        assertEquals(10_000L, b3.m6ReferenceQuotaCents)
        assertEquals(96_200L, b3.cashCents)
    }

    @Test
    fun refundsReduceTodaySpentAndRaiseRemaining() {
        // 期初现金 1000、花呗 0；现金消费 30 → 退款 10；花呗消费 38 → 信用退款 10。
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        val cashExp = txCash(1L, 3_000L, at(10))
        val cashRefund = txRefund(2L, cashExp, 1_000L, at(10, 1))
        val creditExp = txCredit(3L, 2L, 3_800L, at(10, 2))
        val creditRefund = txCreditRefund(4L, creditExp, 1_000L, at(10, 3))
        val txs = listOf(cashExp, cashRefund, creditExp, creditRefund)
        val credit = creditInputs(accounts, snaps, txs, 10)
        val c = com.monertia.core.credit.CreditEngine.evaluate(credit)
        assertEquals(2_800L, c.totals.unbilledCents)
        val b = eval(accounts, snaps, txs, credit, cycle(10), now = at(10, 4))
        // 净消费 = 30 − 10 + 38 − 10 = 48；可用 = 980 − 28 = 952；参考额度 = floor((952 + 48)/10) = 100。
        assertEquals(4_800L, b.m6TodaySpentCents)
        assertEquals(95_200L, b.m6AvailableCents)
        assertEquals(10_000L, b.m6ReferenceQuotaCents)
        assertEquals(5_200L, b.m6TodayRemainingCents)
        assertEquals(0L, b.m6CreditReservedCents)
        assertEquals(2_800L, b.m6UnbilledReservedCents)
    }

    // ============================================================ 非消费：固定/应急/转账/收入/历史/分期/手续费

    @Test
    fun fixedEmergencyTransferIncomeAndHistoryDoNotCountAsConsumption() {
        // --- 固定支出现金支付 600：不计消费；预留释放 ---
        val accounts = listOf(cash, hb, bt)
        val fixed = FixedCost(1L, 1L, "房租", 60_000L)
        val fixedPay = txCash(1L, 60_000L, at(10), listOf(Transactions.reserveAllocation(60_000L, 1L)))
        val paidFixed = fixed.copy(paidAt = at(10), paidTxId = 1L, actualPaidCents = 60_000L, paidCents = 60_000L, status = FixedCostStatus.PAID)
        val snapsBase = listOf(snap(1, 100_000), snap(2, 0), snap(3, 0))
        val bFixed = eval(
            accounts, snapsBase, listOf(fixedPay),
            creditInputs(accounts, snapsBase, listOf(fixedPay), 10),
            cycle(10), fixedCosts = listOf(paidFixed), now = at(10, 1)
        )
        assertEquals(0L, bFixed.m6TodaySpentCents)
        assertEquals(0L, bFixed.m6FixedReservedCents)
        assertEquals(40_000L, bFixed.cashCents)
        assertEquals(40_000L, bFixed.m6AvailableCents)
        assertEquals(4_000L, bFixed.m6ReferenceQuotaCents)
        assertEquals(4_000L, bFixed.m6TodayRemainingCents)

        // --- 应急支出 50：应急金覆盖 30 不计消费，DAILY 20 计入；应急金余额同步下降 ---
        val emergency = EmergencyState(20_000, 20_000, anchor)
        val emTx = txCash(
            1L, 5_000L, at(10),
            listOf(Transactions.emergencyAllocation(3_000L), Transactions.dailyAllocation(2_000L))
        )
        val emergencyAfter = emergency.copy(events = listOf(EmergencyEvent(1L, at(10), EmergencyEventType.EXPENSE, -3_000L, txId = 1L)))
        val bEm = eval(
            accounts, snapsBase, listOf(emTx), creditInputs(accounts, snapsBase, listOf(emTx), 10),
            cycle(10), emergency = emergencyAfter, now = at(10, 1)
        )
        assertEquals(2_000L, bEm.m6TodaySpentCents)
        assertEquals(17_000L, bEm.m6EmergencyReservedCents)
        assertEquals(95_000L - 17_000L, bEm.m6AvailableCents)
        // 参考额度 = floor((780 + 20)/10) = 80 元，剩余 = 80 − 20 = 60 元。
        assertEquals(8_000L, bEm.m6ReferenceQuotaCents)
        assertEquals(6_000L, bEm.m6TodayRemainingCents)

        // --- 转账 / 收入 / 历史导入：不计消费；收入提高参考额度，历史导入完全不影响 ---
        val accounts4 = listOf(cash, hb, bt, bank)
        val snaps4 = listOf(snap(1, 100_000), snap(2, 0), snap(3, 0), snap(4, 0))
        val income = Transactions.withId(Transactions.income(10_000L, 1L, occurredAt = at(10)), 3L)
        val transfer = Transactions.withId(Transactions.transfer(5_000L, 1L, 4L, occurredAt = at(10, 1)), 4L)
        val hist = txCash(5L, 9_999L, at(10, 2)).copy(historicalOnly = true)
        val txsIn = listOf(income, transfer, hist)
        val bIn = eval(
            accounts4, snaps4, txsIn,
            creditInputs(accounts4, snaps4, txsIn, 10), cycle(10), now = at(10, 3)
        )
        assertEquals(0L, bIn.m6TodaySpentCents)
        assertEquals(110_000L, bIn.m6AvailableCents) // 100000 + 10000（转账内部划转不改变总额）
        assertEquals(11_000L, bIn.m6ReferenceQuotaCents)
        assertEquals(11_000L, bIn.m6TodayRemainingCents)
    }

    @Test
    fun installmentPurchaseAndFeeAreNotTodayConsumptionAndBudgetBearsOnlyDuePeriods() {
        // 新购 12 期：本金 1200，手续费 60（单独一笔信用消费并挂在 feeLink），总义务 1260；
        // 第 1 期今天+5 到期 105，其余 11 期在 30 天窗口外。购买与手续费都不计入今日消费。
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        val purchase = txCredit(1L, 2L, 120_000L, at(10))
        val fee = txCredit(2L, 2L, 6_000L, at(10))
        val plan = CreditInstallmentPlan(
            id = 1L, creditAccountId = 2L, purchaseTxId = 1L, title = "相机", principalCents = 120_000L,
            feeTotalCents = 6_000L, totalDueCents = 126_000L, totalPeriods = 12, startEpochDay = today,
            status = InstallmentPlanStatus.ACTIVE
        )
        val periods = (0 until 12).map { i ->
            CreditInstallmentPeriod(
                id = i + 1L, planId = 1L, creditAccountId = 2L, periodIndex = i + 1,
                dueDate = today + 5 + i * 30L, totalDueCents = 10_500L,
                status = InstallmentPeriodStatus.PENDING
            )
        }
        assertEquals(plan.totalDueCents, periods.sumOf { it.totalDueCents })
        val txs = listOf(purchase, fee)
        val credit = creditInputs(
            accounts, snaps, txs, 10,
            plans = listOf(plan), periods = periods,
            feeLinks = listOf(CreditPlanFeeLink(id = 1L, planId = 1L, txId = 2L, amountCents = 6_000L))
        )
        val c = com.monertia.core.credit.CreditEngine.evaluate(credit)
        assertEquals(CreditState.COMPLETE, c.state)
        assertEquals(0L, c.totals.unbilledCents)
        assertEquals(10_500L, c.totals.qEffCents) // 仅第 1 期在窗口内
        val b = eval(accounts, snaps, txs, credit, cycle(10), now = at(10, 1))
        assertEquals("分期购买不计今日消费", 0L, b.m6TodaySpentCents)
        assertEquals("手续费不计今日消费", 0L, b.m6TodaySpentCents)
        assertEquals(10_500L, b.m6CreditReservedCents)
        assertEquals(10_500L, b.m6ReservedCents)
        assertEquals(100_000L - 10_500L, b.m6AvailableCents)
        assertEquals(8_950L, b.m6ReferenceQuotaCents) // floor(89500 / 10)
        assertEquals(8_950L, b.m6TodayRemainingCents)
        // 未来 11 期（115500）属于“窗口外已知应还”，未被一次预留。
        assertEquals(11 * 10_500L, b.m6FutureDueCents)
    }

    // ============================================================ 临时预留：不重叠 / 过期

    @Test
    fun tempReserveDoesNotOverlapCreditReserveAndExpires() {
        val accounts = listOf(cash, hb)
        val bills = listOf(bill(1, 2, today + 2, 30_000L))
        val snaps = listOf(snap(1, 130_000), snap(2, -30_000))
        fun run(temp: List<TempReserve>, full: Boolean = false): BudgetSnapshot {
            val credit = creditInputs(
                accounts, snaps, emptyList(), 10, bills = bills,
                stored = if (full) CreditState.ESTIMATED else CreditState.COMPLETE,
                overviewConfirmed = !full
            )
            return eval(accounts, snaps, emptyList(), credit, cycle(10), tempReserves = temp, now = at(12))
        }
        // 基准：窗口内应还 300 → 可用 1000，参考额度 100。
        val base = run(emptyList())
        assertEquals(30_000L, base.m6CreditReservedCents)
        assertEquals(100_000L, base.m6AvailableCents)
        assertEquals(10_000L, base.m6ReferenceQuotaCents)

        // 不关联账户的临时预留 50：全额计入 → 可用 950，参考额度 95。
        val unlinked = run(listOf(TempReserve(id = 1L, amountCents = 5_000L, note = "旅行")))
        assertEquals(5_000L, unlinked.m6TempReservedCents)
        assertEquals(0L, unlinked.m6TempOverlapCents)
        assertEquals(95_000L, unlinked.m6AvailableCents)
        assertEquals(9_500L, unlinked.m6ReferenceQuotaCents)

        // 关联花呗的临时预留 300：与窗口内已确认应还 300 完全重叠 → 不重复计入。
        val linkedSame = run(listOf(TempReserve(id = 1L, amountCents = 30_000L, note = "花呗", creditAccountId = 2L)))
        assertEquals(0L, linkedSame.m6TempReservedCents)
        assertEquals(30_000L, linkedSame.m6TempOverlapCents)
        assertEquals(base.m6ReservedCents, linkedSame.m6ReservedCents)
        assertEquals(base.m6AvailableCents, linkedSame.m6AvailableCents)
        assertEquals(base.m6ReferenceQuotaCents, linkedSame.m6ReferenceQuotaCents)

        // 关联花呗的临时预留 400：重叠 300，仅超出部分 100 追加 → 可用 900，参考额度 90。
        val linkedMore = run(listOf(TempReserve(id = 1L, amountCents = 40_000L, note = "花呗", creditAccountId = 2L)))
        assertEquals(10_000L, linkedMore.m6TempReservedCents)
        assertEquals(30_000L, linkedMore.m6TempOverlapCents)
        assertEquals(90_000L, linkedMore.m6AvailableCents)
        assertEquals(9_000L, linkedMore.m6ReferenceQuotaCents)

        // 过期临时预留自动失效；释放后额度回升。
        val expired = run(listOf(TempReserve(id = 1L, amountCents = 5_000L, expiresAtEpochDay = today - 1)))
        assertEquals(0L, expired.m6TempReservedCents)
        assertEquals(base.m6AvailableCents, expired.m6AvailableCents)
        val released = run(emptyList())
        assertEquals(base.m6ReferenceQuotaCents, released.m6ReferenceQuotaCents)

        // 手选全额预留 + 关联花呗的临时预留：与全部已知欠款重叠，不重复计入。
        val fullWithTemp = run(
            listOf(TempReserve(id = 1L, amountCents = 30_000L, creditAccountId = 2L)), full = true
        )
        assertEquals(0L, fullWithTemp.m6TempReservedCents)
        assertEquals(30_000L, fullWithTemp.m6TempOverlapCents)
        assertEquals(30_000L, fullWithTemp.m6CreditReservedCents)
        assertEquals(100_000L, fullWithTemp.m6AvailableCents)
    }

    // ============================================================ 临时预留核销（M6.1 P0：ReviewBudget 反例）

    @Test
    fun settledAutoReserveStopsDoubleCountingAfterRepayment() {
        // 反例：现金 1300、花呗账单 300 到期+2、关联“替应还预留”300。
        // 还款 0/100/300 后（引擎级用等价余额快照 + settledCents 表示已核销；真实还款路径见仓库测试）：
        // 三阶段都应可用 1000、参考额度 100、今日消费 0，临时预留不再重复占用（原实现为 90/70）。
        val accounts = listOf(cash, hb)
        val profiles = listOf(profile(2, "花呗"))
        for ((paid, settled) in listOf(0L to 0L, 10_000L to 10_000L, 30_000L to 30_000L)) {
            val snaps = listOf(snap(1, 130_000L - paid), snap(2, -30_000L + paid))
            val bills = listOf(bill(1, 2, today + 2, 30_000L, paidCents = paid))
            val credit = creditInputs(
                accounts, snaps, emptyList(), 10, profiles = profiles, bills = bills,
                stored = CreditState.COMPLETE, overviewConfirmed = true
            )
            val temp = listOf(
                TempReserve(
                    id = 1L, amountCents = 30_000L, note = "替花呗应还", creditAccountId = 2L,
                    createdAt = at(9), autoSettle = true, settledCents = settled
                )
            )
            val b = eval(accounts, snaps, emptyList(), credit, cycle(10), tempReserves = temp, now = at(12))
            assertEquals("paid=$paid 已核销部分不再重复计入", 0L, b.m6TempReservedCents)
            assertEquals("paid=$paid 重叠=剩余有效预留", 30_000L - settled, b.m6TempOverlapCents)
            assertEquals("paid=$paid 可用保持 1000", 100_000L, b.m6AvailableCents)
            assertEquals("paid=$paid 参考额度保持 100", 10_000L, b.m6ReferenceQuotaCents)
            assertEquals(0L, b.m6TodaySpentCents)
            if (settled >= 30_000L) {
                assertTrue("已全部核销的记录不再出现在活动列表", b.m6TempReserves.isEmpty())
            } else {
                val listed = b.m6TempReserves.single()
                assertEquals(30_000L - settled, listed.effectiveCents)
                assertEquals(settled, listed.appliedSettledCents)
            }
        }
        // 撤销恢复的引擎等价态：settled 回到 0 → 又完整覆盖当前账单（不重复计入）。
        val snaps0 = listOf(snap(1, 130_000L), snap(2, -30_000L))
        val restored = eval(
            accounts, snaps0, emptyList(),
            creditInputs(accounts, snaps0, emptyList(), 10, profiles = profiles, bills = listOf(bill(1, 2, today + 2, 30_000L))),
            cycle(10),
            tempReserves = listOf(TempReserve(id = 1L, amountCents = 30_000L, creditAccountId = 2L, autoSettle = true, settledCents = 0L))
        )
        assertEquals(0L, restored.m6TempReservedCents)
        assertEquals(30_000L, restored.m6TempOverlapCents)
        assertEquals(100_000L, restored.m6AvailableCents)
        assertEquals(10_000L, restored.m6ReferenceQuotaCents)
    }

    @Test
    fun longTermBufferAndGeneralReserveAreNotSettledByRepayment() {
        val accounts = listOf(cash, hb)
        val profiles = listOf(profile(2, "花呗"))
        // 长期缓冲（autoSettle=false）：账单逐渐还清，缓冲不核销；还清后仍作为长期缓冲占用 300。
        for (paid in listOf(0L, 10_000L, 30_000L)) {
            val snaps = listOf(snap(1, 130_000L - paid), snap(2, -30_000L + paid))
            val bills = listOf(bill(1, 2, today + 2, 30_000L, paidCents = paid))
            val credit = creditInputs(accounts, snaps, emptyList(), 10, profiles = profiles, bills = bills)
            val buffer = listOf(TempReserve(id = 1L, amountCents = 30_000L, creditAccountId = 2L, autoSettle = false))
            val b = eval(accounts, snaps, emptyList(), credit, cycle(10), tempReserves = buffer)
            val expectedCounted = paid // 缓冲 300 − 账单剩余(300−paid) = paid 超出部分
            assertEquals("paid=$paid 长期缓冲不被还款核销", expectedCounted, b.m6TempReservedCents)
            assertEquals("paid=$paid 窗口内剩余应还", 30_000L - paid, b.m6CreditReservedCents)
            assertEquals("paid=$paid 总预留仍为 300", 30_000L, b.m6ReservedCents)
            assertEquals("paid=$paid 可用=1000−paid", 100_000L - paid, b.m6AvailableCents)
            assertEquals("paid=$paid 参考额度", Math.floorDiv(100_000L - paid, 10L), b.m6ReferenceQuotaCents)
            val listed = b.m6TempReserves.single()
            assertEquals(30_000L, listed.effectiveCents)
            assertFalse(listed.autoSettle)
        }
        // 通用预留（未关联账户）：完全不参与还款核销；账单还清后仍全额占用。
        val paid = 30_000L
        val snaps = listOf(snap(1, 130_000L - paid), snap(2, -30_000L + paid))
        val credit = creditInputs(
            accounts, snaps, emptyList(), 10, profiles = profiles,
            bills = listOf(bill(1, 2, today + 2, 30_000L, paidCents = paid))
        )
        val general = eval(
            accounts, snaps, emptyList(), credit, cycle(10),
            tempReserves = listOf(TempReserve(id = 2L, amountCents = 30_000L, note = "通用"))
        )
        assertEquals(30_000L, general.m6TempReservedCents)
        assertEquals(0L, general.m6TempOverlapCents)
        assertEquals(70_000L, general.m6AvailableCents)
        assertEquals(7_000L, general.m6ReferenceQuotaCents)
    }

    // ============================================================ 应还预留范围（30/60/90 与目标日）

    @Test
    fun coverageWindowFollowsSettingAndTargetDate() {
        // 现金 1500，花呗账单 300 到期 +45 天；目标 10 天；信用资料不完整（用于同时验证说明文案）。
        val accounts = listOf(cash, hb)
        val bills = listOf(bill(1, 2, today + 45, 30_000L))
        val snaps = listOf(snap(1, 150_000L), snap(2, -30_000L))
        fun run(daysLeft: Int, coverageDays: Int): BudgetSnapshot {
            val credit = creditInputs(accounts, snaps, emptyList(), daysLeft, bills = bills, coverageDays = coverageDays)
                .copy(storedCreditState = CreditState.INCOMPLETE, overviewConfirmed = false)
            return eval(accounts, snaps, emptyList(), credit, cycle(daysLeft))
        }
        // 默认 30 天：45 天后到期 → 更晚到期，不预留；标签“未来 30 天 · 至 1月15日”。
        val c30 = run(10, 30)
        assertEquals(0L, c30.m6CreditReservedCents)
        assertEquals(30_000L, c30.m6FutureDueCents)
        assertEquals(150_000L, c30.m6AvailableCents)
        assertEquals(15_000L, c30.m6ReferenceQuotaCents)
        assertEquals(30, c30.m6CoverageDays)
        assertEquals(today + 30, c30.m6WindowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", c30.m6CoverageRangeLabel)
        assertTrue("note=${c30.m6CoverageNote}", c30.m6CoverageNote.contains("已为未来 30 天（至 1月15日）内到期的应还及已发生未出账的信用消费预留"))
        assertTrue("note=${c30.m6CoverageNote}", c30.m6CoverageNote.contains("另有 ¥300.00 更晚到期，未计入本次参考额度"))
        // 调到 60 天：45 天后到期进入范围 → 预留 300，可用 1200，参考额度 120；不再提示更晚到期。
        val c60 = run(10, 60)
        assertEquals(30_000L, c60.m6CreditReservedCents)
        assertEquals(0L, c60.m6FutureDueCents)
        assertEquals(120_000L, c60.m6AvailableCents)
        assertEquals(12_000L, c60.m6ReferenceQuotaCents)
        assertEquals(60, c60.m6CoverageDays)
        assertEquals(today + 60, c60.m6WindowEndEpochDay)
        assertEquals("未来 60 天 · 至 2月14日", c60.m6CoverageRangeLabel)
        assertFalse(c60.m6CoverageNote.contains("更晚到期"))
        // 90 天：同样纳入；标签至 3月16日。
        val c90 = run(10, 90)
        assertEquals(30_000L, c90.m6CreditReservedCents)
        assertEquals(90, c90.m6CoverageDays)
        assertEquals("未来 90 天 · 至 3月16日", c90.m6CoverageRangeLabel)
        // 目标日 45 天 > 所选 30 天：实际窗口取 max(daysLeft=45, coverage=30)=45 天，45 天后到期进入范围，至 1月30日。
        val target45 = run(45, 30)
        assertEquals(30_000L, target45.m6CreditReservedCents)
        assertEquals(0L, target45.m6FutureDueCents)
        assertEquals(45, target45.m6CoverageDays)
        assertEquals(today + 45, target45.m6WindowEndEpochDay)
        assertEquals("未来 45 天 · 至 1月30日", target45.m6CoverageRangeLabel)
        assertEquals(120_000L, target45.m6AvailableCents)
        assertEquals(Math.floorDiv(120_000L, 45L), target45.m6ReferenceQuotaCents)
    }

    // ============================================================ skip / 跨日 / 原因

    @Test
    fun skipBudgetStillCountsTodayConsumptionButHasNoReferenceQuota() {
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        val cashExp = txCash(1L, 3_000L, at(10))
        val creditExp = txCredit(2L, 2L, 3_800L, at(10, 1))
        val txs = listOf(cashExp, creditExp)
        val b = eval(
            accounts, snaps, txs,
            creditInputs(accounts, snaps, txs, daysLeft = 0, stored = CreditState.UNKNOWN, overviewConfirmed = false),
            cycle = null, now = at(10, 2)
        )
        assertEquals(BudgetStatus.NOT_STARTED, b.status)
        assertTrue(b.m6SkipBudget)
        assertFalse(b.m6Estimate)
        assertEquals(6_800L, b.m6TodaySpentCents) // 30 + 38；还款/固定等不计
        assertEquals(0L, b.m6AvailableCents)
        assertEquals(0L, b.m6ReferenceQuotaCents)
        assertEquals(0L, b.m6TodayRemainingCents)
        assertTrue(b.m6CoverageNote.isNotBlank())
        assertEquals("skip 不显示范围行", "", b.m6CoverageRangeLabel)
        assertEquals(0L, b.m6FutureDueCents)
        assertEquals(30, b.m6CoverageDays)
    }

    @Test
    fun crossDayResetsTodaySpentAndReasonIsTraceable() {
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, 0))
        val day1Exp = txCash(1L, 3_000L, at(10))
        val day1 = eval(
            accounts, snaps, listOf(day1Exp),
            creditInputs(accounts, snaps, listOf(day1Exp), daysLeft = 10), cycle(10), now = at(12)
        )
        assertEquals(3_000L, day1.m6TodaySpentCents)
        assertEquals(7_000L, day1.m6TodayRemainingCents) // 10000 − 3000
        val trace1 = BudgetTrace.fromSnapshot(day1)
        assertTrue(day1.lastRecalcReason.contains("消费") || day1.lastRecalcReason.contains("开始"))

        // 跨日：第二天 09:00（daysLeft=9），今日消费重置为 0；参考额度 = floor(97000/9)=10777。
        val nextNow = at(9, 0, today + 1)
        val creditDay2 = creditInputs(accounts, snaps, listOf(day1Exp), daysLeft = 9).copy(
            now = nextNow, todayEpochDay = today + 1
        )
        val day2 = eval(
            accounts, snaps, listOf(day1Exp), creditDay2, cycle(10),
            now = nextNow, previousTrace = trace1, existingPlan = null, recalcReason = ""
        )
        assertEquals(0L, day2.m6TodaySpentCents)
        assertEquals(97_000L, day2.m6AvailableCents)
        assertEquals(10_777L, day2.m6ReferenceQuotaCents)
        assertEquals(10_777L, day2.m6TodayRemainingCents)
        assertTrue("跨日原因应可追溯: ${day2.lastRecalcReason}", day2.lastRecalcReason.contains("跨日"))
        assertEquals(10_777L, day2.m6StartQuotaCents)

        // 当天又消费 20：原因应指向今日消费增加，且剩余 = 10777 − 2000。
        val day2Exp = txCash(2L, 2_000L, at(10, 0, today + 1))
        val creditDay2b = creditInputs(accounts, snaps, listOf(day1Exp, day2Exp), daysLeft = 9).copy(
            now = at(11, 0, today + 1), todayEpochDay = today + 1
        )
        val day2b = eval(
            accounts, snaps, listOf(day1Exp, day2Exp), creditDay2b, cycle(10),
            now = at(11, 0, today + 1), previousTrace = BudgetTrace.fromSnapshot(day2),
            existingPlan = day2.plan, recalcReason = ""
        )
        assertEquals(2_000L, day2b.m6TodaySpentCents)
        assertEquals(95_000L, day2b.cashCents)
        assertEquals(10_777L, day2b.m6ReferenceQuotaCents)
        assertEquals(8_777L, day2b.m6TodayRemainingCents)
        assertTrue("消费原因应可追溯: ${day2b.lastRecalcReason}", day2b.lastRecalcReason.contains("今日消费增加"))
        assertEquals("当日起始额度保持不变", 10_777L, day2b.m6StartQuotaCents)
    }

    @Test
    fun fullReserveModeStillDoesNotDoubleCountSameDayCreditPurchaseThenRepay() {
        // 手选全额预留：期初欠款 500，无账单（ESTIMATED）。现金 1000，10 天 → 可用 500，参考额度 50。
        val accounts = listOf(cash, hb)
        val snaps = listOf(snap(1, 100_000), snap(2, -50_000))
        val creditBefore = creditInputs(
            accounts, snaps, emptyList(), 10, profiles = listOf(profile(2, "花呗")),
            stored = CreditState.ESTIMATED, overviewConfirmed = false
        )
        val before = eval(accounts, snaps, emptyList(), creditBefore, cycle(10))
        assertEquals(BudgetStatus.ESTIMATED, before.status)
        assertEquals(50_000L, before.m6CreditReservedCents)
        assertEquals(50_000L, before.m6AvailableCents)
        assertEquals(5_000L, before.m6ReferenceQuotaCents)
        assertEquals(5_000L, before.m6TodayRemainingCents)

        // 普通花呗消费 38（未出账）：全部已知欠款 500 → 538；今日已花 38；参考额度不变；剩余 = 50 − 38 = 12。
        val purchase = txCredit(1L, 2L, 3_800L, at(10))
        val credit1 = creditInputs(
            accounts, snaps, listOf(purchase), 10, profiles = listOf(profile(2, "花呗")),
            stored = CreditState.ESTIMATED, overviewConfirmed = false
        )
        val b1 = eval(accounts, snaps, listOf(purchase), credit1, cycle(10), now = at(10, 1))
        assertEquals(BudgetStatus.ESTIMATED, b1.status)
        assertTrue(b1.m6FullReserve)
        assertEquals(53_800L, b1.m6CreditReservedCents)
        assertEquals(0L, b1.m6UnbilledReservedCents)
        assertEquals(46_200L, b1.m6AvailableCents)
        assertEquals(3_800L, b1.m6TodaySpentCents)
        assertEquals(5_000L, b1.m6ReferenceQuotaCents)
        assertEquals(1_200L, b1.m6TodayRemainingCents)

        // 立刻还清 38：现金 −38，欠款 538→500，已还 38 未分配 → A=38 不当作可用现金；今日消费仍 38；剩余仍 12。
        val repay = txRepay(2L, 3_800L, at(10, 5))
        val allocs = listOf(
            CreditRepaymentAllocation(
                id = 1L, txId = 2L, amountCents = 3_800L,
                kind = RepaymentAllocationKind.UNALLOCATED, status = CreditRecordStatus.ACTIVE
            )
        )
        val credit2 = creditInputs(
            accounts, snaps, listOf(purchase, repay), 10, profiles = listOf(profile(2, "花呗")),
            allocations = allocs, stored = CreditState.ESTIMATED, overviewConfirmed = false
        )
        val b2 = eval(accounts, snaps, listOf(purchase, repay), credit2, cycle(10), now = at(10, 6))
        assertEquals(3_800L, b2.m6TodaySpentCents)
        assertEquals(1_200L, b2.m6TodayRemainingCents)
        assertEquals(46_200L, b2.m6AvailableCents)
        assertEquals(96_200L, b2.cashCents)
        assertEquals(50_000L, b2.m6CreditReservedCents)
        assertEquals(5_000L, b2.m6ReferenceQuotaCents)
    }

    @Test
    fun negativeReferencePoolShowsGapNotZeroQuota() {
        // 现金 100，固定预留 300（窗口内）→ 可用 −200，10 天 → 参考额度 −20，今日剩余 −20 = 缺口 20。
        val accounts = listOf(cash)
        val snaps = listOf(snap(1, 10_000))
        val fixed = FixedCost(1L, 1L, "房租", 30_000L, dueAt = at(10, 0, today + 2))
        val b = eval(
            accounts, snaps, emptyList(),
            creditInputs(accounts, snaps, emptyList(), 10, profiles = emptyList(), stored = CreditState.CONFIRMED_NONE, overviewConfirmed = true),
            cycle(10), fixedCosts = listOf(fixed), now = at(12)
        )
        assertEquals(-20_000L, b.m6AvailableCents)
        assertEquals(30_000L, b.m6FixedReservedCents)
        assertEquals(-2_000L, b.m6ReferenceQuotaCents)
        assertEquals(-2_000L, b.m6TodayRemainingCents)
        assertEquals(0L, b.m6TodaySpentCents)
        assertFalse(b.m6CoveragePartial)
    }
}
