package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.CreditInstallmentPeriodEntity
import com.monertia.app.data.db.CreditInstallmentPlanEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.CreditRepaymentRule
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
import java.time.ZoneId

private data class TMonthRowC(val periodKey: String, val dueEpochDay: Long, val amountCents: Long)

/**
 * M6 历史分期逾期修复（历史未知不判逾期）+ 三类纠错（取消分期保留消费 / 记重了撤销整笔 / 改为已有欠款明细）
 * + 补录安全纠正 + 关联拒绝项 + 幂等/预览只读。合成旧账基线：观察日 2026-12-16。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6CreditCorrectionOpsTest {
    private lateinit var context: Context
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day: LocalDate = LocalDate.of(2026, 12, 16)
    private var now: Long = 0L
    private var today: Long = 0L

    private data class OldBaseline(val productId: Long, val cameraPlanId: Long, val coatPlanId: Long, val coatTxId: Long)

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

    /**
     * 合成旧账基线（旧版数据形态）：
     * - 白条 initial debt 4,560.05；
     * - 旧相机计划：legacy、空 note、24 期、总额 4,800（多列 239.95），2026-10-22 起，创建日 2026-12-16（startEpochDay）；
     * - 误录示例外套：新购分期 360.05（EXPENSE_CREDIT + purchaseTxId 计划，2027-01-22 起 6 期）。
     * → D=4,920.10，O=5,160.05，U=0，Δ=-239.95；10/22、11/22 历史待核不判逾期，12/22 为确认到期。
     */
    private suspend fun oldBaseline(name: String = "白条"): OldBaseline {
        val pid = repo.addCreditProduct(name, CreditProductType.BAITIAO, debtCents = 456_005, now = now)
        val cameraPlanId = db.creditPlanDao().insert(
            CreditInstallmentPlanEntity(
                creditAccountId = pid, purchaseTxId = null, title = "示例相机",
                principalCents = 480_000, feeTotalCents = 0, prepaidAppliedCents = 0,
                totalDueCents = 480_000, totalPeriods = 24,
                startEpochDay = today, legacy = true,
                status = InstallmentPlanStatus.ACTIVE.name, note = "",
                createdAt = now - 10_000L, updatedAt = now - 10_000L
            )
        )
        val dueDates = com.monertia.core.credit.MonthlyCreditSchedule.monthlyDueDates(epoch(2026, 10, 22), 24)
        val amounts = testSplitEven(480_000, 24)
        db.creditPeriodDao().insertAll(
            amounts.mapIndexed { index, amount ->
                CreditInstallmentPeriodEntity(
                    planId = cameraPlanId, creditAccountId = pid, periodIndex = index + 1,
                    dueDate = dueDates[index], totalDueCents = amount, paidCents = 0,
                    status = InstallmentPeriodStatus.PENDING.name,
                    createdAt = now - 10_000L, updatedAt = now - 10_000L
                )
            }
        )
        val coatTxId = repo.recordCreditExpenseWithPlan(
            creditAccountId = pid, principalCents = 36_005, feeCents = 0,
            totalPeriods = 6, firstDueEpochDay = epoch(2027, 1, 22),
            occurredAt = now, title = "示例外套", now = now
        )
        val coatPlanId = db.creditPlanDao().getByPurchaseTx(coatTxId)!!.id
        repo.refresh(now)
        return OldBaseline(pid, cameraPlanId, coatPlanId, coatTxId)
    }

    private suspend fun revisionKinds(txId: Long): List<String> =
        db.transactionRevisionDao().forTx(txId).map { it.kind }

    private fun testSplitEven(total: Long, count: Int): List<Long> {
        val base = total / count
        val rem = total % count
        return List(count) { i -> base + if (i == count - 1) rem else 0L }
    }

    private fun monthlyRows(p: CreditProductState): List<TMonthRowC> {
        val rows = mutableListOf<Pair<Long, Long>>()
        for (b in p.bills) {
            if (b.bill.status == CreditBillStatus.VOIDED || b.outstandingCents <= 0L) continue
            rows += b.bill.dueDate to b.outstandingCents
        }
        for (pe in p.periods) {
            if (pe.includedInBill || pe.outstandingCents <= 0L || pe.needsReview) continue
            rows += pe.period.dueDate to pe.outstandingCents
        }
        return rows.groupBy { it.first }.toSortedMap().map { (due, list) ->
            TMonthRowC(com.monertia.core.credit.MonthlyCreditSchedule.periodKey(due), due, list.sumOf { it.second })
        }
    }

    // ------------------------------------------------------------------ 历史逾期修复

    @Test
    fun oldLegacyPlanHistoryUnknownIsNotOverdueOrCurrentDue() = runBlocking {
        val base = oldBaseline()
        val p = product(base.productId)
        val c = credit()
        assertEquals(492_010, p.debtCents)
        assertEquals(516_005, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(-23_995, p.deltaCents)
        // 历史未知（10/22、11/22）不判逾期、不进入近期应还窗口；只有 12/22 明确到期（尚未到期）在窗口内。
        assertEquals(0, p.overdueCents)
        assertEquals(0, c.totals.overdueCents)
        assertEquals(20_000, p.qRawCents)

        val camera = p.plans.first { it.plan.id == base.cameraPlanId }
        assertTrue(camera.needsReview)
        assertEquals(0, camera.historicalPeriods) // 旧数据无 past 备注；待核期次在 periods 里
        assertEquals(480_000, camera.outstandingCents)
        val reviewPeriods = camera.periods.filter { it.needsReview }
        assertEquals(2, reviewPeriods.size)
        assertEquals(listOf(epoch(2026, 10, 22), epoch(2026, 11, 22)), reviewPeriods.map { it.period.dueDate })
        assertTrue(reviewPeriods.all { !it.overdue && !it.inWindow })
        assertEquals(40_000, reviewPeriods.sumOf { it.outstandingCents })
        assertEquals(listOf(epoch(2026, 12, 22)), camera.periods.filter { it.inWindow }.map { it.period.dueDate })
        assertTrue(camera.periods.none { it.overdue })
        // 历史期次仍计入计划未还合计（Δ 守恒）。
        assertEquals(480_000, camera.periods.sumOf { it.outstandingCents })

        // 未纠正前：12 月仍有 12/22 这期（200.00）；1 月 22 日起为 2027 年各期。
        val ov = repo.monthlyCreditOverview(base.productId, now)!!
        assertEquals(0, ov.currentDueCents)
        assertEquals(epoch(2026, 12, 22), ov.nextDueEpochDay)
        assertEquals(20_000, ov.nextDueCents)

        val overviews = repo.installmentPlansOverview(base.productId, now).associateBy { it.planId }
        val cam = overviews[base.cameraPlanId]!!
        assertEquals(24, cam.originalPeriods)
        assertEquals(22, cam.remainingPeriods) // 24 期 - 2 期历史待核
        assertEquals(2, cam.historicalPeriods)
        assertTrue(cam.needsReview)
        assertEquals(epoch(2026, 12, 22), cam.nextDueEpochDay)
        assertEquals(20_000, cam.nextDueCents)

        // 纠错页候选：列出活动计划；旧相机标记历史待核，示例外套可三选一。
        val candidates = repo.creditFixCandidates(base.productId, now).associateBy { it.key }
        assertTrue(candidates["plan:${base.cameraPlanId}"]!!.needsReview)
        assertEquals(
            listOf(CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY),
            candidates["plan:${base.cameraPlanId}"]!!.suggestedActions
        )
        assertEquals(
            listOf(
                CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE,
                CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
                CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY
            ),
            candidates["plan:${base.coatPlanId}"]!!.suggestedActions
        )

        // 旧账核对：历史分期待核 + 待核差额（均为 informational，不自动撤回）。
        val findings = repo.legacyReview(context, productId = base.productId, createBackup = false, now = now).findings
        val history = findings.single { it.kind == LegacyFindingKind.LEGACY_PLAN_HISTORY }
        assertEquals(base.cameraPlanId, history.planId)
        assertEquals(40_000, history.amountCents)
        assertFalse(history.retractable)
        assertTrue(history.keepable)
        val deltaFinding = findings.single { it.kind == LegacyFindingKind.UNEXPLAINED_DELTA }
        assertEquals(-23_995, deltaFinding.amountCents)
        assertFalse(deltaFinding.retractable)
        assertFalse(deltaFinding.keepable)
    }

    // ------------------------------------------------------------------ 纠错预览 / 幂等 / 关联拒绝

    @Test
    fun previewIsReadOnlyReverseIsAtomicIdempotentAndRecordsRevision() = runBlocking {
        val base = oldBaseline()
        val auditBefore = db.auditDao().getRecent(500).size
        val planCountBefore = db.creditPlanDao().getAll().size
        val periodCountBefore = db.creditPeriodDao().getAll().size
        val txBefore = db.transactionDao().getById(base.coatTxId)!!
        val cashBefore = credit().totals.cashCents

        // 预览 REVERSE：只读，不写计划/期次/审计/修订/交易状态。
        val pvReverse = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertTrue(pvReverse.allowed)
        assertTrue(pvReverse.blockers.isEmpty())
        assertFalse(pvReverse.alreadyApplied)
        assertEquals(base.coatPlanId, pvReverse.planId)
        assertEquals(base.coatTxId, pvReverse.purchaseTxId)
        assertEquals(492_010, pvReverse.debtBeforeCents)
        assertEquals(456_005, pvReverse.debtAfterCents)
        assertEquals(-36_005, pvReverse.debtDeltaCents)
        assertEquals(0, pvReverse.unbilledBeforeCents)
        assertEquals(0, pvReverse.unbilledAfterCents)
        assertEquals(516_005, pvReverse.obligationBeforeCents)
        assertEquals(480_000, pvReverse.obligationAfterCents)
        assertEquals(20_000, pvReverse.currentDueBeforeCents)
        assertEquals(20_000, pvReverse.currentDueAfterCents)
        assertEquals(cashBefore, pvReverse.cashBeforeCents)
        assertEquals(cashBefore, pvReverse.cashAfterCents)
        assertEquals(0, pvReverse.cashDeltaCents)
        assertEquals(-23_995, pvReverse.deltaBeforeCents)
        assertEquals(-23_995, pvReverse.deltaAfterCents)
        assertEquals(0, pvReverse.openingBeforeCents)
        assertEquals(0, pvReverse.openingAfterCents)
        assertEquals(base.coatPlanId, pvReverse.resultPlanId)
        assertEquals(planCountBefore, db.creditPlanDao().getAll().size)
        assertEquals(periodCountBefore, db.creditPeriodDao().getAll().size)
        assertEquals(auditBefore, db.auditDao().getRecent(500).size)
        assertTrue(db.transactionRevisionDao().forTx(base.coatTxId).isEmpty())
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(base.coatTxId)!!.status)
        assertEquals(InstallmentPlanStatus.ACTIVE.name, db.creditPlanDao().getById(base.coatPlanId)!!.status)

        // 预览“取消分期保留消费”：欠款不变、消费退回未出账、义务减少。
        val pvVoid = repo.previewCreditCorrection(
            CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertTrue(pvVoid.allowed)
        assertEquals(492_010, pvVoid.debtBeforeCents)
        assertEquals(492_010, pvVoid.debtAfterCents)
        assertEquals(0, pvVoid.debtDeltaCents)
        assertEquals(0, pvVoid.unbilledBeforeCents)
        assertEquals(36_005, pvVoid.unbilledAfterCents)
        assertEquals(480_000, pvVoid.obligationAfterCents)
        assertEquals(cashBefore, pvVoid.cashAfterCents)
        assertEquals(-23_995, pvVoid.deltaAfterCents)

        // 预览“改为已有欠款明细”：此时 Δ=-239.95，没有可吸收空间 → 拒绝并说明原因，不写库。
        val pvConvertBlocked = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = base.coatPlanId, now = now
        )
        assertFalse(pvConvertBlocked.allowed)
        assertTrue(pvConvertBlocked.blockers.single().contains("无法被现有账单/计划解释"))
        assertEquals(pvConvertBlocked.debtBeforeCents, pvConvertBlocked.debtAfterCents)
        assertEquals(planCountBefore, db.creditPlanDao().getAll().size)
        assertEquals(periodCountBefore, db.creditPeriodDao().getAll().size)
        assertEquals(auditBefore, db.auditDao().getRecent(500).size)
        try {
            repo.applyCreditCorrection(
                CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = base.coatPlanId, now = now
            )
            fail("应拒绝改为已有欠款明细")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("无法被现有账单/计划解释"))
        }
        assertEquals(InstallmentPlanStatus.ACTIVE.name, db.creditPlanDao().getById(base.coatPlanId)!!.status)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(base.coatTxId)!!.status)

        // 执行 REVERSE（记重了，撤销整笔）。
        val result = repo.applyCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = base.coatPlanId,
            reason = "记重了", now = now
        )
        assertFalse(result.alreadyApplied)
        assertEquals(base.coatTxId, result.reversedPurchaseTxId)
        assertEquals(base.coatPlanId, result.planId)
        val after = result.after
        assertTrue(after.allowed)
        assertEquals(492_010, after.debtBeforeCents)
        assertEquals(456_005, after.debtAfterCents)
        assertEquals(456_005, product(base.productId).debtCents)
        assertEquals(480_000, product(base.productId).obligationCents)
        assertEquals(0, product(base.productId).unbilledCents)
        assertEquals(-23_995, product(base.productId).deltaCents)
        assertEquals(0, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name && it.status == TxStatus.POSTED.name })
        // 现金不变、仅撤销消费（无新交易/无退款）。
        assertEquals(cashBefore, credit().totals.cashCents)
        assertEquals(1, db.transactionDao().getAll().size)

        val coatPlan = db.creditPlanDao().getById(base.coatPlanId)!!
        assertEquals(InstallmentPlanStatus.VOIDED.name, coatPlan.status)
        assertNull(coatPlan.purchaseTxId)
        assertTrue(coatPlan.note.contains("M6_FIX=REVERSE_PLAN_AND_PURCHASE"))
        assertTrue(coatPlan.note.contains("origTx=${base.coatTxId}"))
        assertTrue(db.creditPeriodDao().getByPlan(base.coatPlanId).all { it.status == InstallmentPeriodStatus.VOIDED.name })
        val txAfter = db.transactionDao().getById(base.coatTxId)!!
        assertEquals(TxStatus.REVERSED.name, txAfter.status)
        assertNotNull(txAfter.reversedAt)
        assertEquals(1, txAfter.revisionCount)
        assertEquals(listOf("REVERSE_DUPLICATE_PURCHASE"), revisionKinds(base.coatTxId))
        val rev = db.transactionRevisionDao().forTx(base.coatTxId).single()
        assertEquals(1, rev.seq)
        assertEquals("记重了", rev.reason)
        assertEquals(auditBefore + 1, db.auditDao().getRecent(500).size)
        assertTrue(db.auditDao().getRecent(500).any { it.detail.contains("M6_FIX=REVERSE_PLAN_AND_PURCHASE") })

        // 幂等：重复预览/执行同一动作 → alreadyApplied=true，零变更、零新审计/修订。
        val auditAfterApply = db.auditDao().getRecent(500).size
        val pvAgain = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertTrue(pvAgain.allowed)
        assertTrue(pvAgain.alreadyApplied)
        assertEquals(456_005, pvAgain.debtBeforeCents)
        assertEquals(456_005, pvAgain.debtAfterCents)
        assertEquals(0, pvAgain.debtDeltaCents)
        assertEquals(0, pvAgain.deltaDeltaCents)
        val again = repo.applyCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertTrue(again.alreadyApplied)
        assertNull(again.reversedPurchaseTxId)
        assertEquals(456_005, again.after.debtAfterCents)
        assertEquals(auditAfterApply, db.auditDao().getRecent(500).size)
        assertEquals(1, db.transactionRevisionDao().forTx(base.coatTxId).size)
        assertEquals(456_005, product(base.productId).debtCents)

        // 已按其他动作处理的计划不能再走另一动作。
        val pvOther = repo.previewCreditCorrection(
            CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertFalse(pvOther.allowed)
        assertTrue(pvOther.blockers.single().contains("已作废"))
        try {
            repo.applyCreditCorrection(
                CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = base.coatPlanId, now = now
            )
            fail("已作废计划不能取消分期")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已作废"))
        }
        assertEquals(auditAfterApply, db.auditDao().getRecent(500).size)
    }

    @Test
    fun voidPlanKeepPurchaseReturnsConsumptionToUnbilledAndLeavesLingeringFinding() = runBlocking {
        val base = oldBaseline()
        val auditBefore = db.auditDao().getRecent(500).size
        val cashBefore = credit().totals.cashCents

        val result = repo.applyCreditCorrection(
            CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = base.coatPlanId,
            reason = "取消分期保留消费", now = now
        )
        assertFalse(result.alreadyApplied)
        assertNull(result.reversedPurchaseTxId)
        val after = result.after
        assertTrue(after.allowed)
        assertEquals(492_010, after.debtBeforeCents)
        assertEquals(492_010, after.debtAfterCents)
        assertEquals(0, after.debtDeltaCents)
        assertEquals(36_005, after.unbilledAfterCents)
        assertEquals(480_000, after.obligationAfterCents)
        assertEquals(cashBefore, after.cashAfterCents)
        assertEquals(-23_995, after.deltaAfterCents)

        val p = product(base.productId)
        assertEquals(492_010, p.debtCents)
        assertEquals(480_000, p.obligationCents) // 相机 480000 仍在
        assertEquals(36_005, p.unbilledCents)
        assertEquals(0, p.overdueCents) // 历史待核仍不逾期
        val coatPlan = db.creditPlanDao().getById(base.coatPlanId)!!
        assertEquals(InstallmentPlanStatus.VOIDED.name, coatPlan.status)
        assertTrue(coatPlan.note.contains("M6_FIX=VOID_PLAN_KEEP_PURCHASE"))
        assertTrue(coatPlan.note.contains("origTx=${base.coatTxId}"))
        // 消费保留（POSTED、未出账），不产生退款/撤销交易。
        val tx = db.transactionDao().getById(base.coatTxId)!!
        assertEquals(TxStatus.POSTED.name, tx.status)
        assertEquals(0, tx.revisionCount)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(6, db.creditPeriodDao().getByPlan(base.coatPlanId).count { it.status == InstallmentPeriodStatus.VOIDED.name })
        assertEquals(auditBefore + 1, db.auditDao().getRecent(500).size)

        // 旧账核对：已作废计划仍遗留消费（按 origTx 精确定位）→ 可逐项撤回。
        val findings = repo.legacyReview(context, productId = base.productId, createBackup = false, now = now).findings
        val lingering = findings.single { it.kind == LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE }
        assertEquals(base.coatTxId, lingering.txId)
        assertEquals(base.coatPlanId, lingering.planId)
        assertEquals(36_005, lingering.amountCents)
        assertTrue(lingering.retractable)
        assertTrue(lingering.keepable)
        assertEquals(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, lingering.suggestedAction)
        assertTrue(lingering.id.startsWith("legacy:voided-plan:${base.productId}:${base.coatPlanId}:${base.coatTxId}"))

        // 幂等：重复执行/预览 → alreadyApplied，零变更。
        val auditAfter = db.auditDao().getRecent(500).size
        val pvAgain = repo.previewCreditCorrection(
            CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertTrue(pvAgain.allowed)
        assertTrue(pvAgain.alreadyApplied)
        assertEquals(0, pvAgain.unbilledDeltaCents)
        assertEquals(0, pvAgain.debtDeltaCents)
        val again = repo.applyCreditCorrection(
            CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = base.coatPlanId, now = now
        )
        assertTrue(again.alreadyApplied)
        assertEquals(auditAfter, db.auditDao().getRecent(500).size)
        assertEquals(36_005, product(base.productId).unbilledCents)
        assertEquals(2, product(base.productId).plans.size)
    }

    @Test
    fun correctCameraThenConvertCoatReachesConfirmedBaselineAndJdSchedule() = runBlocking {
        val base = oldBaseline()
        val cashBefore = credit().totals.cashCents
        val auditBefore = db.auditDao().getRecent(500).size

        // 1) 修正旧相机计划：24 期/4800 → 剩余 21/24 期、4,200.00，从 2027-01-22 起。
        val newCamera = repo.correctLegacyPlan(
            planId = base.cameraPlanId, title = "示例相机",
            totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
            firstDueEpochDay = epoch(2027, 1, 22), reason = "按核对的 21 期排期修正", now = now
        )
        val oldCam = db.creditPlanDao().getById(base.cameraPlanId)!!
        assertEquals(InstallmentPlanStatus.VOIDED.name, oldCam.status)
        assertTrue(oldCam.voidReason!!.contains("由新计划替代"))
        assertTrue(db.creditPeriodDao().getByPlan(base.cameraPlanId).all { it.status == InstallmentPeriodStatus.VOIDED.name })
        val newCam = db.creditPlanDao().getById(newCamera)!!
        assertEquals(InstallmentPlanStatus.ACTIVE.name, newCam.status)
        assertTrue(newCam.legacy)
        assertNull(newCam.purchaseTxId)
        assertEquals(420_000, newCam.totalDueCents)
        assertEquals(21, newCam.totalPeriods)
        assertTrue(newCam.note.contains("M6_BACKFILL:total=24;remain=21;past=3"))
        assertTrue(newCam.note.contains("correctedFrom=${base.cameraPlanId}"))

        var p = product(base.productId)
        assertEquals(492_010, p.debtCents) // 欠款不动（含误录示例外套）
        assertEquals(456_005, p.obligationCents) // 4200.00 + 360.05
        assertEquals(0, p.unbilledCents)
        assertEquals(36_005, p.deltaCents) // 旧相机多列的 239.95 已消除，剩示例外套重复的 360.05 待核
        assertEquals(0, p.overdueCents) // 虚假逾期取消
        assertEquals(0, p.qRawCents) // 12 月无需还款
        val camState = p.plans.first { it.plan.id == newCamera }
        assertFalse(camState.needsReview)
        assertEquals(0, camState.periods.count { it.overdue || it.needsReview })
        assertEquals(epoch(2027, 1, 22), camState.periods.first().period.dueDate)
        assertEquals(20_000, camState.periods.first().period.totalDueCents)

        // 2) 改为已有欠款明细：预览可见欠款/未出账/当月待还/现金/Δ 与吸收结果。
        val preview = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = base.coatPlanId, now = now
        )
        assertTrue(preview.allowed)
        assertFalse(preview.alreadyApplied)
        assertEquals(base.coatPlanId, preview.planId)
        assertEquals(base.coatTxId, preview.purchaseTxId)
        assertEquals(492_010, preview.debtBeforeCents)
        assertEquals(456_005, preview.debtAfterCents)
        assertEquals(-36_005, preview.debtDeltaCents)
        assertEquals(0, preview.unbilledBeforeCents)
        assertEquals(0, preview.unbilledAfterCents)
        assertEquals(456_005, preview.obligationBeforeCents)
        assertEquals(456_005, preview.obligationAfterCents)
        assertEquals(0, preview.currentDueBeforeCents)
        assertEquals(0, preview.currentDueAfterCents)
        assertEquals(cashBefore, preview.cashBeforeCents)
        assertEquals(cashBefore, preview.cashAfterCents)
        assertEquals(0, preview.openingBeforeCents)
        assertEquals(0, preview.openingAfterCents)
        assertEquals(0, preview.aggregateBeforeCents)
        assertEquals(0, preview.aggregateAfterCents)
        assertEquals(36_005, preview.deltaBeforeCents)
        assertEquals(0, preview.deltaAfterCents)
        assertEquals(base.coatPlanId, preview.resultPlanId)
        // 预览只读。
        assertEquals(auditBefore + 1, db.auditDao().getRecent(500).size) // 仅 correctLegacyPlan 的审计
        assertEquals(0, db.transactionRevisionDao().forTx(base.coatTxId).size)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(base.coatTxId)!!.status)

        // 3) 执行“改为已有欠款明细”。
        val result = repo.applyCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = base.coatPlanId,
            reason = "这笔已含在余额里", now = now
        )
        assertFalse(result.alreadyApplied)
        assertEquals(base.coatTxId, result.reversedPurchaseTxId)
        assertEquals(base.coatPlanId, result.planId)
        assertEquals(456_005, result.after.debtAfterCents)
        assertEquals(456_005, result.after.obligationAfterCents)
        assertEquals(0, result.after.deltaAfterCents)
        assertEquals(cashBefore, result.after.cashAfterCents)
        assertEquals(cashBefore, credit().totals.cashCents)

        p = product(base.productId)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        assertEquals(0, p.overdueCents)
        assertEquals(0, p.qRawCents)
        assertEquals(0, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name && it.status == TxStatus.POSTED.name })
        // 示例外套计划保留 6 期，但转为 legacy 无主消费补录。
        val coatPlan = db.creditPlanDao().getById(base.coatPlanId)!!
        assertEquals(InstallmentPlanStatus.ACTIVE.name, coatPlan.status)
        assertTrue(coatPlan.legacy)
        assertNull(coatPlan.purchaseTxId)
        assertEquals(6, db.creditPeriodDao().getByPlan(base.coatPlanId).size)
        assertTrue(db.creditPeriodDao().getByPlan(base.coatPlanId).all { it.status == InstallmentPeriodStatus.PENDING.name })
        assertTrue(coatPlan.note.contains("M6_FIX=CONVERT_PLAN_TO_LEGACY"))
        assertTrue(coatPlan.note.contains("origTx=${base.coatTxId}"))
        assertEquals(TxStatus.REVERSED.name, db.transactionDao().getById(base.coatTxId)!!.status)
        assertEquals(listOf("M6_CONVERT_TO_LEGACY"), revisionKinds(base.coatTxId))
        // 逐月编辑：旧示例外套计划原为末期尾差（60.00×5 + 60.05）；按核对后的 60.05 + 5×60.00 校正首期尾差。
        // （若不做此步，2027-01 合计为 200.00+60.00=260.00；校正后为 260.05，与账单表一致。）
        assertEquals(6_000, db.creditPeriodDao().getByPlan(base.coatPlanId).first().totalDueCents)
        repo.updatePlanPeriodAmounts(
            base.coatPlanId, listOf(6_005, 6_000, 6_000, 6_000, 6_000, 6_000),
            "按核对的 60.05 + 5×60.00 校正首期尾差", now = now
        )
        assertEquals(6_005, db.creditPeriodDao().getByPlan(base.coatPlanId).first().totalDueCents)
        assertEquals(456_005, product(base.productId).obligationCents) // 相机 4,200.00 + 示例外套 360.05
        assertEquals(0, product(base.productId).deltaCents)
        p = product(base.productId)

        // 4) 确认后的基准：12 月无需还款；1 月 22 日 260.05；2–6 月 260.00；7 月起 200.00；总额 4,560.05。
        val ov = repo.monthlyCreditOverview(base.productId, now)!!
        assertEquals(0, ov.currentDueCents)
        assertEquals(0, ov.deltaCents)
        assertEquals(epoch(2027, 1, 22), ov.nextDueEpochDay)
        assertEquals(26_005, ov.nextDueCents)
        assertEquals(epoch(2027, 1, 22), ov.expectedDueEpochDay)
        assertTrue(ov.predicted.isEmpty())
        val monthly = monthlyRows(p)
        assertEquals(21, monthly.size)
        assertEquals("2027-01", monthly.first().periodKey)
        assertEquals(26_005, monthly.first().amountCents)
        for (i in 1..5) assertEquals(26_000, monthly[i].amountCents)
        for (i in 6..20) assertEquals(20_000, monthly[i].amountCents)
        assertEquals(456_005, monthly.sumOf { it.amountCents })
        assertEquals("2028-09", monthly.last().periodKey)

        // 已还进度/期数 helper：相机 24→21/3，示例外套 6/6。
        val overviews = repo.installmentPlansOverview(base.productId, now).associateBy { it.planId }
        assertEquals(2, overviews.size)
        val cam = overviews[newCamera]!!
        assertEquals(24, cam.originalPeriods)
        assertEquals(21, cam.remainingPeriods)
        assertEquals(3, cam.historicalPeriods)
        assertFalse(cam.needsReview)
        assertEquals(epoch(2027, 1, 22), cam.nextDueEpochDay)
        assertEquals(20_000, cam.nextDueCents)
        val coat = overviews[base.coatPlanId]!!
        assertEquals(6, coat.originalPeriods)
        assertEquals(6, coat.remainingPeriods)
        assertEquals(0, coat.historicalPeriods)
        assertEquals(epoch(2027, 1, 22), coat.nextDueEpochDay)
        assertEquals(6_005, coat.nextDueCents)

        // 修好后旧账核对无待核项（历史待核随新排期消除、Δ=0、无遗留消费）。
        assertTrue(repo.legacyReview(context, productId = base.productId, createBackup = false, now = now).findings.isEmpty())

        // 幂等：重复 CONVERT → alreadyApplied，不再动交易/计划/审计/修订。
        val auditAfter = db.auditDao().getRecent(500).size
        val pvAgain = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = base.coatPlanId, now = now
        )
        assertTrue(pvAgain.allowed)
        assertTrue(pvAgain.alreadyApplied)
        assertEquals(0, pvAgain.debtDeltaCents)
        val again = repo.applyCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = base.coatPlanId, now = now
        )
        assertTrue(again.alreadyApplied)
        assertNull(again.reversedPurchaseTxId)
        assertEquals(auditAfter, db.auditDao().getRecent(500).size)
        assertEquals(1, db.transactionRevisionDao().forTx(base.coatTxId).size)
        assertEquals(456_005, product(base.productId).debtCents)
    }

    @Test
    fun convertPlanWithOpeningReducesOpeningAndKeepsDeltaZero() = runBlocking {
        val pid = repo.addCreditProduct("白条B", CreditProductType.BAITIAO, debtCents = 500_000, now = now)
        val openingId = repo.setMonthlyCreditRule(
            pid, CreditRepaymentRule.NATURAL_MONTH, null, 10, 500_000, epoch(2027, 1, 10), now
        )!!
        // 误新增一笔已含在期初余额里的分期：华贝 5000 + 计划 360.05 → 欠款 5360.05，义务 5360.05，Δ=0。
        val txId = repo.recordCreditExpenseWithPlan(
            creditAccountId = pid, principalCents = 36_005, feeCents = 0, totalPeriods = 6,
            firstDueEpochDay = epoch(2027, 1, 22), occurredAt = now, title = "示例外套", now = now
        )
        val planId = db.creditPlanDao().getByPurchaseTx(txId)!!.id
        var p = product(pid)
        assertEquals(536_005, p.debtCents)
        assertEquals(536_005, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(500_000, p.qRawCents) // 期初应还 5000 在窗口内；示例外套 1/22 在 30 天窗外

        // 改为已有欠款明细：冲减期初应还 360.05，总额仍 5000；Δ 保持 0。
        val preview = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = planId, now = now
        )
        assertTrue(preview.allowed)
        assertEquals(536_005, preview.debtBeforeCents)
        assertEquals(500_000, preview.debtAfterCents)
        assertEquals(536_005, preview.obligationBeforeCents)
        assertEquals(500_000, preview.obligationAfterCents)
        assertEquals(500_000, preview.openingBeforeCents)
        assertEquals(463_995, preview.openingAfterCents)
        assertEquals(0, preview.aggregateBeforeCents)
        assertEquals(0, preview.aggregateAfterCents)
        assertEquals(500_000, preview.currentDueBeforeCents)
        assertEquals(463_995, preview.currentDueAfterCents)
        assertEquals(0, preview.deltaBeforeCents)
        assertEquals(0, preview.deltaAfterCents)

        val result = repo.applyCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, planId = planId, now = now
        )
        assertFalse(result.alreadyApplied)
        p = product(pid)
        assertEquals(500_000, p.debtCents)
        assertEquals(500_000, p.obligationCents) // 期初 4639.95 + 示例外套 360.05
        assertEquals(0, p.deltaCents)
        assertEquals(463_995, db.creditBillDao().getById(openingId)!!.billAmountCents)
        assertEquals(CreditBillStatus.OPEN.name, db.creditBillDao().getById(openingId)!!.status)
        assertEquals(463_995, p.qRawCents)
        assertTrue(db.creditPlanDao().getById(planId)!!.legacy)
        assertNull(db.creditPlanDao().getById(planId)!!.purchaseTxId)
        val ov = repo.monthlyCreditOverview(pid, now)!!
        assertEquals(463_995, ov.currentDueCents)
        assertEquals(463_995, ov.openingDueCents)
        assertEquals(epoch(2027, 1, 10), ov.currentDueEpochDay)
        assertEquals(epoch(2027, 1, 10), ov.nextDueEpochDay)
        assertEquals(463_995, ov.nextDueCents)
    }

    @Test
    fun blockersListRelatedItemsForFeeRepaymentRefundAndBillInclusion() = runBlocking {
        // (a) 手续费链接：拒绝并列出 FEE_LINK，不写库。
        val baseFee = oldBaseline("白条Fee")
        repo.addPlanFeeTransaction(baseFee.coatPlanId, 1_000, occurredAt = now, now = now)
        val auditFee = db.auditDao().getRecent(500).size
        val pvFee = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = baseFee.coatPlanId, now = now
        )
        assertFalse(pvFee.allowed)
        assertTrue(pvFee.blockers.any { it.contains("手续费") })
        assertTrue(pvFee.relatedRefs.any { it.kind == "FEE_LINK" && it.blocking })
        assertFalse(pvFee.alreadyApplied)
        assertEquals(auditFee, db.auditDao().getRecent(500).size)
        // 预览也不改变手续费/期次。
        val feePlanBefore = db.creditPlanDao().getById(baseFee.coatPlanId)!!
        try {
            repo.applyCreditCorrection(
                CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = baseFee.coatPlanId, now = now
            )
            fail("存在手续费链接应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("手续费"))
        }
        assertEquals(feePlanBefore, db.creditPlanDao().getById(baseFee.coatPlanId))
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(baseFee.coatTxId)!!.status)

        // (b) 期次已还（含活动还款分配）：拒绝并列出 REPAYMENT / PERIOD_ALLOCATION。
        val basePaid = oldBaseline("白条Paid")
        val coatPeriod = db.creditPeriodDao().getByPlan(basePaid.coatPlanId).minBy { it.periodIndex }
        repo.recordCreditRepayment(
            creditAccountId = basePaid.productId, cashAccountId = cashId(), amountCents = 1_000,
            occurredAt = now, autoAllocate = false,
            allocations = listOf(
                RepaymentAllocationRequest(
                    periodId = coatPeriod.id, kind = RepaymentAllocationKind.PERIOD, amountCents = 1_000
                )
            ),
            now = now
        )
        val auditPaid = db.auditDao().getRecent(500).size
        val pvPaid = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = basePaid.coatPlanId, now = now
        )
        assertFalse(pvPaid.allowed)
        assertTrue(pvPaid.relatedRefs.any { it.kind == "REPAYMENT" && it.blocking })
        assertTrue(pvPaid.relatedRefs.any { it.kind == "PERIOD_ALLOCATION" && it.blocking })
        assertTrue(pvPaid.blockers.any { it.contains("已还") })
        assertTrue(pvPaid.blockers.any { it.contains("还款分配") })
        try {
            repo.applyCreditCorrection(
                CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE, planId = basePaid.coatPlanId, now = now
            )
            fail("已还期次应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("已还"))
        }
        assertEquals(auditPaid, db.auditDao().getRecent(500).size)
        assertEquals(1_000, db.creditPeriodDao().getById(coatPeriod.id)!!.paidCents)

        // (c) 退款：主消费已有退款 → 拒绝并列出 REFUND；计划调整 → ADJUSTMENT。
        val baseRefund = oldBaseline("白条Refund")
        repo.recordCreditRefund(baseRefund.coatTxId, 1_000, occurredAt = now, now = now)
        val pvRefund = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = baseRefund.coatPlanId, now = now
        )
        assertFalse(pvRefund.allowed)
        assertTrue(pvRefund.relatedRefs.any { it.kind == "REFUND" && it.blocking })
        assertTrue(pvRefund.relatedRefs.any { it.kind == "ADJUSTMENT" && it.blocking })
        assertTrue(pvRefund.blockers.any { it.contains("退款") })
        assertTrue(pvRefund.relatedRefs.any { it.kind == "REFUND" && it.label.contains("#") })

        // (d) 期次已并入账单：拒绝并列出 BILL_INCLUSION。
        val baseBill = oldBaseline("白条Bill")
        val coatPeriodB = db.creditPeriodDao().getByPlan(baseBill.coatPlanId).minBy { it.periodIndex }
        repo.createBill(
            creditAccountId = baseBill.productId, dueDate = epoch(2027, 1, 22),
            linkPeriodIds = listOf(coatPeriodB.id), now = now
        )
        val pvBill = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, planId = baseBill.coatPlanId, now = now
        )
        assertFalse(pvBill.allowed)
        assertTrue(pvBill.relatedRefs.any { it.kind == "BILL_INCLUSION" && it.blocking })
        assertTrue(pvBill.blockers.any { it.contains("并入账单") })
    }

    // ------------------------------------------------------------------ 未出账消费纠错

    @Test
    fun convertUnbilledDuplicateToLegacyThenBackfillCamera() = runBlocking {
        val pid = repo.addCreditProduct("白条C", CreditProductType.BAITIAO, debtCents = 456_005, now = now)
        // 误录一笔已含在余额里的 360.05 未出账消费。
        val dupTx = repo.recordCreditExpense(pid, 36_005, occurredAt = now, note = "重复的示例外套", now = now)
        var p = product(pid)
        assertEquals(492_010, p.debtCents)
        assertEquals(36_005, p.unbilledCents)
        assertEquals(0, p.obligationCents)
        assertEquals(456_005, p.deltaCents)
        val cashBefore = credit().totals.cashCents

        val amounts = listOf(6_005L, 6_000L, 6_000L, 6_000L, 6_000L, 6_000L)
        val preview = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx,
            legacyTitle = "示例外套", legacyFirstDueEpochDay = epoch(2027, 1, 22),
            legacyPeriods = 6, legacyAmounts = amounts, now = now
        )
        assertTrue(preview.allowed)
        assertNull(preview.planId)
        assertEquals(dupTx, preview.purchaseTxId)
        assertEquals(492_010, preview.debtBeforeCents)
        assertEquals(456_005, preview.debtAfterCents)
        assertEquals(36_005, preview.unbilledBeforeCents)
        assertEquals(0, preview.unbilledAfterCents)
        assertEquals(0, preview.obligationBeforeCents)
        assertEquals(36_005, preview.obligationAfterCents)
        assertEquals(0, preview.currentDueBeforeCents)
        assertEquals(0, preview.currentDueAfterCents)
        assertEquals(cashBefore, preview.cashAfterCents)
        assertEquals(456_005, preview.deltaBeforeCents)
        assertEquals(420_000, preview.deltaAfterCents)
        // 预览只读：没有新计划、交易仍 POSTED、无修订/审计。
        assertEquals(0, db.creditPlanDao().getAll().size)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(dupTx)!!.status)
        assertTrue(db.transactionRevisionDao().forTx(dupTx).isEmpty())

        val result = repo.applyCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx,
            legacyTitle = "示例外套", legacyFirstDueEpochDay = epoch(2027, 1, 22),
            legacyPeriods = 6, legacyAmounts = amounts, reason = "已含在余额里", now = now
        )
        assertFalse(result.alreadyApplied)
        assertEquals(dupTx, result.reversedPurchaseTxId)
        val newPlanId = result.planId!!
        assertEquals(newPlanId, result.after.resultPlanId)
        p = product(pid)
        assertEquals(456_005, p.debtCents)
        assertEquals(36_005, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(420_000, p.deltaCents)
        assertEquals(cashBefore, credit().totals.cashCents)
        assertEquals(TxStatus.REVERSED.name, db.transactionDao().getById(dupTx)!!.status)
        assertEquals(listOf("M6_CONVERT_TO_LEGACY"), revisionKinds(dupTx))
        assertEquals(1, db.creditPlanDao().getAll().size)
        val plan = db.creditPlanDao().getById(newPlanId)!!
        assertTrue(plan.legacy)
        assertNull(plan.purchaseTxId)
        assertEquals(36_005, plan.totalDueCents)
        assertEquals(6, plan.totalPeriods)
        assertTrue(plan.note.contains("M6_BACKFILL:total=6;remain=6;past=0"))
        assertTrue(plan.note.contains("M6_FIX=CONVERT_PLAN_TO_LEGACY"))
        assertTrue(plan.note.contains("origTx=$dupTx"))
        val periods = db.creditPeriodDao().getByPlan(newPlanId)
        assertEquals(6, periods.size)
        assertEquals(epoch(2027, 1, 22), periods.first().dueDate)
        assertEquals(6_005, periods.first().totalDueCents)
        assertEquals(36_005, periods.sumOf { it.totalDueCents })
        assertNull(db.creditPlanDao().getByPurchaseTx(dupTx)) // 已不再关联主消费

        // 幂等：再次按同一 purchaseTxId 执行/预览 → alreadyApplied，不新建计划。
        val auditAfter = db.auditDao().getRecent(500).size
        val pvAgain = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx,
            legacyTitle = "示例外套", legacyFirstDueEpochDay = epoch(2027, 1, 22),
            legacyPeriods = 6, legacyAmounts = amounts, now = now
        )
        assertTrue(pvAgain.allowed)
        assertTrue(pvAgain.alreadyApplied)
        assertEquals(0, pvAgain.debtDeltaCents)
        assertEquals(0, pvAgain.obligationDeltaCents)
        assertEquals(0, pvAgain.deltaDeltaCents)
        val again = repo.applyCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx,
            legacyTitle = "示例外套", legacyFirstDueEpochDay = epoch(2027, 1, 22),
            legacyPeriods = 6, legacyAmounts = amounts, now = now
        )
        assertTrue(again.alreadyApplied)
        assertNull(again.reversedPurchaseTxId)
        assertEquals(1, db.creditPlanDao().getAll().size)
        assertEquals(auditAfter, db.auditDao().getRecent(500).size)
        assertEquals(1, db.transactionRevisionDao().forTx(dupTx).size)

        // 再补录相机 4,200.00：吸收剩余未解释欠款，Δ=0，合月账单回到 JD 21 期。
        repo.recordLegacyPlanDetailed(
            pid, "示例相机", totalPeriods = 24, remainingPeriods = 21, totalDueCents = 420_000,
            firstDueEpochDay = epoch(2027, 1, 22), now = now
        )
        p = product(pid)
        assertEquals(456_005, p.debtCents)
        assertEquals(456_005, p.obligationCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(0, p.deltaCents)
        val monthly = monthlyRows(p)
        assertEquals(21, monthly.size)
        assertEquals(26_005, monthly.first().amountCents)
        assertEquals(456_005, monthly.sumOf { it.amountCents })
        assertEquals(epoch(2027, 1, 22), repo.monthlyCreditOverview(pid, now)!!.nextDueEpochDay)
        assertEquals(26_005, repo.monthlyCreditOverview(pid, now)!!.nextDueCents)
    }

    @Test
    fun convertUnbilledBlockedWhenDebtAlreadyFullyExplainedAndReverseUnbilledWorks() = runBlocking {
        // 欠款 500 已由补录计划解释；再误录一笔 100 未出账消费（D=600,U=100,Δ=0）→ 改为已有欠款明细会负 Δ，拒绝。
        val pid = repo.addCreditProduct("白条D", CreditProductType.BAITIAO, debtCents = 50_000, now = now)
        repo.recordLegacyPlanDetailed(
            pid, "已解释计划", totalPeriods = 1, remainingPeriods = 1, totalDueCents = 50_000,
            firstDueEpochDay = epoch(2027, 2, 22), now = now
        )
        val dupTx = repo.recordCreditExpense(pid, 10_000, occurredAt = now, note = "误录", now = now)
        var p = product(pid)
        assertEquals(60_000, p.debtCents)
        assertEquals(10_000, p.unbilledCents)
        assertEquals(50_000, p.obligationCents)
        assertEquals(0, p.deltaCents)

        val pv = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx, now = now
        )
        assertFalse(pv.allowed)
        assertTrue(pv.blockers.single().contains("无法被现有账单/计划解释"))
        try {
            repo.applyCreditCorrection(
                CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx, now = now
            )
            fail("已完全解释的欠款不能再叠补录")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("无法被现有账单/计划解释"))
        }
        assertEquals(0, db.transactionRevisionDao().forTx(dupTx).size)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(dupTx)!!.status)

        // 未出账消费“记重了，撤销整笔”：只撤销消费，Δ 保持 0。
        val cashBefore = credit().totals.cashCents
        val preview = repo.previewCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, purchaseTxId = dupTx, now = now
        )
        assertTrue(preview.allowed)
        assertNull(preview.planId)
        assertEquals(60_000, preview.debtBeforeCents)
        assertEquals(50_000, preview.debtAfterCents)
        assertEquals(10_000, preview.unbilledBeforeCents)
        assertEquals(0, preview.unbilledAfterCents)
        assertEquals(cashBefore, preview.cashAfterCents)
        assertEquals(0, preview.deltaAfterCents)
        val result = repo.applyCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, purchaseTxId = dupTx, reason = "记重了", now = now
        )
        assertFalse(result.alreadyApplied)
        assertEquals(dupTx, result.reversedPurchaseTxId)
        p = product(pid)
        assertEquals(50_000, p.debtCents)
        assertEquals(0, p.unbilledCents)
        assertEquals(50_000, p.obligationCents)
        assertEquals(0, p.deltaCents)
        assertEquals(cashBefore, credit().totals.cashCents)
        assertEquals(TxStatus.REVERSED.name, db.transactionDao().getById(dupTx)!!.status)
        assertEquals(listOf("REVERSE_DUPLICATE_PURCHASE"), revisionKinds(dupTx))

        // 重复撤销 → alreadyApplied，无新修订/审计。
        val auditAfter = db.auditDao().getRecent(500).size
        val again = repo.applyCreditCorrection(
            CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, purchaseTxId = dupTx, now = now
        )
        assertTrue(again.alreadyApplied)
        assertEquals(auditAfter, db.auditDao().getRecent(500).size)
        assertEquals(1, db.transactionRevisionDao().forTx(dupTx).size)
        // 已按“记重了”处理后再点“改为已有欠款明细” → 拒绝，提示走退款/纠错调整。
        val pvConvert = repo.previewCreditCorrection(
            CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY, purchaseTxId = dupTx, now = now
        )
        assertFalse(pvConvert.allowed)
        assertTrue(pvConvert.blockers.single().contains("已按“记重了，撤销整笔”处理"))
    }
}
