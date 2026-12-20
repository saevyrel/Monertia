package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.AccountKind
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.CreditState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * E1（M2 验收更正后的正确尺度，单位：分 = ¥0.01）：
 * 新用户可用现金 ¥10,000（1,000,000 分）/ 30 天 + 分期 ¥4,000（400,000 分）/ 20 期，首期 ¥200（20,000 分）；
 * 账单含第 1 期；核对 D/N/Q/Q_eff/A_plan/plan/consumption/budgetUsed/Δ。
 * M3 活公式不再需要显式“重算”：创建账单后 Q 与每天额度立即生效；plan = floor(980000/30) = 32666（¥326.66）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M2AcceptanceE1Test {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now: Long = 0
    private var today: Long = 0

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 1_000_000, days = 30)
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        repo.refresh(now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun e1_newUserWithInstallmentAndBillContainingFirstPeriod() = runBlocking {
        val account = repo.addCreditProduct(
            name = "白条", productType = CreditProductType.BAITIAO, debtCents = 0, prepaidCents = 0, now = now
        )
        repo.confirmCreditOverview(now)
        assertEquals(CreditState.COMPLETE, repo.dashboard.value.credit!!.state)
        val planTx = repo.recordCreditExpenseWithPlan(
            creditAccountId = account, principalCents = 400_000, feeCents = 0,
            totalPeriods = 20, firstDueEpochDay = today + 5, occurredAt = now, title = "分期", now = now
        )
        val period1 = db.creditPeriodDao().getAll().first { it.periodIndex == 1 }
        val billId = repo.createBill(
            creditAccountId = account, dueDate = today + 6,
            linkPeriodIds = listOf(period1.id), note = "账单含第1期", now = now
        )
        // M3 活公式：账单创建后 Q 立即进入“钱怎么分”，不冻结旧额度，也不需要“重算”按钮。
        val c = repo.dashboard.value.credit!!
        val p = c.products.first { it.accountId == account }
        val b = repo.dashboard.value.budget!!
        assertEquals(400_000, p.debtCents)
        assertEquals(1_000_000, b.cashCents)
        assertEquals(600_000, b.availableCents) // N = C - D
        assertEquals(20_000, b.qBudgetCents)
        assertEquals(20_000, p.qEffCents) // 第1期已并入账单，不重复计 20000
        assertEquals(1_000_000, b.freeCents) // E=R=0
        assertEquals(980_000, b.aPlanCents)
        assertEquals(32_666, b.planCents) // floor(980000 / 30)
        assertEquals(400_000, b.consumptionTodayCents)
        assertEquals(0, b.budgetUsedTodayCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(400_000, p.obligationCents)
        assertEquals(20_000, p.bills.single().effectiveDueCents)
        assertEquals(listOf(period1.id), p.bills.single().linkedPeriodIds)
        assertEquals(20, p.plans.single().periods.size)
        assertEquals(20_000, p.plans.single().periods.first().period.totalDueCents)
        assertTrue(planTx > 0 && billId > 0)
        assertEquals(0, p.unallocatedCents)
        assertEquals(0, p.prepaidCents)
        // 信用消费可进账本但今日预算占用为 0
        assertEquals(1, db.transactionDao().getAll().count { it.type == "EXPENSE_CREDIT" })
        assertEquals(0, db.accountDao().getAll().count { it.kind == AccountKind.CREDIT.name && it.id != account })
    }
}
