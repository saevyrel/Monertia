package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.AppMetaEntity
import com.monertia.app.data.db.BalanceSnapshotEntity
import com.monertia.app.data.db.BudgetCycleEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.ui.m5.M5BudgetVisual
import com.monertia.app.ui.m5.M5BudgetVisualState
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * M6 预算仓库级验收（Robolectric + Room + 真实 Repository 写入路径）：
 * - 还款验收表 4 行（真实 recordCreditRepayment 自动分配：窗口内账单优先、未预留部分进 A）；
 * - 同日花呗消费 38 → 立刻还清：今日消费仍 38、今日剩余不再降；消费→出账→还款均只计一次；
 * - 信用退款：今日消费下降、剩余回升；
 * - 临时预留：持久化（新 Repository 实例仍生效）/替换/释放、关联账户不重叠、过期失效；
 * - M6.1：关联“替应还预留”随真实还款自动核销（撤销恢复、重启、跨日、两笔按序、撤销并重记），长期缓冲与通用预留不核销；
 * - M6.1：应还预留范围 30/60 切换（30 天不纳入 45 天后到期、60 天纳入；reason/审计/重启一致）；
 * - 手选全额预留：选择后预留全部已知欠款并在说明中标明；取消后回到按已知支出估算（花呗 185 待核只影响覆盖说明）；
 * - 12/30 目标（15 天）不纳入 1/22 的 260.05，改到 1/22（38 天）纳入恰好一次；
 * - skip：不设预算仍算今日消费；设置资金与天数后转为正常估算预算。
 * 全部为合成数据；固定观察日 2026-12-16，所有写操作显式传入 now/occurredAt。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6BudgetRepositoryTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 16).toEpochDay()
    private val dayStart = TimeX.at(today, 0, 0, zone)
    private val anchor = dayStart - 3_600_000L

    private fun at(hour: Int, minute: Int = 0, d: Long = today): Long = TimeX.at(d, hour, minute, zone)

    private fun budget(): BudgetSnapshot = repo.dashboard.value.budget!!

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

    // ---------------------------------------------------------------- seed helpers

    /** 建立现金账户（期初快照在当日 0 点前）、活跃周期与 onboarding/信用元数据，并在 09:00 首次刷新。 */
    private suspend fun seedBase(cashCents: Long, days: Int = 10): Long {
        val cashId = db.accountDao().insert(
            AccountEntity(
                name = "现金", kind = AccountKind.CASH.name, accountType = "CASH", createdAt = at(8)
            )
        )
        db.snapshotDao().insert(
            BalanceSnapshotEntity(
                accountId = cashId, asOf = anchor, balanceCents = cashCents,
                reason = SnapshotReason.INITIAL.name, note = "合成期初现金", createdAt = at(8)
            )
        )
        db.cycleDao().insert(
            BudgetCycleEntity(startEpochDay = today, endEpochDay = today + days - 1, createdAt = dayStart)
        )
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_ONBOARDING, "true"))
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_CREDIT_COMPLETENESS, CreditState.CONFIRMED_NONE.name))
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_OVERVIEW_CONFIRMED, "true"))
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_DEFAULT_ACCOUNT, cashId.toString()))
        repo.refresh(at(9))
        return cashId
    }

    /** 现金 + 花呗（可选窗口内/窗口外账单），确认完整后刷新。返回 cashId to creditId。 */
    private suspend fun seedHuabei(cashCents: Long, inWindowCents: Long = 0L, outsideCents: Long = 0L): Pair<Long, Long> {
        val cashId = seedBase(cashCents)
        val hbId = repo.addCreditProduct(
            "花呗", CreditProductType.HUABEI, debtCents = inWindowCents + outsideCents, now = at(9, 10)
        )
        if (inWindowCents > 0L) repo.createBill(hbId, dueDate = today + 2, amountCents = inWindowCents, now = at(9, 11))
        if (outsideCents > 0L) repo.createBill(hbId, dueDate = today + 60, amountCents = outsideCents, now = at(9, 12))
        repo.confirmCreditOverview(now = at(9, 13))
        repo.refresh(at(9, 14))
        return cashId to hbId
    }

    // ============================================================ 还款验收表 4 行（仓库级真实还款）

    private suspend fun runRepaymentRow(
        cashCents: Long,
        billInWindow: Long,
        billOutside: Long,
        repayCents: Long
    ): Pair<BudgetSnapshot, BudgetSnapshot> {
        val (cashId, hbId) = seedHuabei(cashCents, billInWindow, billOutside)
        val before = budget()
        repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = repayCents,
            occurredAt = at(10), now = at(10)
        )
        return before to budget()
    }

    @Test
    fun acceptanceRow1_1300_reserved300_repay300() = runBlocking {
        val (before, after) = runRepaymentRow(130_000L, 30_000L, 0L, 30_000L)
        assertEquals(10_000L, before.m6ReferenceQuotaCents) // 1300 − 300 = 1000 → 100/天
        assertEquals(30_000L, before.m6CreditReservedCents)
        assertEquals(100_000L, after.m6AvailableCents) // 1300 − 300（预留在账单还清时释放）
        assertEquals(100_000L, after.cashCents)
        assertEquals(0L, after.m6CreditReservedCents)
        assertEquals(0L, after.m6TodaySpentCents) // 还款本金不计今日已花
        assertEquals(10_000L, after.m6ReferenceQuotaCents) // 100 → 100
        assertEquals(10_000L, after.m6TodayRemainingCents)
        assertTrue("还款变化原因可追溯: ${after.lastRecalcReason}", after.lastRecalcReason.contains("还款"))
    }

    @Test
    fun acceptanceRow2_1300_reserved300_repay100() = runBlocking {
        val (before, after) = runRepaymentRow(130_000L, 30_000L, 0L, 10_000L)
        assertEquals(10_000L, before.m6ReferenceQuotaCents)
        assertEquals(100_000L, after.m6AvailableCents)
        assertEquals(120_000L, after.cashCents)
        assertEquals(20_000L, after.m6CreditReservedCents) // 仍预留 200
        assertEquals(0L, after.m6TodaySpentCents)
        assertEquals(10_000L, after.m6ReferenceQuotaCents) // 100 → 100
        assertEquals(10_000L, after.m6TodayRemainingCents)
        assertTrue(after.lastRecalcReason.contains("还款"))
    }

    @Test
    fun acceptanceRow3_1300_reserved100_repay300() = runBlocking {
        // 窗口内 100，窗口外 200；实还 300：仅窗口内 100 被自动分配，剩余 200 进 A_unallocated（不当作可用现金）。
        val (before, after) = runRepaymentRow(130_000L, 10_000L, 20_000L, 30_000L)
        assertEquals(120_000L, before.m6AvailableCents) // 1300 − 100
        assertEquals(12_000L, before.m6ReferenceQuotaCents) // 120/天
        assertEquals(100_000L, after.m6AvailableCents) // 1300 − 300 = 1000（A=200 不加回）
        assertEquals(100_000L, after.cashCents)
        assertEquals(0L, after.m6CreditReservedCents)
        assertEquals(0L, after.m6TodaySpentCents)
        assertEquals(10_000L, after.m6ReferenceQuotaCents) // 120 → 100
        assertEquals(10_000L, after.m6TodayRemainingCents)
        val product = repo.dashboard.value.credit!!.products.first { it.name == "花呗" }
        assertEquals(20_000L, product.unallocatedCents)
        assertTrue(after.lastRecalcReason.contains("还款"))
    }

    @Test
    fun acceptanceRow4_1300_reserved0_repay300() = runBlocking {
        // 300 全在窗口外（60 天后到期）：还款不分配，全部进 A_unallocated；可用 1300 → 1000，每日 130 → 100。
        val (before, after) = runRepaymentRow(130_000L, 0L, 30_000L, 30_000L)
        assertEquals(130_000L, before.m6AvailableCents)
        assertEquals(0L, before.m6CreditReservedCents)
        assertEquals(13_000L, before.m6ReferenceQuotaCents) // 130/天
        assertEquals(100_000L, after.m6AvailableCents)
        assertEquals(100_000L, after.cashCents)
        assertEquals(0L, after.m6CreditReservedCents)
        assertEquals(0L, after.m6TodaySpentCents)
        assertEquals(10_000L, after.m6ReferenceQuotaCents) // 130 → 100
        assertEquals(10_000L, after.m6TodayRemainingCents)
        val product = repo.dashboard.value.credit!!.products.first { it.name == "花呗" }
        assertEquals(30_000L, product.unallocatedCents)
        assertTrue(after.lastRecalcReason.contains("还款"))
    }

    // ============================================================ 花呗 38：消费 → 立刻还清 / 出账 → 还款 / 退款

    @Test
    fun sameDayHuabei38ThenRepayKeepsTodaySpent38AndRemainingDoesNotDropAgain() = runBlocking {
        val (cashId, hbId) = seedHuabei(100_000L)
        val before = budget()
        assertEquals(10_000L, before.m6ReferenceQuotaCents)
        assertEquals(10_000L, before.m6TodayRemainingCents)

        // 1) 花呗消费 38（未出账）
        repo.recordCreditExpense(hbId, 3_800L, occurredAt = at(10), merchant = "合成咖啡", now = at(10))
        val b1 = budget()
        assertEquals(3_800L, b1.m6TodaySpentCents)
        assertEquals(6_200L, b1.m6TodayRemainingCents)
        assertEquals(10_000L, b1.m6ReferenceQuotaCents)
        assertEquals(96_200L, b1.m6AvailableCents)
        assertEquals(3_800L, b1.m6UnbilledReservedCents)

        // 2) 同日立刻还清 38
        repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 3_800L,
            occurredAt = at(10, 5), now = at(10, 5)
        )
        val b2 = budget()
        assertEquals("今日消费仍为 38", 3_800L, b2.m6TodaySpentCents)
        assertEquals("当日剩余不得再次降低", 6_200L, b2.m6TodayRemainingCents)
        assertEquals("实际扣现与对应预留抵消", 96_200L, b2.m6AvailableCents)
        assertEquals(96_200L, b2.cashCents)
        assertEquals(0L, b2.m6CreditReservedCents)
        assertEquals(0L, b2.m6UnbilledReservedCents)
        assertEquals(10_000L, b2.m6ReferenceQuotaCents)
        // A（尚未匹配义务的已还本金）存在但未被当作可用现金。
        val product = repo.dashboard.value.credit!!.products.first { it.name == "花呗" }
        assertEquals(3_800L, product.unallocatedCents)
        assertEquals(3_800L, product.unbilledCents)
        assertTrue("还款原因可追溯: ${b2.lastRecalcReason}", b2.lastRecalcReason.contains("还款"))
    }

    @Test
    fun huabeiPurchaseThenBillThenRepayCountsConsumptionOnce() = runBlocking {
        val (cashId, hbId) = seedHuabei(100_000L)
        val purchaseTxId = repo.recordCreditExpense(hbId, 3_800L, occurredAt = at(10), merchant = "合成午餐", now = at(10))
        val b1 = budget()
        assertEquals(3_800L, b1.m6TodaySpentCents)
        assertEquals(6_200L, b1.m6TodayRemainingCents)

        // 出账：未出账 38 转入窗口内账单；今日消费仍 38、剩余仍 62，不重复扣。
        repo.createBillFromUnbilled(purchaseTxId, dueDate = today + 2, now = at(10, 1))
        val b2 = budget()
        assertEquals(3_800L, b2.m6TodaySpentCents)
        assertEquals(6_200L, b2.m6TodayRemainingCents)
        assertEquals(3_800L, b2.m6CreditReservedCents)
        assertEquals(0L, b2.m6UnbilledReservedCents)
        assertEquals(96_200L, b2.m6AvailableCents)

        // 还款：现金 −38、账单 Q 释放 38 → 可用仍 96.20；今日消费仍 38；剩余仍 62。
        repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 3_800L,
            occurredAt = at(10, 5), now = at(10, 5)
        )
        val b3 = budget()
        assertEquals(3_800L, b3.m6TodaySpentCents)
        assertEquals(6_200L, b3.m6TodayRemainingCents)
        assertEquals(96_200L, b3.m6AvailableCents)
        assertEquals(96_200L, b3.cashCents)
        assertEquals(0L, b3.m6CreditReservedCents)
        assertEquals(0L, b3.m6UnbilledReservedCents)
        assertEquals(10_000L, b3.m6ReferenceQuotaCents)
        assertFalse("还款本金不得进入今日已花", b3.m6TodaySpentCents > 3_800L)
    }

    @Test
    fun creditRefundReducesTodaySpentAndRaisesRemaining() = runBlocking {
        val (_, hbId) = seedHuabei(100_000L)
        val purchaseTxId = repo.recordCreditExpense(hbId, 3_800L, occurredAt = at(10), merchant = "合成消费", now = at(10))
        val b1 = budget()
        assertEquals(3_800L, b1.m6TodaySpentCents)
        assertEquals(6_200L, b1.m6TodayRemainingCents)
        assertEquals(3_800L, b1.m6UnbilledReservedCents)

        repo.recordCreditRefund(
            originalTxId = purchaseTxId, amountCents = 1_000L, occurredAt = at(10, 2),
            note = "合成部分退款", now = at(10, 2)
        )
        val b2 = budget()
        // 未出账净额 38 → 28；今日消费 38 → 28；剩余 62 → 72；参考额度不变。
        assertEquals(2_800L, b2.m6TodaySpentCents)
        assertEquals(7_200L, b2.m6TodayRemainingCents)
        assertEquals(97_200L, b2.m6AvailableCents)
        assertEquals(2_800L, b2.m6UnbilledReservedCents)
        assertEquals(10_000L, b2.m6ReferenceQuotaCents)
        assertTrue("退款原因可追溯: ${b2.lastRecalcReason}", b2.lastRecalcReason.contains("退款"))
    }

    // ============================================================ 临时预留：持久化/替换/释放/不重叠/过期

    @Test
    fun tempReservePersistsReplacesReleasesAndDoesNotOverlapCreditReserve() = runBlocking {
        val (_, hbId) = seedHuabei(130_000L, inWindowCents = 30_000L)
        val base = budget()
        assertEquals(30_000L, base.m6CreditReservedCents)
        assertEquals(100_000L, base.m6AvailableCents)
        assertEquals(10_000L, base.m6ReferenceQuotaCents)

        // 新增不关联账户的临时预留 50：全额计入 → 可用 950，参考额度 95；写入 meta 持久化。
        val id = repo.addTempReserve(5_000L, note = "合成旅行", now = at(10))
        assertTrue(id > 0L)
        val afterAdd = budget()
        assertEquals(5_000L, afterAdd.m6TempReservedCents)
        assertEquals(0L, afterAdd.m6TempOverlapCents)
        assertEquals(95_000L, afterAdd.m6AvailableCents)
        assertEquals(9_500L, afterAdd.m6ReferenceQuotaCents)
        assertEquals(listOf("合成旅行"), afterAdd.m6TempReserves.map { it.note })
        assertTrue("临时预留原因可追溯: ${afterAdd.lastRecalcReason}", afterAdd.lastRecalcReason.contains("临时预留"))

        // “重启”：新 Repository 实例读取同一数据库，临时预留仍生效。
        repo = MonertiaRepository(db, zone)
        repo.refresh(at(10, 1))
        val afterRestart = budget()
        assertEquals(5_000L, afterRestart.m6TempReservedCents)
        assertEquals(95_000L, afterRestart.m6AvailableCents)
        assertEquals(1, afterRestart.m6TempReserves.size)

        // 替换：关联花呗 300 → 与窗口内已确认应还 300 完全重叠，不重复计入；可用回到 1000，参考额度 100。
        repo.replaceTempReserve(id, 30_000L, note = "为花呗预留", creditAccountId = hbId, now = at(10, 2))
        val afterLink = budget()
        assertEquals(0L, afterLink.m6TempReservedCents)
        assertEquals(30_000L, afterLink.m6TempOverlapCents)
        assertEquals(30_000L, afterLink.m6CreditReservedCents)
        assertEquals(100_000L, afterLink.m6AvailableCents)
        assertEquals(10_000L, afterLink.m6ReferenceQuotaCents)
        assertEquals(hbId, afterLink.m6TempReserves.single().creditAccountId)
        assertTrue(afterLink.lastRecalcReason.contains("临时预留"))

        // 替换为 400：仅超出窗口应还的 100 追加 → 可用 900，参考额度 90。
        repo.replaceTempReserve(id, 40_000L, note = "为花呗多留", creditAccountId = hbId, now = at(10, 3))
        val afterTopUp = budget()
        assertEquals(10_000L, afterTopUp.m6TempReservedCents)
        assertEquals(30_000L, afterTopUp.m6TempOverlapCents)
        assertEquals(90_000L, afterTopUp.m6AvailableCents)
        assertEquals(9_000L, afterTopUp.m6ReferenceQuotaCents)

        // 释放：可用与额度回升；重复释放幂等返回 false。
        assertTrue(repo.releaseTempReserve(id, now = at(10, 4)))
        val afterRelease = budget()
        assertEquals(0L, afterRelease.m6TempReservedCents)
        assertEquals(100_000L, afterRelease.m6AvailableCents)
        assertEquals(10_000L, afterRelease.m6ReferenceQuotaCents)
        assertTrue(afterRelease.m6TempReserves.isEmpty())
        assertTrue(afterRelease.lastRecalcReason.contains("临时预留"))
        assertFalse(repo.releaseTempReserve(id, now = at(10, 5)))
        assertEquals(100_000L, budget().m6AvailableCents)

        // 已过期的临时预留不再占用参考额度。
        repo.addTempReserve(5_000L, note = "过期预留", expiresAtEpochDay = today - 1, now = at(10, 6))
        val afterExpired = budget()
        assertEquals(0L, afterExpired.m6TempReservedCents)
        assertEquals(100_000L, afterExpired.m6AvailableCents)
        assertEquals(10_000L, afterExpired.m6ReferenceQuotaCents)
    }

    // ============================================================ 手选全额预留 / 花呗待核只影响覆盖说明

    @Test
    fun fullReserveToggleAndHuabeiOpeningDebtOnlyAffectsCoverageNote() = runBlocking {
        val cashId = seedBase(150_000L)
        // 花呗只有期初待还 185（无账单/无计划/未出账）：待核差额，不作为已确认应还预留。
        val hbId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 18_500L, now = at(9, 10))
        repo.refresh(at(9, 20))
        assertNotNull(cashId)

        val normal = budget()
        assertEquals(BudgetStatus.ACTIVE, normal.status) // 不再 PENDING 阻断
        assertTrue(normal.m6Estimate)
        assertTrue(normal.m6CoveragePartial)
        assertFalse(normal.m6FullReserve)
        assertEquals(0L, normal.m6CreditReservedCents) // 185 不当已确认应还预留
        assertEquals(0L, normal.m6UnbilledReservedCents) // 期初欠款不是未出账
        assertEquals(150_000L, normal.m6AvailableCents)
        assertEquals(15_000L, normal.m6ReferenceQuotaCents)
        assertTrue(normal.m6CoverageNote.contains("按已知支出估算"))
        assertTrue(normal.m6CoverageNote.contains("花呗"))
        assertTrue(normal.m6CoverageNote.contains("待核差额 ¥185.00"))
        assertTrue("待核账户用用户话术: ${normal.m6CoverageNote}", normal.m6CoverageNote.contains("待核账户：花呗（待核差额 ¥185.00）"))
        assertTrue("说明里讲清预留窗口: ${normal.m6CoverageNote}", normal.m6CoverageNote.contains("已为未来 30 天（至 1月15日）内到期"))
        assertEquals("未来 30 天 · 至 1月15日", normal.m6CoverageRangeLabel)
        assertEquals(CreditState.INCOMPLETE, repo.dashboard.value.credit!!.state)

        // 另设临时预留 50 后再手选全额预留：全部已知欠款 185 一次预留，临时预留仍另计（不关联账户）。
        val tempId = repo.addTempReserve(5_000L, note = "合成预留", now = at(10))
        repo.selectFullReserveEstimate(now = at(10, 1))
        val full = budget()
        assertEquals(BudgetStatus.ESTIMATED, full.status)
        assertTrue(full.m6FullReserve)
        assertTrue(full.m6Estimate)
        assertEquals(18_500L, full.m6CreditReservedCents)
        assertEquals(0L, full.m6UnbilledReservedCents)
        assertEquals(23_500L, full.m6ReservedCents) // 185 + 50 临时预留
        assertEquals(126_500L, full.m6AvailableCents)
        assertEquals(12_650L, full.m6ReferenceQuotaCents)
        assertTrue(full.m6CoverageNote.contains("全额预留"))
        assertTrue(full.m6CoverageNote.contains("已预留全部已知欠款 ¥185.00"))
        assertTrue(full.m6CoverageNote.contains("花呗"))
        assertFalse("全额预留已含全部欠款，不应再提示更晚到期", full.m6CoverageNote.contains("更晚到期"))
        assertEquals(0L, full.m6FutureDueCents)
        assertEquals("全部已知欠款 · 已一次预留", full.m6CoverageRangeLabel)
        assertTrue("手选全额预留原因可追溯: ${full.lastRecalcReason}", full.lastRecalcReason.contains("全额预留"))
        assertEquals(CreditState.ESTIMATED, repo.dashboard.value.credit!!.state)

        // 取消全额预留：回到按已知支出估算；花呗 185 不再预留，临时预留 50 仍在。
        repo.clearFullReserveEstimate(now = at(10, 2))
        val cleared = budget()
        assertEquals(BudgetStatus.ACTIVE, cleared.status)
        assertFalse(cleared.m6FullReserve)
        assertTrue(cleared.m6Estimate)
        assertEquals(0L, cleared.m6CreditReservedCents)
        assertEquals(5_000L, cleared.m6TempReservedCents)
        assertEquals(145_000L, cleared.m6AvailableCents)
        assertEquals(14_500L, cleared.m6ReferenceQuotaCents)
        assertTrue(cleared.m6CoverageNote.contains("按已知支出估算"))
        assertTrue(cleared.m6CoverageNote.contains("待核差额 ¥185.00"))
        assertTrue("取消全额预留原因可追溯: ${cleared.lastRecalcReason}", cleared.lastRecalcReason.contains("全额预留"))
        assertEquals(CreditState.INCOMPLETE, repo.dashboard.value.credit!!.state)
        assertTrue(repo.releaseTempReserve(tempId, now = at(10, 3)))
        assertEquals(150_000L, budget().m6AvailableCents)
    }

    // ============================================================ 目标日：12/30 不纳入 1/22，改 1/22 纳入恰好一次

    @Test
    fun targetDec30ExcludesJan22ThenTargetJan22Includes260_05ExactlyOnce() = runBlocking {
        // 观察日 2026-12-16；现金 1500；白条 1/22 260.05、2/22 1000；花呗仅有期初待还 185（待核，只影响覆盖说明）。
        val cashId = seedBase(150_000L, days = 15) // 目标 12/30：含今天 15 天
        assertNotNull(cashId)
        val btId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, debtCents = 126_005L, now = at(9, 10))
        repo.createBill(btId, dueDate = today + 37, amountCents = 26_005L, now = at(9, 11)) // 2027-01-22
        repo.createBill(btId, dueDate = today + 68, amountCents = 100_000L, now = at(9, 12)) // 2027-02-22
        val hbId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 18_500L, now = at(9, 13))
        assertNotNull(hbId)
        repo.confirmCreditOverview(now = at(9, 14))
        repo.refresh(at(9, 20))

        val dec30 = budget()
        assertEquals(BudgetStatus.ACTIVE, dec30.status)
        assertTrue(dec30.m6Estimate)
        assertTrue(dec30.m6CoveragePartial)
        // 12/30 目标（15 天，H 窗口 30 天）：1/22 是第 37 天，不在窗口内 → 白条本期预留 0；花呗 185 也不当已确认应还。
        assertEquals(0L, dec30.m6CreditReservedCents)
        assertEquals(0L, dec30.m6ReservedCents)
        assertEquals(150_000L, dec30.m6AvailableCents)
        assertEquals(10_000L, dec30.m6ReferenceQuotaCents) // floor(150000 / 15)
        assertEquals(10_000L, dec30.m6TodayRemainingCents)
        // 下一期/窗口外独立展示，不混入当前参考额度。
        assertEquals(26_005L + 100_000L, dec30.m6FutureDueCents)
        assertTrue(dec30.m6CoverageNote.contains("待核差额 ¥185.00"))
        assertTrue(dec30.m6CoverageNote.contains("花呗"))
        assertTrue("note=${dec30.m6CoverageNote}", dec30.m6CoverageNote.contains("已为未来 30 天（至 1月15日）内到期的应还及已发生未出账的信用消费预留"))
        assertTrue("note=${dec30.m6CoverageNote}", dec30.m6CoverageNote.contains("另有 ¥1260.05 更晚到期，未计入本次参考额度"))
        assertFalse("白条资料完整，不应出现在待核账户", dec30.m6CoverageNote.contains("待核账户：白条"))
        assertEquals(30, dec30.m6CoverageDays)
        assertEquals(today + 30, dec30.m6WindowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", dec30.m6CoverageRangeLabel)

        // 目标改到 1/22（含今天 38 天）：1/22 的 260.05 进入窗口，只纳入一次；2/22 的 1000 仍在窗口外。
        val active = db.cycleDao().latestActive()!!
        db.cycleDao().update(active.copy(endEpochDay = today + 37))
        repo.refreshWithReason("修改周期目标日/天数", at(10))

        val jan22 = budget()
        assertEquals(26_005L, jan22.m6CreditReservedCents)
        assertEquals(26_005L, jan22.m6ReservedCents) // 不含花呗 185、不含 2/22 1000
        assertEquals(150_000L - 26_005L, jan22.m6AvailableCents)
        assertEquals(Math.floorDiv(150_000L - 26_005L, 38L), jan22.m6ReferenceQuotaCents)
        assertEquals(jan22.m6ReferenceQuotaCents, jan22.m6TodayRemainingCents)
        assertEquals(100_000L, jan22.m6FutureDueCents)
        assertTrue(jan22.m6CoverageNote.contains("待核差额 ¥185.00"))
        assertTrue("note=${jan22.m6CoverageNote}", jan22.m6CoverageNote.contains("另有 ¥1000.00 更晚到期，未计入本次参考额度"))
        assertEquals(38, jan22.m6CoverageDays)
        assertEquals(today + 38, jan22.m6WindowEndEpochDay)
        assertEquals("未来 38 天 · 至 1月23日", jan22.m6CoverageRangeLabel)
        assertEquals("修改周期目标日/天数", jan22.lastRecalcReason)

        // 无变化再次刷新：不得重复纳入/重复扣减，原因保持上次变化。
        repo.refresh(at(10, 1))
        val again = budget()
        assertEquals(26_005L, again.m6CreditReservedCents)
        assertEquals(150_000L - 26_005L, again.m6AvailableCents)
        assertEquals(jan22.m6ReferenceQuotaCents, again.m6ReferenceQuotaCents)
        assertEquals("修改周期目标日/天数", again.lastRecalcReason)
        assertTrue(again.m6CoverageNote.contains("待核差额 ¥185.00"))
    }

    // ============================================================ skip：不设预算仍记账 → 设置资金与天数

    @Test
    fun skipBudgetStillCountsTodaySpendAndTransitionsWhenReferenceBudgetIsSet() = runBlocking {
        repo.m6SkipOnboarding(now = at(9))
        val skipped = repo.dashboard.value
        assertTrue(skipped.budgetSkipped)
        val b0 = skipped.budget!!
        assertEquals(BudgetStatus.NOT_STARTED, b0.status)
        assertTrue(b0.m6SkipBudget)
        assertFalse(b0.m6Estimate)
        assertEquals(0L, b0.m6AvailableCents)
        assertEquals(0L, b0.m6ReferenceQuotaCents)
        assertEquals(0L, b0.m6TodayRemainingCents)
        assertEquals(0L, b0.m6TodaySpentCents)

        // 跳过预算时直接记一笔现金消费 38：仍计入今日消费；可视模型给出“今天已花 ¥38.00”，不阻断。
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        repo.addManualExpense(3_800L, cashId, occurredAt = at(10), merchant = "合成早餐")
        repo.refresh(at(10, 1))
        val afterSpend = repo.dashboard.value
        assertTrue(afterSpend.budgetSkipped)
        val b1 = afterSpend.budget!!
        assertTrue(b1.m6SkipBudget)
        assertEquals(3_800L, b1.m6TodaySpentCents)
        assertEquals(0L, b1.m6AvailableCents)
        assertEquals(0L, b1.m6ReferenceQuotaCents)
        val skipVisual = M5BudgetVisual.fromBudget(b1, skipBudget = afterSpend.budgetSkipped || b1.m6SkipBudget)
        assertTrue(skipVisual.skipBudget)
        assertEquals(M5BudgetVisualState.NO_BUDGET, skipVisual.state)
        assertEquals("今天已花", skipVisual.title)
        assertEquals("¥38.00", skipVisual.amountText)
        assertEquals("已花 ¥38.00", skipVisual.subline)

        // 设置参考额度：手头可用 1500、撑 15 天（含今天）。已发生的 38 仍计入今日消费，参考额度按“当前现金 + 今日已花”重建起始池。
        repo.setReferenceBudget(cashCents = 150_000L, days = 15, now = at(10, 2))
        repo.refresh(at(10, 3))
        val afterSet = repo.dashboard.value
        assertFalse(afterSet.budgetSkipped)
        val b2 = afterSet.budget!!
        assertEquals(BudgetStatus.ACTIVE, b2.status)
        assertFalse(b2.m6SkipBudget)
        assertEquals(3_800L, b2.m6TodaySpentCents)
        assertEquals(150_000L, b2.m6AvailableCents)
        assertEquals(Math.floorDiv(150_000L + 3_800L, 15L), b2.m6ReferenceQuotaCents) // 10253
        assertEquals(b2.m6ReferenceQuotaCents - 3_800L, b2.m6TodayRemainingCents)
        assertTrue("按已知支出估算（信用未确认）：${b2.m6CoverageNote}", b2.m6Estimate && b2.m6CoverageNote.contains("尚未确认信用情况"))
        val normalVisual = M5BudgetVisual.fromBudget(b2, skipBudget = afterSet.budgetSkipped || b2.m6SkipBudget)
        assertFalse(normalVisual.skipBudget)
        assertEquals("今天还能花", normalVisual.title)
        assertEquals("已花 ¥38.00 / 参考额度 ¥102.53", normalVisual.subline)
    }

    // ============================================================ M6.1 临时预留核销（真实还款 / 撤销 / 重启 / 跨日）

    @Test
    fun autoSettleTempReserveSettlesWithRealRepaymentSurvivesRestartCrossDayAndRestoresOnUndo() = runBlocking {
        val (cashId, hbId) = seedHuabei(130_000L, inWindowCents = 30_000L)
        val tempId = repo.addTempReserve(
            30_000L, note = "替花呗应还", creditAccountId = hbId, autoSettle = true, now = at(10)
        )
        // 还款前：关联“替应还预留”300 与账单 300 完全重叠 → 不重复占用；可用 1000、参考额度 100。
        val before = budget()
        assertEquals(0L, before.m6TempReservedCents)
        assertEquals(30_000L, before.m6TempOverlapCents)
        assertEquals(100_000L, before.m6AvailableCents)
        assertEquals(10_000L, before.m6ReferenceQuotaCents)

        // 真实还款 100：自动分配账单 100；临时预留同步核销 100（effective 200），仍与账单剩余 200 重叠 → 可用/额度不变（不再出现 90）。
        val repay1 = repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 10_000L,
            occurredAt = at(10, 1), now = at(10, 1)
        )
        val after100 = budget()
        assertEquals(20_000L, after100.m6CreditReservedCents)
        assertEquals(0L, after100.m6TempReservedCents)
        assertEquals(20_000L, after100.m6TempOverlapCents)
        assertEquals(100_000L, after100.m6AvailableCents)
        assertEquals(10_000L, after100.m6ReferenceQuotaCents)
        assertEquals(0L, after100.m6TodaySpentCents)
        val r1 = after100.m6TempReserves.single()
        assertEquals(10_000L, r1.settledCents)
        assertEquals(20_000L, r1.effectiveCents)
        assertTrue("还款原因可追溯: ${after100.lastRecalcReason}", after100.lastRecalcReason.contains("还款"))
        val settleMeta = decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))
        assertEquals(listOf(TempSettlement(tempId, 10_000L)), settleMeta[repay1])

        // “重启”：新 Repository 实例读取同一 DB；核销金额、meta 与参考额度保持一致。
        repo = MonertiaRepository(db, zone)
        repo.refresh(at(10, 2))
        val afterRestart = budget()
        assertEquals(20_000L, afterRestart.m6CreditReservedCents)
        assertEquals(0L, afterRestart.m6TempReservedCents)
        assertEquals(20_000L, afterRestart.m6TempOverlapCents)
        assertEquals(100_000L, afterRestart.m6AvailableCents)
        assertEquals(10_000L, afterRestart.m6ReferenceQuotaCents)
        assertEquals(10_000L, afterRestart.m6TempReserves.single().settledCents)
        assertEquals(20_000L, afterRestart.m6TempReserves.single().effectiveCents)

        // 跨日（次日 09:00）：已核销仍有效；剩余 9 天 → 参考额度 floor(100000/9)=11111；今日消费归零。
        repo.refresh(at(9, 0, today + 1))
        val day2 = budget()
        assertEquals(0L, day2.m6TodaySpentCents)
        assertEquals(20_000L, day2.m6CreditReservedCents)
        assertEquals(0L, day2.m6TempReservedCents)
        assertEquals(20_000L, day2.m6TempOverlapCents)
        assertEquals(100_000L, day2.m6AvailableCents)
        assertEquals(Math.floorDiv(100_000L, 9L), day2.m6ReferenceQuotaCents)
        assertEquals(10_000L, day2.m6TempReserves.single().settledCents)
        assertTrue("跨日原因可追溯: ${day2.lastRecalcReason}", day2.lastRecalcReason.contains("跨日"))

        // 撤销还款（次日）：按 meta 记录精确恢复 settled=0；账单回到未还 300 → 仍与预留 300 完全重叠 → 可用/额度保持 1000/11111。
        repo.reverseRepayment(repay1, reason = "合成撤销还款", now = at(10, 5, today + 1))
        val afterUndo = budget()
        assertEquals(30_000L, afterUndo.m6CreditReservedCents)
        assertEquals(0L, afterUndo.m6TempReservedCents)
        assertEquals(30_000L, afterUndo.m6TempOverlapCents)
        assertEquals(100_000L, afterUndo.m6AvailableCents)
        assertEquals(Math.floorDiv(100_000L, 9L), afterUndo.m6ReferenceQuotaCents)
        val restored = afterUndo.m6TempReserves.single()
        assertEquals(0L, restored.settledCents)
        assertEquals(30_000L, restored.effectiveCents)
        assertTrue("撤销后核销映射清空", decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))[repay1] == null)
        assertTrue("撤销原因可追溯: ${afterUndo.lastRecalcReason}", afterUndo.lastRecalcReason.contains("还款"))

        // 撤销后再还 300：新还款完整核销预留 300（effective 0 → 不在活动列表），账单还清 → 可用 1000、额度 11111。
        val repay2 = repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 30_000L,
            occurredAt = at(11, 0, today + 1), now = at(11, 0, today + 1)
        )
        val afterFull = budget()
        assertEquals(0L, afterFull.m6CreditReservedCents)
        assertEquals(0L, afterFull.m6TempReservedCents)
        assertEquals(0L, afterFull.m6TempOverlapCents)
        assertTrue("全部核销后记录不再显示在活动列表", afterFull.m6TempReserves.isEmpty())
        assertEquals(100_000L, afterFull.m6AvailableCents) // 现金 1300−300=1000；无预留；不再重复扣
        assertEquals(Math.floorDiv(100_000L, 9L), afterFull.m6ReferenceQuotaCents)
        assertEquals(listOf(TempSettlement(tempId, 30_000L)), decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))[repay2])
        // 持久化里保留已全部核销的记录（供再次撤销恢复），只是不进活动列表/不占额度。
        val persisted = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)).single()
        assertEquals(30_000L, persisted.settledCents)
        assertEquals(0L, persisted.effectiveCents)
    }

    @Test
    fun twoAutoReservesSettleInOrderWhileBufferAndGeneralAreNeverSettled() = runBlocking {
        val (cashId, hbId) = seedHuabei(130_000L, inWindowCents = 30_000L)
        val auto1 = repo.addTempReserve(10_000L, note = "替应还-1", creditAccountId = hbId, autoSettle = true, now = at(10))
        val auto2 = repo.addTempReserve(20_000L, note = "替应还-2", creditAccountId = hbId, autoSettle = true, now = at(10, 1))
        repo.addTempReserve(5_000L, note = "长期缓冲", creditAccountId = hbId, autoSettle = false, now = at(10, 2))
        repo.addTempReserve(7_000L, note = "通用", now = at(10, 3))
        val expiredAuto = repo.addTempReserve(
            4_000L, note = "过期替应还", creditAccountId = hbId, autoSettle = true,
            expiresAtEpochDay = today - 1, now = at(10, 4)
        )
        // 还款前：auto 300 与账单 300 完全重叠；长期缓冲 50 是额外缓冲、通用 70 全额计入 → 计入 120，可用 880，参考额度 88。
        val before = budget()
        assertEquals(12_000L, before.m6TempReservedCents)
        assertEquals(30_000L, before.m6TempOverlapCents)
        assertEquals(88_000L, before.m6AvailableCents)
        assertEquals(8_800L, before.m6ReferenceQuotaCents)
        assertEquals(4, before.m6TempReserves.size)

        // 还 150：按创建顺序核销 auto1 全部 100、auto2 50；长期缓冲与通用不动。
        val repay150 = repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 15_000L,
            occurredAt = at(10, 10), now = at(10, 10)
        )
        val after150 = budget()
        assertEquals(15_000L, after150.m6CreditReservedCents)
        assertEquals(12_000L, after150.m6TempReservedCents)
        assertEquals(15_000L, after150.m6TempOverlapCents)
        assertEquals(88_000L, after150.m6AvailableCents)
        assertEquals(8_800L, after150.m6ReferenceQuotaCents)
        val listed150 = after150.m6TempReserves.associateBy { it.note }
        assertFalse("auto1 已全部核销，不在活动列表", listed150.containsKey("替应还-1"))
        assertEquals(5_000L, listed150.getValue("替应还-2").settledCents)
        assertEquals(15_000L, listed150.getValue("替应还-2").effectiveCents)
        assertEquals(0L, listed150.getValue("长期缓冲").settledCents)
        assertEquals(5_000L, listed150.getValue("长期缓冲").effectiveCents)
        assertEquals(0L, listed150.getValue("通用").settledCents)
        assertEquals(7_000L, listed150.getValue("通用").effectiveCents)
        val s150 = decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))[repay150]!!
        // 先到先核销：auto1 100 + auto2 50。
        assertEquals(listOf(TempSettlement(auto1, 10_000L), TempSettlement(auto2, 5_000L)), s150.sortedBy { it.reserveId })
        // 持久化：auto1 保留全部核销记录（0 有效），供撤销恢复。
        val persisted150 = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)).associateBy { it.id }
        assertEquals(10_000L, persisted150.getValue(auto1).settledCents)
        assertEquals(0L, persisted150.getValue(auto1).effectiveCents)
        assertEquals(5_000L, persisted150.getValue(auto2).settledCents)
        assertEquals("已过期的替应还预留不参与核销", 0L, persisted150.getValue(expiredAuto).settledCents)

        // 再还 150：auto2 剩余 150 全部核销；账单 300 还清；长期缓冲 50 与通用 70 仍保留 → 可用仍 880，参考额度 88。
        val repay300 = repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 15_000L,
            occurredAt = at(10, 20), now = at(10, 20)
        )
        val after300 = budget()
        assertEquals(0L, after300.m6CreditReservedCents)
        assertEquals(12_000L, after300.m6TempReservedCents)
        assertEquals(0L, after300.m6TempOverlapCents)
        assertEquals(88_000L, after300.m6AvailableCents)
        assertEquals(8_800L, after300.m6ReferenceQuotaCents)
        val listed300 = after300.m6TempReserves.associateBy { it.note }
        assertEquals(setOf("长期缓冲", "通用"), listed300.keys)
        assertEquals(0L, listed300.getValue("长期缓冲").settledCents)
        assertEquals(5_000L, listed300.getValue("长期缓冲").effectiveCents)
        assertEquals(0L, listed300.getValue("通用").settledCents)
        assertTrue(after300.m6TempReserves.none { it.autoSettle && it.creditAccountId == hbId })
        assertEquals(listOf(TempSettlement(auto2, 15_000L)), decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))[repay300])

        // 撤销第二笔 150：auto2 恢复 settled=5000/effective=15000，账单未还 150 → 再次完全重叠；缓冲/通用仍原样 → 可用 880，额度 88。
        repo.reverseRepayment(repay300, reason = "合成撤销第二笔", now = at(10, 30))
        val undone = budget()
        assertEquals(15_000L, undone.m6CreditReservedCents)
        assertEquals(12_000L, undone.m6TempReservedCents)
        assertEquals(15_000L, undone.m6TempOverlapCents)
        assertEquals(88_000L, undone.m6AvailableCents)
        assertEquals(8_800L, undone.m6ReferenceQuotaCents)
        val listedUndo = undone.m6TempReserves.associateBy { it.note }
        assertEquals(5_000L, listedUndo.getValue("替应还-2").settledCents)
        assertEquals(15_000L, listedUndo.getValue("替应还-2").effectiveCents)
        assertEquals(0L, listedUndo.getValue("长期缓冲").settledCents)
        assertEquals(0L, listedUndo.getValue("通用").settledCents)
        assertTrue(decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))[repay300] == null)
    }

    @Test
    fun fullRepaymentOf300SettlesAutoReserveKeepsQuota100AndUndoRestores() = runBlocking {
        // 反例同日全额还清：现金 1300、10 天周期、账单 300 到期+2、关联替应还预留 300。
        // 还 300 后必须是可用 1000、参考额度 100、今日消费 0（旧实现为 70），撤销后恢复预留且仍为 1000/100。
        val (cashId, hbId) = seedHuabei(130_000L, inWindowCents = 30_000L)
        val tempId = repo.addTempReserve(
            30_000L, note = "替花呗应还", creditAccountId = hbId, autoSettle = true, now = at(10)
        )
        val repay = repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 30_000L,
            occurredAt = at(10, 1), now = at(10, 1)
        )
        val after = budget()
        assertEquals(0L, after.m6CreditReservedCents)
        assertEquals(0L, after.m6TempReservedCents)
        assertEquals(0L, after.m6TempOverlapCents)
        assertTrue("全额核销后不在活动列表", after.m6TempReserves.isEmpty())
        assertEquals(100_000L, after.m6AvailableCents)
        assertEquals(10_000L, after.m6ReferenceQuotaCents)
        assertEquals(10_000L, after.m6TodayRemainingCents)
        assertEquals(0L, after.m6TodaySpentCents)
        assertTrue("还款原因可追溯: ${after.lastRecalcReason}", after.lastRecalcReason.contains("还款"))
        assertEquals(listOf(TempSettlement(tempId, 30_000L)), decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))[repay])

        // 同日撤销：恢复 settled=0/effective=300，账单回到 300；仍完全重叠 → 可用/额度保持 1000/100，今日消费 0。
        repo.reverseRepayment(repay, reason = "合成撤销全额还款", now = at(10, 5))
        val undone = budget()
        assertEquals(30_000L, undone.m6CreditReservedCents)
        assertEquals(0L, undone.m6TempReservedCents)
        assertEquals(30_000L, undone.m6TempOverlapCents)
        assertEquals(100_000L, undone.m6AvailableCents)
        assertEquals(10_000L, undone.m6ReferenceQuotaCents)
        assertEquals(0L, undone.m6TodaySpentCents)
        val restored = undone.m6TempReserves.single()
        assertEquals(0L, restored.settledCents)
        assertEquals(30_000L, restored.effectiveCents)
    }

    @Test
    fun reverseAndRebookRepaymentRestoresOldSettlementAndSettlesNewAmount() = runBlocking {
        val (cashId, hbId) = seedHuabei(130_000L, inWindowCents = 30_000L)
        val tempId = repo.addTempReserve(30_000L, note = "替花呗应还", creditAccountId = hbId, autoSettle = true, now = at(10))
        val old = repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = 10_000L,
            occurredAt = at(10, 1), now = at(10, 1)
        )
        assertEquals(10_000L, budget().m6TempReserves.single().settledCents)
        // 撤销并重记为 300：旧 100 恢复（settled 0），新 300 重新核销（settled 30000）→ 有效 0，可用 1000，额度 100，不叠加成 400。
        val newTx = repo.reverseAndRebookRepayment(
            oldTxId = old, productId = hbId, cashAccountId = cashId, newCents = 30_000L,
            occurredAt = at(10, 10), now = at(10, 10)
        )
        assertTrue(newTx > old)
        val after = budget()
        assertEquals(0L, after.m6CreditReservedCents)
        assertEquals(0L, after.m6TempReservedCents)
        assertEquals(0L, after.m6TempOverlapCents)
        assertEquals(100_000L, after.m6AvailableCents)
        assertEquals(10_000L, after.m6ReferenceQuotaCents)
        assertTrue("全额核销后不在活动列表", after.m6TempReserves.isEmpty())
        val persisted = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)).single()
        assertEquals(tempId, persisted.id)
        assertEquals(30_000L, persisted.settledCents) // 旧恢复后新还款重新核销，不是 100+300
        assertEquals(0L, persisted.effectiveCents)
        val meta = decodeTempSettlements(db.appMetaDao().get(META_TEMP_RESERVE_SETTLEMENTS))
        assertTrue("旧交易核销条目已清", meta[old] == null)
        assertEquals(listOf(TempSettlement(tempId, 30_000L)), meta[newTx])
    }

    // ============================================================ M6.1 应还预留范围 30/60 切换

    @Test
    fun coverageDaysSettingThirtyToSixtyChangesReservedWindowAndPersists() = runBlocking {
        val cashId = seedBase(150_000L, days = 10)
        assertNotNull(cashId)
        val btId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, debtCents = 30_000L, now = at(9, 10))
        repo.createBill(btId, dueDate = today + 45, amountCents = 30_000L, now = at(9, 11)) // 45 天后到期
        repo.confirmCreditOverview(now = at(9, 12))
        repo.refresh(at(9, 13))

        val c30 = budget()
        assertEquals(BudgetStatus.ACTIVE, c30.status)
        assertFalse(c30.m6Estimate)
        assertEquals("", c30.m6CoverageNote)
        assertEquals(0L, c30.m6CreditReservedCents) // 30 天窗口不含 45 天后到期
        assertEquals(30_000L, c30.m6FutureDueCents)
        assertEquals(150_000L, c30.m6AvailableCents)
        assertEquals(15_000L, c30.m6ReferenceQuotaCents)
        assertEquals(30, c30.m6CoverageDays)
        assertEquals(today + 30, c30.m6WindowEndEpochDay)
        assertEquals("未来 30 天 · 至 1月15日", c30.m6CoverageRangeLabel)
        assertEquals(30, repo.dashboard.value.credit!!.coverageDays)

        // 改为 60 天：45 天后到期进入范围 → 预留 300；可用 1200、参考额度 120；更晚到期=0；原因/审计同步。
        repo.setCoverageDays(60, now = at(10))
        val c60 = budget()
        assertEquals(30_000L, c60.m6CreditReservedCents)
        assertEquals(0L, c60.m6FutureDueCents)
        assertEquals(120_000L, c60.m6AvailableCents)
        assertEquals(12_000L, c60.m6ReferenceQuotaCents)
        assertEquals(60, c60.m6CoverageDays)
        assertEquals(today + 60, c60.m6WindowEndEpochDay)
        assertEquals("未来 60 天 · 至 2月14日", c60.m6CoverageRangeLabel)
        assertEquals("修改应还预留范围", c60.lastRecalcReason)
        assertEquals(60, repo.dashboard.value.credit!!.coverageDays)
        assertTrue(
            "审计应记录应还预留范围",
            db.auditDao().getRecent(200).any { it.entityType == "credit_profile" && it.detail.contains("应还预留范围=60") }
        )

        // “重启”：新 Repository 实例读 meta，60 天设置与结果保持。
        repo = MonertiaRepository(db, zone)
        repo.refresh(at(10, 1))
        val afterRestart = budget()
        assertEquals(30_000L, afterRestart.m6CreditReservedCents)
        assertEquals(120_000L, afterRestart.m6AvailableCents)
        assertEquals(12_000L, afterRestart.m6ReferenceQuotaCents)
        assertEquals("未来 60 天 · 至 2月14日", afterRestart.m6CoverageRangeLabel)
        assertEquals("修改应还预留范围", afterRestart.lastRecalcReason)
        assertEquals(60, repo.dashboard.value.credit!!.coverageDays)

        // 改回 30 天：不再纳入 45 天后到期；可用/额度恢复；审计与原因再次更新。
        repo.setCoverageDays(30, now = at(10, 2))
        val back30 = budget()
        assertEquals(0L, back30.m6CreditReservedCents)
        assertEquals(30_000L, back30.m6FutureDueCents)
        assertEquals(150_000L, back30.m6AvailableCents)
        assertEquals(15_000L, back30.m6ReferenceQuotaCents)
        assertEquals("未来 30 天 · 至 1月15日", back30.m6CoverageRangeLabel)
        assertEquals("修改应还预留范围", back30.lastRecalcReason)
        assertTrue(
            db.auditDao().getRecent(200).any { it.entityType == "credit_profile" && it.detail.contains("应还预留范围=30") }
        )
    }
}
