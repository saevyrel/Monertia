package com.monertia.app.data

import com.monertia.app.service.M6InstantCopy
import com.monertia.app.service.M6LiveCopy
import com.monertia.app.ui.m5.theme.M5LockPrivacy
import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 native Live notification copy / privacy matrix (pure JVM; no Android runtime needed).
 *
 * M6 copy contract (system.png + acceptance):
 * - default title/body: "今天还能花 ¥67.50" / "已花 ¥32.50 · 参考额度 ¥100.00";
 * - over: "今天已超出 ¥58.65" + "已花 … · 参考额度 … · 超出额度 78%";
 * - states: 今天还能花 / 今天已超出 / 今天已花 (skip) / 今日额度已用完 / 今日暂无额度;
 * - estimate: appends "按已知支出估算"; not ready: neutral copy, only known items, never a "补资料任务" nag;
 * - hidden (global hide / lock HIDDEN): "今日账本已更新" / "点按查看详情" — no amount, state or percentage;
 * - lock STATE_ONLY: state + percentage, no ¥ amount, no state leakage on HIDDEN.
 * Instant receipt/pending copy keeps the 0.6.0 matrix with the M6 budget wording.
 */
class M6NotificationCopyTest {

    // ---------------------------------------------------------------- fixtures

    private val today = 20803L // 2026-12-16

    private fun budget(
        quotaCents: Long = 10000L,
        spentCents: Long = 3250L,
        remainingCents: Long? = null,
        daysLeft: Int = 15,
        status: BudgetStatus = BudgetStatus.ACTIVE,
        runwayDays: Int? = null,
        coveragePartial: Boolean = false,
        coverageNote: String = "",
        skipBudget: Boolean = false
    ): BudgetSnapshot {
        val remaining = remainingCents ?: (quotaCents - spentCents)
        return BudgetSnapshot(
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
            planCents = quotaCents,
            spentCents = spentCents,
            remainingCents = remaining,
            plan = null,
            planIsNew = false,
            recalcRequired = false,
            creditAccounts = emptyList(),
            consumptionTodayCents = spentCents,
            budgetUsedTodayCents = spentCents,
            runwayDays = runwayDays,
            m6TodaySpentCents = spentCents,
            m6ReferenceQuotaCents = quotaCents,
            m6TodayRemainingCents = remaining,
            m6AvailableCents = 500_000L,
            m6ReservedCents = 0L,
            m6CoveragePartial = coveragePartial,
            m6CoverageNote = coverageNote,
            m6SkipBudget = skipBudget
        )
    }

    private fun tx(
        id: Long = 9L,
        amountCents: Long = 2345L,
        merchant: String? = "Luckin Coffee",
        channel: String? = "微信支付"
    ) = TxListItem(
        id = id, type = TxType.EXPENSE_CASH, amountCents = amountCents, merchant = merchant, channel = channel,
        category = "餐饮", occurredAt = 1_797_377_742_910L, status = TxStatus.POSTED,
        fundingLabels = emptyList(), sourceCount = 1, note = "", source = "AUTO"
    )

    private fun pending(
        id: Long = 2L,
        amountCents: Long? = 13360L,
        counterparty: String? = "工商银行",
        title: String = "工商银行"
    ) = PendingView(
        id = id, kind = PendingKind.AMBIGUOUS_MATCH, status = PendingStatus.WAITING_FOR_CLASSIFICATION,
        title = title, text = "", counterparty = counterparty, sourcePackage = "com.icbc",
        occurredAt = 1_797_377_000_000L, discoveredAt = 1_797_377_000_000L, amountCents = amountCents,
        directionHint = DirectionHint.UNKNOWN, evidenceCount = 1
    )

    private fun state(
        budget: BudgetSnapshot? = budget(),
        hideAmounts: Boolean = false,
        budgetSkipped: Boolean = false,
        receiptEnabled: Boolean = true,
        txs: List<TxListItem> = listOf(tx()),
        pendings: List<PendingView> = listOf(pending())
    ) = DashboardState(
        onboarded = true, loadedAt = 1_797_380_000_000L, budget = budget,
        hideAmounts = hideAmounts, budgetSkipped = budgetSkipped,
        receiptEnabled = receiptEnabled, recentTransactions = txs, pending = pendings
    )

    // ---------------------------------------------------------------- state mapping / default copy

    @Test fun defaultStateShowsSpendAndReferenceQuota() {
        // system.png: 今天还能花 ¥67.50 / 已花 ¥32.50 · 参考额度 ¥100.00
        val s = state(budget(quotaCents = 10000L, spentCents = 3250L, daysLeft = 15))
        val v = M6LiveCopy.visual(s)
        assertEquals(M6LiveCopy.State.PARTIAL, v.state)
        assertEquals(3250L, v.todaySpentCents)
        assertEquals(10000L, v.referenceQuotaCents)
        assertEquals(6750L, v.todayRemainingCents)
        assertEquals(33, v.progressPercent) // 32.5% rounds to 33 for the system bar
        assertFalse(v.estimate)

        val c = M6LiveCopy.liveMain(s)
        assertEquals("今天还能花 ¥67.50", c.title)
        assertEquals("已花 ¥32.50 · 参考额度 ¥100.00", c.text)
        assertTrue(c.bigText.contains("已花 ¥32.50 · 参考额度 ¥100.00"))
        assertTrue(c.bigText.contains("本周期剩余 15 天"))
        assertTrue(c.bigText.contains("点按查看今日明细"))
        assertEquals(33, c.progressPercent)
        assertFalse(c.over)
        assertFalse("no Monertia Live brand in title", c.title.contains("Monertia"))
        assertFalse("no Monertia brand anywhere", c.bigText.contains("Monertia"))
        // Never nag to "complete profile / materials".
        for (field in listOf(c.title, c.text, c.bigText)) {
            assertFalse(field.contains("补资料"))
            assertFalse(field.contains("补全"))
            assertFalse(field.contains("待确认"))
        }
    }

    @Test fun nearThresholdIs85PercentAndPartialKeepsRoundedBar() {
        val near = M6LiveCopy.visual(state(budget(quotaCents = 10000L, spentCents = 8500L, remainingCents = 1500L)))
        assertEquals(M6LiveCopy.State.NEAR, near.state)
        assertEquals(85, near.progressPercent)
        assertEquals(85, near.usedPercent)
        assertEquals("今天还能花 ¥15.00", M6LiveCopy.liveMain(state(budget(quotaCents = 10000L, spentCents = 8500L, remainingCents = 1500L))).title)

        val partialState = state(budget(quotaCents = 10000L, spentCents = 8499L, remainingCents = 1501L))
        val partial = M6LiveCopy.visual(partialState)
        assertEquals(M6LiveCopy.State.PARTIAL, partial.state)
        assertEquals(84, partial.usedPercent) // floored used/quota
        assertEquals(85, partial.progressPercent) // bar rounds to 85
        assertEquals("今天还能花 ¥15.01", M6LiveCopy.liveMain(partialState).title)
    }

    @Test fun exhaustedStateIsHonestAndNotOver() {
        val s = state(budget(quotaCents = 7495L, spentCents = 7495L, remainingCents = 0L, daysLeft = 8))
        val v = M6LiveCopy.visual(s)
        assertEquals(M6LiveCopy.State.EXHAUSTED, v.state)
        assertEquals(0L, v.overCents)
        assertEquals(100, v.progressPercent)
        val c = M6LiveCopy.liveMain(s)
        assertEquals("今日额度已用完", c.title)
        assertEquals("已花 ¥74.95 · 参考额度 ¥74.95", c.text)
        assertFalse(c.title.contains("超出"))
        assertTrue(c.bigText.contains("今日额度已用完"))
        assertTrue(c.bigText.contains("本周期剩余 8 天"))
        assertEquals(100, c.progressPercent)
        assertFalse(c.over)
    }

    @Test fun overStateShowsPositiveOverAmountAndOverPercent() {
        // used 133.60 / quota 74.95 → over 58.65 (positive amount), 78% over.
        val s = state(budget(quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L, daysLeft = 8))
        val v = M6LiveCopy.visual(s)
        assertEquals(M6LiveCopy.State.OVER, v.state)
        assertEquals(5865L, v.overCents)
        assertEquals(78, v.overPercent)
        assertEquals(100, v.progressPercent)
        assertEquals(178, v.usedPercent)
        assertTrue(v.over)

        val c = M6LiveCopy.liveMain(s)
        assertEquals("今天已超出 ¥58.65", c.title)
        assertFalse("over amount must be positive", c.title.contains("−") || c.title.contains("-¥"))
        assertEquals("已花 ¥133.60 · 参考额度 ¥74.95 · 超出额度 78%", c.text)
        assertTrue(c.bigText.contains("超出额度 78%"))
        assertTrue(c.bigText.contains("本周期剩余 8 天"))
        assertTrue(c.over)
        assertEquals(100, c.progressPercent)
    }

    @Test fun zeroQuotaIsHonestWithoutProgressBar() {
        val s = state(budget(quotaCents = 0L, spentCents = 0L, remainingCents = 0L))
        val v = M6LiveCopy.visual(s)
        assertEquals(M6LiveCopy.State.ZERO_QUOTA, v.state)
        assertNull(v.progressPercent)
        val c = M6LiveCopy.liveMain(s)
        assertEquals("今日暂无额度", c.title)
        assertEquals("已花 ¥0.00 · 参考额度 ¥0.00", c.text)
        assertNull(c.progressPercent)
        assertFalse(c.over)
    }

    @Test fun zeroQuotaWithSpendingIsOverNotZero() {
        val s = state(budget(quotaCents = 0L, spentCents = 500L, remainingCents = -500L))
        val v = M6LiveCopy.visual(s)
        assertEquals(M6LiveCopy.State.OVER, v.state)
        assertEquals(500L, v.overCents)
        assertNull(v.overPercent) // no positive quota to take a percentage of
        val c = M6LiveCopy.liveMain(s)
        assertEquals("今天已超出 ¥5.00", c.title)
        assertEquals("已花 ¥5.00 · 参考额度 ¥0.00 · 已超出参考额度", c.text)
        assertTrue(c.bigText.contains("已超出参考额度"))
        assertEquals(100, c.progressPercent)
    }

    // ---------------------------------------------------------------- skip / not ready / estimate

    @Test fun skipBudgetShowsOnlyKnownSpendingNeverFakeQuotaOrNagging() {
        // Skipped onboarding: only today's spending is known; no reference quota, no "今天还能花 ¥0.00".
        val b = budget(quotaCents = 0L, spentCents = 3250L, remainingCents = 0L, status = BudgetStatus.NOT_STARTED, skipBudget = true)
        val s = state(budget = b, budgetSkipped = true)
        val v = M6LiveCopy.visual(s)
        assertEquals(M6LiveCopy.State.SKIP, v.state)
        assertEquals(3250L, v.todaySpentCents)
        val c = M6LiveCopy.liveMain(s)
        assertEquals("skip", c.kind)
        assertEquals("今天已花 ¥32.50", c.title)
        assertEquals("点按查看今日明细", c.text)
        assertTrue(c.bigText.startsWith("今天已花 ¥32.50"))
        assertTrue(c.bigText.contains("点按查看今日明细"))
        assertNull(c.progressPercent)
        assertFalse(c.over)
        for (field in listOf(c.title, c.text, c.bigText)) {
            assertFalse("skip must not invent a quota: $field", field.contains("参考额度") || field.contains("今天还能花"))
            assertFalse("skip must not nag: $field", field.contains("补资料") || field.contains("补全") || field.contains("待确认"))
        }

        // Also works when the snapshot has not been built yet (budget == null + budgetSkipped).
        val nullBudget = M6LiveCopy.liveMain(state(budget = null, budgetSkipped = true))
        assertEquals("skip", nullBudget.kind)
        assertEquals("今天已花 ¥0.00", nullBudget.title)
        assertEquals("点按查看今日明细", nullBudget.text)
        assertEquals(M6LiveCopy.State.SKIP, M6LiveCopy.visual(state(budget = null, budgetSkipped = true)).state)
    }

    @Test fun notReadyAndEndedHaveShortHonestCopy() {
        val notReady = M6LiveCopy.liveMain(state(budget = null))
        assertEquals("not_ready", notReady.kind)
        assertEquals("今日账本已更新", notReady.title)
        assertEquals("点按查看详情", notReady.text)
        assertNull(notReady.progressPercent)

        val endedState = state(budget = budget(quotaCents = 0L, spentCents = 0L, remainingCents = 0L, status = BudgetStatus.CYCLE_ENDED))
        assertEquals(M6LiveCopy.State.ENDED, M6LiveCopy.visual(endedState).state)
        val ended = M6LiveCopy.liveMain(endedState)
        assertEquals("预算周期已结束", ended.title)
        assertEquals("点按查看今日明细", ended.text)
        assertNull(ended.progressPercent)
        for (c in listOf(notReady, ended)) {
            assertFalse(c.title.contains("Monertia"))
            assertFalse(c.bigText.contains("¥"))
            assertFalse(c.bigText.contains("补资料"))
        }
    }

    @Test fun estimateStateMarksKnownSpendingBasis() {
        // Full-reserve ESTIMATED status.
        val estimated = state(
            budget(
                quotaCents = 10000L, spentCents = 3250L, status = BudgetStatus.ESTIMATED,
                coveragePartial = true, coverageNote = "按已知欠款保守估算：仅预留已录入的到期义务"
            )
        )
        assertTrue(M6LiveCopy.visual(estimated).estimate)
        val c = M6LiveCopy.liveMain(estimated)
        assertEquals("今天还能花 ¥67.50", c.title)
        assertEquals("已花 ¥32.50 · 参考额度 ¥100.00 · 按已知支出估算", c.text)
        assertTrue(c.bigText.contains("按已知支出估算"))
        assertEquals(33, c.progressPercent)

        // Normal ACTIVE budget with incomplete credit coverage is also an estimate (never blocked).
        val activeIncomplete = state(
            budget(
                quotaCents = 10000L, spentCents = 3250L, status = BudgetStatus.ACTIVE,
                coveragePartial = true, coverageNote = "信用资料不完整：仅按已知消费与本期应还估算，未覆盖部分未全额预留"
            )
        )
        assertTrue(M6LiveCopy.visual(activeIncomplete).estimate)
        val ci = M6LiveCopy.liveMain(activeIncomplete)
        assertEquals("今天还能花 ¥67.50", ci.title)
        assertEquals("已花 ¥32.50 · 参考额度 ¥100.00 · 按已知支出估算", ci.text)
        assertEquals("信用资料不完整：仅按已知消费与本期应还估算，未覆盖部分未全额预留", M6LiveCopy.visual(activeIncomplete).coverageNote)

        // Complete confirmed budget: no estimate label.
        val complete = state(budget(quotaCents = 10000L, spentCents = 3250L))
        assertFalse(M6LiveCopy.visual(complete).estimate)
        assertFalse(M6LiveCopy.liveMain(complete).text.contains("按已知支出估算"))
    }

    @Test fun estimateOverKeepsOverWordingAndEstimateLabel() {
        val s = state(
            budget(
                quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L, daysLeft = 8,
                coveragePartial = true, coverageNote = "信用资料不完整"
            )
        )
        val c = M6LiveCopy.liveMain(s)
        assertEquals("今天已超出 ¥58.65", c.title)
        assertEquals("已花 ¥133.60 · 参考额度 ¥74.95 · 超出额度 78% · 按已知支出估算", c.text)
        assertTrue(c.bigText.contains("按已知支出估算"))
        assertEquals(100, c.progressPercent)
        assertTrue(c.over)
    }

    // ---------------------------------------------------------------- lock privacy matrix

    @Test fun stateOnlyPublicHidesAmountsAndShowsStateAndPercent() {
        val s = state(budget(quotaCents = 10000L, spentCents = 3250L))
        val c = M6LiveCopy.livePublic(s, M5LockPrivacy.STATE_ONLY.level)
        assertEquals("今日预算状态", c.title)
        assertEquals("33% 已用 · 金额已隐藏 · 解锁查看详情", c.text)
        assertFalse(c.text.contains("¥"))
        assertFalse(c.bigText.contains("¥"))
        assertFalse(c.text.contains("67.50"))
        assertFalse(c.text.contains("32.50"))
        assertEquals(33, c.progressPercent)
        assertFalse(c.over)
        // Main (unlocked shade) is still full.
        assertEquals("今天还能花 ¥67.50", M6LiveCopy.liveMain(s).title)
        assertEquals("已花 ¥32.50 · 参考额度 ¥100.00", M6LiveCopy.liveMain(s).text)
    }

    @Test fun stateOnlyOverShowsStateWithoutAmount() {
        val s = state(budget(quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L))
        val c = M6LiveCopy.livePublic(s, M5LockPrivacy.STATE_ONLY.level)
        assertEquals("今日预算状态", c.title)
        assertEquals("今天已超出 · 金额已隐藏 · 解锁查看详情", c.text)
        for (field in listOf(c.title, c.text, c.bigText)) {
            assertFalse(field.contains("¥"))
            assertFalse(field.contains("58.65"))
            assertFalse(field.contains("133.60"))
            assertFalse(field.contains("74.95"))
        }
        assertEquals(100, c.progressPercent)
        assertTrue(c.over)
    }

    @Test fun stateOnlyUnusedExhaustedZeroAndSkip() {
        val unused = M6LiveCopy.livePublic(state(budget(quotaCents = 10000L, spentCents = 0L)), M5LockPrivacy.STATE_ONLY.level)
        assertEquals("0% 已用 · 金额已隐藏 · 解锁查看详情", unused.text)
        assertEquals(0, unused.progressPercent)

        val exhausted = M6LiveCopy.livePublic(
            state(budget(quotaCents = 7495L, spentCents = 7495L, remainingCents = 0L)), M5LockPrivacy.STATE_ONLY.level
        )
        assertEquals("额度用尽 · 金额已隐藏 · 解锁查看详情", exhausted.text)
        assertFalse(exhausted.text.contains("¥"))
        assertEquals(100, exhausted.progressPercent)

        val zero = M6LiveCopy.livePublic(
            state(budget(quotaCents = 0L, spentCents = 0L, remainingCents = 0L)), M5LockPrivacy.STATE_ONLY.level
        )
        assertEquals("今日预算状态", zero.title)
        assertEquals("暂无额度 · 金额已隐藏 · 解锁查看详情", zero.text)
        assertFalse(zero.text.contains("¥"))
        assertNull(zero.progressPercent)

        val skip = M6LiveCopy.livePublic(
            state(
                budget = budget(quotaCents = 0L, spentCents = 3250L, remainingCents = 0L, status = BudgetStatus.NOT_STARTED, skipBudget = true),
                budgetSkipped = true
            ),
            M5LockPrivacy.STATE_ONLY.level
        )
        assertEquals("今日预算状态", skip.title)
        assertEquals("今天已花 · 金额已隐藏 · 解锁查看详情", skip.text)
        assertFalse("state-only skip must not leak the amount", skip.text.contains("¥") || skip.text.contains("32.50"))
        assertNull(skip.progressPercent)
    }

    @Test fun stateOnlyEndedAndNotReady() {
        val ended = state(budget = budget(quotaCents = 0L, spentCents = 0L, remainingCents = 0L, status = BudgetStatus.CYCLE_ENDED))
        val c = M6LiveCopy.livePublic(ended, M5LockPrivacy.STATE_ONLY.level)
        assertEquals("今日预算状态", c.title)
        assertEquals("预算周期已结束 · 解锁查看详情", c.text)
        assertFalse(c.text.contains("¥"))
        assertNull(c.progressPercent)

        val notReady = M6LiveCopy.livePublic(state(budget = null), M5LockPrivacy.STATE_ONLY.level)
        assertEquals("今日预算状态", notReady.title)
        assertEquals("金额已隐藏 · 解锁查看详情", notReady.text)
        assertFalse(notReady.text.contains("¥"))
        assertNull(notReady.progressPercent)
        assertFalse(notReady.text.contains("补资料"))
    }

    @Test fun fullLockPrivacyMirrorsMain() {
        for (s in listOf(
            state(budget(quotaCents = 10000L, spentCents = 3250L)),
            state(budget(quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L)),
            state(budget(quotaCents = 0L, spentCents = 0L, remainingCents = 0L)),
            state(budget(quotaCents = 0L, spentCents = 3250L, remainingCents = 0L, status = BudgetStatus.NOT_STARTED, skipBudget = true), budgetSkipped = true)
        )) {
            assertEquals(M6LiveCopy.liveMain(s), M6LiveCopy.livePublic(s, M5LockPrivacy.FULL.level))
        }
    }

    @Test fun hiddenLockPrivacyShowsLedgerUpdatedCopyWithoutState() {
        val s = state(budget(quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L))
        val c = M6LiveCopy.livePublic(s, M5LockPrivacy.HIDDEN.level)
        assertEquals("hidden", c.kind)
        assertEquals("今日账本已更新", c.title)
        assertEquals("点按查看详情", c.text)
        assertEquals("点按查看详情", c.bigText)
        assertNull(c.progressPercent)
        assertFalse(c.over)
        for (field in listOf(c.title, c.text, c.bigText)) {
            assertFalse("hidden must not leak amounts: $field", field.contains("¥"))
            assertFalse("hidden must not leak state: $field", field.contains("超出") || field.contains("还能花") || field.contains("已花"))
            assertFalse("hidden must not leak percent: $field", field.contains("%"))
            assertFalse(field.contains("Monertia"))
        }
        // The unlocked shade stays full unless global hide is on.
        assertEquals("今天已超出 ¥58.65", M6LiveCopy.liveMain(s).title)
    }

    @Test fun globalHideAmountsForcesHiddenEverywhere() {
        val s = state(budget(quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L), hideAmounts = true)
        val expected = M6LiveCopy.livePublic(s, M5LockPrivacy.HIDDEN.level)
        for (mode in listOf(M5LockPrivacy.FULL.level, M5LockPrivacy.STATE_ONLY.level, M5LockPrivacy.HIDDEN.level)) {
            assertEquals("global hide overrides lockPrivacy=$mode", expected, M6LiveCopy.livePublic(s, mode))
            assertEquals(expected, M6LiveCopy.live(s, mode))
        }
        assertEquals(expected, M6LiveCopy.liveMain(s))
        assertEquals("今日账本已更新", expected.title)
        assertEquals("点按查看详情", expected.text)
        assertEquals("点按查看详情", expected.bigText)
        assertNull(expected.progressPercent)
        // No merchant / amount / state / raw text leaks.
        for (field in listOf(expected.title, expected.text, expected.bigText)) {
            assertFalse(field.contains("¥"))
            assertFalse(field.contains("133"))
            assertFalse(field.contains("74.95"))
            assertFalse(field.contains("58.65"))
            assertFalse(field.contains("超出"))
            assertFalse(field.contains("工商"))
            assertFalse(field.contains("Luckin"))
        }
    }

    @Test fun unknownLockPrivacyModeFallsBackToStateOnly() {
        val s = state(budget(quotaCents = 10000L, spentCents = 3250L))
        assertEquals(M6LiveCopy.livePublic(s, M5LockPrivacy.STATE_ONLY.level), M6LiveCopy.livePublic(s, 99))
    }

    // ---------------------------------------------------------------- instant copy (receipt / pending)

    @Test fun receiptFullCopyIsNativeAndCarriesM6BudgetWording() {
        val s = state(budget(quotaCents = 29642L, spentCents = 6395L, runwayDays = 93))
        val t = M6InstantCopy.receiptFull(s, tx())
        assertEquals("已记一笔 ¥23.45", t.title)
        assertEquals("Luckin Coffee · 微信支付 · 今天还能花 ¥232.47 · 跑道约 93 天", t.text)
        assertEquals(t, M6InstantCopy.receiptPublic(s, tx(), M5LockPrivacy.FULL.level))
        // No channel/merchant fallback when missing.
        val bare = M6InstantCopy.receiptFull(s, tx(merchant = null, channel = null))
        assertEquals("已记一笔 ¥23.45", bare.title)
        assertEquals("自动记账 · 今天还能花 ¥232.47 · 跑道约 93 天", bare.text)
    }

    @Test fun receiptFullCopyMarksOverAndEstimate() {
        val over = state(budget(quotaCents = 7495L, spentCents = 13360L, remainingCents = -5865L))
        val overText = M6InstantCopy.receiptFull(over, tx())
        assertEquals("已记一笔 ¥23.45", overText.title)
        assertTrue(overText.text.contains("今天已超出 ¥58.65"))

        val estimate = state(
            budget(
                quotaCents = 10000L, spentCents = 3250L, status = BudgetStatus.ESTIMATED,
                coveragePartial = true, runwayDays = 12
            )
        )
        val estText = M6InstantCopy.receiptFull(estimate, tx())
        assertTrue(estText.text.contains("已花 ¥32.50 · 参考额度 ¥100.00"))
        assertTrue(estText.text.contains("按已知支出估算"))
    }

    @Test fun receiptMainHidesUnderGlobalHideAndPublicFollowsLockPrivacy() {
        val s = state(budget(quotaCents = 29642L, spentCents = 6395L))
        assertEquals(M6InstantCopy.Texts("已记一笔交易", "解锁后查看交易详情"), M6InstantCopy.receiptMain(s.copy(hideAmounts = true), tx()))
        // Public: FULL mirrors full; STATE_ONLY generic; HIDDEN / global hide minimal.
        val pubFull = M6InstantCopy.receiptPublic(s, tx(), M5LockPrivacy.FULL.level)
        assertEquals("已记一笔 ¥23.45", pubFull.title)
        assertEquals(M6InstantCopy.Texts("已记一笔交易", "解锁后查看交易详情"), M6InstantCopy.receiptPublic(s, tx(), M5LockPrivacy.STATE_ONLY.level))
        assertEquals(M6InstantCopy.Texts("有新动态", "点按查看"), M6InstantCopy.receiptPublic(s, tx(), M5LockPrivacy.HIDDEN.level))
        assertEquals(M6InstantCopy.Texts("有新动态", "点按查看"), M6InstantCopy.receiptPublic(s.copy(hideAmounts = true), tx(), M5LockPrivacy.FULL.level))
        // No exact amount / merchant in redacted public variants.
        for (t in listOf(
            M6InstantCopy.receiptPublic(s, tx(), M5LockPrivacy.STATE_ONLY.level),
            M6InstantCopy.receiptPublic(s, tx(), M5LockPrivacy.HIDDEN.level),
            M6InstantCopy.receiptPublic(s.copy(hideAmounts = true), tx(), M5LockPrivacy.FULL.level)
        )) {
            assertFalse(t.title.contains("23.45"))
            assertFalse(t.text.contains("23.45"))
            assertFalse(t.text.contains("Luckin"))
            assertFalse(t.text.contains("微信支付"))
        }
    }

    @Test fun pendingMainAndPublicMatrix() {
        val s = state(pendings = listOf(pending()))
        val full = M6InstantCopy.pendingFull(pending())
        assertEquals("有一笔待确认 ¥133.60", full.title)
        assertEquals("工商银行 · 确认前不计入今天", full.text)
        assertEquals(full, M6InstantCopy.pendingPublic(s, pending(), M5LockPrivacy.FULL.level))
        assertEquals(full, M6InstantCopy.pendingMain(s, pending()))
        assertEquals(M6InstantCopy.Texts("有交易待确认", "解锁后查看待处理交易"), M6InstantCopy.pendingMain(s.copy(hideAmounts = true), pending()))
        assertEquals(M6InstantCopy.Texts("有交易待确认", "解锁后查看待处理交易"), M6InstantCopy.pendingPublic(s, pending(), M5LockPrivacy.STATE_ONLY.level))
        assertEquals(M6InstantCopy.Texts("有新动态", "点按查看"), M6InstantCopy.pendingPublic(s, pending(), M5LockPrivacy.HIDDEN.level))
        assertEquals(M6InstantCopy.Texts("有新动态", "点按查看"), M6InstantCopy.pendingPublic(s.copy(hideAmounts = true), pending(), M5LockPrivacy.FULL.level))
    }

    @Test fun pendingWithoutAmountOrCounterpartyUsesGenericHonestCopy() {
        val noAmount = M6InstantCopy.pendingFull(pending(amountCents = null, counterparty = "微信支付"))
        assertEquals("有交易待确认", noAmount.title)
        assertEquals("微信支付 · 确认前不计入今天", noAmount.text)
        val bare = M6InstantCopy.pendingFull(pending(amountCents = null, counterparty = null, title = ""))
        assertEquals("有交易待确认", bare.title)
        assertEquals("点按核对 · 确认前不计入今天", bare.text)
        val cleared = M6InstantCopy.pendingFull(pending(amountCents = 500L, counterparty = null, title = PENDING_CLEARED_OPEN_TITLE))
        assertEquals("有一笔待确认 ¥5.00", cleared.title)
        assertEquals("点按核对 · 确认前不计入今天", cleared.text)
    }
}
