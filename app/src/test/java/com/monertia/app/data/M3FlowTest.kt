package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.importing.StatementChannel
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementParser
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
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * M3 关键契约的仓库级真实 Room 测试（Robolectric + 文件/Room SQLite）：
 * - 活公式每日额度、普通消费中性、收入即时重算、跑道与趋势分离（零/负/数据不足）；
 * - 预览=提交的修改、修订历史、还款金额修改的原子拒绝；
 * - 账单导入：渠道与账户分离、对账余额锚定、当天现金行计入今日已花、重复/幂等、
 *   历史信用行不改变当前待还、补导不重复调余额；
 * - 新周期：固定结转、应急转入、新周期不沿用旧计划/旧 Q、旧周期关闭摘要与数据保留；
 * - M2 更正 E1 金额单位（32666 分）；A>D 且 Δ=0 合法由 CreditM2RepositoryTest 保留。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3FlowTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now: Long = 0
    private var today: Long = 0

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 100_000, days = 10)
        repo.confirmNoCredit()
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        repo.refresh(now)
    }

    @After
    fun tearDown() { db.close() }

    private fun budget(): BudgetSnapshot = repo.dashboard.value.budget!!
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id

    @Test
    fun liveFormulaConsumptionNeutralIncomeAndRunwayTrendSeparate() = runBlocking {
        var b = budget()
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(10_000L, b.planCents)
        assertEquals(10_000L, b.remainingCents)
        assertEquals(0L, b.spentCents)
        // 没有任何现金消费：不估算跑道（不是 0 天，也不是虚假大数）；趋势独立为 0。
        assertNull(b.runwayDays)
        assertTrue(b.runwayNote.isNotBlank())
        assertEquals(0L, b.trendDailySpendCents)
        assertFalse(b.recalcRequired)

        val cash = cashId()
        Thread.sleep(25)
        repo.addManualExpense(700, cash, System.currentTimeMillis(), "早餐")
        b = budget()
        // 普通现金消费额度中性：每天可花不变，今天还能花减少；今日消费只计一次。
        assertEquals(10_000L, b.planCents)
        assertEquals(9_300L, b.remainingCents)
        assertEquals(700L, b.spentCents)
        assertEquals(10_000L, b.startPlanCents)
        // M4 跑道更保守：新周期今天才开始（观察 1 天、仅 1 天有现金消费）→ 不估算跑道，
        // 避免一笔消费就外推数百天；趋势独立 = 700 / 实际观察 1 天 = 700。
        assertNull(b.runwayDays)
        assertEquals(0L, b.runwayBurnDailyCents)
        assertEquals(700L, b.trendDailySpendCents)
        assertNull(b.runwayToEpochDay)
        assertTrue(b.runwayNote.contains("至少 3 天") || b.runwayNote.contains("先按本周期目标日"))

        repo.addManualIncome(500, cash, System.currentTimeMillis(), "兼职", "")
        b = budget()
        // 收入立即摊入剩余 10 天：C=99800、spent=700 → 每天 10050；今天还能花=10050-700=9350。
        assertEquals(10_050L, b.planCents)
        assertEquals(9_350L, b.remainingCents)
        assertEquals(700L, b.spentCents)
        assertFalse(b.recalcRequired)
        assertTrue(b.lastRecalcReason.isNotBlank())
    }

    @Test
    fun editPreviewMatchesCommitAndRepaymentAmountChangeIsAtomicRejected() = runBlocking {
        val cash = cashId()
        Thread.sleep(25)
        val txId = repo.addManualExpense(1_000, cash, System.currentTimeMillis(), "便利店")
        val before = budget()
        assertEquals(9_000L, before.remainingCents)

        val preview = repo.previewEditTransaction(txId, TxEditRequest(amountCents = 3_000, merchant = "便利店（更正）"))
        assertTrue(preview.allowed)
        assertTrue(preview.changes.any { it.contains("金额") })
        val result = repo.editTransaction(txId, TxEditRequest(amountCents = 3_000, merchant = "便利店（更正）"), reason = "用户修改交易")
        assertTrue(result.impact.isNotEmpty())
        val after = budget()
        // 预览显示的影响与提交后账本一致：今天还能花 = 原值 - 追加的 2000。
        assertEquals(before.remainingCents - 2_000L, after.remainingCents)
        assertEquals(3_000L, after.spentCents)
        assertEquals(10_000L, after.planCents) // 普通消费额度中性
        val detail = repo.txDetail(txId)!!
        assertEquals(3_000L, detail.tx.amountCents)
        assertEquals("便利店（更正）", detail.tx.merchant)
        assertEquals(1, detail.revisions.size)
        assertEquals("FINANCIAL", detail.revisions.single().kind)
        assertEquals(3_000L, repo.ledgerPage(LedgerFilter(keyword = "便利店"), null, null, 10).items.single().amountCents)

        // 还款金额变更：不半改；先预览被拒，再直接提交也整体拒绝，原金额/分配/现金余额/待还不变。
        val creditId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = now)
        repo.recordCreditExpense(creditId, 1_000, occurredAt = System.currentTimeMillis(), now = System.currentTimeMillis())
        val payTxId = repo.recordCreditRepayment(creditId, cash, 300, occurredAt = System.currentTimeMillis(), now = System.currentTimeMillis())
        repo.refresh()
        val beforePay = budget()
        val txCountBefore = db.transactionDao().getAll().size
        val allocBefore = db.creditAllocationDao().getByTx(payTxId)
        val payPreview = repo.previewEditTransaction(payTxId, TxEditRequest(amountCents = 500))
        assertFalse(payPreview.allowed)
        assertTrue((payPreview.error ?: "").contains("撤销"))
        try {
            repo.editTransaction(payTxId, TxEditRequest(amountCents = 500), reason = "尝试改还款金额")
            fail("还款金额变更必须被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("撤销"))
        }
        val afterPay = budget()
        assertEquals(beforePay.cashCents, afterPay.cashCents)
        assertEquals(beforePay.remainingCents, afterPay.remainingCents)
        assertEquals(txCountBefore, db.transactionDao().getAll().size)
        assertEquals(allocBefore, db.creditAllocationDao().getByTx(payTxId))
        assertEquals(300L, repo.txDetail(payTxId)!!.tx.amountCents)
        assertTrue(repo.txDetail(payTxId)!!.revisions.isEmpty())
    }

    @Test
    fun importAnchorsBalanceCountsTodayCashKeepsCreditHistoryOutAndIsIdempotent() = runBlocking {
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        val bankId = repo.addAccount("工资卡", ManageAccountType.BANK, 50_000, AddAccountSource.EXTERNAL)
        repo.refresh()
        val defaultId = repo.dashboard.value.defaultAccountId!!
        // 让今天的导入行发生在“当前周期开始之后、对账锚点之前”，以便验证它们进入今日已花且不重复扣余额。
        // 周期在 setUp 的当前时刻创建；这里用略晚于当前时刻的账单时间 + 更晚的锚点/刷新时刻。
        val rowBase = LocalDateTime.now(zone).plusSeconds(2)
        val rowDate = rowBase.toLocalDate()
        val yesterday = rowDate.minusDays(1)
        val f = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        val tf = DateTimeFormatter.ofPattern("HH:mm:ss")
        val tExpense = rowBase.format(tf)
        val tRefund = rowBase.plusSeconds(1).format(tf)
        val tBank = rowBase.plusSeconds(2).format(tf)
        val tCredit = rowBase.plusSeconds(3).format(tf)
        val rows = listOf(
            "${rowDate.format(f)},$tExpense,支出,60.00,餐饮,来福餐厅,零钱,午餐,自动",
        "${rowDate.format(f)},$tRefund,收入,60.00,退款,来福餐厅,微信,退款,自动",
            "${yesterday.format(f)},12:00:00,支出,100.00,购物,超市,零钱,日用品,自动",
            "${rowDate.format(f)},$tBank,支出,50.00,购物,京东,工商银行储蓄卡(1234),日用品,自动",
            "${rowDate.format(f)},$tCredit,支出,30.00,购物,花呗店,花呗,商品,自动",
            "${rowDate.format(f)},$tExpense,支出,60.00,餐饮,来福餐厅,零钱,午餐,自动"
        )
        val csv = buildString {
            appendLine("日期,时间,类型,金额,分类,商户,支付方式,备注,来源")
            rows.forEach { appendLine(it) }
        }
        val parsed = StatementParser.parse(csv.toByteArray(Charsets.UTF_8), "own.csv")
        assertNull(parsed.error)
        assertEquals(StatementChannel.UNKNOWN, parsed.channel)
        val creditRow = parsed.rows.first { it.direction == StatementDirection.CREDIT }
        assertEquals("花呗", creditRow.productHint)
        assertEquals(6, parsed.rows.size)

        val anchorAt = System.currentTimeMillis() + 5_000L
        val previewNow = anchorAt + 1_000L
        val config = ImportConfig(
            fileName = "own.csv", fileHash = "m3-test-hash", defaultCashAccountId = defaultId,
            payMethodAccountMap = mapOf("工商银行储蓄卡(1234)" to bankId),
            anchorBalances = mapOf(defaultId to 80_000L, bankId to 49_000L),
            anchorAt = anchorAt, importCreditHistory = true
        )
        val preview = repo.previewStatementImport(parsed, config, now = previewNow)
        assertNull(preview.error)
        assertEquals(0, preview.needAccountCount)
        // 一行文件内重复：订单号相同，第二个被跳过；信用行仅历史；共 5 笔可导入。
        assertEquals(1, preview.duplicateCount)
        assertEquals(5, preview.importableCount)
        assertEquals(1, preview.historicalCount)
        assertEquals(3, preview.todayCashCount)
        assertEquals(0, preview.skipCount)
        assertFalse(preview.alreadyImported)

        val selected = preview.rows.filter { it.action == ImportRowAction.IMPORT || it.action == ImportRowAction.CREDIT_HISTORY }.map { it.index }.toSet()
        val applied = repo.applyStatementImport(parsed, config, selected, now = previewNow)
        assertEquals(5, applied.imported)
        assertEquals(1, applied.duplicates)
        assertEquals(1, applied.historical)
        assertEquals(3, applied.todayCash)
        assertFalse(applied.alreadyImported)
        assertEquals(anchorAt, applied.anchorAt)

        val b = budget()
        // 默认账户锚定 80000、银行卡锚定 49000；历史行不重复扣当前余额。
        assertEquals(129_000L, b.cashCents)
        // 今日现金 = 60 - 60（与原消费关联的退款）+ 50 = 50；历史信用 30 不计今日现金，也不进待还/未出账。
        assertEquals(5_000L, b.spentCents)
        // (C 129000 - E 0 - R 0 - Q 0 + 今日已花 5000) / 10 天 = 13400；今天还能花 = 13400 - 5000 = 8400。
        assertEquals(13_400L, b.planCents)
        assertEquals(8_400L, b.remainingCents)
        assertEquals(80_000L, repo.accountDetailView(defaultId, now = previewNow)!!.balanceCents)
        assertEquals(49_000L, repo.accountDetailView(bankId, now = previewNow)!!.balanceCents)
        val credit = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(0L, credit.debtCents)
        assertEquals(0L, credit.unbilledCents)
        assertEquals(0L, credit.obligationCents)

        // 重复导入：不新增批次、不新增锚点、不重复记账；预览已无可导入行。
        val anchorsBefore = db.snapshotDao().getAll().count { it.reason == SnapshotReason.IMPORT_ANCHOR.name }
        assertEquals(2, anchorsBefore)
        val txCountBefore = db.transactionDao().getAll().size
        val preview2 = repo.previewStatementImport(parsed, config, now = previewNow)
        assertTrue(preview2.alreadyImported)
        assertEquals(0, preview2.importableCount)
        assertEquals(6, preview2.duplicateCount)
        // 即使强行用旧下标重放，也没有可导入行，必须拒绝；不会写任何东西。
        try {
            repo.applyStatementImport(parsed, config, selected, now = previewNow)
            fail("重复导入不应再写入")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("没有可导入"))
        }
        assertEquals(anchorsBefore, db.snapshotDao().getAll().count { it.reason == SnapshotReason.IMPORT_ANCHOR.name })
        assertEquals(txCountBefore, db.transactionDao().getAll().size)
        assertEquals(1, repo.importRecords().size)
        assertEquals(5, repo.importRecords().single().importedCount)
        // 重复之后余额与今天已花不变。
        assertEquals(b.cashCents, budget().cashCents)
        assertEquals(b.spentCents, budget().spentCents)
    }

    @Test
    fun newCycleRollsOverFixedAndEmergencyWithoutReusingOldPlanOrQ() = runBlocking {
        val cash = cashId()
        val oldCycleId = repo.dashboard.value.cycle!!.id
        Thread.sleep(20)
        val fixedId = repo.addFixedCost("房租", 20_000, null, "押一付一", null, now = System.currentTimeMillis())
        val pay = repo.payFixedCostDetailed(
            fixedCostId = fixedId, actualCents = 8_000, accountId = cash, viaCredit = false,
            occurredAt = System.currentTimeMillis(), continueRemaining = true, note = "先付一部分"
        )
        assertEquals(FixedCostStatus.PARTIAL.name, pay.status)
        repo.refresh()
        var b = budget()
        // 付 8000 后：固定剩 12000 预留；现金 92000；普通消费额度中性（这笔固定支付不进今日日常已花）。
        assertEquals(12_000L, b.reserveCents)
        assertEquals(92_000L, b.cashCents)
        assertEquals(0L, b.spentCents)
        assertEquals(80_000L, b.aPlanCents)
        assertEquals(8_000L, b.planCents)
        val oldFixed = repo.dashboard.value.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.PARTIAL, oldFixed.status)
        assertEquals(8_000L, oldFixed.paidCents)

        Thread.sleep(30)
        val startedAt = System.currentTimeMillis()
        val newCycleId = repo.startNewCycle(
            NewCycleOptions(days = 7, carryFixed = true, emergencyTopUpCents = 5_000, closeReason = "ROLLED_OVER", now = startedAt)
        )
        assertNotEquals(oldCycleId, newCycleId)
        val state = repo.dashboard.value
        val newCycle = state.cycle!!
        assertEquals(newCycleId, newCycle.id)
        assertEquals(today, newCycle.startEpochDay)
        assertEquals(today + 6, newCycle.endEpochDay)
        assertEquals(oldCycleId, newCycle.rolloverFromCycleId)
        assertEquals(BudgetCycleStatus.ACTIVE, newCycle.status)
        val oldCycle = state.cycles.first { it.id == oldCycleId }
        assertEquals(BudgetCycleStatus.CLOSED, oldCycle.status)
        assertEquals("ROLLED_OVER", oldCycle.closeReason)
        assertNotNull(oldCycle.closedAt)
        assertTrue(oldCycle.summaryJson.contains("cashCents"))
        // 旧固定记录保留为 CARRIED；新周期生成一条新的 PLANNED，计划额=未付 12000，并带 carriedFromId。
        val oldCost = state.fixedCosts.first { it.id == fixedId }
        assertEquals(FixedCostStatus.CARRIED, oldCost.status)
        val newCost = state.fixedCosts.first { it.cycleId == newCycleId && it.status == FixedCostStatus.PLANNED }
        assertEquals(12_000L, newCost.plannedCents)
        assertEquals(0L, newCost.paidCents)
        assertEquals(fixedId, newCost.carriedFromId)
        // 应急转入：总现金不变，应急金 +5000；新周期每天额度按最新余额/应急/固定/近期应还重算。
        assertEquals(5_000L, state.emergency!!.balanceAt(startedAt + 1_000L))
        b = budget()
        assertEquals(92_000L, b.cashCents)
        assertEquals(5_000L, b.emergencyCents)
        assertEquals(12_000L, b.reserveCents)
        assertEquals(0L, b.qBudgetCents)
        assertEquals(75_000L, b.aPlanCents)
        assertEquals(10_714L, b.planCents) // floor(75000/7)
        assertEquals(10_714L, b.remainingCents)
        assertEquals(0L, b.spentCents)
        // 新周期不沿用旧日计划/旧额度：新周期开始当天 0 消费，且不是旧计划 8000。
        assertNotEquals(8_000L, b.planCents)
        assertNotNull(b.plan)
        assertEquals(newCycleId, b.plan!!.cycleId)
        assertEquals(today, b.plan!!.epochDay)
    }

    @Test
    fun earlyRepaymentDefaultStaysWithinCoverageAndLeavesRemainderUnallocated() = runBlocking {
        val creditId = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = now)
        repo.recordCreditExpenseWithPlan(
            creditAccountId = creditId, principalCents = 3_000, feeCents = 0,
            totalPeriods = 10, firstDueEpochDay = today + 5, occurredAt = now, title = "A", now = now
        )
        repo.refresh(now)
        val cash = cashId()
        // 默认还款（不显式提前还未来）：只分配到逾期与近期还款范围；剩余进入“待分配”，不越界未来期次。
        repo.recordCreditRepayment(creditId, cash, 500, occurredAt = now, now = now, autoAllocate = true)
        val p = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(2_500L, p.debtCents)
        assertEquals(2_700L, p.obligationCents) // 未来期次 2700 仍在有效义务中
        assertEquals(200L, p.unallocatedCents) // 500 - 首期 300 = 200 待分配
        assertEquals(0L, p.qRawCents) // 近期范围首期 300 已还
        assertEquals(0L, p.deltaCents)
        assertEquals(300L, db.creditAllocationDao().getActive().filter { it.kind in setOf("BILL", "PERIOD") }.sumOf { it.amountCents })
        assertTrue(p.plans.single().periods.drop(1).all { it.paidCents == 0L })
        assertFalse(repo.dashboard.value.budget!!.recalcRequired)
    }
}
