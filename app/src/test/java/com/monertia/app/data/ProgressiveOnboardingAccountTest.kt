package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.TransactionEntity
import com.monertia.core.model.AccountKind
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.Money
import com.monertia.core.model.SnapshotReason
import com.monertia.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

/** C1 渐进式初始化 + C2 账户管理验收测试。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProgressiveOnboardingAccountTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MonertiaRepository(db, zone)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun skipAllCanEnterWithoutAccountsOrFakeBudget() = runBlocking {
        repo.skipOnboarding()
        val state = repo.dashboard.value
        assertTrue(state.onboarded)
        assertTrue(state.accounts.isEmpty())
        assertNull(state.budget)
        assertNull(state.cycle)
        assertEquals(CreditCompleteness.UNKNOWN, state.creditCompleteness)
    }

    @Test
    fun cashAndDaysWithUnknownCreditShowsEstimatedPlanWithoutBlocking() = runBlocking {
        repo.quickStart(cashCents = 500_000L, days = 30)
        val pending = repo.dashboard.value
        assertEquals(1, pending.accounts.size)
        assertEquals(MonertiaRepository.DEFAULT_CASH_NAME, pending.accounts.single().name)
        assertEquals(CreditCompleteness.UNKNOWN, pending.creditCompleteness)
        // M6：未确认信用不再 PENDING 阻断；按已知支出估算给出正常日计划，并明确覆盖说明（未知欠款未计为 0）。
        val estimated = pending.budget!!
        assertEquals(BudgetStatus.ACTIVE, estimated.status)
        assertNotNull(estimated.plan)
        assertTrue(estimated.m6Estimate)
        assertTrue(estimated.m6CoveragePartial)
        assertTrue(estimated.m6CoverageNote.contains("尚未确认信用情况"))
        assertTrue(estimated.m6CoverageNote.contains("未知欠款未计为 0"))
        assertEquals(500_000L, estimated.m6AvailableCents)
        assertEquals(16_666L, estimated.m6ReferenceQuotaCents)
        assertEquals(16_666L, estimated.m6TodayRemainingCents)
        assertEquals(16_666L, estimated.planCents)
        assertNotNull(pending.defaultAccountId)
        // 估算态也持久化 day_plan，首页/计划/组件/通知同源。
        val cycle = pending.cycle!!
        assertNotNull(db.dayPlanDao().get(cycle.id, java.time.LocalDate.now().toEpochDay()))

        repo.confirmNoCredit()
        val active = repo.dashboard.value
        assertEquals(CreditCompleteness.CONFIRMED_NONE, active.creditCompleteness)
        assertEquals(BudgetStatus.ACTIVE, active.budget!!.status)
        assertEquals(16_666L, active.budget!!.planCents)
        assertNotNull(active.budget!!.plan)
        assertFalse(active.budget!!.m6Estimate)
        assertFalse(active.budget!!.m6CoveragePartial)
        assertEquals("", active.budget!!.m6CoverageNote)
    }

    @Test
    fun cashOnlyStartsWithoutCycleThenSetsDays() = runBlocking {
        repo.quickStart(cashCents = 300_000L, days = null)
        val state = repo.dashboard.value
        assertEquals(1, state.accounts.size)
        assertNull(state.cycle)
        assertEquals(BudgetStatus.NOT_STARTED, state.budget!!.status)
        assertNull(state.budget!!.plan)
        assertTrue(state.budget!!.planCents == 0L)

        repo.setBudgetDays(30)
        val afterSet = repo.dashboard.value.budget!!
        assertEquals(BudgetStatus.ACTIVE, afterSet.status)
        assertTrue(repo.dashboard.value.cycle != null)
        assertNotNull(afterSet.plan)
        assertTrue(afterSet.m6Estimate)
        assertTrue(afterSet.m6CoverageNote.isNotBlank())
        assertEquals(300_000L, afterSet.m6AvailableCents)
        assertEquals(10_000L, afterSet.m6ReferenceQuotaCents)
    }

    @Test
    fun addingExternalAccountAfterSkipMakesItDefaultAndPreservesAssets() = runBlocking {
        repo.skipOnboarding()
        val id = repo.addAccount("工资卡", ManageAccountType.BANK, 200_000L, AddAccountSource.EXTERNAL)
        val state = repo.dashboard.value
        assertEquals(id, state.defaultAccountId)
        assertEquals(200_000L, state.accountViews.single().balanceCents)
        assertEquals(ManageAccountType.BANK, state.accountViews.single().type)
        // 新增外部资金：CALIBRATION 快照 + 审计
        val snap = db.snapshotDao().latestForAccount(id)!!
        assertEquals(SnapshotReason.CALIBRATION.name, snap.reason)
        assertTrue(db.auditDao().getRecent(20).any { it.action == "CALIBRATE" && it.entityId == id })
    }

    @Test
    fun allocateFromDefaultUsesTransferAndKeepsTotalAssets() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 30)
        repo.confirmNoCredit()
        val before = repo.dashboard.value.budget!!.availableCents
        val defaultId = repo.dashboard.value.defaultAccountId!!
        val newId = repo.addAccount("银行卡", ManageAccountType.BANK, 30_000L, AddAccountSource.ALLOCATE_FROM_DEFAULT)
        val state = repo.dashboard.value
        assertEquals(before, state.budget!!.availableCents)
        assertEquals(70_000L, state.accountViews.first { it.id == defaultId }.balanceCents)
        assertEquals(30_000L, state.accountViews.first { it.id == newId }.balanceCents)
        val txs = db.transactionDao().getAll()
        assertEquals(1, txs.size)
        assertEquals(TxType.TRANSFER.name, txs.single().type)
        assertEquals(30_000L, txs.single().amountCents)
        assertTrue(db.auditDao().getRecent(20).any { it.action == "TRANSFER" })
    }

    @Test
    fun externalFundsIncreaseTotalAssetsAndWriteCalibrationAudit() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 30)
        repo.confirmNoCredit()
        val before = repo.dashboard.value.budget!!.availableCents
        repo.addAccount("新银行卡", ManageAccountType.BANK, 25_000L, AddAccountSource.EXTERNAL)
        assertEquals(before + 25_000L, repo.dashboard.value.budget!!.availableCents)
        assertEquals(4_166L, repo.dashboard.value.budget!!.planCents) // 125000/30
        assertTrue(db.auditDao().getRecent(20).any { it.action == "CALIBRATE" && it.detail.contains("external funds") })
    }

    @Test
    fun confirmNoCreditAfterMultipleAccountsUsesCurrentTotalForFirstPlan() = runBlocking {
        repo.skipOnboarding()
        repo.addAccount("Salary", ManageAccountType.BANK, 100_000L, AddAccountSource.EXTERNAL)
        repo.addAccount("Bonus", ManageAccountType.BANK, 50_000L, AddAccountSource.EXTERNAL)
        repo.setBudgetDays(30)
        val estimated = repo.dashboard.value.budget!!
        assertEquals(BudgetStatus.ACTIVE, estimated.status)
        assertTrue(estimated.m6Estimate)
        assertTrue(estimated.m6CoverageNote.contains("尚未确认信用情况"))
        repo.confirmNoCredit()
        assertEquals(5_000L, repo.dashboard.value.budget!!.planCents) // 150000/30，按当前总额而非首个快照
        assertFalse(repo.dashboard.value.budget!!.m6Estimate)
    }

    @Test
    fun allocatingMoreThanDefaultBalanceFailsAtomically() = runBlocking {
        repo.quickStart(cashCents = 10_000L, days = 30)
        repo.confirmNoCredit()
        val result = runCatching {
            repo.addAccount("超额", ManageAccountType.CASH, 20_000L, AddAccountSource.ALLOCATE_FROM_DEFAULT)
        }
        assertTrue(result.isFailure)
        assertEquals(1, repo.dashboard.value.accounts.size)
        assertEquals(10_000L, repo.dashboard.value.budget!!.availableCents)
    }
}
