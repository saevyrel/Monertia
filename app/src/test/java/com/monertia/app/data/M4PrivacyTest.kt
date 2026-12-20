package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.NotificationRecordEntity
import com.monertia.app.data.db.PendingEventEntity
import com.monertia.core.model.AccountKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** M4 原始通知保留：过期自动清理/主动清理全部原文，不破坏交易、去重键、结构化证据、待处理与关联。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M4PrivacyTest {
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = java.time.ZoneId.of("Asia/Shanghai")
    private var now = 0L

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        repo.quickStart(cashCents = 100_000, days = 10)
        repo.confirmNoCredit()
        now = System.currentTimeMillis()
        repo.refresh(now)
    }

    @After
    fun tearDown() { db.close() }

    private suspend fun insertNotif(fp: String, at: Long, title: String, text: String, txId: Long? = null) {
        db.notificationDao().insert(
            NotificationRecordEntity(
                fingerprint = fp, contentHash = "hash-$fp", deliveryKey = "delivery-$fp", notificationKey = null,
                packageName = "com.tencent.mm", title = title, text = text, postTime = at, receivedAt = at,
                parseKind = "PAYMENT", parseAmountCents = 1234L, parseCurrency = "CNY", directionHint = "EXPENSE",
                txKindHint = "PAYMENT", parseChannel = "WECHAT", parseMerchant = "测试商户", confidence = 90,
                parseReasons = "raw-$fp", evidenceType = "NOTIFICATION", status = if (txId != null) "LINKED" else "OBSERVED",
                linkedTxId = txId, deliveryCount = 1, updateVersion = 1, parserVersion = "m1-1", createdAt = at, updatedAt = at
            )
        )
    }

    @Test
    fun clearAllRawTextKeepsTransactionsDedupeAndStructuredEvidence() = runBlocking {
        val cash = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val txId = repo.addManualExpense(600, cash, now, "Coffee")
        repo.refresh(now)
        insertNotif("fp-1", now - 10L * 24 * 3600_000L, "很旧标题", "很旧原文", txId)
        insertNotif("fp-2", now - 60_000L, "新鲜标题", "新鲜原文", txId)
        db.pendingDao().insert(
            PendingEventEntity(
                kind = "PAYMENT", status = "OPEN", directionHint = "EXPENSE", title = "待确认标题", text = "待确认原文",
                sourcePackage = "com.tencent.mm", occurredAt = now - 60_000L, discoveredAt = now - 60_000L, knownAmountCents = 600L
            )
        )
        db.pendingDao().insert(
            PendingEventEntity(
                kind = "PAYMENT", status = "CONFIRMED", directionHint = "EXPENSE", title = "已确认标题", text = "已确认原文",
                sourcePackage = "com.tencent.mm", occurredAt = now - 10L * 24 * 3600_000L, discoveredAt = now - 10L * 24 * 3600_000L,
                knownAmountCents = 600L, resolvedTxId = txId
            )
        )
        val before = repo.rawNotificationStats(now, RAW_NOTIFICATION_RETENTION_DAYS)
        assertEquals(2, before.totalRecords)
        assertEquals(2, before.recordsWithRawText)
        assertEquals(1, before.expiredWithRawText)
        assertEquals(1, before.openPending)
        assertEquals(1, before.openPendingWithRawText)

        // 仅清理过期：新鲜原文和待处理原文保留。
        val pruned = repo.cleanupExpiredRawNotifications(now, RAW_NOTIFICATION_RETENTION_DAYS)
        assertEquals(1, pruned.recordsCleared)
        assertEquals(1, pruned.pendingCleared)
        assertEquals("新鲜标题", db.notificationDao().getAll().first { it.fingerprint == "fp-2" }.title)
        assertEquals("待确认标题", db.pendingDao().getAll().first { it.status == "OPEN" }.title)
        // 再清一次已无过期数据（幂等）。
        val prunedAgain = repo.cleanupExpiredRawNotifications(now, RAW_NOTIFICATION_RETENTION_DAYS)
        assertEquals(0, prunedAgain.recordsCleared)
        assertEquals(0, prunedAgain.pendingCleared)

        // 主动清理全部原文：交易/去重键/结构化证据/待处理结构化字段/关联全部保留。
        val cleared = repo.clearAllRawNotifications(now)
        assertEquals(1, cleared.recordsCleared) // 仅剩新鲜通知仍有原文；旧通知已在过期清理中清空
        assertEquals(1, cleared.pendingCleared) // 仅待处理还有原文；已处理待办此前已清空
        val notifs = db.notificationDao().getAll()
        assertTrue(notifs.all { it.title.isEmpty() && it.text.isEmpty() && it.parseReasons.isEmpty() })
        assertEquals(setOf("hash-fp-1", "hash-fp-2"), notifs.map { it.contentHash }.toSet())
        assertEquals(setOf("delivery-fp-1", "delivery-fp-2"), notifs.map { it.deliveryKey }.toSet())
        assertEquals(setOf("fp-1", "fp-2"), notifs.map { it.fingerprint }.toSet())
        assertTrue(notifs.all { it.parseAmountCents == 1234L && it.parseKind == "PAYMENT" && it.evidenceType == "NOTIFICATION" && it.linkedTxId == txId })
        val pendings = db.pendingDao().getAll()
        assertTrue(pendings.all { it.text.isEmpty() })
        assertTrue(pendings.any { it.status == "OPEN" && it.title == "待处理记录（原文已清理）" && it.knownAmountCents == 600L && it.kind == "PAYMENT" })
        assertTrue(pendings.any { it.status == "CONFIRMED" && it.title == "已处理（原文已清理）" && it.knownAmountCents == 600L && it.resolvedTxId == txId })
        // 交易与修订/预算完全不受清理影响。
        val tx = repo.txDetail(txId)!!
        assertEquals("Coffee", tx.tx.merchant)
        assertEquals(600L, tx.tx.amountCents)
        assertEquals(1, db.transactionDao().getAll().size)
        repo.refresh(now)
        assertEquals(600L, repo.dashboard.value.budget!!.spentCents)
        val after = repo.rawNotificationStats(now, RAW_NOTIFICATION_RETENTION_DAYS)
        assertEquals(2, after.totalRecords)
        assertEquals(0, after.recordsWithRawText)
        assertEquals(0, after.expiredWithRawText)
        assertEquals(1, after.openPending)
        assertEquals(0, after.openPendingWithRawText)
        // 清理全部后重复清理也安全。
        val clearedAgain = repo.clearAllRawNotifications(now)
        assertEquals(0, clearedAgain.recordsCleared)
        assertEquals(0, clearedAgain.pendingCleared)
    }
}
