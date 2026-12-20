package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.MonertiaDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M1 迁移验证：
 * - 当前数据库为 v2；MIGRATION_1_2 必须能在“缺少 import_batches 的 v1 形态”上补齐表并保留旧数据。
 * - 真实 v1 schema JSON 由 Room 导出机制保证；本测试验证迁移 SQL 与数据保留。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationM1Test {

    private lateinit var db: MonertiaDatabase

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun migration1To2AddsImportBatchAndPreservesData() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.accountDao().insert(AccountEntity(name = "迁移保留账户", kind = "CASH"))
        val support = db.openHelper.writableDatabase
        // 模拟 v1：没有 import_batches 表
        support.execSQL("DROP TABLE IF EXISTS import_batches")
        support.execSQL("DROP INDEX IF EXISTS index_import_batches_sourceSystem_batchRef")
        MonertiaDatabase.MIGRATION_1_2.migrate(support)
        support.query("SELECT name FROM sqlite_master WHERE type='table' AND name='import_batches'").use {
            assertTrue("import_batches 应由迁移创建", it.moveToFirst())
        }
        support.query("SELECT COUNT(*) FROM accounts").use {
            it.moveToFirst()
            assertEquals(1, it.getInt(0))
        }
        assertTrue(db.accountDao().getAll().any { it.name == "迁移保留账户" })
    }

}
