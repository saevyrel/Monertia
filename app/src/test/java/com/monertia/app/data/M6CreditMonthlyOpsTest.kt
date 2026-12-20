package com.monertia.app.data

import android.content.Context
import com.monertia.app.data.scan.*
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

private data class TMonthRowM(val periodKey: String, val dueEpochDay: Long, val amountCents: Long)

/**
 * M6 普通月付 / 期初本期应还 / 预测→实账 / 退款冲抵 / 规则变更 / 账单单独修正 /
 * 历史分期补录（只拆明细）/ 月度排期导入（幂等/替换/冲减/撤销）的数据层验收测试。
 * 全部使用合成数据与固定观察日 2026-12-16（Asia/Shanghai）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6CreditMonthlyOpsTest {
    private lateinit var context: Context
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day: LocalDate = LocalDate.of(2026, 12, 16)
    private var now: Long = 0L
    private var today: Long = 0L

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        today = day.toEpochDay()
        repo.m6SkipOnboarding(now - 60_000L)
        repo.setReferenceBudget(100_000, 10, now = now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun credit(): CreditEngineResult = repo.dashboard.value.credit!!
    private suspend fun product(id: Long) = credit().products.first { it.accountId == id }
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
    private fun epoch(y: Int, m: Int, d: Int): Long = LocalDate.of(y, m, d).toEpochDay()
    private suspend fun newProduct(name: String, type: CreditProductType = CreditProductType.CUSTOM, debt: Long = 0L): Long =
        repo.addCreditProduct(name, type, debtCents = debt, now = now)

    private fun noteValue(note: String, key: String): String? =
        note.split(';').mapNotNull { token ->
            val i = token.indexOf('=')
            if (i <= 0) null else token.substring(0, i).trim() to token.substring(i + 1).trim()
        }.toMap()[key]

    private fun monthlyRows(p: CreditProductState): List<TMonthRowM> {
        val rows = mutableListOf<Pair<Long, Long>>()
        for (b in p.bills) {
            if (b.bill.status == CreditBillStatus.VOIDED || b.outstandingCents <= 0L) continue
            rows += b.bill.dueDate to b.outstandingCents
        }
        for (pe in p.periods) {
            if (pe.includedInBill || pe.outstandingCents <= 0L || pe.needsReview) continue
            rows += pe.period.dueDate to pe.outstandingCents
        }
        return rows.groupBy { it.first }.toSortedMap().map { (due, list) ->
            TMonthRowM(MonthlyCreditSchedule.periodKey(due), due, list.sumOf { it.second })
        }
    }

    private fun jdRows(): List<ScheduleImportRow> {
        val rows = mutableListOf<ScheduleImportRow>()
        rows += ScheduleImportRow("2027-01", 26_005)
        for (m in 2..6) rows += ScheduleImportRow("2027-0$m", 26_000)
        var ym = YearMonth.of(2027, 7)
        val end = YearMonth.of(2028, 9)
        while (!ym.isAfter(end)) {
            rows += ScheduleImportRow("%04d-%02d".format(ym.year, ym.monthValue), 20_000)
            ym = ym.plusMonths(1)
        }
        return rows
    }

    // ------------------------------------------------------------------ 普通月付

    @Test
    fun naturalMonthOpeningDueNewConsumptionPredictedThenActualBillAndRefund() = runBlocking {
        val id = newProduct("花呗", CreditProductType.HUABEI, 18_500)
        val openingBillId = repo.setMonthlyCreditRule(
            productId = id, rule = CreditRepaymentRule.NATURAL_MONTH,
            statementDay = null, repaymentDay = 10,
            currentDueCents = 18_500, currentDueEpochDay = epoch(2027, 1, 10), now = now
        )!!
        var p = product(id)
        assertEquals(18_500, p.debtCents)
        assertEquals(18_500, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        assertEquals(1, p.bills.size)
        assertEquals(openingBillId, p.bills.single().bill.id)
        assertTrue(p.bills.single().bill.note.startsWith("M6_OPENING_DUE"))
        assertEquals(epoch(2027, 1, 10), p.bills.single().bill.dueDate)
        // 期初本期应还：不补造消费、不改现金。
        assertEquals(0, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name })

        var ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(18_500, ov.currentDueCents)
        assertEquals(epoch(2027, 1, 10), ov.currentDueEpochDay)
        assertEquals(openingBillId, ov.openingBillId)
        assertEquals(18_500, ov.openingDueCents)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertEquals(18_500, ov.nextDueCents)
        assertTrue(ov.predicted.isEmpty())
        assertEquals(CreditRepaymentRule.NATURAL_MONTH, ov.rule)

        // 快照之后的新消费 36 元：进入未出账 + 下期预计，不叠加到本期应还。
        val tx = repo.recordCreditExpense(id, 3_600, occurredAt = now, note = "新消费", now = now)
        p = product(id)
        assertEquals(22_100, p.debtCents)
        assertEquals(3_600, p.unbilledCents)
        assertEquals(18_500, p.obligationCents)
        assertEquals(0, p.deltaCents)
        ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(18_500, ov.currentDueCents)
        assertEquals(1, ov.predicted.size)
        assertEquals(3_600, ov.predicted.single().amountCents)
        assertEquals(epoch(2027, 1, 10), ov.predicted.single().dueEpochDay)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertEquals(22_100, ov.nextDueCents)

        // 实际出账替换预测，不叠加：未出账清零、义务增加、预测消失。
        val actualBill = repo.createBillFromUnbilled(tx, dueDate = epoch(2027, 1, 10), now = now)
        p = product(id)
        assertEquals(22_100, p.debtCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(22_100, p.obligationCents)
        assertEquals(0, p.deltaCents)
        ov = repo.monthlyCreditOverview(id, now)!!
        assertTrue(ov.predicted.isEmpty())
        assertEquals(18_500, ov.currentDueCents)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertEquals(22_100, ov.nextDueCents)

        // 部分退款冲抵实际账单：原账单金额不改，有效应还减少；不再重复扣减预测。
        repo.recordCreditRefund(tx, 1_000, occurredAt = now, now = now)
        p = product(id)
        assertEquals(21_100, p.debtCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(21_100, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(2_600, p.bills.first { it.bill.id == actualBill }.outstandingCents)
        assertEquals(3_600, p.bills.first { it.bill.id == actualBill }.bill.billAmountCents)
        ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(18_500, ov.currentDueCents)
        assertEquals(21_100, ov.nextDueCents)
        assertEquals(0, ov.deltaCents)
    }

    @Test
    fun shortMonthCrossYearAndStatementCycleDates() = runBlocking {
        // 纯日期规则：短月取月末、跨年、账单周期跨月。
        val natural = CreditRepaymentRule.NATURAL_MONTH
        val cycle = CreditRepaymentRule.STATEMENT_CYCLE
        assertEquals(LocalDate.of(2027, 2, 28), LocalDate.ofEpochDay(
            MonthlyCreditSchedule.dueDateFor(natural, null, 31, LocalDate.of(2027, 1, 15).toEpochDay())!!
        ))
        assertEquals(LocalDate.of(2027, 1, 10), LocalDate.ofEpochDay(
            MonthlyCreditSchedule.dueDateFor(natural, null, 10, LocalDate.of(2026, 12, 16).toEpochDay())!!
        ))
        assertEquals(LocalDate.of(2027, 1, 10), LocalDate.ofEpochDay(
            MonthlyCreditSchedule.dueDateFor(natural, null, 10, LocalDate.of(2026, 12, 31).toEpochDay())!!
        ))
        // 账单周期：12/15 结账；12/16 消费 → 1 月账单 → 2 月 10 日还。
        assertEquals(LocalDate.of(2027, 2, 10), LocalDate.ofEpochDay(
            MonthlyCreditSchedule.dueDateFor(cycle, 15, 10, LocalDate.of(2026, 12, 16).toEpochDay())!!
        ))
        // 12/10 消费 → 12 月账单 → 1 月 10 日还。
        assertEquals(LocalDate.of(2027, 1, 10), LocalDate.ofEpochDay(
            MonthlyCreditSchedule.dueDateFor(cycle, 15, 10, LocalDate.of(2026, 12, 10).toEpochDay())!!
        ))
        // 还款日 31：1 月账单 → 2 月 28 日（短月取月末）。
        assertEquals(LocalDate.of(2027, 2, 28), LocalDate.ofEpochDay(
            MonthlyCreditSchedule.dueDateFor(cycle, 15, 31, LocalDate.of(2026, 12, 20).toEpochDay())!!
        ))

        // 集成：自然月 31 日还，12/16 消费 → 2027-01-31。
        val a = newProduct("月付A", CreditProductType.MEITUAN, 10_000)
        repo.setMonthlyCreditRule(a, natural, null, 31, null, null, now)
        repo.recordCreditExpense(a, 5_000, occurredAt = now, now = now)
        var ov = repo.monthlyCreditOverview(a, now)!!
        assertEquals(1, ov.predicted.size)
        assertEquals(LocalDate.of(2027, 1, 31).toEpochDay(), ov.predicted.single().dueEpochDay)
        assertEquals(5_000, ov.predicted.single().amountCents)
        // 未出账消费不进入“本期应还/当月已确认账单”，只作为下期预计。
        assertEquals(0, ov.currentDueCents)
        assertEquals(0, product(a).qRawCents)

        // 集成：账单周期 15 日结账、次月 10 日还；12/16 消费 → 2027-02-10。
        val b = newProduct("月付B", CreditProductType.HUABEI, 10_000)
        repo.setMonthlyCreditRule(b, cycle, 15, 10, null, null, now)
        repo.recordCreditExpense(b, 5_000, occurredAt = now, now = now)
        ov = repo.monthlyCreditOverview(b, now)!!
        assertEquals(1, ov.predicted.size)
        assertEquals(LocalDate.of(2027, 2, 10).toEpochDay(), ov.predicted.single().dueEpochDay)
        assertEquals(5_000, ov.predicted.single().amountCents)
        assertEquals(CreditRepaymentRule.STATEMENT_CYCLE, ov.rule)
        assertEquals(15, ov.statementDay)
        assertEquals(10, ov.repaymentDay)
    }

    @Test
    fun ruleChangeDoesNotOverwriteConfirmedBills() = runBlocking {
        val id = newProduct("花呗", CreditProductType.HUABEI, 18_500)
        val openingBillId = repo.setMonthlyCreditRule(
            id, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        val tx = repo.recordCreditExpense(id, 3_600, occurredAt = now, now = now)
        val actualBillId = repo.createBillFromUnbilled(tx, dueDate = epoch(2027, 1, 10), now = now)
        val auditBefore = db.auditDao().getRecent(200).size

        // 改规则（账单周期 15 日结账、次月 20 日还），并明确保持本期应还/日期 → 已确认账单不被覆盖。
        repo.setMonthlyCreditRule(
            id, CreditRepaymentRule.STATEMENT_CYCLE, 15, 20, 18_500, epoch(2027, 1, 10), now
        )
        val bills = product(id).bills.associateBy { it.bill.id }
        assertEquals(18_500, bills[openingBillId]!!.bill.billAmountCents)
        assertEquals(epoch(2027, 1, 10), bills[openingBillId]!!.bill.dueDate)
        assertEquals(3_600, bills[actualBillId]!!.bill.billAmountCents)
        assertEquals(epoch(2027, 1, 10), bills[actualBillId]!!.bill.dueDate)
        assertEquals(0, product(id).deltaCents)
        assertTrue(db.auditDao().getRecent(200).size > auditBefore)

        // 规则变更只影响后续预测：12/16 新消费 50 元 → 12/15 已结账，进 1 月账单，2 月 20 日还。
        repo.recordCreditExpense(id, 5_000, occurredAt = now, now = now)
        val ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(CreditRepaymentRule.STATEMENT_CYCLE, ov.rule)
        assertEquals(15, ov.statementDay)
        assertEquals(20, ov.repaymentDay)
        assertEquals(1, ov.predicted.size)
        assertEquals(5_000, ov.predicted.single().amountCents)
        assertEquals(epoch(2027, 2, 20), ov.predicted.single().dueEpochDay)
        // 已确认账单仍保持原日期/金额。
        val billsAfter = product(id).bills.associateBy { it.bill.id }
        assertEquals(epoch(2027, 1, 10), billsAfter[openingBillId]!!.bill.dueDate)
        assertEquals(epoch(2027, 1, 10), billsAfter[actualBillId]!!.bill.dueDate)
    }

    @Test
    fun currentDueCannotSwallowNewUnbilledConsumptionAndUnsetClearsCleanOpening() = runBlocking {
        val id = newProduct("花呗", CreditProductType.HUABEI, 18_500)
        val openingBillId = repo.setMonthlyCreditRule(
            id, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        repo.recordCreditExpense(id, 3_600, occurredAt = now, now = now) // 快照后新消费 → 未出账
        // 欠款 221；但未解释欠款仍只有期初 185，不能把 36 算进本期应还。
        try {
            repo.setMonthlyCreditRule(id, CreditRepaymentRule.NATURAL_MONTH, null, 10, 22_100, epoch(2027, 1, 10), now)
            fail("新消费不应被直接指定为本期应还")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过可指定的未解释欠款"))
        }
        var ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(18_500, ov.currentDueCents)

        // 暂不设置：预测为空、未动过的期初应还作废、不补造日期。
        repo.setMonthlyCreditRule(id, CreditRepaymentRule.UNSET, null, null, null, null, now)
        val p = product(id)
        assertEquals(CreditRepaymentRule.UNSET, repo.monthlyCreditOverview(id, now)!!.rule)
        assertTrue(repo.monthlyCreditOverview(id, now)!!.predicted.isEmpty())
        assertNull(repo.monthlyCreditOverview(id, now)!!.currentDueEpochDay)
        assertEquals(
            CreditBillStatus.VOIDED.name,
            db.creditBillDao().getById(openingBillId)!!.status
        )
        // 欠款仍在，未出账 36 仍在；Δ = 221 - 0 - 36 = 185 待核（期初应还被清掉，未新增消费）。
        assertEquals(22_100, p.debtCents)
        assertEquals(3_600, p.unbilledCents)
        assertEquals(18_500, p.deltaCents)
    }

    @Test
    fun existingBillCanBeCorrectedIndividuallyAndIsProtectedAfterRepayment() = runBlocking {
        val id = newProduct("花呗", CreditProductType.HUABEI, 18_500)
        val openingBillId = repo.setMonthlyCreditRule(
            id, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        // 单独修正金额与到期日。
        repo.correctCreditBill(
            billId = openingBillId, dueEpochDay = epoch(2027, 1, 12), amountCents = 18_000,
            note = "核对后修正", reason = "与账单核对", now = now
        )
        var p = product(id)
        assertEquals(18_000, p.bills.single().bill.billAmountCents)
        assertEquals(epoch(2027, 1, 12), p.bills.single().bill.dueDate)
        assertEquals(18_500, p.debtCents)
        assertEquals(500, p.deltaCents) // 少列的 5 元成为待核差额
        assertEquals(18_000, p.qRawCents)
        var ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(epoch(2027, 1, 12), ov.currentDueEpochDay)
        assertEquals(18_000, ov.currentDueCents)

        // 修正后金额超过当前欠款（会把账做成负 Δ）→ 拒绝。
        try {
            repo.correctCreditBill(billId = openingBillId, amountCents = 20_000, now = now)
            fail("不允许修正为超过欠款的金额")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过当前欠款"))
        }
        assertEquals(18_000, product(id).bills.single().bill.billAmountCents)

        // 还款后不能再直接改账单（保留还款与账单历史）。
        repo.recordCreditRepayment(id, cashId(), 1_000, occurredAt = now, now = now)
        p = product(id)
        assertEquals(17_500, p.debtCents)
        assertEquals(1_000, p.bills.single().bill.paidCents)
        assertEquals(17_000, p.bills.single().outstandingCents)
        try {
            repo.correctCreditBill(billId = openingBillId, amountCents = 17_000, now = now)
            fail("已有还款的账单不能直接修正")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已有还款"))
        }
        // 已还金额与欠款保持；Δ 仍为 500（期初少列部分）。
        assertEquals(500, product(id).deltaCents)
        ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(17_000, ov.openingDueCents)
    }

    // ------------------------------------------------------------------ 补录（只拆明细）

    @Test
    fun backfillAbsorbsUnexplainedFirstThenOpeningOnlyWhenNeededAndRejectsOverExplanation() = runBlocking {
        // 场景 A（lead 要求）：花呗欠款 285 = 期初本期应还 185 + 尚未解释的 100。
        // 补录 100 的其他明细：应吸收“未解释 100”，不得冲掉期初本期应还 185。
        val a = newProduct("花呗A", CreditProductType.HUABEI, 28_500)
        val openingA = repo.setMonthlyCreditRule(
            a, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        var pa = product(a)
        assertEquals(18_500, pa.obligationCents)
        assertEquals(10_000, pa.deltaCents)
        val auditBeforeA = db.auditDao().getRecent(500).size
        val previewA = repo.previewLegacyPlanBackfill(
            a, "其他明细", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 10_000,
            firstDueEpochDay = epoch(2027, 2, 22), now = now
        )
        assertTrue(previewA.allowed)
        assertEquals(10_000, previewA.absorbedUnknownCents)
        assertEquals(0, previewA.absorbedAggregateCents)
        assertEquals(0, previewA.absorbedOpeningCents)
        assertEquals(18_500, previewA.openingBeforeCents)
        assertEquals(18_500, previewA.openingAfterCents)
        assertEquals(28_500, previewA.debtBeforeCents)
        assertEquals(28_500, previewA.debtAfterCents)
        assertEquals(0, previewA.unbilledAfterCents)
        assertEquals(18_500, previewA.obligationBeforeCents)
        assertEquals(28_500, previewA.obligationAfterCents)
        assertEquals(10_000, previewA.deltaBeforeCents)
        assertEquals(0, previewA.deltaAfterCents)
        assertEquals(epoch(2027, 1, 10), previewA.nextDueBeforeEpochDay)
        assertEquals(epoch(2027, 1, 10), previewA.nextDueAfterEpochDay)
        assertEquals(18_500, previewA.nextDueBeforeCents)
        assertEquals(18_500, previewA.nextDueAfterCents)
        assertEquals(18_500, previewA.currentDueBeforeCents)
        assertEquals(18_500, previewA.currentDueAfterCents)
        // 预览无副作用：计划/审计/期初账单均未变化。
        assertEquals(0, db.creditPlanDao().getAll().size)
        assertEquals(auditBeforeA, db.auditDao().getRecent(500).size)
        assertEquals(18_500, db.creditBillDao().getById(openingA)!!.billAmountCents)

        val planA = repo.recordLegacyPlanDetailed(
            a, "其他明细", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 10_000,
            firstDueEpochDay = epoch(2027, 2, 22), now = now
        )
        pa = product(a)
        assertEquals(28_500, pa.debtCents)
        assertEquals(28_500, pa.obligationCents)
        assertEquals(0, pa.deltaCents)
        assertEquals(18_500, db.creditBillDao().getById(openingA)!!.billAmountCents)
        assertEquals(18_500, db.creditBillDao().getById(openingA)!!.billAmountCents)
        val noteA = db.creditPlanDao().getById(planA)!!.note
        assertEquals("10000", noteValue(noteA, "absorbedUnknown"))
        assertEquals("0", noteValue(noteA, "absorbedOpening"))
        assertEquals(epoch(2027, 2, 22), db.creditPeriodDao().getByPlan(planA).single().dueDate)

        // 场景 B：欠款 185 恰好等于期初应还 185，补录 100 属于拆分期初应还 → 冲减期初应还至 85，总额不变。
        val b = newProduct("花呗B", CreditProductType.HUABEI, 18_500)
        val openingB = repo.setMonthlyCreditRule(
            b, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        val previewB = repo.previewLegacyPlanBackfill(
            b, "已含在期初应还里的明细", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 10_000,
            firstDueEpochDay = epoch(2027, 2, 22), now = now
        )
        assertTrue(previewB.allowed)
        assertEquals(0, previewB.absorbedUnknownCents)
        assertEquals(0, previewB.absorbedAggregateCents)
        assertEquals(10_000, previewB.absorbedOpeningCents)
        assertEquals(18_500, previewB.openingBeforeCents)
        assertEquals(8_500, previewB.openingAfterCents)
        assertEquals(18_500, previewB.debtBeforeCents)
        assertEquals(18_500, previewB.debtAfterCents)
        assertEquals(18_500, previewB.obligationBeforeCents)
        assertEquals(18_500, previewB.obligationAfterCents)
        assertEquals(0, previewB.deltaBeforeCents)
        assertEquals(0, previewB.deltaAfterCents)
        assertEquals(18_500, previewB.currentDueBeforeCents)
        assertEquals(8_500, previewB.currentDueAfterCents)
        assertEquals(18_500, previewB.nextDueBeforeCents)
        assertEquals(8_500, previewB.nextDueAfterCents)
        val planB = repo.recordLegacyPlanDetailed(
            b, "已含在期初应还里的明细", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 10_000,
            firstDueEpochDay = epoch(2027, 2, 22), now = now
        )
        val pb = product(b)
        assertEquals(18_500, pb.debtCents)
        assertEquals(18_500, pb.obligationCents)
        assertEquals(0, pb.deltaCents)
        assertEquals(8_500, db.creditBillDao().getById(openingB)!!.billAmountCents)
        assertEquals(18_500 - 10_000, repo.monthlyCreditOverview(b, now)!!.currentDueCents)
        assertEquals("10000", noteValue(db.creditPlanDao().getById(planB)!!.note, "absorbedOpening"))
        assertEquals(epoch(2027, 2, 22), db.creditPeriodDao().getByPlan(planB).single().dueDate)

        // 场景 C：欠款 185 完全由期初应还解释，补录 200 超过可拆分范围 → 预览拒绝、执行拒绝、账不变。
        val c = newProduct("花呗C", CreditProductType.HUABEI, 18_500)
        val openingC = repo.setMonthlyCreditRule(
            c, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        val auditC = db.auditDao().getRecent(500).size
        val previewC = repo.previewLegacyPlanBackfill(
            c, "超额补录", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 20_000,
            firstDueEpochDay = epoch(2027, 2, 22), now = now
        )
        assertFalse(previewC.allowed)
        assertTrue(previewC.blockers.single().contains("超过可拆分的欠款解释"))
        assertEquals(18_500, previewC.openingAfterCents)
        assertEquals(0, previewC.unbilledAfterCents)
        try {
            repo.recordLegacyPlanDetailed(
                c, "超额补录", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 20_000,
                firstDueEpochDay = epoch(2027, 2, 22), now = now
            )
            fail("超过可拆分范围应拒绝，避免重复计入")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过可拆分的欠款解释"))
        }
        assertEquals(0, product(c).plans.size)
        assertEquals(18_500, db.creditBillDao().getById(openingC)!!.billAmountCents)
        assertEquals(auditC, db.auditDao().getRecent(500).size)
    }

    @Test
    fun backfillTwoItemsSplitsExistingDebtAndMatchesJdMonthlySchedule() = runBlocking {
        val id = newProduct("白条", CreditProductType.BAITIAO, 456_005)
        // 期初欠款 4560.05 尚未被解释；补录两件商品只拆明细。
        val camera = repo.recordLegacyPlanDetailed(
            id, "示例相机", totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        var p = product(id)
        assertEquals(456_005, p.debtCents)
        assertEquals(420_000, p.obligationCents)
        assertEquals(36_005, p.deltaCents)
        assertEquals(0, p.unbilledCents)
        val coat = repo.recordLegacyPlanDetailed(
            id, "示例外套", totalPeriods = 6, remainingPeriods = 6, totalDueCents = 36_005,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        p = product(id)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        // 不新增消费、不改现金。
        assertEquals(0, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name })
        assertEquals(100_000, credit().totals.cashCents)

        // 相机 21 期等额 200.00；示例外套 6 期首期尾差 60.05 + 5×60.00。
        val cameraPeriods = db.creditPeriodDao().getByPlan(camera)
        assertEquals(21, cameraPeriods.size)
        assertTrue(cameraPeriods.all { it.totalDueCents == 20_000L })
        assertEquals(epoch(2027, 1, 22), cameraPeriods.first().dueDate)
        assertEquals(epoch(2028, 9, 22), cameraPeriods.last().dueDate)
        val coatPeriods = db.creditPeriodDao().getByPlan(coat)
        assertEquals(6, coatPeriods.size)
        assertEquals(6_005, coatPeriods.first().totalDueCents)
        assertTrue(coatPeriods.drop(1).all { it.totalDueCents == 6_000L })
        assertEquals(36_005, coatPeriods.sumOf { it.totalDueCents })

        // 合并月度账单 = JD 21 个非零月份：1 月 260.05、2–6 月 260.00、7 月起 200.00。
        val monthly = monthlyRows(p)
        assertEquals(21, monthly.size)
        assertEquals("2027-01", monthly.first().periodKey)
        assertEquals(epoch(2027, 1, 22), monthly.first().dueEpochDay)
        assertEquals(26_005, monthly.first().amountCents)
        for (i in 1..5) assertEquals(26_000, monthly[i].amountCents)
        for (i in 6..20) assertEquals(20_000, monthly[i].amountCents)
        assertEquals(456_005, monthly.sumOf { it.amountCents })
        assertEquals("2028-09", monthly.last().periodKey)

        // 概览：12 月无需还款（nextDue=2027-01-22，当月已确认应还 0），1 月 22 日 260.05。
        val ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(0, ov.currentDueCents)
        assertEquals(0, p.qRawCents)
        assertEquals(epoch(2027, 1, 22), ov.nextDueEpochDay)
        assertEquals(26_005, ov.nextDueCents)
        assertEquals(epoch(2027, 1, 22), ov.expectedDueEpochDay)
        assertTrue(ov.predicted.isEmpty())

        // 只读 helper：剩余 21/24、首期尾差、已还进度。
        val overviews = repo.installmentPlansOverview(id, now).associateBy { it.planId }
        val cam = overviews[camera]!!
        assertEquals(24, cam.originalPeriods)
        assertEquals(21, cam.remainingPeriods)
        assertEquals(3, cam.historicalPeriods)
        assertEquals(420_000, cam.totalDueCents)
        assertEquals(420_000, cam.outstandingCents)
        assertEquals(0, cam.paidCents)
        assertEquals(epoch(2027, 1, 22), cam.nextDueEpochDay)
        assertEquals(20_000, cam.nextDueCents)
        assertFalse(cam.needsReview)
        val co = overviews[coat]!!
        assertEquals(6, co.originalPeriods)
        assertEquals(6, co.remainingPeriods)
        assertEquals(0, co.historicalPeriods)
        assertEquals(6_005, co.nextDueCents)

        // 重复补录（没有可拆分空间）→ 拒绝，不重复计入。
        try {
            repo.recordLegacyPlanDetailed(
                id, "重复相机", totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
                firstDueEpochDay = epoch(2027, 1, 22), now = now
            )
            fail("欠款已被明细完全解释后不应允许再次补录")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过可拆分的欠款解释"))
        }
        assertEquals(456_005, product(id).obligationCents)
    }

    // ------------------------------------------------------------------ 月度排期导入

    @Test
    fun importMergeDedupeIdempotentAndPreviewReadOnly() = runBlocking {
        val id = newProduct("白条", CreditProductType.BAITIAO, 456_005)
        val auditBefore = db.auditDao().getRecent(500).size
        val rows = jdRows()
        // 预览：只读，不写计划/审计/meta，也不改变欠款与 Δ。
        val preview = repo.previewCreditScheduleImport(id, 456_005, rows, "账单月度排期", 22, now = now)
        assertTrue(preview.allowed)
        assertFalse(preview.conflict)
        assertFalse(preview.duplicate)
        assertEquals(21, preview.importMonths)
        assertEquals(456_005, preview.scheduleCents)
        assertEquals(0, preview.unsplitCents)
        assertEquals(456_005, preview.debtBeforeCents)
        assertEquals(456_005, preview.debtAfterCents)
        assertEquals(0, preview.obligationBeforeCents)
        assertEquals(456_005, preview.obligationAfterCents)
        assertEquals(456_005, preview.deltaBeforeCents)
        assertEquals(0, preview.deltaAfterCents)
        assertEquals(0, preview.currentDueBeforeCents)
        assertEquals(0, preview.currentDueAfterCents)
        // 预览时 nextDueBefore 来自 predicted（规则 UNSET → 为空），故为 null；after 为 2027-01-22。
        assertNull(preview.nextDueBeforeEpochDay)
        assertEquals(epoch(2027, 1, 22), preview.nextDueAfterEpochDay)
        assertEquals(26_005, preview.nextDueAfterCents)
        assertEquals(21, preview.monthlyAfter.size)
        assertEquals(26_005, preview.monthlyAfter.first().amountCents)
        assertEquals(0, db.creditPlanDao().getAll().size)
        assertEquals(auditBefore, db.auditDao().getRecent(500).size)
        assertTrue(db.appMetaDao().getAll().none { it.key.startsWith("m6_schedule_import:") })
        assertTrue(db.creditAllocationDao().getAll().isEmpty())

        // 带重复月份的输入：按年月合并去重后仍为 21 个非零月份。
        val dupRows = rows.filter { it.periodKey != "2027-01" } +
            listOf(ScheduleImportRow("2027-01", 10_000), ScheduleImportRow("2027-01", 16_005), ScheduleImportRow("2027-12", 0))
        val result = repo.importCreditSchedule(id, 456_005, dupRows, "账单月度排期", 22, now = now)
        assertFalse(result.duplicate)
        assertFalse(result.conflict)
        assertEquals(21, result.importedMonths)
        assertEquals(456_005, result.scheduleCents)
        assertEquals(0, result.unsplitCents)
        assertNotNull(result.planId)
        assertEquals(null, result.replacedPlanId)
        assertEquals(0, result.absorbedOpeningCents)

        var p = product(id)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.qRawCents) // 2027-01-22 不在 30 天窗口内 → 12 月/当月应还 0
        assertEquals(1, p.plans.size)
        val plan = p.plans.single()
        assertTrue(plan.plan.legacy)
        assertNull(plan.plan.purchaseTxId)
        assertTrue(plan.plan.note.contains("M6_AGGREGATE=1"))
        assertTrue(plan.plan.note.contains("M6_SCHEDULE_HASH="))
        assertEquals(21, plan.plan.totalPeriods)
        assertEquals(21, plan.periods.size)
        assertEquals("2027-01", monthlyRows(p).first().periodKey)
        assertEquals(26_005, monthlyRows(p).first().amountCents)
        assertEquals("2028-09", monthlyRows(p).last().periodKey)
        val ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(0, ov.currentDueCents)
        assertEquals(epoch(2027, 1, 22), ov.nextDueEpochDay)
        assertEquals(26_005, ov.nextDueCents)
        assertEquals(0, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name })
        assertEquals(100_000, credit().totals.cashCents)

        // 重复导入同一张图：零新增（不增计划/期次/审计，欠款与 Δ 不变）。
        val auditAfterFirst = db.auditDao().getRecent(500).size
        val periodsAfterFirst = db.creditPeriodDao().getAll().size
        val again = repo.importCreditSchedule(id, 456_005, rows, "账单月度排期", 22, now = now)
        assertTrue(again.duplicate)
        assertEquals(0, again.importedMonths)
        assertEquals(result.planId, again.planId)
        assertFalse(again.conflict)
        assertEquals(auditAfterFirst, db.auditDao().getRecent(500).size)
        assertEquals(periodsAfterFirst, db.creditPeriodDao().getAll().size)
        assertEquals(456_005, product(id).obligationCents)
        assertEquals(0, product(id).deltaCents)

        // 重复导入的预览也应是“已存在”，且不写库。
        val dupPreview = repo.previewCreditScheduleImport(id, 456_005, rows, "账单月度排期", 22, now = now)
        assertTrue(dupPreview.duplicate)
        assertTrue(dupPreview.allowed)
        assertEquals(result.planId, dupPreview.existingPlanId)
        assertEquals(0, dupPreview.importMonths)
        assertEquals(456_005, dupPreview.obligationBeforeCents)
        assertEquals(456_005, dupPreview.obligationAfterCents)
        assertEquals(0, dupPreview.deltaAfterCents)
        assertEquals(auditAfterFirst, db.auditDao().getRecent(500).size)

        // 月份合计超过总待还 → 参数错误（转人工）。
        try {
            repo.importCreditSchedule(id, 400_000, rows, "账单月度排期", 22, now = now)
            fail("月份合计超过总待还应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超过总待还"))
        }
    }

    @Test
    fun importReplacesOpeningAndUndoRestoresIt() = runBlocking {
        val id = newProduct("花呗", CreditProductType.HUABEI, 18_500)
        val openingId = repo.setMonthlyCreditRule(
            id, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        // rows 合计 150，total=185 → 未拆 35 留在期初应还；期初 185 被排期冲减 150 → 35。
        val rows = listOf(ScheduleImportRow("2027-02", 10_000), ScheduleImportRow("2027-03", 5_000))
        val preview = repo.previewCreditScheduleImport(id, 18_500, rows, "花呗排期", 10, now = now)
        assertTrue(preview.allowed)
        assertEquals(15_000, preview.absorbedOpeningCents)
        assertEquals(15_000, preview.scheduleCents)
        assertEquals(3_500, preview.unsplitCents)
        assertEquals(18_500, preview.openingBeforeCents)
        assertEquals(3_500, preview.openingAfterCents)
        assertEquals(18_500, preview.debtAfterCents)
        assertEquals(18_500, preview.obligationAfterCents)
        assertEquals(0, preview.deltaAfterCents)
        assertEquals(2, preview.importMonths)
        assertEquals(18_500, db.creditBillDao().getById(openingId)!!.billAmountCents)

        val result = repo.importCreditSchedule(id, 18_500, rows, "花呗排期", 10, now = now)
        assertFalse(result.duplicate)
        assertFalse(result.conflict)
        assertEquals(2, result.importedMonths)
        assertEquals(15_000, result.absorbedOpeningCents)
        assertEquals(3_500, result.unsplitCents)
        assertEquals(3_500, db.creditBillDao().getById(openingId)!!.billAmountCents)
        val p = product(id)
        assertEquals(18_500, p.debtCents)
        assertEquals(18_500, p.obligationCents) // 3500 期初 + 15000 排期
        assertEquals(0, p.deltaCents)
        assertEquals(3_500, p.qRawCents) // 30 天窗口内只有 1/10 的期初 35；2/10、3/10 排期在窗口外
        val ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(3_500, ov.currentDueCents)
        assertEquals(3_500, ov.openingDueCents)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertEquals(3_500, ov.nextDueCents) // 1 月 10 日仅剩期初 35；排期在 2、3 月
        val monthly = monthlyRows(p)
        assertEquals(listOf("2027-01", "2027-02", "2027-03"), monthly.map { it.periodKey })
        assertEquals(listOf(3_500L, 10_000L, 5_000L), monthly.map { it.amountCents })

        // 撤销导入：作废聚合计划、恢复期初应还 185、清 hash、保留审计；Δ 保持 0。
        val importPlanId = result.planId!!
        repo.undoImportedSchedule(importPlanId, now = now)
        assertEquals(InstallmentPlanStatus.VOIDED.name, db.creditPlanDao().getById(importPlanId)!!.status)
        assertEquals(18_500, db.creditBillDao().getById(openingId)!!.billAmountCents)
        assertEquals(CreditBillStatus.OPEN.name, db.creditBillDao().getById(openingId)!!.status)
        val afterUndo = product(id)
        assertEquals(0, afterUndo.deltaCents)
        assertEquals(18_500, afterUndo.obligationCents)
        assertEquals(0, afterUndo.plans.count { !it.voided })
        assertTrue(db.appMetaDao().getAll().filter { it.key.startsWith("m6_schedule_import:") }
            .all { it.value == "0" })
        // 撤销后相同排期可重新导入（hash 已清除）。
        val reimport = repo.importCreditSchedule(id, 18_500, rows, "花呗排期", 10, now = now)
        assertFalse(reimport.duplicate)
        assertFalse(reimport.conflict)
        assertEquals(15_000, reimport.absorbedOpeningCents)
        assertEquals(3_500, db.creditBillDao().getById(openingId)!!.billAmountCents)
        assertEquals(18_500, product(id).obligationCents)
        assertEquals(0, product(id).deltaCents)
    }

    @Test
    fun importThenBackfillAbsorbsAggregateKeepsIdempotencyAndUndoShell() = runBlocking {
        val id = newProduct("白条", CreditProductType.BAITIAO, 456_005)
        val imported = repo.importCreditSchedule(id, 456_005, jdRows(), "账单月度排期", 22, now = now)
        assertFalse(imported.duplicate)
        val importPlanId = imported.planId!!
        assertEquals(456_005, product(id).obligationCents)
        assertEquals(0, product(id).deltaCents)

        // 补录两件商品：依次吸收已导入的聚合排期（只拆明细），不重复计义务。
        val camera = repo.recordLegacyPlanDetailed(
            id, "示例相机", totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        var p = product(id)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        val aggAfterCamera = product(id).plans.first { it.plan.id == importPlanId }
        assertEquals(36_005, aggAfterCamera.outstandingCents) // 聚合排期被冲减到只剩 360.05
        val coat = repo.recordLegacyPlanDetailed(
            id, "示例外套", totalPeriods = 6, remainingPeriods = 6, totalDueCents = 36_005,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        p = product(id)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        // 聚合排期被吸收为 0 元 ACTIVE 壳（保留用于重复导入判重与撤销），不重复计义务。
        val shell = product(id).plans.first { it.plan.id == importPlanId }
        assertFalse(shell.voided)
        assertEquals(0, shell.outstandingCents)
        assertEquals(0, shell.plan.totalDueCents)
        assertTrue(shell.plan.note.contains("M6_ABSORBED_BY_BACKFILL=1"))
        assertEquals(2, repo.installmentPlansOverview(id, now).size)
        // 合月账单仍为 JD 21 期，无重复。
        val monthly = monthlyRows(p)
        assertEquals(21, monthly.size)
        assertEquals(26_005, monthly.first().amountCents)
        assertEquals(456_005, monthly.sumOf { it.amountCents })
        // 无新增消费、现金不变。
        assertEquals(0, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name })
        assertEquals(100_000, credit().totals.cashCents)

        // 再次导入同一张图：hash 已持久记录 → duplicate=true，零新增。
        val auditBefore = db.auditDao().getRecent(500).size
        val again = repo.importCreditSchedule(id, 456_005, jdRows(), "账单月度排期", 22, now = now)
        assertTrue(again.duplicate)
        assertEquals(0, again.importedMonths)
        assertEquals(importPlanId, again.planId)
        assertEquals(auditBefore, db.auditDao().getRecent(500).size)
        assertEquals(456_005, product(id).obligationCents)
        assertEquals(0, product(id).deltaCents)

        // 撤销一次导入：0 元壳作废、hash 清除；两件补录明细保留，Δ 仍 0。
        repo.undoImportedSchedule(importPlanId, now = now)
        p = product(id)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertTrue(p.plans.first { it.plan.id == importPlanId }.voided)
        assertEquals(2, repo.installmentPlansOverview(id, now).size)
        assertEquals(2, p.plans.count { !it.voided })
        val ov = repo.monthlyCreditOverview(id, now)!!
        assertEquals(0, ov.currentDueCents)
        assertEquals(epoch(2027, 1, 22), ov.nextDueEpochDay)
        assertEquals(26_005, ov.nextDueCents)

        // 撤销后再导入同图：hash 已清；两件补录明细已与导入逐月一致 → 全 MATCHED、零写入（不叠加、不冲突、无聚合行）。
        val auditBeforeReimport = db.auditDao().getRecent(500).size
        val reimport = repo.importCreditSchedule(id, 456_005, jdRows(), "账单月度排期", 22, now = now)
        assertFalse(reimport.conflict)
        assertFalse(reimport.duplicate)
        assertEquals(0, reimport.importedMonths)
        assertEquals(21, reimport.matchedMonths)
        assertTrue(reimport.noWrite)
        assertNull(reimport.planId)
        assertEquals(auditBeforeReimport, db.auditDao().getRecent(500).size)
        assertEquals(456_005, product(id).obligationCents)
        assertEquals(0, product(id).deltaCents)
        assertEquals(2, repo.installmentPlansOverview(id, now).size)
        val reimportPreview = repo.previewCreditScheduleImport(id, 456_005, jdRows(), "账单月度排期", 22, now = now)
        assertFalse(reimportPreview.conflict)
        assertTrue(reimportPreview.allowed)
        assertTrue(reimportPreview.noWrite)
        assertEquals(21, reimportPreview.matchedMonths)
        assertEquals(0, reimportPreview.importMonths)
        assertEquals(456_005, reimportPreview.obligationBeforeCents)
        assertEquals(456_005, reimportPreview.obligationAfterCents)
        assertEquals(0, reimportPreview.deltaAfterCents)
    }

    @Test
    fun undoAfterBackfillRestoresOnlyUnabsorbedOpeningAndKeepsDeltaZero() = runBlocking {
        // 场景 A：期初 185 被导入 150 冲减为 35；补录 150 完全吸收聚合（0 元壳）；
        // 撤销导入：期初保持 35，补录明细 150 保留，合计仍 185，Δ=0（不重复恢复已由明细解释的期初）。
        val a = newProduct("花呗A", CreditProductType.HUABEI, 18_500)
        val openingA = repo.setMonthlyCreditRule(
            a, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        val rowsA = listOf(ScheduleImportRow("2027-02", 10_000), ScheduleImportRow("2027-03", 5_000))
        val impA = repo.importCreditSchedule(a, 18_500, rowsA, "花呗排期", 10, now = now)
        assertEquals(15_000, impA.absorbedOpeningCents)
        assertEquals(3_500, db.creditBillDao().getById(openingA)!!.billAmountCents)
        val itemA = repo.recordLegacyPlanDetailed(
            a, "补录明细", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 15_000,
            firstDueEpochDay = epoch(2027, 2, 10), now = now
        )
        var p = product(a)
        assertEquals(18_500, p.debtCents)
        assertEquals(18_500, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(3_500, db.creditBillDao().getById(openingA)!!.billAmountCents) // 期初仍为 35
        val shellA = p.plans.first { it.plan.id == impA.planId!! }
        assertEquals(0, shellA.outstandingCents)
        assertTrue(shellA.plan.note.contains("M6_ABSORBED_BY_BACKFILL=1"))

        repo.undoImportedSchedule(impA.planId!!, now = now)
        p = product(a)
        assertEquals(18_500, p.debtCents)
        assertEquals(18_500, p.obligationCents) // 期初 3500 + 补录 15000
        assertEquals(0, p.deltaCents)
        assertEquals(3_500, db.creditBillDao().getById(openingA)!!.billAmountCents)
        assertEquals(CreditBillStatus.OPEN.name, db.creditBillDao().getById(openingA)!!.status)
        assertEquals(InstallmentPlanStatus.ACTIVE.name, db.creditPlanDao().getById(itemA)!!.status)
        assertTrue(p.plans.first { it.plan.id == impA.planId!! }.voided)
        assertTrue(db.appMetaDao().getAll().filter { it.key.startsWith("m6_schedule_import:") }.all { it.value == "0" })
        // 再导入同图：明细 150 + 期初 35 已解释；room=期初剩余 35 < 150 → conflict，不重复叠加。
        val conflict = repo.importCreditSchedule(a, 18_500, rowsA, "花呗排期", 10, now = now)
        assertTrue(conflict.conflict)
        assertFalse(conflict.duplicate)
        assertEquals(18_500, product(a).obligationCents)
        assertEquals(0, product(a).deltaCents)

        // 场景 B：期初 185 被导入 150 冲减为 35；部分补录 60 吸收聚合（聚合剩 90，期次 2027-02 余 90）；
        // 撤销导入恢复 min(150, 90)=90 → 期初 125，明细 60，合计 185，Δ=0。
        val b = newProduct("花呗B", CreditProductType.HUABEI, 18_500)
        val openingB = repo.setMonthlyCreditRule(
            b, CreditRepaymentRule.NATURAL_MONTH, null, 10, 18_500, epoch(2027, 1, 10), now
        )!!
        val impB = repo.importCreditSchedule(b, 18_500, rowsA, "花呗排期", 10, now = now)
        assertEquals(3_500, db.creditBillDao().getById(openingB)!!.billAmountCents)
        repo.recordLegacyPlanDetailed(
            b, "部分补录", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 6_000,
            firstDueEpochDay = epoch(2027, 2, 10), now = now
        )
        p = product(b)
        assertEquals(18_500, p.debtCents)
        assertEquals(18_500, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(9_000, p.plans.first { it.plan.id == impB.planId!! }.outstandingCents)

        repo.undoImportedSchedule(impB.planId!!, now = now)
        p = product(b)
        assertEquals(18_500, p.debtCents)
        assertEquals(18_500, p.obligationCents) // 期初 3500+9000=12500 + 明细 6000
        assertEquals(0, p.deltaCents)
        assertEquals(12_500, db.creditBillDao().getById(openingB)!!.billAmountCents)
        assertEquals(CreditBillStatus.OPEN.name, db.creditBillDao().getById(openingB)!!.status)
        assertTrue(p.plans.none { it.plan.id == impB.planId && !it.voided })
        assertEquals(6_000, db.creditPlanDao().getByAccount(b).filter {
            it.status == InstallmentPlanStatus.ACTIVE.name && !it.note.contains("M6_AGGREGATE=1")
        }.sumOf { it.totalDueCents })
    }

    private suspend fun payPeriod(id: Long, period: Long, amount: Long) =
        repo.recordCreditRepayment(id,cashId(),amount,occurredAt=now,now=now,
            allocations=listOf(RepaymentAllocationRequest(periodId=period,
                kind=RepaymentAllocationKind.PERIOD,amountCents=amount)))

    @Test fun m8115PartialPaymentAndReversalOnlyChangeOutstandingOnce() = runBlocking {
        val id = exampleAccount()
        val base = exampleDetail()
        val before = repo.previewDetail(id,base)
        val payment = payPeriod(id,before.period,3000)
        assertTrue(runCatching { repo.confirmDetail(before) }.isFailure)
        val review = repo.previewDetail(id,base)
        assertEquals(3000L,review.paid)
        assertEquals(16000L,review.outstanding)
        val cash = repo.dashboard.value.budget?.cashCents
        val txs = db.transactionDao().getAll()
        val periods = db.creditPeriodDao().getAll()
        repo.confirmDetail(review)
        repo.refresh(now)
        assertEquals(28000L,product(id).debtCents)
        assertEquals(cash,repo.dashboard.value.budget?.cashCents)
        assertEquals(txs,db.transactionDao().getAll())
        assertEquals(periods,db.creditPeriodDao().getAll())
        repo.reverseRepayment(payment,"合成还款撤销",now)
        assertEquals(19000L,repo.savedDetails(null).single().second!!.outstanding)
    }

    @Test fun m8115RefundAndPaidRowsRequireDistinctActiveEvidence() = runBlocking {
        val id = exampleAccount()
        val d = exampleDetail()
        val period = repo.previewDetail(id,d).period
        // 已结清的另一笔消费发生退款，按已有流程把退款信用分配到本期。
        val purchase = repo.recordCreditExpenseWithPlan(id,2000,totalPeriods=1,
            firstDueEpochDay=today,occurredAt=now,now=now)
        val target = db.creditPlanDao().getByPurchaseTx(purchase)!!
        payPeriod(id,db.creditPeriodDao().getByPlan(target.id).single().id,2000)
        val payment = payPeriod(id,period,3000)
        val refund = repo.recordCreditRefund(purchase,1000,occurredAt=now,now=now)
        val credit = db.creditAdjustmentDao().getActive().single { it.refundTxId == refund }
        val row = DetailRow(day,"退款到账",1000,credit=DetailCredit.REFUND)
        val sheet = d.copy(total=15000,rows=d.rows+row+DetailRow(day,"已还款",3000,credit=DetailCredit.PAYMENT))
        assertTrue(runCatching { repo.previewDetail(id,sheet) }.isFailure)
        repo.reallocateRefundCredit(credit.id,targetPeriodId=period,now=now)
        val check = repo.previewDetail(id,sheet)
        assertEquals(1000L,check.refunded)
        assertEquals(3000L,check.paid)
        assertEquals(15000L,check.outstanding)
        assertTrue(check.evidence.any { "原消费 #$purchase" in it })
        assertTrue(runCatching { repo.previewDetail(id,sheet.copy(total=14000,rows=sheet.rows+row)) }.isFailure)
        val debt = product(id).debtCents
        val budget = repo.dashboard.value.budget
        val adjustments = db.creditAdjustmentDao().getActive()
        val link = repo.confirmDetail(check)
        assertEquals(sheet,MonertiaRepository(db,zone).savedDetails(null).single().second!!.draft)
        repo.refresh(now)
        assertEquals(debt,product(id).debtCents)
        assertEquals(budget?.planCents,repo.dashboard.value.budget?.planCents)
        assertEquals(adjustments,db.creditAdjustmentDao().getActive())
        repo.reverseCreditRefund(refund,now=now)
        assertNull(repo.savedDetails(null).single().second)
        repo.removeDetail(link)
        assertEquals(16000L,repo.previewDetail(id,d).outstanding)
        repo.reverseRepayment(payment,"合成撤销",now)
        assertEquals(19000L,repo.previewDetail(id,d).outstanding)
    }

    private fun exampleDetail() = MonthlyDetail(LocalDate.of(2027,1,8),19000,listOf(
        DetailRow(day,"合成商店",4500),DetailRow(day,"合成商店",4500),
        DetailRow(null,"服务",2000,1,3), DetailRow(null,"配件",8000,1,2)
    ))

    private suspend fun exampleAccount(): Long {
        val id = newProduct("测试月表",CreditProductType.HUABEI,31000)
        repo.importCreditSchedule(id,31000,listOf(ScheduleImportRow("2027-01",19000),
            ScheduleImportRow("2027-02",10000),ScheduleImportRow("2027-03",2000)),"合成",8,now=now)
        return id
    }

    @Test fun m8114DetailBeforeTableAndPartsPreservesAllBalances() = runBlocking {
        val draft = exampleDetail()
        repo.holdDetail(draft)
        assertTrue(runCatching { repo.holdDetail(draft) }.isFailure)
        val id = exampleAccount()
        val reopened = MonertiaRepository(db,zone)
        assertEquals(draft,reopened.savedDetails(null).single().first.draft)
        val before = product(id)
        val periods = db.creditPeriodDao().getAll()
        val txs = db.transactionDao().getAll()
        val budget = repo.dashboard.value.budget
        val a = samplePart("服务",2000,3)
        val old = repo.previewInstallment(id,a)
        val review = reopened.previewDetail(id,draft)
        val link = reopened.confirmDetail(review)
        assertTrue(runCatching { repo.confirmDetail(review) }.isFailure)
        assertTrue(runCatching { repo.linkInstallment(old,a.title) }.isFailure)
        assertTrue(runCatching { repo.previewInstallment(id,samplePart("错误期数",2000,2)) }.isFailure)
        val check = repo.previewInstallment(id,a)
        assertEquals(listOf(0L,8000L,0L),check.residual)
        val part = repo.linkInstallment(check,a.title)
        val b = samplePart("配件",8000,2)
        repo.linkInstallment(repo.previewInstallment(id,b),b.title)
        val result = reopened.savedDetails(null).single()
        assertEquals(link,result.first)
        assertEquals(2,result.second!!.evidence.count { "分期候选" in it })
        repo.unlinkInstallment(part)
        assertEquals(1,reopened.savedDetails(link.plan).single().second!!.evidence.count { "待补" in it })
        repo.removeDetail(link)
        assertEquals(1,repo.savedInstallments().size)
        assertEquals(9000L,repo.previewInstallment(id,a).residual.first())
        repo.refresh(now)
        assertEquals(before.debtCents,product(id).debtCents)
        assertEquals(before.obligationCents,product(id).obligationCents)
        assertEquals(budget?.cashCents,repo.dashboard.value.budget?.cashCents)
        assertEquals(budget?.planCents,repo.dashboard.value.budget?.planCents)
        assertEquals(periods,db.creditPeriodDao().getAll())
        assertEquals(txs,db.transactionDao().getAll())
    }

    @Test fun m8114RechecksExistingTransactionsAndPartChanges() = runBlocking {
        val id = exampleAccount()
        val draft = exampleDetail()
        val old = repo.previewDetail(id,draft)
        repo.addManualExpense(4500,cashId(),now,"合成商店")
        assertTrue(runCatching { repo.confirmDetail(old) }.isFailure)
        val recent = repo.previewDetail(id,draft)
        assertEquals(2,recent.evidence.count { "流水" in it })
        val a = samplePart("服务",2000,3)
        repo.linkInstallment(repo.previewInstallment(id,a),a.title)
        assertTrue(runCatching { repo.confirmDetail(recent) }.isFailure)
        val bad = draft.copy(rows=draft.rows.map { if (it.index == 1) it.copy(index=2) else it })
        assertTrue(runCatching { repo.previewDetail(id,bad) }.isFailure)
        val txs = db.transactionDao().getAll()
        val link = repo.confirmDetail(repo.previewDetail(id,draft))
        assertEquals(txs,db.transactionDao().getAll())
        repo.removeDetail(link)
        repo.confirmDetail(repo.previewDetail(id,draft))
        assertTrue(runCatching { repo.removeDetail(link) }.isFailure)
        repo.undoImportedSchedule(link.plan,now=now)
        assertNull(repo.savedDetails(null).single().second)
    }

    @Test fun m8114EqualInstallmentSlotsStayAmbiguousAndCannotBeOverfilled() = runBlocking {
        val id = exampleAccount()
        val a = samplePart("合成甲",2000,3)
        val shorter = samplePart("合成甲",2000,2)
        val sheet = exampleDetail().copy(rows=listOf(DetailRow(day,"合成消费",15000),
            DetailRow(null,"商品甲",2000,1,2),DetailRow(null,"商品乙",2000,1,2)))
        repo.confirmDetail(repo.previewDetail(id,sheet))
        assertTrue(runCatching { repo.previewInstallment(id,a) }.isFailure)
        repo.linkInstallment(repo.previewInstallment(id,shorter),shorter.title)
        val second = shorter.copy(origin="2026-12-01 10:30:00")
        repo.linkInstallment(repo.previewInstallment(id,second),"合成乙")
        assertTrue(runCatching {
            repo.previewInstallment(id,shorter.copy(origin="2026-12-01 11:00:00"))
        }.isFailure)
        assertEquals(2,repo.savedDetails(null).single().second!!.evidence.count { "商品待核对" in it })
    }

    @Test fun m8114AlreadyPaidTermsAreNotCountedAgain() = runBlocking {
        val id = exampleAccount()
        val first = samplePart("测试分期",2000,3)
        val rows = listOf(PartRow(1,day.withDayOfMonth(8),2100,0,true)) +
            first.rows.map { it.copy(index=it.index+1) }
        val contract = first.copy(rows=rows,principal=8100)
        repo.linkInstallment(repo.previewInstallment(id,contract),contract.title)
        val d = exampleDetail()
        val sheet = d.copy(rows=d.rows.map { if (it.count == 3) it.copy(index=2,count=4) else it })
        val review = repo.previewDetail(id,sheet)
        assertTrue(review.evidence[2].contains("测试分期"))
        repo.confirmDetail(review)
        assertEquals(6000L,repo.savedInstallments().single().link.parts.sumOf { it.amount })
        assertEquals(31000L,product(id).debtCents)
    }

    @Test fun m8114RejectsMismatchedAmountDayAndPlatform() = runBlocking {
        val id = exampleAccount()
        val draft = exampleDetail()
        val other = newProduct("其他",CreditProductType.MEITUAN,19000)
        assertTrue(runCatching { repo.previewDetail(other,draft) }.isFailure)
        assertTrue(runCatching { repo.previewDetail(id,draft.copy(due=draft.due.plusDays(1))) }.isFailure)
        assertTrue(runCatching { repo.previewDetail(id,draft.copy(total=14500,rows=draft.rows.drop(1))) }.isFailure)
        assertTrue(repo.detailLinks().isEmpty())
    }

    private fun samplePart(title: String, amount: Long, months: Int) = PartDraft(
        false, title, List(months) { PartRow(it+1,LocalDate.of(2027,it+1,8),amount,0,false) },
        amount*months,0,null,"2026-12-01 10:00:00"
    )

    @Test fun m8113SplitMonthsPreservesLedgerAndSupportsUndo() = runBlocking {
        val id = newProduct("测试月表",CreditProductType.HUABEI,31000)
        val schedule = listOf(ScheduleImportRow("2027-01",19000),ScheduleImportRow("2027-02",10000),
            ScheduleImportRow("2027-03",2000))
        val result = repo.importCreditSchedule(id,31000,schedule,"测试",8,now=now)
        val before = product(id)
        val budget = repo.dashboard.value.budget
        val periods = db.creditPeriodDao().getAll()
        val txs = db.transactionDao().getAll()
        val a = samplePart("服务",2000,3)
        val b = samplePart("配件",8000,2)
        val old = repo.previewInstallment(id,b)
        val first = repo.linkInstallment(repo.previewInstallment(id,a),a.title)
        assertTrue(runCatching { repo.linkInstallment(old,b.title) }.isFailure)
        val refreshed = repo.previewInstallment(id,b)
        assertEquals(listOf(9000L,0L),refreshed.residual)
        repo.linkInstallment(refreshed,b.title)
        val reopened = MonertiaRepository(db,zone)
        assertEquals(2,reopened.savedInstallments().size)
        assertTrue(reopened.savedInstallments().none { it.stale })
        assertTrue(runCatching { reopened.previewInstallment(id,a.copy(title="改名")) }.isFailure)
        assertTrue(runCatching { reopened.previewInstallment(id,samplePart("超额",100,2)) }.isFailure)
        repo.refresh(now)
        assertEquals(before.debtCents,product(id).debtCents)
        assertEquals(before.obligationCents,product(id).obligationCents)
        assertEquals(budget?.cashCents,repo.dashboard.value.budget?.cashCents)
        assertEquals(budget?.planCents,repo.dashboard.value.budget?.planCents)
        assertEquals(periods,db.creditPeriodDao().getAll())
        assertEquals(txs,db.transactionDao().getAll())
        reopened.unlinkInstallment(first)
        assertEquals(1,repo.savedInstallments().size)
        assertEquals(listOf(9000L,0L,0L),repo.previewInstallment(id,a).residual)
        repo.undoImportedSchedule(result.planId,now=now)
        assertTrue(repo.savedInstallments().single().stale)
    }

    @Test fun m8113MissingOrWrongDueDayCannotLink() = runBlocking {
        val id = newProduct("测试", CreditProductType.MEITUAN, 9500)
        val draft = samplePart("历史账单",5000,1).copy(bill=true)
        assertTrue(runCatching { repo.previewInstallment(id,draft) }.isFailure)
        repo.importCreditSchedule(id,9500,listOf(ScheduleImportRow("2027-01",9500)),"测试",3,now=now)
        assertTrue(runCatching { repo.previewInstallment(id,draft) }.isFailure)
        val fixed = draft.copy(rows=listOf(draft.rows.first().copy(day=LocalDate.of(2027,1,3))))
        val preview = repo.previewInstallment(id,fixed)
        assertEquals(listOf(4500L),preview.residual)
        val link = repo.linkInstallment(preview,"账单")
        assertTrue(runCatching { repo.linkInstallment(preview,"重复") }.isFailure)
        repo.unlinkInstallment(link)
        repo.linkInstallment(preview,"重新关联")
        assertTrue(runCatching { repo.unlinkInstallment(link) }.isFailure)
        assertEquals(1,repo.savedInstallments().size)
    }
}
