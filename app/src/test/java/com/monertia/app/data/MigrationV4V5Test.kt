package com.monertia.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.BlockReason
import com.monertia.app.data.db.DatabaseGuardResult
import com.monertia.app.data.db.DatabaseSafetyGuard
import com.monertia.app.data.db.MonertiaDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * v4 -> v5 真实迁移测试：
 * - 用 4.json 建库，写入旧账户/快照/交易/日计划/信用完整性；
 * - 用 Room v5 + 全部迁移打开，验证新表、旧计划归档、funding 回填、credit_completeness 映射；
 * - v1 仅验证运行时阻止与安全副本，不声明 v1 迁移通过。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV4V5Test {
    private val dbName = "migration-v4-v5-test.db"
    private var opened: MonertiaDatabase? = null

    @After
    fun tearDown() {
        opened?.close()
        opened = null
    }

    private fun schemaFile(version: Int): File {
        val relative = "schemas/com.monertia.app.data.db.MonertiaDatabase/$version.json"
        val candidates = listOf(File(relative), File("app/$relative"), File("../app/$relative"))
        return candidates.firstOrNull { it.exists() } ?: error("找不到 $version.json")
    }

    private fun createV4Database(context: Context, withCredit: Boolean = true, oldState: String = "COMPLETE") {
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        val schema = JSONObject(schemaFile(4).readText()).getJSONObject("database")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.optJSONArray("setupQueries")
        if (setup != null) for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
        raw.execSQL(
            "INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) " +
                "VALUES (1,'现金','CASH','CASH',1,'CNY',0,1000)"
        )
        raw.execSQL(
            "INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) " +
                "VALUES (1,1,1000,100000,'INITIAL','',1000)"
        )
        if (withCredit) {
            raw.execSQL(
                "INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) " +
                    "VALUES (2,'花呗','CREDIT','CREDIT',1,'CNY',0,1000)"
            )
            raw.execSQL(
                "INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) " +
                    "VALUES (2,2,1000,-20000,'INITIAL','',1000)"
            )
        }
        raw.execSQL(
            "INSERT INTO budget_cycles (id,startEpochDay,endEpochDay,status,createdAt) VALUES (1,20000,20009,'ACTIVE',1000)"
        )
        raw.execSQL(
            "INSERT INTO day_plans (id,cycleId,epochDay,baselineAt,daysLeft,availableAtBaseline," +
                "emergencyAtBaseline,reserveAtBaseline,freeAtBaseline,planCents,wasReset,createdAt) " +
                "VALUES (1,1,20000,1000,10,80000,0,0,80000,8000,0,1000)"
        )
        raw.execSQL(
            "INSERT INTO transactions (id,type,amountCents,currency,occurredAt,createdAt,merchant," +
                "channel,category,note,status,reversedAt,reversalOfTxId,refundOfTxId,replacesTxId,source) " +
                "VALUES (1,'EXPENSE_CASH',1234,'CNY',1500,1500,'测试商户','微信','餐饮','','POSTED',NULL,NULL,NULL,NULL,'MANUAL')"
        )
        raw.execSQL("INSERT INTO postings (id,txId,accountId,amountCents,role) VALUES (1,1,1,-1234,'CASH_LEG')")
        raw.execSQL("INSERT INTO allocations (id,txId,funding,amountCents,fixedCostId,emergencyEventId,note) VALUES (1,1,'DAILY',1234,NULL,NULL,'')")
        raw.execSQL("INSERT INTO app_meta (`key`,`value`) VALUES ('onboarding_completed','true')")
        raw.execSQL("INSERT INTO app_meta (`key`,`value`) VALUES ('credit_completeness','$oldState')")
        raw.execSQL("INSERT INTO audit_events (id, at, action, entityType, entityId, detail, actor) VALUES (1,1000,'CREATE','account',1,'legacy','local_user')")
        raw.version = 4
        raw.close()
    }

    @Test
    fun migrate4To5ArchivesPlanAddsProfileAndFunding() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        createV4Database(context, withCredit = true, oldState = "COMPLETE")
        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(
                MonertiaDatabase.MIGRATION_1_2, MonertiaDatabase.MIGRATION_2_3,
                MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7
            )
            .allowMainThreadQueries().build()
        opened = room
        assertEquals(7, room.openHelper.readableDatabase.version)
        assertEquals(0, room.dayPlanDao().get(1, 20000)?.let { 1 } ?: 0)
        assertEquals(1, room.dayPlanHistoryDao().count())
        val history = room.dayPlanHistoryDao().getAll().first()
        assertEquals("M1_LEGACY", history.budgetPolicy)
        assertEquals("v5_migration", history.reason)
        assertEquals(8000L, history.planCents)
        // 旧信用账户生成 legacy profile，不伪造账单/期次
        val profile = room.creditProfileDao().getByAccount(2)
        assertNotNull(profile)
        assertEquals("HUABEI", profile!!.productType)
        assertEquals(true, profile.legacy)
        assertTrue(room.creditBillDao().getAll().isEmpty())
        assertTrue(room.creditBillItemDao().getAll().isEmpty())
        assertTrue(room.creditPlanDao().getAll().isEmpty())
        assertTrue(room.creditPeriodDao().getAll().isEmpty())
        // funding 回填
        val tx = room.transactionDao().getById(1)!!
        assertEquals(1L, tx.fundingAccountId)
        assertEquals("CONFIRMED", tx.fundingStatus)
        assertEquals(0L, tx.prepaidAppliedCents)
        // 映射：有信用欠款 + COMPLETE -> LEGACY，不默认无负债
        assertEquals("LEGACY", room.appMetaDao().get("credit_completeness"))
        assertEquals("false", room.appMetaDao().get("credit_overview_confirmed"))
        assertEquals("C", room.appMetaDao().get("budget_policy"))
        assertEquals("30", room.appMetaDao().get("coverage_days"))
        // 旧计划历史仍在，旧账户/交易保留
        assertEquals(1, room.transactionDao().getAll().size)
        assertEquals(2, room.accountDao().getAll().size)
    }

    @Test
    fun migrate3To5ChainsThroughV4AndArchivesPlan() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // 用 3.json 建 v3 并补账户/计划；复用 v4 测试的简化数据不现实，直接验证 3->4->5 能打开。
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        val schema = JSONObject(schemaFile(3).readText()).getJSONObject("database")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.optJSONArray("setupQueries")
        if (setup != null) for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
        raw.execSQL("INSERT INTO accounts (id,name,kind,includeInAvailable,currency,archived,createdAt) VALUES (1,'现金','CASH',1,'CNY',0,1000)")
        raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (1,1,1000,10000,'INITIAL','',1000)")
        raw.execSQL("INSERT INTO budget_cycles (id,startEpochDay,endEpochDay,status,createdAt) VALUES (1,20000,20009,'ACTIVE',1000)")
        raw.execSQL("INSERT INTO day_plans (id,cycleId,epochDay,baselineAt,daysLeft,availableAtBaseline,emergencyAtBaseline,reserveAtBaseline,freeAtBaseline,planCents,wasReset,createdAt) VALUES (1,1,20000,1000,10,10000,0,0,10000,1000,0,1000)")
        raw.version = 3
        raw.close()
        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(
                MonertiaDatabase.MIGRATION_1_2, MonertiaDatabase.MIGRATION_2_3,
                MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7
            ).allowMainThreadQueries().build()
        opened = room
        assertEquals(1, room.dayPlanHistoryDao().count())
        assertEquals("UNKNOWN", room.appMetaDao().get("credit_completeness"))
        assertEquals("false", room.appMetaDao().get("credit_overview_confirmed"))
        assertTrue(room.transactionDao().getAll().isEmpty())
    }

    @Test
    fun v1IsBlockedAtRuntimeWithSafetyCopyBeforeRoomOpens() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE accounts (id INTEGER PRIMARY KEY, name TEXT)")
        raw.execSQL("INSERT INTO accounts (id,name) VALUES (1,'legacy')")
        raw.version = 1
        raw.close()
        val result = DatabaseSafetyGuard.prepare(context, dbName)
        assertTrue(result is DatabaseGuardResult.Blocked)
        val blocked = result as DatabaseGuardResult.Blocked
        assertEquals(BlockReason.V1_UNSUPPORTED, blocked.reason)
        assertEquals(1, blocked.oldVersion)
        assertTrue(blocked.message.contains("旧版数据格式"))
        val copyDir = blocked.safetyCopyDir
        assertNotNull(copyDir)
        assertTrue(File(copyDir!!, dbName).exists())
        assertTrue(File(copyDir, "manifest.json").exists())
        // 原库未被迁移/打开成 v5
        val check = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            check.rawQuery("PRAGMA user_version", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0))
            }
            check.rawQuery("SELECT COUNT(*) FROM accounts", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0))
            }
            check.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='credit_bills'", null).use { c ->
                assertFalse(c.moveToFirst())
            }
        } finally {
            check.close()
        }
    }

    @Test
    fun v2To5CreatesSafetyCopyThenMigrates() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        // v2 最小结构（通过 2.json 完整建库）
        raw.close()
        val schema = JSONObject(schemaFile(2).readText()).getJSONObject("database")
        val raw2 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            raw2.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.optJSONArray("setupQueries")
        if (setup != null) for (i in 0 until setup.length()) raw2.execSQL(setup.getString(i))
        raw2.execSQL("INSERT INTO accounts (id,name,kind,includeInAvailable,currency,archived,createdAt) VALUES (1,'现金','CASH',1,'CNY',0,1000)")
        raw2.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (1,1,1000,10000,'INITIAL','',1000)")
        raw2.version = 2
        raw2.close()
        val guard = DatabaseSafetyGuard.prepare(context, dbName)
        assertTrue(guard is DatabaseGuardResult.Proceed)
        assertNotNull((guard as DatabaseGuardResult.Proceed).safetyCopyDir)
        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(
                MonertiaDatabase.MIGRATION_1_2, MonertiaDatabase.MIGRATION_2_3,
                MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7
            ).allowMainThreadQueries().build()
        opened = room
        assertEquals(7, room.openHelper.readableDatabase.version)
        assertEquals(1, room.accountDao().getAll().size)
        assertEquals("UNKNOWN", room.appMetaDao().get("credit_completeness"))
        assertNull(room.creditProfileDao().getByAccount(1))
    }

    @Test
    fun safetyCopyRestoreRevertsToOldVersionAndAllowsRetry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        val schema = JSONObject(schemaFile(2).readText()).getJSONObject("database")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.optJSONArray("setupQueries")
        if (setup != null) for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
        raw.execSQL("INSERT INTO accounts (id,name,kind,includeInAvailable,currency,archived,createdAt) VALUES (1,'现金','CASH',1,'CNY',0,1000)")
        raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (1,1,1000,10000,'INITIAL','',1000)")
        raw.version = 2
        raw.close()
        val guard = DatabaseSafetyGuard.prepare(context, dbName)
        assertTrue(guard is DatabaseGuardResult.Proceed)
        val copyDir = (guard as DatabaseGuardResult.Proceed).safetyCopyDir
        assertNotNull(copyDir)
        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(
                MonertiaDatabase.MIGRATION_1_2, MonertiaDatabase.MIGRATION_2_3,
                MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7
            ).allowMainThreadQueries().build()
        opened = room
        assertEquals(7, room.openHelper.readableDatabase.version)
        assertEquals(1, room.accountDao().getAll().size)
        room.close()
        opened = null
        // 恢复最新安全副本：回到 v2，数据一致
        assertTrue(DatabaseSafetyGuard.restoreLatestSafetyCopy(context, dbName))
        val check = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            check.rawQuery("PRAGMA user_version", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(2, c.getInt(0))
            }
            check.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='credit_bills'", null).use { c ->
                assertFalse(c.moveToFirst())
            }
            check.rawQuery("SELECT COUNT(*) FROM accounts", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0))
            }
        } finally {
            check.close()
        }
        // 重试：从副本再次迁移到 v5
        val retried = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(
                MonertiaDatabase.MIGRATION_1_2, MonertiaDatabase.MIGRATION_2_3,
                MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7
            ).allowMainThreadQueries().build()
        opened = retried
        assertEquals(7, retried.openHelper.readableDatabase.version)
        assertEquals(1, retried.accountDao().getAll().size)
        assertEquals("UNKNOWN", retried.appMetaDao().get("credit_completeness"))
    }
}

