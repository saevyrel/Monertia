package com.monertia.app.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.channels.Channel
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.monertia.app.AppGraph
import com.monertia.core.notification.NotificationIdentity
import com.monertia.core.notification.NotificationPlatform
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedMessage
import com.monertia.core.notification.CapturedNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 真实通知采集入口。只订阅支付/银行/运营商相关包名；原文仅本地落库。
 * 通知身份使用 StatusBarNotification.key + postTime，内容更新与重复回调由内核区分。
 *
 * 文本提取（M6）：不能只读 EXTRA_TEXT / EXTRA_BIG_TEXT 之一。真实支付/扣费通知经常把
 * 金额、商户、扣费服务放在 BIG_TEXT、TITLE_BIG、TEXT_LINES、SUMMARY_TEXT 或 MessagingStyle
 * 的 EXTRA_MESSAGES 中；旧实现取 EXTRA_TEXT 后就不再读 BIG_TEXT，导致“TEXT 只有『扣费凭证』、
 * 金额在 BIG_TEXT”时漏记。这里提取全部文本字段交给 [com.monertia.core.notification.NotificationPayload]
 * 合并去重，再写入 CapturedNotification；解析/身份哈希/待确认展示/诊断都使用合并结果。
 */
class CaptureListenerService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 回调按到达顺序处理，避免同一 key 的补金额和反向通知在 IO 线程上互换顺序。
    // 通知先写入 NotificationInboxQueue（Write-Ahead），仅在成功入库或来源关闭后才移除。
    private data class Delivery(
        val deliveryKey: String,
        val captured: CapturedNotification,
        val event: PlatformCapture.Event,
        val persisted: Boolean
    )
    private val incoming = Channel<Delivery>(capacity = 128)

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            for (delivery in incoming) {
                val (deliveryKey, captured, event, persisted) = delivery
                val queue = NotificationInboxQueue.get(applicationContext)
                if (!PlatformCapture.enabled(applicationContext, event.source)) {
                    if (persisted) queue.remove(deliveryKey)
                    syncQueueHealth(queue)
                    event.stage("来源已关闭，未写入")
                    continue
                }
                val repo = AppGraph.repoOrNull()
                CaptureHealth.ledgerReady.value = repo != null
                if (repo == null) {
                    if (!persisted) enqueueForRetry(applicationContext, captured)
                    else syncQueueHealth(queue)
                    event.stage("账本未就绪 · 已持久暂存待补处理")
                    CaptureHealth.captureProblem.value = "账本不可用，通知已持久暂存待补处理"
                    continue
                }
                val outcome = flushMutex.withLock {
                    runCatching { repo.recordCapturedNotification(captured) }.onSuccess {
                        if (persisted) queue.remove(deliveryKey)
                        syncQueueHealth(queue)
                    }.getOrElse {
                        if (!persisted) enqueueForRetry(applicationContext, captured)
                        else syncQueueHealth(queue)
                        event.stage("处理失败 · 已持久保留待重试")
                        CaptureHealth.captureProblem.value = "处理通知失败（${it.javaClass.simpleName}），已保留待重试"
                        null
                    }
                } ?: continue
                outcome.auditWarning?.let { CaptureHealth.captureProblem.value = it }
                event.stage(CaptureTrace.describe(outcome))
                // 新回调可能已经处理了提示里的通知。清除旧数，避免继续显示错误数量。
                if (ReconnectReview.hint.count.value > 0 && outcome.kind !in setOf("ignored", "duplicate"))
                    ReconnectReview.hint.clear()
                runCatching {
                    NotificationCenter.notifyCaptureReceipt(this@CaptureListenerService, repo.dashboard.value, outcome)
                    TodayWidgetProvider.refresh(this@CaptureListenerService)
                }.onFailure { CaptureHealth.captureProblem.value = "已处理，通知或组件刷新失败" }
                // 顺便补投递此前暂存的离线/失败通知
                flushPendingQueue(applicationContext)
            }
        }
    }

    override fun onBind(intent: android.content.Intent): android.os.IBinder? {
        ListenerCheck.bound.value = System.currentTimeMillis()
        return super.onBind(intent)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (active !== this) ListenerCheck.reset()
        connectionId++
        active = this
        ListenerCheck.connected.value = System.currentTimeMillis()
        recovery.connected()

        CaptureHealth.connected.value = true
        CaptureHealth.reconnectProblem.value = false
        CaptureHealth.lastFailureReason.value = null
        CaptureHealth.lastProbeAt.value = System.currentTimeMillis()
        CaptureHealth.lastProbeOk.value = true
        AppGraph.init(this)
        CaptureHealth.ledgerReady.value = AppGraph.isReady()
        syncQueueHealth(NotificationInboxQueue.get(this))
        flushPendingQueue(this)
        scope.launch { runCatching { AppGraph.repoOrNull()?.refresh() } }
        val session = connectionId
        ReconnectReview.hint.schedule(scope, {
            active === this && session == connectionId && ReconnectReview.enabled(this) && ListenerStatus.isEnabled(this)
        }) {
            val repo = requireNotNull(AppGraph.repoOrNull())
            VisibleNotifications.preview(repo).review.rows.size
        }
        ListenerRecoveryJobService.sync(this)
        StatusService.start(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (active !== this) return
        val payload = sbn ?: return
        if (payload.packageName == packageName) {
            ListenerCheck.received(payload.id, payload.tag)
            return
        }
        val now = System.currentTimeMillis()
        ListenerCheck.external.value = now
        ListenerCheck.evidence.external()
        val summary = ((payload.notification?.flags ?: 0) and Notification.FLAG_GROUP_SUMMARY) != 0
        val event = PlatformCapture.begin(this, payload.packageName, now, summary) ?: return
        val notification = payload.notification ?: return event.stage("无通知内容", "无可读文本")
        val captured = runCatching {
            buildCaptured(
                packageName = payload.packageName,
                notificationKey = payload.key,
                postTime = payload.postTime,
                receivedAt = now,
                extras = notification.extras ?: Bundle.EMPTY
            )
        }.onFailure {
            event.stage("提取失败", "提取失败")
            CaptureHealth.captureProblem.value = "读取通知字段失败"
        }.getOrNull() ?: return
        val fields = captured.readableFields()
        if (fields == null) return event.noText(summary)
        // Write-Ahead：先落盘持久化队列，再交给处理 worker，闭合进程强杀时的 in-flight 丢失窗口。
        val deliveryKey = NotificationIdentity.deliveryKey(captured)
        val persistResult = enqueueForRetry(applicationContext, captured)
        val persisted = persistResult is NotificationInboxQueue.EnqueueResult.Enqueued ||
            persistResult is NotificationInboxQueue.EnqueueResult.Duplicate
        when (persistResult) {
            is NotificationInboxQueue.EnqueueResult.OverflowRejected -> {
                event.stage("队列已满（累计溢出 ${persistResult.overflowCount} 条）· 尝试直接处理", fields)
            }
            is NotificationInboxQueue.EnqueueResult.StorageFailed -> {
                event.stage("队列暂存失败 · 尝试直接处理", fields)
            }
            else -> event.stage("已落盘 · 排队中", fields)
        }
        if (incoming.trySend(Delivery(deliveryKey, captured, event, persisted)).isFailure) {
            if (persisted) {
                event.stage("处理通道拥塞 · 已持久暂存待补处理")
                CaptureHealth.captureProblem.value = "处理通道拥塞，通知已持久暂存待补处理"
            } else {
                event.stage("处理通道拥塞且暂存失败，存在漏记风险")
                CaptureHealth.captureProblem.value = "处理通道拥塞且队列无法写入（${CaptureHealth.queueOverflowCount.value} 条溢出）"
            }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        disconnected()
    }

    override fun onUnbind(intent: android.content.Intent): Boolean {
        disconnected()
        return super.onUnbind(intent)
    }

    private fun disconnected() {
        // Android 可能先后触发断开、解绑与销毁，旧实例不得清除新实例的状态。
        if (active !== this) return
        active = null
        ReconnectReview.hint.clear()
        ListenerCheck.reset()
        ListenerCheck.disconnected.value = System.currentTimeMillis()
        CaptureHealth.connected.value = false
        reconnectIfGranted(this, initialDelay = 1_000L)
    }

    override fun onDestroy() {
        // 已落盘的通知会在下次连接/守护时幂等重放；仅对未能先落盘的 Channel 残余条目再次尝试暂存。
        while (true) {
            val item = incoming.tryReceive().getOrNull() ?: break
            if (!item.persisted) enqueueForRetry(applicationContext, item.captured)
        }
        disconnected()
        incoming.close() // 处理完已收到的回调再结束
        super.onDestroy()
    }

    internal enum class ProbeStatus {
        UNAUTHORIZED,
        DISCONNECTED,
        HEALTHY,
        STALE_UNBOUND
    }

    internal data class ProbeOutcome(val status: ProbeStatus, val detail: String? = null)

    companion object {
        @Volatile private var connectionId = 0L
        internal fun currentConnection(): Long? = if (active == null) null else connectionId
        internal fun connectedListener(): CaptureListenerService? = active

        @Volatile private var active: CaptureListenerService? = null
        private val retryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val flushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val flushMutex = Mutex()
        private val recovery = ListenerRecovery(retryScope, SystemClock::elapsedRealtime)
        internal val retryStatus get() = recovery.status

        internal val retryResult get() = recovery.result
        internal val retryAttemptCount get() = recovery.attemptCount

        internal fun autoCaptureEnabled(context: Context): Boolean =
            NotificationPlatform.entries.any { PlatformCapture.enabled(context, it) }

        internal fun stopRecovery() {
            retryScope.launch { recovery.stop() }
        }

        /**
         * 纯函数探活判定：
         * - 仅依赖权限与 binder / activeNotifications 可达性，绝不因“用户长时间未消费、无外部回调”误判为断连。
         * - activeNotifications 返回空数组视为正常；返回 null 或抛出异常视为静默解绑/binder 失效。
         */
        internal fun evaluateActiveListenerProbe(
            granted: Boolean,
            hasActiveInstance: Boolean,
            readActiveNotifications: () -> Array<*>?
        ): ProbeOutcome {
            if (!granted) return ProbeOutcome(ProbeStatus.UNAUTHORIZED, "通知使用权已撤销")
            if (!hasActiveInstance) return ProbeOutcome(ProbeStatus.DISCONNECTED, "监听实例未绑定")
            return try {
                val list = readActiveNotifications()
                if (list == null) {
                    ProbeOutcome(ProbeStatus.STALE_UNBOUND, "系统未返回通知列表，疑似静默解绑")
                } else {
                    ProbeOutcome(ProbeStatus.HEALTHY)
                }
            } catch (e: Exception) {
                ProbeOutcome(ProbeStatus.STALE_UNBOUND, "监听通道异常（${e.javaClass.simpleName}），疑似静默解绑")
            }
        }

        /**
         * 由前台守护（60s）与 JobScheduler（15min）调用：
         * 不仅检查进程内 connected 标记，还会对活跃 binder 执行只读 activeNotifications 探活，
         * 识别系统无回调静默解绑并立即降级重连。
         */
        internal suspend fun verifyAndRecover(context: Context): ProbeOutcome = withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val granted = ListenerStatus.isEnabled(app)
            val enabled = autoCaptureEnabled(app)
            if (!granted || !enabled) {
                val current = active
                if (current != null && !granted) {
                    active = null
                    CaptureHealth.connected.value = false
                    ListenerCheck.disconnected.value = System.currentTimeMillis()
                }
                stopRecovery()
                ListenerRecoveryJobService.cancel(app)
                CaptureHealth.lastProbeAt.value = System.currentTimeMillis()
                CaptureHealth.lastProbeOk.value = if (!granted) false else null
                return@withContext ProbeOutcome(
                    if (!granted) ProbeStatus.UNAUTHORIZED else ProbeStatus.DISCONNECTED,
                    if (!granted) "通知使用权已撤销" else "自动记账来源已关闭"
                )
            }
            val service = active
            val outcome = evaluateActiveListenerProbe(
                granted = true,
                hasActiveInstance = service != null,
                readActiveNotifications = { service?.activeNotifications }
            )
            CaptureHealth.lastProbeAt.value = System.currentTimeMillis()
            when (outcome.status) {
                ProbeStatus.HEALTHY -> {
                    CaptureHealth.lastProbeOk.value = true
                    CaptureHealth.connected.value = true
                }
                ProbeStatus.STALE_UNBOUND -> {
                    CaptureHealth.lastProbeOk.value = false
                    CaptureHealth.lastFailureReason.value = outcome.detail
                    if (active === service && service != null) {
                        // A stale binder can leave the service instance alive while requestRebind()
                        // silently has no effect. Ask Android to tear down this binding first,
                        // then let the recovery loop issue a fresh requestRebind().
                        runCatching { service.requestUnbind() }
                        // onListenerConnected may win the race while requestUnbind is in flight.
                        // Never clear a newer service instance or its health evidence.
                        if (active === service) {
                            active = null
                            ReconnectReview.hint.clear()
                            ListenerCheck.reset()
                            ListenerCheck.disconnected.value = System.currentTimeMillis()
                        }
                    }
                    CaptureHealth.connected.value = false
                    reconnectIfGranted(app)
                }
                ProbeStatus.DISCONNECTED -> {
                    CaptureHealth.lastProbeOk.value = false
                    CaptureHealth.connected.value = false
                    reconnectIfGranted(app)
                }
                ProbeStatus.UNAUTHORIZED -> {
                    CaptureHealth.lastProbeOk.value = false
                    CaptureHealth.connected.value = false
                    stopRecovery()
                    ListenerRecoveryJobService.cancel(app)
                }
            }
            outcome
        }

        private fun syncQueueHealth(queue: NotificationInboxQueue) {
            val fault = queue.faultState()
            CaptureHealth.queuePendingCount.value = fault.pendingCount
            CaptureHealth.queueOverflowCount.value = fault.overflowCount
            CaptureHealth.queueCorruptCount.value = fault.corruptFiles.size
            if (fault.hasFault) {
                CaptureHealth.captureProblem.value = fault.lastError
            }
        }

        private fun enqueueForRetry(
            context: Context,
            captured: CapturedNotification
        ): NotificationInboxQueue.EnqueueResult {
            val queue = NotificationInboxQueue.get(context)
            val result = queue.enqueue(captured)
            syncQueueHealth(queue)
            return result
        }

        internal fun flushPendingQueue(context: Context) {
            val app = context.applicationContext
            flushScope.launch {
                flushMutex.withLock {
                    val queue = NotificationInboxQueue.get(app)
                    val entries = queue.peekAll()
                    syncQueueHealth(queue)
                    if (entries.isEmpty()) return@withLock
                    val repo = AppGraph.repoOrNull()
                    CaptureHealth.ledgerReady.value = repo != null
                    if (repo == null) return@withLock
                    var processedAny = false
                    for (entry in entries) {
                        val source = NotificationPlatform.resolve(entry.captured.packageName)
                        if (source != null && !PlatformCapture.enabled(app, source)) {
                            queue.remove(entry.deliveryKey)
                            continue
                        }
                        val ok = runCatching {
                            val outcome = repo.recordCapturedNotification(entry.captured)
                            outcome.auditWarning?.let { CaptureHealth.captureProblem.value = it }
                            runCatching {
                                NotificationCenter.notifyCaptureReceipt(app, repo.dashboard.value, outcome)
                                TodayWidgetProvider.refresh(app)
                            }
                            processedAny = true
                        }.isSuccess
                        if (ok) {
                            queue.remove(entry.deliveryKey)
                        } else {
                            // DB/IO 暂不可用，保留在队列中等待下一轮守护重试
                            break
                        }
                    }
                    val afterFault = queue.faultState()
                    CaptureHealth.queuePendingCount.value = afterFault.pendingCount
                    CaptureHealth.queueOverflowCount.value = afterFault.overflowCount
                    CaptureHealth.queueCorruptCount.value = afterFault.corruptFiles.size
                    if (processedAny && afterFault.pendingCount == 0 && !afterFault.hasFault &&
                        CaptureHealth.captureProblem.value?.contains("暂存") == true
                    ) {
                        CaptureHealth.captureProblem.value = null
                    }
                }
            }
        }

        // 仅限用户主动操作。requestUnbind 后平台不一定再回调 onListenerDisconnected。
        internal fun restartListening(context: Context): String {
            if (!ListenerStatus.isEnabled(context)) return "请先开启通知使用权"
            val current = active
            if (current == null) {
                reconnectIfGranted(context)
                return "正在等待系统连接"
            }
            return runCatching {
                current.requestUnbind()
                current.disconnected()
                "已请求重新连接，等待系统回调"
            }.getOrElse { "系统未允许断开（${it.javaClass.simpleName}），请检查通知使用权" }
        }

        fun reconnectIfGranted(context: Context, initialDelay: Long = 0L, forceNow: Boolean = false) {
            val app = context.applicationContext
            retryScope.launch {
                if (!ListenerStatus.isEnabled(app) || !autoCaptureEnabled(app)) {
                    recovery.stop()
                    ListenerRecoveryJobService.cancel(app)
                    return@launch
                }
                if (active != null) return@launch
                ListenerRecoveryJobService.sync(app)
                recovery.start(
                    needed = { active == null && ListenerStatus.isEnabled(app) && autoCaptureEnabled(app) },
                    initialDelay = initialDelay,
                    forceNow = forceNow
                ) {
                    ListenerCheck.requested.value = System.currentTimeMillis()
                    requestRebind(ComponentName(app, CaptureListenerService::class.java))
                }
            }
        }

        // 仅由用户点击触发。快照只统计，不走入账队列，也不冒充实时回调。
        internal suspend fun inspectWechat(): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
            val service = active ?: return@withContext "监听未连接，无法检查"
            if (!PlatformCapture.enabled(service, NotificationPlatform.WECHAT))
                return@withContext "微信来源已关闭，未读取通知。可在自动记账中开启。"
            val visible = runCatching { service.activeNotifications }.getOrNull()
                ?: return@withContext "系统未返回通知列表，请重新连接"
            val parser = com.monertia.core.notification.NotificationParser()
            var total = 0
            var payments = 0
            var failed = 0
            for (item in visible) {
                if (NotificationPlatform.resolve(item.packageName) != NotificationPlatform.WECHAT) continue
                total++
                runCatching {
                    val captured = buildCaptured(item.packageName, item.key, item.postTime,
                        System.currentTimeMillis(), item.notification.extras ?: Bundle.EMPTY)
                    val parsed = parser.parse(captured)
                    if (parsed.kind == com.monertia.core.notification.ParsedKind.TRANSACTION &&
                        parsed.directionHint == com.monertia.core.notification.DirectionHint.EXPENSE &&
                        parsed.amountCents != null) payments++
                }.onFailure { failed++ }
            }
            if (active !== service) "连接已变化，请重新检查"
            else "系统返回微信通知 $total 条，识别出带金额的支出 $payments 条，读取失败 $failed 条。仅检查，未写账。"
        }

        /**
         * 从通知 extras 提取全部可用文本字段（internal 便于 Robolectric 单测）。
         * title/text 保留主字段；其余字段另存，由 core 的 NotificationPayload 统一合并去重
         * （这样同一 notificationKey 下 BIG_TEXT/TEXT_LINES/MESSAGES 更新会改变 contentHash → CONTENT_UPDATE）。
         */
        internal fun buildCaptured(
            packageName: String,
            notificationKey: String?,
            postTime: Long,
            receivedAt: Long,
            extras: Bundle
        ): CapturedNotification {
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
            val titleBig = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val summaryText = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val textLines = extractTextLines(extras)
            val messages = extractMessages(extras)
            return CapturedNotification(
                packageName = packageName,
                notificationKey = notificationKey,
                postTime = postTime,
                receivedAt = receivedAt,
                title = title,
                text = text,
                subText = subText,
                source = CaptureSource.NOTIFICATION,
                titleBig = titleBig,
                bigText = bigText,
                summaryText = summaryText,
                textLines = textLines,
                messages = messages
            )
        }

        /** Notification.EXTRA_TEXT_LINES（InboxStyle 多行）；逐行保留，空行丢弃。 */
        private fun extractTextLines(extras: Bundle): List<String> {
            val lines = runCatching { extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) }.getOrNull()
                ?: return emptyList()
            return lines.mapNotNull { it?.toString()?.trim()?.takeIf { line -> line.isNotEmpty() } }
        }

        /**
         * Notification.EXTRA_MESSAGES（MessagingStyle）。
         * 系统写入的是 Bundle[]：常见键为 "text"(CharSequence)、"time"(Long)、
         * "sender"(CharSequence，旧版) 与 "sender_person"(Parcelable，API 28+ 的 android.app.Person)。
         * 这里不直接引用 android.app.Person（minSdk 26 兼容），sender_person 通过反射取 getName()；
         * 某些通知/ROM 的 extras 不可反序列化时静默降级为空（不阻塞主通知文本采集）。
         */
        @Suppress("DEPRECATION")
        private fun extractMessages(extras: Bundle): List<CapturedMessage> {
            val raw = runCatching { extras.getParcelableArray(Notification.EXTRA_MESSAGES) }.getOrNull()
                ?: return emptyList()
            return raw.mapNotNull { item ->
                val bundle = item as? Bundle ?: return@mapNotNull null
                val body = runCatching { bundle.getCharSequence("text")?.toString() }.getOrNull()?.trim().orEmpty()
                if (body.isEmpty()) return@mapNotNull null
                val legacySender = runCatching { bundle.getCharSequence("sender")?.toString() }.getOrNull()?.trim()
                val personName = runCatching {
                    val person = bundle.get("sender_person") as? Parcelable ?: return@runCatching null
                    person.javaClass.getMethod("getName").invoke(person) as? CharSequence
                }.getOrNull()?.toString()?.trim()
                val sender = (personName?.takeIf { it.isNotEmpty() } ?: legacySender?.takeIf { it.isNotEmpty() })
                val time = runCatching { bundle.getLong("time") }.getOrNull()?.takeIf { it > 0L }
                CapturedMessage(
                    sender = sender,
                    text = body,
                    time = time
                )
            }
        }
    }
}
