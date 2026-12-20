package com.monertia.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.monertia.app.AppGraph
import com.monertia.app.DeepLink
import com.monertia.app.MainActivity
import com.monertia.app.R
import com.monertia.app.data.CaptureOutcome
import com.monertia.core.model.TxStatus
import com.monertia.app.data.DashboardState
import com.monertia.app.data.PendingView
import com.monertia.app.data.TxListItem
import com.monertia.app.ui.m5.theme.M5Colors
import com.monertia.app.ui.m5.theme.M5LockPrivacy
import com.monertia.app.ui.m5.theme.M5Mode
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.app.ui.m5.theme.m5Colors
import java.util.concurrent.ConcurrentHashMap

/**
 * Monertia M5 V3.2 real Android system surfaces (0.6.1 native redesign).
 *
 * - **Monertia Live** (`ID_STATUS = 5101`, channel `monertia_status_v2`): one persistent, silent, in-place
 *   updated **standard** notification — native title / text / BigText + system progress bar. No custom content
 *   view, no bitmap card, no self-drawn header: the system app header already shows "Monertia" (brand M small
 *   icon), so there is no duplicate brand and no nested card. Copy comes from [M6LiveCopy] (pure, testable).
 *   Tap opens Today (`M5Links.PAGE_TODAY`).
 * - **Receipt** (`monertia_receipt_v2`): event-based ordinary notification after an automatic financial
 *   change; it is dismissible, uses the normal lock-screen channel, and keeps `EXTRA_OPEN_TX`.
 * - **Pending** (`monertia_pending`): silent notification per open pending; tap opens Inbox
 *   (`M5Links.EXTRA_OPEN_PAGE = "inbox"`); reconciled on every state update, cancelled when resolved.
 *
 * Lock screen / channels (0.6.1):
 * - 0.6.0 used `monertia_status` at IMPORTANCE_LOW. Android channel importance and lockscreen visibility are
 *   immutable after first creation, so a low-importance channel can never be raised in place. 0.6.1 creates
 *   `monertia_status_v2` (IMPORTANCE_DEFAULT, sound null, vibration off, lights off, badge off,
 *   lockscreen visibility PRIVATE) and, on refresh/upgrade, cancels the old-channel Live and deletes the old
 *   channel. IMPORTANCE_DEFAULT is still below heads-up (that needs HIGH) and the channel is sound/vibration
 *   free; onlyAlertOnce + channel defaults 0 keep updates quiet while the notification remains eligible for lock-screen presentation.
 * - A new channel id is required exactly because importance/lockscreen visibility are immutable; users who
 *   manually lower the v2 channel to "silent"/"off" will again lose lock-screen display — the in-app
 *   "通知与锁屏" guide shows the live channel state and opens the system channel settings.
 * - `publicVersion` is a normal notification built with the same native API. Android uses it **only on a
 *   secure lock screen**; on an insecure lock screen (swipe only) Android shows the main content regardless of
 *   lockPrivacy. OEM lock screens (including OriginOS) may additionally hide/allow ongoing notifications by
 *   their own rules. A financial change also posts the ordinary Receipt notification, which is the fallback
 *   lock-screen reminder on systems that do not show an ongoing foreground-service notification. No custom
 *   lock UI or overlay is used.
 *
 * Privacy is resolved before posting ([M6LiveCopy] / [M6InstantCopy]):
 * - `hideAmounts` (global) forces HIDDEN on every surface: Live, receipt, pending, widgets.
 * - `lockPrivacy` (0 FULL / 1 STATE_ONLY / 2 HIDDEN) also shapes the main notification while locked; the unlocked
 *   shade always shows full content unless global hide is on.
 * - The public version never carries an exact amount, merchant, last4 or raw notification text unless
 *   lockPrivacy is FULL (or global hide is off and lockPrivacy is FULL).
 */
object NotificationCenter {
    /** Current Live channel (0.6.1). IMPORTANCE_DEFAULT + silent settings; eligible for lock screen. */
    const val CHANNEL_STATUS_V2 = "monertia_status_v2"

    /** 0.6.0 Live channel (IMPORTANCE_LOW, immutable). Cancelled/deleted during migration; never posted to again. */
    const val LEGACY_CHANNEL_STATUS = "monertia_status"

    /** User-facing channel name; the app header already shows "Monertia", so the channel is just "预算状态". */
    const val CHANNEL_STATUS_NAME = "预算状态"

    const val CHANNEL_ALERT = "monertia_alert"
    const val CHANNEL_PENDING = "monertia_pending"
    /** Ordinary, dismissible financial-event channel. The v2 id upgrades installs that had a LOW channel. */
    const val CHANNEL_RECEIPT = "monertia_receipt_v2"

    /** Previous LOW/silent receipt channel. It is removed during channel migration. */
    const val LEGACY_CHANNEL_RECEIPT = "monertia_receipt"

    /** Stable ongoing Live notification id (also the foreground-service notification id). */
    const val ID_STATUS = 5101

    private const val PREFS = "monertia_surface_prefs"
    private const val KEY_PENDING_NOTIFIED = "pending_notified_ids"

    private const val TAG_RECEIPT_PREFIX = "receipt:"
    private const val TAG_PENDING_PREFIX = "pending:"
    private const val ID_RECEIPT_BASE = 5200
    private const val ID_RECEIPT_SPAN = 100_000
    private const val ID_PENDING_BASE = 200_000
    private const val ID_PENDING_SPAN = 100_000

    private val receiptFingerprints = ConcurrentHashMap<Long, String>()

    private fun receiptTag(txId: Long): String = TAG_RECEIPT_PREFIX + txId
    private fun receiptId(txId: Long): Int = ID_RECEIPT_BASE + ((txId % ID_RECEIPT_SPAN).toInt().let { if (it < 0) it + ID_RECEIPT_SPAN else it })
    private fun pendingTag(pendingId: Long): String = TAG_PENDING_PREFIX + pendingId
    private fun pendingNotifId(pendingId: Long): Int =
        ID_PENDING_BASE + ((pendingId % ID_PENDING_SPAN).toInt().let { if (it < 0) it + ID_PENDING_SPAN else it })

    // ---------------------------------------------------------------- appearance (shared prefs, off-composition)

    /** Resolves the current M5 theme off-composition: persisted prefs + system uiMode (same as widgets). */
    private fun surfaceColors(context: Context): M5Colors {
        runCatching { M5Prefs.init(context) }
        val dark = when (M5Prefs.mode) {
            M5Mode.LIGHT -> false
            M5Mode.DARK -> true
            M5Mode.SYSTEM ->
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
        }
        return m5Colors(M5Prefs.themeIndex, dark)
    }

    private fun resolveLockPrivacy(context: Context): M5LockPrivacy {
        runCatching { M5Prefs.init(context) }
        return M5Prefs.lockPrivacy
    }

    // ---------------------------------------------------------------- channels

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channelName = runCatching { context.getString(R.string.m5_notif_channel_name) }.getOrDefault(CHANNEL_STATUS_NAME)
        val channelDescription = runCatching { context.getString(R.string.m5_notif_channel_description) }
            .getOrDefault("锁屏与通知栏中的今日预算状态；静默更新，不发声、不振动、不弹出")
        // 0.6.1 new Live channel: IMPORTANCE_DEFAULT, sound null, no vibration/lights/badge, lock-screen
        // visibility PRIVATE. Not HIGH → no heads-up; silent settings keep it quiet. Android never raises the
        // importance of an existing channel, so this needs its own id (v2).
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_STATUS_V2, channelName, NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = channelDescription
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setBypassDnd(false)
                }
            )
        }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "账务提醒", NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PENDING, "待确认交易", NotificationManager.IMPORTANCE_LOW).apply {
                description = "有交易待确认时的低打扰提醒；点按前往收件箱核对，确认前不计入今天"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RECEIPT, "账务变动", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "发生消费、收入、退款或还款等钱财变动时发送的普通通知；可在锁屏查看并点按核对"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
        migrateLegacyStatusChannel(manager)
        migrateLegacyReceiptChannel(manager)
    }

    /**
     * 0.6.0 → 0.6.1 upgrade: the old `monertia_status` channel is immutable IMPORTANCE_LOW. Cancel any Live
     * still posted on that channel, then delete the channel so users see one clean "预算状态" channel. Only
     * an old-channel Live is cancelled — a v2 notification is never touched here. Idempotent; safe when the old
     * channel does not exist.
     */
    private fun migrateLegacyStatusChannel(manager: NotificationManager) {
        val legacy = runCatching { manager.getNotificationChannel(LEGACY_CHANNEL_STATUS) }.getOrNull() ?: return
        val active = runCatching { manager.activeNotifications }.getOrNull()
        if (active == null) {
            runCatching { manager.cancel(ID_STATUS) }
        } else if (active.any { it.id == ID_STATUS && it.notification.channelId == LEGACY_CHANNEL_STATUS }) {
            runCatching { manager.cancel(ID_STATUS) }
        }
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_STATUS) }
    }

    /**
     * The old receipt channel was LOW and explicitly silent, which made it easy for OEM lock screens to hide.
     * Channel importance is immutable, so use a new ordinary DEFAULT channel. Existing old receipts are removed
     * during migration because they cannot be upgraded in place and will be recreated only for new events.
     */
    private fun migrateLegacyReceiptChannel(manager: NotificationManager) {
        val legacy = runCatching { manager.getNotificationChannel(LEGACY_CHANNEL_RECEIPT) }.getOrNull() ?: return
        runCatching {
            manager.activeNotifications
                .filter { it.tag?.startsWith(TAG_RECEIPT_PREFIX) == true && it.notification.channelId == LEGACY_CHANNEL_RECEIPT }
                .forEach { manager.cancel(it.tag, it.id) }
        }
        runCatching { manager.deleteNotificationChannel(legacy.id) }
    }

    // ---------------------------------------------------------------- intents

    /**
     * Opens MainActivity (singleTop). Optional extras:
     * - [DeepLink.EXTRA_OPEN_TX] (Long): receipt → transaction detail;
     * - [M5Links.EXTRA_OPEN_PAGE] (String): `inbox` / `runway` / `credit` / `today`.
     */
    fun openApp(
        context: Context,
        requestCode: Int = 0,
        txId: Long? = null,
        page: String? = null
    ): PendingIntent = PendingIntent.getActivity(
        context, requestCode, Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (txId != null) putExtra(DeepLink.EXTRA_OPEN_TX, txId)
            if (!page.isNullOrBlank()) putExtra(M5Links.EXTRA_OPEN_PAGE, page)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )


    // An insecure keyguard may display the private notification verbatim.
    // Use the selected privacy level for both copies while off or locked.
    private fun locked(context: Context): Boolean = runCatching {
        context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true ||
            context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false
    }.getOrDefault(true)

    /** Refresh only active records. Locking the screen must not revive dismissed notices. */
    @Synchronized
    internal fun refreshPostedPrivacy(context: Context, state: DashboardState) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val records = manager.activeNotifications
        if (records.any { it.id == ID_STATUS }) {
            manager.notify(ID_STATUS, buildLiveNotification(context, state))
        }
        if (records.any { it.tag?.startsWith(TAG_PENDING_PREFIX) == true }) {
            val level = resolveLockPrivacy(context).level
            val colors = surfaceColors(context)
            for (sbn in records) {
                val tag = sbn.tag ?: continue
                if (!tag.startsWith(TAG_PENDING_PREFIX)) continue
                val pid = tag.removePrefix(TAG_PENDING_PREFIX).toLongOrNull() ?: continue
                val pending = state.pending.firstOrNull { it.id == pid }
                if (pending == null || !state.allowsReminder(pending.amountCents)) {
                    manager.cancel(tag, sbn.id)
                    continue
                }
                val pi = openApp(context, requestCode = sbn.id, page = M5Links.PAGE_INBOX)
                manager.notify(tag, sbn.id, pendingNotification(context, state, pending, level, pi, colors))
            }
        }
        refreshActiveReceipts(context, state)
    }

    // ---------------------------------------------------------------- Monertia Live (native)

    /**
     * Standard native notification builder for Live: no custom content/big content view. The system template
     * supplies the app header (small icon + "Monertia" + time), native title/text, BigText expansion and the
     * system progress bar. onlyAlertOnce plus the channel's no-sound settings keep updates quiet; the channel is
     * IMPORTANCE_DEFAULT with sound null / vibration off, so there is no sound, vibration or heads-up.
     */
    private fun liveBuilder(
        context: Context,
        copy: M6LiveCopy.Copy,
        colors: M5Colors,
        click: PendingIntent
    ): NotificationCompat.Builder {
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS_V2)
            .setSmallIcon(R.drawable.ic_stat_fold)
            .setContentTitle(copy.title)
            .setContentText(copy.collapsedText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(copy.bigText))
            // Subtle theme accent only (tints the header); never a full-bleed card or colorized background.
            .setColor(colors.accent.toArgb())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // Keep this notification ongoing and non-dismissible. Do not force the
            // framework's silent flag here. OriginOS may omit explicitly-silent
            // ongoing notifications from the lock screen even when the channel is
            // enabled for lock-screen display. The channel still has no sound,
            // vibration or lights, and onlyAlertOnce keeps updates quiet.
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(click)
            .setDefaults(0)
            // A foreground-service notification is normally deferred by the system; keep the status immediate.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        copy.progressPercent?.takeIf { it > 0 }?.let { pct ->
            // Standard horizontal system progress bar. Max 100; an over-budget day fills the bar — the copy
            // carries the overflow ("今日已超支 …" / "超出额度 N%") because the system bar cannot exceed 100%.
            builder.setProgress(100, pct.coerceIn(0, 100), false)
        }
        return builder
    }

    /**
     * Builds the Monertia Live notification from the current [DashboardState] and persisted appearance prefs.
     * Idempotent; safe to call for the foreground-service placeholder and for in-place refresh.
     *
     * Main = full copy unless global hideAmounts (then HIDDEN). Public version = lockPrivacy matrix, with
     * global hide forcing HIDDEN; it is a normal native notification built with the same builder.
     */
    fun buildLiveNotification(context: Context, state: DashboardState): Notification {
        ensureChannels(context)
        val colors = surfaceColors(context)
        val lockPrivacy = resolveLockPrivacy(context)
        val mainCopy = M6LiveCopy.liveMain(state)
        val publicCopy = M6LiveCopy.livePublic(state, lockPrivacy.level)
        val click = openApp(context, ID_STATUS, page = M5Links.PAGE_TODAY)

        val publicNotif = liveBuilder(context, publicCopy, colors, click).build()
        return liveBuilder(context, if (locked(context)) publicCopy else mainCopy, colors, click)
            .setPublicVersion(publicNotif)
            .build()
    }

    /** Updates (or posts) the one persistent Live notification in place on channel v2. Never alerts again. */
    @Synchronized
    fun updateStatus(context: Context, state: DashboardState) {
        runCatching { ensureChannels(context) }
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(ID_STATUS, buildLiveNotification(context, state))
        }
        runCatching { reconcilePending(context, state) }
        runCatching { refreshActiveReceipts(context, state) }
    }

    /**
     * Refresh hook for preference changes (theme / light-dark / lock privacy / motion) and app resume.
     * Re-reads the current `DashboardState`; safe and idempotent when the repository is not ready yet.
     */
    fun refreshAll(context: Context) {
        val state = runCatching { AppGraph.repoOrNull()?.dashboard?.value }.getOrNull() ?: return
        runCatching { updateStatus(context, state) }
        runCatching { M5WidgetUpdater.refreshAll(context) }
    }

    /** Alias kept for callers that conceptually only refresh the Live/system surfaces. */
    fun refreshLive(context: Context) = refreshAll(context)

    // ---------------------------------------------------------------- receipt

    private fun receiptFingerprint(
        state: DashboardState,
        main: M6InstantCopy.Texts,
        pub: M6InstantCopy.Texts,
        lockPrivacy: Int
    ): String = listOf(
        state.hideAmounts, lockPrivacy, state.receiptEnabled,
        main.title, main.text, pub.title, pub.text
    ).joinToString("|")

    /** Native event/receipt builder: ordinary dismissible title/text/BigText; no custom content view. */
    private fun instantBuilder(
        context: Context,
        channel: String,
        texts: M6InstantCopy.Texts,
        colors: M5Colors,
        pi: PendingIntent
    ): NotificationCompat.Builder = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_fold)
        .setContentTitle(texts.title)
        .setContentText(texts.text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(texts.text))
        .setColor(colors.accent.toArgb())
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setSilent(false)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setCategory(NotificationCompat.CATEGORY_EVENT)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setContentIntent(pi)
        .setDefaults(0)

    private fun receiptNotification(
        context: Context,
        state: DashboardState,
        tx: TxListItem,
        lockPrivacy: Int,
        pi: PendingIntent,
        colors: M5Colors
    ): Notification {
        val main = if (locked(context)) M6InstantCopy.receiptPublic(state, tx, lockPrivacy) else M6InstantCopy.receiptMain(state, tx)
        val pub = M6InstantCopy.receiptPublic(state, tx, lockPrivacy)
        val publicNotif = instantBuilder(context, CHANNEL_RECEIPT, pub, colors, pi).build()
        return instantBuilder(context, CHANNEL_RECEIPT, main, colors, pi)
            .setPublicVersion(publicNotif)
            .build()
    }

    fun notifyCaptureReceipt(context: Context, state: DashboardState, outcome: CaptureOutcome) {
        // 补充凭证和通知更新也可能带有交易 ID，不能把它们当成新的记账回执。
        if (outcome.auditWarning != null || outcome.kind != "created" || MainActivity.isForegroundNow()) return
        notifyReceipt(context, state, outcome.txId ?: return)
    }

    /**
     * Ordinary auto-capture receipt. Existing call sites keep the signature `(context, state, txId)`.
     * Respects `state.receiptEnabled`; tap deep-links to the transaction via `EXTRA_OPEN_TX`.
     * Global hide → generic copy; lockPrivacy shapes the public version (FULL same / STATE_ONLY generic /
     * HIDDEN minimal).
     */
    @Synchronized
    fun notifyReceipt(context: Context, state: DashboardState, txId: Long) {
        if (!state.receiptEnabled) return
        val tx = state.recentTransactions.firstOrNull { it.id == txId } ?: return
        if (tx.status != TxStatus.POSTED || !state.allowsReminder(tx.amountCents)) return
        runCatching {
            ensureChannels(context)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val lockPrivacy = resolveLockPrivacy(context).level
            val colors = surfaceColors(context)
            val id = receiptId(txId)
            val pi = openApp(context, requestCode = id, txId = txId)
            val notif = receiptNotification(context, state, tx, lockPrivacy, pi, colors)
            manager.notify(receiptTag(txId), id, notif)
            val main = if (locked(context)) M6InstantCopy.receiptPublic(state, tx, lockPrivacy) else M6InstantCopy.receiptMain(state, tx)
            val pub = M6InstantCopy.receiptPublic(state, tx, lockPrivacy)
            receiptFingerprints[txId] = receiptFingerprint(state, main, pub, lockPrivacy)
        }
    }

    /**
     * Rebuilds receipt notifications that are **still posted** (user has not dismissed them) so hide /
     * lockPrivacy / receiptEnabled / tx edits are reflected. Never resurrects a dismissed receipt.
     */
    private fun refreshActiveReceipts(context: Context, state: DashboardState) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val posted = runCatching { manager.activeNotifications }.getOrNull() ?: return
        val lockPrivacy = resolveLockPrivacy(context).level
        val colors = surfaceColors(context)
        for (sbn in posted) {
            val tag = sbn.tag ?: continue
            if (!tag.startsWith(TAG_RECEIPT_PREFIX)) continue
            val txId = tag.removePrefix(TAG_RECEIPT_PREFIX).toLongOrNull() ?: continue
            val tx = state.recentTransactions.firstOrNull { it.id == txId }
            if (tx == null || tx.status != TxStatus.POSTED || !state.receiptEnabled || !state.allowsReminder(tx.amountCents)) {
                runCatching { manager.cancel(tag, sbn.id) }
                receiptFingerprints.remove(txId)
                continue
            }
            val main = if (locked(context)) M6InstantCopy.receiptPublic(state, tx, lockPrivacy) else M6InstantCopy.receiptMain(state, tx)
            val pub = M6InstantCopy.receiptPublic(state, tx, lockPrivacy)
            val fp = receiptFingerprint(state, main, pub, lockPrivacy)
            if (receiptFingerprints[txId] == fp) continue
            runCatching {
                val pi = openApp(context, requestCode = sbn.id, txId = txId)
                manager.notify(tag, sbn.id, receiptNotification(context, state, tx, lockPrivacy, pi, colors))
                receiptFingerprints[txId] = fp
            }
        }
        // Drop stale fingerprints for transactions that no longer have a posted receipt.
        val postedTx = posted.mapNotNull { sbn ->
            sbn.tag?.takeIf { it.startsWith(TAG_RECEIPT_PREFIX) }?.removePrefix(TAG_RECEIPT_PREFIX)?.toLongOrNull()
        }.toSet()
        receiptFingerprints.keys.retainAll(postedTx)
    }

    // ---------------------------------------------------------------- pending

    private fun pendingNotification(
        context: Context,
        state: DashboardState,
        pending: PendingView,
        lockPrivacy: Int,
        pi: PendingIntent,
        colors: M5Colors
    ): Notification {
        val main = M6InstantCopy.pendingMain(state, pending)
        val pub = M6InstantCopy.pendingPublic(state, pending, lockPrivacy)
        val publicNotif = instantBuilder(context, CHANNEL_PENDING, pub, colors, pi).build()
        return instantBuilder(context, CHANNEL_PENDING, if (locked(context)) pub else main, colors, pi)
            .setPublicVersion(publicNotif)
            .build()
    }

    /**
     * Keeps one pending notification per **open** pending record:
     * - new pending → posted once (silent, low importance);
     * - posted pending → updated in place when amount/merchant/hide/lockPrivacy changes;
     * - resolved/expired pending → cancelled; previously notified + user-dismissed pending is not resurrected;
     * - tap opens Inbox via `EXTRA_OPEN_PAGE = "inbox"`.
     *
     * The "already notified" set is persisted so a process restart does not re-post a pending the user swiped
     * away while it is still awaiting confirmation.
     */
    private fun reconcilePending(context: Context, state: DashboardState) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 隐藏小额待确认时也清理已发布的提醒。保留用户划掉的记录，避免降低门槛后重新打扰。
        val active = state.pending.filter { state.allowsReminder(it.amountCents) }
        val activeIds = active.map { it.id }.toSet()
        val openIds = state.pending.map { it.id }.toSet()
        val notifiedBefore = prefs.getStringSet(KEY_PENDING_NOTIFIED, emptySet())?.toSet() ?: emptySet()

        val posted = runCatching { manager.activeNotifications }.getOrNull() ?: return
        val postedPending = posted.filter { it.tag?.startsWith(TAG_PENDING_PREFIX) == true }
        val postedIds = postedPending.mapNotNull { it.tag?.removePrefix(TAG_PENDING_PREFIX)?.toLongOrNull() }.toSet()
        val retained = notifiedBefore.filter { key ->
            val id = key.toLongOrNull() ?: return@filter false
            id in openIds && (id !in postedIds || id in activeIds)
        }.toSet()

        // Cancel pending notifications whose record is no longer open.
        for (sbn in postedPending) {
            val pid = sbn.tag?.removePrefix(TAG_PENDING_PREFIX)?.toLongOrNull()
            if (pid == null || pid !in activeIds) {
                runCatching { manager.cancel(sbn.tag, sbn.id) }
            }
        }

        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            // Notifications are blocked: do not mark pending as "already notified", so they can appear once
            // the user grants POST_NOTIFICATIONS. Still persist cleanup of resolved records.
            prefs.edit().putStringSet(KEY_PENDING_NOTIFIED, retained).apply()
            return
        }

        val lockPrivacy = resolveLockPrivacy(context).level
        val colors = surfaceColors(context)
        val nextNotified = retained.toMutableSet()
        for (p in active) {
            val key = p.id.toString()
            val isPosted = p.id in postedIds
            // New pending → notify. Still-posted pending → re-notify in place to refresh privacy/copy.
            // Previously notified but no longer posted (user swiped it away) → leave dismissed.
            if (!isPosted && key in notifiedBefore) continue
            val id = pendingNotifId(p.id)
            val tag = pendingTag(p.id)
            val pi = openApp(context, requestCode = id, page = M5Links.PAGE_INBOX)
            runCatching {
                manager.notify(tag, id, pendingNotification(context, state, p, lockPrivacy, pi, colors))
                nextNotified.add(key)
            }
        }
        prefs.edit().putStringSet(KEY_PENDING_NOTIFIED, nextNotified).apply()
    }

    /** Explicit cancel helper (e.g. a caller resolving a pending without waiting for a dashboard emission). */
    fun cancelPending(context: Context, pendingId: Long) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(pendingTag(pendingId), pendingNotifId(pendingId)) }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val notified = prefs.getStringSet(KEY_PENDING_NOTIFIED, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (notified.remove(pendingId.toString())) {
            prefs.edit().putStringSet(KEY_PENDING_NOTIFIED, notified).apply()
        }
    }
}
