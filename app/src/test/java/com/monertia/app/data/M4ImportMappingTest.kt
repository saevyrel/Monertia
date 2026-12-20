package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.importing.*
import com.monertia.app.data.db.PendingEventEntity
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
 * M4 导入账户映射与真实时间语义（构造账单；官方真实样本见 M4RealSampleImportTest）：
 * - 同一账单多张银行卡（建设银行/中国银行）分别映射到不同现金账户，不要求拆账单；
 * - 未映射的银行卡行标记待选账户、不被擅自记到默认账户；
 * - 逐行覆盖账户；预览=实际入账；
 * - 未找到原消费的退款明确跳过，不误记成收入；
 * - 周期今天才开始时，今天较早但早于周期开始的行已体现在余额锚点里，不计入今日已花、不重复扣；
 * - 各涉及现金账户必须填实际余额并各写一个锚点；金额守恒。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M4ImportMappingTest {
    private lateinit var context: Context
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var now = 0L
    private var cash = 0L
    private var defaultId = 0L
    private var bank1 = 0L
    private var bank2 = 0L
    private var creditId = 0L

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        now = System.currentTimeMillis()
        repo.quickStart(cashCents = 100_000, days = 10)
        repo.confirmNoCredit()
        repo.refresh(now)
        cash = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        defaultId = repo.dashboard.value.defaultAccountId!!
        bank1 = repo.addAccount("建设银行储蓄卡", ManageAccountType.BANK, 0, AddAccountSource.EXTERNAL)
        bank2 = repo.addAccount("中国银行储蓄卡", ManageAccountType.BANK, 0, AddAccountSource.EXTERNAL)
        creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        repo.refresh(now)
    }

    @After
    fun tearDown() { db.close() }

    private fun budget(): BudgetSnapshot = repo.dashboard.value.budget!!

    @Test
    fun multipleBankCardsMapSeparatelyAndPreviewMatchesApply() = runBlocking {
        // 让今天行落在周期开始之后、锚点之前（与 M3FlowTest 同构，避免跨午夜/当前秒边界）。
        val rowBase = LocalDateTime.now(zone).plusSeconds(2)
        val rowDate = rowBase.toLocalDate()
        val d = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        val t = DateTimeFormatter.ofPattern("HH:mm:ss")
        val rows = listOf(
            "${rowDate.format(d)},${rowBase.format(t)},支出,10.00,餐饮,早餐,零钱,早餐,自动",
            "${rowDate.format(d)},${rowBase.plusSeconds(1).format(t)},支出,20.00,购物,京东,建设银行储蓄卡(0001),日用品,自动",
            "${rowDate.format(d)},${rowBase.plusSeconds(2).format(t)},支出,30.00,购物,淘宝,中国银行储蓄卡(0002),日用品,自动",
            "${rowDate.format(d)},${rowBase.plusSeconds(3).format(t)},收入,5.00,其他,朋友,建设银行储蓄卡(0001),AA,自动",
            "${rowDate.format(d)},${rowBase.plusSeconds(4).format(t)},收入,7.00,退款,未知商户,零钱,无原消费,自动",
            "${rowDate.format(d)},${rowBase.plusSeconds(5).format(t)},支出,9.00,购物,花呗店,花呗,商品,自动"
        )
        val csv = buildString {
            appendLine("日期,时间,类型,金额,分类,商户,支付方式,备注,来源")
            rows.forEach { appendLine(it) }
        }
        val parsed = StatementParser.parse(csv.toByteArray(Charsets.UTF_8), "multi-bank.csv")
        assertNull(parsed.error)
        val anchorAt = System.currentTimeMillis() + 10_000L
        val previewNow = anchorAt + 2_000L
        val anchors = mapOf(defaultId to 100_000L, bank1 to 50_000L, bank2 to 30_000L)
        val base = ImportConfig(
            fileName = "multi-bank.csv", fileHash = "multi-bank-hash", defaultCashAccountId = defaultId,
            payMethodAccountMap = mapOf("建设银行储蓄卡(0001)" to bank1, "中国银行储蓄卡(0002)" to bank2),
            anchorBalances = anchors, anchorAt = anchorAt, importCreditHistory = true
        )
        // 未映射中国银行时：该行必须标记待选账户，不能悄悄记到默认或建设银行。
        val missingMapCfg = base.copy(payMethodAccountMap = mapOf("建设银行储蓄卡(0001)" to bank1))
        val missingMap = repo.previewStatementImport(parsed, missingMapCfg, previewNow)
        assertEquals(1, missingMap.needAccountCount)
        assertEquals(4, missingMap.importableCount)
        val needRow = missingMap.rows.first { it.action == ImportRowAction.NEED_ACCOUNT }
        assertTrue(needRow.row.payMethod!!.contains("中国银行"))
        assertTrue(needRow.reason.contains("选择实际扣款账户"))
        // 缺少中国银行实际余额时：该行同样标记待填余额，不会被默认账面代替。
        val missingAnchorCfg = base.copy(anchorBalances = mapOf(defaultId to 100_000L, bank1 to 50_000L))
        val missingAnchor = repo.previewStatementImport(parsed, missingAnchorCfg, previewNow)
        assertEquals(1, missingAnchor.needAccountCount)
        assertEquals(4, missingAnchor.importableCount)
        assertTrue(missingAnchor.rows.first { it.action == ImportRowAction.NEED_ACCOUNT }.reason.contains("实际余额"))

        // 正常预览：3 张现金账户分别承接；未关联退款跳过；信用消费仅历史。
        val pv = repo.previewStatementImport(parsed, base, previewNow)
        assertNull(pv.error)
        assertEquals(5, pv.importableCount) // 4 现金 + 1 历史信用
        assertEquals(1, pv.historicalCount)
        assertEquals(1, pv.skipCount)
        assertEquals(0, pv.duplicateCount)
        assertEquals(0, pv.needAccountCount)
        assertEquals(4, pv.todayCashCount)
        assertEquals(1, pv.rows.count { it.action == ImportRowAction.SKIP && it.row.direction.name == "REFUND" })
        assertTrue(pv.rows.first { it.action == ImportRowAction.SKIP }.reason.contains("未找到对应原消费"))
        fun rowName(r: com.monertia.core.importing.StatementRow) = r.merchant ?: r.counterparty ?: ""
        val byMerchant = pv.rows.filter { it.action == ImportRowAction.IMPORT }.associate { rowName(it.row) to it.accountId }
        assertEquals(defaultId, byMerchant["早餐"])
        assertEquals(bank1, byMerchant["京东"])
        assertEquals(bank2, byMerchant["淘宝"])
        assertEquals(bank1, byMerchant["朋友"])

        // 逐行覆盖：把 淘宝（中国银行）改到建设银行；预览按覆盖账户重算涉及账户，应用时不要求 bank2 锚点。
        val taobaoIdx = pv.rows.first { rowName(it.row) == "淘宝" }.index
        val overrideCfg = base.copy(rowAccountOverrides = mapOf(taobaoIdx to bank1))
        val pvOverride = repo.previewStatementImport(parsed, overrideCfg, previewNow)
        assertNull(pvOverride.error)
        assertEquals(0, pvOverride.needAccountCount)
        assertEquals(5, pvOverride.importableCount)
        assertEquals(bank1, pvOverride.rows.first { rowName(it.row) == "淘宝" }.accountId)
        assertFalse(bank2 in pvOverride.usedCashAccountIds) // 本账单不再涉及中国银行
        assertTrue(defaultId in pvOverride.usedCashAccountIds && bank1 in pvOverride.usedCashAccountIds)

        // 正常入账（不覆盖）：三账户、四现金行、历史信用 1、未关联退款未入库。
        val selected = pv.rows.filter { it.action == ImportRowAction.IMPORT || it.action == ImportRowAction.CREDIT_HISTORY }.map { it.index }.toSet()
        val applied = repo.applyStatementImport(parsed, base, selected, previewNow)
        assertEquals(5, applied.imported)
        assertEquals(1, applied.historical)
        assertEquals(4, applied.todayCash)
        assertEquals(0, applied.duplicates)
        assertEquals(0, applied.skipped)
        val b = budget()
        // C = 三个确认锚点合计；今天已花 = 10 + 20 + 30（收入 5 不进额度，未关联退款不入库）。
        assertEquals(180_000L, b.cashCents)
        assertEquals(6_000L, b.spentCents)
        assertEquals(18_600L, b.planCents) // (180000 + 6000) / 10
        assertEquals(12_600L, b.remainingCents) // 18600 - 6000
        assertEquals(0L, b.qBudgetCents) // 历史信用不改 Q/待还
        assertEquals(100_000L, repo.accountDetailView(defaultId, previewNow)!!.balanceCents)
        assertEquals(50_000L, repo.accountDetailView(bank1, previewNow)!!.balanceCents)
        assertEquals(30_000L, repo.accountDetailView(bank2, previewNow)!!.balanceCents)
        val credit = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(0L, credit.debtCents); assertEquals(0L, credit.unbilledCents); assertEquals(0L, credit.obligationCents)
        val allTx = db.transactionDao().getAll()
        assertEquals(0, allTx.count { it.type == TxType.REFUND_CASH.name }) // 未关联退款被跳过，没有误记
        assertEquals(1, allTx.count { it.historicalOnly })
        val anchorSnaps = db.snapshotDao().getAll().filter { it.reason == SnapshotReason.IMPORT_ANCHOR.name }
        assertEquals(3, anchorSnaps.size)
        assertEquals(listOf(30_000L, 50_000L, 100_000L), anchorSnaps.map { it.balanceCents }.sorted())

        // 重复导入幂等
        val repeat = repo.previewStatementImport(parsed, base, previewNow + 500)
        assertTrue(repeat.alreadyImported)
        assertEquals(0, repeat.importableCount)
        assertEquals(5, repeat.duplicateCount)
        assertEquals(1, repeat.skipCount)
        try {
            repo.applyStatementImport(parsed, base, selected, previewNow + 500)
            fail("重复导入不应再写入")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("没有可导入"))
        }
        assertEquals(3, db.snapshotDao().getAll().count { it.reason == SnapshotReason.IMPORT_ANCHOR.name })
        assertEquals(5, db.transactionDao().getAll().size) // 4 现金 + 1 历史信用
        assertEquals(b.cashCents, budget().cashCents)
        assertEquals(b.spentCents, budget().spentCents)
    }

    @Test
    fun todayRowsEarlierThanCycleStartAreNotCountedAgainButAnchorCarriesThem() = runBlocking {
        // 固定相对顺序，凌晨运行也实际覆盖：当日 00:10 的消费早于周期创建和余额锚点。
        val cycle = requireNotNull(db.cycleDao().latestActive())
        val rowAt = java.time.LocalDate.ofEpochDay(cycle.startEpochDay).atStartOfDay(zone).plusMinutes(10)
        val createdAt = maxOf(cycle.createdAt, rowAt.plusMinutes(1).toInstant().toEpochMilli())
        db.cycleDao().update(cycle.copy(createdAt = createdAt))
        val d = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        val t = DateTimeFormatter.ofPattern("HH:mm:ss")
        val csv = "日期,时间,类型,金额,分类,商户,支付方式,备注,来源\n" +
            "${rowAt.toLocalDate().format(d)},${rowAt.format(t)},支出,40.00,餐饮,早起早餐,零钱,早餐,自动\n"
        val parsed = StatementParser.parse(csv.toByteArray(Charsets.UTF_8), "earlier-today.csv")
        assertNull(parsed.error)
        val anchorAt = createdAt + 5_000L
        val previewNow = anchorAt + 1_000L
        val cfg = ImportConfig(
            fileName = "earlier-today.csv", fileHash = "earlier-today-hash", defaultCashAccountId = defaultId,
            anchorBalances = mapOf(defaultId to 90_000L), anchorAt = anchorAt, importCreditHistory = true
        )
        val pv = repo.previewStatementImport(parsed, cfg, previewNow)
        assertNull(pv.error)
        assertEquals(1, pv.importableCount)
        assertEquals("周期开始前（今天更早）的行不计入今日已花", 0, pv.todayCashCount)
        val applied = repo.applyStatementImport(parsed, cfg, pv.rows.filter { it.action == ImportRowAction.IMPORT }.map { it.index }.toSet(), previewNow)
        assertEquals(1, applied.imported)
        assertEquals(0, applied.todayCash)
        val b = budget()
        // 这笔 40 元已体现在用户确认的 90000 余额锚点里；今日已花仍为 0，不会在锚点上再扣一次，也不虚增今日已花。
        assertEquals(90_000L, b.cashCents)
        assertEquals(0L, b.spentCents)
        assertEquals(9_000L, b.planCents) // 90000/10
        assertEquals(9_000L, b.remainingCents)
        assertEquals(90_000L, repo.accountDetailView(defaultId, previewNow)!!.balanceCents)
        // 该笔仍进入账本/近期流水，可查、可改；只是不计入本周期今日已花。
        assertEquals(1, repo.ledgerPage(LedgerFilter(), null, null, 10).items.size)
    }

    private fun statement(vararg amounts: Long) = ParsedStatement(StatementChannel.WECHAT,
        amounts.mapIndexed { i, amount ->
            StatementRow(StatementChannel.WECHAT, "wechat", "order-$i", now + 95_000L + i,
                amount, StatementDirection.EXPENSE, merchant = "商户$i")
        })

    private fun config(balance: Long = 97_600L) = ImportConfig("billing.csv", "billing", defaultId,
        anchorBalances = mapOf(defaultId to balance), anchorAt = now + 100_000L)

    private fun fix(id: Long) = ImportResolution(transactionId = id, correct = true)

    @Test fun m894ExpenseFixLinksWithoutNewDebitAndUndoReturnsOriginal() = runBlocking {
        val cfg = config()
        val file = statement(1800)
        val tx = repo.addManualExpense(2000, defaultId, now + 5000, "商户0", "保留备注", "餐饮")
        repo.refresh(cfg.anchorAt)
        val before = budget()
        val oldPost = db.transactionDao().postingsFor(tx)
        val original = db.transactionDao().getById(tx)!!
        val pv = repo.previewStatementImport(file, cfg, cfg.anchorAt)
        assertNotNull(pv.rows.single().differences.single().correction)
        assertFalse(pv.rows.single().preselected)
        val result = repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv, mapOf(0 to fix(tx)))
        assertEquals(1, result.corrected)
        assertEquals(0, result.imported)
        assertEquals(0, result.linked)
        assertNull(result.anchorAt)
        val edited = db.transactionDao().getAll().single()
        assertEquals(tx, edited.id)
        assertEquals(1800L, edited.amountCents)
        assertEquals(original.occurredAt, edited.occurredAt)
        assertEquals(original.note, edited.note)
        assertEquals(original.category, edited.category)
        assertEquals(-1800L, db.transactionDao().postingsFor(tx).single().amountCents)
        assertEquals(1800L, db.transactionDao().allocationsFor(tx).single().amountCents)
        assertEquals(before.cashCents + 200, budget().cashCents)
        assertEquals(before.spentCents - 200, budget().spentCents)
        assertEquals(tx, db.externalRefDao().getAll().single().txId)
        assertEquals(StatementCheck.RECORDED, repo.previewStatementImport(file, cfg).rows.single().check)
        repo.undoStatementImport(result.undoToken!!, cfg.anchorAt)
        assertEquals(oldPost, db.transactionDao().postingsFor(tx))
        assertEquals(2000L, db.transactionDao().getById(tx)!!.amountCents)
        assertEquals(original.fundingAccountId, db.transactionDao().getById(tx)!!.fundingAccountId)
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        assertTrue(db.externalRefDao().getAll().isEmpty())
        assertTrue(db.txSourceDao().getForTx(tx).isEmpty())
        assertEquals(2, db.transactionRevisionDao().forTx(tx).size)
    }

    @Test fun m894ExistingOrderMovesAccountAndPreservesReferenceIdentity() = runBlocking {
        val cfg = config(98_000)
        repo.applyStatementImport(statement(2000), cfg, setOf(0), cfg.anchorAt)
        val ref = db.externalRefDao().getAll().single()
        val sources = db.txSourceDao().getForTx(ref.txId)
        val next = cfg.copy(anchorBalances = cfg.anchorBalances + (bank1 to 0L), rowAccountOverrides = mapOf(0 to bank1))
        val file = statement(1800)
        val pv = repo.previewStatementImport(file, next, cfg.anchorAt)
        val row = pv.rows.single()
        assertTrue(row.needsReview && !row.preselected)
        assertTrue(row.differences.single().correction!!.accountChanged)
        val result = repo.applyStatementImport(file, next, setOf(0), cfg.anchorAt, pv, mapOf(0 to fix(ref.txId)))
        assertEquals(ref.copy(accountId = bank1), db.externalRefDao().getAll().single())
        assertEquals(bank1, db.transactionDao().postingsFor(ref.txId).single().accountId)
        assertEquals(sources, db.txSourceDao().getForTx(ref.txId))
        assertEquals(StatementCheck.RECORDED, repo.previewStatementImport(file, next).rows.single().check)
        repo.undoStatementImport(result.undoToken!!, cfg.anchorAt)
        assertEquals(ref, db.externalRefDao().getAll().single())
        assertEquals(defaultId, db.transactionDao().postingsFor(ref.txId).single().accountId)
        assertEquals(2000L, db.transactionDao().getAll().single().amountCents)
        assertEquals(98_000L, budget().cashCents)
    }

    @Test fun m894IncomeAndNewExpenseUndoTogether() = runBlocking {
        val cfg = config(100_700)
        val income = repo.addManualIncome(800, defaultId, now + 3000, "商户0")
        val rows = statement(1000, 300).rows
        val file = ParsedStatement(StatementChannel.WECHAT,
            listOf(rows.first().copy(direction = StatementDirection.INCOME), rows.last()))
        val pv = repo.previewStatementImport(file, cfg, cfg.anchorAt)
        val result = repo.applyStatementImport(file, cfg, setOf(0, 1), cfg.anchorAt, pv, mapOf(0 to fix(income)))
        assertEquals(1, result.corrected)
        assertEquals(1, result.imported)
        assertEquals(1000L, db.transactionDao().postingsFor(income).single().amountCents)
        assertEquals(100_700L, budget().cashCents)
        repo.undoStatementImport(result.undoToken!!, cfg.anchorAt)
        assertEquals(100_800L, budget().cashCents)
        assertEquals(800L, db.transactionDao().getAll().single { it.status == "POSTED" }.amountCents)
        assertTrue(db.externalRefDao().getAll().isEmpty())
    }

    @Test fun m894AccountOnlyPreservesTotalAndStaleUndoStops() = runBlocking {
        val cfg = config()
        val tx = repo.addManualExpense(900, bank1, now + 5000)
        val file = statement(900)
        repo.refresh(cfg.anchorAt)
        val before = budget()
        val pv = repo.previewStatementImport(file, cfg, cfg.anchorAt)
        val choice = pv.rows.single().differences.single().correction!!
        assertTrue(choice.accountChanged)
        val result = repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv, mapOf(0 to fix(tx)))
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(before.spentCents, budget().spentCents)
        assertEquals(defaultId, db.transactionDao().postingsFor(tx).single().accountId)
        assertEquals(defaultId, db.externalRefDao().getAll().single().accountId)
        repo.addManualExpense(100, defaultId, now + 6000)
        assertTrue(runCatching { repo.undoStatementImport(result.undoToken!!, cfg.anchorAt) }.isFailure)
        assertEquals(defaultId, db.transactionDao().postingsFor(tx).single().accountId)
        assertEquals(tx, db.externalRefDao().getAll().single().txId)
    }

    @Test fun m894ReversedAndDirectionMismatchAreReadOnly() = runBlocking {
        val cfg = config()
        val file = statement(900)
        repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt)
        val tx = db.externalRefDao().getAll().single().txId
        val wrong = ParsedStatement(StatementChannel.WECHAT, listOf(file.rows.single().copy(direction = StatementDirection.INCOME)))
        suspend fun blocked(statement: ParsedStatement) {
            val pv = repo.previewStatementImport(statement, cfg, cfg.anchorAt)
            assertNull(pv.rows.single().differences.single().correction)
            assertTrue(runCatching { repo.applyStatementImport(statement, cfg, setOf(0), cfg.anchorAt, pv,
                mapOf(0 to fix(tx))) }.isFailure)
        }
        blocked(wrong)
        repo.reverseTransaction(tx, "测试撤销")
        blocked(statement(1000))
        assertEquals("REVERSED", db.transactionDao().getById(tx)!!.status)
    }

    @Test fun m894CannotForceCorrectionOrUseStaleChoice() = runBlocking {
        val id = repo.addManualExpense(2000, defaultId, now + 2000, "商户0")
        val cfg = config()
        val file = statement(1800, 2000)
        val pv = repo.previewStatementImport(file, cfg)
        suspend fun attempt(decisions: Map<Int, ImportResolution>) = runCatching {
            repo.applyStatementImport(file, cfg, decisions.keys, cfg.anchorAt, pv, decisions)
        }.isFailure
        assertTrue(attempt(mapOf(0 to fix(id), 1 to ImportResolution(id))))
        assertTrue(attempt(mapOf(0 to fix(id + 1))))
        assertTrue(attempt(mapOf(1 to fix(id))))
        assertTrue(attempt(mapOf(0 to fix(id).copy(pendingIds = setOf(42L)))))
        repo.addManualExpense(300, defaultId, now + 5000)
        assertTrue(attempt(mapOf(0 to fix(id))))
        assertEquals(2000L, db.transactionDao().getById(id)!!.amountCents)
        assertTrue(db.externalRefDao().getAll().isEmpty())
        assertTrue(db.importBatchDao().getAll().isEmpty())
    }

    @Test fun m893DistinctOrderIdsExcludeAmountWarningsButNotCrossPlatform() = runBlocking {
        val cfg = config()
        repo.applyStatementImport(statement(1800), cfg, setOf(0), cfg.anchorAt)
        val other = statement(1900).rows.single().copy(orderId = "different", dedupeKey = "different")
        val next = ParsedStatement(StatementChannel.WECHAT, listOf(other))
        val otherConfig = cfg.copy(fileHash = "next")
        assertEquals(StatementCheck.MISSING, repo.previewStatementImport(next, otherConfig).rows.single().check)
        val alipay = ParsedStatement(StatementChannel.ALIPAY, listOf(other.copy(
            channel = StatementChannel.ALIPAY, sourceSystem = "alipay")))
        assertEquals(StatementCheck.DIFFERENCE, repo.previewStatementImport(alipay, otherConfig).rows.single().check)
    }

    @Test fun m893ConflictingFileDoesNotChooseFirstOrder() = runBlocking {
        val file = ParsedStatement(StatementChannel.WECHAT,
            listOf(statement(1800).rows.single(), statement(1900).rows.single()))
        val rows = repo.previewStatementImport(file, config()).rows
        assertTrue(rows.all { it.action == ImportRowAction.SKIP && !it.preselected && it.reason.contains("冲突") })
        assertTrue(runCatching { repo.applyStatementImport(file, config(), setOf(0)) }.isFailure)
        assertTrue(db.transactionDao().getAll().isEmpty())
    }

    @Test fun m893DifferenceBlocksSilentImportAndWrongLink() = runBlocking {
        val file = statement(1800)
        val cfg = config()
        val tx = repo.addManualExpense(2000, defaultId, now + 5000, merchant = "商 户0")
        val before = budget()
        val preview = repo.previewStatementImport(file, cfg)
        val row = preview.rows.single()
        assertEquals(StatementCheck.DIFFERENCE, row.check)
        assertEquals(2000L, row.differences.single().cents)
        assertFalse(row.preselected)
        assertTrue(row.candidates.isEmpty())
        assertTrue(runCatching { repo.applyStatementImport(file, cfg, setOf(0)) }.isFailure)
        assertTrue(runCatching { repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, preview,
            mapOf(0 to ImportResolution(tx))) }.isFailure)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(before.cashCents, budget().cashCents)
        assertTrue(db.externalRefDao().getAll().isEmpty())
        repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, preview, mapOf(0 to ImportResolution()))
        assertEquals(2, db.transactionDao().getAll().size)
    }

    @Test fun m893RecordedOrderChangedAmountAndReversalRemainBlocked() = runBlocking {
        val cfg = config()
        val file = statement(900)
        repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt)
        val tx = db.transactionDao().getAll().single().id
        val same = repo.previewStatementImport(file, cfg).rows.single()
        assertEquals(StatementCheck.RECORDED, same.check)
        assertEquals(tx, same.recordedId)
        val changed = repo.previewStatementImport(statement(901), cfg).rows.single()
        assertEquals(StatementCheck.DIFFERENCE, changed.check)
        assertEquals(ImportRowAction.DUPLICATE, changed.action)
        assertEquals(900L, changed.differences.single().cents)
        assertFalse(changed.preselected)
        assertTrue(runCatching { repo.applyStatementImport(statement(901), cfg, setOf(0)) }.isFailure)
        repo.reverseTransaction(tx, "撤销错误流水")
        val reversed = repo.previewStatementImport(file, cfg).rows.single()
        assertTrue(reversed.differences.single().reason.contains("撤销"))
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test fun m893AccountMismatchNeedsReviewAndRemappingFindsExact() = runBlocking {
        val cfg = config()
        val file = statement(300)
        val tx = repo.addManualExpense(300, bank1, now + 5000)
        val row = repo.previewStatementImport(file, cfg).rows.single()
        assertTrue(row.differences.single().reason.contains("账户"))
        assertFalse(row.preselected)
        val fixed = repo.previewStatementImport(file, cfg.copy(rowAccountOverrides = mapOf(0 to bank1),
            anchorBalances = cfg.anchorBalances + (bank1 to 0L))).rows.single()
        assertEquals(StatementCheck.REVIEW, fixed.check)
        assertEquals(tx, fixed.candidates.single().id)
        assertTrue(fixed.differences.isEmpty())
    }

    @Test fun m893PendingAndMerchantWindowsAndOppositeDirection() = runBlocking {
        val cfg = config()
        val file = statement(1100, 1200, 1300, 1400, 1500)
        val at = file.rows.first().occurredAt
        repo.addManualExpense(700, defaultId, at + 120_000, merchant = "商户0")
        repo.addManualExpense(710, defaultId, at + 120_002, merchant = "商户1")
        repo.addManualIncome(1300, defaultId, at, merchant = "商户2")
        for (index in 3..4) db.pendingDao().insert(PendingEventEntity(kind = "AMOUNT_MISSING_PAYMENT",
            status = "WAITING_FOR_AMOUNT", directionHint = "EXPENSE", title = "", text = "",
            sourcePackage = "com.tencent.mm", counterparty = "商户$index",
            occurredAt = at + index + 180_000L + (index - 3), discoveredAt = now))
        val rows = repo.previewStatementImport(file, cfg).rows
        assertEquals(listOf(StatementCheck.DIFFERENCE, StatementCheck.MISSING, StatementCheck.MISSING,
            StatementCheck.DIFFERENCE, StatementCheck.MISSING), rows.map { it.check })
        assertTrue(rows[3].differences.single().pending)
        assertNull(rows[3].differences.single().cents)
        assertEquals(listOf(1, 2, 4), rows.filter { it.preselected }.map { it.index })
    }

    @Test fun m893ExactAndDifferenceCoexistAndStaleCannotWrite() = runBlocking {
        val cfg = config()
        val file = statement(1000)
        val exact = repo.addManualExpense(1000, defaultId, now + 1000)
        val other = repo.addManualExpense(999, defaultId, now + 2000, merchant = "商户0")
        val preview = repo.previewStatementImport(file, cfg)
        val row = preview.rows.single()
        assertEquals(exact, row.candidates.single().id)
        assertEquals(other, row.differences.single().id)
        assertFalse(row.preselected)
        repo.reverseTransaction(other, "误记")
        assertTrue(runCatching { repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, preview,
            mapOf(0 to ImportResolution(exact))) }.isFailure)
        assertTrue(db.externalRefDao().getAll().isEmpty())
    }

    @Test fun m892MoveAndRestoreImportedOrderUnderBalanceSnapshot() = runBlocking {
        val time = System.currentTimeMillis()
        val manual = repo.addManualExpense(1200, defaultId, time)
        val cfg = config().copy(anchorAt = System.currentTimeMillis())
        val file = ParsedStatement(StatementChannel.WECHAT,
            listOf(statement(1200).rows.single().copy(occurredAt = time)))
        val preview = repo.previewStatementImport(file, cfg)
        repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, preview, mapOf(0 to ImportResolution()))
        val imported = db.externalRefDao().getAll().single().txId
        val before = budget()
        val pair = repo.duplicates().pairs.single()
        assertTrue(pair.first.covered && pair.second.covered)
        repo.mergeDuplicate(pair, manual)
        assertEquals(manual, db.externalRefDao().getAll().single().txId)
        assertEquals(before.cashCents, budget().cashCents)
        assertEquals(ImportRowAction.DUPLICATE, repo.previewStatementImport(file, cfg.copy(fileHash = "again")).rows.single().action)
        repo.undoMerge(repo.duplicates().undo!!)
        assertEquals(imported, db.externalRefDao().getAll().single().txId)
        assertEquals(before.cashCents, budget().cashCents)
    }

    @Test fun m891ImportedWechatThenBankNoticeDoesNotChargeTwice() = runBlocking {
        val cfg = config(98_800)
        val file = statement(1200)
        val result = repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt)
        val tx = db.transactionDao().getAll().single().id
        val notice = com.monertia.core.notification.CapturedNotification(
            "com.icbc", "bank-891", now, now, "交易通知", "快捷支付支出人民币12.00")
        val row = repo.previewRecovery(listOf(notice)).rows.single()
        repo.recoverVisible(row, notice, null) { true }
        val id = db.pendingDao().getAll().single().id
        val review = repo.previewPendingReview(id)
        assertTrue(review.candidates.single().description.contains("账单导入"))
        repo.linkPendingReview(review, tx)
        assertEquals(tx, db.notificationDao().getAll().single().linkedTxId)
        assertEquals(1, db.externalRefDao().getAll().size)
        assertEquals(1, db.transactionDao().getAll().size)
        repo.refresh(cfg.anchorAt)
        assertEquals(98_800L, budget().cashCents)
        assertTrue(runCatching { repo.undoStatementImport(result.undoToken!!, cfg.anchorAt) }.isFailure)
    }

    @Test fun pendingIsConsumedOnceAndRestoredOnUndo() = runBlocking {
        val pending = db.pendingDao().insert(PendingEventEntity(kind = "AMBIGUOUS_MATCH",
            status = "WAITING_FOR_CLASSIFICATION", directionHint = "EXPENSE", title = "", text = "",
            sourcePackage = "com.tencent.mm", occurredAt = now, discoveredAt = now, knownAmountCents = 1421))
        val file = statement(1421)
        val cfg = config(98_579)
        val pv = repo.previewStatementImport(file, cfg)
        assertTrue(pv.rows.single().candidates.single().pending)
        val result = repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv,
            mapOf(0 to ImportResolution(pendingIds = setOf(pending))))
        assertEquals(1, result.resolved)
        assertEquals(98_579L, budget().cashCents)
        val tx = db.pendingDao().getById(pending)!!.resolvedTxId!!
        assertEquals(tx, repo.confirmPending(pending, PendingConfirmRequest()))
        assertEquals(1, db.transactionDao().getAll().size)
        repo.undoStatementImport(result.undoToken!!, cfg.anchorAt)
        assertEquals("WAITING_FOR_CLASSIFICATION", db.pendingDao().getById(pending)!!.status)
        assertNull(db.pendingDao().getById(pending)!!.resolvedTxId)
        assertEquals(100_000L, budget().cashCents)
    }

    @Test fun separateNearPaymentsAndBlockOverlappingOrder() = runBlocking {
        repo.addManualExpense(1200, defaultId, now + 5000)
        val file = statement(1200)
        val cfg = config()
        val pv = repo.previewStatementImport(file, cfg)
        assertEquals(1, pv.rows.single().candidates.size)
        assertTrue(runCatching { repo.applyStatementImport(file, cfg, setOf(0)) }.isFailure)
        repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv, mapOf(0 to ImportResolution()))
        assertEquals(97_600L, budget().cashCents)
        assertEquals(2, db.transactionDao().getAll().size)
        val more = repo.previewStatementImport(statement(1200, 321), cfg.copy(fileName = "other", fileHash = "new"))
        assertEquals(ImportRowAction.DUPLICATE, more.rows.first().action)
        assertEquals(ImportRowAction.IMPORT, more.rows.last().action)
    }

    @Test fun mixedReviewUndoPreservesManualAndBalances() = runBlocking {
        val id = repo.addManualExpense(1200, defaultId, now + 5000)
        val before = db.transactionDao().getById(id)
        val file = statement(1200, 700)
        val cfg = config(98_100)
        val pv = repo.previewStatementImport(file, cfg)
        val result = repo.applyStatementImport(file, cfg, setOf(0, 1), cfg.anchorAt, pv, mapOf(0 to ImportResolution(id)))
        assertEquals(1, result.linked)
        assertEquals(1, result.imported)
        assertEquals(98_100L, budget().cashCents)
        assertEquals(2, db.externalRefDao().getAll().size)
        repo.undoStatementImport(repo.importRecords().single().undoToken!!, cfg.anchorAt)
        assertEquals(before, db.transactionDao().getById(id))
        assertEquals(98_800L, budget().cashCents)
        assertTrue(db.externalRefDao().getAll().isEmpty())
        assertTrue(repo.importRecords().isEmpty())
        assertTrue(db.snapshotDao().getAll().none { it.reason == "IMPORT_ANCHOR" })
    }

    @Test fun linkOnlyThenSupplementAndUndoLatestOnly() = runBlocking {
        val id = repo.addManualExpense(1200, defaultId, now + 5000)
        val file = statement(1200, 700)
        val cfg = config(98_100)
        val pv = repo.previewStatementImport(file, cfg)
        val first = repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv, mapOf(0 to ImportResolution(id)))
        assertNull(first.anchorAt)
        assertEquals(98_800L, budget().cashCents)
        val next = repo.applyStatementImport(file, cfg, setOf(1), cfg.anchorAt, repo.previewStatementImport(file, cfg))
        assertEquals(98_100L, budget().cashCents)
        assertTrue(runCatching { repo.undoStatementImport(first.undoToken!!) }.isFailure)
        repo.undoStatementImport(next.undoToken!!, cfg.anchorAt)
        assertEquals(98_800L, budget().cashCents)
        assertEquals(id, db.externalRefDao().getAll().single().txId)
        assertNull(repo.importRecords().single().anchorAt)
    }

    @Test fun stalePreviewAndSharedCandidateCannotPartiallyWrite() = runBlocking {
        val id = repo.addManualExpense(1200, defaultId, now + 5000)
        val file = statement(1200, 1200)
        val cfg = config()
        val pv = repo.previewStatementImport(file, cfg)
        val both = mapOf(0 to ImportResolution(id), 1 to ImportResolution(id))
        assertTrue(runCatching { repo.applyStatementImport(file, cfg, setOf(0, 1), cfg.anchorAt, pv, both) }.isFailure)
        repo.addManualExpense(1200, defaultId, now + 6000)
        assertEquals(2, repo.previewStatementImport(file, cfg).rows.first().candidates.size)
        assertTrue(runCatching { repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv, both) }.isFailure)
        assertTrue(db.externalRefDao().getAll().isEmpty())
        assertTrue(repo.importRecords().isEmpty())
    }

    @Test fun crossPlatformAndSmsCanShareOneTransactionButUndoStopsAfterEdit() = runBlocking {
        val cfg = config(98_800)
        val row = statement(1200)
        repo.applyStatementImport(row, cfg, setOf(0), cfg.anchorAt)
        val tx = db.transactionDao().getAll().single().id
        val pending = db.pendingDao().insert(PendingEventEntity(kind = "AMBIGUOUS_MATCH",
            status = "WAITING_FOR_CLASSIFICATION", directionHint = "EXPENSE", title = "", text = "",
            sourcePackage = "sms", occurredAt = now, discoveredAt = now, knownAmountCents = 1200))
        val alipay = ParsedStatement(StatementChannel.ALIPAY, listOf(row.rows.single().copy(
            channel = StatementChannel.ALIPAY, sourceSystem = "alipay")))
        val preview = repo.previewStatementImport(alipay, cfg, cfg.anchorAt)
        val candidates = preview.rows.single().candidates
        assertEquals(tx, candidates.single { !it.pending }.id)
        assertTrue(candidates.single { it.pending }.description.contains("短信"))
        val applied = repo.applyStatementImport(alipay, cfg, setOf(0), cfg.anchorAt, preview,
            mapOf(0 to ImportResolution(tx, setOf(pending))))
        assertEquals(0, applied.imported)
        assertEquals(1, applied.linked)
        assertEquals(1, applied.resolved)
        assertEquals(tx, db.pendingDao().getById(pending)!!.resolvedTxId)
        assertEquals(98_800L, budget().cashCents)
        repo.addManualExpense(300, defaultId, cfg.anchorAt + 1000)
        assertTrue(runCatching { repo.undoStatementImport(applied.undoToken!!) }.isFailure)
        assertEquals(2, db.externalRefDao().getAll().size)
    }

    @Test fun duplicateOrderWithinFileAndAcrossAccountsIsBlocked() = runBlocking {
        val row = statement(1200).rows.single()
        val file = ParsedStatement(StatementChannel.WECHAT, listOf(row, row))
        val cfg = config().copy(anchorBalances = mapOf(defaultId to 98_800L, bank1 to 100L),
            rowAccountOverrides = mapOf(1 to bank1))
        val pv = repo.previewStatementImport(file, cfg)
        assertEquals(ImportRowAction.DUPLICATE, pv.rows.last().action)
        repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, pv)
        val renamed = cfg.copy(fileName = "renamed.csv", rowAccountOverrides = mapOf(0 to bank1))
        assertEquals(2, repo.previewStatementImport(file, renamed).duplicateCount)
    }

    @Test fun manualRecoveryLinksOrderOnceWithoutInventingNotifications() = runBlocking {
        val id = repo.addManualExpense(1200, defaultId, now + 5000)
        val file = statement(1200)
        val cfg = config(98_800)
        val preview = repo.previewStatementImport(file, cfg)
        assertEquals(id, preview.rows.single().candidates.single().id)
        val result = repo.applyStatementImport(file, cfg, setOf(0), cfg.anchorAt, preview, mapOf(0 to ImportResolution(id)))
        assertEquals(1, result.linked)
        assertEquals(0, result.imported)
        assertEquals(98_800L, budget().cashCents)
        assertEquals(1200L, budget().spentCents)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(1, repo.previewStatementImport(file, cfg).duplicateCount)
        assertTrue(db.notificationDao().getAll().isEmpty())
        assertTrue(db.pendingDao().getAll().isEmpty())
    }

    @Test fun reminderMinimumPersistsAndDoesNotFilterConfirmedPayments() = runBlocking {
        assertEquals(0L, repo.dashboard.value.reminderMinimumCents)
        assertTrue(runCatching { repo.setReminderMinimum(-1L) }.isFailure)
        repo.setReminderMinimum(1000)
        val fresh = MonertiaRepository(db, zone)
        fresh.refresh()
        assertEquals(1000L, fresh.dashboard.value.reminderMinimumCents)
        val start = budget().cashCents
        for (amount in listOf(900L, 1000L)) {
            val at = System.currentTimeMillis()
            val pid = db.pendingDao().insert(PendingEventEntity(kind = "AMBIGUOUS_MATCH",
                status = "WAITING_FOR_CLASSIFICATION", directionHint = "EXPENSE", title = "", text = "",
                sourcePackage = "com.tencent.mm", occurredAt = at, discoveredAt = at, knownAmountCents = amount))
            fresh.refresh()
            assertEquals(amount == 1000L, fresh.dashboard.value.allowsReminder(fresh.dashboard.value.pending.single().amountCents))
            val tx = fresh.confirmPending(pid, PendingConfirmRequest(amountCents = amount,
                classification = com.monertia.core.notification.PendingClassification.EXPENSE, cashAccountId = defaultId))
            assertEquals(tx, fresh.dashboard.value.pendingHistory.single { it.id == pid }.resolvedTxId)
        }
        assertEquals(start - 1900, fresh.dashboard.value.budget!!.cashCents)
        assertEquals(1900L, fresh.dashboard.value.budget!!.spentCents)
        assertTrue(fresh.dashboard.value.pending.isEmpty())
        assertEquals(2, db.transactionDao().getAll().size)
    }
}
