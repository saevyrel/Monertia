package com.monertia.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupCrypto
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.backup.BackupMeta
import com.monertia.app.data.db.DatabaseGuardResult
import com.monertia.app.data.db.DatabaseSafetyGuard
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.CreditProductType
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
 * M6 v6 -> v7 真实迁移：
 * - 用 6.json 建旧库（含账户/信用账户/信用资料/快照/交易/预算），仅用 MIGRATION_6_7 打开 Room v7；
 * - 旧数据、信用资料原有字段保持不变；新列 repaymentRule 默认 UNSET、currentDueCents/currentDueEpochDay 为 null；
 * - 不伪造本月账单/消费；旧备份（v6）经 BackupManager staging 迁移到 v7 后仍可读且保留旧资料。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6MigrationV6V7Test {
    private val dbName = "migration-v6-v7-test.db"
    private var opened: MonertiaDatabase? = null
    private val pass = "M6-migration-test-passphrase"

    @After
    fun tearDown() {
        opened?.close(); opened = null
    }

    private fun schemaFile(version: Int): File {
        val relative = "schemas/com.monertia.app.data.db.MonertiaDatabase/$version.json"
        return listOf(File(relative), File("app/$relative"), File("../app/$relative")).firstOrNull { it.exists() }
            ?: error("找不到 $version.json")
    }

    private fun createV6File(file: File) {
        val schema = JSONObject(schemaFile(6).readText()).getJSONObject("database")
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
            raw.execSQL("INSERT INTO app_meta (key,value) VALUES ('onboarding_completed','true')")
            raw.execSQL("INSERT INTO app_meta (key,value) VALUES ('default_account_id','1')")
            raw.execSQL("INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) VALUES (1,'合成现金','CASH','CASH',1,'CNY',0,1000)")
            raw.execSQL("INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) VALUES (2,'合成白条','CREDIT','CREDIT',1,'CNY',0,1000)")
            raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (1,1,1000,150000,'INITIAL','',1000)")
            raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (2,2,1000,-456005,'INITIAL','',1000)")
            raw.execSQL("INSERT INTO budget_cycles (id,startEpochDay,endEpochDay,status,createdAt) VALUES (1,20000,20014,'ACTIVE',1000)")
            raw.execSQL(
                "INSERT INTO credit_profiles (id,accountId,productType,displayName,statementDay,repaymentDay,legacy,note,createdAt,updatedAt) " +
                    "VALUES (1,2,'BAITIAO','合成白条',NULL,NULL,1,'旧版信用资料',1000,1000)"
            )
            raw.version = 6
        } finally {
            raw.close()
        }
    }

    @Test
    fun migrate6To7PreservesOldCreditProfileAndDefaultsRuleUnset() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        createV6File(dbFile)

        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(MonertiaDatabase.MIGRATION_6_7)
            .allowMainThreadQueries().build()
        opened = room
        assertEquals(7, room.openHelper.readableDatabase.version)
        assertEquals(2, room.accountDao().getAll().size)
        val profile = room.creditProfileDao().getByAccount(2)!!
        // 旧资料原样保留，不伪造月付规则或本期应还账单。
        assertEquals("合成白条", profile.displayName)
        assertEquals("BAITIAO", profile.productType)
        assertEquals(true, profile.legacy)
        assertEquals("旧版信用资料", profile.note)
        assertEquals("UNSET", profile.repaymentRule)
        assertNull(profile.currentDueCents)
        assertNull(profile.currentDueEpochDay)
        assertTrue(room.creditBillDao().getByAccount(2).isEmpty())
        assertTrue(room.creditPlanDao().getByAccount(2).isEmpty())

        val repo = MonertiaRepository(room, java.time.ZoneId.of("Asia/Shanghai"))
        repo.refresh(20000L * 86_400_000L + 3_600_000L)
        val state = repo.dashboard.value
        assertTrue(state.onboarded)
        val p = state.credit!!.products.single { it.accountId == 2L }
        assertEquals(456_005L, p.debtCents)
        // 迁移只加列：旧数据不丢失，且 M6 新字段可读（默认值）。
        assertEquals("合成白条", p.profile!!.displayName)
        assertEquals("UNSET", p.profile!!.repaymentRule)
        assertFalse(state.budgetSkipped)
    }

    @Test
    fun v6EncryptedBackupStagesAndMigratesToV7() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val src = File(context.cacheDir, "m6-v6-src-${System.nanoTime()}.db")
        runCatching { src.delete() }
        createV6File(src)
        val bytes = src.readBytes()
        val encrypted = BackupCrypto.encrypt(
            bytes, pass,
            BackupMeta(appVersion = "0.6.1-m5", schemaVersion = 6, exportedAt = 1_000L, dbSha256 = BackupCrypto.sha256Hex(bytes))
        )
        val decrypted = BackupCrypto.decrypt(encrypted, pass)
        val staged = BackupManager.stageAndValidate(context, decrypted.dbBytes)
        try {
            assertEquals(6, staged.originalVersion)
            assertEquals(7, staged.schemaVersion)
            assertEquals(1L, staged.tableCounts["credit_profiles"])
            assertEquals(2L, staged.tableCounts["accounts"])
            // staging 库已真实迁移到 v7，可直接用 Room v7 打开并读取旧信用资料。
            val raw = SQLiteDatabase.openDatabase(staged.stagingFile.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                raw.rawQuery("PRAGMA user_version", null).use { c ->
                    assertTrue(c.moveToFirst()); assertEquals(7, c.getInt(0))
                }
                raw.rawQuery("SELECT repaymentRule, currentDueCents, currentDueEpochDay FROM credit_profiles WHERE id=1", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("UNSET", c.getString(0))
                    assertTrue(c.isNull(1))
                    assertTrue(c.isNull(2))
                }
            } finally {
                raw.close()
            }
        } finally {
            runCatching { src.delete() }
            // staging 文件由测试清理；正式恢复流程会自行清理。
            runCatching { staged.stagingFile.delete() }
            runCatching { File(staged.stagingFile.path + "-wal").delete() }
            runCatching { File(staged.stagingFile.path + "-shm").delete() }
        }
    }

    /**
     * 回归：M6 把 Schema 升到 v7 后，升级完成再次冷启动不能被 DatabaseSafetyGuard 误判为“数据版本较新/降级”。
     * 真实故障：TARGET_VERSION 停留在 6 时，v6→v7 首次升级成功，第二次启动即被阻止打开。
     */
    @Test
    fun v7AfterUpgradeIsNotBlockedAsNewerVersionOnRelaunch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "m6-guard-relaunch.db"
        val dbFile = context.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        runCatching { dbFile.delete() }
        runCatching { File(dbFile.path + "-wal").delete() }
        runCatching { File(dbFile.path + "-shm").delete() }
        createV6File(dbFile)

        // 第一次启动（v6 旧库）：允许迁移并先生成升级前安全副本。
        val firstGuard = DatabaseSafetyGuard.prepare(context, name)
        assertTrue(firstGuard is DatabaseGuardResult.Proceed)
        assertNotNull((firstGuard as DatabaseGuardResult.Proceed).safetyCopyDir)

        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, name)
            .addMigrations(MonertiaDatabase.MIGRATION_6_7)
            .allowMainThreadQueries().build()
        opened = room
        assertEquals(7, room.openHelper.readableDatabase.version)
        room.close()
        opened = null

        // 第二次启动（已是 v7 当前版本）：必须继续打开，而不是提示“数据版本较新”。
        val secondGuard = DatabaseSafetyGuard.prepare(context, name)
        assertTrue(
            "v7 当前版本被误判为降级：$secondGuard",
            secondGuard is DatabaseGuardResult.Proceed
        )
        val reopened = Room.databaseBuilder(context, MonertiaDatabase::class.java, name)
            .allowMainThreadQueries().build()
        opened = reopened
        assertEquals(7, reopened.openHelper.readableDatabase.version)
        assertEquals(2, reopened.accountDao().getAll().size)
        runCatching { dbFile.delete() }
        runCatching { File(dbFile.path + "-wal").delete() }
        runCatching { File(dbFile.path + "-shm").delete() }
        Unit
    }
}
