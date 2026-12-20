package com.monertia.app.ui.m5

import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the shared M6 budget visual model (Home hero + Live notification + widgets all derive from it).
 * No Android/Robolectric: the model is plain Kotlin and deterministic.
 *
 * M6 契约：
 * - 数据来自 BudgetSnapshot.m6*：used=m6TodaySpentCents（已花）、quota=m6ReferenceQuotaCents（参考额度）、
 *   remaining=m6TodayRemainingCents（今日剩余，负值=缺口）；旧快照的 m6 默认值沿用旧字段，保持兼容；
 * - 标题只有“今天还能花 / 今天已超出”（超支含负额度缺口），skip 由 skipBudget 给出“今天已花”；
 * - 文案“已花 ¥x / 参考额度 ¥y”；estimate/coverageNote 供 Home/通知/组件标注估算与覆盖说明；
 * - 保留隐私 stateOnly/hidden 与进度几何。
 */
class M6BudgetVisualTest {

    private fun snapshot(
        planCents: Long = 0L,
        spentCents: Long = 0L,
        remainingCents: Long = 0L,
        status: BudgetStatus = BudgetStatus.ACTIVE,
        m6TodaySpentCents: Long = spentCents,
        m6ReferenceQuotaCents: Long = planCents,
        m6TodayRemainingCents: Long = remainingCents,
        m6Estimate: Boolean = false,
        m6CoveragePartial: Boolean = false,
        m6CoverageNote: String = "",
        m6FullReserve: Boolean = false,
        m6SkipBudget: Boolean = false,
        m6CoverageDays: Int = 30,
        m6WindowEndEpochDay: Long = 0L,
        m6CoverageRangeLabel: String = "",
        m6FutureDueCents: Long = 0L,
        daysLeft: Int = 10
    ): BudgetSnapshot = BudgetSnapshot(
        status = status,
        cycleId = if (m6SkipBudget) null else 1L,
        epochDay = 100L,
        daysLeft = daysLeft,
        cashCents = 0L,
        creditNetCents = 0L,
        availableCents = 0L,
        emergencyCents = 0L,
        reserveCents = 0L,
        freeCents = 0L,
        planCents = planCents,
        spentCents = spentCents,
        remainingCents = remainingCents,
        plan = null,
        planIsNew = false,
        recalcRequired = false,
        creditAccounts = emptyList(),
        budgetUsedTodayCents = spentCents,
        m6TodaySpentCents = m6TodaySpentCents,
        m6ReferenceQuotaCents = m6ReferenceQuotaCents,
        m6TodayRemainingCents = m6TodayRemainingCents,
        m6Estimate = m6Estimate,
        m6CoveragePartial = m6CoveragePartial,
        m6CoverageNote = m6CoverageNote,
        m6FullReserve = m6FullReserve,
        m6SkipBudget = m6SkipBudget,
        m6CoverageDays = m6CoverageDays,
        m6WindowEndEpochDay = m6WindowEndEpochDay,
        m6CoverageRangeLabel = m6CoverageRangeLabel,
        m6FutureDueCents = m6FutureDueCents
    )

    // ---------------------------------------------------------------- UNUSED / PARTIAL / NEAR

    @Test
    fun usedZeroIsUnusedWithHonestEmptyBar() {
        val v = M5BudgetVisual.fromValues(planCents = 7495L, usedCents = 0L, remainingCents = 7495L)
        assertEquals(M5BudgetVisualState.UNUSED, v.state)
        assertTrue(v.known)
        assertFalse(v.over)
        assertEquals("今天还能花", v.title)
        assertEquals("¥74.95", v.amountText)
        assertEquals("已花 ¥0.00", v.usedText)
        assertEquals("参考额度 ¥74.95", v.quotaText)
        assertEquals("已花 ¥0.00 / 参考额度 ¥74.95", v.subline)
        assertEquals("未消费", v.stateChip)
        assertEquals("未消费", v.shortLabel)
        assertEquals(0, v.usedPercent)
        assertEquals(0L, v.overCents)
        assertNull(v.overPercent)
        assertNull(v.quotaMarkerRatio)
        assertEquals(0f, v.fillRatio, 0f)
        assertEquals(0f, v.progressValue, 0f)
        assertEquals(1f, v.quotaRatioInOver, 0f)
        assertEquals(0f, v.overflowRatio, 0f)
        assertTrue(v.progressStateDescription.contains("今天还能花 ¥74.95"))
        assertTrue(v.progressStateDescription.contains("已花 ¥0.00 / 参考额度 ¥74.95"))
    }

    @Test
    fun partialUsesProportionalFillAndFlooredPercent() {
        val v = M5BudgetVisual.fromValues(planCents = 7495L, usedCents = 4650L, remainingCents = 2845L)
        assertEquals(M5BudgetVisualState.PARTIAL, v.state)
        assertFalse(v.over)
        assertEquals("今天还能花", v.title)
        assertEquals("¥28.45", v.amountText)
        assertEquals("已花 ¥46.50", v.usedText)
        assertEquals("参考额度 ¥74.95", v.quotaText)
        assertEquals("已花 ¥46.50 / 参考额度 ¥74.95", v.subline)
        assertEquals("已用 62%", v.stateChip)
        assertEquals("已用 62%", v.shortLabel)
        assertEquals(62, v.usedPercent)
        assertEquals(0.6204f, v.fillRatio, 0.0002f)
        assertEquals(v.fillRatio, v.progressValue, 0f)
        assertEquals(1f, v.quotaRatioInOver, 0f)
        assertEquals(0f, v.overflowRatio, 0f)
        assertNull(v.quotaMarkerRatio)
        assertEquals(0L, v.overCents)
        assertTrue(v.progressStateDescription.contains("已用 62%"))
        assertTrue(v.progressStateDescription.contains("今天还能花 ¥28.45"))

        // 61.77% floors to 61 (never rounds up into a state the classifier did not pick).
        val floorCase = M5BudgetVisual.fromValues(7495L, 4630L, 2865L)
        assertEquals(M5BudgetVisualState.PARTIAL, floorCase.state)
        assertEquals("已用 61%", floorCase.stateChip)
        assertEquals(61, floorCase.usedPercent)
    }

    @Test
    fun nearBoundaryIsExactly85Percent() {
        // 84.9% and 84.99% are still PARTIAL.
        val below = M5BudgetVisual.fromValues(10_000L, 8_490L, 1_510L)
        assertEquals(M5BudgetVisualState.PARTIAL, below.state)
        assertEquals("已用 84%", below.stateChip)
        assertEquals(84, below.usedPercent)
        assertEquals(0.849f, below.fillRatio, 0.0001f)

        val below2 = M5BudgetVisual.fromValues(10_000L, 8_499L, 1_501L)
        assertEquals(M5BudgetVisualState.PARTIAL, below2.state)
        assertEquals("已用 84%", below2.stateChip)

        // 85.0% is NEAR with warning semantics; M6 title stays "今天还能花" until over.
        val at = M5BudgetVisual.fromValues(10_000L, 8_500L, 1_500L)
        assertEquals(M5BudgetVisualState.NEAR, at.state)
        assertEquals("今天还能花", at.title)
        assertEquals("¥15.00", at.amountText)
        assertEquals("接近额度", at.stateChip)
        assertEquals("已用 85%", at.shortLabel)
        assertEquals(85, at.usedPercent)
        assertEquals(0.85f, at.fillRatio, 0.0001f)
        assertEquals(0.85f, at.progressValue, 0.0001f)
        assertNull(at.quotaMarkerRatio)
        assertTrue(at.progressStateDescription.contains("接近额度"))

        val justUnderQuota = M5BudgetVisual.fromValues(10_000L, 9_999L, 1L)
        assertEquals(M5BudgetVisualState.NEAR, justUnderQuota.state)
        assertEquals("接近额度", justUnderQuota.stateChip)
        assertEquals("已用 99%", justUnderQuota.shortLabel)
        assertEquals("¥0.01", justUnderQuota.amountText)
    }

    @Test
    fun nearBoundaryWithCentsQuota() {
        // 85% of 74.95 = 63.7075: 63.70 is PARTIAL, 63.71 is NEAR.
        val below = M5BudgetVisual.fromValues(7495L, 6370L, 1125L)
        assertEquals(M5BudgetVisualState.PARTIAL, below.state)
        assertEquals("已用 84%", below.stateChip)

        val at = M5BudgetVisual.fromValues(7495L, 6371L, 1124L)
        assertEquals(M5BudgetVisualState.NEAR, at.state)
        assertEquals("接近额度", at.stateChip)
        assertEquals("已用 85%", at.shortLabel)
    }

    // ---------------------------------------------------------------- EXHAUSTED

    @Test
    fun exactlyQuotaIsExhaustedNotOver() {
        val v = M5BudgetVisual.fromValues(planCents = 7495L, usedCents = 7495L, remainingCents = 0L)
        assertEquals(M5BudgetVisualState.EXHAUSTED, v.state)
        assertFalse(v.over)
        assertEquals(0L, v.overCents)
        assertNull(v.overPercent)
        assertEquals(100, v.usedPercent)
        // Full bar, but not over: the component paints it warning and adds an end tick.
        assertEquals(1f, v.fillRatio, 0f)
        assertEquals(1f, v.progressValue, 0f)
        assertEquals(1f, v.quotaRatioInOver, 0f)
        assertEquals(0f, v.overflowRatio, 0f)
        assertNull(v.quotaMarkerRatio)
        // M6：额度用尽仍属“今天还能花 ¥0.00”，不显示负号。
        assertEquals("今天还能花", v.title)
        assertEquals("¥0.00", v.amountText)
        assertEquals("已花 ¥74.95 / 参考额度 ¥74.95", v.subline)
        assertEquals("额度用尽", v.stateChip)
        assertEquals("额度用尽", v.shortLabel)
        assertEquals("今日参考额度已用完，已花 ¥74.95 / 参考额度 ¥74.95", v.progressStateDescription)
        assertFalse(v.progressStateDescription.contains("超出"))
        assertFalse(v.progressStateDescription.contains("−"))
    }

    // ---------------------------------------------------------------- OVER / 缺口

    @Test
    fun over13360Against7495ShowsPositiveGapAndQuotaMarker() {
        val v = M5BudgetVisual.fromValues(planCents = 7495L, usedCents = 13_360L, remainingCents = -5_865L)
        assertEquals(M5BudgetVisualState.OVER, v.state)
        assertTrue(v.over)
        assertEquals(5865L, v.overCents)
        assertEquals(78, v.overPercent)
        assertEquals(178, v.usedPercent)
        assertEquals("今天已超出", v.title)
        assertEquals("¥58.65", v.amountText)
        assertEquals("已花 ¥133.60", v.usedText)
        assertEquals("参考额度 ¥74.95", v.quotaText)
        assertEquals("已花 ¥133.60 / 参考额度 ¥74.95", v.subline)
        assertEquals("超出额度 78%", v.stateChip)
        assertEquals("已超出 78%", v.shortLabel)
        // Bar spans max(used, quota) = used; quota region is 56.1%, overflow is 43.9%, tick at the boundary.
        assertEquals(1f, v.fillRatio, 0f)
        assertEquals(1f, v.progressValue, 0f)
        assertEquals(0.5610f, v.quotaRatioInOver, 0.0002f)
        assertEquals(0.4390f, v.overflowRatio, 0.0002f)
        assertEquals(v.quotaRatioInOver, v.quotaMarkerRatio!!, 0f)
        assertEquals(1f, v.quotaRatioInOver + v.overflowRatio, 0.0001f)
        assertEquals(5865L, -v.remainingCents)
        assertEquals(
            "今天已超出 ¥58.65，已花 ¥133.60 / 参考额度 ¥74.95，超出额度 78%",
            v.progressStateDescription
        )
        // The old "今天还能花 −¥58.65" expression must never appear: gap amount is positive and uses no minus.
        assertFalse(v.amountText.contains("−"))
        assertFalse(v.amountText.contains("-"))
        assertFalse(v.subline.contains("−"))
        assertFalse(v.progressStateDescription.contains("−"))
        assertFalse(v.progressStateDescription.contains("今天还能花"))
    }

    @Test
    fun overPercentRoundsRelativeToQuota() {
        // 2505 / 7495 = 33.42% -> 33%.
        val v = M5BudgetVisual.fromValues(7495L, 10_000L, -2_505L)
        assertEquals(M5BudgetVisualState.OVER, v.state)
        assertEquals(2505L, v.overCents)
        assertEquals(33, v.overPercent)
        assertEquals("超出额度 33%", v.stateChip)
        assertEquals("已超出 33%", v.shortLabel)
        assertEquals("¥25.05", v.amountText)

        // Exactly 2x quota: over = 100% of quota.
        val doubled = M5BudgetVisual.fromValues(7495L, 14_990L, -7_495L)
        assertEquals(7495L, doubled.overCents)
        assertEquals(100, doubled.overPercent)
        assertEquals("超出额度 100%", doubled.stateChip)
        assertEquals("¥74.95", doubled.amountText)

        // Over by 1 cent: never "超出额度 0%" — the percentage has a floor of 1 while over.
        val tiny = M5BudgetVisual.fromValues(7495L, 7496L, -1L)
        assertEquals(M5BudgetVisualState.OVER, tiny.state)
        assertEquals(1L, tiny.overCents)
        assertEquals(1, tiny.overPercent)
        assertEquals("¥0.01", tiny.amountText)
        assertEquals("超出额度 1%", tiny.stateChip)
    }

    @Test
    fun remainingNegativeAloneStillClassifiesOver() {
        // Defensive: even if used <= quota, a negative remaining is an over state (model precedence).
        val v = M5BudgetVisual.fromValues(planCents = 1000L, usedCents = 800L, remainingCents = -50L)
        assertEquals(M5BudgetVisualState.OVER, v.state)
        assertEquals(50L, v.overCents)
        assertEquals(5, v.overPercent)
        assertEquals("¥0.50", v.amountText)
        assertEquals("今天已超出", v.title)
        assertEquals("已花 ¥8.00 / 参考额度 ¥10.00", v.subline)
        assertEquals(1f, v.fillRatio, 0f)
        assertEquals(80, v.usedPercent)
    }

    // ---------------------------------------------------------------- ZERO / NEGATIVE QUOTA

    @Test
    fun zeroQuotaUnusedIsZeroQuotaNotAFullBarOrOver() {
        val v = M5BudgetVisual.fromValues(planCents = 0L, usedCents = 0L, remainingCents = 0L)
        assertEquals(M5BudgetVisualState.ZERO_QUOTA, v.state)
        assertFalse(v.over)
        assertEquals(0L, v.overCents)
        assertNull(v.overPercent)
        assertNull(v.usedPercent)
        assertNull(v.quotaMarkerRatio)
        assertEquals(0f, v.fillRatio, 0f)
        assertEquals(0f, v.progressValue, 0f)
        assertEquals("今天还能花", v.title)
        assertEquals("¥0.00", v.amountText)
        assertEquals("已花 ¥0.00 / 参考额度 ¥0.00", v.subline)
        assertEquals("暂无额度", v.stateChip)
        assertEquals("暂无额度", v.shortLabel)
        assertTrue(v.progressStateDescription.contains("今日暂无参考额度"))
        assertFalse(v.progressStateDescription.contains("超出"))
    }

    @Test
    fun zeroQuotaWithSpendIsOverByTheSpentAmount() {
        val v = M5BudgetVisual.fromValues(planCents = 0L, usedCents = 500L, remainingCents = -500L)
        assertEquals(M5BudgetVisualState.OVER, v.state)
        assertTrue(v.over)
        assertEquals(500L, v.overCents)
        // Over percentage is relative to quota and undefined at quota 0.
        assertNull(v.overPercent)
        assertNull(v.usedPercent)
        assertEquals("今天已超出", v.title)
        assertEquals("¥5.00", v.amountText)
        assertEquals("已花 ¥5.00 / 参考额度 ¥0.00", v.subline)
        assertEquals("超出额度", v.stateChip)
        assertEquals("已超出", v.shortLabel)
        // No quota region at all: the whole bar is overflow, marker at the far left.
        assertEquals(1f, v.fillRatio, 0f)
        assertEquals(1f, v.progressValue, 0f)
        assertEquals(0f, v.quotaRatioInOver, 0f)
        assertEquals(1f, v.overflowRatio, 0f)
        assertEquals(0f, v.quotaMarkerRatio!!, 0f)
        assertEquals("今天已超出 ¥5.00，已花 ¥5.00 / 参考额度 ¥0.00", v.progressStateDescription)
    }

    @Test
    fun negativeQuotaWithoutSpendShowsGapNotZeroQuota() {
        // 负额度（可用资金为负）即使今天没花钱也是“缺口”：参考额度 −120，今日剩余 −120 → 今天已超出 ¥120.00。
        val v = M5BudgetVisual.fromValues(planCents = -12_000L, usedCents = 0L, remainingCents = -12_000L)
        assertEquals(M5BudgetVisualState.OVER, v.state)
        assertTrue(v.over)
        assertEquals(12_000L, v.overCents)
        assertNull(v.overPercent) // 相对负额度没有百分比含义
        assertNull(v.usedPercent)
        assertEquals("今天已超出", v.title)
        assertEquals("¥120.00", v.amountText)
        assertEquals("已花 ¥0.00 / 参考额度 −¥120.00", v.subline)
        assertEquals("超出额度", v.stateChip)
        assertEquals("已超出", v.shortLabel)
        assertEquals(1f, v.fillRatio, 0f)
        assertEquals(0f, v.quotaRatioInOver, 0f)
        assertEquals(1f, v.overflowRatio, 0f)
        assertEquals(0f, v.quotaMarkerRatio!!, 0f)
        assertEquals("今天已超出 ¥120.00，已花 ¥0.00 / 参考额度 −¥120.00", v.progressStateDescription)
    }

    @Test
    fun negativeQuotaWithSpendIsOverByTheEngineDeficit() {
        // quota -120.00, used 5.00, remaining -125.00: over = used - quota = 125.00 = -remaining.
        val v = M5BudgetVisual.fromValues(planCents = -12_000L, usedCents = 500L, remainingCents = -12_500L)
        assertEquals(M5BudgetVisualState.OVER, v.state)
        assertTrue(v.over)
        assertEquals(12_500L, v.overCents)
        assertNull(v.overPercent) // 负额度不计算“超出额度百分比”
        assertEquals("¥125.00", v.amountText)
        assertEquals("已花 ¥5.00 / 参考额度 −¥120.00", v.subline)
        assertEquals("超出额度", v.stateChip)
        assertEquals("已超出", v.shortLabel)
        // 5.00 - (-120.00) = 125.00: the subline arithmetic matches the gap amount.
        assertEquals(v.usedCents - v.quotaCents, v.overCents)
        assertEquals(1f, v.fillRatio, 0f)
        assertEquals(0f, v.quotaRatioInOver, 0f)
        assertEquals(1f, v.overflowRatio, 0f)
        assertEquals(0f, v.quotaMarkerRatio!!, 0f)
    }

    // ---------------------------------------------------------------- NO_BUDGET / 旧契约兼容

    @Test
    fun unknownBudgetIsHonestNoBudget() {
        val v = M5BudgetVisual.fromBudget(null)
        assertEquals(M5BudgetVisualState.NO_BUDGET, v.state)
        assertFalse(v.known)
        assertFalse(v.over)
        assertEquals(0L, v.overCents)
        assertNull(v.overPercent)
        assertNull(v.usedPercent)
        assertEquals("信用情况待确认", v.title)
        assertEquals("—", v.amountText)
        assertEquals("已花 —", v.usedText)
        assertEquals("参考额度 —", v.quotaText)
        assertEquals("", v.subline)
        assertEquals("", v.stateChip)
        assertEquals("信用情况待确认", v.shortLabel)
        assertEquals(0f, v.fillRatio, 0f)
        assertEquals(0f, v.progressValue, 0f)
        assertNull(v.quotaMarkerRatio)
        assertTrue(v.progressStateDescription.contains("暂无预算进度"))
        assertFalse(v.skipBudget)
        assertFalse(v.estimate)
    }

    @Test
    fun endedPendingAndNotStartedSnapshotsMapToNoBudgetCopy() {
        val ended = M5BudgetVisual.fromBudget(snapshot(7495L, 13_360L, -5_865L, BudgetStatus.CYCLE_ENDED))
        assertEquals(M5BudgetVisualState.NO_BUDGET, ended.state)
        assertFalse(ended.known)
        assertFalse(ended.over)
        assertEquals(0L, ended.overCents)
        assertEquals("当前周期已结束", ended.title)
        assertEquals("—", ended.amountText)

        // 旧快照里可能仍有 PENDING_CREDIT_INFO；引擎不再产生它，模型仍按旧文案诚实降级（不阻塞，也不造额度）。
        val pending = M5BudgetVisual.fromBudget(snapshot(0L, 0L, 0L, BudgetStatus.PENDING_CREDIT_INFO))
        assertEquals(M5BudgetVisualState.NO_BUDGET, pending.state)
        assertEquals("信用情况待确认", pending.title)

        val notStarted = M5BudgetVisual.fromBudget(snapshot(0L, 0L, 0L, BudgetStatus.NOT_STARTED))
        assertEquals(M5BudgetVisualState.NO_BUDGET, notStarted.state)
        assertEquals("信用情况待确认", notStarted.title)

        // Explicit known=false wins even when raw values look over; no fake progress or over amount leaks.
        val forced = M5BudgetVisual.fromValues(7495L, 13_360L, -5_865L, known = false)
        assertEquals(M5BudgetVisualState.NO_BUDGET, forced.state)
        assertFalse(forced.over)
        assertEquals(0L, forced.overCents)
        assertEquals("—", forced.amountText)
        assertEquals(0f, forced.fillRatio, 0f)
    }

    // ---------------------------------------------------------------- fromBudget 读 m6 字段 / 旧快照兼容

    @Test
    fun fromBudgetUsesM6FieldsNotLegacyOnes() {
        // 设计稿 home.png：今日消费 32.50、参考额度 100.00、剩余 67.50；旧字段故意写成别的值，确保模型读 m6。
        val budget = snapshot(
            planCents = 99_999L, spentCents = 77_777L, remainingCents = 11_111L,
            m6TodaySpentCents = 3_250L, m6ReferenceQuotaCents = 10_000L, m6TodayRemainingCents = 6_750L,
            m6Estimate = true, m6CoveragePartial = true,
            m6CoverageNote = "按已知支出估算：已为未来 30 天（至 1月15日）内到期的应还及已发生未出账的信用消费预留；待核账户：花呗（待核差额 ¥185.00）",
            m6CoverageDays = 30, m6WindowEndEpochDay = 130L,
            m6CoverageRangeLabel = "未来 30 天 · 至 1月15日", m6FutureDueCents = 126_005L,
            daysLeft = 15
        )
        val v = M5BudgetVisual.fromBudget(budget)
        assertEquals(M5BudgetVisualState.PARTIAL, v.state)
        assertEquals(3_250L, v.usedCents)
        assertEquals(10_000L, v.quotaCents)
        assertEquals(6_750L, v.remainingCents)
        assertEquals("今天还能花", v.title)
        assertEquals("¥67.50", v.amountText)
        assertEquals("已花 ¥32.50", v.usedText)
        assertEquals("参考额度 ¥100.00", v.quotaText)
        assertEquals("已花 ¥32.50 / 参考额度 ¥100.00", v.subline)
        assertEquals("已用 32%", v.stateChip)
        assertTrue(v.estimate)
        assertTrue(v.coveragePartial)
        assertEquals(budget.m6CoverageNote, v.coverageNote)
        assertTrue(v.coverageNote.contains("按已知支出估算"))
        assertFalse(v.skipBudget)
        assertFalse(v.fullReserve)
        assertEquals(15, v.daysLeft)
        assertEquals(30, v.coverageDays)
        assertEquals(130L, v.windowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", v.coverageRangeLabel)
        assertEquals(126_005L, v.futureDueCents)
    }

    @Test
    fun fromBudgetOverAndGapUsesM6Remaining() {
        val over = M5BudgetVisual.fromBudget(
            snapshot(
                m6TodaySpentCents = 13_360L, m6ReferenceQuotaCents = 7_495L, m6TodayRemainingCents = -5_865L
            )
        )
        assertEquals(M5BudgetVisualState.OVER, over.state)
        assertEquals("今天已超出", over.title)
        assertEquals("¥58.65", over.amountText)
        assertEquals("已花 ¥133.60 / 参考额度 ¥74.95", over.subline)
        assertEquals(5865L, over.overCents)
        assertEquals(78, over.overPercent)
    }

    @Test
    fun fromBudgetEstimatedAndFullReserveAreKnownAndMarked() {
        val estimated = M5BudgetVisual.fromBudget(
            snapshot(
                m6TodaySpentCents = 0L, m6ReferenceQuotaCents = 7_495L, m6TodayRemainingCents = 7_495L,
                status = BudgetStatus.ESTIMATED, m6Estimate = true, m6CoveragePartial = true,
                m6CoverageNote = "按已知欠款全额预留：已预留全部已知欠款 ¥500.00，不限于未来 38 天（至 1月23日）；待补：信用资料尚未确认",
                m6FullReserve = true, m6CoverageDays = 38, m6WindowEndEpochDay = 138L,
                m6CoverageRangeLabel = "全部已知欠款 · 已一次预留", m6FutureDueCents = 0L
            )
        )
        assertEquals(M5BudgetVisualState.UNUSED, estimated.state)
        assertTrue(estimated.known)
        assertEquals("今天还能花", estimated.title)
        assertTrue(estimated.estimate)
        assertTrue(estimated.coveragePartial)
        assertTrue(estimated.coverageNote.contains("全额预留"))
        assertTrue(estimated.fullReserve)
        assertEquals(38, estimated.coverageDays)
        assertEquals("全部已知欠款 · 已一次预留", estimated.coverageRangeLabel)
        assertEquals(0L, estimated.futureDueCents)

        // 旧快照（只用 status=ESTIMATED，没有 m6Estimate）也视为估算态，避免“按欠款估算”标签丢失。
        val legacyEstimated = M5BudgetVisual.fromBudget(snapshot(7495L, 0L, 7495L, BudgetStatus.ESTIMATED))
        assertTrue(legacyEstimated.known)
        assertTrue(legacyEstimated.estimate)
    }

    @Test
    fun oldSnapshotWithoutM6FieldsFallsBackToLegacyDefaults() {
        // 旧快照：planCents=10000、spentCents=1000、remainingCents=9000；m6 默认值沿用这些字段。
        val legacy = snapshot(planCents = 10_000L, spentCents = 1_000L, remainingCents = 9_000L)
        val v = M5BudgetVisual.fromBudget(legacy)
        assertEquals(M5BudgetVisualState.PARTIAL, v.state)
        assertEquals(1_000L, v.usedCents)
        assertEquals(10_000L, v.quotaCents)
        assertEquals(9_000L, v.remainingCents)
        assertEquals("今天还能花", v.title)
        assertEquals("已花 ¥10.00 / 参考额度 ¥100.00", v.subline)
        assertFalse(v.estimate)
        // 旧快照没有窗口字段：默认 30 天/0/空标签/0 更晚到期（Home 不显示范围行）。
        assertEquals(30, v.coverageDays)
        assertEquals(0L, v.windowEndEpochDay)
        assertEquals("", v.coverageRangeLabel)
        assertEquals(0L, v.futureDueCents)
    }

    // ---------------------------------------------------------------- skip（未设置预算）

    @Test
    fun skipBudgetShowsTodaySpentWithoutReferenceQuota() {
        val skipped = M5BudgetVisual.fromBudget(
            snapshot(status = BudgetStatus.NOT_STARTED, m6SkipBudget = true, m6TodaySpentCents = 3_800L, daysLeft = 0)
        )
        assertEquals(M5BudgetVisualState.NO_BUDGET, skipped.state)
        assertTrue(skipped.skipBudget)
        assertFalse(skipped.known)
        assertFalse(skipped.over)
        assertEquals("今天已花", skipped.title)
        assertEquals("¥38.00", skipped.amountText)
        assertEquals("已花 ¥38.00", skipped.usedText)
        assertEquals("参考额度 —", skipped.quotaText)
        assertEquals("已花 ¥38.00", skipped.subline)
        assertEquals("今天已花", skipped.shortLabel)
        assertEquals(0f, skipped.fillRatio, 0f)
        assertEquals(0f, skipped.progressValue, 0f)
        assertFalse(skipped.estimate)
        assertTrue(skipped.progressStateDescription.contains("今天已花 ¥38.00"))
        assertEquals("", skipped.coverageRangeLabel)
        assertEquals(0L, skipped.futureDueCents)
        assertEquals(0L, skipped.windowEndEpochDay)

        // 显式 skipBudget 参数覆盖（DashboardState.budgetSkipped）：快照缺失时也返回 skip 视觉，不阻断。
        val noSnapshot = M5BudgetVisual.fromBudget(null, skipBudget = true)
        assertTrue(noSnapshot.skipBudget)
        assertEquals("今天已花", noSnapshot.title)
        assertEquals("¥0.00", noSnapshot.amountText)
        assertEquals("已花 ¥0.00", noSnapshot.subline)

        // 普通 NOT_STARTED（未 skip）仍走 NO_BUDGET 旧文案。
        val notSkipped = M5BudgetVisual.fromBudget(snapshot(status = BudgetStatus.NOT_STARTED), skipBudget = false)
        assertFalse(notSkipped.skipBudget)
        assertEquals("信用情况待确认", notSkipped.title)
    }

    // ---------------------------------------------------------------- 退款 / 隐私

    @Test
    fun refundReducesUsedAndRaisesRemainingImmediately() {
        // Same quota; before refund: used 30.00, remaining 44.95.
        val before = M5BudgetVisual.fromValues(7495L, 3000L, 4495L)
        assertEquals(M5BudgetVisualState.PARTIAL, before.state)
        assertEquals("已花 ¥30.00 / 参考额度 ¥74.95", before.subline)
        assertEquals("¥44.95", before.amountText)
        assertEquals("已用 40%", before.stateChip)
        assertEquals(0.4003f, before.fillRatio, 0.0002f)
        assertEquals(40, before.usedPercent)

        // Refund 15.00: used 15.00, remaining 59.95 -> fill and percent drop, remaining grows.
        val after = M5BudgetVisual.fromValues(7495L, 1500L, 5995L)
        assertEquals(M5BudgetVisualState.PARTIAL, after.state)
        assertEquals("已花 ¥15.00 / 参考额度 ¥74.95", after.subline)
        assertEquals("¥59.95", after.amountText)
        assertEquals("已用 20%", after.stateChip)
        assertEquals(0.2001f, after.fillRatio, 0.0002f)
        assertEquals(20, after.usedPercent)
        assertTrue(after.remainingCents > before.remainingCents)
        assertTrue(after.fillRatio < before.fillRatio)
        assertTrue(after.usedCents < before.usedCents)

        // Refund larger than today's spend: net used is negative; engine remaining is above the quota.
        // State is UNUSED (fill 0), and the subline keeps the signed net refund instead of pretending "已花 ¥5.00".
        val netRefund = M5BudgetVisual.fromValues(7495L, -500L, 7995L)
        assertEquals(M5BudgetVisualState.UNUSED, netRefund.state)
        assertEquals("¥79.95", netRefund.amountText)
        assertEquals("已花 −¥5.00 / 参考额度 ¥74.95", netRefund.subline)
        assertEquals("未消费", netRefund.stateChip)
        assertEquals(0, netRefund.usedPercent)
        assertEquals(0f, netRefund.fillRatio, 0f)
        assertEquals(0f, netRefund.progressValue, 0f)
        assertFalse(netRefund.over)
    }

    @Test
    fun stateOnlyKeepsStateAndRatioButMasksAmounts() {
        val over = M5BudgetVisual.fromValues(7495L, 13_360L, -5_865L, estimate = true, coverageNote = "note").stateOnly()
        assertTrue(over.amountsHidden)
        assertFalse(over.progressHidden)
        assertEquals("••••", over.amountText)
        assertEquals("已花 ••••", over.usedText)
        assertEquals("参考额度 ••••", over.quotaText)
        assertEquals("金额已隐藏 · 解锁查看详情", over.subline)
        // State + ratio are allowed on the lock screen ("仅展示状态"): never an amount.
        assertEquals("今天已超出", over.title)
        assertEquals("超出额度 78%", over.stateChip)
        assertEquals("已超出 78%", over.shortLabel)
        assertTrue(over.over)
        assertEquals(1f, over.fillRatio, 0f)
        assertEquals(1f, over.progressValue, 0f)
        assertEquals(0.5610f, over.quotaRatioInOver, 0.0002f)
        assertEquals(0.5610f, over.quotaMarkerRatio!!, 0.0002f)
        assertEquals("今天已超出 78%，金额已隐藏", over.progressStateDescription)
        assertFalse(over.progressStateDescription.contains("¥"))
        assertFalse(over.subline.contains("133.60"))
        assertFalse(over.subline.contains("58.65"))
        // 覆盖说明含金额（待核差额/更晚到期应还），隐私变体不下发原文；estimate 标记保留，供上层显示不含金额的标签。
        assertTrue("隐私变体保留估算标记", over.estimate)
        assertEquals("", over.coverageNote)

        val partial = M5BudgetVisual.fromValues(7495L, 4650L, 2845L).stateOnly()
        assertEquals("已用 62%", partial.stateChip)
        assertEquals("已用 62%，金额已隐藏", partial.progressStateDescription)
        assertEquals(0.6204f, partial.fillRatio, 0.0002f)
        assertFalse(partial.progressStateDescription.contains("¥"))

        val unused = M5BudgetVisual.fromValues(7495L, 0L, 7495L).stateOnly()
        assertEquals("未消费，金额已隐藏", unused.progressStateDescription)
        assertEquals("未消费", unused.stateChip)

        val exhausted = M5BudgetVisual.fromValues(7495L, 7495L, 0L).stateOnly()
        assertEquals("今日参考额度已用完，金额已隐藏", exhausted.progressStateDescription)
        assertEquals("额度用尽", exhausted.shortLabel)

        val zero = M5BudgetVisual.fromValues(0L, 0L, 0L).stateOnly()
        assertEquals("今日暂无参考额度，金额已隐藏", zero.progressStateDescription)
        assertEquals("暂无额度", zero.shortLabel)

        val noBudget = M5BudgetVisual.fromBudget(null).stateOnly()
        assertTrue(noBudget.amountsHidden)
        assertEquals("—", noBudget.amountText)
        assertEquals("信用情况待确认", noBudget.title)
    }

    @Test
    fun hiddenMasksStatePercentAmountsAndBar() {
        val hidden = M5BudgetVisual.fromValues(7495L, 13_360L, -5_865L).hidden()
        assertTrue(hidden.amountsHidden)
        assertTrue(hidden.progressHidden)
        assertEquals(M5BudgetVisualState.NO_BUDGET, hidden.state)
        assertFalse(hidden.known)
        assertFalse(hidden.over)
        assertEquals("预算状态已隐藏", hidden.title)
        assertEquals("••••", hidden.amountText)
        assertEquals("已花 ••••", hidden.usedText)
        assertEquals("参考额度 ••••", hidden.quotaText)
        assertEquals("金额已隐藏", hidden.subline)
        assertEquals("金额已隐藏", hidden.stateChip)
        assertEquals("金额已隐藏", hidden.shortLabel)
        assertEquals(0L, hidden.overCents)
        assertNull(hidden.overPercent)
        assertNull(hidden.usedPercent)
        assertEquals(0f, hidden.fillRatio, 0f)
        assertEquals(0f, hidden.quotaRatioInOver, 0f)
        assertEquals(0f, hidden.overflowRatio, 0f)
        assertNull(hidden.quotaMarkerRatio)
        assertEquals(0f, hidden.progressValue, 0f)
        assertEquals("预算状态已隐藏", hidden.progressStateDescription)
        assertFalse(hidden.progressStateDescription.contains("¥"))
        assertFalse(hidden.progressStateDescription.contains("%"))
        assertFalse(hidden.subline.contains("¥"))
        assertFalse("完全隐藏不得泄露覆盖说明里的金额/账户", hidden.estimate)
        assertEquals("", hidden.coverageNote)

        // Hidden wins over every budget state, including zero quota and no budget.
        val hiddenZero = M5BudgetVisual.fromValues(0L, 0L, 0L).hidden()
        assertEquals("金额已隐藏", hiddenZero.stateChip)
        assertEquals(0f, hiddenZero.fillRatio, 0f)
        val hiddenNoBudget = M5BudgetVisual.fromBudget(null).hidden()
        assertEquals("预算状态已隐藏", hiddenNoBudget.title)
        assertEquals("••••", hiddenNoBudget.amountText)
        assertTrue(hiddenNoBudget.progressHidden)
    }

    @Test
    fun coverageRangeFieldsFlowThroughVisualAndRespectPrivacy() {
        val active = M5BudgetVisual.fromBudget(
            snapshot(
                m6TodaySpentCents = 3_250L, m6ReferenceQuotaCents = 10_000L, m6TodayRemainingCents = 6_750L,
                m6CoverageDays = 30, m6WindowEndEpochDay = 130L,
                m6CoverageRangeLabel = "未来 30 天 · 至 1月15日", m6FutureDueCents = 126_005L,
                m6CoverageNote = "含金额的说明", m6Estimate = true, m6CoveragePartial = true
            )
        )
        assertEquals(30, active.coverageDays)
        assertEquals(130L, active.windowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", active.coverageRangeLabel)
        assertEquals(126_005L, active.futureDueCents)

        // 仅展示状态：范围标签保留（不含金额），未来到期金额与含金额说明清空。
        val stateOnly = active.stateOnly()
        assertEquals("未来 30 天 · 至 1月15日", stateOnly.coverageRangeLabel)
        assertEquals(0L, stateOnly.futureDueCents)
        assertEquals("", stateOnly.coverageNote)
        assertTrue(stateOnly.estimate)

        // 完全隐藏：范围标签/未来到期/说明/估算标记全部清空，不泄露金额或账户。
        val hidden = active.hidden()
        assertEquals("", hidden.coverageRangeLabel)
        assertEquals(0L, hidden.futureDueCents)
        assertEquals("", hidden.coverageNote)
        assertFalse(hidden.estimate)

        // 非活跃预算（周期结束）：即使快照残留范围字段，视觉也不展示范围行/更晚到期。
        val ended = M5BudgetVisual.fromBudget(
            snapshot(
                status = BudgetStatus.CYCLE_ENDED, m6CoverageDays = 30, m6WindowEndEpochDay = 130L,
                m6CoverageRangeLabel = "未来 30 天 · 至 1月15日", m6FutureDueCents = 12_345L
            ),
            known = false
        )
        assertEquals("", ended.coverageRangeLabel)
        assertEquals(0L, ended.futureDueCents)
        assertEquals("当前周期已结束", ended.title)

        // fromValues 可选参数透传；旧调用不传时默认 30 / 0 / "" / 0。
        val values = M5BudgetVisual.fromValues(
            7_495L, 0L, 7_495L,
            coverageDays = 45, windowEndEpochDay = 145L,
            coverageRangeLabel = "未来 45 天 · 至 1月30日", futureDueCents = 1_000L
        )
        assertEquals(45, values.coverageDays)
        assertEquals(145L, values.windowEndEpochDay)
        assertEquals("未来 45 天 · 至 1月30日", values.coverageRangeLabel)
        assertEquals(1_000L, values.futureDueCents)
        val legacy = M5BudgetVisual.fromValues(7_495L, 0L, 7_495L)
        assertEquals(30, legacy.coverageDays)
        assertEquals(0L, legacy.windowEndEpochDay)
        assertEquals("", legacy.coverageRangeLabel)
        assertEquals(0L, legacy.futureDueCents)
    }
}
