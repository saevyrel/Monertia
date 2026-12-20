package com.monertia.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * v5 -> v7 真实迁移：用 5.json 建旧库，写入旧账户/快照/交易，用 MIGRATION_5_6 + MIGRATION_6_7 打开 Room v7；
 * 验证旧数据保留、新增列默认值、transaction_revisions 表建立、旧快照/余额不变。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3MigrationV5V6Test {
    private val dbName = "migration-v5-v6-test.db"
    private var opened: MonertiaDatabase? = null

    @After
    fun tearDown() {
        opened?.close(); opened = null
    }

    private fun schemaFile(version: Int): File {
        val relative = "schemas/com.monertia.app.data.db.MonertiaDatabase/$version.json"
        return listOf(File(relative), File("app/$relative"), File("../app/$relative")).firstOrNull { it.exists() }
            ?: error("找不到 $version.json")
    }

    @Test
    fun migrate5To6PreservesLedgerAndAddsM3ColumnsAndRevisionTable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        val schema = JSONObject(schemaFile(5).readText()).getJSONObject("database")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val table = e.getString("tableName")
            raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.optJSONArray("setupQueries")
        if (setup != null) for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
        raw.execSQL("INSERT INTO app_meta (key,value) VALUES ('onboarded','true')")
        raw.execSQL("INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) VALUES (1,'现金','CASH','CASH',1,'CNY',0,1000)")
        raw.execSQL("INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) VALUES (2,'花呗','CREDIT','CREDIT',1,'CNY',0,1000)")
        raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (1,1,1000,100000,'INITIAL','',1000)")
        raw.execSQL("INSERT INTO balance_snapshots (id,accountId,asOf,balanceCents,reason,note,createdAt) VALUES (2,2,1000,-20000,'INITIAL','',1000)")
        raw.execSQL(
            "INSERT INTO transactions (id,type,amountCents,currency,occurredAt,createdAt,merchant,channel,category,note,status," +
                "source,fundingStatus,prepaidAppliedCents) VALUES (1,'EXPENSE_CASH',1234,'CNY',1500,1500,'旧商户','微信','餐饮','旧备注','POSTED','MANUAL','UNKNOWN',0)"
        )
        raw.execSQL("INSERT INTO postings (id,txId,accountId,amountCents,role) VALUES (1,1,1,-1234,'CASH_LEG')")
        raw.execSQL("INSERT INTO allocations (id,txId,funding,amountCents,note) VALUES (1,1,'DAILY',1234,'')")
        raw.execSQL("INSERT INTO budget_cycles (id,startEpochDay,endEpochDay,status,createdAt) VALUES (1,20000,20009,'ACTIVE',1000)")
        raw.execSQL("INSERT INTO fixed_costs (id,cycleId,name,plannedCents,dueAt) VALUES (1,1,'旧房租',20000,NULL)")
        raw.execSQL("INSERT INTO emergency_fund (id,targetCents,initialBalanceCents,initialAt) VALUES (1,30000,5000,1000)")
        raw.version = 5
        raw.close()

        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .addMigrations(MonertiaDatabase.MIGRATION_5_6, MonertiaDatabase.MIGRATION_6_7)
            .allowMainThreadQueries().build()
        opened = room
        assertEquals(7, room.openHelper.readableDatabase.version)
        assertEquals(2, room.accountDao().getAll().size)
        assertEquals(1, room.transactionDao().getAll().size)
        val tx = room.transactionDao().getAll().single()
        assertEquals(1234L, tx.amountCents)
        assertEquals("旧商户", tx.merchant)
        assertEquals(false, tx.historicalOnly)
        assertEquals(0, tx.revisionCount)
        assertNull(tx.editedAt)
        // 旧账户 archivedAt 为空、旧固定支出保留且 M3 状态默认；新表存在且空。
        assertNull(room.accountDao().getById(1)!!.archivedAt)
        val fixed = room.fixedCostDao().getAll().single()
        assertEquals(20000L, fixed.plannedCents)
        assertEquals("PLANNED", fixed.status)
        assertEquals(0L, fixed.paidCents)
        assertEquals(0, room.transactionRevisionDao().forTx(1).size)
        // 旧余额/快照不变；M3 迁移不改账。
        val repo = MonertiaRepository(room, java.time.ZoneId.of("Asia/Shanghai"))
        val before = repo.accountDetailView(1)!!.balanceCents
        assertEquals(98_766L, before) // 初始快照 100000，1500 时刻旧交易 -1234：迁移不改账
        assertEquals(30000L, room.emergencyDao().getFund()!!.targetCents)
        assertEquals(5000L, room.emergencyDao().getFund()!!.initialBalanceCents)
    }
}
