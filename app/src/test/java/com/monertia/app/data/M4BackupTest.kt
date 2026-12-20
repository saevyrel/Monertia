package com.monertia.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupCrypto
import com.monertia.app.data.scan.*
import com.monertia.app.data.backup.BackupException
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.backup.BackupMeta
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.NotificationRecordEntity
import com.monertia.app.data.db.PendingEventEntity
import com.monertia.core.importing.StatementParser
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
 * M4 备份/恢复核心验证（真实文件 Room + SQLite）：
 * - 导出内容覆盖完整账本（含修订/信用/固定/导入/锚点/来源/通知结构化字段等），不是只导余额；
 * - 错误口令/篡改/截断/损坏 SQLite → 当前库完全不动；
 * - 正常恢复后全表行数与导出元数据一致、关键业务数据等价、原账本保存为恢复前快照；
 * - 重复恢复安全；本地快照恢复可回滚；恢复中断可自动回滚；
 * - 旧版 v5 备份在 staging 迁移到 v6 后恢复；v1 备份被安全阻止。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M4BackupTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")
    private val pass = "M4-test-passphrase-2026"
    private var now = 0L
    private var today = 0L
    private val rooms = mutableListOf<MonertiaDatabase>()
    private val dbNames = mutableListOf<String>()

    private fun newName(tag: String): String {
        val n = "m4-$tag-${System.nanoTime()}.db"
        dbNames += n
        return n
    }

    private fun openRoom(name: String): MonertiaDatabase =
        Room.databaseBuilder(context, MonertiaDatabase::class.java, name)
            .allowMainThreadQueries().build().also { rooms += it }

    private fun cleanDb(name: String) {
        val f = context.getDatabasePath(name)
        runCatching { f.delete() }
        runCatching { File(f.path + "-wal").delete() }
        runCatching { File(f.path + "-shm").delete() }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
    }

    @After
    fun tearDown() {
        rooms.forEach { runCatching { it.close() } }
        rooms.clear()
        dbNames.forEach { cleanDb(it) }
    }

    private suspend fun expectBackupError(block: suspend () -> Unit): BackupException {
        try {
            block()
        } catch (e: BackupException) {
            return e
        }
        fail("应抛出 BackupException")
        throw AssertionError("unreachable")
    }

    private fun schemaFile(version: Int): File {
        val relative = "schemas/com.monertia.app.data.db.MonertiaDatabase/$version.json"
        return listOf(File(relative), File("app/$relative"), File("../app/$relative")).firstOrNull { it.exists() }
            ?: error("找不到 $version.json")
    }

    private fun createV5DbFile(file: File) {
        val schema = JSONObject(schemaFile(5).readText()).getJSONObject("database")
        val raw = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
            }
            val setup = schema.optJSONArray("setupQueries")
            if (setup != null) for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
            raw.execSQL("INSERT INTO app_meta (key,value) VALUES ('onboarded','true')")
            raw.execSQL("INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) VALUES (1,'旧现金','CASH','CASH',1,'CNY',0,1000)")
            raw.execSQL("INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) VALUES (2,'旧花呗','CREDIT','CREDIT',1,'CNY',0,1000)")
            raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (1,1,1000,90000,'INITIAL','',1000)")
            raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (2,2,1000,-5000,'INITIAL','',1000)")
            raw.execSQL(
                "INSERT INTO transactions (id,type,amountCents,currency,occurredAt,createdAt,merchant,channel,category,note,status," +
                    "source,fundingStatus,prepaidAppliedCents) VALUES (1,'EXPENSE_CASH',1234,'CNY',1500,1500,'旧商户','微信','餐饮','旧备注','POSTED','MANUAL','UNKNOWN',0)"
            )
            raw.execSQL("INSERT INTO postings (id,txId,accountId,amountCents,role) VALUES (1,1,1,-1234,'CASH_LEG')")
            raw.execSQL("INSERT INTO allocations (id,txId,funding,amountCents,note) VALUES (1,1,'DAILY',1234,'')")
            raw.execSQL("INSERT INTO budget_cycles (id,startEpochDay,endEpochDay,status,createdAt) VALUES (1,20000,20009,'ACTIVE',1000)")
            raw.execSQL("INSERT INTO fixed_costs (id,cycleId,name,plannedCents,dueAt) VALUES (1,1,'旧房租',20000,NULL)")
            raw.version = 5
        } finally {
            raw.close()
        }
    }

    @Test
    fun previewReadsActualSnapshotsAndRejectsOutdatedComparisonBeforeBackup() = runBlocking {
        val name = newName("preview")
        val db = openRoom(name)
        val repo = MonertiaRepository(db, zone)
        repo.quickStart(100_000, 10)
        repo.confirmNoCredit()
        repo.refresh()
        val cash = repo.dashboard.value.defaultAccountId!!
        val local = BackupManager.createLocalSnapshot(context, db, "manual")
        val encrypted = BackupManager.exportEncrypted(context, db, pass)
        repo.addManualExpense(1200, cash)
        val path = context.getDatabasePath(name)
        val before = BackupManager.listLocalSnapshots(context)
        val stagingBefore = context.databaseList().filter { it.startsWith("m4_restore_staging_") }.toSet()
        val first = BackupManager.previewLocal(context, db, local)
        val second = BackupManager.previewEncrypted(context, db, encrypted.bytes, pass)
        assertEquals(first.current, second.current)
        assertEquals(first.replacement, second.replacement)
        assertEquals(98_800L, second.current.cashCents)
        assertEquals(100_000L, second.replacement.cashCents)
        assertEquals(1, first.current.transactions - first.replacement.transactions)
        assertEquals(7, first.originalVersion)
        expectBackupError { BackupManager.previewEncrypted(context, db, encrypted.bytes, pass + "-wrong") }
        expectBackupError { BackupManager.previewEncrypted(context, db, encrypted.bytes.copyOf(40), pass) }
        repo.addManualExpense(45, cash)
        val stale = expectBackupError { BackupManager.restoreFromLocalSnapshot(context, db, path, local, reviewed = first) }
        assertTrue(stale.message.orEmpty().contains("账本已变化"))
        val updated = BackupManager.exportEncrypted(context, db, pass)
        val changed = expectBackupError {
            BackupManager.restoreFromEncrypted(context, db, path, updated.bytes, pass, reviewed = second)
        }
        assertTrue(changed.message.orEmpty().contains("文件已变化"))
        assertEquals(before, BackupManager.listLocalSnapshots(context))
        assertEquals(stagingBefore, context.databaseList().filter { it.startsWith("m4_restore_staging_") }.toSet())
        assertTrue(db.isOpen)
        val again = BackupManager.previewEncrypted(context, db, encrypted.bytes, pass)
        assertEquals(98_755L, again.current.cashCents)
        val result = BackupManager.restoreFromEncrypted(context, db, path, encrypted.bytes, pass, reviewed = again)
        assertNotNull(result.safetySnapshot)
        val reopened = openRoom(name)
        val safety = BackupManager.previewLocal(context, reopened, result.safetySnapshot!!)
        assertEquals(100_000L, safety.current.cashCents)
        assertEquals(98_755L, safety.replacement.cashCents)
    }

    @Test
    fun restoreConfirmationRejectsSameTotalsWithChangedLedgerContent() = runBlocking {
        val name = newName("same-totals")
        val db = openRoom(name)
        val repo = MonertiaRepository(db, zone)
        repo.quickStart(100_000, 10)
        repo.confirmNoCredit()
        repo.refresh()
        val snapshot = BackupManager.createLocalSnapshot(context, db, "manual")
        val reviewed = BackupManager.previewLocal(context, db, snapshot)

        // Keep every displayed total unchanged while changing a persisted account field.
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET name = '现金账户已改名' WHERE id = 1")
        val error = expectBackupError {
            BackupManager.restoreFromLocalSnapshot(
                context, db, context.getDatabasePath(name), snapshot,
                reviewed = reviewed
            )
        }
        assertTrue(error.message.orEmpty().contains("账本已变化"))
        assertTrue(db.isOpen)
    }

    @Test
    fun m812RestoreScanLinksAndDraftWithoutChangingMoney() = runBlocking {
        val name = newName("scan")
        cleanDb(name)
        val dbFile = context.getDatabasePath(name)
        val db = openRoom(name)
        val repo = MonertiaRepository(db,zone)
        repo.quickStart(100000,10)
        val id = repo.addCreditProduct("合成账户",CreditProductType.HUABEI,debtCents=3000)
        val due = LocalDate.now(zone).plusMonths(2).withDayOfMonth(8)
        repo.importCreditSchedule(id,3000,listOf(ScheduleImportRow(due.toString().take(7),3000)),"合成",8)
        val item = PartDraft(false,"示例商品",listOf(PartRow(1,due,1000,0,false)),1000,0,null,"合成")
        val link = repo.linkInstallment(repo.previewInstallment(id,item),item.title)
        val sheet = MonthlyDetail(due,3000,listOf(DetailRow(due.minusMonths(1),"示例消费",2000),
            DetailRow(null,item.title,1000,1,1)))
        val saved = repo.confirmDetail(repo.previewDetail(id,sheet))
        val held = MonthlyDetail(due.plusMonths(1),200,listOf(DetailRow(due,"合成暂存",200)))
        repo.holdDetail(held)
        val txs = db.transactionDao().getAll()
        val periods = db.creditPeriodDao().getAll()
        val bytes = BackupManager.exportEncrypted(context,db,pass,System.currentTimeMillis()).bytes
        repo.removeDetail(saved)
        repo.unlinkInstallment(link)
        expectBackupError { BackupManager.restoreFromEncrypted(context,db,dbFile,bytes,"incorrect",System.currentTimeMillis()) }
        assertEquals(held,repo.detailLinks().single().draft)
        assertTrue(repo.savedInstallments().isEmpty())
        BackupManager.restoreFromEncrypted(context,db,dbFile,bytes,pass,System.currentTimeMillis())
        val restored = openRoom(name)
        try {
            val other = MonertiaRepository(restored,zone)
            assertEquals(link,other.savedInstallments().single().link)
            assertEquals(saved,other.savedDetails(saved.plan).single().first)
            assertEquals(3000L,other.savedDetails(saved.plan).single().second!!.outstanding)
            assertEquals(held,other.detailLinks().single { it.account == 0L }.draft)
            assertEquals(txs,restored.transactionDao().getAll())
            assertEquals(periods,restored.creditPeriodDao().getAll())
        } finally { restored.close() }
    }

    @Test
    fun encryptedBackupRestoreEquivalenceFailuresAndLocalRollback() = runBlocking {
        val dbName = newName("main")
        cleanDb(dbName)
        val dbFile = context.getDatabasePath(dbName)
        var db = openRoom(dbName)
        var repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 100_000, days = 10)
        repo.confirmNoCredit()
        now = System.currentTimeMillis()
        today = LocalDate.now(zone).toEpochDay()
        repo.refresh(now)
        val cash = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val defaultId = repo.dashboard.value.defaultAccountId!!

        // 1) 先导入一笔历史现金行 → 产生导入批次、外部引用、来源、对账锚点。
        val yesterday = LocalDate.now(zone).minusDays(1)
        val csv = "日期,时间,类型,金额,分类,商户,支付方式,备注,来源\n" +
            "$yesterday,12:00:00,支出,12.34,购物,超市,零钱,日用品,自动\n"
        val parsed = StatementParser.parse(csv.toByteArray(Charsets.UTF_8), "own.csv")
        val cfg = ImportConfig(
            fileName = "own.csv", fileHash = "backup-test-import", defaultCashAccountId = defaultId,
            anchorBalances = mapOf(defaultId to 100_000L), anchorAt = now - 5_000L, importCreditHistory = true
        )
        val pv = repo.previewStatementImport(parsed, cfg, now)
        assertEquals(1, pv.importableCount)
        repo.applyStatementImport(parsed, cfg, pv.rows.filter { it.action == ImportRowAction.IMPORT }.map { it.index }.toSet(), now)
        repo.refresh(now)

        // 2) 固定部分支付、信用消费/账单/退款、现金消费并修改（产生修订历史）。
        val fixedId = repo.addFixedCost("房租", 20_000, today + 3, now = now)
        repo.payFixedCostDetailed(fixedId, 8_000, cash, viaCredit = false, occurredAt = now, now = now)
        val creditId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
        repo.confirmCreditOverview(now)
        val creditExpenseId = repo.recordCreditExpense(creditId, 1_000, occurredAt = now, now = now)
        repo.createBillFromUnbilled(creditExpenseId, today + 3, now)
        repo.recordCreditRefund(creditExpenseId, amountCents = 400, occurredAt = now, now = now)
        val cashTxId = repo.addManualExpense(500, cash, now, "Coffee")
        repo.refresh(now)
        repo.editTransaction(cashTxId, TxEditRequest(amountCents = 600, merchant = "Coffee2"), reason = "改金额", now = now)
        repo.refresh(now)

        // 3) 原始通知/待处理（隐私清理 + 备份脱敏验证）。
        val oldAt = now - 9L * 24 * 3600_000L
        db.notificationDao().insert(
            NotificationRecordEntity(
                fingerprint = "fp-old", contentHash = "ch-old", deliveryKey = "dk-old", notificationKey = null,
                packageName = "com.tencent.mm", title = "旧通知标题", text = "旧通知原文", postTime = oldAt, receivedAt = oldAt,
                parseKind = "PAYMENT", parseAmountCents = 1234L, parseCurrency = "CNY", directionHint = "EXPENSE",
                txKindHint = "PAYMENT", parseChannel = "WECHAT", confidence = 90, parseReasons = "old-raw",
                evidenceType = "NOTIFICATION", status = "LINKED", deliveryCount = 1, updateVersion = 1, parserVersion = "m1-1",
                createdAt = oldAt, updatedAt = oldAt
            )
        )
        db.notificationDao().insert(
            NotificationRecordEntity(
                fingerprint = "fp-fresh", contentHash = "ch-fresh", deliveryKey = "dk-fresh", notificationKey = null,
                packageName = "com.tencent.mm", title = "新鲜通知标题", text = "新鲜通知原文", postTime = now - 60_000L,
                receivedAt = now - 60_000L, parseKind = "PAYMENT", parseAmountCents = 600L, parseCurrency = "CNY",
                directionHint = "EXPENSE", txKindHint = "PAYMENT", parseChannel = "WECHAT", parseMerchant = "Coffee2",
                confidence = 95, parseReasons = "fresh-raw", evidenceType = "NOTIFICATION", status = "LINKED",
                linkedTxId = cashTxId, deliveryCount = 1, updateVersion = 1, parserVersion = "m1-1",
                createdAt = now - 60_000L, updatedAt = now - 60_000L
            )
        )
        db.pendingDao().insert(
            PendingEventEntity(
                kind = "PAYMENT", status = "CONFIRMED", directionHint = "EXPENSE", title = "旧待确认标题", text = "旧待确认原文",
                sourcePackage = "com.tencent.mm", occurredAt = oldAt, discoveredAt = oldAt, knownAmountCents = 1234L
            )
        )
        db.pendingDao().insert(
            PendingEventEntity(
                kind = "PAYMENT", status = "OPEN", directionHint = "EXPENSE", title = "待确认标题", text = "待确认原文",
                sourcePackage = "com.tencent.mm", occurredAt = now - 60_000L, discoveredAt = now - 60_000L, knownAmountCents = 600L
            )
        )
        // 自动清理：仅清超过 7 天的原文；新鲜原文保留在本地库。
        val prune = repo.cleanupExpiredRawNotifications(now, 7)
        assertEquals(1, prune.recordsCleared)
        assertEquals(1, prune.pendingCleared)
        val oldNotif = db.notificationDao().getAll().first { it.fingerprint == "fp-old" }
        assertEquals("", oldNotif.title); assertEquals("", oldNotif.text); assertEquals("", oldNotif.parseReasons)
        assertEquals(1234L, oldNotif.parseAmountCents) // 结构化证据保留
        val freshBefore = db.notificationDao().getAll().first { it.fingerprint == "fp-fresh" }
        assertEquals("新鲜通知标题", freshBefore.title)
        val stats = repo.rawNotificationStats(now, 7)
        assertEquals(1, stats.recordsWithRawText)
        assertEquals(0, stats.expiredWithRawText)
        assertEquals(1, stats.openPendingWithRawText)

        // 4) 导出（加密备份内清空原文；当前库不变）。
        val export = BackupManager.exportEncrypted(context, db, pass, now)
        assertEquals("MONERTBK", String(export.bytes, 0, 8, Charsets.US_ASCII))
        val meta = export.meta
        val expectedTx = db.transactionDao().getAll().size
        assertEquals(expectedTx.toLong(), meta.tableCounts["transactions"])
        assertTrue((meta.tableCounts["transaction_revisions"] ?: 0L) >= 1L)
        assertTrue((meta.tableCounts["import_batches"] ?: 0L) >= 1L)
        assertTrue((meta.tableCounts["external_refs"] ?: 0L) >= 1L)
        assertTrue((meta.tableCounts["notification_records"] ?: 0L) >= 2L)
        assertTrue((meta.tableCounts["credit_obligation_adjustments"] ?: 0L) >= 1L)
        assertEquals("新鲜通知标题", db.notificationDao().getAll().first { it.fingerprint == "fp-fresh" }.title) // 导出不改当前库

        // 5) 错误路径：当前库必须完全不受影响（仍可继续使用）。
        val wrong = expectBackupError { BackupManager.restoreFromEncrypted(context, db, dbFile, export.bytes, "wrong-passphrase", now + 1) }
        assertTrue(wrong.message!!.contains("口令"))
        assertEquals(expectedTx, db.transactionDao().getAll().size)
        val tampered = export.bytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        val tamperErr = expectBackupError { BackupManager.restoreFromEncrypted(context, db, dbFile, tampered, pass, now + 2) }
        assertTrue(tamperErr.message!!.contains("口令") || tamperErr.message!!.contains("损坏") || tamperErr.message!!.contains("修改"))
        assertEquals(expectedTx, db.transactionDao().getAll().size)
        val truncated = export.bytes.copyOf(export.bytes.size - 17)
        expectBackupError { BackupManager.restoreFromEncrypted(context, db, dbFile, truncated, pass, now + 3) }
        assertEquals(expectedTx, db.transactionDao().getAll().size)
        val nonBackup = expectBackupError { BackupManager.restoreFromEncrypted(context, db, dbFile, "hello".toByteArray(), pass, now + 4) }
        assertTrue(nonBackup.message!!.contains("不是 Monertia"))
        // 合法加密但内容不是 SQLite（解密层校验失败；不进入恢复替换）
        val badInner = BackupCrypto.encrypt("not a sqlite database".toByteArray(), pass, BackupMeta(appVersion = "t", schemaVersion = 6, exportedAt = now, dbSha256 = ""))
        val badInnerErr = expectBackupError { BackupManager.restoreFromEncrypted(context, db, dbFile, badInner, pass, now + 5) }
        assertTrue(badInnerErr.message!!.contains("SQLite") || badInnerErr.message!!.contains("损坏"))
        assertEquals(expectedTx, db.transactionDao().getAll().size)
        assertTrue(repo.rawNotificationStats(now, 7).totalRecords >= 2) // 当前库可继续查询

        // 6) 在导出后新增一笔，验证恢复回到备份时点且原账本进“恢复前自动”快照。
        val extraId = repo.addManualExpense(999, cash, now, "ExtraAfterBackup")
        repo.refresh(now)
        val countBefore = db.transactionDao().getAll().size
        assertEquals(expectedTx + 1, countBefore)
        val restore = BackupManager.restoreFromEncrypted(context, db, dbFile, export.bytes, pass, now + 10_000L)
        assertTrue(restore.message.contains("已从加密备份恢复"))
        assertEquals(meta.tableCounts, BackupManager.countTablesFromFile(dbFile))
        val safety = BackupManager.listLocalSnapshots(context).firstOrNull { it.reason == "pre-restore" }
        assertNotNull("恢复前必须自动保存安全快照", safety)
        assertEquals((expectedTx + 1).toLong(), safety!!.tableCounts["transactions"])

        // 7) 重开 Room 验证业务数据等价。
        db = openRoom(dbName)
        repo = MonertiaRepository(db, zone)
        repo.refresh(now + 10_000L)
        assertEquals(expectedTx, db.transactionDao().getAll().size)
        assertTrue(db.transactionDao().getAll().none { it.merchant == "ExtraAfterBackup" })
        val edited = db.transactionDao().getAll().first { it.merchant == "Coffee2" }
        assertEquals(600L, edited.amountCents)
        assertEquals(1, db.transactionRevisionDao().forTx(edited.id).size)
        val fixed = db.fixedCostDao().getAll().first { it.name == "房租" }
        assertEquals(8_000L, fixed.paidCents)
        assertEquals("PARTIAL", fixed.status)
        val refund = db.transactionDao().getAll().first { it.type == TxType.REFUND_CREDIT.name }
        assertEquals(TxStatus.POSTED.name, refund.status)
        assertEquals(1, db.creditAdjustmentDao().getActive().count { it.refundTxId == refund.id })
        val credit = repo.dashboard.value.credit!!.products.first { it.accountId == creditId }
        assertEquals(600L, credit.debtCents)
        assertEquals(600L, credit.obligationCents)
        assertEquals(0L, credit.deltaCents)
        assertEquals(1, repo.importRecords().size)
        assertEquals(meta.tableCounts["external_refs"], db.externalRefDao().getAll().size.toLong())
        assertEquals(meta.tableCounts["balance_snapshots"], db.snapshotDao().getAll().size.toLong())
        // 加密备份内的原始通知正文已脱敏，但结构化字段/关联/去重键仍保留。
        val freshRestored = db.notificationDao().getAll().first { it.fingerprint == "fp-fresh" }
        assertEquals("", freshRestored.title)
        assertEquals("", freshRestored.text)
        assertEquals("", freshRestored.parseReasons)
        assertEquals(600L, freshRestored.parseAmountCents) // 结构化金额证据保留
        assertEquals(cashTxId, freshRestored.linkedTxId)
        assertEquals("dk-fresh", freshRestored.deliveryKey)
        val oldRestored = db.notificationDao().getAll().first { it.fingerprint == "fp-old" }
        assertEquals("", oldRestored.title)
        val pendingRestored = db.pendingDao().getAll()
        assertEquals(2, pendingRestored.size)
        assertTrue(pendingRestored.any { it.status == "OPEN" && it.title == "待处理记录（原文已清理）" && it.text == "" && it.knownAmountCents == 600L })
        assertTrue(pendingRestored.any { it.status == "CONFIRMED" && it.title == "已处理（原文已清理）" && it.text == "" })

        // 8) 重复恢复同一备份安全：不重复追加数据，计数仍等于导出时点。
        val restore2 = BackupManager.restoreFromEncrypted(context, repo.db, dbFile, export.bytes, pass, now + 20_000L)
        assertTrue(restore2.message.contains("已从加密备份恢复"))
        db = openRoom(dbName); repo = MonertiaRepository(db, zone)
        assertEquals(meta.tableCounts, BackupManager.countTablesFromFile(dbFile))
        repo.refresh(now + 20_000L)
        assertEquals(expectedTx, db.transactionDao().getAll().size)
        assertTrue(BackupManager.listLocalSnapshots(context).count { it.reason == "pre-restore" } >= 2)

        // 9) 本地快照恢复：手动快照 → 加一笔 → 恢复到快照时点（不依赖口令/外部文件）。
        val snap = BackupManager.createLocalSnapshot(context, repo.db, "manual", now + 30_000L)
        val snapTx = snap.tableCounts["transactions"] ?: 0L
        repo.addManualExpense(777, cash, now + 30_000L, "ExtraAfterLocalSnap")
        repo.refresh(now + 30_000L)
        assertEquals(snapTx + 1, db.transactionDao().getAll().size.toLong())
        val localRestore = BackupManager.restoreFromLocalSnapshot(context, repo.db, dbFile, snap, now + 40_000L)
        assertTrue(localRestore.fromLocalSnapshot)
        val localSafety = BackupManager.listLocalSnapshots(context).firstOrNull { it.reason == "pre-restore" && it.tableCounts["transactions"] == snapTx + 1 }
        assertNotNull("本地快照恢复前也应保留原账本", localSafety)
        db = openRoom(dbName); repo = MonertiaRepository(db, zone)
        assertEquals(snapTx, db.transactionDao().getAll().size.toLong())
        assertTrue(db.transactionDao().getAll().none { it.merchant == "ExtraAfterLocalSnap" })
        assertEquals(1, db.transactionRevisionDao().forTx(edited.id).size)
        assertEquals(meta.tableCounts, BackupManager.countTablesFromFile(dbFile))
        db.close()
    }

    @Test fun m8121UnresolvedRestoreBlocksEmptyDatabase() {
        val name = newName("blocked")
        val live = context.getDatabasePath(name)
        live.parentFile!!.mkdirs()
        val pre = File(live.path + BackupManager.PRE_RESTORE_SUFFIX)
        try {
            pre.writeText("synthetic incomplete file".repeat(100))
            assertFalse(BackupManager.recoverInterruptedRestore(context, live))
            assertTrue(com.monertia.app.data.db.DatabaseSafetyGuard.prepare(context, name)
                is com.monertia.app.data.db.DatabaseGuardResult.Blocked)
            assertFalse(live.exists())
            assertEquals("synthetic incomplete file".repeat(100), pre.readText())
        } finally {
            pre.delete()
        }
    }

    @Test
    fun interruptedReplacementIsRecoveredAndOldBackupVersionMigrates() = runBlocking {
        // A. 中断恢复：live 被重命名到 .pre-restore、新库尚未替换时进程被杀 → 启动恢复回滚旧库。
        val name = newName("recover")
        cleanDb(name)
        val dbFile = context.getDatabasePath(name)
        var db = openRoom(name)
        var repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 88_000, days = 10)
        repo.confirmNoCredit()
        repo.refresh(now)
        val txId = repo.addManualExpense(1_234, repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id, now, "旧库记录")
        db.close()
        val liveCount = BackupManager.countTablesFromFile(dbFile)["transactions"] ?: 0L
        assertTrue(liveCount >= 1L)
        val pre = File(dbFile.path + BackupManager.PRE_RESTORE_SUFFIX)
        assertTrue(dbFile.renameTo(pre))
        File(dbFile.path + BackupManager.RESTORE_NEW_SUFFIX).writeText("partial-new-db")
        val rolledBack = BackupManager.recoverInterruptedRestore(context, dbFile)
        assertTrue(rolledBack)
        assertTrue(dbFile.exists()); assertFalse(pre.exists()); assertFalse(File(dbFile.path + BackupManager.RESTORE_NEW_SUFFIX).exists())
        db = openRoom(name); repo = MonertiaRepository(db, zone); repo.refresh(now)
        assertEquals(txId, db.transactionDao().getAll().single().id)
        assertEquals("旧库记录", db.transactionDao().getAll().single().merchant)
        db.close()

        // B. 旧版 v5 备份 → staging 用真实 Room 迁移到 v6 后恢复（当前库为 v6 空库）。
        val v5File = File(context.cacheDir, "m4-v5-src-${System.nanoTime()}.db")
        runCatching { v5File.delete() }
        createV5DbFile(v5File)
        val v5Bytes = v5File.readBytes()
        val v5Encrypted = BackupCrypto.encrypt(
            v5Bytes, pass, BackupMeta(appVersion = "0.4.0-m3", schemaVersion = 5, exportedAt = now - 86_400_000L, dbSha256 = BackupCrypto.sha256Hex(v5Bytes))
        )
        val currentName = newName("v5restore")
        cleanDb(currentName)
        val currentFile = context.getDatabasePath(currentName)
        var curDb = openRoom(currentName)
        var curRepo = MonertiaRepository(curDb, zone)
        curRepo.quickStart(cashCents = 10_000, days = 10)
        curRepo.confirmNoCredit()
        curRepo.refresh(now)
        curRepo.addManualExpense(100, curRepo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id, now, "当前新库记录")
        curDb.close()
        curDb = openRoom(currentName) // 保持打开，验证恢复流程；关闭由 manager 负责
        curRepo = MonertiaRepository(curDb, zone)
        curRepo.refresh(now)
        val v5Restore = BackupManager.restoreFromEncrypted(context, curDb, currentFile, v5Encrypted, pass, now + 5_000L)
        assertTrue(v5Restore.message.contains("备份数据格式 v5"))
        curDb = openRoom(currentName)
        curRepo = MonertiaRepository(curDb, zone)
        val restoredAccounts = curDb.accountDao().getAll()
        assertTrue(restoredAccounts.any { it.name == "旧现金" })
        assertTrue(restoredAccounts.any { it.name == "旧花呗" })
        val restoredTx = curDb.transactionDao().getAll()
        assertEquals(1, restoredTx.size)
        assertEquals("旧商户", restoredTx.single().merchant)
        assertEquals(1234L, restoredTx.single().amountCents)
        assertEquals(7, curDb.openHelper.readableDatabase.version)
        assertEquals(0, curDb.transactionRevisionDao().forTx(restoredTx.single().id).size)
        assertTrue(BackupManager.countTablesFromFile(currentFile).containsKey("transaction_revisions"))
        curDb.close()

        // C. v1 备份：按策略阻止，不触碰当前库（当前库保持可用）。
        val v1File = File(context.cacheDir, "m4-v1-src-${System.nanoTime()}.db")
        runCatching { v1File.delete() }
        val raw = SQLiteDatabase.openOrCreateDatabase(v1File, null)
        raw.execSQL("CREATE TABLE app_meta (key TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
        raw.execSQL("INSERT INTO app_meta VALUES ('onboarded','true')")
        raw.version = 1
        raw.close()
        val v1Bytes = v1File.readBytes()
        val v1Encrypted = BackupCrypto.encrypt(
            v1Bytes, pass, BackupMeta(appVersion = "0.1.0", schemaVersion = 1, exportedAt = now - 100_000L, dbSha256 = BackupCrypto.sha256Hex(v1Bytes))
        )
        val curName2 = newName("v1guard")
        cleanDb(curName2)
        val cur2File = context.getDatabasePath(curName2)
        val cur2 = openRoom(curName2)
        val cur2Repo = MonertiaRepository(cur2, zone)
        cur2Repo.quickStart(cashCents = 20_000, days = 10)
        cur2Repo.confirmNoCredit()
        cur2Repo.refresh(now)
        cur2Repo.addManualExpense(200, cur2Repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id, now, "当前保留")
        val before = cur2.transactionDao().getAll().size
        val v1Err = expectBackupError { BackupManager.restoreFromEncrypted(context, cur2, cur2File, v1Encrypted, pass, now + 6_000L) }
        assertTrue("v1 错误信息应明确阻止：${v1Err.message}", v1Err.message!!.contains("v1"))
        assertEquals(before, cur2.transactionDao().getAll().size)
        cur2Repo.refresh(now)
        assertEquals(1, cur2.transactionDao().getAll().size)
        assertEquals("当前保留", cur2.transactionDao().getAll().single().merchant)
        cur2.close()
        runCatching { v5File.delete() }
        runCatching { v1File.delete() }
        Unit
    }

    @Test
    fun cryptoFormatBoundsAndTamperAreRejectedBeforeAnyRestore() {
        val payload = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + "payload".toByteArray()
        val bytes = BackupCrypto.encrypt(payload, pass, BackupMeta(appVersion = "t", schemaVersion = 6, exportedAt = now, dbSha256 = ""))
        // 不同随机 salt/IV：两次加密密文不同
        val bytes2 = BackupCrypto.encrypt(payload, pass, BackupMeta(appVersion = "t", schemaVersion = 6, exportedAt = now, dbSha256 = ""))
        assertFalse(bytes.contentEquals(bytes2))
        assertEquals(payload.size, BackupCrypto.decrypt(bytes, pass).dbBytes.size)
        assertTrue(String(BackupCrypto.decrypt(bytes, pass).dbBytes).endsWith("payload"))
        try {
            BackupCrypto.encrypt("x".toByteArray(), "short", BackupMeta(appVersion = "t", schemaVersion = 6, exportedAt = now, dbSha256 = ""))
            fail("短口令应被拒绝")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("至少"))
        }
        try {
            BackupCrypto.decrypt(bytes, "wrong-passphrase")
            fail("错误口令应失败")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("口令"))
        }
        val tampered = bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x40).toByte() }
        try {
            BackupCrypto.decrypt(tampered, pass)
            fail("密文篡改应失败")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("损坏") || e.message!!.contains("口令"))
        }
        // 头部 iterations 篡改（AAD 校验应失败）
        val headerTampered = bytes.copyOf().also { it[8 + 4 + 2] = (it[8 + 4 + 2].toInt() xor 0x01).toByte() }
        try {
            BackupCrypto.decrypt(headerTampered, pass)
            fail("头部篡改应失败")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("损坏") || e.message!!.contains("异常") || e.message!!.contains("口令"))
        }
        val futureVersion = bytes.copyOf().also { it[8 + 3] = 9 }
        try {
            BackupCrypto.decrypt(futureVersion, pass)
            fail("未来格式版本应明确拒绝")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("更新版本") || e.message!!.contains("损坏"))
        }
    }
}
