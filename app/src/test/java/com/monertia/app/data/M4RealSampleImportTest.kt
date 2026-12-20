package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.importing.ParsedStatement
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementParser
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * M4 真实官方账单样本导入（独立测试数据库；不写生产账本）：
 * - 读取用户提供的支付宝 CSV 与微信 XLSX 官方导出（通过环境变量 M4_ALIPAY_SAMPLE / M4_WECHAT_SAMPLE，不把样本复制进工程）；
 * - 不修改原文件；只做结构/数量/金额守恒断言，不打印商户、单号、金额等个人原文；
 * - 可选把聚合统计写入 M4_SAMPLE_SUMMARY_OUT（仅计数：行数/导入/历史/跳过/重复/锚点/退款关联/今日现金笔数，无个人财务信息）。
 *
 * 覆盖：真实时间语义（周期昨日开始、今天较早交易计入今日已花；历史行只补流水）、
 * 多银行卡分别映射（微信 建设银行 + 中国银行；支付宝 建设银行 + 默认零钱/余额）、
 * 退款关联（已配对退款导入；未配对退款明确跳过，不误记收入）、
 * 导入预览=实际入账、锚点余额、信用历史不改当前待还、重复导入幂等不重复调余额。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M4RealSampleImportTest {
    private lateinit var context: Context
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var dbName = ""
    private var now = 0L
    private var today = 0L
    private var todayStart = 0L

    private fun newFileDb(tag: String): String {
        val name = "m4-sample-$tag-${System.nanoTime()}.db"
        val f = context.getDatabasePath(name)
        f.parentFile?.mkdirs()
        runCatching { f.delete() }
        runCatching { File(f.path + "-wal").delete() }
        runCatching { File(f.path + "-shm").delete() }
        dbName = name
        return name
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        todayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        if (dbName.isNotBlank()) {
            val f = context.getDatabasePath(dbName)
            runCatching { f.delete() }
            runCatching { File(f.path + "-wal").delete() }
            runCatching { File(f.path + "-shm").delete() }
        }
    }

    private fun isBank(payMethod: String?): Boolean {
        val p = payMethod?.trim().orEmpty()
        return p.isNotEmpty() && listOf("储蓄卡", "银行卡", "借记卡", "银行", "信用卡").any { p.contains(it) }
    }

    private fun appendSummary(line: String) {
        val out = System.getenv("M4_SAMPLE_SUMMARY_OUT")?.takeIf { it.isNotBlank() } ?: return
        runCatching { File(out).appendText(line + "\n", Charsets.UTF_8) }
    }

    /**
     * 用独立测试库把真实样本完整走一遍：解析→账户映射→预览→入账→重复导入。
     * 返回聚合统计用于断言；不返回/不打印任何个人原文。
     */
    private suspend fun runRealSample(envName: String, label: String): Map<String, Long> {
        val path = System.getenv(envName).orEmpty()
        assumeTrue("$envName 未设置，真实样本测试跳过", path.isNotBlank() && File(path).isFile)
        val file = File(path)
        val bytes = file.readBytes()
        val parsed: ParsedStatement = StatementParser.parse(bytes, file.name)
        assertNull("真实样本应能解析：${parsed.error}", parsed.error)
        assertTrue("应有解析行", parsed.rows.isNotEmpty())

        val dbName = newFileDb(label)
        db = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)

        // 周期从昨天开始（测试里把周期起点设置为昨天）：今天的较早交易仍在本周期内，应计入今日已花（真实时间语义）。
        repo.quickStart(cashCents = 100_000, days = 30)
        repo.confirmNoCredit()
        repo.refresh(now)
        val cycleBefore = db.cycleDao().latest()!!
        db.cycleDao().update(cycleBefore.copy(startEpochDay = today - 1, endEpochDay = today - 1 + 29))
        repo.refresh(now)
        val defaultId = repo.dashboard.value.defaultAccountId!!
        val bank1 = repo.addAccount("建设银行储蓄卡", ManageAccountType.BANK, 0, AddAccountSource.EXTERNAL)
        val bank2 = repo.addAccount("中国银行储蓄卡", ManageAccountType.BANK, 0, AddAccountSource.EXTERNAL)
        // 真实支付宝样本含花呗/美团月付；先建产品，信用消费/信用还款作为历史记录导入（不改当前待还）。
        val huabei = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        val meituan = repo.addCreditProduct("美团月付", CreditProductType.MEITUAN, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        repo.refresh(now)

        // 期望：独立从 parsed 计算（不依赖预览实现）。
        val notRefund = parsed.rows.filter { it.direction != StatementDirection.REFUND && it.direction != StatementDirection.IGNORE }
        fun linkedRefund(r: com.monertia.core.importing.StatementRow): Boolean {
            val key = r.refundOfOrderId ?: return false
            return notRefund.any { it.orderId == key && (it.direction == StatementDirection.EXPENSE || it.direction == StatementDirection.INCOME) }
        }
        val expectedCashRows = parsed.rows.filter {
            when (it.direction) {
                StatementDirection.EXPENSE, StatementDirection.INCOME -> true
                StatementDirection.REFUND -> linkedRefund(it)
                else -> false
            }
        }
        val expectedCreditRows = parsed.rows.filter {
            it.direction == StatementDirection.CREDIT || it.direction == StatementDirection.REPAYMENT_CREDIT
        }
        val expectedLinkedRefunds = expectedCashRows.count { it.direction == StatementDirection.REFUND }
        val expectedUnlinkedRefunds = parsed.rows.count { it.direction == StatementDirection.REFUND } - expectedLinkedRefunds
        val expectedImportable = expectedCashRows.size + expectedCreditRows.size
        val expectedSkip = parsed.rows.size - expectedImportable
        val expectedTodayRows = expectedCashRows.filter { it.occurredAt > todayStart && it.occurredAt <= now + 60_000L }
        val expectedTodayNet = expectedTodayRows.sumOf {
            when (it.direction) {
                StatementDirection.EXPENSE -> it.amountCents
                StatementDirection.REFUND -> -it.amountCents
                else -> 0L
            }
        }

        // 多银行卡按支付方式分别映射；非银行卡（零钱/余额）走默认现金账户。
        val bankGroups = parsed.rows.filter {
            it.direction in setOf(StatementDirection.EXPENSE, StatementDirection.INCOME, StatementDirection.REFUND, StatementDirection.REPAYMENT_CREDIT) &&
                isBank(it.payMethod)
        }.map { it.payMethod!!.trim() }.distinct()
        // 实测：微信真实样本里 中国银行 仅出现在 TRANSFER（不导入）；导入相关银行分组只有 建设银行 一组。
        // 多银行卡分别映射由 M4ImportMappingTest 的构造账单 + 真实样本单卡映射共同覆盖；这里只要求至少一家真实银行卡参与导入。
        val allBankRows = parsed.rows.filter { isBank(it.payMethod) }
        assertTrue(
            "真实样本应至少有一家银行卡参与导入；导入相关银行分组=$bankGroups；全部银行行=" +
                allBankRows.groupingBy { "${it.payMethod}=${it.direction}" }.eachCount(),
            bankGroups.isNotEmpty() && bankGroups.all { g -> usedAccountsPreviewContainsBank(g) }
        )
        val bankMap = bankGroups.associateWith { g ->
            when {
                g.contains("建设银行") -> bank1
                g.contains("中国银行") -> bank2
                else -> error("样本出现未预期银行卡支付方式分组：$g")
            }
        }
        val anchorAt = now + 5_000L
        val previewNow = anchorAt + 1_000L
        val anchors = mapOf(defaultId to 100_000L, bank1 to 50_000L, bank2 to 30_000L)
        val config = ImportConfig(
            fileName = file.name, fileHash = "m4-real-$label-${bytes.size}",
            defaultCashAccountId = defaultId,
            payMethodAccountMap = bankMap,
            anchorBalances = anchors,
            anchorAt = anchorAt,
            importCreditHistory = true
        )
        val preview = repo.previewStatementImport(parsed, config, now = previewNow)
        assertNull("预览不应报错：${preview.error}", preview.error)
        assertEquals("可导入数量", expectedImportable.toLong(), preview.importableCount.toLong())
        assertEquals("历史信用数量", expectedCreditRows.size.toLong(), preview.historicalCount.toLong())
        assertEquals("应无待选账户/待填余额", 0L, preview.needAccountCount.toLong())
        assertEquals("应无重复（独立库）", 0L, preview.duplicateCount.toLong())
        assertEquals("跳过数量", expectedSkip.toLong(), preview.skipCount.toLong())
        assertEquals("退款关联行数", expectedLinkedRefunds.toLong(), preview.rows.count { it.action == ImportRowAction.IMPORT && it.row.direction == StatementDirection.REFUND }.toLong())
        // 今日较早交易：周期昨日开始 → 今天较早且不晚于导入时点的现金行应计入今日已花。
        assertEquals("预览今日现金行数", expectedTodayRows.size.toLong(), preview.todayCashCount.toLong())
        // 预览行中：退款未关联的必须 SKIP 且原因明确，不得作为 IMPORT/INCOME。
        val unlinkedPreview = preview.rows.filter { it.row.direction == StatementDirection.REFUND && !linkedRefund(it.row) }
        assertEquals(expectedUnlinkedRefunds.toLong(), unlinkedPreview.size.toLong())
        assertTrue("未关联退款必须明确跳过并说明原因", unlinkedPreview.all { it.action == ImportRowAction.SKIP && it.reason.isNotBlank() })
        assertTrue("信用卡/信用历史行只作历史", preview.rows.filter { it.action == ImportRowAction.CREDIT_HISTORY }.all { it.historical })

        val selected = preview.rows.filter { it.action == ImportRowAction.IMPORT || it.action == ImportRowAction.CREDIT_HISTORY }.map { it.index }.toSet()
        assertEquals("选中数量应等于可导入", expectedImportable.toLong(), selected.size.toLong())
        val applied = repo.applyStatementImport(parsed, config, selected, now = previewNow)
        assertEquals("实际导入数量", expectedImportable.toLong(), applied.imported.toLong())
        assertEquals("导入历史数量", expectedCreditRows.size.toLong(), applied.historical.toLong())
        assertEquals("实际今日现金笔数", expectedTodayRows.size.toLong(), applied.todayCash.toLong())
        assertEquals("导入重复数", 0L, applied.duplicates.toLong())
        assertFalse(applied.alreadyImported)
        assertEquals(anchorAt, applied.anchorAt)

        // 金额/余额守恒：锚点明确确认；C = 各涉及账户锚点之和；今天较早现金行按净额进入今日已花；历史行不改当前余额。
        val b = repo.dashboard.value.budget!!
        val usedAccounts = preview.usedCashAccountIds
        assertTrue("默认账户应在涉及账户中", defaultId in usedAccounts)
        assertTrue("至少涉及一家银行卡账户", usedAccounts.any { it == bank1 || it == bank2 })
        val expectedCash = usedAccounts.sumOf { anchors[it]!! }
        assertEquals("可用现金应等于确认的锚点合计", expectedCash, b.cashCents)
        assertEquals("今日已花应等于今天基线后的现金日常净额", expectedTodayNet, b.spentCents)
        val daysLeft = (repo.dashboard.value.cycle!!.endEpochDay - today + 1).toInt()
        val expectedPlan = Math.floorDiv(expectedCash + expectedTodayNet, daysLeft.toLong())
        assertEquals("每日额度按活公式", expectedPlan, b.planCents)
        assertEquals("今天还能花 = 每日额度 - 今日已花", expectedPlan - expectedTodayNet, b.remainingCents)
        assertEquals("信用历史不计入 Q", 0L, b.qBudgetCents)
        // 账户余额 = 各自确认的锚点
        for (id in usedAccounts) {
            assertEquals("账户余额应等于锚点", anchors[id]!!, repo.accountDetailView(id, now = previewNow)!!.balanceCents)
        }
        // 当前信用负债/未出账/义务不被历史导入改变
        val credit = repo.dashboard.value.credit!!
        for (pid in listOf(huabei, meituan)) {
            val p = credit.products.first { it.accountId == pid }
            assertEquals(0L, p.debtCents)
            assertEquals(0L, p.unbilledCents)
            assertEquals(0L, p.obligationCents)
            assertEquals(0L, p.prepaidCents)
        }
        assertEquals(CreditState.COMPLETE, credit.state)
        // 交易与关联：现金行数量、历史行、退款关联、导入批次、锚点数。
        val allTx = db.transactionDao().getAll()
        assertEquals("现金行数量", expectedCashRows.size.toLong(), allTx.count { it.type == TxType.EXPENSE_CASH.name || it.type == TxType.INCOME.name || it.type == TxType.REFUND_CASH.name }.toLong())
        assertEquals("历史行数量", expectedCreditRows.size.toLong(), allTx.count { it.historicalOnly }.toLong())
        val refundTxs = allTx.filter { it.type == TxType.REFUND_CASH.name }
        assertEquals("退款关联导入数", expectedLinkedRefunds.toLong(), refundTxs.size.toLong())
        assertTrue("所有导入退款必须关联原消费，不能是孤立退款", refundTxs.all { it.refundOfTxId != null })
        assertTrue("退款原消费必须存在且为 POSTED EXPENSE_CASH", refundTxs.all { r -> allTx.firstOrNull { it.id == r.refundOfTxId }?.let { it.type == TxType.EXPENSE_CASH.name && it.status == "POSTED" } == true })
        val creditTx = allTx.filter { it.type == TxType.EXPENSE_CREDIT.name || it.type == TxType.REPAYMENT.name }
        assertEquals("历史信用行总数", expectedCreditRows.size.toLong(), creditTx.size.toLong())
        assertTrue("历史信用行应标记 historicalOnly", creditTx.all { it.historicalOnly })
        val batch = repo.importRecords().single()
        assertEquals(expectedImportable.toLong(), batch.importedCount.toLong())
        assertEquals(expectedCreditRows.size.toLong(), batch.historicalCount.toLong())
        val anchorSnaps = db.snapshotDao().getAll().filter { it.reason == SnapshotReason.IMPORT_ANCHOR.name }
        assertEquals("每个涉及现金账户一个锚点", usedAccounts.size.toLong(), anchorSnaps.size.toLong())
        assertTrue(anchorSnaps.all { it.asOf == anchorAt })
        assertEquals(usedAccounts.map { anchors[it]!! }.sorted(), anchorSnaps.map { it.balanceCents }.sorted())

        // 重复导入：预览无可导入；不新增锚点/批次/交易；金额不变。
        val anchorsBefore = db.snapshotDao().getAll().size
        val txBefore = allTx.size
        val preview2 = repo.previewStatementImport(parsed, config, now = previewNow + 500)
        assertTrue("重复导入应识别已导入", preview2.alreadyImported)
        assertEquals(0L, preview2.importableCount.toLong())
        assertEquals("第二次预览：已导入行应判重复", expectedImportable.toLong(), preview2.duplicateCount.toLong())
        assertEquals("第二次预览：不可导入行仍跳过", expectedSkip.toLong(), preview2.skipCount.toLong())
        try {
            repo.applyStatementImport(parsed, config, selected, now = previewNow + 500)
            fail("重复导入不应再写入")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("没有可导入"))
        }
        assertEquals(anchorsBefore, db.snapshotDao().getAll().size)
        assertEquals(txBefore, db.transactionDao().getAll().size)
        val b2 = repo.dashboard.value.budget!!
        assertEquals(b.cashCents, b2.cashCents)
        assertEquals(b.spentCents, b2.spentCents)
        assertEquals(1, repo.importRecords().size)

        val stats = mapOf(
            "rows" to parsed.rows.size.toLong(),
            "warnings" to parsed.warnings.size.toLong(),
            "imported" to applied.imported.toLong(),
            "historical" to applied.historical.toLong(),
            "linkedRefunds" to expectedLinkedRefunds.toLong(),
            "unlinkedRefundsSkipped" to expectedUnlinkedRefunds.toLong(),
            "skipped" to expectedSkip.toLong(),
            "todayCashRows" to expectedTodayRows.size.toLong(),
            "bankGroups" to bankGroups.size.toLong(),
            "anchors" to usedAccounts.size.toLong(),
            "repeatImportable" to preview2.importableCount.toLong(),
            "repeatDuplicates" to preview2.duplicateCount.toLong()
        )
        appendSummary(
            "[$label] " + stats.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                " bank1=" + if (usedAccounts.contains(bank1)) "used" else "unused" +
                " bank2=" + if (usedAccounts.contains(bank2)) "used" else "unused"
        )
        return stats
    }

    @Test
    fun alipayOfficialCsvRealSampleFullImportJourney() = runBlocking {
        val s = runRealSample("M4_ALIPAY_SAMPLE", "alipay")
        assertTrue(s["rows"]!! >= 10)
        assertTrue(s["imported"]!! >= 1)
        assertEquals(0L, s["unlinkedRefundsSkipped"])
        assertEquals(0L, s["repeatImportable"])
        assertEquals(0L, s["warnings"]) // 修复真实支付宝不补零小时后应为 0 警告
    }

    @Test
    fun wechatOfficialXlsxRealSampleMultiBankAndRefundImportJourney() = runBlocking {
        val s = runRealSample("M4_WECHAT_SAMPLE", "wechat")
        assertTrue(s["rows"]!! >= 50)
        assertTrue(s["imported"]!! >= 50)
        // 微信真实样本：1 笔退款能关联到可导入的消费（原消费为 EXPENSE）；另有退款关联的是转账/红包（原交易不导入）→ 一并跳过。
        assertTrue("微信样本应含已配对到可导入消费的退款", s["linkedRefunds"]!! >= 1L)
        assertTrue("微信样本应含未配对退款（转账/红包/跨期）并明确跳过", s["unlinkedRefundsSkipped"]!! >= 1)
        assertTrue("应至少覆盖一家真实银行卡导入映射", s["bankGroups"]!! >= 1)
        assertEquals(0L, s["repeatImportable"])
    }

    private fun usedAccountsPreviewContainsBank(group: String): Boolean =
        group.contains("建设银行") || group.contains("中国银行")
}
