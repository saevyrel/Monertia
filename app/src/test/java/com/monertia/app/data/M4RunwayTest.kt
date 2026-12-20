package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.AccountKind
import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * M4 资金跑道边界：
 * - 安装前/周期开始前的时间不当作“零消费日”；
 * - 观察不足 3 天或现金消费天数不足 3 天 → 不估算跑道（null），先按周期目标日安排；
 * - 只有 3 天以上真实记录才按观察窗口内现金日常净支出 / 实际观察天数估算；
 * - 趋势独立按观察窗口内消费净额（含信用）计算。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M4RunwayTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var today: Long = 0
    private var now: Long = 0
    private var todayStart: Long = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        todayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
    }

    @After
    fun tearDown() { db.close() }

    private fun budget(): BudgetSnapshot = repo.dashboard.value.budget!!

    private suspend fun cashAccount(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id

    private suspend fun onboardAt(nowAt: Long) {
        repo.onboard(
            OnboardingConfig(
                cashBalances = mapOf(MonertiaRepository.CASH_CASH to 100_000L),
                creditOutstanding = emptyMap(),
                supportDays = 10,
                now = nowAt
            )
        )
        repo.confirmNoCredit()
        repo.refresh(now)
    }

    @Test
    fun oneExpenseOnFirstDayDoesNotExtrapolateHundredsOfDays() = runBlocking {
        val onboardAt = if (now - todayStart > 120_000L) now - 60_000L else todayStart
        onboardAt(onboardAt)
        val cash = cashAccount()
        repo.addManualExpense(700, cash, now, "早餐")
        repo.refresh(now)
        val b = budget()
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertNull("单日一笔消费不应外推跑道", b.runwayDays)
        assertEquals(0L, b.runwayBurnDailyCents)
        assertNull(b.runwayToEpochDay)
        assertTrue(b.runwayNote.contains("至少 3 天") || b.runwayNote.contains("先按本周期目标日"))
        assertTrue(b.runwayNote.contains("1 天"))
        // 趋势独立：700 / 观察 1 天 = 700
        assertEquals(700L, b.trendDailySpendCents)
    }

    @Test
    fun threeSpendingDaysOverFiveObservedDaysEstimatesWithObservedDenominator() = runBlocking {
        val cycleStartDay = today - 4
        val cycleStartAt = LocalDate.ofEpochDay(cycleStartDay).atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L
        onboardAt(cycleStartAt)
        val cash = cashAccount()
        // 周期第 3/4/5 天（today-2、today-1、today）各花 1000；周期第 1/2 天与安装前不计为零消费日。
        repo.addManualExpense(1_000, cash, LocalDate.ofEpochDay(today - 2).atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L, "第3天")
        repo.addManualExpense(1_000, cash, LocalDate.ofEpochDay(today - 1).atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L, "第4天")
        repo.addManualExpense(1_000, cash, now, "今天")
        repo.refresh(now)
        val b = budget()
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(97_000L, b.cashCents)
        // 观察 5 天（周期开始到今天，未超 7 天窗口）；3 天有现金消费；日均 = 3000/5 = 600。
        assertEquals(600L, b.runwayBurnDailyCents)
        assertEquals(161, b.runwayDays) // 97000 / 600 = 161
        assertEquals(today + 160, b.runwayToEpochDay)
        assertTrue(b.runwayNote.contains("最近 5 天"))
        assertTrue(b.runwayNote.contains("3 天有消费"))
        assertEquals(600L, b.trendDailySpendCents) // 3000/5
        // 今天已花 1000；周期还剩 6 天；额度 = (97000 + 1000)/6 = 16333。
        assertEquals(1_000L, b.spentCents)
        assertEquals(16_333L, b.planCents)
        assertEquals(15_333L, b.remainingCents)
    }

    @Test
    fun singleSpendingDayWithinLongerCycleStillDoesNotEstimate() = runBlocking {
        val cycleStartDay = today - 4
        val cycleStartAt = LocalDate.ofEpochDay(cycleStartDay).atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L
        onboardAt(cycleStartAt)
        val cash = cashAccount()
        repo.addManualExpense(700, cash, now, "只在今天消费")
        repo.refresh(now)
        val b = budget()
        // 已观察 5 天，但其中仅 1 天有现金消费 → 仍不估算；不能把其余 4 天当 0 后外推。
        assertNull(b.runwayDays)
        assertEquals(0L, b.runwayBurnDailyCents)
        assertTrue(b.runwayNote.contains("3 天") && b.runwayNote.contains("1 天"))
        assertEquals(140L, b.trendDailySpendCents) // 700/5
        assertEquals(99_300L, b.cashCents)
    }
}
