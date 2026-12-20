package com.monertia.app.ui.m5

import com.monertia.app.data.CreditCorrectionAction
import com.monertia.app.data.CreditCorrectionPreview
import com.monertia.app.data.CreditCorrectionRef
import com.monertia.app.data.PendingView
import com.monertia.app.ui.m5.screens.*
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.credit.MonthlyScheduleItem
import com.monertia.core.model.*
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * M6 信用/月付/分期界面纯逻辑测试：展示映射、规则示例、账单聚合、补录/逐月校验、旧计划排期等。
 * 全部使用合成账本（不硬编码真实用户账单/商户），金额为分。
 */
class M6CreditLogicTest {

    private fun d(y: Int, month: Int, day: Int): Long = LocalDate.of(y, month, day).toEpochDay()
    private val today = d(2026, 12, 16)

    // ------------------------------------------------------------ builders

    private fun mkPeriod(
        id: Long,
        planId: Long,
        index: Int,
        due: Long,
        amount: Long,
        paid: Long = 0L,
        overdue: Boolean = false,
        included: Boolean = false,
        status: InstallmentPeriodStatus = InstallmentPeriodStatus.PENDING
    ): CreditPeriodState = CreditPeriodState(
        period = CreditInstallmentPeriod(
            id = id, planId = planId, creditAccountId = 1L, periodIndex = index, dueDate = due,
            totalDueCents = amount, paidCents = paid,
            includedInBillId = if (included) 900L + id else null, status = status
        ),
        planTitle = "",
        effectiveDueCents = amount,
        paidCents = paid,
        outstandingCents = if (status == InstallmentPeriodStatus.VOIDED || included) 0L else (amount - paid).coerceAtLeast(0L),
        overdue = overdue,
        inWindow = false,
        includedInBill = included,
        activeRefundAdjustmentsCents = 0L
    )

    private fun planState(
        planId: Long,
        title: String,
        periods: List<CreditPeriodState>,
        legacy: Boolean = true,
        note: String = "",
        purchaseTxId: Long? = null,
        totalPeriods: Int = periods.size,
        startEpochDay: Long = 0L,
        status: InstallmentPlanStatus = InstallmentPlanStatus.ACTIVE
    ): CreditPlanState {
        val titled = periods.map { it.copy(planTitle = title) }
        val total = titled.sumOf { it.effectiveDueCents }
        return CreditPlanState(
            plan = CreditInstallmentPlan(
                id = planId, creditAccountId = 1L, purchaseTxId = purchaseTxId, title = title,
                principalCents = total, feeTotalCents = 0L, prepaidAppliedCents = 0L,
                totalDueCents = total, totalPeriods = totalPeriods, startEpochDay = startEpochDay,
                legacy = legacy, status = status, note = note
            ),
            periods = titled,
            grossCents = total,
            effectiveTotalDueCents = total,
            paidCents = titled.sumOf { it.paidCents },
            outstandingCents = titled.sumOf { it.outstandingCents },
            activeRefundAdjustmentsCents = 0L,
            activeFeeLinksCents = 0L,
            activeFeeLinkTxIds = emptyList(),
            voided = status == InstallmentPlanStatus.VOIDED
        )
    }

    /** 生成按月等额/首期尾差的期次列表（首期拿余数，与 MonthlyCreditSchedule.splitRemaining 相同）。 */
    private fun monthlyPeriods(
        planId: Long,
        firstDue: Long,
        amounts: List<Long>,
        firstId: Long = planId * 1000L,
        overdue: Boolean = false,
        paidCount: Int = 0
    ): List<CreditPeriodState> = amounts.mapIndexed { i, amount ->
        val paid = if (i < paidCount) amount else 0L
        mkPeriod(
            id = firstId + i, planId = planId, index = i + 1,
            due = LocalDate.ofEpochDay(firstDue).plusMonths(i.toLong()).toEpochDay(),
            amount = amount, paid = paid, overdue = overdue && i >= paidCount,
            status = if (i < paidCount) InstallmentPeriodStatus.PAID else InstallmentPeriodStatus.PENDING
        )
    }

    private fun billState(
        id: Long,
        due: Long,
        amount: Long,
        overdue: Boolean = false,
        note: String = "",
        status: CreditBillStatus = CreditBillStatus.OPEN
    ): CreditBillState = CreditBillState(
        bill = CreditBill(
            id = id, creditAccountId = 1L, dueDate = due, billAmountCents = amount,
            note = note, status = status
        ),
        effectiveDueCents = amount, paidCents = 0L, outstandingCents = amount,
        overdue = overdue, inWindow = true, linkedPeriodIds = emptyList(), linkedTxIds = emptyList(),
        linkedBillItemIds = emptyList(), activeRefundAdjustmentsCents = 0L, activeAllocationCents = 0L
    )

    private fun product(
        id: Long = 1L,
        name: String = "京东白条",
        type: CreditProductType = CreditProductType.BAITIAO,
        debt: Long = 0L,
        unbilled: Long = 0L,
        plans: List<CreditPlanState> = emptyList(),
        bills: List<CreditBillState> = emptyList(),
        rule: String = "UNSET",
        statementDay: Int? = null,
        repaymentDay: Int? = null,
        overdue: Long = 0L,
        unallocated: Long = 0L,
        prepaid: Long = 0L,
        delta: Long = 0L,
        activeAllocations: List<CreditRepaymentAllocation> = emptyList()
    ): CreditProductState {
        val periods = plans.flatMap { it.periods }
        val billOutstanding = bills.sumOf { it.outstandingCents }
        val periodOutstanding = periods.sumOf { it.outstandingCents }
        return CreditProductState(
            accountId = id,
            name = name,
            profile = CreditProfile(
                id = id, accountId = id, productType = type, displayName = name,
                statementDay = statementDay, repaymentDay = repaymentDay, repaymentRule = rule
            ),
            netCents = prepaid - debt,
            debtCents = debt,
            prepaidCents = prepaid,
            obligationBillsCents = billOutstanding,
            obligationPeriodsCents = periodOutstanding,
            obligationCents = billOutstanding + periodOutstanding,
            unbilledCents = unbilled,
            unallocatedCents = unallocated,
            qRawCents = 0L,
            qEffCents = 0L,
            deltaCents = delta,
            overdueCents = overdue,
            activeAllocations = activeAllocations,
            refundAdjustments = emptyList(),
            bills = bills,
            plans = plans,
            periods = periods,
            unbilled = emptyList(),
            dataComplete = true
        )
    }

    private fun pending(
        id: Long = 1L,
        status: PendingStatus = PendingStatus.READY_TO_CONFIRM,
        title: String = "",
        text: String = "",
        suggestedAccountId: Long? = null
    ): PendingView = PendingView(
        id = id, kind = PendingKind.AMBIGUOUS_MATCH, status = status, title = title, text = text,
        counterparty = null, sourcePackage = "com.example", occurredAt = 0L, discoveredAt = 0L,
        amountCents = 3600L, directionHint = DirectionHint.EXPENSE, evidenceCount = 1,
        relatedTxId = null, suggestedAccountId = suggestedAccountId, note = ""
    )

    /** 京东白条验收样例（合成）：相机 21×200.00 + 示例外套 60.05+5×60.00，21 个非零月份合计 4,560.05。 */
    private fun jdPlans(): List<CreditPlanState> {
        val cameraAmounts = MonthlyCreditScheduleTestHelper.split(420000L, 21) // 200.00 × 21
        val coatAmounts = MonthlyCreditScheduleTestHelper.split(36005L, 6) // 60.05 + 5 × 60.00
        val camera = planState(
            planId = 1L, title = "示例相机",
            periods = monthlyPeriods(1L, d(2027, 1, 22), cameraAmounts, firstId = 1000L),
            note = "M6_BACKFILL:total=24;remain=21;past=3", totalPeriods = 21
        )
        val coat = planState(
            planId = 2L, title = "示例外套",
            periods = monthlyPeriods(2L, d(2027, 1, 22), coatAmounts, firstId = 2000L),
            note = "M6_BACKFILL:total=6;remain=6;past=0", totalPeriods = 6
        )
        return listOf(camera, coat)
    }

    private fun jdProduct(plans: List<CreditPlanState> = jdPlans()): CreditProductState = product(
        name = "京东白条", type = CreditProductType.BAITIAO, debt = 456005L, plans = plans,
        rule = "UNSET"
    )

    // ------------------------------------------------------------ 月付规则

    @Test fun nextRepaymentDay_naturalMonthAndCrossYear() {
        // 12 月 16 日 + 次月 10 日 → 次年 1 月 10 日
        assertEquals(d(2027, 1, 10), m6NextRepaymentDay(CreditRepaymentRule.NATURAL_MONTH, null, 10, today))
        // 1 月 5 日 + 次月 31 日 → 2 月 28 日（短月取月末）
        assertEquals(d(2027, 2, 28), m6NextRepaymentDay(CreditRepaymentRule.NATURAL_MONTH, null, 31, d(2027, 1, 5)))
        // 闰年 2028：1 月 5 日 → 2 月 29 日
        assertEquals(d(2028, 2, 29), m6NextRepaymentDay(CreditRepaymentRule.NATURAL_MONTH, null, 31, d(2028, 1, 5)))
        // 未设置/缺少还款日 → null
        assertNull(m6NextRepaymentDay(CreditRepaymentRule.UNSET, 12, 10, today))
        assertNull(m6NextRepaymentDay(CreditRepaymentRule.NATURAL_MONTH, null, null, today))
        assertNull(m6NextRepaymentDay(CreditRepaymentRule.NATURAL_MONTH, null, 32, today))
    }

    @Test fun nextRepaymentDay_statementCycle() {
        // 每月 12 日结账、次月 10 日还；今天 12 月 16 日已过 12 日 → 12 月消费 1 月 12 日结账 → 2 月 10 日还
        assertEquals(d(2027, 2, 10), m6NextRepaymentDay(CreditRepaymentRule.STATEMENT_CYCLE, 12, 10, today))
        // 今天 12 月 5 日未过 12 日 → 12 月 12 日结账 → 1 月 10 日还
        assertEquals(d(2027, 1, 10), m6NextRepaymentDay(CreditRepaymentRule.STATEMENT_CYCLE, 12, 10, d(2026, 12, 5)))
        // 恰好账单日当天：视为未过（当月结账）
        assertEquals(d(2027, 1, 10), m6NextRepaymentDay(CreditRepaymentRule.STATEMENT_CYCLE, 12, 10, d(2026, 12, 12)))
        // 缺账单日 → null
        assertNull(m6NextRepaymentDay(CreditRepaymentRule.STATEMENT_CYCLE, null, 10, today))
    }

    @Test fun expectedDueText_andRuleExamples() {
        assertEquals("日期待定", m6ExpectedDueText(null))
        assertEquals("1 月 10 日", m6ExpectedDueText(d(2027, 1, 10)))

        // 与 design/month 文案一致
        assertEquals(
            "12 月消费预计 1 月 10 日还，短月取月末。",
            m6RuleExample(CreditRepaymentRule.NATURAL_MONTH, null, 10, today)
        )
        assertEquals(
            "每月 12 日结账，账单次月 10 日还（短月取月末）。",
            m6RuleExample(CreditRepaymentRule.STATEMENT_CYCLE, 12, 10, today)
        )
        assertEquals(
            "先记录余额，日期可以以后再填。",
            m6RuleExample(CreditRepaymentRule.UNSET, null, null, today)
        )
    }

    @Test fun initialCurrentDue_onlyForPureOpeningBalance() {
        // 纯期初余额：默认按全部欠款作为本期应还
        assertEquals(18500L, m6InitialCurrentDueCents(0, 18500, 0, 0, 0))
        // 已有本期应还 → 取之
        assertEquals(18500L, m6InitialCurrentDueCents(18500, 22100, 3600, 0, 1))
        // 欠款来自未出账消费 → 留空
        assertNull(m6InitialCurrentDueCents(0, 3600, 3600, 0, 0))
        // 有分期 → 留空
        assertNull(m6InitialCurrentDueCents(0, 456005, 0, 2, 0))
        // 无欠款 → 留空
        assertNull(m6InitialCurrentDueCents(0, 0, 0, 0, 0))
    }

    @Test fun validateMonthlyInputs_naturalMonth() {
        val expected = d(2027, 1, 10)
        val ok = m6ValidateMonthlyInputs(
            rule = CreditRepaymentRule.NATURAL_MONTH, statementDayText = "", repaymentDayText = "10",
            currentDueText = "185", expectedDueEpochDay = expected, debtCents = 18500, todayEpochDay = today
        )
        assertNull(ok.error)
        assertEquals(CreditRepaymentRule.NATURAL_MONTH, ok.rule)
        assertNull(ok.statementDay)
        assertEquals(10, ok.repaymentDay)
        assertEquals(18500L, ok.currentDueCents)
        assertEquals(expected, ok.currentDueEpochDay)

        // 还款日非法
        assertNotNull(
            m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "32", "185", expected, 18500, today).error
        )
        assertNotNull(
            m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "", "185", expected, 18500, today).error
        )
        // 本期应还超过当前欠款
        val over = m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "10", "185.01", expected, 18500, today)
        assertNotNull(over.error)
        assertTrue(over.error!!.contains("不能超过当前欠款"))
        // 金额格式错误
        assertNotNull(m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "10", "abc", expected, 18500, today).error)
        // 留空 → 不单独指定；0 等同留空
        assertNull(m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "10", "", expected, 18500, today).currentDueCents)
        assertNull(m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "10", "0", expected, 18500, today).currentDueCents)
        // expectedDue 为空时按规则推算（12 月 16 日 + 10 日 → 1 月 10 日）
        val fallback = m6ValidateMonthlyInputs(CreditRepaymentRule.NATURAL_MONTH, "", "10", "185", null, 18500, today)
        assertNull(fallback.error)
        assertEquals(expected, fallback.currentDueEpochDay)
    }

    @Test fun validateMonthlyInputs_statementCycleAndUnset() {
        // 账单周期：缺账单日 → 错误；填齐 → 通过
        assertNotNull(
            m6ValidateMonthlyInputs(CreditRepaymentRule.STATEMENT_CYCLE, "", "10", "", d(2027, 2, 10), 18500, today).error
        )
        assertNotNull(
            m6ValidateMonthlyInputs(CreditRepaymentRule.STATEMENT_CYCLE, "0", "10", "", d(2027, 2, 10), 18500, today).error
        )
        val ok = m6ValidateMonthlyInputs(CreditRepaymentRule.STATEMENT_CYCLE, "12", "10", "", d(2027, 2, 10), 18500, today)
        assertNull(ok.error)
        assertEquals(12, ok.statementDay)
        assertEquals(10, ok.repaymentDay)
        assertEquals(d(2027, 2, 10), m6NextRepaymentDay(CreditRepaymentRule.STATEMENT_CYCLE, ok.statementDay, ok.repaymentDay, today))

        // 稍后设置：允许不填日期、不填本期应还
        val unset = m6ValidateMonthlyInputs(CreditRepaymentRule.UNSET, "", "", "", null, 18500, today)
        assertNull(unset.error)
        assertNull(unset.statementDay)
        assertNull(unset.repaymentDay)
        assertNull(unset.currentDueCents)
        assertNull(unset.currentDueEpochDay)
        // 稍后设置但同时填了本期应还 → 明确错误提示
        val unsetDue = m6ValidateMonthlyInputs(CreditRepaymentRule.UNSET, "", "", "185", null, 18500, today)
        assertNotNull(unsetDue.error)
        assertTrue(unsetDue.error!!.contains("稍后设置"))
        // 稍后设置 + 还款日字段残留 → 忽略、不报错
        val unsetStale = m6ValidateMonthlyInputs(CreditRepaymentRule.UNSET, "12", "10", "", null, 18500, today)
        assertNull(unsetStale.error)
        assertNull(unsetStale.repaymentDay)
        assertNull(unsetStale.statementDay)
    }

    // ------------------------------------------------------------ 分期进度

    @Test fun planProgress_usesNoteAndActualPendingPeriods() {
        val camera = jdPlans().first()
        val p = m6PlanProgress(camera)
        assertEquals(24, p.originalPeriods)
        assertEquals(21, p.remainingPeriods)
        assertEquals(420000L, p.remainingCents)
        assertEquals(0, p.overduePeriods)
        assertEquals("剩余 21 / 24 期", p.label)

        // 假设已还 1 期（21 期剩余 → 20 期未结清；原始总期数仍 24）
        val paidOne = planState(
            planId = 1L, title = "示例相机",
            periods = monthlyPeriods(1L, d(2027, 1, 22), MonthlyCreditScheduleTestHelper.split(420000L, 21), firstId = 1000L, paidCount = 1),
            note = "M6_BACKFILL:total=24;remain=21;past=3", totalPeriods = 21
        )
        val pp = m6PlanProgress(paidOne)
        assertEquals(24, pp.originalPeriods)
        assertEquals(20, pp.remainingPeriods)
        assertEquals(1, pp.paidPeriods)
        assertEquals("剩余 20 / 24 期", pp.label)

        val coat = jdPlans()[1]
        assertEquals("剩余 6 / 6 期", m6PlanProgress(coat).label)
    }

    @Test fun planProgress_oldPlanWithoutNote() {
        // 旧 recordLegacyPlan：24 期、无 M6_BACKFILL 备注；已还 2 期
        val old = planState(
            planId = 9L, title = "旧相机计划",
            periods = monthlyPeriods(9L, d(2026, 10, 22), List(24) { 20000L }, firstId = 9000L, paidCount = 2),
            note = "", totalPeriods = 24
        )
        val p = m6PlanProgress(old)
        assertEquals(24, p.originalPeriods)
        assertEquals(22, p.remainingPeriods)
        assertEquals(2, p.paidPeriods)
        assertEquals("剩余 22 / 24 期", p.label)
    }

    @Test fun planProgress_voidedPlanNotCountedInActive() {
        val voided = planState(
            planId = 5L, title = "作废计划",
            periods = monthlyPeriods(5L, d(2027, 1, 22), listOf(1000L)),
            status = InstallmentPlanStatus.VOIDED
        )
        val p = product(debt = 1000L, plans = listOf(voided), type = CreditProductType.BAITIAO)
        assertTrue(m6ActivePlans(p).isEmpty())
        assertTrue(m6LivePlans(p).isEmpty())
    }

    // ------------------------------------------------------------ 未来账单聚合 / 合计校验 / 预览行

    @Test fun specificRepaymentDoesNotAssumeWindowOrAutoAllocation() {
        val note = m13RepaymentNote("设备 · 第 2 期", 4000L, 10000L)
        assertTrue("第 2 期" in note && "40.00" in note && "60.00" in note)
        assertFalse("等额减少" in note)
        assertTrue("¥0.00" in m13RepaymentNote("设备", 10000L, 10000L))
        assertTrue(runCatching { m13RepaymentNote("设备", 10001L, 10000L) }.isFailure)
    }

    @Test fun monthlyLinesKeepPeriodIdentityAcrossYearsAndEqualAmounts() {
        val p = jdProduct()
        val rows = m6FutureBillSummary(p, emptyList(), today).months.flatMap { it.lines }
        val expected = p.plans.flatMap { it.periods }.filter {
            !it.includedInBill && it.outstandingCents > 0L && it.period.status != InstallmentPeriodStatus.VOIDED
        }.map { Triple(it.period.id,it.period.dueDate,it.outstandingCents) }
        assertTrue(expected.isNotEmpty())
        assertEquals(expected.sortedBy { it.first }, rows.filter { it.kind == M6BillLine.KIND_PERIOD }
            .map { Triple(requireNotNull(it.periodId),it.dueEpochDay,it.amountCents) }.sortedBy { it.first })
        assertTrue(rows.none { it.kind != M6BillLine.KIND_PERIOD && it.periodId != null })
    }

    @Test fun futureBillSummary_matchesAcceptance21Months() {
        val p = jdProduct()
        val summary = m6FutureBillSummary(p, emptyList(), today)
        assertEquals(21, summary.months.size)
        assertEquals(456005L, summary.totalCents)
        assertEquals(456005L, summary.debtCents)
        assertEquals(0L, summary.differenceCents)
        assertEquals(26005L, summary.months.first { it.year == 2027 && it.month == 1 }.totalCents)
        assertEquals(26000L, summary.months.first { it.year == 2027 && it.month == 2 }.totalCents)
        assertEquals(20000L, summary.months.first { it.year == 2027 && it.month == 7 }.totalCents)
        assertEquals(20000L, summary.months.last().totalCents)
        assertEquals(2028, summary.months.last().year)
        assertEquals(9, summary.months.last().month)
        // 12 月零金额月份不出现（2026-12 无账单）
        assertTrue(summary.months.none { it.year == 2026 && it.month == 12 })
        assertEquals("未来账单合计 ¥4,560.05，与待还合计一致。", m6BillCheckNote(summary))
    }

    @Test fun futureBillPreviewRows_compressConsecutiveEqualMonths() {
        val rows = m6BillPreviewRows(m6FutureBillSummary(jdProduct(), emptyList(), today).months)
        assertEquals(3, rows.size)
        assertEquals("2027 年 1 月", rows[0].label)
        assertEquals("¥260.05", rows[0].amountText)
        assertEquals(1, rows[0].count)
        assertEquals("2027 年 2–6 月", rows[1].label)
        assertEquals("¥260.00 × 5", rows[1].amountText)
        assertEquals(5, rows[1].count)
        assertEquals("2027 年 7 月至 2028 年 9 月", rows[2].label)
        assertEquals("¥200.00 × 15", rows[2].amountText)
        assertEquals(15, rows[2].count)
        // 三行合计校验
        assertEquals(456005L, rows.sumOf { it.totalCents })
    }

    @Test fun futureBillSummary_includesBillsAndPredictedAndChecksDifference() {
        // 期初应还账单 185 + 未出账消费 36（自然月次月 10 日还）：2026-12 出现 185，2027-01 出现 36
        val p = product(
            name = "花呗", type = CreditProductType.HUABEI, debt = 22100L, unbilled = 3600L,
            rule = "NATURAL_MONTH", repaymentDay = 10,
            bills = listOf(billState(1L, d(2026, 12, 31), 18500L, note = "M6_OPENING_DUE 期初余额中本期应还"))
        )
        val predicted = listOf(MonthlyScheduleItem(periodKey = "2027-01", dueEpochDay = d(2027, 1, 10), amountCents = 3600L))
        val summary = m6FutureBillSummary(p, predicted, today)
        assertEquals(2, summary.months.size)
        assertEquals(18500L, summary.months[0].totalCents)
        assertEquals("本期应还", summary.months[0].lines.single().label)
        assertEquals(3600L, summary.months[1].totalCents)
        assertEquals("未出账消费（预计）", summary.months[1].lines.single().label)
        assertEquals(22100L, summary.totalCents)
        assertEquals(0L, summary.differenceCents)

        // 待还多于账单：还有未拆分余额
        val more = m6FutureBillSummary(p.copy(debtCents = 30000L), predicted, today)
        assertEquals(7900L, more.differenceCents)
        assertTrue(m6BillCheckNote(more).contains("未拆分"))
        // 待还少于账单：多出待核
        val less = m6FutureBillSummary(p.copy(debtCents = 20000L), predicted, today)
        assertEquals(-2100L, less.differenceCents)
        assertTrue(m6BillCheckNote(less).contains("多 ¥21.00"))
        // 纯期初余额、没有账单/分期/预测：未来账单为空，提示尚未拆分
        val empty = m6FutureBillSummary(product(name = "花呗", type = CreditProductType.HUABEI, debt = 18500L), emptyList(), today)
        assertTrue(empty.months.isEmpty())
        assertEquals(18500L, empty.differenceCents)
        assertTrue(m6BillCheckNote(empty).contains("尚未拆分"))
        // 无欠款：空态文案
        assertEquals("当前没有未来账单待还。", m6BillCheckNote(m6FutureBillSummary(product(debt = 0L), emptyList(), today)))
    }

    @Test fun futureBillSummary_excludesIncludedPeriodsAndVoidedBills() {
        val included = mkPeriod(id = 1L, planId = 1L, index = 1, due = d(2027, 1, 22), amount = 10000L, included = true)
        val pending = mkPeriod(id = 2L, planId = 1L, index = 2, due = d(2027, 2, 22), amount = 10000L)
        val plan = planState(planId = 1L, title = "分期A", periods = listOf(included, pending), totalPeriods = 2)
        val voidedBill = billState(2L, d(2027, 1, 22), 10000L, status = CreditBillStatus.VOIDED)
        val p = product(debt = 10000L, plans = listOf(plan), bills = listOf(voidedBill))
        val summary = m6FutureBillSummary(p, emptyList(), today)
        // 只有未并入账单的第 2 期进入未来账单；已并入账单的期次不重复计入；作废账单不计入
        assertEquals(1, summary.months.size)
        assertEquals(10000L, summary.totalCents)
        assertEquals(d(2027, 2, 22), summary.months[0].lines.single().dueEpochDay)
        assertTrue(summary.months[0].lines.single().label.contains("第 2 期"))
    }

    // ------------------------------------------------------------ 下次还款 / 本月待还 / 芯片

    @Test fun nextDue_mergesSameDayAcrossPlans() {
        val p = jdProduct()
        val next = m6NextDue(p, emptyList(), today)
        assertNotNull(next)
        assertEquals(d(2027, 1, 22), next!!.dueEpochDay)
        assertEquals(26005L, next.amountCents) // 200.00 + 60.05
        assertFalse(next.overdue)
        assertEquals("分期", next.kind)
        assertEquals("下次 · 2027 年 1 月 22 日", next.label)
        assertEquals("¥260.05", next.amountText)
    }

    @Test fun nextDue_prefersOverdueAndIgnoresUnknownPastPeriods() {
        // 逾期账单优先于未来分期
        val bill = billState(1L, d(2026, 12, 10), 5000L, overdue = true)
        val p = product(
            debt = 10000L, type = CreditProductType.BAITIAO,
            bills = listOf(bill),
            plans = jdPlans().take(1).map { it.copy(periods = it.periods.take(1)) }
        )
        val next = m6NextDue(p, emptyList(), today)
        assertNotNull(next)
        assertEquals(d(2026, 12, 10), next!!.dueEpochDay)
        assertEquals(5000L, next.amountCents)
        assertTrue(next.overdue)
        assertEquals("账单", next.kind)

        // 旧计划：历史期次（早于今天）但未标逾期 → 不当作“下次”；取最早的 >= 今天期次
        val old = planState(
            planId = 3L, title = "旧计划",
            periods = listOf(
                mkPeriod(1L, 3L, 1, d(2026, 10, 22), 20000L),
                mkPeriod(2L, 3L, 2, d(2026, 11, 22), 20000L),
                mkPeriod(3L, 3L, 3, d(2026, 12, 22), 20000L),
                mkPeriod(4L, 3L, 4, d(2027, 1, 22), 20000L)
            ),
            note = "M6_REVIEW_BEFORE=1", totalPeriods = 4
        )
        val oldProduct = product(debt = 4 * 20000L, plans = listOf(old))
        val n2 = m6NextDue(oldProduct, emptyList(), today)
        assertNotNull(n2)
        assertEquals(d(2026, 12, 22), n2!!.dueEpochDay)
        assertFalse(n2.overdue)

        // 没有任何未来/逾期项 → null
        val allPast = planState(
            planId = 4L, title = "全历史",
            periods = listOf(mkPeriod(1L, 4L, 1, d(2026, 1, 22), 1000L)),
            note = "M6_REVIEW_BEFORE=1", totalPeriods = 1
        )
        assertNull(m6NextDue(product(debt = 1000L, plans = listOf(allPast)), emptyList(), today))
    }

    @Test fun knownDueThisMonth_andChip() {
        val p = jdProduct()
        assertEquals(0L, m6KnownDueThisMonthCents(p, today))
        val chip = m6InstallmentChip(p, today)
        assertEquals("12 月无需还款", chip.text)
        assertEquals(M6InstallmentChip.TONE_NEUTRAL, chip.tone)

        // 12 月有账单 → 12 月待还
        val withDecBill = product(
            name = "花呗", type = CreditProductType.HUABEI, debt = 18500L,
            rule = "NATURAL_MONTH", repaymentDay = 10,
            bills = listOf(billState(1L, d(2026, 12, 31), 18500L, note = "M6_OPENING_DUE 期初余额中本期应还"))
        )
        assertEquals(18500L, m6KnownDueThisMonthCents(withDecBill, today))
        assertEquals("12 月待还", m6InstallmentChip(withDecBill, today).text)
        assertEquals(M6InstallmentChip.TONE_ACTIVE, m6InstallmentChip(withDecBill, today).tone)

        // 逾期优先
        val overdue = withDecBill.copy(overdueCents = 5000L)
        assertEquals("有逾期", m6InstallmentChip(overdue, today).text)
        assertEquals(M6InstallmentChip.TONE_DANGER, m6InstallmentChip(overdue, today).tone)

        // 已结清
        assertEquals("已结清", m6InstallmentChip(product(debt = 0L), today).text)

        // 本月到期的分期（含未并入账单期次）计入
        val decPeriod = mkPeriod(1L, 1L, 1, d(2026, 12, 22), 10000L)
        val decPlan = planState(planId = 1L, title = "本月分期", periods = listOf(decPeriod), totalPeriods = 1)
        assertEquals(10000L, m6KnownDueThisMonthCents(product(debt = 10000L, plans = listOf(decPlan)), today))
    }

    // ------------------------------------------------------------ 信用管理行映射

    @Test fun creditRow_baitiaoShowsInstallmentsSubtitle() {
        val row = m6CreditRow(jdProduct(), pendingCount = 0, todayEpochDay = today)
        assertEquals("京东白条", row.name)
        assertEquals("2 笔分期 · 1 月 22 日还 ¥260.05", row.subtitle)
        assertEquals("¥4,560.05", row.amountText)
        assertEquals(M6CreditTarget.INSTALLMENTS, row.target)
        assertEquals("JD", row.badge.text)
        assertEquals(M6CreditBadge.TONE_RED, row.badge.tone)
        assertFalse(row.hasPending)
    }

    @Test fun creditRow_huabeiMonthlyRule() {
        val p = product(name = "花呗", type = CreditProductType.HUABEI, debt = 18500L, rule = "NATURAL_MONTH", repaymentDay = 10)
        val row = m6CreditRow(p, 0, today)
        assertEquals("次月 10 日还", row.subtitle)
        assertEquals("¥185.00", row.amountText)
        assertEquals(M6CreditTarget.MONTHLY, row.target)
        assertEquals("花", row.badge.text)
        assertEquals(M6CreditBadge.TONE_BLUE, row.badge.tone)

        // 未设置规则 → 日期待定
        val unset = m6CreditRow(p.copy(profile = p.profile!!.copy(repaymentRule = "UNSET", repaymentDay = null)), 0, today)
        assertEquals("日期待定", unset.subtitle)
        assertEquals(M6CreditTarget.MONTHLY, unset.target)

        // 账单周期
        val cycle = p.copy(profile = p.profile!!.copy(repaymentRule = "STATEMENT_CYCLE", statementDay = 12, repaymentDay = 10))
        assertEquals("每月 12 日结账 · 次月 10 日还", m6CreditRow(cycle, 0, today).subtitle)
    }

    @Test fun creditRow_meituanPendingGoesInbox() {
        val p = product(id = 3L, name = "美团月付", type = CreditProductType.MEITUAN, debt = 0L, rule = "UNSET")
        val pendingList = listOf(pending(title = "美团月付 · ¥36.00", text = "支付通知与短信已合并"))
        val count = m6PendingCountForProduct(p, pendingList)
        assertEquals(1, count)
        val row = m6CreditRow(p, count, today)
        assertEquals("有一笔消费待确认", row.subtitle)
        assertEquals("去查看", row.amountText)
        assertEquals(M6CreditTarget.INBOX, row.target)
        assertEquals("月", row.badge.text)
        assertEquals(M6CreditBadge.TONE_YELLOW, row.badge.tone)
        // 多条待确认
        val two = m6CreditRow(p, 2, today)
        assertEquals("有 2 笔消费待确认", two.subtitle)
        assertEquals("去查看", two.amountText)
    }

    @Test fun pendingMatching_ignoresInactiveAndUnrelated() {
        assertTrue(m6PendingMatchesProduct(3L, "美团月付", null, "美团月付 · ¥36.00", "", true))
        assertTrue(m6PendingMatchesProduct(3L, "美团月付", 3L, "支付提醒", "任意正文", true))
        assertFalse(m6PendingMatchesProduct(3L, "美团月付", null, "花呗消费", "花呗", true))
        assertFalse(m6PendingMatchesProduct(3L, "美团月付", null, "美团月付", "", false))
        val p = product(id = 3L, name = "美团月付", type = CreditProductType.MEITUAN)
        assertEquals(
            0,
            m6PendingCountForProduct(
                p,
                listOf(
                    pending(1L, status = PendingStatus.CONFIRMED, title = "美团月付 · ¥36.00"),
                    pending(2L, status = PendingStatus.DISMISSED, title = "美团月付 · ¥36.00"),
                    pending(3L, status = PendingStatus.EXPIRED, title = "美团月付 · ¥36.00")
                )
            )
        )
        assertEquals(
            1,
            m6PendingCountForProduct(
                p,
                listOf(
                    pending(1L, status = PendingStatus.CONFIRMED, title = "美团月付 · ¥36.00"),
                    pending(2L, status = PendingStatus.READY_TO_CONFIRM, title = "美团月付 · ¥36.00")
                )
            )
        )
    }

    @Test fun creditTarget_byType() {
        val base = product(id = 7L, name = "自定义信用", type = CreditProductType.CUSTOM, debt = 1000L, rule = "UNSET")
        // 自定义、无分期 → 月付页（可在月付页进产品详情）
        assertEquals(M6CreditTarget.MONTHLY, m6CreditTarget(base, 0))
        // 自定义 + 有分期 → 在还分期
        val withPlan = product(
            id = 7L, name = "自定义信用", type = CreditProductType.CUSTOM, debt = 1000L,
            plans = listOf(planState(planId = 1L, title = "分期", periods = listOf(mkPeriod(1L, 1L, 1, d(2027, 1, 22), 1000L)), totalPeriods = 1))
        )
        assertEquals(M6CreditTarget.INSTALLMENTS, m6CreditTarget(withPlan, 0))
        // 旧版信用 → 原产品详情
        val legacy = product(id = 8L, name = "旧白条", type = CreditProductType.LEGACY, debt = 1000L)
        assertEquals(M6CreditTarget.PRODUCT, m6CreditTarget(legacy, 0))
        // 有任何待确认 → 收件箱
        assertEquals(M6CreditTarget.INBOX, m6CreditTarget(base, 1))
        // 徽标：自定义取名称首字
        assertEquals("自", m6CreditBadge(base).text)
        assertEquals(M6CreditBadge.TONE_NEUTRAL, m6CreditBadge(base).tone)
    }

    @Test fun creditSummary_totalsAndKnownDue() {
        val jd = jdProduct()
        val hb = product(id = 2L, name = "花呗", type = CreditProductType.HUABEI, debt = 18500L, rule = "NATURAL_MONTH", repaymentDay = 10)
        val mt = product(id = 3L, name = "美团月付", type = CreditProductType.MEITUAN, debt = 0L)
        val credit = CreditEngineResult(
            products = listOf(jd, hb, mt),
            totals = CreditTotals(
                cashCents = 0L, creditNetCents = 0L, debtCents = 456005L + 18500L, prepaidCents = 0L,
                obligationCents = 456005L + 18500L, unbilledCents = 0L, unallocatedCents = 0L,
                qRawCents = 0L, qEffCents = 0L, deltaCents = 0L, overdueCents = 0L, netWorthCents = 0L
            ),
            state = CreditState.INCOMPLETE,
            dataComplete = false,
            noneEligible = false,
            overviewConfirmed = false,
            hasCreditAccounts = true,
            coverageDays = 30,
            hDays = 30,
            nextIncomeDateEpochDay = null,
            bills = emptyList(), plans = emptyList(), periods = emptyList(), unbilled = emptyList()
        )
        val s = m6CreditSummary(credit, today)
        assertEquals(474_505L, s.totalDebtCents)
        assertEquals(0L, s.knownDueThisMonthCents) // 花呗本期未单独指定/无到期账单 → 本月已知待还 0
        assertEquals(3, s.productCount)
        assertEquals(0L, s.overdueCents)
        // 空信用 → 0 不崩
        assertEquals(0, m6CreditSummary(null, today).productCount)
    }

    // ------------------------------------------------------------ 补录 / 排期修正

    @Test fun backfillValidation_autoSplitWithFirstPeriodRemainder() {
        // 相机：总 24 期、剩余 21 期、4,200.00 → 21 × 200.00（无尾差）
        val camera = m6ValidateBackfill(
            title = "示例相机", totalText = "24", remainText = "21", dueSumText = "4200.00",
            firstDueEpochDay = d(2027, 1, 22), amountTexts = null, maxDueCents = 456005L
        )
        assertTrue(camera.error, camera.valid)
        assertEquals(24, camera.totalPeriods)
        assertEquals(21, camera.remainingPeriods)
        assertEquals(3, camera.pastPeriods)
        assertEquals(420000L, camera.totalDueCents)
        assertEquals(21, camera.splitCents.size)
        assertEquals(420000L, camera.splitCents.sum())
        assertEquals(20000L, camera.firstCents)
        assertEquals(20000L, camera.restCents)
        assertEquals(20, camera.restCount)
        val cameraLines = m6BackfillSplitLines(camera)
        assertEquals("下次还款日" to "2027 年 1 月 22 日", cameraLines[0])
        assertEquals("首期（1 月 22 日）" to "¥200.00", cameraLines[1])
        assertEquals("其余 20 期" to "¥200.00 / 期", cameraLines[2])
        assertEquals("合计" to "¥4,200.00", cameraLines[3])

        // 示例外套：6 期、360.05 → 首期 60.05，其余 5 期 × 60.00（尾差留在首期）
        val coat = m6ValidateBackfill(
            title = "示例外套", totalText = "6", remainText = "6", dueSumText = "360.05",
            firstDueEpochDay = d(2027, 1, 22), amountTexts = null, maxDueCents = 36005L
        )
        assertTrue(coat.error, coat.valid)
        assertEquals(6, coat.splitCents.size)
        assertEquals(6005L, coat.firstCents)
        assertEquals(6000L, coat.restCents)
        assertEquals(5, coat.restCount)
        assertEquals(36005L, coat.splitCents.sum())
        val coatLines = m6BackfillSplitLines(coat)
        assertEquals("首期（1 月 22 日）" to "¥60.05", coatLines[1])
        assertEquals("其余 5 期" to "¥60.00 / 期", coatLines[2])
        assertEquals("合计" to "¥360.05", coatLines[3])
    }

    @Test fun backfillValidation_rejectsBadInputAndOverSplit() {
        fun v(
            title: String = "相机", total: String = "24", remain: String = "21", due: String = "4200.00",
            firstDue: Long = d(2027, 1, 22), amounts: List<String>? = null, max: Long? = 456005L
        ) = m6ValidateBackfill(title, total, remain, due, firstDue, amounts, max)

        assertTrue(v(title = " ").error!!.contains("名称"))
        assertNotNull(v(total = "0").error)
        assertNotNull(v(total = "121").error)
        assertNotNull(v(total = "abc").error)
        assertTrue(v(remain = "25").error!!.contains("剩余期数需在 1–24 之间"))
        assertNotNull(v(remain = "0").error)
        assertTrue(v(due = "0").error!!.contains("大于 0"))
        assertTrue(v(due = "abc").error!!.contains("大于 0"))
        assertNotNull(v(firstDue = 0L).error)
        // 超过可拆分余额 → 明确拒绝（不新增消费/不改欠款）
        val over = v(due = "5000")
        assertNotNull(over.error)
        assertTrue(over.error!!.contains("可拆分余额"))
        assertTrue(over.error!!.contains("¥4,560.05"))
        // 排期修正（max=null）不受可拆分余额限制
        assertNull(v(due = "5000", max = null).error)
        // 手动逐月：数量不符 / 非法 / 合计不符
        assertTrue(v(amounts = listOf("100")).error!!.contains("数量需等于剩余期数"))
        assertTrue(v(amounts = List(21) { "0" }).error!!.contains("第 1 期"))
        assertTrue(v(amounts = List(21) { "abc" }).error!!.contains("第 1 期"))
        val mismatch = v(remain = "2", total = "2", due = "100", amounts = listOf("50", "40"))
        assertNotNull(mismatch.error)
        assertTrue(mismatch.error!!.contains("需等于剩余待还"))
        assertTrue(mismatch.error!!.contains("−¥10.00"))
        assertEquals(listOf(5000L, 4000L), mismatch.splitCents)
        // 手动逐月：合法
        val manual = v(remain = "2", total = "2", due = "100", amounts = listOf("60", "40"))
        assertNull(manual.error)
        assertEquals(listOf(6000L, 4000L), manual.splitCents)
        assertTrue(manual.manualAmounts)
        // 单期
        val one = v(remain = "1", total = "3", due = "100")
        assertNull(one.error)
        assertEquals(1, one.splitCents.size)
        assertEquals(10000L, one.firstCents)
        assertEquals(0, one.restCount)
    }

    @Test fun duplicateHintWarnsSameTitle() {
        val p = jdProduct()
        assertTrue(m6BackfillDuplicateHint(p, "示例相机")!!.contains("同名计划"))
        assertTrue(m6BackfillDuplicateHint(p, "示例相机")!!.contains("避免重复添加"))
        assertNull(m6BackfillDuplicateHint(p, "新商品"))
        assertNull(m6BackfillDuplicateHint(p, " "))
    }

    // ------------------------------------------------------------ 逐月金额编辑

    @Test fun periodEditValidation_keepsTotal() {
        val ok = m6ValidatePeriodEdit(List(21) { "200.00" }, 420000L)
        assertNull(ok.error)
        assertEquals(21, ok.amountsCents.size)
        assertEquals(420000L, ok.totalCents)
        assertEquals(0L, ok.differenceCents)

        // 少一期 → 差额
        val short = m6ValidatePeriodEdit(List(20) { "200.00" }, 420000L)
        assertNotNull(short.error)
        assertTrue(short.error!!.contains("需保持"))
        assertTrue(short.error!!.contains("¥4,200.00"))
        assertTrue(short.error!!.contains("−¥200.00"))
        assertEquals(-20000L, short.differenceCents)

        // 多一期 → 差额
        val long = m6ValidatePeriodEdit(List(22) { "200.00" }, 420000L)
        assertEquals(20000L, long.differenceCents)
        assertTrue(long.error!!.contains("+¥200.00"))

        // 非正/非法/空
        assertTrue(m6ValidatePeriodEdit(listOf("0", "100"), 10000L).error!!.contains("第 1 期"))
        assertTrue(m6ValidatePeriodEdit(listOf("abc"), 10000L).error!!.contains("第 1 期"))
        assertNotNull(m6ValidatePeriodEdit(emptyList(), 10000L).error)
        // 尾差调整合法：60.05 + 5×60.00
        val coat = m6ValidatePeriodEdit(listOf("60.05", "60.00", "60.00", "60.00", "60.00", "60.00"), 36005L)
        assertNull(coat.error)
        assertEquals(36005L, coat.totalCents)
    }

    @Test fun planEditAndCorrectBlockReasons() {
        val editable = planState(
            planId = 1L, title = "相机",
            periods = monthlyPeriods(1L, d(2027, 1, 22), MonthlyCreditScheduleTestHelper.split(420000L, 21)),
            note = "M6_BACKFILL:total=24;remain=21;past=3", totalPeriods = 21
        )
        assertNull(m6PlanEditBlockReason(editable))
        assertNull(m6PlanCorrectBlockReason(product(debt = 420000L, plans = listOf(editable)), editable))

        // 新购分期（legacy=false）不可逐月编辑/安全纠正
        val purchase = planState(
            planId = 2L, title = "新购", legacy = false, purchaseTxId = 55L,
            periods = monthlyPeriods(2L, d(2027, 1, 22), listOf(10000L))
        )
        assertTrue(m6PlanEditBlockReason(purchase)!!.contains("只有补录"))
        assertTrue(m6PlanCorrectBlockReason(product(debt = 10000L, plans = listOf(purchase)), purchase)!!.contains("只有补录"))

        // 已有还款 → 均不可直接编辑/纠正
        val paid = planState(
            planId = 3L, title = "已还一期",
            periods = monthlyPeriods(3L, d(2027, 1, 22), listOf(10000L, 10000L), paidCount = 1),
            note = "M6_BACKFILL:total=2;remain=2;past=0", totalPeriods = 2
        )
        assertTrue(m6PlanEditBlockReason(paid)!!.contains("已有还款"))
        assertTrue(m6PlanCorrectBlockReason(product(debt = 10000L, plans = listOf(paid)), paid)!!.contains("已有还款"))

        // 存在活动期次还款分配 → 不可纠正
        val alloc = CreditRepaymentAllocation(
            id = 1L, txId = 9L, periodId = editable.periods.first().period.id, amountCents = 100L,
            kind = RepaymentAllocationKind.PERIOD, status = CreditRecordStatus.ACTIVE
        )
        val withAlloc = product(debt = 420000L, plans = listOf(editable), activeAllocations = listOf(alloc))
        assertTrue(m6PlanCorrectBlockReason(withAlloc, editable)!!.contains("活动还款分配"))

        // 作废计划
        val voided = editable.copy(voided = true, plan = editable.plan.copy(status = InstallmentPlanStatus.VOIDED))
        assertNotNull(m6PlanEditBlockReason(voided))
        assertNotNull(m6PlanCorrectBlockReason(product(), voided))
    }

    // ------------------------------------------------------------ 旧计划排期修正

    @Test fun correctionDefaults_oldFalseOverduePlan() {
        // 旧计划：24 期自 2026-09-22 起，全部 PENDING；今天 2026-12-16 → 9/10/11 月已过期（历史未知），
        // 未到期未还 21 期（2026-12-22 起）。
        val amounts = List(24) { 20000L }
        val old = planState(
            planId = 9L, title = "相机", legacy = true,
            periods = monthlyPeriods(9L, d(2026, 9, 22), amounts, firstId = 9000L),
            note = "", totalPeriods = 24, startEpochDay = d(2026, 9, 22)
        )
        val defaults = m6PlanCorrectionDefaults(old, today)
        assertEquals("相机", defaults.title)
        assertEquals(24, defaults.totalPeriods)
        assertEquals(21, defaults.remainingPeriods) // 未到期未还期数 21（2026-12-22 起）
        assertEquals(d(2026, 12, 22), defaults.firstDueEpochDay)
        assertEquals(24 * 20000L, defaults.totalDueCents)
        // 旧计划有已过期未还期次 → 提示需要排期核对
        assertTrue(m6NeedsScheduleReview(old, today))
        // M6_BACKFILL 备注的计划不需要再次排期核对
        val backfilled = jdPlans().first()
        assertFalse(m6NeedsScheduleReview(backfilled, today))
        // 新购分期也不需要
        val purchase = planState(
            planId = 2L, title = "新购", legacy = false, purchaseTxId = 55L,
            periods = monthlyPeriods(2L, d(2027, 1, 22), listOf(10000L))
        )
        assertFalse(m6NeedsScheduleReview(purchase, today))
    }

    @Test fun correctionDefaults_noteRemainTakesPriority() {
        val camera = jdPlans().first()
        val defaults = m6PlanCorrectionDefaults(camera, today)
        assertEquals(24, defaults.totalPeriods)
        assertEquals(21, defaults.remainingPeriods)
        assertEquals(d(2027, 1, 22), defaults.firstDueEpochDay)
        assertEquals(420000L, defaults.totalDueCents)
        assertEquals(0, m6PlanOverdueCount(camera)) // 未来期次不逾期
        // 旧计划若期次被标为逾期，可统计用于提示
        val oldOverdue = planState(
            planId = 11L, title = "逾期旧计划",
            periods = listOf(
                mkPeriod(1L, 11L, 1, d(2026, 10, 22), 20000L, overdue = true),
                mkPeriod(2L, 11L, 2, d(2026, 11, 22), 20000L, overdue = true),
                mkPeriod(3L, 11L, 3, d(2026, 12, 22), 20000L)
            ),
            note = "", totalPeriods = 3
        )
        assertEquals(2, m6PlanOverdueCount(oldOverdue))

        // 单期、无未到期期次 → 剩余兜底 1 期，下次还款日取已有最早到期日
        val single = planState(
            planId = 5L, title = "单期", periods = listOf(mkPeriod(1L, 5L, 1, d(2026, 11, 22), 1000L, overdue = true)),
            note = "M6_REVIEW_BEFORE=1", totalPeriods = 1
        )
        val d5 = m6PlanCorrectionDefaults(single, today)
        assertEquals(1, d5.totalPeriods)
        assertEquals(1, d5.remainingPeriods)
        assertEquals(d(2026, 11, 22), d5.firstDueEpochDay)
        assertEquals(1000L, d5.totalDueCents)
    }

    @Test fun scheduleReview_excludesAggregateAndPurchasePlans_andBlockReasonsAlignWithRepository() {
        // 导入的月度聚合排期：不走 correctLegacyPlan（仓库要求 M6_AGGREGATE/M6_SCHEDULE_HASH 改走撤销导入/逐月编辑）
        val aggregate = planState(
            planId = 21L, title = "相机", legacy = true,
            periods = monthlyPeriods(21L, d(2026, 10, 22), List(3) { 10000L }),
            note = "M6_AGGREGATE=1", totalPeriods = 3
        ).copy(needsReview = true)
        assertFalse(m6NeedsScheduleReview(aggregate, today))
        assertTrue(m6PlanCorrectBlockReason(product(debt = 30000L, plans = listOf(aggregate)), aggregate)!!.contains("导入的月度排期"))
        // 含主消费的 legacy 计划：不走排期纠正（改走取消分期/撤销整笔/改为已有欠款明细）
        val legacyWithPurchase = planState(
            planId = 22L, title = "新购", legacy = true, purchaseTxId = 77L,
            periods = monthlyPeriods(22L, d(2026, 10, 22), listOf(10000L, 10000L, 10000L), firstId = 2200L),
            note = "", totalPeriods = 3
        )
        assertFalse(m6NeedsScheduleReview(legacyWithPurchase, today))
        assertTrue(m6PlanCorrectBlockReason(product(plans = listOf(legacyWithPurchase)), legacyWithPurchase)!!.contains("不属于补录计划"))
        // 活动期次还款分配：逐月编辑与排期纠正都必须阻断（与仓库校验一致）
        val editable = planState(
            planId = 23L, title = "旧补录", legacy = true,
            periods = monthlyPeriods(23L, d(2027, 1, 22), listOf(10000L, 10000L, 10000L), firstId = 2300L),
            note = "", totalPeriods = 3
        )
        val alloc = CreditRepaymentAllocation(
            id = 1L, txId = 500L, periodId = editable.periods.first().period.id,
            amountCents = 1000L, kind = RepaymentAllocationKind.PERIOD, status = CreditRecordStatus.ACTIVE
        )
        assertNull(m6PlanEditBlockReason(editable))
        assertNull(m6PlanCorrectBlockReason(product(debt = 30000L, plans = listOf(editable)), editable))
        assertTrue(m6PlanEditBlockReason(editable, listOf(alloc))!!.contains("活动还款分配"))
        assertTrue(
            m6PlanCorrectBlockReason(
                product(debt = 30000L, plans = listOf(editable), activeAllocations = listOf(alloc)), editable
            )!!.contains("活动还款分配")
        )
    }

    @Test fun needsReviewPeriods_areHistoricalUnknownNotOverdueNotNextDueButStillCountInBills() {
        // 旧计划 24 期自 2026-09-22 起；前 3 期（9/10/11 月）到期日已过但历史未知：
        // 数据层标 needsReview（即使引擎/旧数据标了 overdue，也不能推定逾期）。
        val all = monthlyPeriods(9L, d(2026, 9, 22), List(24) { 20000L }, firstId = 9000L)
        val periods = all.mapIndexed { i, p -> if (i < 3) p.copy(needsReview = true, overdue = i < 2) else p }
        val old = planState(
            planId = 9L, title = "相机", legacy = true, periods = periods,
            note = "", totalPeriods = 24, startEpochDay = d(2026, 9, 22)
        ).copy(needsReview = true, historicalPeriods = 0) // 旧计划的历史期次已物化在 periods 里，不再另计 historicalPeriods
        val p = product(debt = 456005L, plans = listOf(old))

        // 历史待核不计逾期、不当作“下次还款”
        assertEquals(0, m6PlanProgress(old).overduePeriods)
        assertEquals(0, m6PlanOverdueCount(old))
        assertTrue(m6NeedsScheduleReview(old, today))
        val next = m6NextDue(p, emptyList(), today)
        assertNotNull(next)
        assertEquals(d(2026, 12, 22), next!!.dueEpochDay) // 跳过 9/10/11 月历史待核，取 12 月
        assertFalse(next.overdue)

        // 仍计入未来账单/待还合计（Δ 守恒），但标“历史待核”而不是“逾期”
        val summary = m6FutureBillSummary(p, emptyList(), today)
        assertEquals(24, summary.months.size)
        assertEquals(24 * 20000L, summary.totalCents)
        assertEquals(-23_995L, summary.differenceCents) // 待还 4,560.05 比账单 4,800.00 少 ¥239.95
        assertTrue(m6BillCheckNote(summary).contains("多 ¥239.95"))
        val rows = m6BillPreviewRows(summary.months)
        // 9–11 月（历史待核）单独一组；2026-12 至 2028-08 连续 21 个月同额同状态 → 合并为跨年区间
        assertEquals(2, rows.size)
        assertEquals("2026 年 9–11 月（历史待核）", rows[0].label)
        assertEquals("¥200.00 × 3", rows[0].amountText)
        assertFalse(rows[0].overdueAny)
        assertTrue(rows[0].pastAny)
        assertEquals("2026 年 12 月至 2028 年 8 月", rows[1].label)
        assertEquals("¥200.00 × 21", rows[1].amountText)
        assertFalse(rows[1].pastAny)
        assertEquals(24 * 20000L, rows.sumOf { it.totalCents })

        // 排期修正默认值：剩余 = 未到期未还期数 21（2026-12-22 起），取消虚假逾期
        val def = m6PlanCorrectionDefaults(old, today)
        assertEquals(24, def.totalPeriods)
        assertEquals(21, def.remainingPeriods)
        assertEquals(d(2026, 12, 22), def.firstDueEpochDay)
        // 逐月金额仍逐期列出（历史待核月给“历史待核”标签）
        val oldPeriod = all.first()
        assertEquals("历史待核", m6BillLineStatus(M6BillLine(oldPeriod.period.dueDate, "x", 20000L, M6BillLine.KIND_PERIOD, overdue = false, pastDue = true)))
        assertEquals("已过期", m6BillLineStatus(M6BillLine(oldPeriod.period.dueDate, "x", 20000L, M6BillLine.KIND_PERIOD, overdue = true, pastDue = true)))
        assertNull(m6BillLineStatus(M6BillLine(oldPeriod.period.dueDate, "x", 20000L, M6BillLine.KIND_PERIOD, overdue = false, pastDue = false)))
    }

    // ------------------------------------------------------------ 可拆分余额 / 备注 / 欠款变化文案

    @Test fun availableToSplit() {
        // 纯期初欠款 4,560.05：全部可拆分
        assertEquals(456005L, m6AvailableToSplitCents(product(debt = 456005L)))
        // 已有相机分期 4,200.00：剩余 360.05 可拆分
        val jd = jdProduct()
        assertEquals(0L, m6AvailableToSplitCents(jd)) // 两张计划已解释全部欠款 4,560.05 − 4,560.05 = 0
        val cameraOnly = product(debt = 456005L, plans = jdPlans().take(1))
        assertEquals(36005L, m6AvailableToSplitCents(cameraOnly))
        // 期初应还 185 + 未出账 36：185 为待拆分（欠款 221 − 185 账单 − 36 未出账）
        val hb = product(
            debt = 22100L, unbilled = 3600L,
            bills = listOf(billState(1L, d(2026, 12, 31), 18500L, note = "M6_OPENING_DUE 期初余额中本期应还"))
        )
        assertEquals(0L, m6AvailableToSplitCents(hb))
        // 纯期初 + 未出账：欠款 221 中 185 为未拆分期初
        val ob = product(debt = 22100L, unbilled = 3600L)
        assertEquals(18500L, m6AvailableToSplitCents(ob))
        // 超额/负差额 → 0
        assertEquals(0L, m6AvailableToSplitCents(product(debt = 10000L, bills = listOf(billState(1L, d(2027, 1, 22), 20000L)))))
    }

    @Test fun friendlyPlanNoteHidesInternalMarkers() {
        assertEquals(
            "补录计划：原始总期数 24 期；剩余 21 期；只拆分明细，不新增消费、不补造历史还款。",
            m6FriendlyPlanNote("M6_BACKFILL:total=24;remain=21;past=3")
        )
        assertEquals(
            "补录计划：原始总期数 6 期；剩余 6 期；只拆分明细，不新增消费、不补造历史还款。",
            m6FriendlyPlanNote("M6_BACKFILL:total=6;remain=6;past=0")
        )
        assertTrue(m6FriendlyPlanNote("M6_BACKFILL:total=3;remain=3;M6_SCHEDULE_HASH=abcd")!!.contains("补录计划"))
        assertTrue(m6FriendlyPlanNote("M6_SCHEDULE_HASH=abc;dueDay=22")!!.contains("账单月度排期导入"))
        assertEquals("之前已欠余额中本期应还。", m6FriendlyPlanNote("M6_OPENING_DUE 期初余额中本期应还"))
        assertEquals("历史分期补录", m6FriendlyPlanNote("历史分期补录"))
        assertNull(m6FriendlyPlanNote("  "))
    }

    @Test fun debtDeltaText_usesProductShortName() {
        val jd = product(name = "京东白条", type = CreditProductType.BAITIAO)
        assertEquals("欠款不变", m6DebtDeltaText(jd, 0L))
        assertEquals("白条减少 ¥360.05", m6DebtDeltaText(jd, -36005L))
        assertEquals("白条增加 ¥10.00", m6DebtDeltaText(jd, 1000L))
        val hb = product(name = "花呗", type = CreditProductType.HUABEI)
        assertEquals("花呗减少 ¥185.00", m6DebtDeltaText(hb, -18500L))
        val custom = product(name = "其他", type = CreditProductType.CUSTOM)
        assertEquals("欠款减少 ¥1.00", m6DebtDeltaText(custom, -100L))
        assertEquals("京东白条", m6CreditTypeLabel(CreditProductType.BAITIAO))
    }

    @Test fun monthlyTitle_byType() {
        assertEquals("花呗月付", m6MonthlyTitle(product(name = "花呗", type = CreditProductType.HUABEI)))
        assertEquals("美团月付", m6MonthlyTitle(product(name = "美团月付", type = CreditProductType.MEITUAN)))
        assertEquals("招行月付", m6MonthlyTitle(product(name = "招行", type = CreditProductType.CUSTOM)))
        assertEquals("我的月付", m6MonthlyTitle(product(name = "我的月付", type = CreditProductType.CUSTOM)))
    }

    // ------------------------------------------------------------ 月付可指定上限 / 稍后设置保留已有到期日

    @Test fun validateMonthlyInputs_respectsMaxDueAndKeepsExistingOpeningDate() {
        val expected = d(2027, 1, 10)
        // 欠款 221（期初 185 + 未出账 36）：可指定上限 = 185；填 200 被拒绝（否则未出账重复）
        val over = m6ValidateMonthlyInputs(
            rule = CreditRepaymentRule.NATURAL_MONTH, statementDayText = "", repaymentDayText = "10",
            currentDueText = "200", expectedDueEpochDay = expected, debtCents = 22100, todayEpochDay = today,
            maxDueCents = 18500
        )
        assertNotNull(over.error)
        assertTrue(over.error!!.contains("可指定上限"))
        assertTrue(over.error!!.contains("¥185.00"))
        val ok = m6ValidateMonthlyInputs(
            rule = CreditRepaymentRule.NATURAL_MONTH, statementDayText = "", repaymentDayText = "10",
            currentDueText = "185", expectedDueEpochDay = expected, debtCents = 22100, todayEpochDay = today,
            maxDueCents = 18500
        )
        assertNull(ok.error)
        assertEquals(18500L, ok.currentDueCents)

        // 稍后设置 + 已有期初应还账单（保留原到期日）→ 允许带金额，日期沿用已有到期日
        val unsetKeep = m6ValidateMonthlyInputs(
            rule = CreditRepaymentRule.UNSET, statementDayText = "", repaymentDayText = "",
            currentDueText = "185", expectedDueEpochDay = expected, debtCents = 18500, todayEpochDay = today
        )
        assertNull(unsetKeep.error)
        assertEquals(CreditRepaymentRule.UNSET, unsetKeep.rule)
        assertNull(unsetKeep.repaymentDay)
        assertEquals(18500L, unsetKeep.currentDueCents)
        assertEquals(expected, unsetKeep.currentDueEpochDay)
    }

    // ------------------------------------------------------------ 纠正错账（fix）映射

    private fun correctionPreview(
        action: CreditCorrectionAction,
        allowed: Boolean = true,
        blockers: List<String> = emptyList(),
        refs: List<CreditCorrectionRef> = emptyList(),
        alreadyApplied: Boolean = false,
        debtBefore: Long = 492010L,
        debtAfter: Long = 456005L,
        unbilledBefore: Long = 0L,
        unbilledAfter: Long = 0L,
        currentDueBefore: Long = 0L,
        currentDueAfter: Long = 0L,
        cashBefore: Long = 100000L,
        cashAfter: Long = 100000L,
        deltaBefore: Long = 0L,
        deltaAfter: Long = 0L,
        message: String = ""
    ): CreditCorrectionPreview = CreditCorrectionPreview(
        action = action, productId = 1L, productName = "京东白条", title = "示例外套",
        allowed = allowed, blockers = blockers, relatedRefs = refs,
        debtBeforeCents = debtBefore, debtAfterCents = debtAfter,
        unbilledBeforeCents = unbilledBefore, unbilledAfterCents = unbilledAfter,
        currentDueBeforeCents = currentDueBefore, currentDueAfterCents = currentDueAfter,
        cashBeforeCents = cashBefore, cashAfterCents = cashAfter,
        deltaBeforeCents = deltaBefore, deltaAfterCents = deltaAfter,
        alreadyApplied = alreadyApplied, message = message
    )

    @Test fun fixDebtLabelAndDeltaText() {
        val jd = product(name = "京东白条", type = CreditProductType.BAITIAO)
        assertEquals("白条欠款", m6FixDebtLabel(jd))
        assertEquals("花呗欠款", m6FixDebtLabel(product(name = "花呗", type = CreditProductType.HUABEI)))
        assertEquals("美团月付欠款", m6FixDebtLabel(product(name = "美团月付", type = CreditProductType.MEITUAN)))
        assertEquals("欠款", m6FixDebtLabel(product(name = "自定义", type = CreditProductType.CUSTOM)))
        // 欠款变化（fix.png：白条减少 ¥360.05 / 欠款不变）
        assertEquals("白条减少 ¥360.05", m6DebtDeltaText(jd, -36005L))
        assertEquals("欠款不变", m6DebtDeltaText(jd, 0L))
    }

    @Test fun fixActionSubtitle_matchesFixDesign() {
        val jd = product(name = "京东白条", type = CreditProductType.BAITIAO)
        // 取消分期保留消费：欠款不变，退回未出账 +¥360.05
        val cancel = correctionPreview(
            action = CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE,
            debtBefore = 492010L, debtAfter = 492010L,
            unbilledBefore = 0L, unbilledAfter = 36005L,
            deltaBefore = 0L, deltaAfter = 0L
        )
        assertEquals("欠款不变，退回未出账 ¥360.05", m6FixActionSubtitle(jd, cancel.action, cancel))
        // 无主消费的补录计划：只移除排期
        val cancelLegacy = correctionPreview(
            action = CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE,
            debtBefore = 456005L, debtAfter = 456005L,
            unbilledBefore = 0L, unbilledAfter = 0L,
            deltaBefore = 0L, deltaAfter = 36005L
        )
        assertEquals("欠款不变，仅移除分期排期", m6FixActionSubtitle(jd, cancelLegacy.action, cancelLegacy))
        // 记重了撤销整笔：白条减少 ¥360.05
        val reverse = correctionPreview(action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE)
        assertEquals("白条减少 ¥360.05", m6FixActionSubtitle(jd, reverse.action, reverse))
        // 改为已有欠款明细：白条减少 ¥360.05
        val convert = correctionPreview(action = CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY)
        assertEquals("白条减少 ¥360.05", m6FixActionSubtitle(jd, convert.action, convert))
        // 已是已有欠款明细、无需变更
        val convertNoop = correctionPreview(
            action = CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY,
            debtBefore = 456005L, debtAfter = 456005L,
            unbilledBefore = 0L, unbilledAfter = 0L,
            currentDueBefore = 0L, currentDueAfter = 0L,
            deltaBefore = 0L, deltaAfter = 0L, alreadyApplied = true
        )
        assertEquals("已处理，无需重复操作", m6FixActionSubtitle(jd, convertNoop.action, convertNoop))
        // 不可执行：返回首个拒绝原因
        val blocked = correctionPreview(
            action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
            allowed = false,
            blockers = listOf("已有期次还款，不能整笔撤销；请先处理还款", "存在活动还款分配"),
            message = "已有期次还款，不能整笔撤销；请先处理还款；存在活动还款分配"
        )
        val sub = m6FixActionSubtitle(jd, blocked.action, blocked)
        assertTrue(sub.startsWith("暂不能执行："))
        assertTrue(sub.contains("已有期次还款"))
        // 只展示首个拒绝原因（完整 blockers 在预览页逐条列出）
        assertFalse(sub.contains("存在活动还款分配"))
    }

    @Test fun fixPreviewRows_showBeforeAfterForDebtUnbilledDueCashAndDelta() {
        val jd = product(name = "京东白条", type = CreditProductType.BAITIAO)
        val reverse = correctionPreview(
            action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
            debtBefore = 492010L, debtAfter = 456005L,
            unbilledBefore = 36005L, unbilledAfter = 0L,
            currentDueBefore = 36005L, currentDueAfter = 0L,
            cashBefore = 100000L, cashAfter = 100000L,
            deltaBefore = -23995L, deltaAfter = 0L
        )
        val rows = m6FixPreviewRows(jd, reverse).toMap()
        assertEquals("白条欠款", m6FixPreviewRows(jd, reverse)[0].first)
        assertEquals("¥4,920.10 → ¥4,560.05", rows["白条欠款"])
        assertEquals("¥360.05 → ¥0.00", rows["未出账"])
        assertEquals("¥360.05 → ¥0.00", rows["当月待还"])
        assertEquals("¥0.00（不变）", rows["现金变化"])
        assertEquals("−¥239.95 → ¥0.00", rows["待核差额"])
        assertEquals(5, rows.size)

        // 未出账/当月待还不变时只显示当前值；现金变化显示前后
        val cancel = correctionPreview(
            action = CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE,
            debtBefore = 492010L, debtAfter = 492010L,
            unbilledBefore = 0L, unbilledAfter = 36005L,
            currentDueBefore = 50000L, currentDueAfter = 10101L,
            cashBefore = 100000L, cashAfter = 95000L,
            deltaBefore = 0L, deltaAfter = 0L
        )
        val rows2 = m6FixPreviewRows(jd, cancel).toMap()
        assertEquals("¥4,920.10", rows2["白条欠款"])
        assertEquals("¥0.00 → ¥360.05", rows2["未出账"])
        assertEquals("¥500.00 → ¥101.01", rows2["当月待还"])
        assertEquals("¥1,000.00 → ¥950.00", rows2["现金变化"])
        assertEquals("¥0.00", rows2["待核差额"])
    }

    @Test fun fixRefsAndResultToast() {
        val blocking = CreditCorrectionRef(kind = "REPAYMENT", refId = 3L, label = "还款 #3", blocking = true)
        assertEquals("还款：还款 #3（需先处理）", m6FixRefText(blocking))
        val nonBlocking = CreditCorrectionRef(kind = "ADJUSTMENT", refId = 4L, label = "调整 #4", blocking = false)
        assertEquals("调整：调整 #4", m6FixRefText(nonBlocking))
        assertEquals("期次还款分配", m6FixRefKindLabel(CreditCorrectionRef(kind = "PERIOD_ALLOCATION", refId = 1L, label = "x")))
        assertEquals("退款", m6FixRefKindLabel(CreditCorrectionRef(kind = "REFUND", refId = 1L, label = "x")))
        assertEquals("已并入账单", m6FixRefKindLabel(CreditCorrectionRef(kind = "BILL_INCLUSION", refId = 1L, label = "x")))
        // 已处理过：不重复提示成功变更，并且不出现「幂等」等内部术语
        val idem = m6FixResultToast(CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, true, "x")
        assertEquals("「改为已有欠款明细」已处理过，无需重复操作", idem)
        assertFalse(idem.contains("幂等"))
        assertFalse(idem.contains("无重复变更"))
        assertFalse(idem.contains("已执行"))
        // 正常执行：优先使用数据层消息；空消息用动作名兜底
        assertEquals(
            "已改为已有欠款明细；待还与未来账单已刷新",
            m6FixResultToast(CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, false, "已改为已有欠款明细；待还与未来账单已刷新")
        )
        assertTrue(m6FixResultToast(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, false, "").contains("记重了，撤销整笔"))
    }

    @Test fun userFacingCopy_hasNoInternalJargon() {
        // M6.1 文案整改：用户可见纯函数输出不得出现内部术语/验收口吻/内部标记。
        val jd = product(name = "京东白条", type = CreditProductType.BAITIAO)
        val reverse = correctionPreview(
            action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
            unbilledBefore = 36005L, unbilledAfter = 0L,
            currentDueBefore = 36005L, currentDueAfter = 0L,
            deltaBefore = -23995L, deltaAfter = 0L
        )
        val blocked = correctionPreview(
            action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
            allowed = false, blockers = listOf("存在关联还款"), message = "存在关联还款"
        )
        val samples = listOf(
            m6FixResultToast(CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, true, ""),
            m6FixResultToast(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, false, ""),
            m6FriendlyPlanNote("M6_BACKFILL:total=24;remain=21;past=3")!!,
            m6FriendlyPlanNote("M6_SCHEDULE_HASH=abc;dueDay=22")!!,
            m6FriendlyPlanNote("M6_OPENING_DUE 期初余额中本期应还")!!,
            m6FixActionSubtitle(jd, CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, reverse),
            m6FixActionSubtitle(jd, CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, blocked),
            m6FixPreviewRows(jd, reverse).joinToString(" ") { "${it.first}=${it.second}" }
        )
        val forbidden = listOf(
            "幂等", "审计", "独立试算", "窗口内", "覆盖说明", "M6_", "只读", "数据层", "仓库",
            "验收", "设计稿", "流水", "口径", "复算", "fixture", "演示", "样例", "不可执行", "阻止"
        )
        samples.forEach { s ->
            forbidden.forEach { term ->
                assertFalse("用户可见文案不应出现「$term」：$s", s.contains(term))
            }
        }
    }
}

/** 测试内独立实现的等额拆分（首期吸收尾差），避免依赖 core 的实现细节。 */
private object MonthlyCreditScheduleTestHelper {
    fun split(totalCents: Long, periods: Int): List<Long> {
        val base = totalCents / periods
        val rem = totalCents % periods
        return List(periods) { if (it == 0) base + rem else base }
    }
}
