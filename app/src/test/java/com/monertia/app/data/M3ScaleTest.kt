package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId

/**
 * M3 规模实测（Robolectric + 真实文件 SQLite，非纯内存；设备为当前开发机 JVM/Robolectric）：
 * - 生成 10,000 与 30,000 笔交易（含 postings），测量账本首页/翻页、关键词搜索、类型+日期筛选、
 *   以及一次完整 refresh（加载全部账本 + 预算/信用/固定/应急计算）的耗时；
 * - 记录数据库文件大小。真实模拟器上的大库导入/查询见 M3 报告“规模与性能”一节（如未做会诚实说明）。
 * 结果写入 deliverables/evidence/m3-tests/scale-results.txt 并打印到测试输出。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3ScaleTest {
    private val dbName = "m3-scale-test.db"
    private var db: MonertiaDatabase? = null
    private var repo: MonertiaRepository? = null
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val f = context.getDatabasePath(dbName)
        f.parentFile?.mkdirs()
        f.delete(); File(f.path + "-wal").delete(); File(f.path + "-shm").delete()
        val room = Room.databaseBuilder(context, MonertiaDatabase::class.java, dbName)
            .allowMainThreadQueries().build()
        db = room
        repo = MonertiaRepository(room, zone)
        room.openHelper.writableDatabase.execSQL(
            "INSERT INTO accounts (id,name,kind,accountType,includeInAvailable,currency,archived,createdAt) " +
                "VALUES (1,'规模现金','CASH','CASH',1,'CNY',0,1000)"
        )
    }

    @After
    fun tearDown() {
        db?.close(); db = null; repo = null
        val context = ApplicationProvider.getApplicationContext<Context>()
        val f = context.getDatabasePath(dbName)
        f.delete(); File(f.path + "-wal").delete(); File(f.path + "-shm").delete()
    }

    private fun bulkInsert(startId: Long, count: Int, now: Long) {
        val sql = db!!.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            val tx = sql.compileStatement(
                "INSERT INTO transactions (id,type,amountCents,currency,occurredAt,createdAt,merchant,channel,category,note,status,source,fundingStatus,prepaidAppliedCents,historicalOnly,revisionCount) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
            )
            val posting = sql.compileStatement("INSERT INTO postings (id,txId,accountId,amountCents,role) VALUES (?,?,?,?,?)")
            for (k in 0 until count) {
                val id = startId + k
                val occurredAt = now - (id * 37_000L) % (300L * 86_400_000L) // 近 300 天，错开秒级时间
                val amount = 100L + (id * 7L) % 20_000L
                val merchant = if (id % 50L == 0L) "咖啡店$id" else "商户$id"
                val type = when (id % 10L) {
                    0L -> "INCOME"
                    1L -> "EXPENSE_CREDIT"
                    2L -> "TRANSFER"
                    else -> "EXPENSE_CASH"
                }
                tx.clearBindings()
                tx.bindLong(1, id); tx.bindString(2, type); tx.bindLong(3, amount); tx.bindString(4, "CNY")
                tx.bindLong(5, occurredAt); tx.bindLong(6, occurredAt); tx.bindString(7, merchant)
                tx.bindString(8, "微信"); tx.bindString(9, "测试分类"); tx.bindString(10, "规模数据 $id")
                tx.bindString(11, "POSTED"); tx.bindString(12, "MANUAL"); tx.bindString(13, "UNKNOWN")
                tx.bindLong(14, 0); tx.bindLong(15, 0); tx.bindLong(16, 0)
                tx.executeInsert()
                posting.clearBindings()
                posting.bindLong(1, id); posting.bindLong(2, id); posting.bindLong(3, 1)
                posting.bindLong(4, if (type == "INCOME") amount else -amount); posting.bindString(5, "CASH_LEG")
                posting.executeInsert()
            }
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    private suspend fun measure(label: String, block: suspend () -> Unit): Long {
        val t0 = System.nanoTime()
        block()
        val ms = (System.nanoTime() - t0) / 1_000_000L
        println("M3SCALE $label: ${ms}ms")
        return ms
    }

    @Test
    fun ledgerPagingSearchAndRefreshAt10kAnd30k() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val r = repo!!
        val now = System.currentTimeMillis()
        val lines = mutableListOf<String>()
        fun log(s: String) { println("M3SCALE $s"); lines += s }

        for ((target, startId) in listOf(10_000 to 1L, 30_000 to 10_001L)) {
            if (target == 10_000) bulkInsert(1L, 10_000, now) else bulkInsert(10_001L, 20_000, now)
            val dbFile = context.getDatabasePath(dbName)
            // 等待/触发一次数据加载，确保 Room 看到原始批量写入的数据。
            r.refresh(now)
            val total = db!!.transactionDao().getAll().size
            assertEquals(target, total)
            log("--- 数据量 $target 笔（DB ${dbFile.length() / 1024} KiB）---")

            var page1: LedgerPage? = null
            val p1 = measure("n=$target 首页 40 笔") {
                page1 = r.ledgerPage(LedgerFilter(), null, null, 40)
            }
            assertTrue(page1!!.items.isNotEmpty() && page1!!.hasMore)
            val p2 = measure("n=$target 第二页 40 笔（keyset）") {
                val p = r.ledgerPage(LedgerFilter(), page1!!.nextBeforeAt, page1!!.nextBeforeId, 40)
                assertTrue(p.items.isNotEmpty())
            }
            val search = measure("n=$target 关键词“咖啡”搜索 40 笔") {
                val p = r.ledgerPage(LedgerFilter(keyword = "咖啡"), null, null, 40)
                assertTrue("搜索应命中咖啡店", p.items.isNotEmpty() && p.items.all { (it.merchant ?: "").contains("咖啡") })
            }
            val filter = measure("n=$target 类型=现金支出 + 近30天筛选 40 笔") {
                val p = r.ledgerPage(
                    LedgerFilter(type = TxType.EXPENSE_CASH, from = now - 30L * 86_400_000L, to = now + 86_400_000L),
                    null, null, 40
                )
                assertTrue(p.items.isNotEmpty())
            }
            val refresh = measure("n=$target 完整 refresh（加载全部账本+预算/信用/固定/应急）") {
                r.refresh(now)
            }
            log("n=$target page1=${p1}ms page2=${p2}ms search=${search}ms filter=${filter}ms refresh=${refresh}ms dbKiB=${dbFile.length() / 1024}")
        }

        val outCandidates = listOf(
            File("../../deliverables/evidence/m3-tests"),
            File("../deliverables/evidence/m3-tests"),
            File("deliverables/evidence/m3-tests")
        )
        val dir = outCandidates.firstOrNull { it.parentFile?.exists() == true } ?: outCandidates.first()
        dir.mkdirs()
        val out = File(dir, "scale-results.txt")
        out.appendText(
            buildString {
                appendLine("M3 规模实测（Robolectric sdk=34，当前开发机 JVM + 真实文件 SQLite，非模拟器）")
                appendLine("时间：${java.time.LocalDateTime.now()}")
                appendLine("构建：debug unit test；数据：10,000 / 30,000 笔现金/信用/收入/转账混合交易，含 postings；")
                appendLine("说明：本结果代表 Robolectric/JVM 上的 Room+SQLite 查询与全量刷新耗时，不等同于真实手机上的人工操作流畅度。")
                appendLine("")
                lines.forEach { appendLine(it) }
                appendLine("")
            }
        )
        println("M3SCALE results written to ${out.absolutePath}")
    }
}
