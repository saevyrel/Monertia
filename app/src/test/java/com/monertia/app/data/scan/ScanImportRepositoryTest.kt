package com.monertia.app.data.scan

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.addCreditProduct
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.importCreditSchedule
import com.monertia.app.data.recordLegacyPlanDetailed
import com.monertia.app.data.undoImportedSchedule
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.InstallmentPlanStatus
import com.monertia.core.model.InstallmentPeriodStatus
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

/**
 * M6 截图/手填导入的仓库级测试（Robolectric + in-memory Room）：
 * 验证只调用真实数据层 API（previewCreditScheduleImport / importCreditSchedule / undoImportedSchedule /
 * addCreditProduct / recordLegacyPlanDetailed）时的账务语义：
 *  - 只解释已有欠款：不新增消费、不改现金、今日消费不变；
 *  - 预览事务内试跑后回滚，不写库；
 *  - 相同排期重复导入零新增（duplicate）；
 *  - 撤销只作废导入排期、恢复期初应还，不改消费/现金/欠款；
 *  - 与已有分期叠加会超出欠款时数据层 conflict 且不写库；
 *  - 缺页保留未拆余额（Δ 反映未解释部分）；
 *  - 补录明细吸收聚合排期后重复导入仍零新增；旧聚合被吸收后不能单独撤销；
 *  - 不同排期替换旧聚合；新聚合仅替换旧聚合，不叠加。
 * 全部使用合成数据；验收样例金额来自验收文档（无商户/真实账单原文）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScanImportRepositoryTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now: Long = 0L
    private var productId: Long = 0L

    private val options = ScanParseOptions(anchorYear = 2026, anchorMonth = 12)
    private val summaryText = """
        全部账单
        全部待还
        ¥4,560.05
        本期应还 ¥0.00
    """.trimIndent()

    private fun futureText(endMonth: String = "2028-09"): String = buildString {
        appendLine("未来账单")
        appendLine("2026年12月22日 无需还款")
        appendLine("2027年01月22日 ¥260.05")
        for (m in 2..6) appendLine("2027年%02d月22日 ¥260.00".format(m))
        for (m in 7..12) appendLine("2027年%02d月22日 ¥200.00".format(m))
        for (m in 1..9) {
            val key = "2028-%02d".format(m)
            if (key <= endMonth) appendLine("2028年%02d月22日 ¥200.00".format(m))
        }
    }

    private fun mergedFull(): ScanMergeResult =
        ScheduleMerger.mergeTexts(listOf(summaryText, futureText()), options)

    /** 缺页草稿：汇总仍为全部待还 4560.05，但月份只识别到 2027-01..2027-06。 */
    private fun mergedPartial(): ScanMergeResult {
        val partialFuture = buildString {
            appendLine("未来账单")
            appendLine("2027年01月22日 ¥260.05")
            for (m in 2..6) appendLine("2027年%02d月22日 ¥260.00".format(m))
        }
        return ScheduleMerger.mergeTexts(listOf(summaryText, partialFuture), options)
    }

    private fun ref(id: Long, name: String = "京东白条", debt: Long = 456_005L, type: String = "BAITIAO") =
        ScanProductRef(id, name, type, debt, 22)

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 100_000L, days = 10)
        now = System.currentTimeMillis() + 1_000L
        repo.refresh(now)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun createProduct(name: String = "京东白条", debtCents: Long = 456_005L): Long {
        val id = repo.addCreditProduct(name, CreditProductType.BAITIAO, debtCents = debtCents, repaymentDay = 22, now = now)
        repo.refresh(now)
        return id
    }

    private suspend fun product(id: Long = productId): CreditProductState =
        repo.dashboard.value.credit!!.products.first { it.accountId == id }

    private suspend fun cash(): Long = repo.dashboard.value.budget!!.cashCents
    private suspend fun todaySpent(): Long = repo.dashboard.value.budget!!.m6TodaySpentCents
    private suspend fun txCount(): Int = db.transactionDao().getAll().size
    private suspend fun plans(id: Long = productId) = db.creditPlanDao().getByAccount(id)

    private suspend fun applyFor(
        merged: ScanMergeResult,
        existingDebt: Long? = null,
        selected: ScanProductRef? = null,
        newName: String = "",
        newType: String = "",
        title: String = "账单截图导入"
    ): ScanApplyOutcome {
        val v = ScheduleVerifier.verify(merged, existingDebtCents = existingDebt)
        return ScanImportOps.apply(
            repo = repo,
            verification = v,
            selectedProduct = selected,
            newProductName = newName,
            newProductTypeKey = newType,
            productHint = merged.productHint,
            dueDay = 22,
            title = title,
            now = now + 5_000L
        )
    }

    private suspend fun backfillTwo(id: Long, at: Long) {
        val firstDue = LocalDate.of(2027, 1, 22).toEpochDay()
        repo.recordLegacyPlanDetailed(
            id, "相机", totalPeriods = 21, remainingPeriods = 21, totalDueCents = 420_000L,
            firstDueEpochDay = firstDue, amounts = List(21) { 20_000L }, now = at
        )
        repo.recordLegacyPlanDetailed(
            id, "示例外套", totalPeriods = 6, remainingPeriods = 6, totalDueCents = 36_005L,
            firstDueEpochDay = firstDue,
            amounts = listOf(6_005L, 6_000L, 6_000L, 6_000L, 6_000L, 6_000L), now = at + 1
        )
    }

    @Test fun m13ReviewIsBoundToTheProductDatesAmountsAndCurrentBook() = runBlocking {
        val id = createProduct()
        val rows = ScheduleVerifier.verify(mergedFull(), 456_005L).rows
        val plan = ScanImportOps.toScheduleRows(rows)
        val expected = requireNotNull(ScanImportOps.previewImport(repo, id, 456_005L, rows, "测试", 22, now = now))
        assertTrue(expected.allowed)
        assertNotNull(expected.basis)
        suspend fun commit(day: Int, time: Long = now) = repo.importCreditSchedule(id, 456_005L, plan, "测试", day,
            now = time, expected = expected)
        assertTrue(runCatching { commit(24) }.isFailure)
        assertTrue(runCatching { commit(22, now + 86_400_000L) }.isFailure)
        assertTrue(plans(id).isEmpty())
        val first = commit(22)
        assertEquals(21, first.importedMonths)
        assertTrue(runCatching { commit(22) }.isFailure)
        assertEquals(1, plans(id).size)
        assertEquals(456_005L, product(id).debtCents)
        assertEquals(100_000L, cash())
    }

    // ------------------------------------------------------------------ 1. 预览不写库 + 匹配已有产品导入

    @Test
    fun previewDoesNotWrite_andExistingProductImportOnlyExplainsDebt() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        val merged = mergedFull()
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456_005L)
        assertTrue(v.canConfirm)
        assertEquals(21, v.nonzeroMonthCount)

        val cash0 = cash()
        val spent0 = todaySpent()
        val tx0 = txCount()
        val audit0 = db.auditDao().getRecent(1000).size

        // 预览：事务内试跑后回滚，不写库
        val pv = ScanImportOps.previewImport(repo, productId, 456_005L, v.rows, "账单截图导入", 22, now = now + 2_000L)
        assertNotNull(pv)
        val preview = pv!!
        assertTrue(preview.allowed)
        assertFalse(preview.duplicate)
        assertFalse(preview.conflict)
        assertEquals(21, preview.importMonths)
        assertEquals(456_005L, preview.scheduleCents)
        assertEquals(456_005L, preview.debtBeforeCents)
        assertEquals(456_005L, preview.debtAfterCents)
        assertEquals(0L, preview.obligationBeforeCents)
        assertEquals(456_005L, preview.obligationAfterCents)
        assertEquals(456_005L, preview.deltaBeforeCents)
        assertEquals(0L, preview.deltaAfterCents)
        assertTrue("预览不得写计划", plans().isEmpty())
        assertEquals("预览不得新增交易", tx0, txCount())
        assertEquals("预览不得改现金", cash0, cash())
        assertEquals("预览不得新增审计", audit0, db.auditDao().getRecent(1000).size)
        assertEquals(0L, product().obligationCents)

        // 确认导入：只解释已有欠款 → 计划 21 期、义务 4560.05、Δ=0、今日消费/现金/交易不变
        val out = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertFalse(out.conflict)
        assertFalse(out.duplicate)
        assertNull("匹配已有产品不新建产品", out.createdProductId)
        assertEquals(21, out.importedMonths)
        assertEquals(456_005L, out.scheduleCents)
        assertEquals(0L, out.unsplitCents)
        assertEquals(0L, out.newDebtCents)
        assertNotNull(out.planId)

        val p = product()
        assertEquals(456_005L, p.debtCents) // 欠款不变
        assertEquals(456_005L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        assertEquals(1, plans().size)
        assertEquals(21, db.creditPeriodDao().getByPlan(out.planId!!).size)
        assertEquals(21, plans().single().totalPeriods)
        assertEquals("不新增消费/交易", tx0, txCount())
        assertEquals("不改现金", cash0, cash())
        assertEquals("今日消费仍为 0", spent0, todaySpent())
        assertTrue("应写审计", db.auditDao().getRecent(1000).size > audit0)
    }

    // ------------------------------------------------------------------ 2. 重复导入零新增 + 撤销

    @Test
    fun duplicateImportIsZeroNew_andUndoVoidsScheduleOnly() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        val merged = mergedFull()
        val cash0 = cash()
        val tx0 = txCount()

        val first = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertFalse(first.duplicate)
        val planId = first.planId!!
        val plansAfterFirst = plans().size
        val obligationsAfterFirst = product().obligationCents
        val auditAfterFirst = db.auditDao().getRecent(1000).size

        // 再次导入同一批图片/相同月份金额：零新增
        val second = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertTrue(second.duplicate)
        assertFalse(second.conflict)
        assertEquals(0, second.importedMonths)
        assertEquals(planId, second.planId)
        assertEquals(0L, second.newDebtCents)
        assertEquals(plansAfterFirst, plans().size)
        assertEquals(obligationsAfterFirst, product().obligationCents)
        assertEquals("重复导入不得改交易", tx0, txCount())
        assertEquals("重复导入不得改现金", cash0, cash())
        assertEquals("重复导入不得写审计", auditAfterFirst, db.auditDao().getRecent(1000).size)

        // 撤销上一次导入：作废导入排期，恢复期初应还（本例无期初）；不改消费/现金/欠款
        ScanImportOps.undo(repo, planId, now = now + 9_000L)
        val plan = db.creditPlanDao().getById(planId)!!
        assertEquals(InstallmentPlanStatus.VOIDED.name, plan.status)
        assertEquals(0L, product().obligationCents)
        assertEquals(456_005L, product().debtCents)
        assertEquals(456_005L, product().deltaCents)
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())

        // 撤销后 hash 清除：重新导入视为新导入（非 duplicate）
        val third = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertFalse(third.duplicate)
        assertFalse(third.conflict)
        assertEquals(21, third.importedMonths)
        assertEquals(456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)
        assertTrue(third.planId != planId)

        // 已作废计划重复撤销会失败（UI 捕获并提示），不产生副作用
        val again = runCatching { repo.undoImportedSchedule(planId, now + 12_000L) }
        assertTrue(again.isFailure)
        assertEquals(456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)
    }

    // ------------------------------------------------------------------ 3. 未匹配产品：新建并新增欠款；重复零新增；撤销不改欠款

    @Test fun m8121FailedPlanRollsBackNewProductAndDebt() = runBlocking {
        val accounts = db.accountDao().getAll()
        val snapshots = db.snapshotDao().getAll()
        val dashboard = repo.dashboard.value
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_plan BEFORE INSERT ON credit_installment_plans BEGIN SELECT RAISE(ABORT, 'synthetic plan failure'); END")
        try {
            val failure = runCatching { applyFor(mergedFull(), newName = "合成月付") }.exceptionOrNull()
            assertTrue(failure.toString(), failure.toString().contains("synthetic plan failure"))
            assertEquals(accounts, db.accountDao().getAll())
            assertEquals(snapshots, db.snapshotDao().getAll())
            assertEquals(dashboard, repo.dashboard.value)
        } finally {
            sql.execSQL("DROP TRIGGER fail_plan")
        }
        assertEquals(456_005L, applyFor(mergedFull(), newName = "合成月付").newDebtCents)
    }

    @Test
    fun newProductFromScanAddsDebtOnce_thenDuplicateAndUndo() = runBlocking {
        val merged = mergedFull()
        val cash0 = cash()
        val spent0 = todaySpent()
        val tx0 = txCount()

        val out = applyFor(merged, existingDebt = null, selected = null, newName = "京东白条", newType = "BAITIAO")
        assertFalse(out.conflict)
        assertFalse(out.duplicate)
        assertNotNull(out.createdProductId)
        val pid = out.createdProductId!!
        assertEquals(456_005L, out.newDebtCents)
        assertEquals(21, out.importedMonths)
        assertEquals(456_005L, out.scheduleCents)
        assertEquals(0L, out.unsplitCents)

        val created = product(pid)
        assertEquals("京东白条", created.name)
        assertEquals(456_005L, created.debtCents)
        assertEquals(456_005L, created.obligationCents)
        assertEquals(0L, created.deltaCents)
        assertEquals("只解释已有欠款：不新增交易", tx0, txCount())
        assertEquals("不改现金", cash0, cash())
        assertEquals("今日消费仍为 0", spent0, todaySpent())

        // 相同排期再次导入（现在匹配到已有产品）：零新增
        val second = applyFor(merged, existingDebt = 456_005L, selected = ref(pid, debt = 456_005L))
        assertTrue(second.duplicate)
        assertEquals(0, second.importedMonths)
        assertNull(second.createdProductId)
        assertEquals(1, plans(pid).size)
        assertEquals(456_005L, product(pid).obligationCents)
        assertEquals(tx0, txCount())

        // 撤销：排期作废，但“新增欠款”是产品初始负债，不因撤销消失（未解释欠款回到 Δ=4560.05）
        ScanImportOps.undo(repo, out.planId!!, now = now + 13_000L)
        assertEquals(0L, product(pid).obligationCents)
        assertEquals(456_005L, product(pid).debtCents)
        assertEquals(456_005L, product(pid).deltaCents)
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())
        assertEquals(spent0, todaySpent())
    }

    // ------------------------------------------------------------------ 4. 现有欠款不足：前置拦截，不写库

    @Test
    fun monthsExceedingExistingDebtBlockedBeforeWrite() = runBlocking {
        productId = createProduct(debtCents = 100_000L)
        val merged = mergedFull()
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 100_000L)
        assertFalse(v.canConfirm)
        val tx0 = txCount()
        val cash0 = cash()
        val plans0 = plans().size
        var threw = false
        try {
            ScanImportOps.apply(
                repo, v, selectedProduct = ref(productId, debt = 100_000L),
                newProductName = "", newProductTypeKey = "", productHint = merged.productHint,
                dueDay = 22, title = "账单截图导入", now = now + 5_000L
            )
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("验算未通过时必须拒绝写入", threw)
        assertEquals(plans0, plans().size)
        assertEquals(0L, product().obligationCents)
        assertEquals(100_000L, product().deltaCents)
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())
    }

    // ------------------------------------------------------------------ 5. 缺页保留未拆余额

    @Test
    fun incompleteImportCannotWriteEvenIfConfirmationFlagChanged() = runBlocking {
        productId = createProduct()
        val v = ScheduleVerifier.verify(mergedPartial(), existingDebtCents = 456_005L)
        assertFalse(v.canConfirm)
        assertNotNull(v.incompleteReason)
        val before = txCount()
        val rejected = runCatching {
            ScanImportOps.apply(repo, v.copy(canConfirm = true), ref(productId), "", "", null, 22, "测试")
        }
        assertTrue(rejected.exceptionOrNull() is IllegalArgumentException)
        val accountCount = db.accountDao().getAll().size
        val fresh = ScheduleVerifier.verify(mergedPartial(), fromScreenshot = true)
        val attempted = runCatching {
            ScanImportOps.apply(repo, fresh.copy(canConfirm = true, incompleteReason = null), null,
                "未完成草稿", "BAITIAO", null, 22, "测试")
        }
        assertTrue(attempted.exceptionOrNull() is IllegalArgumentException)
        assertEquals(accountCount, db.accountDao().getAll().size)
        assertTrue(plans().isEmpty())
        assertEquals(before, txCount())
        assertEquals(456_005L, product().debtCents)
    }

    @Test
    fun oldFourteenToTwentyOneThenDuplicateAndUndo() = runBlocking {
        productId = createProduct()
        val full = mergedFull()
        val missing = setOf("2027-03", "2027-06", "2027-09", "2027-10", "2027-12", "2028-02", "2028-05")
        val partial = full.copy(months = full.months.filterNot { it.periodKey in missing })
        val v = ScheduleVerifier.verify(partial, 456_005L, fromScreenshot = true)
        assertFalse(v.canConfirm)
        assertEquals(152_000L, v.unsplitCents)
        assertTrue(v.incompleteReason!!.contains("2028年5月"))
        // 以底层 API 构造升级前旧库；正式入口禁止写入这份残缺草稿。
        val old = repo.importCreditSchedule(productId, 456_005L,
            v.rows.map { com.monertia.app.data.ScheduleImportRow(it.periodKey, it.amountCents) }, now = now + 1000)
        assertEquals(14, old.importedMonths)
        assertEquals(304_005L, product().obligationCents)
        val before = listOf(cash(), todaySpent(), product().debtCents, txCount().toLong())
        val corrected = applyFor(full, 456_005L, ref(productId))
        assertEquals(21, corrected.importedMonths)
        repo = MonertiaRepository(db,zone)
        repo.refresh(now + 6000)
        assertEquals(456005L, product().obligationCents)
        assertTrue(applyFor(full, 456_005L, ref(productId)).duplicate)
        assertEquals(before, listOf(cash(), todaySpent(), product().debtCents, txCount().toLong()))
        val undo = repo.undoImportedSchedule(corrected.planId, now + 8000)
        assertEquals(14, undo.restoredMonths)
        assertEquals(304_005L, product().obligationCents)
        assertEquals(152_000L, product().deltaCents)
        assertEquals(before, listOf(cash(), todaySpent(), product().debtCents, txCount().toLong()))
        assertEquals(old.planId, ScanStateMapping.existingScheduleOf(product()).importedPlanId)
    }

    // ------------------------------------------------------------------ 6. 已补录明细后：不同排期冲突不写库

    @Test
    fun backfilledScheduleCoversDebt_thenSameImportMatchesWithoutWrite() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        backfillTwo(productId, now + 2_000L)
        // 两笔补录明细（相机 21×200.00 + 示例外套 60.05+5×60.00）合计 = 4560.05，与导入排期逐月一致
        assertEquals(456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)
        val plans0 = plans().size
        val tx0 = txCount()
        val cash0 = cash()

        val merged = mergedFull()
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456_005L)
        assertTrue(v.canConfirm)

        // 本地预览：已有明细与导入逐月一致 → 全 MATCHED、无需写入、无冲突
        val existing = ScanStateMapping.existingScheduleOf(product())
        assertNull("补录后无活动聚合排期", existing.importedPlanId)
        assertTrue(existing.otherMonths.isNotEmpty())
        val localPreview = ScanPreviewBuilder.build(merged, v, existing, 456_005L, targetDueDay = 22)
        assertTrue(localPreview.allMatched)
        assertEquals(21, localPreview.matchedCount)
        assertTrue(localPreview.noWrite)
        assertFalse(localPreview.predictedConflict)
        assertFalse(localPreview.blocked)

        // 数据层预检：全 matched、零写入、不冲突
        val remote = ScanImportOps.previewImport(repo, productId, 456_005L, v.rows, "账单截图导入", 22, now = now + 3_000L)
        assertNotNull(remote)
        val remotePreview = remote!!
        assertTrue(remotePreview.allowed)
        assertFalse(remotePreview.conflict)
        assertFalse(remotePreview.duplicate)
        assertEquals(21, remotePreview.matchedMonths)
        assertEquals(0, remotePreview.newMonths)
        assertEquals(0, remotePreview.correctedMonths)
        assertTrue(remotePreview.noWrite)
        assertEquals(plans0, plans().size)

        // 确认导入：零写入（不建计划、不写审计、不改义务/Δ/交易/现金）
        val audit0 = db.auditDao().getRecent(1000).size
        val out = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertFalse(out.conflict)
        assertFalse(out.duplicate)
        assertEquals(0, out.importedMonths)
        assertEquals(21, out.matchedMonths)
        assertTrue(out.noWrite)
        assertNull(out.planId)
        assertEquals("整月一致不得新增计划", plans0, plans().size)
        assertEquals("整月一致不得写审计", audit0, db.auditDao().getRecent(1000).size)
        assertEquals("义务不变", 456_005L, product().obligationCents)
        assertEquals("Δ 不变", 0L, product().deltaCents)
        assertEquals("交易不变", tx0, txCount())
        assertEquals("现金不变", cash0, cash())
    }

    @Test
    fun existingItemsExplainDebt_andImportWithMissingMonthsConflictsWithoutWrite() = runBlocking {
        // 现有明细只覆盖 2027-01..06（合计 4560.05，Δ=0），导入还含 2027-07..2028-09 的缺失月份 →
        // 无可用解释空间，冲突且不写库（不叠加、不产生负 Δ）。
        productId = createProduct(debtCents = 456_005L)
        repo.recordLegacyPlanDetailed(
            productId, "旧账分期", totalPeriods = 6, remainingPeriods = 6, totalDueCents = 456_005L,
            firstDueEpochDay = LocalDate.of(2027, 1, 22).toEpochDay(), now = now + 2_000L
        )
        repo.refresh(now + 2_500L)
        assertEquals(456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)
        val plans0 = plans().size
        val tx0 = txCount()
        val cash0 = cash()

        val merged = mergedFull()
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456_005L)
        assertTrue(v.canConfirm)

        // 数据层预检：Jan–Jun 为 DIFF（默认 KEEP），Jul 起为 NEW 且无解释空间 → conflict，不写库
        val remote = ScanImportOps.previewImport(repo, productId, 456_005L, v.rows, "账单截图导入", 22, now = now + 3_000L)
        assertNotNull(remote)
        val remotePreview = remote!!
        assertFalse(remotePreview.allowed)
        assertTrue(remotePreview.conflict)
        assertFalse(remotePreview.duplicate)
        assertEquals(0, remotePreview.newMonths)
        assertTrue(remotePreview.noWrite)
        assertNotNull(remotePreview.conflictReason)
        assertEquals(plans0, plans().size)

        // 确认导入：conflict 且不写库；UI 层 apply 原样返回 conflict
        val audit0 = db.auditDao().getRecent(1000).size
        val out = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertTrue(out.conflict)
        assertFalse(out.duplicate)
        assertNull(out.planId)
        assertEquals(0, out.importedMonths)
        assertNotNull(out.conflictReason)
        assertEquals("冲突不得新增计划", plans0, plans().size)
        assertEquals("冲突不得写审计", audit0, db.auditDao().getRecent(1000).size)
        assertEquals("冲突不得改义务", 456_005L, product().obligationCents)
        assertEquals("冲突不得改 Δ", 0L, product().deltaCents)
        assertEquals("冲突不得改交易", tx0, txCount())
        assertEquals("冲突不得改现金", cash0, cash())
    }
    // ------------------------------------------------------------------ 7. 补录吸收聚合排期后，重复导入仍零新增；旧聚合不可单独撤销

    @Test
    fun backfillAbsorbsAggregate_thenSameImportIsDuplicate_andUndoOfAbsorbedShellSucceeds() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        val merged = mergedFull()
        val tx0 = txCount()
        val cash0 = cash()

        val first = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        val aggregatePlanId = first.planId!!
        assertFalse(first.duplicate)
        assertEquals(456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)

        // 补录两件商品：自动吸收聚合排期（只拆明细、总额不变）。credit-data 保留 0 元 ACTIVE 聚合壳 + 全部期次作废，
        // 以便重复导入仍可由 hash 判重、并保留撤销恢复期初应还能力；UI 的“上次导入/预览”需排除该壳。
        backfillTwo(productId, now + 6_000L)
        val p = product()
        assertEquals(456_005L, p.debtCents)
        assertEquals(456_005L, p.obligationCents)
        assertEquals(0L, p.deltaCents)
        val aggregatePlan = db.creditPlanDao().getById(aggregatePlanId)!!
        assertEquals("吸收后保留 0 元 ACTIVE 壳", InstallmentPlanStatus.ACTIVE.name, aggregatePlan.status)
        assertEquals(0L, aggregatePlan.totalDueCents)
        assertEquals(0L, aggregatePlan.principalCents)
        assertTrue(aggregatePlan.note.contains("M6_ABSORBED_BY_BACKFILL=1"))
        assertTrue(
            "吸收后期次全部作废",
            db.creditPeriodDao().getByPlan(aggregatePlanId).all { it.status == InstallmentPeriodStatus.VOIDED.name }
        )
        // 状态映射：被吸收的 0 元壳不算“上次导入排期”，只体现为其他在用义务
        val mapped = ScanStateMapping.existingScheduleOf(product())
        assertNull("吸收后无生效聚合排期", mapped.importedPlanId)
        assertTrue(mapped.importedMonths.isEmpty())
        assertFalse(mapped.hasImported)
        assertTrue(mapped.otherMonths.isNotEmpty())
        val activeIds = ScanStateMapping.activeImportedPlanIds(repo.dashboard.value.credit!!.products)
        assertTrue("“上次导入”撤销入口仍含 0 元壳（撤销一次路径）", activeIds.contains(aggregatePlanId))
        assertTrue(
            "0 元壳标记供撤销文案提示",
            ScanStateMapping.absorbedAggregateShellIds(repo.dashboard.value.credit!!.products).contains(aggregatePlanId)
        )
        assertEquals("补录只拆明细、不新增交易", tx0, txCount())
        assertEquals("补录不改现金", cash0, cash())

        // 再导入同一批图片/相同月份金额：hash 仍记录 → duplicate 零新增
        val plansBefore = plans().size
        val obligationsBefore = p.obligationCents
        val auditBefore = db.auditDao().getRecent(1000).size
        val second = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertTrue(second.duplicate)
        assertEquals(0, second.importedMonths)
        assertEquals(plansBefore, plans().size)
        assertEquals(obligationsBefore, product().obligationCents)
        assertEquals(0L, product().deltaCents)
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())
        assertEquals("重复导入不写审计", auditBefore, db.auditDao().getRecent(1000).size)

        // 数据层仍允许撤销 0 元壳（用于恢复被冲减期初应还）；UI 吸收后不再展示“上次导入”，需先撤销对应补录明细。
        repo.undoImportedSchedule(aggregatePlanId, now + 8_000L)
        assertEquals(InstallmentPlanStatus.VOIDED.name, db.creditPlanDao().getById(aggregatePlanId)!!.status)
        assertEquals("撤销 0 元壳不影响补录明细", 456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)
        assertEquals("两件补录明细仍 ACTIVE", 2, plans().count { it.status == InstallmentPlanStatus.ACTIVE.name })
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())

        // 撤销 0 元壳后再导入同图：补录明细已与导入逐月一致 → 全 MATCHED、零写入（不叠加、不写库、无聚合行）
        val plansAfterUndo = plans().size
        val auditAfterUndo = db.auditDao().getRecent(1000).size
        val third = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        assertFalse(third.conflict)
        assertFalse(third.duplicate)
        assertNull(third.planId)
        assertEquals(0, third.importedMonths)
        assertEquals(21, third.matchedMonths)
        assertTrue(third.noWrite)
        assertEquals(plansAfterUndo, plans().size)
        assertEquals("整月一致不得写审计", auditAfterUndo, db.auditDao().getRecent(1000).size)
        assertEquals(456_005L, product().obligationCents)
        assertEquals(0L, product().deltaCents)
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())
    }
    // ------------------------------------------------------------------ 8. 不同排期替换旧聚合（不叠加）

    @Test
    fun differentScheduleReplacesPriorAggregate_preservesUnsplitDelta() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        val first = applyFor(mergedFull(), existingDebt = 456_005L, selected = ref(productId))
        val oldPlanId = first.planId!!
        assertFalse(first.duplicate)
        val cash0 = cash()
        val tx0 = txCount()

        // 新截图：2028-09 金额改为 190.00（其余相同）→ 月份合计 4550.05，旧聚合作废后重建，不叠加
        val changedFuture = buildString {
            appendLine("未来账单")
            appendLine("2026年12月22日 无需还款")
            appendLine("2027年01月22日 ¥260.05")
            for (m in 2..6) appendLine("2027年%02d月22日 ¥260.00".format(m))
            for (m in 7..12) appendLine("2027年%02d月22日 ¥200.00".format(m))
            for (m in 1..8) appendLine("2028年%02d月22日 ¥200.00".format(m))
            appendLine("2028年09月22日 ¥190.00")
        }
        val changed = ScheduleMerger.mergeTexts(listOf(summaryText.replace("4,560.05", "4,550.05"), changedFuture), options)
        val expectedSum = 456_005L - 20_000L + 19_000L
        assertEquals(expectedSum, changed.monthSumCents)
        val v = ScheduleVerifier.verify(changed, existingDebtCents = 456_005L)
        assertTrue(v.canConfirm)
        assertEquals(21, v.nonzeroMonthCount)
        assertEquals(456_005L - expectedSum, v.unsplitCents)

        // 本地预览：已有导入排期 → 20 月相同、1 月替换、无新增/移除
        val existing = ScanStateMapping.existingScheduleOf(product())
        assertEquals(oldPlanId, existing.importedPlanId)
        assertEquals(21, existing.importedMonths.size)
        val localPreview = ScanPreviewBuilder.build(changed, v, existing, 456_005L)
        assertEquals(20, localPreview.sameCount)
        assertEquals(1, localPreview.replaceCount)
        assertEquals(0, localPreview.newCount)
        assertTrue(localPreview.removedPriorMonths.isEmpty())
        assertFalse(localPreview.duplicatePredicted)
        assertFalse(localPreview.predictedConflict)

        // 数据层预检：允许替换，欠款不变，Δ=未拆 10.00=1000 分
        val remote = ScanImportOps.previewImport(repo, productId, 456_005L, v.rows, "账单截图导入", 22, now = now + 3_000L)
        assertNotNull(remote)
        val remotePreview = remote!!
        assertTrue(remotePreview.allowed)
        assertFalse(remotePreview.duplicate)
        assertFalse(remotePreview.conflict)
        assertEquals(oldPlanId, remotePreview.replacedPlanId)
        assertEquals(456_005L, remotePreview.debtAfterCents)
        assertEquals(expectedSum, remotePreview.obligationAfterCents)
        assertEquals(456_005L - expectedSum, remotePreview.deltaAfterCents)
        assertEquals(1, plans().size) // 预检回滚

        // 确认：替换旧聚合，不叠加
        val out = applyFor(changed, existingDebt = 456_005L, selected = ref(productId))
        assertFalse(out.duplicate)
        assertFalse(out.conflict)
        assertEquals(21, out.importedMonths)
        assertEquals(expectedSum, out.scheduleCents)
        assertEquals(456_005L - expectedSum, out.unsplitCents)
        assertEquals(oldPlanId, out.replacedPriorPlanId)
        val newPlanId = out.planId!!
        assertTrue(newPlanId != oldPlanId)
        assertEquals(InstallmentPlanStatus.VOIDED.name, db.creditPlanDao().getById(oldPlanId)!!.status)
        assertEquals(InstallmentPlanStatus.ACTIVE.name, db.creditPlanDao().getById(newPlanId)!!.status)
        val p = product()
        assertEquals(456_005L, p.debtCents)
        assertEquals("只保留新聚合，不叠加旧聚合", expectedSum, p.obligationCents)
        assertEquals(456_005L - expectedSum, p.deltaCents)
        assertEquals("替换不改交易", tx0, txCount())
        assertEquals("替换不改现金", cash0, cash())

        // 相同改额排期再次导入 → duplicate
        val again = applyFor(changed, existingDebt = 456_005L, selected = ref(productId))
        assertTrue(again.duplicate)
        assertEquals(0, again.importedMonths)
        assertEquals(expectedSum, product().obligationCents)
    }

    // ------------------------------------------------------------------ 9. 消费明细/退款不参与导入

    @Test
    fun consumptionDetailOnlyCannotImport_andChangesNothing() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        val detail = """
            消费记录
            2026年11月15日 某日用商品 ¥59.90 已退
            2026年11月16日 某服饰商品 ¥360.05 退款 ¥133.60
            2026年11月18日 某小商品 ¥21.00 全退
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(detail), options)
        assertTrue(merged.months.isEmpty())
        assertEquals(3, merged.refunds.size)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456_005L)
        assertFalse(v.canConfirm)
        assertTrue(v.rows.isEmpty())
        assertEquals(0L, v.newDebtCents)
        assertEquals(0L, v.monthSumCents)
        val tx0 = txCount()
        val cash0 = cash()
        val plans0 = plans().size
        var threw = false
        try {
            ScanImportOps.apply(
                repo, v, selectedProduct = ref(productId), newProductName = "", newProductTypeKey = "",
                productHint = merged.productHint, dueDay = 22, title = "账单截图导入", now = now + 5_000L
            )
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(plans0, plans().size)
        assertEquals(0L, product().obligationCents)
        assertEquals(456_005L, product().debtCents)
        assertEquals(tx0, txCount())
        assertEquals(cash0, cash())
    }

    // ------------------------------------------------------------------ 10. 状态映射：已有排期视图 + 预览重复/替换提示

    @Test
    fun stateMappingReflectsImportedMonthsAndBackfilledOtherObligations() = runBlocking {
        productId = createProduct(debtCents = 456_005L)
        // 导入前：无已有排期/其他义务
        val before = ScanStateMapping.existingScheduleOf(product())
        assertNull(before.importedPlanId)
        assertTrue(before.importedMonths.isEmpty())
        assertTrue(before.otherMonths.isEmpty())

        val merged = mergedFull()
        val out = applyFor(merged, existingDebt = 456_005L, selected = ref(productId))
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456_005L)
        val after = ScanStateMapping.existingScheduleOf(product())
        assertEquals(out.planId, after.importedPlanId)
        assertEquals(21, after.importedMonths.size)
        assertEquals(26_005L, after.importedMonths["2027-01"])
        assertEquals(20_000L, after.importedMonths["2028-09"])
        assertTrue(after.otherMonths.isEmpty())

        // 本地预览：与上次导入一致 → 预计零新增
        val preview = ScanPreviewBuilder.build(merged, v, after, 456_005L)
        assertTrue(preview.duplicatePredicted)
        assertEquals(21, preview.sameCount)
        assertEquals(0, preview.newCount)
        assertEquals(0, preview.replaceCount)
        assertEquals(out.planId, preview.priorImportedPlanId)

        // 预览预检：duplicate=true 且不写库
        val remote = ScanImportOps.previewImport(repo, productId, 456_005L, v.rows, "账单截图导入", 22, now = now + 9_000L)
        assertNotNull(remote)
        val remotePreview = remote!!
        assertTrue(remotePreview.allowed)
        assertTrue(remotePreview.duplicate)
        assertFalse(remotePreview.conflict)
        assertEquals(1, plans().size)
        assertEquals(out.planId, remotePreview.existingPlanId)

        // 补录后：聚合计划被吸收为 0 元 ACTIVE 壳、期次全部作废 → 无生效 importedPlanId；其他义务出现
        backfillTwo(productId, now + 10_000L)
        val afterBackfill = ScanStateMapping.existingScheduleOf(product())
        assertNull("吸收后的 0 元壳不作为上次导入排期", afterBackfill.importedPlanId)
        assertTrue(afterBackfill.importedMonths.isEmpty())
        assertFalse(afterBackfill.hasImported)
        assertTrue(afterBackfill.otherMonths.isNotEmpty())
        assertEquals(456_005L, afterBackfill.otherMonths.values.sumOf { it.amountCents })
        val activeIdsAfter = ScanStateMapping.activeImportedPlanIds(repo.dashboard.value.credit!!.products)
        assertTrue("“上次导入”撤销入口仍含被吸收的 0 元壳", activeIdsAfter.contains(out.planId))
        assertTrue(
            "0 元壳标记供撤销文案提示",
            ScanStateMapping.absorbedAggregateShellIds(repo.dashboard.value.credit!!.products).contains(out.planId)
        )
    }

    @Test fun manualSelectionOverridesHintWithoutAddingPrincipalToExpenses() = runBlocking {
        val before = listOf(cash(), todaySpent(), txCount().toLong())
        val out = applyFor(mergedFull(), newType = "MEITUAN")
        val created = product(out.createdProductId!!)
        assertEquals("美团月付", created.name)
        assertEquals(CreditProductType.MEITUAN, created.profile?.productType)
        assertEquals(456_005L, created.debtCents)
        assertEquals(created.debtCents, created.obligationCents)
        assertEquals(before, listOf(cash(), todaySpent(), txCount().toLong()))
    }
}
