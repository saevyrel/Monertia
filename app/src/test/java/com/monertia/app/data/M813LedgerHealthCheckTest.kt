package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.*
import com.monertia.core.model.*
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
 * M8.13 只读历史账本健康检查测试：
 * - 验证干净复杂账本返回 healthy=true 且无严重异常；
 * - 验证严格只读（运行前后数据库全表状态指纹逐字一致，绝不自动修改用户历史账本）；
 * - 在隔离合成库中注入 8 类典型历史账本异常，验证全部可被精确检出且保持只读不改写。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M813LedgerHealthCheckTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now = 0L
    private var today = 0L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun dbFingerprint(): String = buildString {
        append("acc="); append(db.accountDao().getAll().sortedBy { it.id })
        append("|snap="); append(db.snapshotDao().getAll().sortedBy { it.id })
        append("|tx="); append(db.transactionDao().getAll().sortedBy { it.id })
        append("|post="); append(db.transactionDao().getAllPostings().sortedBy { it.id })
        append("|alloc="); append(db.transactionDao().getAllAllocations().sortedBy { it.id })
        append("|emg="); append(db.emergencyDao().getEvents().sortedBy { it.id })
        append("|fc="); append(db.fixedCostDao().getAll().sortedBy { it.id })
        append("|bill="); append(db.creditBillDao().getAll().sortedBy { it.id })
        append("|per="); append(db.creditPeriodDao().getAll().sortedBy { it.id })
        append("|ralloc="); append(db.creditAllocationDao().getAll().sortedBy { it.id })
        append("|adj="); append(db.creditAdjustmentDao().getAll().sortedBy { it.id })
        append("|meta="); append(db.appMetaDao().getAll().sortedBy { it.key })
    }

    @Test
    fun cleanComplexLedger_isHealthyAndReadOnly() = runBlocking {
        repo.quickStart(cashCents = 200_000L, days = 30)
        val t0 = System.currentTimeMillis() + 1_000L
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = t0)
        repo.confirmCreditOverview(t0)
        repo.topUpEmergency(20_000L, now = t0 + 10L)
        val fcId = repo.addFixedCost("网费", 10_000L, dueAt = t0 + 86_400_000L)
        repo.payFixedCost(fcId, 10_000L, cashId, now = t0 + 20L)
        val expId = repo.recordCreditExpense(creditId, 5000L, occurredAt = t0 + 30L, now = t0 + 30L)
        repo.createBillFromUnbilled(expId, dueDate = today + 10, now = t0 + 40L)
        repo.recordCreditRepayment(creditId, cashId, 2000L, occurredAt = t0 + 50L, now = t0 + 50L)
        repo.addTempReserve(3000L, note = "预留", creditAccountId = creditId, now = t0 + 60L)

        val before = dbFingerprint()
        val report = repo.checkLedgerHealth(t0 + 100L)
        val after = dbFingerprint()

        assertEquals("健康检查必须严格只读，不得修改任何数据库记录", before, after)
        assertTrue("干净复杂账本应为 healthy，实际异常：${report.findings}", report.healthy)
        assertEquals(0, report.criticalCount)
        assertEquals("应返回全部 9 个分项检查类别", 9, report.categories.size)
        assertTrue("干净账本全部 9 类检查应为 PASSED", report.categories.all { it.status == HealthCheckStatus.PASSED })
        assertTrue(report.transactionCount >= 3)

        // 验证周期已结束（CYCLE_ENDED）时不会误报预算守恒异常
        val afterCycleEnd = t0 + 45L * 86_400_000L
        val reportEnded = repo.checkLedgerHealth(afterCycleEnd)
        assertTrue("CYCLE_ENDED 周期不得误报预算守恒异常：${reportEnded.findings}", reportEnded.healthy)
    }

    @Test
    fun corruptedSyntheticLedger_detectsAllInjectedAnomaliesWithoutModifyingData() = runBlocking {
        repo.quickStart(cashCents = 100_000L, days = 15)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = now)
        val raw = db.openHelper.writableDatabase

        // 1. 注入同刻快照 (SNAPSHOT_SAME_TIMESTAMP)
        val snapT = now + 1000L
        db.snapshotDao().insert(BalanceSnapshotEntity(accountId = cashId, asOf = snapT, balanceCents = 90_000L, reason = SnapshotReason.CALIBRATION.name, createdAt = snapT))
        db.snapshotDao().insert(BalanceSnapshotEntity(accountId = cashId, asOf = snapT, balanceCents = 95_000L, reason = SnapshotReason.CALIBRATION.name, createdAt = snapT))

        // 2. 注入负应急金 (EMERGENCY_NEGATIVE)
        db.emergencyDao().insertEvent(EmergencyEventEntity(at = now + 1100L, type = EmergencyEventType.DRAW.name, amountCents = -5000L))

        // 3. 注入残留 PAID 状态的已清空固定支出 (FIXED_COST_STALE_PAID_STATUS)
        val cycleId = db.cycleDao().latestActive()!!.id
        db.fixedCostDao().insert(
            FixedCostEntity(
                cycleId = cycleId, name = "坏固定项", plannedCents = 10_000L,
                paidCents = 10_000L, status = FixedCostStatus.PAID.name,
                paidAt = null, paidTxId = null, actualPaidCents = null
            )
        )

        // 4. 注入孤立账单导致信用 Δ != 0 (CREDIT_DELTA_NONZERO)
        db.creditBillDao().insert(
            CreditBillEntity(
                creditAccountId = creditId, dueDate = today + 10,
                billAmountCents = 7777L, paidCents = 0L, status = CreditBillStatus.OPEN.name
            )
        )

        // 5. 注入超界临时预留 (TEMP_RESERVE_OUT_OF_BOUNDS)
        db.appMetaDao().upsert(
            AppMetaEntity(
                META_TEMP_RESERVES,
                """[{"id":1,"amountCents":1000,"settledCents":1500,"note":"坏预留","createdAt":${now + 1200L},"autoSettle":true}]"""
            )
        )

        // 6. 注入悬空外部引用 (EXTERNAL_REF_DANGLING_TX)
        raw.execSQL(
            "INSERT INTO external_refs (sourceSystem, externalId, txId, accountId, createdAt) " +
                "VALUES ('WECHAT', 'ghost-key', 999999, $cashId, ${now + 1300L})"
        )

        val before = dbFingerprint()
        val report = repo.checkLedgerHealth(now + 2000L)
        val after = dbFingerprint()

        assertEquals("发现异常时健康检查仍必须严格只读，绝不自动修复/改写用户历史账本", before, after)
        assertFalse("注入严重异常后 healthy 必须为 false", report.healthy)
        val codes = report.findings.map { it.code }.toSet()
        assertTrue("应检出 SNAPSHOT_SAME_TIMESTAMP，实际=$codes", "SNAPSHOT_SAME_TIMESTAMP" in codes)
        assertTrue("应检出 EMERGENCY_NEGATIVE，实际=$codes", "EMERGENCY_NEGATIVE" in codes)
        assertTrue("应检出 FIXED_COST_STALE_PAID_STATUS，实际=$codes", "FIXED_COST_STALE_PAID_STATUS" in codes)
        assertTrue("应检出 CREDIT_DELTA_NONZERO，实际=$codes", "CREDIT_DELTA_NONZERO" in codes)
        assertTrue("应检出 TEMP_RESERVE_OUT_OF_BOUNDS，实际=$codes", "TEMP_RESERVE_OUT_OF_BOUNDS" in codes)
        assertTrue("应检出 EXTERNAL_REF_DANGLING_TX，实际=$codes", "EXTERNAL_REF_DANGLING_TX" in codes)
    }

    @Test
    fun anomalousOverflowHistoricalLedger_refreshDoesNotCrashAndHealthCheckFlagsCritical() = runBlocking {
        repo.quickStart(cashCents = 50_000L, days = 15)
        val t0 = System.currentTimeMillis() + 1_000L
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id

        // 1) 信用产品初始金额与固定支出上限入口必须拒绝超安全上限输入
        val over = SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS + 1L
        try {
            repo.addCreditProduct("超限卡", CreditProductType.HUABEI, debtCents = over, now = t0)
            fail("addCreditProduct 必须拒绝超安全上限初始欠款")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            repo.addFixedCost("超限固定", plannedCents = over, dueAt = null, now = t0)
            fail("addFixedCost 必须拒绝超安全上限金额")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 2) 直接向底层表注入极端历史溢出数据（绕过写入口，模拟异常历史库）
        val halfMax = Long.MAX_VALUE / 2 + 1000L
        db.snapshotDao().insert(
            BalanceSnapshotEntity(
                accountId = cashId, asOf = t0 + 10L, balanceCents = halfMax,
                reason = SnapshotReason.CALIBRATION.name, createdAt = t0 + 10L
            )
        )
        val txId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME.name, amountCents = halfMax, occurredAt = t0 + 20L,
                createdAt = t0 + 20L, status = TxStatus.POSTED.name, source = TxSource.MANUAL.name
            )
        )
        db.transactionDao().insertPostings(
            listOf(PostingEntity(txId = txId, accountId = cashId, amountCents = halfMax, role = PostingRole.CASH_LEG.name))
        )
        db.transactionDao().insertAllocations(
            listOf(AllocationEntity(txId = txId, funding = Funding.NONE.name, amountCents = halfMax))
        )

        // refresh() 绝不能崩溃，必须降级并给出安全提示（让用户能进入设置页做健康检查或备份恢复）
        repo.refresh(t0 + 50L)
        val budget = repo.dashboard.value.budget
        assertNotNull(budget)
        assertTrue("溢出降级应提示异常金额并指引健康检查/备份恢复：${budget?.message}", budget?.message.orEmpty().contains("异常金额"))

        // checkLedgerHealth() 绝不能崩溃，必须严格只读并报出 ACCOUNT_BALANCE_OVERFLOW 严重异常
        val before = dbFingerprint()
        val report = repo.checkLedgerHealth(t0 + 50L)
        val after = dbFingerprint()
        assertEquals("溢出场景健康检查也必须严格只读", before, after)
        assertFalse(report.healthy)
        assertTrue(
            "健康检查必须识别账户余额 64 位溢出：${report.findings.map { it.code }}",
            report.findings.any { it.code == "ACCOUNT_BALANCE_OVERFLOW" }
        )
    }
}
