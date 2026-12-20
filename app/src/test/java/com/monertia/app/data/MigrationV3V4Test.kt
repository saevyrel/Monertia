package com.monertia.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * v3 -> v4 真实迁移测试：
 * 用导出的 3.json 手工建立 v3 数据库并写入历史账户/快照/计划，
 * 再用 Room v4 + MIGRATION_3_4 打开，验证数据保留与 app_meta/accountType 回填。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV3V4Test {

    private val dbName = "migration-3-4-test.db"
    private var opened: MonertiaDatabase? = null

    @After
    fun tearDown() {
        opened?.close()
        opened = null
    }

    private fun schemaFile(): File {
        val relative = "schemas/com.monertia.app.data.db.MonertiaDatabase/3.json"
        val candidates = listOf(File(relative), File("app/$relative"), File("../app/$relative"))
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到 3.json，检查测试工作目录 ${File(".").absolutePath}")
    }

    /** 使用 3.json 建立 v3 库并写入两条账户、快照、周期、日计划。 */
    private fun createV3Database(context: Context): File {
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()

        val schema = JSONObject(schemaFile().readText()).getJSONObject("database")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            raw.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.optJSONArray("setupQueries")
        if (setup != null) {
            for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
        }
        raw.execSQL(
            "INSERT INTO accounts (id,name,kind,includeInAvailable,currency,archived,createdAt) " +
                "VALUES (1,'现金','CASH',1,'CNY',0,1000)"
        )
        raw.execSQL(
            "INSERT INTO accounts (id,name,kind,includeInAvailable,currency,archived,createdAt) " +
                "VALUES (2,'花呗','CREDIT',1,'CNY',0,1000)"
        )
        raw.execSQL(
            "INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) " +
                "VALUES (1,1,1000,100000,'INITIAL','',1000)"
        )
        raw.execSQL(
            "INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) " +
                "VALUES (2,2,1000,-20000,'INITIAL','',1000)"
        )
        raw.execSQL(
            "INSERT INTO budget_cycles (id,startEpochDay,endEpochDay,status,createdAt) " +
                "VALUES (1,18000,18009,'ACTIVE',1000)"
        )
        raw.execSQL(
            "INSERT INTO day_plans (id,cycleId,epochDay,baselineAt,daysLeft,availableAtBaseline," +
                "emergencyAtBaseline,reserveAtBaseline,freeAtBaseline,planCents,wasReset,createdAt) " +
                "VALUES (1,1,18000,1000,10,80000,0,0,80000,8000,0,1000)"
        )
        raw.execSQL(
            "INSERT INTO transactions (id,type,amountCents,currency,occurredAt,createdAt,merchant," +
                "channel,category,note,status,reversedAt,reversalOfTxId,refundOfTxId,replacesTxId,source) " +
                "VALUES (1,'EXPENSE_CASH',1234,'CNY',1500,1500,'测试商户','微信','餐饮','','POSTED',NULL,NULL,NULL,NULL,'MANUAL')"
        )
        raw.execSQL(
            "INSERT INTO postings (id,txId,accountId,amountCents,role) VALUES (1,1,1,-1234,'PRIMARY')"
        )
        raw.version = 3
        raw.close()
        return dbFile
    }

    @Test
    fun migrate3To4PreservesHistoryAndAddsOnboardingMeta() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        createV3Database(context)

        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(
                MonertiaDatabase.MIGRATION_1_2, MonertiaDatabase.MIGRATION_2_3,
                MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7
            )
            .allowMainThreadQueries()
            .build()
        opened = room

        val accounts = room.accountDao().getAll()
        assertEquals(2, accounts.size)
        assertEquals("CASH", accounts[0].accountType)
        assertEquals("CREDIT", accounts[1].accountType)
        assertEquals(2, room.snapshotDao().getAll().size)
        assertEquals(1, room.transactionDao().getAll().size)
        assertEquals(1, room.transactionDao().getAllPostings().size)
        assertEquals("true", room.appMetaDao().get("onboarding_completed"))
        assertEquals("LEGACY", room.appMetaDao().get("credit_completeness"))
        assertEquals(1L, room.cycleDao().latest()?.id)
        // v5：旧计划归档，不再作为当前 day_plan；旧信用账户生成 legacy profile。
        assertNull(room.dayPlanDao().get(1, 18000))
        assertEquals(1, room.dayPlanHistoryDao().count())
        assertEquals("HUABEI", room.creditProfileDao().getByAccount(2)?.productType)
    }

    @Test
    fun failedMigrationRollsBackWithoutCorruptingV3Data() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = createV3Database(context)

        val failing = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accounts ADD COLUMN accountType TEXT NOT NULL DEFAULT 'OTHER'")
                db.execSQL("CREATE TABLE app_meta (`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))")
                throw IllegalStateException("simulated migration failure")
            }
        }
        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(failing, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7)
            .allowMainThreadQueries()
            .build()
        val result = runCatching { room.openHelper.writableDatabase }
        assertTrue(result.isFailure)
        room.close()

        // 迁移失败必须回滚：仍是 v3、数据还在、没有半截 app_meta/accountType。
        val raw = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            assertEquals(3, raw.version)
            raw.rawQuery("SELECT COUNT(*) FROM accounts", null).use { c ->
                c.moveToFirst()
                assertEquals(2, c.getInt(0))
            }
            raw.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='app_meta'", null).use { c ->
                assertFalse(c.moveToFirst())
            }
            raw.rawQuery("PRAGMA table_info(accounts)", null).use { c ->
                var hasType = false
                while (c.moveToNext()) {
                    if (c.getString(c.getColumnIndexOrThrow("name")) == "accountType") hasType = true
                }
                assertFalse(hasType)
            }
        } finally {
            raw.close()
        }

        // 回滚后的 v3 库仍可被正常迁移。
        val reopened = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(MonertiaDatabase.MIGRATION_3_4, MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7)
            .allowMainThreadQueries()
            .build()
        opened = reopened
        runBlocking {
            assertEquals(2, reopened.accountDao().getAll().size)
            assertEquals("LEGACY", reopened.appMetaDao().get("credit_completeness"))
            assertEquals(1, reopened.dayPlanHistoryDao().count())
        }
    }
}

