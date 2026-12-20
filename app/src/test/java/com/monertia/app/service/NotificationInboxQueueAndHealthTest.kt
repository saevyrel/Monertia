package com.monertia.app.service

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.OnboardingConfig
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedMessage
import com.monertia.core.notification.CapturedNotification
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationInboxQueueAndHealthTest {

    private lateinit var tempDir: File
    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository

    @Before
    fun setUp() {
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            tempDir = File(ctx.cacheDir, "qtest-${System.nanoTime()}").apply { mkdirs() }
            db = Room.inMemoryDatabaseBuilder(ctx, MonertiaDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            repo = MonertiaRepository(db)
            repo.onboard(
                OnboardingConfig(
                    cashBalances = mapOf(MonertiaRepository.CASH_WECHAT to 100_000L),
                    creditOutstanding = emptyMap(),
                    supportDays = 30,
                    now = 1_735_000_000_000L
                )
            )
        }
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun listenerOverallStateMatrixSeparatesAllFiveStates() {
        assertEquals(ListenerOverallState.UNAUTHORIZED, evaluateListenerState(false, false, false, false))
        assertEquals(ListenerOverallState.UNAUTHORIZED, evaluateListenerState(false, true, true, true))
        assertEquals(ListenerOverallState.DISCONNECTED, evaluateListenerState(true, false, false, true))
        assertEquals(ListenerOverallState.RECOVERING, evaluateListenerState(true, false, true, true))
        assertEquals(ListenerOverallState.CONNECTED_LEDGER_UNAVAILABLE, evaluateListenerState(true, true, false, false))
        assertEquals(ListenerOverallState.HEALTHY, evaluateListenerState(true, true, false, true))
    }

    @Test
    fun queuePersistsAcrossRestartDeduplicatesAndFlushesOnceWithoutDuplicates() = runBlocking {
        val file = File(tempDir, "pending.json")
        val q1 = NotificationInboxQueue(file, maxItems = 10)
        val n1 = CapturedNotification(
            packageName = "com.tencent.mm",
            notificationKey = "wx-q-1",
            postTime = 1_735_000_010_000L,
            receivedAt = 1_735_000_010_050L,
            title = "微信支付",
            text = "已支付¥12.34",
            bigText = "已支付¥12.34，收款方：测试咖啡",
            textLines = listOf("第1行", "第2行"),
            messages = listOf(CapturedMessage(sender = "微信支付", text = "已支付¥12.34", time = 1_735_000_010_000L)),
            source = CaptureSource.NOTIFICATION
        )
        assertTrue(q1.enqueue(n1) is NotificationInboxQueue.EnqueueResult.Enqueued)
        // 重复投递不会重复入队
        assertTrue(q1.enqueue(n1) is NotificationInboxQueue.EnqueueResult.Duplicate)
        assertEquals(1, q1.size())

        // 模拟进程重启：新建实例读取同一个持久化文件
        val q2 = NotificationInboxQueue(file, maxItems = 10)
        val entries = q2.peekAll()
        assertEquals(1, entries.size)
        val restored = entries.single().captured
        assertEquals("已支付¥12.34，收款方：测试咖啡", restored.bigText)
        assertEquals(listOf("第1行", "第2行"), restored.textLines)
        assertEquals("微信支付", restored.messages.single().sender)

        // 模拟处理中进程崩溃：尚未调用 remove 前重放两次，也只入账 1 笔（Write-Ahead + deliveryKey 幂等）
        val o1 = repo.recordCapturedNotification(restored)
        assertEquals("created", o1.kind)
        val o2 = repo.recordCapturedNotification(restored)
        assertEquals("duplicate", o2.kind)
        assertEquals(1, db.transactionDao().getAll().size)

        assertTrue(q2.remove(entries.single().deliveryKey))
        assertEquals(0, q2.size())
    }

    @Test
    fun queueFullOverflowNeverDropsOldestAndPersistsFaultCount() {
        val file = File(tempDir, "overflow.json")
        val q = NotificationInboxQueue(file, maxItems = 3)
        for (i in 1..5) {
            val res = q.enqueue(
                CapturedNotification(
                    packageName = "com.tencent.mm",
                    notificationKey = "ov-$i",
                    postTime = 1_735_000_000_000L + i * 1000L,
                    receivedAt = 1_735_000_000_000L + i * 1000L,
                    title = "微信支付",
                    text = "已支付¥$i.00",
                    source = CaptureSource.NOTIFICATION
                )
            )
            if (i <= 3) {
                assertTrue("第 $i 条应成功入队", res is NotificationInboxQueue.EnqueueResult.Enqueued)
            } else {
                assertTrue("第 $i 条超限必须显式拒绝", res is NotificationInboxQueue.EnqueueResult.OverflowRejected)
            }
        }
        assertEquals(3, q.size())
        // 严禁静默删除最旧的未处理条目
        val keys = q.peekAll().map { it.captured.notificationKey }
        assertEquals(listOf("ov-1", "ov-2", "ov-3"), keys)
        // 重启后仍可看到溢出故障计数
        val qAfterRestart = NotificationInboxQueue(file, maxItems = 3)
        val fault = qAfterRestart.faultState()
        assertTrue(fault.hasFault)
        assertEquals(2, fault.overflowCount)
        assertEquals(3, fault.pendingCount)
    }

    @Test
    fun corruptQueueFileIsQuarantinedIntactAndFaultPersistsAcrossRestart() {
        val file = File(tempDir, "corrupt.json")
        val rawCorrupt = "{broken-json-evidence!!!"
        file.writeText(rawCorrupt, Charsets.UTF_8)

        val q = NotificationInboxQueue(file, maxItems = 10, clock = { 123456L })
        val fresh = CapturedNotification(
            packageName = "com.tencent.mm",
            notificationKey = "after-corrupt-1",
            postTime = 1_735_000_010_000L,
            receivedAt = 1_735_000_010_050L,
            title = "微信支付",
            text = "已支付¥8.88",
            source = CaptureSource.NOTIFICATION
        )
        val res = q.enqueue(fresh)
        assertTrue(res is NotificationInboxQueue.EnqueueResult.Enqueued)
        assertEquals(1, q.size())

        val fault = q.faultState()
        assertTrue(fault.hasFault)
        assertEquals(1, fault.corruptFiles.size)
        val quarantined = File(tempDir, fault.corruptFiles.single())
        assertTrue(quarantined.isFile)
        assertEquals(rawCorrupt, quarantined.readText(Charsets.UTF_8))

        // 重启后仍暴露已隔离损坏文件
        val q2 = NotificationInboxQueue(file, maxItems = 10)
        assertEquals(1, q2.faultState().corruptFiles.size)
        assertTrue(q2.faultState().hasFault)
    }

    @Test
    fun blankQueueFileIsAlsoQuarantinedAndReported() {
        val file = File(tempDir, "blank.json")
        file.writeText("   ", Charsets.UTF_8)
        val q = NotificationInboxQueue(file, maxItems = 10, clock = { 223344L })
        assertEquals(emptyList<NotificationInboxQueue.Entry>(), q.peekAll())
        val fault = q.faultState()
        assertTrue(fault.hasFault)
        assertEquals(1, fault.corruptFiles.size)
    }

    @Test
    fun unquarantinableStorageFailureDoesNotCrashOrPretendSuccess() {
        val badPath = File(tempDir, "dir_instead_of_file.json").apply { mkdirs() }
        val q = NotificationInboxQueue(badPath, maxItems = 10)
        val sample = CapturedNotification(
            packageName = "com.tencent.mm",
            notificationKey = "sf-1",
            postTime = 1_735_000_010_000L,
            receivedAt = 1_735_000_010_050L,
            title = "微信支付",
            text = "已支付¥1.00",
            source = CaptureSource.NOTIFICATION
        )
        val res = q.enqueue(sample)
        assertTrue(res is NotificationInboxQueue.EnqueueResult.StorageFailed)
    }

    @Test
    fun activeListenerProbeDetectsSilentUnbindWithoutFalseAlarmOnQuietDays() {
        // 正常已绑定，即使通知栏为空（用户几天没消费）也不误判为断连
        assertEquals(
            CaptureListenerService.ProbeStatus.HEALTHY,
            CaptureListenerService.evaluateActiveListenerProbe(
                granted = true,
                hasActiveInstance = true,
                readActiveNotifications = { emptyArray<Any>() }
            ).status
        )
        // 静默解绑：系统返回 null
        assertEquals(
            CaptureListenerService.ProbeStatus.STALE_UNBOUND,
            CaptureListenerService.evaluateActiveListenerProbe(
                granted = true,
                hasActiveInstance = true,
                readActiveNotifications = { null }
            ).status
        )
        // 静默解绑：binder 抛 SecurityException / IllegalStateException
        assertEquals(
            CaptureListenerService.ProbeStatus.STALE_UNBOUND,
            CaptureListenerService.evaluateActiveListenerProbe(
                granted = true,
                hasActiveInstance = true,
                readActiveNotifications = { throw SecurityException("not bound") }
            ).status
        )
        // 授权已撤销
        assertEquals(
            CaptureListenerService.ProbeStatus.UNAUTHORIZED,
            CaptureListenerService.evaluateActiveListenerProbe(
                granted = false,
                hasActiveInstance = true,
                readActiveNotifications = { emptyArray<Any>() }
            ).status
        )
        // 监听实例未绑定
        assertEquals(
            CaptureListenerService.ProbeStatus.DISCONNECTED,
            CaptureListenerService.evaluateActiveListenerProbe(
                granted = true,
                hasActiveInstance = false,
                readActiveNotifications = { emptyArray<Any>() }
            ).status
        )
    }

    @Test
    fun silentUnbindAndForegroundBatteryStatesAreRepresentedIndependently() {
        // 静默解绑：已授权但未连接
        assertEquals(
            ListenerOverallState.DISCONNECTED,
            evaluateListenerState(granted = true, connected = false, recovering = false, ledgerReady = true)
        )
        // 启动恢复后进入 RECOVERING，仍不误报为 HEALTHY
        assertEquals(
            ListenerOverallState.RECOVERING,
            evaluateListenerState(granted = true, connected = false, recovering = true, ledgerReady = true)
        )
        // 前台服务关闭、电池受限不会掩盖真实连接或账本不可用
        assertEquals(
            ListenerOverallState.CONNECTED_LEDGER_UNAVAILABLE,
            evaluateListenerState(granted = true, connected = true, recovering = false, ledgerReady = false)
        )
    }
}
