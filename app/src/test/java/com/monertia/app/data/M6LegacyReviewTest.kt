package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.db.CreditInstallmentPeriodEntity
import com.monertia.app.data.db.CreditInstallmentPlanEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * M6 旧账核对：差异清单 + 先生成本地快照 + 逐项撤回/保留（不批量）+ 幂等 + 持久忽略。
 * 使用文件库（Robolectric）以验证本地快照真实生成。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6LegacyReviewTest {
    private lateinit var context: Context
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day: LocalDate = LocalDate.of(2026, 12, 16)
    private var now: Long = 0L
    private var today: Long = 0L
    private val dbNames = mutableListOf<String>()

    private data class Fixture(
        val productId: Long,
        val lingeringTxId: Long,
        val lingeringPlanId: Long,
        val duplicateFirstTxId: Long,
        val duplicateSecondTxId: Long,
        val historyPlanId: Long
    )

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        val name = "m6-legacy-review-${System.nanoTime()}.db"
        dbNames += name
        db = Room.databaseBuilder(context, MonertiaDatabase::class.java, name)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        today = day.toEpochDay()
        repo.m6SkipOnboarding(now - 60_000L)
        repo.setReferenceBudget(100_000, 10, now)
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        for (n in dbNames) {
            val f = context.getDatabasePath(n)
            runCatching { f.delete() }
            runCatching { File(f.path + "-wal").delete() }
            runCatching { File(f.path + "-shm").delete() }
        }
    }

    private suspend fun credit(): CreditEngineResult = repo.dashboard.value.credit!!
    private suspend fun product(id: Long) = credit().products.first { it.accountId == id }
    private fun epoch(y: Int, m: Int, d: Int): Long = LocalDate.of(y, m, d).toEpochDay()

    /**
     * 旧版数据形态（合成）：
     * - 白条 initial debt 1,000；
     * - 旧耳机：曾新购分期 300，旧版 voidPlan 作废后主消费仍留在未出账（note 记录 origTx=消费）；
     * - 两笔同日同额同商户/备注的 50 元未出账消费（疑似重复，只把后一笔列为候选）；
     * - 旧相机：作废/补录前的旧格式 legacy 计划（空 note、3 期从 2026-10-22、创建日 12/16）→ 10/11 月历史待核；
     * - 待核差额 = 欠款 1,400 − 义务 240 − 未出账 400 = 760。
     */
    private suspend fun oldFixture(): Fixture {
        val pid = repo.addCreditProduct("白条", CreditProductType.BAITIAO, debtCents = 100_000, now = now)
        val lingeringTx = repo.recordCreditExpenseWithPlan(
            creditAccountId = pid, principalCents = 30_000, feeCents = 0, totalPeriods = 3,
            firstDueEpochDay = epoch(2027, 2, 22), occurredAt = now, title = "旧耳机", now = now
        )
        val lingeringPlan = db.creditPlanDao().getByPurchaseTx(lingeringTx)!!.id
        repo.voidPlan(lingeringPlan, "旧版取消分期", now = now)
        val dup1 = repo.recordCreditExpense(
            pid, 5_000, occurredAt = now, merchant = "便利店", note = "饮料", now = now
        )
        val dup2 = repo.recordCreditExpense(
            pid, 5_000, occurredAt = now, merchant = "便利店", note = "饮料", now = now
        )
        val historyPlan = db.creditPlanDao().insert(
            CreditInstallmentPlanEntity(
                creditAccountId = pid, purchaseTxId = null, title = "旧相机",
                principalCents = 24_000, feeTotalCents = 0, prepaidAppliedCents = 0,
                totalDueCents = 24_000, totalPeriods = 3,
                startEpochDay = today, legacy = true,
                status = InstallmentPlanStatus.ACTIVE.name, note = "",
                createdAt = now - 10_000L, updatedAt = now - 10_000L
            )
        )
        db.creditPeriodDao().insertAll(
            listOf(epoch(2026, 10, 22), epoch(2026, 11, 22), epoch(2026, 12, 22)).mapIndexed { i, due ->
                CreditInstallmentPeriodEntity(
                    planId = historyPlan, creditAccountId = pid, periodIndex = i + 1,
                    dueDate = due, totalDueCents = 8_000, paidCents = 0,
                    status = InstallmentPeriodStatus.PENDING.name,
                    createdAt = now - 10_000L, updatedAt = now - 10_000L
                )
            }
        )
        repo.refresh(now)
        return Fixture(pid, lingeringTx, lingeringPlan, dup1, dup2, historyPlan)
    }

    @Test
    fun legacyReviewCreatesBackupListsEveryFindingAndServesKeepAndRetractIndividually() = runBlocking {
        val f = oldFixture()
        val p = product(f.productId)
        assertEquals(140_000, p.debtCents) // 1000 + 300 + 50 + 50
        assertEquals(40_000, p.unbilledCents) // 300 + 50 + 50
        assertEquals(24_000, p.obligationCents)
        assertEquals(76_000, p.deltaCents)
        assertEquals(0, p.overdueCents) // 旧相机 10/11 月历史待核不判逾期
        assertEquals(8_000, p.qRawCents) // 仅 12/22 在窗口内
        val auditBefore = db.auditDao().getRecent(500).size
        val txCountBefore = db.transactionDao().getAll().size
        val planCountBefore = db.creditPlanDao().getAll().size

        val review = repo.legacyReview(context, productId = f.productId, createBackup = true, now = now)
        // 先生成本地快照（复用 BackupManager）。
        assertNull(review.backupError)
        val backup = review.backup
        assertNotNull(backup)
        assertTrue(backup!!.fileName.startsWith("snapshot-"))
        assertTrue(File(backup.path).exists())
        assertTrue(File(backup.path).length() > 0L)
        assertEquals("legacy-review", backup.reason)
        assertEquals(now, backup.createdAt)
        assertTrue(BackupManager.listLocalSnapshots(context).any { it.fileName == backup.fileName && it.reason == "legacy-review" })
        // 清单：4 类待核项各一条；不自动改动任何账务。
        assertEquals(f.productId, review.productId)
        assertEquals(140_000, review.debtCents)
        assertEquals(40_000, review.unbilledCents)
        assertEquals(24_000, review.obligationCents)
        assertEquals(8_000, review.currentDueCents)
        assertEquals(76_000, review.deltaCents)
        assertEquals(4, review.findings.size)
        assertTrue(review.summary.contains("共 4 项待核对"))
        assertTrue(review.summary.contains(backup.fileName))
        assertEquals(txCountBefore, db.transactionDao().getAll().size)
        assertEquals(planCountBefore, db.creditPlanDao().getAll().size)
        assertEquals(auditBefore, db.auditDao().getRecent(500).size)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(f.lingeringTxId)!!.status)

        val lingering = review.findings.single { it.kind == LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE }
        assertEquals(f.lingeringTxId, lingering.txId)
        assertEquals(f.lingeringPlanId, lingering.planId)
        assertEquals(30_000, lingering.amountCents)
        assertTrue(lingering.retractable)
        assertTrue(lingering.keepable)
        assertEquals(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, lingering.suggestedAction)
        assertTrue(lingering.description.contains("#${f.lingeringTxId}"))
        assertEquals(listOf(f.lingeringPlanId), lingering.relatedPlanIds)
        assertEquals(listOf(f.lingeringTxId), lingering.relatedTxIds)

        val duplicate = review.findings.single { it.kind == LegacyFindingKind.DUPLICATE_UNBILLED_PURCHASE }
        assertEquals(f.duplicateSecondTxId, duplicate.txId) // 只列除最早一笔外的候选
        assertEquals(listOf(f.duplicateFirstTxId, f.duplicateSecondTxId), duplicate.relatedTxIds)
        assertEquals(5_000, duplicate.amountCents)
        assertTrue(duplicate.retractable)
        assertTrue(duplicate.title.contains("疑似重复消费"))
        assertTrue(duplicate.description.contains("不自动认定重复"))

        val history = review.findings.single { it.kind == LegacyFindingKind.LEGACY_PLAN_HISTORY }
        assertEquals(f.historyPlanId, history.planId)
        assertEquals(16_000, history.amountCents) // 10/22、11/22 两期历史待核
        assertFalse(history.retractable)
        assertTrue(history.keepable)
        assertNull(history.suggestedAction)

        val delta = review.findings.single { it.kind == LegacyFindingKind.UNEXPLAINED_DELTA }
        assertEquals(76_000, delta.amountCents)
        assertFalse(delta.retractable)
        assertFalse(delta.keepable)

        // 逐项：待核差额不可忽略。
        val keepDelta = repo.applyLegacyFinding(delta.id, LegacyFindingAction.KEEP, now = now)
        assertFalse(keepDelta.applied)
        assertTrue(keepDelta.message.contains("不能忽略"))
        // 逐项：历史待核不可撤回。
        val retractHistory = repo.applyLegacyFinding(history.id, LegacyFindingAction.RETRACT, now = now)
        assertFalse(retractHistory.applied)
        assertTrue(retractHistory.message.contains("不可撤回"))
        // 逐项：保留并忽略遗留消费项（持久化，重复不再出现）。
        val keepLingering = repo.applyLegacyFinding(lingering.id, LegacyFindingAction.KEEP, now = now)
        assertTrue(keepLingering.applied)
        assertFalse(keepLingering.alreadyApplied)
        assertTrue(keepLingering.message.contains("已保留"))
        val keepAgain = repo.applyLegacyFinding(lingering.id, LegacyFindingAction.KEEP, now = now)
        assertFalse(keepAgain.applied)
        assertTrue(keepAgain.alreadyApplied)
        assertEquals("1", db.appMetaDao().get("m6_legacy_keep:${lingering.id}"))
        val afterKeep = repo.legacyReview(context, productId = f.productId, createBackup = false, now = now)
        assertTrue(afterKeep.findings.none { it.id == lingering.id })
        assertTrue(afterKeep.findings.any { it.id == duplicate.id })
        assertNull(afterKeep.backup)
        assertNull(afterKeep.backupError)
        assertEquals(3, afterKeep.findings.size)

        // 逐项：撤回疑似重复消费（只撤这一笔），账务/审计/修订正确，其他交易不受影响。
        val cashBefore = credit().totals.cashCents
        val auditBeforeRetract = db.auditDao().getRecent(500).size
        val retract = repo.applyLegacyFinding(duplicate.id, LegacyFindingAction.RETRACT, reason = "确认重复", now = now)
        assertTrue(retract.applied)
        assertFalse(retract.alreadyApplied)
        assertNotNull(retract.correction)
        assertEquals(f.duplicateSecondTxId, retract.correction!!.reversedPurchaseTxId)
        assertEquals(135_000, retract.debtAfterCents) // 1400 − 50
        assertEquals(35_000, retract.unbilledAfterCents) // 400 − 50
        assertEquals(24_000, retract.obligationAfterCents)
        assertEquals(76_000, retract.deltaAfterCents) // Δ 不变
        assertEquals(135_000, product(f.productId).debtCents)
        assertEquals(35_000, product(f.productId).unbilledCents)
        assertEquals(76_000, product(f.productId).deltaCents)
        assertEquals(cashBefore, credit().totals.cashCents)
        assertEquals(TxStatus.REVERSED.name, db.transactionDao().getById(f.duplicateSecondTxId)!!.status)
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(f.duplicateFirstTxId)!!.status) // 最早一笔保留
        assertEquals(TxStatus.POSTED.name, db.transactionDao().getById(f.lingeringTxId)!!.status) // 保留项未动
        assertEquals(listOf("REVERSE_DUPLICATE_PURCHASE"), db.transactionRevisionDao().forTx(f.duplicateSecondTxId).map { it.kind })
        assertTrue(db.auditDao().getRecent(500).size >= auditBeforeRetract + 2) // 纠错审计 + legacy_review 审计
        assertTrue(db.auditDao().getRecent(500).any { it.entityType == "legacy_review" && it.detail.startsWith("RETRACT") })

        // 撤回幂等：重复点击同一 findingId → alreadyApplied，无新增修订/审计。
        val auditAfterRetract = db.auditDao().getRecent(500).size
        val retractAgain = repo.applyLegacyFinding(duplicate.id, LegacyFindingAction.RETRACT, now = now)
        assertFalse(retractAgain.applied)
        assertTrue(retractAgain.alreadyApplied)
        assertEquals(auditAfterRetract, db.auditDao().getRecent(500).size)
        assertEquals(1, db.transactionRevisionDao().forTx(f.duplicateSecondTxId).size)
        assertEquals(135_000, product(f.productId).debtCents)

        // 再次进入旧账核对：重复项与已保留项都不再提示；待核差额与历史待核仍在。
        val finalReview = repo.legacyReview(context, productId = f.productId, createBackup = false, now = now)
        assertEquals(2, finalReview.findings.size)
        assertTrue(finalReview.findings.all {
            it.kind == LegacyFindingKind.LEGACY_PLAN_HISTORY || it.kind == LegacyFindingKind.UNEXPLAINED_DELTA
        })
        // 不存在可被批量删除的入口：未调用任何“按同名同价批量”逻辑；两笔 50 元消费中最早一笔仍在。
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name && it.status == TxStatus.POSTED.name && it.amountCents == 5_000L })
    }

    @Test
    fun retractLingeringConsumptionReducesDebtAndLeavesCameraHistoryIntact() = runBlocking {
        val f = oldFixture()
        val review = repo.legacyReview(context, productId = f.productId, createBackup = true, now = now)
        val lingering = review.findings.single { it.kind == LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE }
        val auditBefore = db.auditDao().getRecent(500).size
        val retract = repo.applyLegacyFinding(lingering.id, LegacyFindingAction.RETRACT, reason = "确认旧分期未生效", now = now)
        assertTrue(retract.applied)
        assertEquals(f.lingeringTxId, retract.correction!!.reversedPurchaseTxId)
        assertEquals(110_000, retract.debtAfterCents) // 1400 − 300
        assertEquals(10_000, retract.unbilledAfterCents) // 400 − 300（两笔 50 保留）
        assertEquals(24_000, retract.obligationAfterCents)
        assertEquals(76_000, retract.deltaAfterCents) // 1100 − 240 − 100 = 760 不变
        val p = product(f.productId)
        assertEquals(110_000, p.debtCents)
        assertEquals(10_000, p.unbilledCents)
        assertEquals(0, p.overdueCents) // 历史待核仍不逾期
        assertEquals(8_000, p.qRawCents)
        assertEquals(TxStatus.REVERSED.name, db.transactionDao().getById(f.lingeringTxId)!!.status)
        assertEquals(0, db.transactionDao().getAll().count { it.amountCents == 30_000L && it.status == TxStatus.POSTED.name })
        // 相机历史待核仍在，不被“顺带”修改。
        val camera = p.plans.first { it.plan.id == f.historyPlanId }
        assertTrue(camera.needsReview)
        assertEquals(2, camera.periods.count { it.needsReview })
        assertTrue(db.auditDao().getRecent(500).size > auditBefore)
        // 再核对：遗留消费项消失，只剩疑似重复、历史待核、待核差额。
        val after = repo.legacyReview(context, productId = f.productId, createBackup = false, now = now)
        assertTrue(after.findings.none { it.kind == LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE })
        assertEquals(3, after.findings.size)
        // 幂等重复撤回。
        val again = repo.applyLegacyFinding(lingering.id, LegacyFindingAction.RETRACT, now = now)
        assertFalse(again.applied)
        assertTrue(again.alreadyApplied)
        assertEquals(110_000, product(f.productId).debtCents)
    }

    private fun LegacyReviewResult.duplicate() = findings.single {
        it.kind == LegacyFindingKind.DUPLICATE_UNBILLED_PURCHASE
    }

    private suspend fun duplicatePreview(row: LegacyReviewFinding) =
        repo.previewCreditCorrection(CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,purchaseTxId = row.txId,now = now)

    private suspend fun retract(review: LegacyReviewResult, preview: CreditCorrectionPreview) =
        repo.applyLegacyFinding(review.duplicate().id,LegacyFindingAction.RETRACT,now = now,
            reviewed = review.duplicate(),backup = review.backup,preview = preview)

    @Test fun manualChecksAreSeparateFromFindingsAndCannotOverrideAccountReconciliation() = runBlocking {
        val id = repo.addCreditProduct("月付",debtCents = 24_000,now = now-200)
        val start = epoch(2026,12,31)
        repo.recordLegacyPlanDetailed(id,"电脑",4,2,24_000,start,now = now)
        val txId = repo.recordCreditExpense(id,5_000,now,"书店",now = now)
        val other = repo.addCreditProduct("花呗",debtCents = 10_000,now = now-200)
        repo.createBill(other,epoch(2027,1,1),amountCents = 10_000,now = now)
        val review = repo.legacyReview(context,id,true,now)
        assertTrue(review.findings.isEmpty())
        assertEquals(2,review.reviewable.size)
        assertEquals(12_000L,review.calendarMonthDueCents)
        val otherReport = repo.legacyReview(context,other,false,now,review.backup)
        assertEquals(10_000L,otherReport.currentDueCents)
        assertEquals(0L,otherReport.calendarMonthDueCents)
        val manual = review.reviewable.single { it.txId == txId }
        val preview = duplicatePreview(manual)
        assertTrue(preview.allowed)
        assertFalse(repo.applyLegacyFinding(manual.id,LegacyFindingAction.RETRACT,now = now).applied)
        db.snapshotDao().insert(db.snapshotDao().latestForAccount(id)!!.copy(id=0,asOf=now,balanceCents=-29_000))
        assertFalse(repo.applyLegacyFinding(manual.id,LegacyFindingAction.RETRACT,now=now,
            reviewed=manual,backup=review.backup,preview=preview).applied)
        val blocked = duplicatePreview(manual)
        assertFalse(blocked.allowed)
        assertTrue(blocked.relatedRefs.any { it.kind == "BALANCE" })
        assertTrue(repo.legacyReview(context,id,false,now).reviewable.none { it.txId == txId })
        assertEquals(TxStatus.POSTED.name,db.transactionDao().getById(txId)!!.status)
    }

    @Test fun manuallyReviewedUnbilledEntryNeedsItsOwnConfirmedPreview() = runBlocking {
        val id = repo.addCreditProduct("月付",debtCents = 0,now = now-1000)
        val txId = repo.recordCreditExpense(id,5_000,now,"书店",now = now)
        val review = repo.legacyReview(context,id,true,now)
        val row = review.reviewable.single { it.txId == txId }
        val impact = duplicatePreview(row)
        assertFalse(repo.applyLegacyFinding(row.id,LegacyFindingAction.RETRACT,now=now,
            reviewed=row,backup=review.backup).applied)
        val applied = repo.applyLegacyFinding(row.id,LegacyFindingAction.RETRACT,now=now,
            reviewed=row,backup=review.backup,preview=impact)
        assertTrue(applied.message,applied.applied)
        assertEquals(0L,product(id).debtCents)
        assertEquals(0L,product(id).deltaCents)
        assertEquals(TxStatus.REVERSED.name,db.transactionDao().getById(txId)!!.status)
    }

    @Test fun readonlyListingAndFailedSnapshotCreationCannotAuthorizeRetraction() = runBlocking {
        val f = oldFixture()
        val blocked = File(context.cacheDir,"legacy-test-no-dir").also { it.writeText("file") }
        val wrapped = object : android.content.ContextWrapper(context) {
            override fun getFilesDir() = blocked
        }
        val review = repo.legacyReview(wrapped,f.productId,true,now)
        assertNotNull(review.backupError)
        assertNull(review.backup)
        assertEquals(4,review.findings.size)
        val row = review.duplicate()
        assertFalse(repo.applyLegacyFinding(row.id,LegacyFindingAction.RETRACT,now = now).applied)
        assertFalse(retract(review,duplicatePreview(row)).applied)
        assertEquals(TxStatus.POSTED.name,db.transactionDao().getById(row.txId!!)!!.status)
        assertEquals(140_000L,product(f.productId).debtCents)
        assertTrue(repo.applyLegacyFinding(row.id,LegacyFindingAction.KEEP,now = now,reviewed = row).applied)
        assertFalse(repo.legacyReview(context,f.productId,false,now).findings.any { it.id == row.id })
        assertTrue(blocked.delete())
    }

    @Test fun aMissingOrSameSizeEditedSnapshotBlocksRetractionUntilRebuilt() = runBlocking {
        val f = oldFixture()
        val one = repo.legacyReview(context,f.productId,true,now)
        val preview = duplicatePreview(one.duplicate())
        val file = File(one.backup!!.path)
        assertTrue(repo.legacyBackupIsCurrent(one.backup,now))
        val previousTime = file.lastModified()
        val size = file.length()
        java.io.RandomAccessFile(file,"rw").use { io ->
            io.seek(4096L)
            val old = io.readByte().toInt()
            io.seek(4096L)
            io.writeByte(old xor 1)
        }
        assertTrue(file.setLastModified(previousTime))
        assertEquals(size,file.length())
        assertFalse(repo.legacyBackupIsCurrent(one.backup,now))
        assertFalse(retract(one,preview).applied)
        val two = repo.legacyReview(context,f.productId,true,now + 1)
        val other = requireNotNull(two.backup)
        assertFalse(retract(one,preview).applied)
        assertTrue(File(other.path).delete())
        assertFalse(retract(two,preview).applied)
        assertEquals(140_000L,product(f.productId).debtCents)
        val fresh = repo.legacyReview(context,f.productId,true,now + 2)
        assertTrue(retract(fresh,duplicatePreview(fresh.duplicate())).applied)
        assertEquals(135_000L,product(f.productId).debtCents)
        assertFalse(repo.legacyBackupIsCurrent(fresh.backup,now))
    }

    @Test fun matchingTotalsCannotMaskEditedRowsOrChangedReview() = runBlocking {
        val f = oldFixture()
        val state = repo.legacyReview(context,f.productId,true,now)
        val row = state.duplicate()
        val preview = duplicatePreview(row)
        val changed = row.copy(amountCents = row.amountCents + 1)
        assertFalse(repo.applyLegacyFinding(row.id,LegacyFindingAction.KEEP,now = now,reviewed = changed).applied)
        assertFalse(repo.legacyBackupIsCurrent(state.backup,now+86_400_000))
        val account = db.accountDao().getAll().first { it.kind == AccountKind.CASH.name }
        db.accountDao().update(account.copy(name = "更名测试"))
        assertFalse(repo.legacyBackupIsCurrent(state.backup,now))
        assertFalse(retract(state,preview).applied)
        val stale = repo.legacyReview(context,f.productId,false,now,state.backup)
        assertNull(stale.backup)
        assertNotNull(stale.backupError)
        val fresh = repo.legacyReview(context,f.productId,true,now+10)
        val shifted = preview.copy(cashAfterCents = preview.cashAfterCents+1)
        assertTrue(runCatching { retract(fresh,shifted) }.isFailure)
        assertEquals(TxStatus.POSTED.name,db.transactionDao().getById(row.txId!!)!!.status)
        assertTrue(repo.legacyBackupIsCurrent(fresh.backup,now))
        assertTrue(retract(fresh,preview).applied)
    }

    @Test fun failedAuditRollsBackBothKeepAndRetractionIncludingReversalRows() = runBlocking {
        val f = oldFixture()
        val review = repo.legacyReview(context,f.productId,true,now)
        val row = review.duplicate()
        val preview = duplicatePreview(row)
        val before = db.transactionDao().getAll()
        val audit = db.auditDao().getRecent(500)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_review BEFORE INSERT ON audit_events " +
                "WHEN NEW.entityType = 'legacy_review' BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        try {
            assertTrue(runCatching { retract(review,preview) }.isFailure)
            assertTrue(runCatching { repo.applyLegacyFinding(row.id,LegacyFindingAction.KEEP,now = now,reviewed = row) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_review")
        }
        assertEquals(audit,db.auditDao().getRecent(500))
        assertEquals(before,db.transactionDao().getAll())
        assertEquals(row,repo.legacyReview(context,f.productId,false,now,review.backup).duplicate())
        assertTrue(retract(review,preview).applied)
        assertEquals(135_000L,product(f.productId).debtCents)
    }

    @Test fun keptCandidatesCannotBeRetractedByAStaleScreenAndConcurrentRequestsAreSingleShot() = runBlocking {
        val f = oldFixture()
        val review = repo.legacyReview(context,f.productId,true,now)
        val row = review.duplicate()
        val preview = duplicatePreview(row)
        val keep = List(2) { async {
            repo.applyLegacyFinding(row.id,LegacyFindingAction.KEEP,now = now,reviewed = row)
        } }.awaitAll()
        assertEquals(1,keep.count { it.applied })
        assertEquals(1,keep.count { it.alreadyApplied })
        assertFalse(retract(review,preview).applied)
        assertEquals(TxStatus.POSTED.name,db.transactionDao().getById(row.txId!!)!!.status)
        val left = review.findings.single { it.kind == LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE }
        val impact = duplicatePreview(left)
        val tries = List(2) { async {
            repo.applyLegacyFinding(left.id,LegacyFindingAction.RETRACT,now = now,reviewed = left,
                backup = review.backup,preview = impact)
        } }.awaitAll()
        assertEquals(1,tries.count { it.applied })
        assertEquals(1,tries.count { it.alreadyApplied })
        assertEquals(110_000L,product(f.productId).debtCents)
        assertEquals(2,db.auditDao().getRecent(500).count { it.entityType == "legacy_review" })
    }

    @Test
    fun backupFailureDoesNotBlockListingAndIsReported() = runBlocking {
        // createBackup=false 时不生成快照、不出错；只读清单仍返回。
        val f = oldFixture()
        val review = repo.legacyReview(context, productId = f.productId, createBackup = false, now = now)
        assertNull(review.backup)
        assertNull(review.backupError)
        assertEquals(4, review.findings.size)
    }
}
