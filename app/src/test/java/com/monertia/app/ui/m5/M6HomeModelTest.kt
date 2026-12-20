package com.monertia.app.ui.m5

import com.monertia.app.data.AccountView
import com.monertia.app.data.DashboardState
import com.monertia.app.data.M6_OPENING_DUE_PREFIX
import com.monertia.app.data.TxListItem
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.model.AccountKind
import com.monertia.core.model.BudgetCycle
import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.CreditBill
import com.monertia.core.model.CreditBillState
import com.monertia.core.model.CreditEngineResult
import com.monertia.core.model.CreditInstallmentPeriod
import com.monertia.core.model.CreditInstallmentPlan
import com.monertia.core.model.CreditPeriodState
import com.monertia.core.model.CreditPlanState
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.CreditProfile
import com.monertia.core.model.CreditState
import com.monertia.core.model.CreditTotals
import com.monertia.core.model.CreditUnbilledState
import com.monertia.core.model.LedgerTransaction
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * M6 今日页纯展示模型测试（合成数据，无真实账单/商户）：
 * 状态映射（skip / estimated / over / negative quota gap / coverage）、金额与日期文案、
 * 进度条几何（沿用 M5BudgetVisual 语义）、金额字号适配、今天的记录、还款安排行与路由目标。
 */
class M6HomeModelTest {
    private val today: Long = LocalDate.of(2026, 12, 16).toEpochDay()

    private fun day(y: Int, m: Int, d: Int): Long = LocalDate.of(y, m, d).toEpochDay()

    private fun noonMs(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, min).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    // ---------------- fixtures ----------------

    private fun snapshot(
        status: BudgetStatus = BudgetStatus.ACTIVE,
        used: Long = 3_250L,
        quota: Long = 10_000L,
        remaining: Long? = null,
        available: Long = 146_750L,
        daysLeft: Int = 15,
        estimate: Boolean = false,
        partial: Boolean = false,
        note: String = "",
        skip: Boolean = false,
        coverageRangeLabel: String = "",
        futureDueCents: Long = 0L,
        quotaOverride: Long? = null,
        remainingOverride: Long? = null
    ): BudgetSnapshot {
        val q = quotaOverride ?: quota
        val r = remainingOverride ?: remaining ?: (q - used)
        return BudgetSnapshot(
            status = status, cycleId = if (skip) null else 1L, epochDay = today, daysLeft = daysLeft,
            cashCents = 150_000L, creditNetCents = 0L, availableCents = available,
            emergencyCents = 0L, reserveCents = 0L, freeCents = 150_000L,
            planCents = q, spentCents = used, remainingCents = r,
            plan = null, planIsNew = false, recalcRequired = false, creditAccounts = emptyList(),
            m6TodaySpentCents = used,
            m6ReferenceQuotaCents = q,
            m6TodayRemainingCents = r,
            m6AvailableCents = available,
            m6CoveragePartial = partial,
            m6CoverageNote = note,
            m6SkipBudget = skip,
            m6Estimate = estimate,
            m6CoverageRangeLabel = coverageRangeLabel,
            m6FutureDueCents = futureDueCents
        )
    }

    private fun state(
        budget: BudgetSnapshot? = null,
        cycle: BudgetCycle? = null,
        skip: Boolean = false,
        credit: CreditEngineResult? = null,
        recent: List<TxListItem> = emptyList(),
        accountViews: List<AccountView> = emptyList()
    ): DashboardState = DashboardState(
        onboarded = true, budget = budget, cycle = cycle, credit = credit,
        budgetSkipped = skip, recentTransactions = recent, accountViews = accountViews
    )

    // ---------------- 首页状态映射 ----------------

    @Test fun normalBudget_showsSpendableRemainingAndCopy() {
        val v = m6HomeVisual(state(budget = snapshot(used = 3_250, quota = 10_000), cycle = BudgetCycle(1, today, today + 14)), today)
        assertFalse(v.skip)
        assertFalse(v.over)
        assertFalse(v.estimated)
        assertEquals("今天还能花", v.title)
        assertEquals("12 月 16 日 周三", v.dateText)
        assertEquals("¥67.50", v.amountText)
        assertEquals(6_750L, v.amountCents)
        assertTrue(v.amountKnown)
        assertEquals("已花 ¥32.50", v.usedText)
        assertEquals("参考额度 ¥100.00", v.quotaText)
        assertEquals("¥1,467.50", v.availableText)
        assertEquals("还需支撑 15 天", v.daysText)
        assertNull(v.coverageChip)
        assertEquals("", v.coverageNote)
        assertEquals("", v.skipHint)
        assertEquals(6_750L, v.remainingCents)
        assertEquals(3_250L, v.usedCents)
        assertEquals(10_000L, v.quotaCents)
        // 进度几何 = used / quota
        assertNotNull(v.bar)
        assertEquals(0.325f, v.bar!!.inkRatio, 0.0001f)
        assertEquals(0f, v.bar!!.overRatio, 0.0001f)
        assertNull(v.bar!!.markerRatio)
        assertEquals(0.325f, v.progressValue!!, 0.0001f)
        assertTrue(v.progressDescription.contains("今天还能花 ¥67.50"))
    }

    @Test fun overBudget_showsGapWithOverTitleAndOverBarGeometry() {
        // 已花 ¥150.00 / 参考额度 ¥100.00 → 缺口 ¥50.00（超出额度 50%）。
        val v = m6HomeVisual(state(budget = snapshot(used = 15_000, quota = 10_000)), today)
        assertTrue(v.over)
        assertEquals("今天已超出", v.title)
        assertEquals("¥50.00", v.amountText)
        assertEquals(5_000L, v.amountCents)
        assertEquals("已花 ¥150.00", v.usedText)
        assertEquals("参考额度 ¥100.00", v.quotaText)
        assertNotNull(v.bar)
        // 额度内 100/150，缺口 50/150，刻度在额度边界
        assertEquals(100f / 150f, v.bar!!.inkRatio, 0.0001f)
        assertEquals(50f / 150f, v.bar!!.overRatio, 0.0001f)
        assertEquals(100f / 150f, v.bar!!.markerRatio!!, 0.0001f)
        assertTrue(v.progressValue!! == 1f)
        assertTrue(v.progressDescription.contains("今天已超出 ¥50.00"))
        assertTrue(v.progressDescription.contains("超出额度 50%"))
    }

    @Test fun negativeQuotaWithNoSpend_showsGapNotSpendable() {
        // quota=-120.00, used=0 → 缺口 120.00：不能显示“今天还能花 ¥120.00”。
        val v = m6HomeVisual(state(budget = snapshot(used = 0L, quotaOverride = -12_000L)), today)
        assertTrue(v.over)
        assertFalse(v.skip)
        assertEquals("今天已超出", v.title)
        assertEquals("¥120.00", v.amountText)
        assertEquals(12_000L, v.amountCents)
        assertEquals("已花 ¥0.00", v.usedText)
        assertEquals("参考额度 −¥120.00", v.quotaText)
        assertNotNull(v.bar)
        assertEquals(0f, v.bar!!.inkRatio, 0.0001f)
        assertEquals(1f, v.bar!!.overRatio, 0.0001f)
        assertEquals(0f, v.bar!!.markerRatio!!, 0.0001f)
        assertEquals(1f, v.progressValue!!, 0.0001f)
        assertFalse(v.progressDescription.contains("今天还能花"))
        assertTrue(v.progressDescription.contains("今天已超出 ¥120.00"))
    }

    @Test fun negativeQuotaWithSpend_stillGap() {
        // quota=-20, used=30 → remaining=-50 → 缺口 50；额度内 0，整条缺口色。
        val v = m6HomeVisual(state(budget = snapshot(used = 3_000L, quotaOverride = -2_000L, remainingOverride = -5_000L)), today)
        assertTrue(v.over)
        assertEquals("今天已超出", v.title)
        assertEquals("¥50.00", v.amountText)
        assertEquals(0f, v.bar!!.inkRatio, 0.0001f)
        assertEquals(1f, v.bar!!.overRatio, 0.0001f)
        assertEquals(0f, v.bar!!.markerRatio!!, 0.0001f)
    }

    @Test fun zeroQuotaWithSpend_isOverWithFullGap() {
        val v = m6HomeVisual(state(budget = snapshot(used = 3_000L, quotaOverride = 0L, remainingOverride = -3_000L)), today)
        assertTrue(v.over)
        assertEquals("今天已超出", v.title)
        assertEquals("¥30.00", v.amountText)
        assertEquals(0f, v.bar!!.inkRatio, 0.0001f)
        assertEquals(1f, v.bar!!.overRatio, 0.0001f)
        assertEquals(0f, v.bar!!.markerRatio!!, 0.0001f)
    }

    @Test fun zeroQuotaNoSpend_isEmptyTrackAndZeroSpendable() {
        val v = m6HomeVisual(state(budget = snapshot(used = 0L, quotaOverride = 0L, remainingOverride = 0L)), today)
        assertFalse(v.over)
        assertEquals("今天还能花", v.title)
        assertEquals("¥0.00", v.amountText)
        assertEquals("参考额度 ¥0.00", v.quotaText)
        assertEquals(0f, v.bar!!.inkRatio, 0.0001f)
        assertEquals(0f, v.bar!!.overRatio, 0.0001f)
        assertNull(v.bar!!.markerRatio)
        assertEquals(0f, v.progressValue!!, 0.0001f)
    }

    @Test fun netRefund_showsNegativeSpentAndExtraRemaining() {
        val v = m6HomeVisual(state(budget = snapshot(used = -500L, quota = 10_000L)), today)
        assertFalse(v.over)
        assertEquals("今天还能花", v.title)
        assertEquals("¥105.00", v.amountText)
        assertEquals("已花 −¥5.00", v.usedText)
        assertEquals(0f, v.bar!!.inkRatio, 0.0001f)
        assertNull(v.bar!!.markerRatio)
    }

    @Test fun estimatedBudget_showsEstimateChipAndCoverageNote() {
        val note = "信用资料待完善：仅按已知现金与本期应还估算，未知欠款未计为 0"
        val auto = m6HomeVisual(
            state(budget = snapshot(estimate = true, partial = true, note = note, used = 3_250, quota = 10_000)), today
        )
        assertTrue(auto.estimated)
        assertTrue(auto.over.not())
        assertEquals("今天还能花", auto.title)
        assertEquals("按已知支出估算", auto.coverageChip)
        assertEquals(note, auto.coverageNote)

        val fullReserve = m6HomeVisual(
            state(budget = snapshot(status = BudgetStatus.ESTIMATED, estimate = true, partial = true, note = "按已知欠款保守估算：仅预留已录入的到期义务", used = 0, quota = 5_000)), today
        )
        assertTrue(fullReserve.estimated)
        assertEquals("按已知支出估算", fullReserve.coverageChip)

        val complete = m6HomeVisual(
            state(budget = snapshot(estimate = false, partial = false, note = "")), today
        )
        assertFalse(complete.estimated)
        assertNull(complete.coverageChip)
        assertEquals("", complete.coverageNote)
    }

    @Test fun skipBudget_showsTodaySpentNoBarAndSetReferenceEntry() {
        val v = m6HomeVisual(
            state(budget = snapshot(status = BudgetStatus.NOT_STARTED, used = 3_250, quotaOverride = 0L, remainingOverride = 0L, available = 0L, daysLeft = 0, skip = true), skip = true),
            today
        )
        assertTrue(v.skip)
        assertFalse(v.skipEnded)
        assertFalse(v.over)
        assertEquals("今天已花", v.title)
        assertEquals("¥32.50", v.amountText)
        assertEquals(3_250L, v.amountCents)
        assertNull(v.bar)
        assertNull(v.progressValue)
        assertEquals("", v.availableText)
        assertEquals("已花 ¥32.50", v.usedText)
        assertEquals("", v.quotaText)
        assertNull(v.coverageChip)
        assertTrue(v.skipHint.contains("还没设置参考额度"))
        assertEquals("今天已花 ¥32.50，尚未设置参考额度", v.progressDescription)
    }

    @Test fun cycleEnded_keepsSkipLayoutButShowsEndedHint() {
        val v = m6HomeVisual(
            state(budget = snapshot(status = BudgetStatus.CYCLE_ENDED, used = 2_000, quotaOverride = 0L, remainingOverride = 0L, available = 0L, daysLeft = 0, skip = true)),
            today
        )
        assertTrue(v.skip)
        assertTrue(v.skipEnded)
        assertEquals("今天已花", v.title)
        assertEquals("¥20.00", v.amountText)
        assertNull(v.bar)
        assertTrue(v.skipHint.contains("当前周期已结束"))
        assertTrue(v.skipHint.contains("设置新的资金与天数"))
    }

    @Test fun skipWithoutSnapshot_isUnknownNotZero() {
        val v = m6HomeVisual(state(budget = null, skip = true), today)
        assertTrue(v.skip)
        assertEquals("今天已花", v.title)
        assertEquals("—", v.amountText)
        assertFalse(v.amountKnown)
        assertEquals(0L, v.amountCents)
        assertNull(v.bar)
    }

    @Test fun amountFontShrinksForLongAmountsNarrowWidthAndLargeFont() {
        val normal = m6AmountFontSp("¥67.50", 346f, 1f)
        assertEquals(56f, normal, 0.001f)
        val at320 = m6AmountFontSp("¥67.50", 276f, 1f)
        assertEquals(56f, at320, 0.001f) // 6 chars still fits at 56sp
        // 很长的金额在 320dp 下必须缩小，且按 0.6em/字符估算不超过可用宽度（未触下限时）。
        val long = "¥12,345,678.90"
        val longAt320 = m6AmountFontSp(long, 276f, 1f)
        assertTrue(longAt320 < at320)
        assertTrue(long.length * longAt320 * 1f * 0.60f <= 276f + 0.5f)
        // 放大字体：字号继续下降，屏幕上占宽不超过可用宽度。
        val bigFont = m6AmountFontSp("¥67.50", 276f, 2f)
        assertTrue(bigFont < at320)
        assertTrue("¥67.50".length * bigFont * 2f * 0.60f <= 276f + 0.5f)
        assertTrue(m6AmountLineHeightSp(normal) > normal)
    }

    @Test fun editableYuanAndQuotaPreview() {
        assertEquals("1467.50", m6EditableYuan(146_750L))
        assertEquals("100.00", m6EditableYuan(10_000L))
        assertEquals("0.05", m6EditableYuan(5L))

        assertEquals(10_000L, m6DailyQuotaPreview(150_000L, 15))
        assertEquals(33_333L, m6DailyQuotaPreview(100_000L, 3))
        assertEquals(0L, m6DailyQuotaPreview(0L, 15))
        assertNull(m6DailyQuotaPreview(150_000L, 0))
        assertNull(m6DailyQuotaPreview(-1L, 15))
        assertNull(m6DailyQuotaPreview(150_000L, 3661))

        assertEquals("¥100.00", m6QuotaPreviewText(150_000L, 15))
        assertEquals("¥—", m6QuotaPreviewText(null, 15))
        assertEquals("¥—", m6QuotaPreviewText(150_000L, null))
        assertEquals("¥—", m6QuotaPreviewText(150_000L, 0))
    }

    @Test fun currentCashAndDaysPrefill() {
        val views = listOf(
            AccountView(id = 1, name = "我的现金", kind = AccountKind.CASH, type = com.monertia.app.data.ManageAccountType.CASH, balanceCents = 120_000L, isDefault = true),
            AccountView(id = 2, name = "工资卡", kind = AccountKind.CASH, type = com.monertia.app.data.ManageAccountType.BANK, balanceCents = 26_750L, isDefault = false),
            AccountView(id = 3, name = "旧卡", kind = AccountKind.CASH, type = com.monertia.app.data.ManageAccountType.OTHER, balanceCents = 99_999L, isDefault = false, archived = true),
            AccountView(id = 4, name = "花呗", kind = AccountKind.CREDIT, type = com.monertia.app.data.ManageAccountType.OTHER, balanceCents = -18_500L, isDefault = false)
        )
        assertEquals(146_750L, m6CurrentCashCents(state(accountViews = views)))
        assertEquals(15, m6CurrentDays(state(cycle = BudgetCycle(1, today, today + 14)), today))
        assertEquals(1, m6CurrentDays(state(cycle = BudgetCycle(1, today, today)), today))
        assertEquals(15, m6CurrentDays(state(), today)) // 无周期默认 15 天
    }

    // ---------------- 今天的记录 ----------------

    private fun tx(
        id: Long,
        amount: Long,
        at: Long,
        type: TxType = TxType.EXPENSE_CASH,
        merchant: String? = "合成商户$id",
        channel: String? = null,
        category: String? = "餐饮",
        status: TxStatus = TxStatus.POSTED,
        historical: Boolean = false,
        source: String = "MANUAL"
    ): TxListItem = TxListItem(
        id = id, type = type, amountCents = amount, merchant = merchant, channel = channel,
        category = category, occurredAt = at, status = status, fundingLabels = listOf("DAILY"),
        sourceCount = 1, note = "", historicalOnly = historical, source = source
    )

    @Test fun todayRecords_filtersOtherDaysReversedAndHistorical_sortsDesc() {
        val morning = tx(1, 1_450, noonMs(2026, 12, 16, 8, 30), channel = "微信支付", category = "咖啡")
        val noon = tx(2, 1_800, noonMs(2026, 12, 16, 12, 8), channel = null, category = "餐饮")
        val yesterday = tx(3, 500, noonMs(2026, 12, 15, 23, 59))
        val reversed = tx(4, 900, noonMs(2026, 12, 16, 9, 0), status = TxStatus.REVERSED)
        val hist = tx(5, 700, noonMs(2026, 12, 16, 10, 0), historical = true)
        val records = m6TodayRecords(listOf(morning, noon, yesterday, reversed, hist), today)
        assertEquals(listOf(2L, 1L), records.map { it.id })
        assertEquals("微信支付 · 08:30", m6TxSubtitle(morning))
        assertEquals("手动记账 · 12:08", m6TxSubtitle(noon))
    }

    // ---------------- 还款安排 ----------------

    private fun profile(
        accountId: Long,
        name: String,
        type: CreditProductType = CreditProductType.CUSTOM,
        rule: CreditRepaymentRule = CreditRepaymentRule.UNSET,
        repaymentDay: Int? = null,
        statementDay: Int? = null,
        currentDueCents: Long? = null,
        currentDueEpochDay: Long? = null
    ) = CreditProfile(
        accountId = accountId, displayName = name, productType = type,
        repaymentRule = rule.key, repaymentDay = repaymentDay, statementDay = statementDay,
        currentDueCents = currentDueCents, currentDueEpochDay = currentDueEpochDay
    )

    private fun billState(
        accountId: Long,
        billId: Long,
        dueDay: Long,
        amount: Long,
        note: String = "",
        overdue: Boolean = false
    ): CreditBillState = CreditBillState(
        bill = CreditBill(
            id = billId, creditAccountId = accountId, dueDate = dueDay, billAmountCents = amount,
            paidCents = 0, note = note
        ),
        effectiveDueCents = amount, paidCents = 0, outstandingCents = amount,
        overdue = overdue, inWindow = false,
        linkedPeriodIds = emptyList(), linkedTxIds = emptyList(),
        activeRefundAdjustmentsCents = 0, activeAllocationCents = 0
    )

    private fun planState(
        accountId: Long,
        planId: Long,
        title: String,
        outstanding: Long,
        periods: List<CreditPeriodState>,
        needsReview: Boolean = false,
        historicalPeriods: Int = 0
    ): CreditPlanState {
        val plan = CreditInstallmentPlan(
            id = planId, creditAccountId = accountId, title = title,
            principalCents = outstanding, totalDueCents = outstanding,
            totalPeriods = periods.size.coerceAtLeast(1),
            startEpochDay = periods.minOfOrNull { it.period.dueDate } ?: today,
            legacy = true
        )
        return CreditPlanState(
            plan = plan, periods = periods, grossCents = outstanding,
            effectiveTotalDueCents = outstanding, paidCents = 0, outstandingCents = outstanding,
            activeRefundAdjustmentsCents = 0, activeFeeLinksCents = 0, activeFeeLinkTxIds = emptyList(),
            voided = false, needsReview = needsReview, historicalPeriods = historicalPeriods
        )
    }

    private fun periodState(
        accountId: Long,
        planId: Long,
        title: String,
        index: Int,
        dueDay: Long,
        amount: Long,
        needsReview: Boolean = false,
        includedInBill: Boolean = false,
        overdue: Boolean = false
    ): CreditPeriodState {
        val period = CreditInstallmentPeriod(
            id = planId * 100 + index, planId = planId, creditAccountId = accountId,
            periodIndex = index, dueDate = dueDay, totalDueCents = amount
        )
        return CreditPeriodState(
            period = period, planTitle = title, effectiveDueCents = amount, paidCents = 0,
            outstandingCents = amount, overdue = overdue, inWindow = false,
            includedInBill = includedInBill, activeRefundAdjustmentsCents = 0,
            needsReview = needsReview
        )
    }

    private fun product(
        accountId: Long,
        name: String,
        profile: CreditProfile? = null,
        debt: Long = 0L,
        bills: List<CreditBillState> = emptyList(),
        periods: List<CreditPeriodState> = emptyList(),
        plans: List<CreditPlanState> = emptyList(),
        unbilled: List<CreditUnbilledState> = emptyList(),
        unbilledCents: Long = unbilled.sumOf { it.remainingCents },
        obligationCents: Long = debt
    ): CreditProductState = CreditProductState(
        accountId = accountId, name = name, profile = profile,
        netCents = -debt, debtCents = debt, prepaidCents = 0L,
        obligationBillsCents = bills.sumOf { it.outstandingCents },
        obligationPeriodsCents = periods.sumOf { it.outstandingCents },
        obligationCents = obligationCents, unbilledCents = unbilledCents, unallocatedCents = 0L,
        qRawCents = 0L, qEffCents = 0L, deltaCents = 0L, overdueCents = 0L,
        activeAllocations = emptyList(), refundAdjustments = emptyList(),
        bills = bills, plans = plans, periods = periods, unbilled = unbilled,
        dataComplete = false
    )

    private fun credit(vararg products: CreditProductState): CreditEngineResult {
        val debt = products.sumOf { it.debtCents }
        return CreditEngineResult(
            products = products.toList(),
            totals = CreditTotals(
                cashCents = 0L, creditNetCents = -debt, debtCents = debt, prepaidCents = 0L,
                obligationCents = products.sumOf { it.obligationCents },
                unbilledCents = products.sumOf { it.unbilledCents }, unallocatedCents = 0L,
                qRawCents = 0L, qEffCents = 0L, deltaCents = 0L, overdueCents = 0L, netWorthCents = 0L
            ),
            state = CreditState.INCOMPLETE, dataComplete = false, noneEligible = false,
            overviewConfirmed = false, hasCreditAccounts = products.isNotEmpty(),
            coverageDays = 30, hDays = 30, nextIncomeDateEpochDay = null,
            bills = emptyList(), plans = emptyList(), periods = emptyList(), unbilled = emptyList()
        )
    }

    private fun huabeiProduct(
        accountId: Long = 1L,
        debt: Long = 18_500L,
        openingDue: Long? = day(2027, 1, 10),
        openingCents: Long = 18_500L,
        periods: List<CreditPeriodState> = emptyList(),
        plans: List<CreditPlanState> = emptyList(),
        unbilled: List<CreditUnbilledState> = emptyList(),
        currentDueCents: Long? = null,
        currentDueEpochDay: Long? = null
    ): CreditProductState {
        val bills = if (openingDue != null && openingCents > 0L) {
            listOf(billState(accountId, 101L, openingDue, openingCents, note = "$M6_OPENING_DUE_PREFIX 期初余额中本期应还"))
        } else emptyList()
        return product(
            accountId = accountId, name = "花呗",
            profile = profile(
                accountId, "花呗", CreditProductType.HUABEI, CreditRepaymentRule.NATURAL_MONTH,
                repaymentDay = 10, currentDueCents = currentDueCents, currentDueEpochDay = currentDueEpochDay
            ),
            debt = debt, bills = bills, periods = periods, plans = plans, unbilled = unbilled,
            obligationCents = debt, unbilledCents = unbilled.sumOf { it.remainingCents }
        )
    }

    private fun baitiaoProduct(
        accountId: Long = 2L,
        periods: List<CreditPeriodState> = emptyList(),
        plans: List<CreditPlanState> = emptyList(),
        debt: Long = 0L
    ): CreditProductState {
        val planOutstanding = periods.sumOf { it.outstandingCents }
        return product(
            accountId = accountId, name = "京东白条",
            profile = profile(accountId, "京东白条", CreditProductType.BAITIAO),
            debt = if (debt > 0L) debt else planOutstanding,
            periods = periods, plans = plans, obligationCents = planOutstanding
        )
    }

    @Test fun huabeiRow_showsNextDueDateAndExpectedAmount() {
        val p = huabeiProduct()
        val rows = m6RepaymentRows(credit(p), today)
        assertEquals(1, rows.size)
        val r = rows.single()
        assertEquals("花呗", r.productName)
        assertEquals(M6BadgeStyle.HUABEI, r.style)
        assertEquals("花", r.badge)
        assertEquals("1 月 10 日 · 预计应还", r.subtitle)
        assertEquals("¥185.00", r.value)
        assertNull(r.valueSub)
        assertFalse(r.overdue)
        assertEquals(M6RepayDestination.MONTHLY_PAY, r.destination)
        assertEquals(day(2027, 1, 10), r.dueEpochDay)
    }

    @Test fun baitiaoRow_noDueThisMonth_showsNoPaymentAndNextDueWithAmount() {
        // 12 月无需还款；1 月 22 日两期（相机 200.00 + 示例外套 60.05）同日合并为 260.05。
        val jan = day(2027, 1, 22)
        val p1 = periodState(2L, 11L, "示例相机", 1, jan, 20_000L)
        val p2 = periodState(2L, 12L, "示例外套", 1, jan, 6_005L)
        val plans = listOf(
            planState(2L, 11L, "示例相机", 20_000L, listOf(p1)),
            planState(2L, 12L, "示例外套", 6_005L, listOf(p2))
        )
        val p = baitiaoProduct(periods = listOf(p1, p2), plans = plans)
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("京东白条", r.productName)
        assertEquals(M6BadgeStyle.JD, r.style)
        assertEquals("JD", r.badge)
        assertEquals("12 月无需还款", r.subtitle)
        assertEquals("1 月 22 日", r.value)
        assertEquals("¥260.05", r.valueSub)
        assertFalse(r.overdue)
        assertEquals(M6RepayDestination.INSTALLMENTS, r.destination)
        assertEquals(jan, r.dueEpochDay)
    }

    @Test fun baitiaoRow_withDueThisMonth_showsDateAndAggregatedAmount() {
        val dec = day(2026, 12, 22)
        val p1 = periodState(2L, 21L, "相机", 1, dec, 20_000L)
        val p2 = periodState(2L, 22L, "示例外套", 1, dec, 6_005L)
        val p = baitiaoProduct(periods = listOf(p1, p2), plans = listOf(planState(2L, 21L, "相机", 20_000L, listOf(p1))))
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("12 月 22 日 · 预计应还", r.subtitle)
        assertEquals("¥260.05", r.value)
        assertNull(r.valueSub)
        assertFalse(r.overdue)
    }

    @Test fun baitiaoRow_overdueConfirmedDue_isMarkedOverdue() {
        val dec = day(2026, 12, 10)
        val p1 = periodState(2L, 21L, "相机", 1, dec, 20_000L, overdue = true)
        val p = baitiaoProduct(periods = listOf(p1), plans = listOf(planState(2L, 21L, "相机", 20_000L, listOf(p1))))
        val r = m6RepaymentRows(credit(p), today).single()
        assertTrue(r.overdue)
        assertEquals("12 月 10 日 · 已逾期未还", r.subtitle)
        assertEquals("¥200.00", r.value)
    }

    @Test fun baitiaoRow_needsReviewOnly_showsHistoricalPendingNotOverdue() {
        // 旧账历史未知期次（needsReview）：不计逾期、不显示为本月应还/下次还款金额。
        val oct = day(2026, 10, 22)
        val p1 = periodState(2L, 31L, "旧相机计划", 1, oct, 20_000L, needsReview = true)
        val p = baitiaoProduct(
            periods = listOf(p1),
            plans = listOf(planState(2L, 31L, "旧相机计划", 20_000L, listOf(p1), needsReview = true, historicalPeriods = 1))
        )
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("历史待核", r.subtitle)
        assertEquals("待核对", r.value)
        assertNull(r.valueSub)
        assertFalse(r.overdue)
        assertNull(r.dueEpochDay)
        assertEquals(M6RepayDestination.INSTALLMENTS, r.destination)
    }

    @Test fun baitiaoRow_needsReviewPlusConfirmed_filtersHistoryAndKeepsConfirmedDue() {
        val oct = day(2026, 10, 22)
        val dec = day(2026, 12, 22)
        val old = periodState(2L, 41L, "旧相机计划", 1, oct, 20_000L, needsReview = true)
        val confirmed = periodState(2L, 41L, "旧相机计划", 2, dec, 20_000L)
        val p = baitiaoProduct(
            periods = listOf(old, confirmed),
            plans = listOf(planState(2L, 41L, "旧相机计划", 40_000L, listOf(old, confirmed), needsReview = true, historicalPeriods = 1))
        )
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("12 月 22 日 · 预计应还", r.subtitle)
        assertEquals("¥200.00", r.value) // 只算确认到期，不含待核的历史期次
        assertFalse(r.overdue)
    }

    @Test fun huabeiRow_reviewOnlyPeriods_showsHistoricalPending() {
        val oct = day(2026, 10, 10)
        val review = periodState(1L, 51L, "旧分期", 1, oct, 5_000L, needsReview = true)
        val p = huabeiProduct(debt = 5_000L, openingDue = null, openingCents = 0L, periods = listOf(review), plans = listOf(planState(1L, 51L, "旧分期", 5_000L, listOf(review), needsReview = true, historicalPeriods = 1)))
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("历史待核", r.subtitle)
        assertEquals("待核对", r.value)
        assertFalse(r.overdue)
        assertEquals(M6RepayDestination.MONTHLY_PAY, r.destination)
    }

    @Test fun huabeiRow_expectedFutureDateWithoutBill_showsDateButDashAmount() {
        // 只设了规则与欠款、尚无账单/预测：显示下一还款日，但金额未知显示 ¥—（不编 0）。
        val p = huabeiProduct(debt = 18_500L, openingDue = null, openingCents = 0L)
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("1 月 10 日 · 还款日", r.subtitle)
        assertEquals("¥—", r.value)
        assertFalse(r.overdue)
    }

    @Test fun huabeiRow_usesProfileCurrentDueWhenNoBill() {
        val p = huabeiProduct(
            debt = 18_500L, openingDue = null, openingCents = 0L,
            currentDueCents = 18_500L, currentDueEpochDay = day(2027, 1, 10)
        )
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("1 月 10 日 · 预计应还", r.subtitle)
        assertEquals("¥185.00", r.value)
    }

    @Test fun huabeiRow_predictedUnbilled_showsEstimatedDue() {
        val tx = LedgerTransaction(id = 7L, type = TxType.EXPENSE_CREDIT, amountCents = 3_600L, occurredAt = noonMs(2026, 12, 16, 10, 0))
        val unbilled = listOf(CreditUnbilledState(tx = tx, creditAccountId = 1L, contributionCents = 3_600L, refundedCents = 0L, remainingCents = 3_600L))
        val p = huabeiProduct(debt = 3_600L, openingDue = null, openingCents = 0L, unbilled = unbilled)
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("1 月 10 日 · 预计应还", r.subtitle)
        assertEquals("¥36.00", r.value)
        assertEquals(day(2027, 1, 10), r.dueEpochDay)
    }

    @Test fun customProduct_withPlan_goesToInstallmentsAndBadgeUsesName() {
        val jan = day(2027, 2, 5)
        val p1 = periodState(3L, 61L, "家电分期", 1, jan, 12_000L)
        val p = product(
            accountId = 3L, name = "平安信用卡",
            profile = profile(3L, "平安信用卡", CreditProductType.CUSTOM),
            debt = 12_000L, periods = listOf(p1), plans = listOf(planState(3L, 61L, "家电分期", 12_000L, listOf(p1)))
        )
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals(M6BadgeStyle.CUSTOM, r.style)
        assertEquals("平", r.badge)
        assertEquals("12 月无需还款", r.subtitle)
        assertEquals("2 月 5 日", r.value)
        assertEquals("¥120.00", r.valueSub)
        assertEquals(M6RepayDestination.INSTALLMENTS, r.destination)
    }

    @Test fun customProduct_withoutRuleOrPlan_goesToProductAndShowsSetDateHint() {
        val p = product(
            accountId = 4L, name = "某月付",
            profile = profile(4L, "某月付", CreditProductType.CUSTOM),
            debt = 5_000L
        )
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("还款日待设置", r.subtitle)
        assertEquals("¥—", r.value)
        assertEquals(M6RepayDestination.PRODUCT, r.destination)
    }

    @Test fun meituanRow_threeMonthRule_fallsBackToNextDueDate() {
        val p = product(
            accountId = 5L, name = "美团月付",
            profile = profile(5L, "美团月付", CreditProductType.MEITUAN, CreditRepaymentRule.NATURAL_MONTH, repaymentDay = 8),
            debt = 3_600L
        )
        val r = m6RepaymentRows(credit(p), today).single()
        assertEquals("月", r.badge)
        assertEquals("1 月 8 日 · 还款日", r.subtitle)
        assertEquals("¥—", r.value)
        assertEquals(M6RepayDestination.MONTHLY_PAY, r.destination)
    }

    @Test fun settledProduct_isHidden_andCustomWithRuleGoesToMonthlyPay() {
        val settled = product(
            accountId = 6L, name = "已结清产品",
            profile = profile(6L, "已结清产品", CreditProductType.CUSTOM),
            debt = 0L
        )
        val customRule = product(
            accountId = 7L, name = "自定义月付",
            profile = profile(7L, "自定义月付", CreditProductType.CUSTOM, CreditRepaymentRule.NATURAL_MONTH, repaymentDay = 12),
            debt = 8_000L, bills = listOf(billState(7L, 71L, day(2027, 1, 12), 8_000L))
        )
        val rows = m6RepaymentRows(credit(settled, customRule), today)
        assertEquals(1, rows.size)
        val r = rows.single()
        assertEquals("自定义月付", r.productName)
        assertEquals("1 月 12 日 · 预计应还", r.subtitle)
        assertEquals("¥80.00", r.value)
        assertEquals(M6RepayDestination.MONTHLY_PAY, r.destination)
    }

    @Test fun rows_areOrderedHuabeiThenBaitiaoThenMeituanThenCustom() {
        val custom = product(
            accountId = 9L, name = "其他信用", profile = profile(9L, "其他信用", CreditProductType.CUSTOM),
            debt = 1_000L, bills = listOf(billState(9L, 91L, day(2027, 1, 3), 1_000L))
        )
        val meituan = product(
            accountId = 8L, name = "美团月付",
            profile = profile(8L, "美团月付", CreditProductType.MEITUAN, CreditRepaymentRule.NATURAL_MONTH, repaymentDay = 8),
            debt = 3_600L
        )
        val jd = periodState(2L, 11L, "相机", 1, day(2027, 1, 22), 26_005L)
        val baitiao = baitiaoProduct(periods = listOf(jd), plans = listOf(planState(2L, 11L, "相机", 26_005L, listOf(jd))))
        val hb = huabeiProduct()
        val rows = m6RepaymentRows(credit(custom, meituan, baitiao, hb), today)
        assertEquals(listOf("花呗", "京东白条", "美团月付", "其他信用"), rows.map { it.productName })
    }

    @Test fun rows_emptyWhenCreditMissingOrNoProducts() {
        assertTrue(m6RepaymentRows(null, today).isEmpty())
        assertTrue(m6RepaymentRows(credit(), today).isEmpty())
    }

    @Test fun overDueRow_withQuotaZeroHasNoOverPercentInDescription() {
        val v = m6HomeVisual(state(budget = snapshot(used = 3_000L, quotaOverride = 0L, remainingOverride = -3_000L)), today)
        assertTrue(v.over)
        assertFalse(v.progressDescription.contains("超出额度"))
        assertEquals(1f, v.progressValue!!, 0.0001f)
        // 金额文案为绝对值的正数；负数缺口不出现负号。
        assertEquals("¥30.00", v.amountText)
        assertFalse(v.amountText.contains("−"))
        assertTrue(abs(v.amountCents) == 3_000L)
    }

    // ---------------- M6.1 覆盖范围行 / 更晚到期 ----------------

    @Test fun coverageRangeRow_usesEngineLabelAndFutureDue() {
        val v = m6HomeVisual(
            state(budget = snapshot(coverageRangeLabel = "未来 30 天 · 至 1月15日", futureDueCents = 126_005L)),
            today
        )
        assertFalse(v.skip)
        assertEquals("未来 30 天 · 至 1月15日", v.coverageRangeLabel)
        assertEquals(126_005L, v.futureDueCents)
    }

    @Test fun coverageRangeRow_fullReserveLabelAndZeroFutureDue() {
        val v = m6HomeVisual(
            state(budget = snapshot(coverageRangeLabel = "全部已知欠款 · 已一次预留", futureDueCents = 0L)),
            today
        )
        assertEquals("全部已知欠款 · 已一次预留", v.coverageRangeLabel)
        assertEquals(0L, v.futureDueCents)
    }

    @Test fun coverageRangeRow_hiddenForSkipAndCycleEnded() {
        val skipV = m6HomeVisual(
            state(budget = snapshot(skip = true, status = BudgetStatus.NOT_STARTED, coverageRangeLabel = "未来 30 天 · 至 1月15日", futureDueCents = 10_000L), skip = true),
            today
        )
        assertTrue(skipV.skip)
        assertEquals("", skipV.coverageRangeLabel)
        assertEquals(0L, skipV.futureDueCents)
        val ended = m6HomeVisual(
            state(budget = snapshot(status = BudgetStatus.CYCLE_ENDED, coverageRangeLabel = "未来 30 天 · 至 1月15日", futureDueCents = 10_000L)),
            today
        )
        assertTrue(ended.skip)
        assertEquals("", ended.coverageRangeLabel)
        assertEquals(0L, ended.futureDueCents)
    }

    // ---------------- M6.1 今天的记录：撤销还款配对/折叠 ----------------

    private fun rec(
        id: Long,
        occurredAt: Long,
        type: TxType = TxType.REPAYMENT,
        status: TxStatus = TxStatus.POSTED,
        amountCents: Long = 10_000L,
        merchant: String? = null,
        channel: String? = null,
        reversalOfTxId: Long? = null,
        reversalOfOccurredAt: Long? = null,
        reversedByTxId: Long? = null,
        reversedByOccurredAt: Long? = null
    ): TxListItem = TxListItem(
        id = id, type = type, amountCents = amountCents, merchant = merchant, channel = channel,
        category = null, occurredAt = occurredAt, status = status, fundingLabels = emptyList(),
        sourceCount = 0, note = "", historicalOnly = false, editedAt = null, source = "MANUAL",
        reversalOfTxId = reversalOfTxId, reversalOfOccurredAt = reversalOfOccurredAt,
        reversalOfType = if (reversalOfTxId != null) TxType.REPAYMENT else null,
        reversedByTxId = reversedByTxId, reversedByOccurredAt = reversedByOccurredAt
    )

    @Test fun reversalPair_sameDay_foldsToOneZeroRowNotTwoNegatives() {
        val origAt = LocalDate.of(2026, 12, 16).atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val original = rec(1L, origAt, reversedByTxId = 2L, reversedByOccurredAt = revAt)
        val reversal = rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = origAt)
        val groups = m6TodayRecordGroups(listOf(original, reversal), today)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(M6RecordKind.REVERSED_PAIR, g.kind)
        assertEquals("已撤销还款", g.title)
        assertEquals("¥0.00", g.amountText)
        assertEquals(M6RecordTone.NEUTRAL, g.tone)
        assertEquals("已撤销", g.tag)
        assertEquals(2L, g.txId)
        assertEquals(1L, g.originalId)
        assertEquals("原还款已撤销 · ${M5Format.time(revAt)}", g.subtitle)
        // 不再出现两行 −¥100。
        assertTrue(groups.none { it.amountText.contains("−") || it.amountText.startsWith("-") })
    }

    @Test fun reversalPair_sameDay_missingReversedByField_stillFoldsAndHidesOriginal() {
        // 原记录在列表里但未带 reversedBy 信息：靠反向交易的 reversalOfTxId 仍能折叠且不出现原还款行。
        val origAt = LocalDate.of(2026, 12, 16).atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val original = rec(1L, origAt)
        val reversal = rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = origAt)
        val groups = m6TodayRecordGroups(listOf(original, reversal), today)
        assertEquals(1, groups.size)
        assertEquals(M6RecordKind.REVERSED_PAIR, groups.single().kind)
        assertEquals("¥0.00", groups.single().amountText)
    }

    @Test fun reversalCrossDay_originalYesterday_showsOnePositiveRow() {
        val origAt = LocalDate.of(2026, 12, 15).atTime(22, 24).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 2).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val original = rec(1L, origAt)
        val reversal = rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = origAt)
        val groups = m6TodayRecordGroups(listOf(original, reversal), today)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(M6RecordKind.REVERSAL_CROSS_DAY, g.kind)
        assertEquals("撤销还款", g.title)
        assertEquals("+¥100.00", g.amountText)
        assertEquals(M6RecordTone.POSITIVE, g.tone)
        assertEquals("反向冲销", g.tag)
        assertEquals(2L, g.txId)
        assertEquals("原还款 ${M5Format.shortDate(LocalDate.of(2026, 12, 15).toEpochDay())} 已撤销 · ${M5Format.time(revAt)}", g.subtitle)
        assertTrue(groups.none { it.amountText.startsWith("−") })
    }

    @Test fun reversalCrossDay_originalOutsideRecentList_staysPositiveNotDoubleNegative() {
        // 原还款不在最近 30 条里：仓库补查的 reversalOfOccurredAt 仍让今天只显示一行正向撤销。
        val origAt = LocalDate.of(2026, 12, 15).atTime(22, 24).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 2).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val reversal = rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = origAt)
        val groups = m6TodayRecordGroups(listOf(reversal), today)
        assertEquals(1, groups.size)
        assertEquals(M6RecordKind.REVERSAL_CROSS_DAY, groups.single().kind)
        assertEquals("+¥100.00", groups.single().amountText)
    }

    @Test fun originalOnly_notReversed_showsNormalNegativeRow() {
        val origAt = LocalDate.of(2026, 12, 16).atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val groups = m6TodayRecordGroups(listOf(rec(1L, origAt)), today)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(M6RecordKind.NORMAL, g.kind)
        assertEquals("还款", g.title)
        assertEquals("−¥100.00", g.amountText)
        assertEquals(M6RecordTone.NORMAL, g.tone)
        assertEquals(1L, g.txId)
        assertNull(g.tag)
    }

    @Test fun reversalPair_originalNotInList_unknownOriginalTime_degradesToNeutralFold() {
        // 原记录缺失且没有原发生时间：降级为中性“已撤销还款 ¥0.00”，不双负、也不误报 +¥100。
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val reversal = rec(2L, revAt, reversalOfTxId = 99L, reversalOfOccurredAt = null)
        val groups = m6TodayRecordGroups(listOf(reversal), today)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(M6RecordKind.REVERSED_PAIR, g.kind)
        assertEquals("已撤销还款", g.title)
        assertEquals("¥0.00", g.amountText)
        assertEquals(M6RecordTone.NEUTRAL, g.tone)
        assertTrue(groups.none { it.amountText.contains("−") })
    }

    @Test fun originalWithReversalMissingFromTodayList_degradesToNeutralRevokedRow() {
        // 原还款在今天、但冲销交易不在今天的列表（数据截断/缺失降级）：只显示中性“已撤销还款 ¥0.00”。
        val origAt = LocalDate.of(2026, 12, 16).atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val original = rec(1L, origAt, reversedByTxId = 2L, reversedByOccurredAt = revAt)
        val groups = m6TodayRecordGroups(listOf(original), today)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(M6RecordKind.REVOKED_ONLY, g.kind)
        assertEquals("已撤销还款", g.title)
        assertEquals("¥0.00", g.amountText)
        assertEquals(M6RecordTone.NEUTRAL, g.tone)
        assertEquals("已撤销", g.tag)
        assertTrue(groups.none { it.amountText.contains("−") })
    }

    @Test fun foldBeforeTake3_periodPairCountsAsOneOfTopThreeGroups() {
        fun at(h: Int, m: Int) = LocalDate.of(2026, 12, 16).atTime(h, m).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val origAt = at(10, 0)
        val revAt = at(10, 5)
        val recent = listOf(
            rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = origAt),
            rec(1L, origAt, reversedByTxId = 2L, reversedByOccurredAt = revAt),
            rec(3L, at(9, 0), type = TxType.EXPENSE_CASH, amountCents = 2_000L, merchant = "早餐"),
            rec(4L, at(8, 0), type = TxType.EXPENSE_CASH, amountCents = 1_500L, merchant = "地铁"),
            rec(5L, at(7, 0), type = TxType.EXPENSE_CASH, amountCents = 1_000L, merchant = "咖啡"),
            // 昨天：不进入今天的记录
            rec(6L, LocalDate.of(2026, 12, 15).atTime(23, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), type = TxType.EXPENSE_CASH, amountCents = 9_900L, merchant = "昨天")
        )
        val all = m6TodayRecordGroups(recent, today)
        assertEquals(4, all.size)
        assertEquals(listOf(M6RecordKind.REVERSED_PAIR, M6RecordKind.NORMAL, M6RecordKind.NORMAL, M6RecordKind.NORMAL), all.map { it.kind })
        assertTrue(all.none { it.primary.id == 6L })
        val top3 = all.take(3)
        assertEquals(3, top3.size)
        assertEquals(M6RecordKind.REVERSED_PAIR, top3[0].kind)
        assertEquals("早餐", top3[1].title)
        assertEquals("地铁", top3[2].title)
        // 先取原始前 3 条会得到 2 笔消费 + 反向交易，折叠后错位；这里证明先折叠再 take(3)。
        assertTrue(top3.none { it.primary.id == 5L })
    }

    @Test fun reversalNotToday_doesNotEnterTodayGroups() {
        val origAt = LocalDate.of(2026, 12, 15).atTime(22, 24).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val revAt = LocalDate.of(2026, 12, 15).atTime(23, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val reversal = rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = origAt)
        assertTrue(m6TodayRecordGroups(listOf(rec(1L, origAt), reversal), today).isEmpty())
    }

    @Test fun rowHelpers_reversalShowsPositiveTitleAndPairingSubtitle() {
        val revAt = LocalDate.of(2026, 12, 16).atTime(11, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val reversal = rec(2L, revAt, reversalOfTxId = 1L, reversalOfOccurredAt = null)
        assertEquals("撤销还款", m5TxTitle(reversal))
        assertTrue(m5IsReversal(reversal))
        assertEquals("+¥100.00", m5TxAmountText(reversal))
        assertTrue(m5TxAmountPositive(reversal))
        assertEquals("冲销原还款 #1 · ${M5Format.relativeTime(revAt, today)}", m5TxSubtitle(reversal, today))
        val original = rec(1L, revAt, reversedByTxId = 2L, reversedByOccurredAt = revAt)
        assertEquals("还款", m5TxTitle(original))
        assertTrue(m5IsReversedByReversal(original))
        assertEquals("−¥100.00", m5TxAmountText(original))
        assertEquals("由撤销还款 #2 冲销 · ${M5Format.relativeTime(revAt, today)}", m5TxSubtitle(original, today))
    }
}
