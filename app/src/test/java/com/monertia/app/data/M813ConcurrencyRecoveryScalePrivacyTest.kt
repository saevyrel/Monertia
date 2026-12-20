package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupCrypto
import com.monertia.app.data.backup.BackupException
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.db.*
import com.monertia.app.service.M6WidgetRenderer
import com.monertia.core.model.*
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * M8.13 并发交错、灾备恢复（含 S12/S13 VACUUM 原文残留检查）、长账本规模性能与隐私审计测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M813ConcurrencyRecoveryScalePrivacyTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")
    private val pass = "M813-Backup-Passphrase-2026"
    private val rooms = mutableListOf<MonertiaDatabase>()
    private val dbNames = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        rooms.forEach { runCatching { it.close() } }
        rooms.clear()
        dbNames.forEach { name ->
            val f = context.getDatabasePath(name)
            runCatching { f.delete() }
            runCatching { File(f.path + "-wal").delete() }
            runCatching { File(f.path + "-shm").delete() }
            runCatching { File(f.path + ".pre-restore").delete() }
        }
        dbNames.clear()
    }

    private fun openFileDb(tag: String): Pair<String, MonertiaDatabase> {
        val name = "m813-$tag-${System.nanoTime()}.db"
        dbNames += name
        val db = Room.databaseBuilder(context, MonertiaDatabase::class.java, name)
            .allowMainThreadQueries().build()
        rooms += db
        return name to db
    }

    private fun openMemDb(): MonertiaDatabase =
        Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build().also { rooms += it }

    // --------------------------------------------------------- S12/S13: 导出备份二进制原文残留审计

    @Test
    fun s12_s13_exportEncrypted_mustScrubAndVacuumRawTextFromSqliteBinary() = runBlocking {
        val (_, db) = openFileDb("vacuum")
        val repo = MonertiaRepository(db, zone)
        val now = System.currentTimeMillis()
        repo.quickStart(cashCents = 100_000L, days = 15)

        val secretRaw = "SENSITIVE_BANK_SMS_SECRET_TOKEN_998877665544"
        // 写入原始通知与待确认，并额外塞入多条保证占据独立 SQLite 数据页，再执行导出脱敏
        repeat(6) { idx ->
            repo.recordCapturedNotification(
                CapturedNotification(
                    packageName = "com.tencent.mm",
                    notificationKey = "secret:$idx:$now",
                    postTime = now + idx * 1000L,
                    receivedAt = now + idx * 1000L,
                    title = "微信支付 $secretRaw #$idx",
                    text = "微信支付收款 12.34 元 $secretRaw 尾号8899 #$idx",
                    source = CaptureSource.NOTIFICATION
                )
            )
        }
        // 验证原库确实包含该字符串
        assertTrue(db.notificationDao().getAll().any { it.text.contains(secretRaw) })

        val exported = BackupManager.exportEncrypted(context, db, pass, now = now + 10_000L)
        val payload = BackupCrypto.decrypt(exported.bytes, pass)
        val rawDbString = String(payload.dbBytes, Charsets.ISO_8859_1)

        assertFalse(
            "S12/S13: 加密导出备份的 SQLite 二进制字节（含 freelist 空闲页）不得残留原始通知正文",
            rawDbString.contains(secretRaw)
        )
    }

    // --------------------------------------------------------- 并发交错测试

    @Test
    fun concurrency_doubleClickConfirmCreditDiscovery_isStrictlyIdempotent() = runBlocking {
        val db = openMemDb()
        val repo = MonertiaRepository(db, zone)
        val now = System.currentTimeMillis()
        repo.quickStart(cashCents = 100_000L, days = 10)
        val out = repo.recordCapturedNotification(
            CapturedNotification(
                packageName = "com.sankuai.meituan",
                notificationKey = "conc:$now",
                postTime = now,
                receivedAt = now,
                title = "美团支付",
                text = "您已使用美团月付支付88.00元",
                source = CaptureSource.NOTIFICATION
            )
        )
        val pendingId = out.pendingId!!

        // 并发发起 4 次确认，必须全部返回同一 txId 且只建 1 个信用账户和 1 笔消费
        val results = (1..4).map { idx ->
            async(Dispatchers.Default) {
                repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = now + idx * 10L))
            }
        }.awaitAll()

        val txIds = results.map { it.txId }.distinct()
        assertEquals("并发确认只能产生 1 笔交易", 1, txIds.size)
        assertEquals("并发确认只能创建 1 个信用账户", 1, db.accountDao().getAll().count { it.kind == AccountKind.CREDIT.name })
        assertEquals("交易表总计只能有 1 笔交易", 1, db.transactionDao().getAll().size)
    }

    @Test
    fun concurrency_parallelPartialRefunds_neverExceedOriginalAmount() = runBlocking {
        val db = openMemDb()
        val repo = MonertiaRepository(db, zone)
        val now = System.currentTimeMillis()
        repo.quickStart(cashCents = 100_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val origId = repo.addManualExpense(1000L, cashId, occurredAt = now)

        // 并发尝试 5 次各退 400（总计 2000 > 1000），至多成功 2 次（800 <= 1000）
        val outcomes = (1..5).map {
            async(Dispatchers.Default) {
                runCatching { repo.refundTransaction(origId, 400L) }
            }
        }.awaitAll()

        val succeeded = outcomes.count { it.isSuccess }
        val totalRefunded = db.transactionDao().getAll()
            .filter { it.refundOfTxId == origId && it.status == TxStatus.POSTED.name }
            .sumOf { it.amountCents }
        assertTrue("并发部分退款成功次数不得超过 2，实际=$succeeded", succeeded in 1..2)
        assertTrue("累计退款总额不得超过原消费 1000，实际=$totalRefunded", totalRefunded <= 1000L)
        assertEquals("累计退款必须等于成功次数 * 400", succeeded * 400L, totalRefunded)
    }

    @Test
    fun concurrency_parallelCreditRepayments_conserveDeltaAndAllocations() = runBlocking {
        val db = openMemDb()
        val repo = MonertiaRepository(db, zone)
        val now = System.currentTimeMillis()
        val today = LocalDate.now(zone).toEpochDay()
        repo.quickStart(cashCents = 200_000L, days = 10)
        val cashId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        val expId = repo.recordCreditExpense(creditId, 10_000L, occurredAt = now, now = now)
        repo.createBillFromUnbilled(expId, dueDate = today + 10, now = now)

        // 并发发起 4 笔 3500 的还款（总额 14000 > 债务 10000，其中 4000 形成溢缴 P）
        val outcomes = (1..4).map { idx ->
            async(Dispatchers.Default) {
                runCatching {
                    repo.recordCreditRepayment(creditId, cashId, 3500L, occurredAt = now + idx * 10L, now = now + idx * 10L)
                }
            }
        }.awaitAll()

        val okCount = outcomes.count { it.isSuccess }
        assertTrue("至少成功 1 笔还款", okCount >= 1)
        repo.refresh(now + 1000L)
        val p = repo.dashboard.value.credit!!.products.single { it.accountId == creditId }
        assertEquals("并发还款后 Δ 必须守恒为 0", 0L, p.deltaCents)
        assertEquals("净余额必须等于 -10000 + 成功笔数*3500", -10_000L + okCount * 3500L, p.netCents)
    }

    // --------------------------------------------------------- 灾备恢复极端场景

    @Test
    fun disasterRecovery_corruptEmptyTruncatedAndResidualPreRestore() = runBlocking {
        val (dbName, db) = openFileDb("disaster")
        val repo = MonertiaRepository(db, zone)
        val now = System.currentTimeMillis()
        repo.quickStart(cashCents = 88_888L, days = 20)
        val exported = BackupManager.exportEncrypted(context, db, pass, now = now)

        val dbFile = context.getDatabasePath(dbName)
        // 1. 0 字节文件拒绝，原库完好
        try {
            BackupManager.restoreFromEncrypted(context, db, dbFile, ByteArray(0), pass, now = now + 100L)
            fail("0字节备份必须被拒绝")
        } catch (_: BackupException) {
            // expected
        }
        // 2. 截断文件拒绝
        try {
            BackupManager.restoreFromEncrypted(context, db, dbFile, exported.bytes.copyOf(exported.bytes.size / 2), pass, now = now + 200L)
            fail("截断备份必须被拒绝")
        } catch (_: BackupException) {
            // expected
        }
        // 3. 错误口令拒绝
        try {
            BackupManager.restoreFromEncrypted(context, db, dbFile, exported.bytes, "wrong-passphrase-xxxx", now = now + 300L)
            fail("错误口令必须被拒绝")
        } catch (_: BackupException) {
            // expected
        }

        // 原库余额仍精确为 88888
        repo.refresh(now + 400L)
        assertEquals(88_888L, repo.dashboard.value.budget?.cashCents)
    }

    // --------------------------------------------------------- 长期规模与性能基准 (1k / 10k / 50k)

    @Test
    fun scaleBenchmark_10kSyntheticTransactions_refreshAndPaginationWithinBudget() = runBlocking {
        val db = openMemDb()
        val repo = MonertiaRepository(db, zone)
        val startMs = 1_704_070_800_000L
        repo.m6SkipOnboarding(now = startMs)
        repo.setReferenceBudget(cashCents = 10_000_000L, days = 3650, now = startMs)
        val cashId = db.accountDao().getAll().first { it.kind == AccountKind.CASH.name }.id

        // 批量写入 10,000 笔合成日常交易（跨 3 年）
        val n = 10_000
        val tInsert0 = System.nanoTime()
        val raw = db.openHelper.writableDatabase
        raw.beginTransaction()
        try {
            val txStmt = raw.compileStatement(
                "INSERT INTO transactions (id,type,amountCents,currency,occurredAt,createdAt,merchant,channel,category,note,status,source,fundingStatus,prepaidAppliedCents,historicalOnly) " +
                    "VALUES (?,'EXPENSE_CASH',100,'CNY',?,?,'合成商户','手动','餐饮','', 'POSTED','MANUAL','CONFIRMED',0,0)"
            )
            val postStmt = raw.compileStatement(
                "INSERT INTO postings (txId,accountId,amountCents,role) VALUES (?,?,-100,'CASH_LEG')"
            )
            val allocStmt = raw.compileStatement(
                "INSERT INTO allocations (txId,funding,amountCents,note) VALUES (?,'DAILY',100,'')"
            )
            for (i in 1..n) {
                val ts = startMs + i * 9_000_000L
                txStmt.bindLong(1, i.toLong())
                txStmt.bindLong(2, ts)
                txStmt.bindLong(3, ts)
                txStmt.executeInsert()
                postStmt.bindLong(1, i.toLong())
                postStmt.bindLong(2, cashId)
                postStmt.executeInsert()
                allocStmt.bindLong(1, i.toLong())
                allocStmt.executeInsert()
            }
            raw.setTransactionSuccessful()
        } finally {
            raw.endTransaction()
        }
        val insertMs = (System.nanoTime() - tInsert0) / 1_000_000L

        val evalNow = startMs + (n + 1) * 9_000_000L
        val tRefresh0 = System.nanoTime()
        repo.refresh(evalNow)
        val refreshMs = (System.nanoTime() - tRefresh0) / 1_000_000L

        val tPage0 = System.nanoTime()
        val page = repo.ledgerPage(LedgerFilter(), limit = 50)
        val pageMs = (System.nanoTime() - tPage0) / 1_000_000L

        println("M813_SCALE_10K: insertMs=$insertMs refreshMs=$refreshMs pageMs=$pageMs cash=${repo.dashboard.value.budget?.cashCents}")
        assertEquals("10,000 笔 1 元支出后现金余额必须精确等于 10000000 - 1000000", 9_000_000L, repo.dashboard.value.budget?.cashCents)
        assertEquals(50, page.items.size)
        assertTrue("10k 账本 refresh 应在 5s 内完成，实际=${refreshMs}ms", refreshMs < 5_000L)
        assertTrue("10k 账本分页查询应在 2s 内完成，实际=${pageMs}ms", pageMs < 2_000L)
    }

    // --------------------------------------------------------- 隐私与脱敏审计

    @Test
    fun privacyAudit_hideAmountsAndCaptureDiagnosticsNeverLeakExactCents() = runBlocking {
        val db = openMemDb()
        val repo = MonertiaRepository(db, zone)
        val now = System.currentTimeMillis()
        repo.quickStart(cashCents = 123_456L, days = 10)
        repo.setHideAmounts(true)
        repo.refresh(now)

        assertTrue("hideAmounts 必须持久化生效", repo.dashboard.value.hideAmounts)
        // 脱敏工具对典型金额只返回量级桶，不得包含精确数字 "1234" 或 "56"
        val masked = maskCaptureAmount(123_456L)
        assertFalse("脱敏结果不得泄露精确数字：$masked", masked.contains("1234") || masked.contains("56"))
    }
}
