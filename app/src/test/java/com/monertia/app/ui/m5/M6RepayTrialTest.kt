package com.monertia.app.ui.m5

import com.monertia.app.ui.m5.screens.M6RepayPreset
import com.monertia.app.ui.m5.screens.M6RepayTrialInput
import com.monertia.app.ui.m5.screens.m6DefaultRepayAmountCents
import com.monertia.app.ui.m5.screens.m6FloorDiv
import com.monertia.app.ui.m5.screens.m6InputYuan
import com.monertia.app.ui.m5.screens.m6ParseRepayInputs
import com.monertia.app.ui.m5.screens.m6RealRepayBudgetLine
import com.monertia.app.ui.m5.screens.m6RealRepayImpactNote
import com.monertia.app.ui.m5.screens.m6RepayPresetReserveCents
import com.monertia.app.ui.m5.screens.m6RepayReleaseNote
import com.monertia.app.ui.m5.screens.m6RepayTodaySpendNote
import com.monertia.app.ui.m5.screens.m6RepayTrial
import com.monertia.app.ui.m5.screens.m6ValidateRealRepay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 还款试算纯函数测试：严格按验收文档「还款与今日消费的验收口径」4 行，
 * 假设今天还没消费、含今天剩 10 天、除还款准备金外没有其他预留。
 */
class M6RepayTrialTest {

    private fun trial(cash: Long, reserved: Long, paid: Long) =
        m6RepayTrial(M6RepayTrialInput(cashCents = cash, reservedCents = reserved, paidCents = paid))

    // ---------------- 验收表 4 行（全部金额为分） ----------------

    @Test fun row1_fullReservePaid300() {
        val r = trial(130000, 30000, 30000)
        assertTrue(r.valid)
        assertEquals(0L, r.todaySpentBeforeCents)
        assertEquals(0L, r.todaySpentAfterCents)
        assertEquals(100000L, r.cashAfterCents)
        assertEquals(100000L, r.availableBeforeCents)
        assertEquals(100000L, r.availableAfterCents)
        // 每日参考为分：1000 元 / 10 天 = 100 元 = 10000 分
        assertEquals(10000L, r.dailyBeforeCents)
        assertEquals(10000L, r.dailyAfterCents)
        assertEquals(0L, r.reservedAfterCents)
        assertEquals(30000L, r.releasedReserveCents)
        assertEquals(0L, r.uncoveredCents)
        assertEquals("释放预留 ¥300.00；未预留部分为 0。", m6RepayReleaseNote(r))
    }

    @Test fun row2_partialReservePaid100_keeps200Reserved() {
        val r = trial(130000, 30000, 10000)
        assertTrue(r.valid)
        assertEquals(0L, r.todaySpentAfterCents)
        assertEquals(100000L, r.availableBeforeCents)
        assertEquals(100000L, r.availableAfterCents)
        assertEquals(10000L, r.dailyBeforeCents)
        assertEquals(10000L, r.dailyAfterCents)
        assertEquals(20000L, r.reservedAfterCents) // 仍预留 200
        assertEquals(10000L, r.releasedReserveCents)
        assertEquals(0L, r.uncoveredCents)
        assertEquals(120000L, r.cashAfterCents)
        assertEquals("释放预留 ¥100.00，仍预留 ¥200.00；未预留部分为 0。", m6RepayReleaseNote(r))
    }

    @Test fun row3_reserved100Paid300_daily120to100() {
        val r = trial(130000, 10000, 30000)
        assertTrue(r.valid)
        assertEquals(0L, r.todaySpentAfterCents)
        assertEquals(120000L, r.availableBeforeCents)
        assertEquals(100000L, r.availableAfterCents)
        assertEquals(12000L, r.dailyBeforeCents)
        assertEquals(10000L, r.dailyAfterCents)
        assertEquals(0L, r.reservedAfterCents)
        assertEquals(10000L, r.releasedReserveCents)
        assertEquals(20000L, r.uncoveredCents)
        assertEquals(100000L, r.cashAfterCents)
        assertEquals("释放预留 ¥100.00；未预留部分 ¥200.00 分摊到剩余 10 天。", m6RepayReleaseNote(r))
    }

    @Test fun row4_noReservePaid300_daily130to100() {
        val r = trial(130000, 0L, 30000)
        assertTrue(r.valid)
        assertEquals(0L, r.todaySpentAfterCents)
        assertEquals(130000L, r.availableBeforeCents)
        assertEquals(100000L, r.availableAfterCents)
        assertEquals(13000L, r.dailyBeforeCents)
        assertEquals(10000L, r.dailyAfterCents)
        assertEquals(0L, r.reservedAfterCents)
        assertEquals(0L, r.releasedReserveCents)
        assertEquals(30000L, r.uncoveredCents)
        assertEquals(100000L, r.cashAfterCents)
        assertEquals("释放预留 ¥0.00；未预留部分 ¥300.00 分摊到剩余 10 天。", m6RepayReleaseNote(r))
    }

    // ---------------- 预设（按本次还款额派生，与 pay.png 一致） ----------------

    @Test fun presets_deriveFromPaidAmount() {
        // pay.png：现金 1300、本次还款 300 → 全额 300 / 部分 100 / 未预留 0
        assertEquals(30000L, m6RepayPresetReserveCents(M6RepayPreset.ALL, paidCents = 30000, cashCents = 130000))
        assertEquals(10000L, m6RepayPresetReserveCents(M6RepayPreset.PARTIAL, paidCents = 30000, cashCents = 130000))
        assertEquals(0L, m6RepayPresetReserveCents(M6RepayPreset.NONE, paidCents = 30000, cashCents = 130000))
        // 预设值为 100 时对应验收表第 2 行；为 0 时对应第 4 行；300 时对应第 1 行（每日参考为分：¥100.00 = 10000 分）
        assertEquals(10000L, trial(130000, 10000, 30000).dailyAfterCents)
        assertEquals(10000L, trial(130000, 0L, 30000).dailyAfterCents)
        assertEquals(30000L, m6RepayPresetReserveCents(M6RepayPreset.ALL, paidCents = 30000, cashCents = 130000))
    }

    @Test fun presets_neverExceedCashAndHandleZeroPaid() {
        assertEquals(50000L, m6RepayPresetReserveCents(M6RepayPreset.ALL, paidCents = 80000, cashCents = 50000))
        assertEquals(16666L, m6RepayPresetReserveCents(M6RepayPreset.PARTIAL, paidCents = 50000, cashCents = 100000))
        assertEquals(50000L, m6RepayPresetReserveCents(M6RepayPreset.PARTIAL, paidCents = 500000, cashCents = 50000))
        assertEquals(0L, m6RepayPresetReserveCents(M6RepayPreset.ALL, paidCents = 0, cashCents = 100000))
        assertEquals(0L, m6RepayPresetReserveCents(M6RepayPreset.PARTIAL, paidCents = 0, cashCents = 100000))
    }

    // ---------------- 负值缺口：每日参考向下取整 ----------------

    @Test fun negativeAvailableFloorsTowardNegativeInfinity() {
        // 现金 50.00、已预留 55.00、还 5.00 → 还款前可用 -5.00 元 = -500 分 → floor(-500/10) = -50 分（-¥0.50）；
        // 还款后：现金 45.00 − 仍预留 50.00 = -5.00 元 → 每日参考 -¥0.50。
        val r = trial(5000, 5500, 500)
        assertTrue(r.valid)
        assertEquals(-500L, r.availableBeforeCents)
        assertEquals(-500L, r.availableAfterCents)
        assertEquals(-50L, r.dailyBeforeCents)
        assertEquals(-50L, r.dailyAfterCents)
        // 每日参考文案按分展示为负值缺口：−¥0.50
        assertEquals("−¥0.50", com.monertia.app.ui.m5.M5Format.signedMoney(r.dailyAfterCents))
        // floorDiv 检查：-55/10 = -6（不是截断的 -5）
        assertEquals(-6L, m6FloorDiv(-55L, 10))
        assertEquals(-5L, m6FloorDiv(-50L, 10))
        assertEquals(5L, m6FloorDiv(55L, 10))
    }

    @Test fun inputYuanAndDefaultRealRepayAmount() {
        // 输入框格式：整数省略 .00；不硬编码演示金额
        assertEquals("300", m6InputYuan(30000))
        assertEquals("1300", m6InputYuan(130000))
        assertEquals("185", m6InputYuan(18500))
        assertEquals("360.05", m6InputYuan(36005))
        assertEquals("60.05", m6InputYuan(6005))
        assertEquals("0.05", m6InputYuan(5))
        // 真实还款默认：优先近期应还（不超过欠款）；近期应还为 0 时按全部待还
        assertEquals(18500L, m6DefaultRepayAmountCents(qEffCents = 18500, debtCents = 18500))
        assertEquals(11200L, m6DefaultRepayAmountCents(qEffCents = 11200, debtCents = 30000))
        assertEquals(456005L, m6DefaultRepayAmountCents(qEffCents = 0, debtCents = 456005))
        assertEquals(0L, m6DefaultRepayAmountCents(qEffCents = 0, debtCents = 0))
    }

    // ---------------- 输入校验 ----------------

    @Test fun trialRejectsInvalidAmounts() {
        assertNotNull(trial(-1, 0, 100).error)
        assertNotNull(trial(100, -1, 100).error)
        assertNotNull(trial(100, 0, 0).error)
        assertNotNull(trial(100, 0, 101).error)
        assertTrue(trial(100, 0, 101).error!!.contains("不能超过实际现金"))
        assertTrue(trial(100, 0, 101).error!!.contains("¥1.00"))
        assertNull(trial(100, 0, 100).error)
    }

    @Test fun parseInputsHandlesBlankAndFormats() {
        // 空白/非法现金
        assertNotNull(m6ParseRepayInputs("", "0", "0").error)
        assertNotNull(m6ParseRepayInputs("abc", "0", "0").error)
        // 已预留留空按 0
        val ok = m6ParseRepayInputs("1300", "", "300")
        assertNull(ok.error)
        assertEquals(130000L, ok.cashCents)
        assertEquals(0L, ok.reservedCents)
        assertEquals(30000L, ok.paidCents)
        // 金额带千分位/两位小数
        val ok2 = m6ParseRepayInputs("1,300.00", "300.50", "300")
        assertNull(ok2.error)
        assertEquals(130000L, ok2.cashCents)
        assertEquals(30050L, ok2.reservedCents)
        // 本次还款不能超过现金
        val over = m6ParseRepayInputs("1300", "300", "1300.01")
        assertNotNull(over.error)
        assertTrue(over.error!!.contains("不能超过实际现金"))
        // 本次还款 <= 0
        assertNotNull(m6ParseRepayInputs("1300", "300", "0").error)
        // 已预留非法
        assertNotNull(m6ParseRepayInputs("1300", "abc", "300").error)
    }

    // ---------------- 真实还款辅助文案 ----------------

    @Test fun realRepayValidationAndNotes() {
        assertNull(m6ValidateRealRepay(18500, 100000))
        assertNotNull(m6ValidateRealRepay(0, 100000))
        assertNotNull(m6ValidateRealRepay(100001, 100000))
        assertTrue(m6ValidateRealRepay(100001, 100000)!!.contains("余额不足"))

        // 今日消费不变：还款本金不计入
        assertEquals("今日消费 ¥38.00 → ¥38.00（还款本金不计入今日消费）", m6RepayTodaySpendNote(3800, 3800))
        assertTrue(m6RepayTodaySpendNote(3800, 0).contains("仅其他消费/退款会改变今日消费"))

        // 还款影响提示
        assertTrue(m6RealRepayImpactNote(18500, 18500, 18500, false, "花呗").contains("不超过近期应还"))
        // 超过近期应还但不超过总欠款 → 超出部分记待分配
        assertTrue(m6RealRepayImpactNote(19000, 20000, 18500, false, "花呗").contains("待分配"))
        assertTrue(m6RealRepayImpactNote(19000, 20000, 18500, false, "花呗").contains("记为待分配"))
        // 超过总欠款 → 溢缴
        assertTrue(m6RealRepayImpactNote(30000, 18500, 18500, false, "花呗").contains("溢缴"))
        assertTrue(m6RealRepayImpactNote(18500, 0, 0, false, "花呗").contains("溢缴"))
        assertTrue(m6RealRepayImpactNote(18500, 30000, 11200, true, "花呗").contains("按欠款估算"))
        assertTrue(m6RealRepayImpactNote(0, 18500, 18500, false, "花呗").contains("输入还款金额"))

        // 真实还款区今日预算行：未设置参考额度 / 有预算 / 超出
        assertTrue(m6RealRepayBudgetLine(3800, 0, false).contains("尚未设置参考额度"))
        assertEquals("今日已花 ¥38.00 · 今天还能花 ¥62.00", m6RealRepayBudgetLine(3800, 6200, true))
        assertEquals("今日已花 ¥38.00 · 今天已超出 ¥12.00", m6RealRepayBudgetLine(3800, -1200, true))
    }

    @Test fun todaySpendUnchangedEvenWhenSpentNonZero() {
        // 真实还款：今日已花 38 → 还款后今日已花仍 38
        val r = m6RepayTrial(M6RepayTrialInput(cashCents = 100000, reservedCents = 20000, paidCents = 10000, todaySpentCents = 3800))
        assertTrue(r.valid)
        assertEquals(3800L, r.todaySpentBeforeCents)
        assertEquals(3800L, r.todaySpentAfterCents)
        assertEquals(0L, r.todaySpentAfterCents - r.todaySpentBeforeCents)
        // 本次还款 100 全部来自已预留 200：还款前后剩余可用与每日参考不变（释放 100、仍预留 100），
        // 但今日消费同样不变（还款不是消费）——这是验收口径里“预留抵消”的关键。
        assertEquals(80000L, r.availableBeforeCents) // 1000 - 200
        assertEquals(80000L, r.availableAfterCents) // 900 - 100
        assertEquals(8000L, r.dailyBeforeCents)
        assertEquals(8000L, r.dailyAfterCents)
        // 若还款超过已预留（未预留部分分摊），剩余可用才会下降；今日消费仍不变
        val uncovered = m6RepayTrial(M6RepayTrialInput(cashCents = 100000, reservedCents = 10000, paidCents = 30000, todaySpentCents = 3800))
        assertTrue(uncovered.valid)
        assertEquals(3800L, uncovered.todaySpentAfterCents)
        assertTrue(uncovered.availableAfterCents < uncovered.availableBeforeCents)
        assertEquals(100000L - 30000L - 0L, uncovered.availableAfterCents)
    }
}
