package com.monertia.app.service

import com.monertia.app.data.DashboardState
import com.monertia.app.ui.m5.M5Format
import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.CreditBill
import com.monertia.core.model.CreditBillState
import com.monertia.core.model.CreditEngineResult
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditState
import com.monertia.core.model.CreditTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 native widget copy / geometry (pure JVM, no Android runtime).
 *
 * M6 Today widget (system.png):
 * - "今天还能花 ¥67.50" + "今日已花 ¥32.50" / "参考额度 ¥100.00" / "剩 15 天" with a proportional bar;
 * - over: "今天已超出" + positive over amount + "超出额度 78%" + over marker geometry;
 * - skipped budget: "今天已花 ¥32.50" (only the known spent row, no fake quota, no nagging);
 * - estimate: "按已知支出估算" chip, with state wording moved into the foot row (e.g. "超出额度 78% · 剩 8 天");
 * - hidden: "今日账本已更新" + "••••" + hint, no amount / state / days;
 * - exhausted / zero allowance keep the "今天还能花 ¥0.00" title with "额度用尽" / "暂无额度" chip;
 * - ended / not ready are honest short states.
 * Runway (2×2) and Credit (2×2) widgets keep their M5/M6 copy contracts.
 */
class M6WidgetSpecTest {

    private val today = 20803L // 2026-12-16 (Asia/Shanghai)

    private fun budget(
        planCents: Long = 29642L,
        usedCents: Long = 6395L,
        remainingCents: Long = planCents - usedCents,
        status: BudgetStatus = BudgetStatus.ACTIVE,
        runwayDays: Int? = 93,
        runwayToEpochDay: Long? = null,
        runwayNote: String = "",
        aPlanCents: Long = 500_000L,
        qBudgetCents: Long = 0L,
        qEffCents: Long = 0L,
        creditState: CreditState = CreditState.UNKNOWN,
        daysLeft: Int = 15,
        coveragePartial: Boolean = false,
        coverageNote: String = "",
        skipBudget: Boolean = false
    ) = BudgetSnapshot(
        status = status,
        cycleId = if (skipBudget) null else 1L,
        epochDay = today,
        daysLeft = daysLeft,
        cashCents = 500_000L,
        creditNetCents = 0L,
        availableCents = 500_000L,
        emergencyCents = 0L,
        reserveCents = 0L,
        freeCents = 500_000L,
        planCents = planCents,
        spentCents = usedCents,
        remainingCents = remainingCents,
        plan = null,
        planIsNew = false,
        recalcRequired = false,
        creditAccounts = emptyList(),
        creditCompleteness = creditState,
        consumptionTodayCents = usedCents,
        budgetUsedTodayCents = usedCents,
        aPlanCents = aPlanCents,
        qEffCents = qEffCents,
        qBudgetCents = qBudgetCents,
        runwayDays = runwayDays,
        runwayToEpochDay = runwayToEpochDay,
        runwayNote = runwayNote,
        m6TodaySpentCents = usedCents,
        m6ReferenceQuotaCents = planCents,
        m6TodayRemainingCents = remainingCents,
        m6AvailableCents = 500_000L,
        m6ReservedCents = 0L,
        m6CoveragePartial = coveragePartial,
        m6CoverageNote = coverageNote,
        m6SkipBudget = skipBudget
    )

    private fun state(
        budget: BudgetSnapshot? = budget(),
        hideAmounts: Boolean = false,
        budgetSkipped: Boolean = false,
        credit: CreditEngineResult? = null
    ) = DashboardState(
        onboarded = true,
        loadedAt = 1_797_380_000_000L,
        budget = budget,
        hideAmounts = hideAmounts,
        budgetSkipped = budgetSkipped,
        credit = credit
    )

    private fun creditWithBill(
        accountId: Long = 5L,
        productName: String = "花呗",
        dueEpochDay: Long = 20810L,
        outstandingCents: Long = 43500L,
        overdue: Boolean = false
    ): CreditEngineResult {
        val billState = CreditBillState(
            bill = CreditBill(creditAccountId = accountId, dueDate = dueEpochDay, billAmountCents = outstandingCents),
            effectiveDueCents = outstandingCents,
            paidCents = 0L,
            outstandingCents = outstandingCents,
            overdue = overdue,
            inWindow = !overdue,
            linkedPeriodIds = emptyList(),
            linkedTxIds = emptyList(),
            activeRefundAdjustmentsCents = 0L,
            activeAllocationCents = 0L
        )
        val product = CreditProductState(
            accountId = accountId,
            name = productName,
            profile = null,
            netCents = -outstandingCents,
            debtCents = outstandingCents,
            prepaidCents = 0L,
            obligationBillsCents = outstandingCents,
            obligationPeriodsCents = 0L,
            obligationCents = outstandingCents,
            unbilledCents = 0L,
            unallocatedCents = 0L,
            qRawCents = outstandingCents,
            qEffCents = outstandingCents,
            deltaCents = 0L,
            overdueCents = if (overdue) outstandingCents else 0L,
            activeAllocations = emptyList(),
            refundAdjustments = emptyList(),
            bills = listOf(billState),
            plans = emptyList(),
            periods = emptyList(),
            unbilled = emptyList(),
            dataComplete = true
        )
        return CreditEngineResult(
            products = listOf(product),
            totals = CreditTotals(
                cashCents = 500_000L, creditNetCents = -outstandingCents, debtCents = outstandingCents,
                prepaidCents = 0L, obligationCents = outstandingCents, unbilledCents = 0L,
                unallocatedCents = 0L, qRawCents = outstandingCents, qEffCents = outstandingCents,
                deltaCents = 0L, overdueCents = if (overdue) outstandingCents else 0L,
                netWorthCents = 500_000L - outstandingCents
            ),
            state = CreditState.COMPLETE,
            dataComplete = true,
            noneEligible = false,
            overviewConfirmed = true,
            hasCreditAccounts = true,
            coverageDays = 30,
            hDays = 8,
            nextIncomeDateEpochDay = null,
            bills = listOf(billState),
            plans = emptyList(),
            periods = emptyList(),
            unbilled = emptyList()
        )
    }

    // ---------------------------------------------------------------- Today (M6)

    @Test
    fun today_default_showsRemainingSpentQuotaAndDaysWithProportionalBar() {
        // system.png: 今天还能花 ¥67.50 / 今日已花 ¥32.50 / 参考额度 ¥100.00 / 剩 15 天
        val b = budget(planCents = 10000L, usedCents = 3250L, remainingCents = 6750L, daysLeft = 15, runwayDays = null)
        val spec = M6WidgetRenderer.todaySpec(state(budget = b), today)
        assertEquals("PARTIAL", spec.state)
        assertEquals("今天还能花", spec.eyebrow)
        assertEquals("已用 32%", spec.chip) // floored used/quota (32.5% -> 32%)
        assertEquals("¥", spec.currency)
        assertEquals("67.50", spec.amount)
        assertFalse(spec.over)
        assertEquals("今日已花 ¥32.50", spec.used)
        assertEquals("参考额度 ¥100.00", spec.quota)
        val bar = spec.bar!!
        assertFalse(bar.over)
        assertFalse(bar.warn)
        assertEquals(0.325f, bar.fill, 0.0005f)
        assertNull(bar.overMarker)
        assertEquals("剩 15 天", spec.foot)
        assertNull(spec.hint)
        assertTrue(spec.description.contains("今天还能花 ¥67.50"))
        assertTrue(spec.description.contains("今日已花 ¥32.50"))
        assertTrue(spec.description.contains("参考额度 ¥100.00"))
        assertTrue(spec.description.contains("剩 15 天"))
        assertTrue(spec.description.contains("点按查看今日明细"))
        assertFalse(spec.description.contains("按已知支出估算"))
        assertFalse(spec.description.contains("今天还能花 ¥0.00"))
    }

    @Test
    fun today_overBudget_usesPositiveOverAmountAndOverMarker() {
        // used 133.60 / quota 74.95 → remaining -58.65, lock over marker at 74.95 / 133.60 = 0.5610
        val b = budget(
            planCents = 7495L, usedCents = 13360L, remainingCents = -5865L,
            daysLeft = 8, runwayDays = null
        )
        val spec = M6WidgetRenderer.todaySpec(state(budget = b), today)
        assertEquals("OVER", spec.state)
        assertEquals("今天已超出", spec.eyebrow)
        assertEquals("超出额度 78%", spec.chip)
        assertEquals("¥", spec.currency)
        assertEquals("58.65", spec.amount)
        assertTrue(spec.over)
        assertEquals("今日已花 ¥133.60", spec.used)
        assertEquals("参考额度 ¥74.95", spec.quota)
        val bar = spec.bar!!
        assertTrue(bar.over)
        assertFalse(bar.warn)
        assertEquals(1f, bar.fill, 0.0001f)
        assertEquals(7495f / 13360f, bar.overMarker!!, 0.0005f)
        assertEquals("剩 8 天", spec.foot)
        assertNull(spec.hint)
        assertTrue(spec.description.contains("今天已超出 ¥58.65"))
        assertTrue(spec.description.contains("超出额度 78%"))
        assertTrue(spec.description.contains("剩 8 天"))
        assertFalse(spec.description.contains("−¥"))
    }

    @Test
    fun today_unused_keepsVisibleEmptyTrack() {
        val spec = M6WidgetRenderer.todaySpec(
            state(budget = budget(planCents = 10000L, usedCents = 0L, remainingCents = 10000L, daysLeft = 15, runwayDays = null)),
            today
        )
        assertEquals("UNUSED", spec.state)
        assertEquals("今天还能花", spec.eyebrow)
        assertEquals("100.00", spec.amount)
        assertEquals("未消费", spec.chip)
        val bar = spec.bar!!
        assertEquals(0f, bar.fill, 0.0001f)
        assertNull(bar.overMarker)
        assertEquals("剩 15 天", spec.foot)
    }

    @Test
    fun today_nearExhaustedAndZero_keepTitleAndCallOutStateInChip() {
        // NEAR: 85%+ used → warning fill
        val near = M6WidgetRenderer.todaySpec(
            state(budget = budget(planCents = 10000L, usedCents = 9000L, remainingCents = 1000L, daysLeft = 15, runwayDays = null)),
            today
        )
        assertEquals("NEAR", near.state)
        assertEquals("今天还能花", near.eyebrow)
        assertEquals("10.00", near.amount)
        assertEquals("已用 90%", near.chip)
        assertTrue(near.bar!!.warn)
        assertEquals(0.9f, near.bar!!.fill, 0.001f)
        assertEquals("剩 15 天", near.foot)

        // EXHAUSTED: quota used up, title stays "今天还能花 ¥0.00", chip calls out 额度用尽; bar fills.
        val exhausted = M6WidgetRenderer.todaySpec(
            state(budget = budget(planCents = 10000L, usedCents = 10000L, remainingCents = 0L, daysLeft = 15, runwayDays = null)),
            today
        )
        assertEquals("EXHAUSTED", exhausted.state)
        assertEquals("今天还能花", exhausted.eyebrow)
        assertEquals("0.00", exhausted.amount)
        assertEquals("额度用尽", exhausted.chip)
        assertTrue(exhausted.bar!!.warn)
        assertEquals(1f, exhausted.bar!!.fill, 0.0001f)
        assertEquals(1f, exhausted.bar!!.overMarker!!, 0.0001f)
        assertTrue(exhausted.description.contains("今日额度已用完"))
        assertTrue(exhausted.description.contains("今天还能花 ¥0.00"))

        // ZERO_QUOTA: no allowance, empty track, chip 暂无额度.
        val zero = M6WidgetRenderer.todaySpec(
            state(budget = budget(planCents = 0L, usedCents = 0L, remainingCents = 0L, daysLeft = 15, runwayDays = 0)),
            today
        )
        assertEquals("ZERO_QUOTA", zero.state)
        assertEquals("今天还能花", zero.eyebrow)
        assertEquals("0.00", zero.amount)
        assertEquals("暂无额度", zero.chip)
        assertEquals(0f, zero.bar!!.fill, 0.0001f)
        assertNull(zero.bar!!.overMarker)
        assertTrue(zero.description.contains("今日暂无额度"))
    }

    @Test
    fun today_estimate_marksKnownSpendingBasisAndMovesStateWordingToFoot() {
        val estimate = M6WidgetRenderer.todaySpec(
            state(
                budget = budget(
                    planCents = 10000L, usedCents = 3250L, remainingCents = 6750L, daysLeft = 15, runwayDays = null,
                    coveragePartial = true, coverageNote = "信用资料不完整：仅按已知消费与本期应还估算，未覆盖部分未全额预留"
                )
            ),
            today
        )
        assertEquals("PARTIAL", estimate.state)
        assertEquals("按已知支出估算", estimate.chip)
        assertEquals("剩 15 天", estimate.foot)
        assertTrue(estimate.description.contains("按已知支出估算"))
        assertTrue(estimate.description.contains("今天还能花 ¥67.50"))

        // Estimate + over: estimate label keeps the chip, over wording + days move to the foot row.
        val estimateOver = M6WidgetRenderer.todaySpec(
            state(
                budget = budget(
                    planCents = 7495L, usedCents = 13360L, remainingCents = -5865L, daysLeft = 8, runwayDays = null,
                    coveragePartial = true, coverageNote = "信用资料不完整"
                )
            ),
            today
        )
        assertEquals("OVER", estimateOver.state)
        assertEquals("今天已超出", estimateOver.eyebrow)
        assertEquals("按已知支出估算", estimateOver.chip)
        assertEquals("超出额度 78% · 剩 8 天", estimateOver.foot)
        assertTrue(estimateOver.description.contains("按已知支出估算"))
    }

    @Test
    fun today_skipBudget_showsOnlyKnownSpent() {
        val b = budget(
            planCents = 0L, usedCents = 3250L, remainingCents = 0L,
            status = BudgetStatus.NOT_STARTED, daysLeft = 0, runwayDays = null, skipBudget = true
        )
        val spec = M6WidgetRenderer.todaySpec(state(budget = b, budgetSkipped = true), today)
        assertEquals("SKIP", spec.state)
        assertEquals("今天已花", spec.eyebrow)
        assertNull(spec.chip)
        assertEquals("¥", spec.currency)
        assertEquals("32.50", spec.amount)
        assertFalse(spec.over)
        assertEquals("今日已花 ¥32.50", spec.used)
        assertNull(spec.quota)
        assertNull(spec.bar)
        assertEquals("点按查看今日明细", spec.foot)
        assertNull(spec.hint)
        assertEquals("Monertia 今日：今天已花 ¥32.50，点按查看今日明细", spec.description)
        for (secret in listOf("参考额度", "今天还能花", "补资料", "补全")) {
            assertFalse("skip widget leaked $secret: ${spec.description}", spec.description.contains(secret))
        }
    }

    @Test
    fun today_endedAndUnknown_areHonestShortStates() {
        val ended = M6WidgetRenderer.todaySpec(
            state(budget = budget(status = BudgetStatus.CYCLE_ENDED, planCents = 0L, usedCents = 0L, remainingCents = 0L, runwayDays = null)),
            today
        )
        assertEquals("ENDED", ended.state)
        assertEquals("预算周期", ended.eyebrow)
        assertEquals("已结束", ended.amount)
        assertNull(ended.currency)
        assertNull(ended.chip)
        assertNull(ended.bar)
        assertNull(ended.used)
        assertEquals("点按查看今日明细", ended.hint)
        assertTrue(ended.description.contains("预算周期已结束"))

        val unknown = M6WidgetRenderer.todaySpec(state(budget = null), today)
        assertEquals("UNKNOWN", unknown.state)
        assertEquals("今日账本", unknown.eyebrow)
        assertEquals("待确认", unknown.amount)
        assertNull(unknown.currency)
        assertNull(unknown.bar)
        assertEquals("点按查看详情", unknown.hint)
        assertEquals("Monertia 今日：今日账本待更新，点按查看详情", unknown.description)
    }

    @Test
    fun today_hiddenAmounts_usesLedgerUpdatedCopyAndLeaksNothing() {
        val b = budget(
            planCents = 7495L, usedCents = 13360L, remainingCents = -5865L,
            daysLeft = 8, runwayDays = 6, runwayToEpochDay = today + 5
        )
        val spec = M6WidgetRenderer.todaySpec(state(budget = b, hideAmounts = true), today)
        assertEquals("HIDDEN", spec.state)
        assertEquals("今日账本已更新", spec.eyebrow)
        assertEquals("••••", spec.amount)
        assertNull(spec.currency)
        assertNull(spec.chip)
        assertNull(spec.used)
        assertNull(spec.quota)
        assertNull(spec.bar)
        assertNull(spec.foot)
        assertEquals("点按查看详情", spec.hint)
        assertEquals("Monertia 今日：今日账本已更新，点按查看详情", spec.description)
        val all = listOfNotNull(spec.eyebrow, spec.chip, spec.amount, spec.used, spec.quota, spec.foot, spec.hint, spec.description).joinToString("|")
        for (secret in listOf("58.65", "133.60", "74.95", "超出", "78%", "还能花", "已花", "剩", "8 天", "¥")) {
            assertFalse("hidden copy leaked $secret: $all", all.contains(secret))
        }
    }

    // ---------------------------------------------------------------- Runway 2×2

    @Test
    fun runway_known_showsDaysEndDateAndCycleRemainingWithProportionalBar() {
        val spec = M6WidgetRenderer.runwaySpec(
            state(budget = budget(planCents = 29642L, usedCents = 6395L, remainingCents = 23247L,
                runwayDays = 6, runwayToEpochDay = today + 5, aPlanCents = 200000L, daysLeft = 8)),
            today
        )
        assertEquals("KNOWN", spec.state)
        assertEquals("预计可用", spec.eyebrow)
        assertEquals("6", spec.amount)
        assertEquals("天", spec.unit)
        assertEquals("至 ${M5Format.shortDate(today + 5)} · 剩 8 天", spec.sub)
        assertFalse(spec.bar!!.over)
        assertEquals(6f / 8f, spec.bar!!.fill, 0.001f)
        assertTrue(spec.description.contains("Monertia 预计可用：6 天"))
    }

    @Test
    fun runway_observing_showsObservationProgressTowardThreeSpendDays() {
        val spec = M6WidgetRenderer.runwaySpec(
            state(budget = budget(runwayDays = null, aPlanCents = 200000L,
                runwayNote = "近 5 天中 2 天有现金日常消费；已有 2 天现金日常消费，至少 3 天后才估算跑道。先按本周期目标日安排")),
            today
        )
        assertEquals("OBSERVING", spec.state)
        assertEquals("观察 2/3 天", spec.amount)
        assertNull(spec.unit)
        assertEquals("再记 1 天可估算", spec.sub)
        val bar = spec.bar!!
        assertFalse(bar.over)
        assertEquals(2f / 3f, bar.fill, 0.001f)
        assertEquals("Monertia 预计可用：观察 2/3 天，再记 1 天可估算", spec.description)
    }

    @Test
    fun runway_zeroAndNegativeCashSpend_areHonestShortStates() {
        val noCash = M6WidgetRenderer.runwaySpec(
            state(budget = budget(runwayDays = null, aPlanCents = 200000L,
                runwayNote = "近 5 天没有现金日常消费，暂不估算跑道")),
            today
        )
        assertEquals("NO_CASH", noCash.state)
        assertEquals("暂无现金消费", noCash.amount)
        assertEquals("至少 3 天现金消费", noCash.sub)
        assertEquals(0f, noCash.bar!!.fill, 0.0001f)
        assertNull(noCash.unit)

        val negative = M6WidgetRenderer.runwaySpec(
            state(budget = budget(runwayDays = null, aPlanCents = 200000L,
                runwayNote = "近 5 天现金净支出为负（退款多于消费），暂不估算跑道")),
            today
        )
        assertEquals("NEGATIVE", negative.state)
        assertEquals("净支出为负", negative.amount)
        assertEquals("退款多于消费，暂不估算", negative.sub)
        assertNull(negative.bar)
    }

    @Test
    fun runway_noFundsAndLessThanOneDay() {
        val noFunds = M6WidgetRenderer.runwaySpec(
            state(budget = budget(runwayDays = 0, aPlanCents = 0L,
                runwayNote = "用于日常的资金不足（已预留应急/固定/近期应还），暂不能估算跑道")),
            today
        )
        assertEquals("NO_FUNDS", noFunds.state)
        assertEquals("资金不足", noFunds.amount)
        assertNull(noFunds.unit)
        assertNull(noFunds.bar)
        assertEquals("先处理应还/固定支出", noFunds.sub)

        val low = M6WidgetRenderer.runwaySpec(
            state(budget = budget(runwayDays = 0, aPlanCents = 5000L, runwayToEpochDay = today)),
            today
        )
        assertEquals("LOW", low.state)
        assertEquals("不足 1", low.amount)
        assertEquals("天", low.unit)
        assertEquals("仅够今天", low.sub)
        assertEquals(0f, low.bar!!.fill, 0.0001f)
    }

    @Test
    fun runway_unknownAndHidden() {
        val unknown = M6WidgetRenderer.runwaySpec(state(budget = null), today)
        assertEquals("UNKNOWN", unknown.state)
        assertEquals("待确认", unknown.amount)
        assertEquals("确认后按真实数据估算", unknown.sub)
        assertNull(unknown.bar)

        val hidden = M6WidgetRenderer.runwaySpec(
            state(budget = budget(runwayDays = 6, runwayToEpochDay = today + 5), hideAmounts = true), today
        )
        assertEquals("HIDDEN", hidden.state)
        assertEquals("••••", hidden.amount)
        assertNull(hidden.unit)
        assertNull(hidden.bar)
        assertEquals("点按查看", hidden.sub)
        val all = listOf(hidden.amount, hidden.sub, hidden.description).joinToString("|")
        for (secret in listOf("6", "天", "12月", "至", "¥")) {
            assertFalse("hidden runway leaked $secret: $all", all.contains(secret))
        }
    }

    // ---------------------------------------------------------------- Credit 2×2

    @Test
    fun credit_estimated_usesReserveAmountAndEstimatedCopy() {
        val b = budget(status = BudgetStatus.ESTIMATED, qBudgetCents = 80000L)
        val spec = M6WidgetRenderer.creditSpec(state(budget = b), today)
        assertEquals("ESTIMATED", spec.state)
        assertEquals("近期应还", spec.eyebrow)
        assertEquals("¥", spec.currency)
        assertEquals("800", spec.amount)
        assertEquals("按欠款估算", spec.sub)
        assertEquals(M6WidgetRenderer.SubTone.WARN, spec.subTone)
        assertEquals("Monertia 近期应还：¥800，按欠款估算", spec.description)
    }

    @Test
    fun credit_nearestRealDue_andOverdue() {
        val due = creditWithBill(dueEpochDay = 20810L, overdue = false)
        val spec = M6WidgetRenderer.creditSpec(
            state(budget = budget(qEffCents = 43500L, creditState = CreditState.COMPLETE), credit = due), today
        )
        assertEquals("KNOWN", spec.state)
        assertEquals("435", spec.amount)
        assertEquals("12.23 花呗", spec.sub)
        assertEquals(M6WidgetRenderer.SubTone.NORMAL, spec.subTone)

        val overdue = creditWithBill(dueEpochDay = 20800L, overdue = true)
        val late = M6WidgetRenderer.creditSpec(
            state(budget = budget(qEffCents = 43500L, creditState = CreditState.COMPLETE), credit = overdue), today
        )
        assertEquals("OVERDUE", late.state)
        assertEquals("已逾期 · 12.13 花呗", late.sub)
        assertEquals(M6WidgetRenderer.SubTone.DANGER, late.subTone)
        assertEquals("435", late.amount)
    }

    @Test
    fun credit_zeroUnknownAndHidden() {
        val zero = M6WidgetRenderer.creditSpec(state(budget = budget(qEffCents = 0L)), today)
        assertEquals("ZERO", zero.state)
        assertEquals("¥", zero.currency)
        assertEquals("0", zero.amount)
        assertEquals("近期没有应还", zero.sub)

        val unknown = M6WidgetRenderer.creditSpec(state(budget = null), today)
        assertEquals("UNKNOWN", unknown.state)
        assertNull(unknown.currency)
        assertEquals("待确认", unknown.amount)
        assertEquals("点按查看", unknown.sub)

        val hidden = M6WidgetRenderer.creditSpec(
            state(budget = budget(status = BudgetStatus.ESTIMATED, qBudgetCents = 80000L), hideAmounts = true,
                credit = creditWithBill()), today
        )
        assertEquals("HIDDEN", hidden.state)
        assertNull(hidden.currency)
        assertEquals("••••", hidden.amount)
        assertEquals("点按查看", hidden.sub)
        val all = listOf(hidden.amount, hidden.sub, hidden.description).joinToString("|")
        for (secret in listOf("800", "435", "花呗", "12.23", "按月", "欠款", "估算", "¥")) {
            assertFalse("hidden credit leaked $secret: $all", all.contains(secret))
        }
    }
}
