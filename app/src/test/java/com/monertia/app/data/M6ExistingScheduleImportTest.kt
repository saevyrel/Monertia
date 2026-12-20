package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.credit.CreditEngine
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * M6.1 已有排期与截图导入的逐月匹配/冲突/原地校正/保留/撤销回归（合成旧账）：
 * - 现有相机 21×200.00 + 示例外套 6 期（1/22 到期，合计 4560.05）与京东 21 月排期一致 → 全部 MATCHED、零写入；
 * - 差异月可 KEEP（零写）或 CORRECT（原地改金额/到期日，保留 planId/期次 id/purchaseTxId/其他月份）；
 * - 校正不可安全执行（已还款/已并入账单/活动分配/手续费）→ 拒绝且不写库；
 * - 撤销按批次恢复旧值并清批次，不物理删除历史行；重复导入幂等。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6ExistingScheduleImportTest {
    private lateinit var context: Context
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day: LocalDate = LocalDate.of(2026, 12, 16)
    private var now: Long = 0L
    private var today: Long = 0L

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        today = day.toEpochDay()
        repo.m6SkipOnboarding(now - 60_000L)
        repo.setReferenceBudget(100_000, 10, now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun credit(): CreditEngineResult = repo.dashboard.value.credit!!
    private suspend fun product(id: Long) = credit().products.first { it.accountId == id }
    private suspend fun cashId(): Long = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
    private fun epoch(y: Int, m: Int, d: Int): Long = LocalDate.of(y, m, d).toEpochDay()

    /** 京东 21 个非零月份：2027-01=260.05；2027-02..06=260.00；2027-07..2028-09=200.00（12 月 0 不传行）。 */
    private fun jdRows(): List<ScheduleImportRow> {
        val rows = mutableListOf(ScheduleImportRow("2027-01", 26_005))
        for (m in 2..6) rows += ScheduleImportRow("2027-0$m", 26_000)
        var ym = YearMonth.of(2027, 7)
        val end = YearMonth.of(2028, 9)
        while (!ym.isAfter(end)) {
            rows += ScheduleImportRow("%04d-%02d".format(ym.year, ym.monthValue), 20_000)
            ym = ym.plusMonths(1)
        }
        return rows
    }

    private data class Baseline(
        val productId: Long,
        val cameraPlanId: Long,
        val coatPlanId: Long
    )

    /** 已有相机 21 期（200.00）+ 示例外套 6 期（60.05 + 5×60.00），均为 2027-01-22 起；合计 4,560.05。 */
    private suspend fun baseline(name: String = "白条"): Baseline {
        val pid = repo.addCreditProduct(name, CreditProductType.BAITIAO, debtCents = 456_005, now = now)
        val camera = repo.recordLegacyPlanDetailed(
            pid, "示例相机", totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        val coat = repo.recordLegacyPlanDetailed(
            pid, "示例外套", totalPeriods = 6, remainingPeriods = 6, totalDueCents = 36_005,
            firstDueEpochDay = epoch(2027, 1, 22), amounts = listOf(6_005, 6_000, 6_000, 6_000, 6_000, 6_000),
            now = now
        )
        repo.refresh(now)
        return Baseline(pid, camera, coat)
    }

    private suspend fun planIds(pid: Long): List<Long> = db.creditPlanDao().getByAccount(pid).map { it.id }.sorted()

    private suspend fun periodSnapshot(pid: Long): Map<Long, Pair<Long, Long>> =
        db.creditPlanDao().getByAccount(pid).flatMap { db.creditPeriodDao().getByPlan(it.id) }
            .associate { it.id to (it.totalDueCents to it.dueDate) }

    private fun dbCounts(): Triple<Int, Int, Int> = runBlocking {
        Triple(
            db.creditPlanDao().getAll().size,
            db.creditPeriodDao().getAll().size,
            db.auditDao().getRecent(1000).size
        )
    }

    // ------------------------------------------------------------------ 全部一致：零写入

    @Test
    fun existingCameraAndCoatMatchedAllMonthsIsZeroWriteThenRepeatIdempotent() = runBlocking {
        val b = baseline()
        val rows = jdRows()
        val p0 = product(b.productId)
        assertEquals(456_005, p0.debtCents)
        assertEquals(456_005, p0.obligationCents)
        assertEquals(0, p0.deltaCents)
        assertEquals(27, db.creditPeriodDao().getAll().size)
        val plansBefore = planIds(b.productId)
        val periodsBefore = periodSnapshot(b.productId)
        val countsBefore = dbCounts()
        val pvCountsBefore = dbCounts()

        // 预览：21 月全 MATCHED、零新增/零校正/无需写入、不冲突。
        val preview = repo.previewCreditScheduleImport(b.productId, 456_005, rows, "账单截图导入", 22, now = now)
        assertEquals(pvCountsBefore, dbCounts()) // 预览无副作用
        assertTrue(preview.allowed)
        assertFalse(preview.duplicate)
        assertFalse(preview.conflict)
        assertFalse(preview.blocked)
        assertEquals(21, preview.matchedMonths)
        assertEquals(0, preview.keptMonths)
        assertEquals(0, preview.correctedMonths)
        assertEquals(0, preview.newMonths)
        assertEquals(0, preview.diffMonths)
        assertEquals(0, preview.importMonths)
        assertTrue(preview.noWrite)
        assertFalse(preview.undoable)
        assertEquals(21, preview.monthMatches.size)
        assertTrue(preview.monthMatches.all { it.status == ScheduleMonthStatus.MATCHED })
        val jan = preview.monthMatches.first { it.periodKey == "2027-01" }
        assertEquals(2, jan.sourceCount)
        assertEquals(26_005, jan.existingTotalCents)
        assertEquals(listOf(epoch(2027, 1, 22)), jan.existingDueEpochDays)
        assertEquals(456_005, preview.debtBeforeCents)
        assertEquals(456_005, preview.debtAfterCents)
        assertEquals(456_005, preview.obligationBeforeCents)
        assertEquals(456_005, preview.obligationAfterCents)
        assertEquals(0, preview.deltaBeforeCents)
        assertEquals(0, preview.deltaAfterCents)

        // 导入：全 matched → 零写入（不建计划/不冲期初/不写 audit/batch meta）。
        val res = repo.importCreditSchedule(b.productId, 456_005, rows, "账单截图导入", 22, now = now)
        assertFalse(res.duplicate)
        assertFalse(res.conflict)
        assertEquals(0, res.importedMonths)
        assertEquals(21, res.matchedMonths)
        assertEquals(0, res.keptMonths)
        assertEquals(0, res.correctedMonths)
        assertEquals(0, res.newMonths)
        assertTrue(res.noWrite)
        assertFalse(res.undoable)
        assertNull(res.planId)
        assertNull(res.replacedPlanId)
        assertEquals(0, res.absorbedOpeningCents)
        assertEquals("已与现有账单/分期一致，无需写入", res.message)
        assertEquals(countsBefore, dbCounts())
        assertEquals(plansBefore, planIds(b.productId))
        assertEquals(periodsBefore, periodSnapshot(b.productId))
        val p = product(b.productId)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, db.transactionDao().getAll().size)
        assertNull(db.appMetaDao().get(M6_SCHEDULE_BATCH_PREFIX + b.productId))
        assertEquals(0, db.creditPlanDao().getByAccount(b.productId).count { it.note.contains("M6_AGGREGATE=1") })

        // 重复导入同一图：再次零写入、零新增，仍 matched。
        val again = repo.importCreditSchedule(b.productId, 456_005, rows, "账单截图导入", 22, now = now)
        assertEquals(0, again.importedMonths)
        assertEquals(21, again.matchedMonths)
        assertTrue(again.noWrite)
        assertFalse(again.conflict)
        assertFalse(again.duplicate)
        assertEquals(countsBefore, dbCounts())
        assertEquals(plansBefore, planIds(b.productId))
    }

    // ------------------------------------------------------------------ 差异月：KEEP 零写 / CORRECT 原地校正 / 撤销

    @Test
    fun diffMonthKeepWritesNothingAndCorrectUpdatesInPlaceThenUndoRestores() = runBlocking {
        val b = baseline()
        val rows = jdRows()
        // 合成“已有账单 1 月被多列 5.00”：示例外套首期 60.05 → 65.05（合计 1 月 265.05，总义务 4,565.05，Δ=-5.00）。
        val coatFirst = db.creditPeriodDao().getByPlan(b.coatPlanId).minBy { it.periodIndex }
        db.creditPeriodDao().update(coatFirst.copy(totalDueCents = 6_505))
        val coatPlanOld = db.creditPlanDao().getById(b.coatPlanId)!!
        db.creditPlanDao().update(coatPlanOld.copy(principalCents = 36_505, totalDueCents = 36_505))
        repo.refresh(now)
        var p = product(b.productId)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_505, p.obligationCents)
        assertEquals(-500, p.deltaCents)

        val plansBefore = planIds(b.productId)
        val periodsBefore = periodSnapshot(b.productId)
        val auditBefore = db.auditDao().getRecent(1000).size

        // 未选择 CORRECT（默认 KEEP）：只 1 月 DIFF，其余 20 月 MATCHED；预览/导入都零写入。
        val keepPreview = repo.previewCreditScheduleImport(b.productId, 456_005, rows, "账单截图导入", 22, now = now)
        assertTrue(keepPreview.allowed)
        assertFalse(keepPreview.conflict)
        assertTrue(keepPreview.noWrite)
        assertEquals(20, keepPreview.matchedMonths)
        assertEquals(1, keepPreview.keptMonths)
        assertEquals(0, keepPreview.correctedMonths)
        assertEquals(0, keepPreview.newMonths)
        assertEquals(1, keepPreview.diffMonths)
        val janKeep = keepPreview.monthMatches.first { it.periodKey == "2027-01" }
        assertEquals(ScheduleMonthStatus.DIFF, janKeep.status)
        assertTrue(janKeep.canCorrect)
        assertEquals(2, janKeep.sourceCount)
        assertEquals(26_505, janKeep.existingTotalCents)
        assertEquals(26_005, janKeep.importAmountCents)
        assertEquals(ScanDiffAction.KEEP, janKeep.action)
        assertEquals(auditBefore, db.auditDao().getRecent(1000).size)

        val keepRes = repo.importCreditSchedule(b.productId, 456_005, rows, "账单截图导入", 22, now = now)
        assertFalse(keepRes.conflict)
        assertFalse(keepRes.duplicate)
        assertTrue(keepRes.noWrite)
        assertEquals(20, keepRes.matchedMonths)
        assertEquals(1, keepRes.keptMonths)
        assertEquals(0, keepRes.correctedMonths)
        assertEquals(0, keepRes.importedMonths)
        assertNull(keepRes.planId)
        assertFalse(keepRes.undoable)
        assertEquals(auditBefore, db.auditDao().getRecent(1000).size)
        assertEquals(periodsBefore, periodSnapshot(b.productId))
        assertEquals(456_505, product(b.productId).obligationCents)

        // 选择 CORRECT：预览显示校正前后（1 月 265.05 → 260.05；总义务 4,565.05 → 4,560.05；Δ -5.00 → 0）。
        val correctActions = mapOf("2027-01" to ScanDiffAction.CORRECT)
        val pv = repo.previewCreditScheduleImport(b.productId, 456_005, rows, "账单截图导入", 22, diffActions = correctActions, now = now)
        assertTrue(pv.allowed)
        assertFalse(pv.conflict)
        assertFalse(pv.noWrite)
        assertTrue(pv.undoable)
        assertEquals(20, pv.matchedMonths)
        assertEquals(0, pv.keptMonths)
        assertEquals(1, pv.correctedMonths)
        assertEquals(0, pv.newMonths)
        assertEquals(1, pv.diffMonths)
        assertEquals(456_505, pv.obligationBeforeCents)
        assertEquals(456_005, pv.obligationAfterCents)
        assertEquals(456_005, pv.debtBeforeCents)
        assertEquals(456_005, pv.debtAfterCents)
        assertEquals(-500, pv.deltaBeforeCents)
        assertEquals(0, pv.deltaAfterCents)
        assertEquals(0, pv.newMonths)
        assertNull(pv.replacedPlanId)
        assertNull("仅校正不新建聚合行", pv.existingPlanId)
        val janPv = pv.monthMatches.first { it.periodKey == "2027-01" }
        assertEquals(ScanDiffAction.CORRECT, janPv.action)
        assertTrue(janPv.canCorrect)
        // 预览不写库。
        assertEquals(periodsBefore, periodSnapshot(b.productId))
        assertEquals(auditBefore, db.auditDao().getRecent(1000).size)
        assertNull(db.appMetaDao().get(M6_SCHEDULE_BATCH_PREFIX + b.productId))

        // 执行 CORRECT：1 月原地改为 260.05（相机 200.00 不变 + 示例外套 60.05），合计 4,560.05、Δ=0。
        val res = repo.importCreditSchedule(b.productId, 456_005, rows, "账单截图导入", 22, diffActions = correctActions, now = now)
        assertFalse(res.duplicate)
        assertFalse(res.conflict)
        assertFalse(res.noWrite)
        assertEquals(0, res.importedMonths)
        assertEquals(20, res.matchedMonths)
        assertEquals(0, res.keptMonths)
        assertEquals(1, res.correctedMonths)
        assertEquals(0, res.newMonths)
        assertNull("仅校正不建聚合行", res.planId)
        assertNull(res.replacedPlanId)
        assertEquals(0, res.absorbedOpeningCents)
        assertTrue(res.undoable)
        assertEquals("product:${b.productId}", res.undoToken)
        p = product(b.productId)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.overdueCents)
        // 1 月两来源：相机 200.00（未变）+ 示例外套 60.05（65.05 → 60.05）；到期日均为 1/22。
        val coatPeriodsAfter = db.creditPeriodDao().getByPlan(b.coatPlanId).sortedBy { it.periodIndex }
        assertEquals(listOf(6_005L, 6_000L, 6_000L, 6_000L, 6_000L, 6_000L), coatPeriodsAfter.map { it.totalDueCents })
        // 示例外套各期到期日按月不变（1/22..6/22）；1 月到期日为 2027-01-22。
        assertEquals(epoch(2027, 1, 22), coatPeriodsAfter.first().dueDate)
        assertEquals(
            listOf(1, 2, 3, 4, 5, 6).map { epoch(2027, it, 22) },
            coatPeriodsAfter.map { it.dueDate }
        )
        val camPeriodsAfter = db.creditPeriodDao().getByPlan(b.cameraPlanId).sortedBy { it.periodIndex }
        assertEquals(21, camPeriodsAfter.size)
        assertTrue(camPeriodsAfter.all { it.totalDueCents == 20_000L })
        assertEquals(epoch(2027, 1, 22), camPeriodsAfter.first().dueDate)
        assertEquals(epoch(2028, 9, 22), camPeriodsAfter.last().dueDate)
        // 计划/期次 id 保留；示例外套计划合计/本金同步回 39,899；无聚合行；无新消费/现金不变。
        assertEquals(plansBefore, planIds(b.productId))
        assertEquals(periodsBefore.keys.sorted(), periodSnapshot(b.productId).keys.sorted())
        val coatPlanAfter = db.creditPlanDao().getById(b.coatPlanId)!!
        assertEquals(36_005, coatPlanAfter.totalDueCents)
        assertEquals(36_005, coatPlanAfter.principalCents)
        assertEquals(2, db.creditPlanDao().getByAccount(b.productId).size)
        assertEquals(0, db.creditPlanDao().getByAccount(b.productId).count { it.note.contains("M6_AGGREGATE=1") })
        assertEquals(0, db.transactionDao().getAll().size)
        assertEquals(100_000, credit().totals.cashCents)
        assertEquals("补录明细仍在", 2, repo.installmentPlansOverview(b.productId, now).size)
        // 审计：逐项校正（示例外套首期 2 条：金额+到期日一条）与导入各留痕。
        val auditAfter = db.auditDao().getRecent(1000).size
        assertTrue(auditAfter > auditBefore)
        assertTrue(db.auditDao().getRecent(1000).any { it.detail.contains("correct 第 1 期（示例外套）") && it.detail.contains("6505->6005") })
        assertNotNull(db.appMetaDao().get(M6_SCHEDULE_BATCH_PREFIX + b.productId))

        // 重复导入同一图 + 同一选择：现在全 MATCHED → 零写入；仍保留可撤销（最近一次写入批次）。
        val repeat = repo.importCreditSchedule(b.productId, 456_005, rows, "账单截图导入", 22, diffActions = correctActions, now = now)
        assertEquals(21, repeat.matchedMonths)
        assertEquals(0, repeat.correctedMonths)
        assertEquals(0, repeat.keptMonths)
        assertTrue(repeat.noWrite)
        assertFalse(repeat.conflict)
        assertTrue("重复导入不清除可撤销批次", repeat.undoable)
        assertEquals("product:${b.productId}", repeat.undoToken)
        assertEquals(auditAfter, db.auditDao().getRecent(1000).size)
        assertEquals(456_005, product(b.productId).obligationCents)
        assertEquals(0, product(b.productId).deltaCents)

        // 撤销本次导入：恢复旧值（1 月回 265.05 / 合计 4,565.05），计划与期次 id 保留、无残留聚合行。
        val undone = repo.undoImportedSchedule(productId = b.productId, now = now)
        assertTrue(undone.undone)
        assertEquals(b.productId, undone.productId)
        assertNull(undone.planId)
        assertEquals(1, undone.correctedRestored)
        assertEquals(0, undone.restoredOpeningCents)
        assertTrue(undone.message.contains("恢复 1 处校正"))
        val coatRestored = db.creditPeriodDao().getByPlan(b.coatPlanId).sortedBy { it.periodIndex }
        assertEquals(6_505, coatRestored.first().totalDueCents)
        assertEquals(epoch(2027, 1, 22), coatRestored.first().dueDate)
        val coatPlanRestored = db.creditPlanDao().getById(b.coatPlanId)!!
        assertEquals(36_505, coatPlanRestored.totalDueCents)
        assertEquals(36_505, coatPlanRestored.principalCents)
        p = product(b.productId)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_505, p.obligationCents)
        assertEquals("恢复导入前状态（当时 1 月多列 5.00）", -500, p.deltaCents)
        assertEquals(plansBefore, planIds(b.productId))
        assertEquals(periodsBefore.keys.sorted(), periodSnapshot(b.productId).keys.sorted())
        assertEquals(2, db.creditPlanDao().getByAccount(b.productId).size)
        assertEquals(0, db.creditPlanDao().getByAccount(b.productId).count { it.note.contains("M6_AGGREGATE=1") })
        assertEquals(0, db.transactionDao().getAll().size)
        assertEquals(100_000, credit().totals.cashCents)
        // 批次已清除：再次撤销报错，不产生副作用。
        assertEquals("", db.appMetaDao().get(M6_SCHEDULE_BATCH_PREFIX + b.productId))
        val auditBeforeSecondUndo = db.auditDao().getRecent(1000).size
        try {
            repo.undoImportedSchedule(productId = b.productId, now = now)
            fail("无可撤销批次时应报错")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("没有可撤销的导入记录"))
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("没有可撤销的导入记录"))
        }
        assertEquals(auditBeforeSecondUndo, db.auditDao().getRecent(1000).size)
        assertEquals(456_505, product(b.productId).obligationCents)
    }

    // ------------------------------------------------------------------ 不可校正：拒绝 CORRECT 且不写库

    @Test
    fun uncorrectableSourcesRejectCorrectWithoutWriting() = runBlocking {
        // (a) 期次已有还款：示例外套首期还 10.00 → 1 月未还合计 250.05 ≠ 260.05 → DIFF 且不可校正。
        val b = baseline()
        val rows = jdRows()
        val coatJan = db.creditPeriodDao().getByPlan(b.coatPlanId).minBy { it.periodIndex }
        repo.recordCreditRepayment(
            creditAccountId = b.productId, cashAccountId = cashId(), amountCents = 1_000,
            occurredAt = now, autoAllocate = false,
            allocations = listOf(
                RepaymentAllocationRequest(
                    periodId = coatJan.id, kind = RepaymentAllocationKind.PERIOD, amountCents = 1_000
                )
            ),
            now = now
        )
        val plansBefore = planIds(b.productId)
        val periodsBefore = periodSnapshot(b.productId)
        val auditBefore = db.auditDao().getRecent(1000).size
        val pv = repo.previewCreditScheduleImport(
            b.productId, 456_005, rows, "账单截图导入", 22,
            diffActions = mapOf("2027-01" to ScanDiffAction.CORRECT), now = now
        )
        assertFalse(pv.allowed)
        assertTrue(pv.blocked)
        assertTrue(pv.conflict)
        assertTrue(pv.conflictReason!!.contains("无法按导入校正 2027-01"))
        val jan = pv.monthMatches.first { it.periodKey == "2027-01" }
        assertEquals(ScheduleMonthStatus.DIFF, jan.status)
        assertFalse(jan.canCorrect)
        assertTrue(jan.cannotCorrectReason!!.contains("该期已有还款"))
        assertEquals(25_005, jan.existingTotalCents)
        assertEquals(periodsBefore, periodSnapshot(b.productId))
        assertEquals(auditBefore, db.auditDao().getRecent(1000).size)

        val res = repo.importCreditSchedule(
            b.productId, 456_005, rows, "账单截图导入", 22,
            diffActions = mapOf("2027-01" to ScanDiffAction.CORRECT), now = now
        )
        assertTrue(res.conflict)
        assertFalse(res.duplicate)
        assertTrue(res.noWrite)
        assertEquals(0, res.importedMonths)
        assertEquals(0, res.correctedMonths)
        assertNull(res.planId)
        assertTrue(res.conflictReason!!.contains("无法按导入校正 2027-01"))
        assertEquals(plansBefore, planIds(b.productId))
        assertEquals(periodsBefore, periodSnapshot(b.productId))
        assertEquals(auditBefore, db.auditDao().getRecent(1000).size)
        assertEquals(1_000, db.creditPeriodDao().getById(coatJan.id)!!.paidCents)
        // 已还 10.00：债务/义务相应变为 4,550.05；CORRECT 被拒后不再变化（不重复校正/不新增义务）。
        assertEquals(455_005, product(b.productId).debtCents)
        assertEquals(455_005, product(b.productId).obligationCents)
        assertEquals(0, product(b.productId).deltaCents)
        assertEquals("按当前选择（未校正）不写库", auditBefore, db.auditDao().getRecent(1000).size)

        // (b) 账单已有还款（已并入账单后还 10.00）：1 月来源含已还账单 → canCorrect=false；CORRECT 被拒。
        val b2 = baseline("白条B")
        val coatJan2 = db.creditPeriodDao().getByPlan(b2.coatPlanId).minBy { it.periodIndex }
        val billId = repo.createBill(
            creditAccountId = b2.productId, dueDate = epoch(2027, 1, 22),
            linkPeriodIds = listOf(coatJan2.id), now = now
        )
        repo.recordCreditRepayment(
            creditAccountId = b2.productId, cashAccountId = cashId(), amountCents = 1_000,
            occurredAt = now, autoAllocate = false,
            allocations = listOf(
                RepaymentAllocationRequest(
                    billId = billId, kind = RepaymentAllocationKind.BILL, amountCents = 1_000
                )
            ),
            now = now
        )
        // 1 月来源：相机 200.00（期次）+ 已还 10 的账单（未还 50.05）；合计 250.05 → DIFF 且不可校正。
        val pv2 = repo.previewCreditScheduleImport(
            b2.productId, 456_005, rows, "账单截图导入", 22,
            diffActions = mapOf("2027-01" to ScanDiffAction.CORRECT), now = now
        )
        assertFalse(pv2.allowed)
        val jan2 = pv2.monthMatches.first { it.periodKey == "2027-01" }
        assertFalse(jan2.canCorrect)
        assertTrue(jan2.cannotCorrectReason!!.contains("该账单已有还款"))
        val auditB2 = db.auditDao().getRecent(1000).size
        val res2 = repo.importCreditSchedule(
            b2.productId, 456_005, rows, "账单截图导入", 22,
            diffActions = mapOf("2027-01" to ScanDiffAction.CORRECT), now = now
        )
        assertTrue(res2.conflict)
        assertEquals(0, res2.correctedMonths)
        assertEquals(auditB2, db.auditDao().getRecent(1000).size)
        assertEquals(1_000, db.creditBillDao().getById(billId)!!.paidCents)
        assertEquals(6_005 - 1_000, db.creditBillDao().getById(billId)!!.billAmountCents - db.creditBillDao().getById(billId)!!.paidCents)
        assertEquals(6_005, db.creditBillDao().getById(billId)!!.billAmountCents)

        // (c) 计划有手续费链接：相机计划手续费 10.00 加在末期（2028-09）→ 该月 DIFF 且不可校正；CORRECT 被拒、不写库。
        val b3 = baseline("白条C")
        repo.addPlanFeeTransaction(b3.cameraPlanId, 1_000, occurredAt = now, now = now)
        val pv3 = repo.previewCreditScheduleImport(
            b3.productId, 456_005, rows, "账单截图导入", 22,
            diffActions = mapOf("2028-09" to ScanDiffAction.CORRECT), now = now
        )
        assertFalse(pv3.allowed)
        val sep = pv3.monthMatches.first { it.periodKey == "2028-09" }
        assertEquals(ScheduleMonthStatus.DIFF, sep.status)
        assertFalse(sep.canCorrect)
        assertTrue(sep.cannotCorrectReason!!.contains("手续费链接"))
        val auditB3 = db.auditDao().getRecent(1000).size
        val res3 = repo.importCreditSchedule(
            b3.productId, 456_005, rows, "账单截图导入", 22,
            diffActions = mapOf("2028-09" to ScanDiffAction.CORRECT), now = now
        )
        assertTrue(res3.conflict)
        assertEquals(0, res3.correctedMonths)
        assertEquals(auditB3, db.auditDao().getRecent(1000).size)
        assertEquals(20_000 + 1_000, db.creditPeriodDao().getByPlan(b3.cameraPlanId).maxBy { it.periodIndex }.totalDueCents)
    }

    // ------------------------------------------------------------------ 含 purchaseTxId 的计划：校正保留关联与期次 id

    @Test
    fun purchaseLinkedPlanCorrectionKeepsPurchaseTxPeriodIdsAndHistory() = runBlocking {
        // 旧账：初始欠款 4,200.00 已含相机 21 期；示例外套 360.05 是后来“新购分期”误录（purchaseTxId 计划，6 期）。
        // 债务 = 4,200.00 + 360.05 = 4,560.05；计划合计 = 4,560.05；Δ=0。
        // 新购分期末期尾差：60.00×5 + 60.05 → 1 月 = 200.00+60.00=260.00（比账单少 0.05）、6 月 = 200.00+60.05=260.05（多 0.05）。
        val pid = repo.addCreditProduct("白条", CreditProductType.BAITIAO, debtCents = 420_000, now = now)
        val camera = repo.recordLegacyPlanDetailed(
            pid, "示例相机", totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        val coatTx = repo.recordCreditExpenseWithPlan(
            creditAccountId = pid, principalCents = 36_005, feeCents = 0, totalPeriods = 6,
            firstDueEpochDay = epoch(2027, 1, 22), occurredAt = now, title = "示例外套", now = now
        )
        val coatPlanId = db.creditPlanDao().getByPurchaseTx(coatTx)!!.id
        repo.refresh(now)
        var p = product(pid)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        val coatPeriodsBefore = db.creditPeriodDao().getByPlan(coatPlanId).sortedBy { it.periodIndex }
        assertEquals(listOf(6_000L, 6_000L, 6_000L, 6_000L, 6_000L, 6_005L), coatPeriodsBefore.map { it.totalDueCents })
        val coatPeriodIds = coatPeriodsBefore.map { it.id }
        val plansBefore = planIds(pid)
        val rows = jdRows()

        // 预览：1 月与 6 月两个 DIFF，其余 19 月 MATCHED；两处均 canCorrect；合计变化 0（一增一减）。
        val actions = mapOf("2027-01" to ScanDiffAction.CORRECT, "2027-06" to ScanDiffAction.CORRECT)
        val pv = repo.previewCreditScheduleImport(pid, 456_005, rows, "账单截图导入", 22, diffActions = actions, now = now)
        assertTrue(pv.allowed)
        assertFalse(pv.conflict)
        assertEquals(19, pv.matchedMonths)
        assertEquals(2, pv.correctedMonths)
        assertEquals(2, pv.diffMonths)
        assertEquals(0, pv.newMonths)
        assertEquals(456_005, pv.obligationBeforeCents)
        assertEquals(456_005, pv.obligationAfterCents)
        assertEquals(0, pv.deltaAfterCents)
        assertTrue(pv.monthMatches.first { it.periodKey == "2027-01" }.canCorrect)
        assertTrue(pv.monthMatches.first { it.periodKey == "2027-06" }.canCorrect)

        // 执行校正：1 月 260.00→260.05（示例外套首期 60.00→60.05）；6 月 260.05→260.00（示例外套末期 60.05→60.00）。
        val res = repo.importCreditSchedule(pid, 456_005, rows, "账单截图导入", 22, diffActions = actions, now = now)
        assertFalse(res.conflict)
        assertEquals(2, res.correctedMonths)
        assertEquals(19, res.matchedMonths)
        assertEquals(0, res.importedMonths)
        assertTrue(res.undoable)
        p = product(pid)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        // purchaseTxId / planId / 期次 id 全部保留；主消费仍 POSTED、未撤销；计划合计不变。
        val coatPlanAfter = db.creditPlanDao().getById(coatPlanId)!!
        assertEquals(coatTx, coatPlanAfter.purchaseTxId)
        assertEquals(InstallmentPlanStatus.ACTIVE.name, coatPlanAfter.status)
        assertEquals(36_005, coatPlanAfter.totalDueCents)
        assertEquals(36_005, coatPlanAfter.principalCents)
        assertEquals(coatPeriodIds, db.creditPeriodDao().getByPlan(coatPlanId).sortedBy { it.periodIndex }.map { it.id })
        assertEquals(
            listOf(6_005L, 6_000L, 6_000L, 6_000L, 6_000L, 6_000L),
            db.creditPeriodDao().getByPlan(coatPlanId).sortedBy { it.periodIndex }.map { it.totalDueCents }
        )
        val coatAfter = db.creditPeriodDao().getByPlan(coatPlanId).sortedBy { it.periodIndex }
        assertEquals(epoch(2027, 1, 22), coatAfter.first().dueDate)
        assertEquals(epoch(2027, 6, 22), coatAfter.last().dueDate)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(coatTx)!!.status)
        assertEquals(0, db.transactionRevisionDao().forTx(coatTx).size)
        // 相机计划与期次未受影响；1 月合计 260.05、6 月 260.00；无聚合行；只有一笔消费（未新增消费/未改现金）。
        val camAfter = db.creditPeriodDao().getByPlan(camera).sortedBy { it.periodIndex }
        assertTrue(camAfter.all { it.totalDueCents == 20_000L })
        assertEquals(plansBefore, planIds(pid))
        assertEquals(2, db.creditPlanDao().getByAccount(pid).size)
        assertEquals(0, db.creditPlanDao().getByAccount(pid).count { it.note.contains("M6_AGGREGATE=1") })
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(100_000, credit().totals.cashCents)
        assertEquals(26_005, p.periods.filter { it.period.dueDate == epoch(2027, 1, 22) }.sumOf { it.outstandingCents })
        assertEquals(26_000, p.periods.filter { it.period.dueDate == epoch(2027, 6, 22) }.sumOf { it.outstandingCents })

        // 重复同图：全 MATCHED 零写；撤销恢复旧值且 purchaseTxId/期次 id 仍保留（恢复导入前状态：1 月 260.00 / 6 月 260.05）。
        val repeat = repo.importCreditSchedule(pid, 456_005, rows, "账单截图导入", 22, diffActions = actions, now = now)
        assertTrue(repeat.noWrite)
        assertEquals(21, repeat.matchedMonths)
        val undone = repo.undoImportedSchedule(productId = pid, now = now)
        assertTrue(undone.undone)
        assertEquals(2, undone.correctedRestored)
        val coatRestored = db.creditPeriodDao().getByPlan(coatPlanId).sortedBy { it.periodIndex }
        assertEquals(listOf(6_000L, 6_000L, 6_000L, 6_000L, 6_000L, 6_005L), coatRestored.map { it.totalDueCents })
        assertEquals(coatPeriodIds, coatRestored.map { it.id })
        assertEquals(coatTx, db.creditPlanDao().getById(coatPlanId)!!.purchaseTxId)
        assertEquals(36_005, db.creditPlanDao().getById(coatPlanId)!!.totalDueCents)
        assertEquals(36_005, db.creditPlanDao().getById(coatPlanId)!!.principalCents)
        p = product(pid)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(26_000, p.periods.filter { it.period.dueDate == epoch(2027, 1, 22) }.sumOf { it.outstandingCents })
        assertEquals(26_005, p.periods.filter { it.period.dueDate == epoch(2027, 6, 22) }.sumOf { it.outstandingCents })
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(coatTx)!!.status)
        assertEquals(plansBefore, planIds(pid))
    }
}
