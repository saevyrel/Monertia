package com.monertia.app.data

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.compose.ui.graphics.toArgb
import com.monertia.app.DeepLink
import com.monertia.app.MainActivity
import com.monertia.app.R
import com.monertia.app.service.M5Links
import com.monertia.app.service.LockCheck
import com.monertia.app.ui.m5.screens.setupListenerLabel
import com.monertia.app.service.M6NotificationDiagnostics
import com.monertia.app.service.NotificationCenter
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.theme.M5LockPrivacy
import com.monertia.app.ui.m5.theme.M5Mode
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import com.monertia.core.notification.DirectionHint
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * M6 native Live notification build (Robolectric).
 *
 * Proves the posted notification is a standard native notification (no custom content/big content view), carries
 * the M6 title/text/BigText/progress ("今天还能花 ¥67.50" / "已花 ¥32.50 · 参考额度 ¥100.00"), shows only today's
 * spending for a skipped budget ("今天已花 ¥…", never a nagging "补资料" prompt), marks estimates with
 * "按已知支出估算", uses the new `ic_stat` small icon and the `monertia_status_v2` channel (DEFAULT importance,
 * silent settings, PRIVATE lockscreen visibility), builds a native publicVersion for every lockPrivacy tier
 * (hidden → "今日账本已更新" / "点按查看详情" with no amount/state/percentage; STATE_ONLY keeps state/percent
 * without amounts; global hide wins everywhere), keeps receipt/pending native with their privacy matrix, and
 * preserves click deep links (Live → today, pending → inbox, receipt → EXTRA_OPEN_TX).
 */
@RunWith(RobolectricTestRunner::class)
// Keep the process-wide budget observer out of builder tests that control posting explicitly.
@Config(sdk = [34], application = android.app.Application::class)
class M6NativeNotificationBuildTest {

    @Test fun originLiveAndPublicHaveNoDuplicateArtwork() {
        val original = android.os.Build.MANUFACTURER
        try {
            org.robolectric.shadows.ShadowBuild.setManufacturer("vivo")
            val live = NotificationCenter.buildLiveNotification(context, DashboardState())
            assertNull(live.getLargeIcon())
            assertNull(live.publicVersion!!.getLargeIcon())
            assertEquals(R.drawable.ic_stat_fold, live.smallIcon.resId)
        } finally {
            org.robolectric.shadows.ShadowBuild.setManufacturer(original)
        }
    }

    private lateinit var context: Context
    private lateinit var nm: NotificationManager

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        nm = context.getSystemService(NotificationManager::class.java)
        M5Prefs.init(context)
        M5Prefs.updateTheme(0)
        M5Prefs.updateMode(M5Mode.LIGHT)
        M5Prefs.updateLockPrivacy(M5LockPrivacy.STATE_ONLY)
        context.getSharedPreferences("monertia_surface_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("monertia_surface_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // ---------------------------------------------------------------- fixtures

    private fun budget(
        planCents: Long = 5825L,
        usedCents: Long = 0L,
        remainingCents: Long = planCents - usedCents,
        runwayDays: Int? = null,
        daysLeft: Int = 8,
        status: BudgetStatus = BudgetStatus.ACTIVE,
        coveragePartial: Boolean = false,
        coverageNote: String = "",
        skipBudget: Boolean = false
    ) = BudgetSnapshot(
        status = status, cycleId = if (skipBudget) null else 1L, epochDay = 20803L, daysLeft = daysLeft,
        cashCents = 500_000L, creditNetCents = 0L, availableCents = 500_000L,
        emergencyCents = 0L, reserveCents = 0L, freeCents = 500_000L,
        planCents = planCents, spentCents = usedCents, remainingCents = remainingCents,
        plan = null, planIsNew = false, recalcRequired = false, creditAccounts = emptyList(),
        consumptionTodayCents = usedCents, budgetUsedTodayCents = usedCents, runwayDays = runwayDays,
        m6TodaySpentCents = usedCents,
        m6ReferenceQuotaCents = planCents,
        m6TodayRemainingCents = remainingCents,
        m6AvailableCents = 500_000L,
        m6ReservedCents = 0L,
        m6CoveragePartial = coveragePartial,
        m6CoverageNote = coverageNote,
        m6SkipBudget = skipBudget
    )

    private fun tx(id: Long = 9L, amountCents: Long = 2345L, merchant: String? = "Luckin Coffee", channel: String? = "微信支付") =
        TxListItem(
            id = id, type = TxType.EXPENSE_CASH, amountCents = amountCents, merchant = merchant, channel = channel,
            category = "餐饮", occurredAt = 1_797_377_742_910L, status = TxStatus.POSTED,
            fundingLabels = emptyList(), sourceCount = 1, note = "", source = "AUTO"
        )

    private fun pending(
        id: Long = 2L,
        amountCents: Long? = 13360L,
        counterparty: String? = "工商银行",
        title: String = "工商银行"
    ) = PendingView(
        id = id, kind = PendingKind.AMBIGUOUS_MATCH, status = PendingStatus.WAITING_FOR_CLASSIFICATION,
        title = title, text = "", counterparty = counterparty, sourcePackage = "com.icbc",
        occurredAt = 1_797_377_000_000L, discoveredAt = 1_797_377_000_000L, amountCents = amountCents,
        directionHint = DirectionHint.UNKNOWN, evidenceCount = 1
    )

    private fun state(
        budget: BudgetSnapshot? = budget(),
        hideAmounts: Boolean = false,
        budgetSkipped: Boolean = false,
        receiptEnabled: Boolean = true,
        txs: List<TxListItem> = listOf(tx()),
        pendings: List<PendingView> = emptyList()
    ) = DashboardState(
        onboarded = true, loadedAt = 1_797_380_000_000L, budget = budget,
        hideAmounts = hideAmounts, budgetSkipped = budgetSkipped,
        receiptEnabled = receiptEnabled, recentTransactions = txs, pending = pendings
    )

    private fun title(n: Notification): String = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    private fun text(n: Notification): String = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
    private fun bigText(n: Notification): String = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()

    private fun assertNoCustomViews(n: Notification, label: String) {
        assertNull("$label: contentView must be null (native template only)", n.contentView)
        assertNull("$label: bigContentView must be null (native template only)", n.bigContentView)
        assertNull("$label: headsUpContentView must be null", n.headsUpContentView)
    }

    private fun assertNoBrandInCopy(n: Notification, label: String) {
        for (s in listOf(title(n), text(n), bigText(n))) {
            assertFalse("$label: no 'Monertia Live' brand in '$s'", s.contains("Monertia Live"))
            assertFalse("$label: no 'Monertia' brand in '$s'", s.contains("Monertia"))
        }
    }

    /**
     * "No progress bar": AndroidX always forwards the builder's default progress (0/0 determinate) to the
     * platform builder, so the extras keys may exist with zero values; what matters is max == 0 (no bar) and
     * not indeterminate.
     */
    private fun assertNoProgressBar(n: Notification, label: String) {
        assertEquals("$label: progressMax must be 0/absent (no bar)", 0, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0))
        assertEquals("$label: progress must be 0/absent (no bar)", 0, n.extras.getInt(Notification.EXTRA_PROGRESS, 0))
        assertFalse("$label: must not be indeterminate", n.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false))
    }

    /** The new M6 notification small icon (folded-wallet M silhouette) is wired into every native builder. */
    private fun assertM6SmallIcon(n: Notification, label: String) {
        val icon = n.smallIcon
        assertNotNull("$label: small icon must be set", icon)
        assertEquals("$label: small icon must be the new ic_stat", R.drawable.ic_stat_fold, icon!!.resId)
    }

    // ---------------------------------------------------------------- channel v2 + legacy migration

    @Test fun createsV2ChannelDefaultSilentPrivateAndDeletesLegacyLowChannel() {
        // Simulate a 0.6.0 install: old immutable LOW channel + Live posted on it.
        val legacy = NotificationChannel(NotificationCenter.LEGACY_CHANNEL_STATUS, "Monertia Live", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(legacy)
        val old = androidx.core.app.NotificationCompat.Builder(context, NotificationCenter.LEGACY_CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("Monertia Live · 今天还能花 ¥58.25")
            .setContentText("old").build()
        nm.notify(NotificationCenter.ID_STATUS, old)
        assertNotNull(nm.getNotificationChannel(NotificationCenter.LEGACY_CHANNEL_STATUS))
        assertNotNull(shadowOf(nm).getNotification(NotificationCenter.ID_STATUS))

        NotificationCenter.ensureChannels(context)

        // Legacy channel + its Live are gone; v2 is the only Live channel.
        assertNull("legacy channel must be deleted", nm.getNotificationChannel(NotificationCenter.LEGACY_CHANNEL_STATUS))
        assertNull("old-channel Live must be cancelled", shadowOf(nm).getNotification(NotificationCenter.ID_STATUS))
        val v2 = nm.getNotificationChannel(NotificationCenter.CHANNEL_STATUS_V2)
        assertNotNull(v2)
        assertEquals("预算状态", v2!!.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, v2.importance)
        assertNull("v2 must be sound-free", v2.sound)
        assertFalse("v2 must not vibrate", v2.shouldVibrate())
        assertFalse("v2 must not use lights", v2.shouldShowLights())
        assertFalse("v2 must not show a badge", v2.canShowBadge())
        assertEquals(Notification.VISIBILITY_PRIVATE, v2.lockscreenVisibility)
        assertFalse("v2 must not bypass DND", v2.canBypassDnd())
        assertTrue(v2.description.contains("锁屏"))
        // Other channels are kept.
        assertNotNull(nm.getNotificationChannel(NotificationCenter.CHANNEL_ALERT))
        assertNotNull(nm.getNotificationChannel(NotificationCenter.CHANNEL_PENDING))
        val receipt = nm.getNotificationChannel(NotificationCenter.CHANNEL_RECEIPT)
        assertNotNull(receipt)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, receipt!!.importance)
        assertTrue(receipt.description.contains("钱财变动"))
        assertNull(nm.getNotificationChannel(NotificationCenter.LEGACY_CHANNEL_RECEIPT))
    }

    @Test fun migrationIsIdempotentAndDoesNotCancelV2() {
        NotificationCenter.ensureChannels(context)
        NotificationCenter.updateStatus(context, state())
        val live = shadowOf(nm).getNotification(NotificationCenter.ID_STATUS)
        assertNotNull(live)
        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, live!!.channelId)
        // Running migration/ensure again must leave the v2 Live posted.
        NotificationCenter.ensureChannels(context)
        val again = shadowOf(nm).getNotification(NotificationCenter.ID_STATUS)
        assertNotNull(again)
        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, again!!.channelId)
        assertNull(nm.getNotificationChannel(NotificationCenter.LEGACY_CHANNEL_STATUS))
    }

    // ---------------------------------------------------------------- native Live structure (M6 copy)

    @Test fun liveIsStandardNativeNotificationWithM6CopyProgressAndNoCustomView() {
        val s = state(budget(planCents = 29642L, usedCents = 6395L, runwayDays = 93, daysLeft = 28))
        val n = NotificationCenter.buildLiveNotification(context, s)

        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, n.channelId)
        assertEquals("今天还能花 ¥232.47", title(n))
        assertEquals("已花 ¥63.95 · 额度 ¥296.42", text(n))
        assertTrue(bigText(n).startsWith("已花 ¥63.95 · 参考额度 ¥296.42"))
        assertTrue(bigText(n).contains("本周期剩余 28 天"))
        assertTrue(bigText(n).contains("点按查看今日明细"))
        assertFalse(bigText(n).contains("按已知支出估算"))
        assertNoBrandInCopy(n, "live")
        assertNoCustomViews(n, "live")
        assertM6SmallIcon(n, "live")

        // System horizontal progress bar: max 100, progress = rounded used/quota (6395/29642 → 22%).
        assertEquals(100, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(22, n.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(n.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))

        // Quiet, in-place, ongoing, no badge/defaults, subtle accent color.
        assertTrue("ongoing", n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue("onlyAlertOnce", n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        // The live notification must remain ongoing, but it must not be marked
        // explicitly silent because OriginOS may hide such notifications from
        // the lock screen. The channel still controls sound and vibration.
        assertTrue("not explicitly silent", n.group != "silent")
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals(0, n.defaults)
        assertEquals(com.monertia.app.ui.m5.theme.m5Colors(0, false).accent.toArgb(), n.color)
        // No heads-up: channel is below IMPORTANCE_HIGH and silent; priority default.
        assertTrue(n.priority < Notification.PRIORITY_HIGH)

        // Tap → Today.
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(M5Links.PAGE_TODAY, intent.getStringExtra(M5Links.EXTRA_OPEN_PAGE))
        assertEquals(NotificationCenter.ID_STATUS, shadowOf(n.contentIntent).requestCode)
    }

    @Test fun liveDefaultStateMatchesSystemPreviewNumbers() {
        // system.png: 今天还能花 ¥67.50 / 已花 ¥32.50 · 参考额度 ¥100.00
        val n = NotificationCenter.buildLiveNotification(
            context, state(budget(planCents = 10000L, usedCents = 3250L, remainingCents = 6750L, daysLeft = 15))
        )
        assertEquals("今天还能花 ¥67.50", title(n))
        assertEquals("已花 ¥32.50 · 额度 ¥100.00", text(n))
        assertTrue(bigText(n).contains("本周期剩余 15 天"))
        assertEquals(100, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(33, n.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test fun liveUnusedStateMatchesReportedRealDeviceNumbers() {
        val n = NotificationCenter.buildLiveNotification(context, state(budget(planCents = 5825L, usedCents = 0L, runwayDays = null)))
        assertEquals("今天还能花 ¥58.25", title(n))
        assertEquals("今天还没花钱", text(n))
        assertNoProgressBar(n, "unused")
        assertTrue(bigText(n).contains("参考额度 ¥58.25"))
    }

    @Test fun liveOverStateUsesPositiveOverAmountAndFillsBar() {
        val s = state(budget(planCents = 7495L, usedCents = 13360L, remainingCents = -5865L, runwayDays = null, daysLeft = 8))
        val n = NotificationCenter.buildLiveNotification(context, s)
        assertEquals("今天已超出 ¥58.65", title(n))
        assertFalse(title(n).contains("−") || title(n).contains("-¥"))
        assertEquals("已花 ¥133.60 · 额度 ¥74.95 · 超出额度 78%", text(n))
        assertTrue(bigText(n).contains("超出额度 78%"))
        assertTrue(bigText(n).contains("本周期剩余 8 天"))
        assertEquals(100, n.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(100, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertNoBrandInCopy(n, "over")
        assertNoCustomViews(n, "over")
        assertM6SmallIcon(n, "over")
    }

    @Test fun liveExhaustedAndZeroQuotaHaveHonestTitles() {
        val exhausted = NotificationCenter.buildLiveNotification(
            context, state(budget(planCents = 7495L, usedCents = 7495L, remainingCents = 0L, daysLeft = 8))
        )
        assertEquals("今日额度已用完", title(exhausted))
        assertEquals("已花 ¥74.95 · 额度 ¥74.95", text(exhausted))
        assertEquals(100, exhausted.extras.getInt(Notification.EXTRA_PROGRESS))

        val zero = NotificationCenter.buildLiveNotification(
            context, state(budget(planCents = 0L, usedCents = 0L, remainingCents = 0L))
        )
        assertEquals("今日暂无额度", title(zero))
        assertEquals("已花 ¥0.00 · 参考额度 ¥0.00", text(zero))
        assertNoProgressBar(zero, "zero quota")
    }

    @Test fun liveSkipBudgetShowsOnlySpentAndNeverNags() {
        val s = state(
            budget = budget(planCents = 0L, usedCents = 3250L, remainingCents = 0L, status = BudgetStatus.NOT_STARTED, skipBudget = true),
            budgetSkipped = true
        )
        val n = NotificationCenter.buildLiveNotification(context, s)
        assertEquals("今天已花 ¥32.50", title(n))
        assertEquals("点按查看今日明细", text(n))
        assertTrue(bigText(n).startsWith("今天已花 ¥32.50"))
        assertNoProgressBar(n, "skip")
        assertNoCustomViews(n, "skip")
        for (field in listOf(title(n), text(n), bigText(n))) {
            assertFalse("skip notification must not invent a quota: $field", field.contains("参考额度") || field.contains("今天还能花"))
            assertFalse("skip notification must not nag: $field", field.contains("补资料") || field.contains("补全") || field.contains("待确认"))
        }
        // Tap still opens Today (the skip Home shows 今天已花 + records + 设置参考额度).
        assertEquals(M5Links.PAGE_TODAY, shadowOf(n.contentIntent).savedIntent.getStringExtra(M5Links.EXTRA_OPEN_PAGE))
    }

    @Test fun liveEstimateMarksKnownSpendingBasis() {
        val s = state(
            budget = budget(
                planCents = 10000L, usedCents = 3250L, remainingCents = 6750L, daysLeft = 15,
                status = BudgetStatus.ESTIMATED, coveragePartial = true,
                coverageNote = "按已知欠款保守估算：仅预留已录入的到期义务，未把全部长期欠款一次预留"
            )
        )
        val n = NotificationCenter.buildLiveNotification(context, s)
        assertEquals("今天还能花 ¥67.50", title(n))
        assertEquals("已花 ¥32.50 · 额度 ¥100.00 · 估算", text(n))
        assertTrue(bigText(n).contains("按已知支出估算"))
        assertTrue(bigText(n).contains("本周期剩余 15 天"))
        assertEquals(33, n.extras.getInt(Notification.EXTRA_PROGRESS))
        for (field in listOf(title(n), text(n), bigText(n))) {
            assertFalse(field.contains("补资料"))
            assertFalse(field.contains("待确认"))
        }
    }

    // ---------------------------------------------------------------- publicVersion / lock privacy matrix

    @Test fun stateOnlyPublicVersionIsNativeRedactedAndMainStaysFull() {
        M5Prefs.updateLockPrivacy(M5LockPrivacy.STATE_ONLY)
        val s = state(budget(planCents = 29642L, usedCents = 6395L, runwayDays = 93))
        val n = NotificationCenter.buildLiveNotification(context, s)
        // Main (unlocked shade) stays full.
        assertEquals("今天还能花 ¥232.47", title(n))
        // Native public version, no custom views anywhere.
        val pub = n.publicVersion
        assertNotNull(pub)
        assertNoCustomViews(n, "main")
        assertNoCustomViews(pub!!, "public")
        assertEquals("今日预算状态", title(pub))
        assertEquals("22% 已用 · 金额已隐藏 · 解锁查看详情", text(pub))
        assertFalse(title(pub).contains("¥"))
        assertFalse(text(pub).contains("¥"))
        assertFalse(bigText(pub).contains("¥"))
        assertFalse(bigText(pub).contains("232.47"))
        assertFalse(bigText(pub).contains("296.42"))
        assertTrue(bigText(pub).contains("解锁后查看完整金额"))
        // Progress bar is kept as a percentage only (no amount), same value as main.
        assertEquals(100, pub.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(22, pub.extras.getInt(Notification.EXTRA_PROGRESS))
        // Same channel + tap target.
        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, pub.channelId)
        assertEquals(M5Links.PAGE_TODAY, shadowOf(pub.contentIntent).savedIntent.getStringExtra(M5Links.EXTRA_OPEN_PAGE))
        assertM6SmallIcon(pub, "public")
    }

    @Test fun stateOnlyPublicOverIsOverBudgetWithoutAmount() {
        M5Prefs.updateLockPrivacy(M5LockPrivacy.STATE_ONLY)
        val s = state(budget(planCents = 7495L, usedCents = 13360L, remainingCents = -5865L, runwayDays = null))
        val n = NotificationCenter.buildLiveNotification(context, s)
        assertEquals("今天已超出 ¥58.65", title(n))
        val pub = n.publicVersion!!
        assertEquals("今日预算状态", title(pub))
        assertEquals("今天已超出 · 金额已隐藏 · 解锁查看详情", text(pub))
        for (field in listOf(title(pub), text(pub), bigText(pub))) {
            assertFalse(field.contains("¥"))
            assertFalse(field.contains("58.65"))
            assertFalse(field.contains("133.60"))
            assertFalse(field.contains("74.95"))
        }
        assertEquals(100, pub.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test fun stateOnlyPublicCoversSkipZeroAndExhaustedWithoutAmounts() {
        M5Prefs.updateLockPrivacy(M5LockPrivacy.STATE_ONLY)

        // Skip: state stays ("今天已花") but the amount is removed on the lock screen.
        val skipState = state(
            budget = budget(planCents = 0L, usedCents = 3250L, remainingCents = 0L, status = BudgetStatus.NOT_STARTED, skipBudget = true),
            budgetSkipped = true
        )
        val skipPub = NotificationCenter.buildLiveNotification(context, skipState).publicVersion!!
        assertEquals("今日预算状态", title(skipPub))
        assertEquals("今天已花 · 金额已隐藏 · 解锁查看详情", text(skipPub))
        assertFalse(text(skipPub).contains("¥") || text(skipPub).contains("32.50"))
        assertFalse(bigText(skipPub).contains("32.50"))
        assertNoProgressBar(skipPub, "state-only skip")

        // Zero allowance.
        val zeroPub = NotificationCenter.buildLiveNotification(
            context, state(budget(planCents = 0L, usedCents = 0L, remainingCents = 0L))
        ).publicVersion!!
        assertEquals("暂无额度 · 金额已隐藏 · 解锁查看详情", text(zeroPub))
        assertNoProgressBar(zeroPub, "state-only zero")

        // Exhausted: state wording "额度用尽", no amount, 100% bar kept.
        val exhaustedPub = NotificationCenter.buildLiveNotification(
            context, state(budget(planCents = 7495L, usedCents = 7495L, remainingCents = 0L))
        ).publicVersion!!
        assertEquals("额度用尽 · 金额已隐藏 · 解锁查看详情", text(exhaustedPub))
        assertFalse(text(exhaustedPub).contains("¥"))
        assertEquals(100, exhaustedPub.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test fun fullLockPrivacyPublicMirrorsMain() {
        M5Prefs.updateLockPrivacy(M5LockPrivacy.FULL)
        val s = state(budget(planCents = 29642L, usedCents = 6395L, runwayDays = 93))
        val n = NotificationCenter.buildLiveNotification(context, s)
        val pub = n.publicVersion!!
        assertEquals(title(n), title(pub))
        assertEquals(text(n), text(pub))
        assertEquals(bigText(n), bigText(pub))
        assertEquals(n.extras.getInt(Notification.EXTRA_PROGRESS), pub.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(n.extras.getInt(Notification.EXTRA_PROGRESS_MAX), pub.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
    }

    @Test fun hiddenLockPrivacyPublicShowsLedgerUpdatedAndNoState() {
        M5Prefs.updateLockPrivacy(M5LockPrivacy.HIDDEN)
        val s = state(budget(planCents = 7495L, usedCents = 13360L, remainingCents = -5865L))
        val n = NotificationCenter.buildLiveNotification(context, s)
        // Shade stays full when only lockPrivacy is HIDDEN.
        assertEquals("今天已超出 ¥58.65", title(n))
        assertEquals("已花 ¥133.60 · 额度 ¥74.95 · 超出额度 78%", text(n))
        val pub = n.publicVersion!!
        assertEquals("今日账本已更新", title(pub))
        assertEquals("点按查看详情", text(pub))
        assertEquals("点按查看详情", bigText(pub))
        assertNoProgressBar(pub, "hidden public")
        for (field in listOf(title(pub), text(pub), bigText(pub))) {
            assertFalse(field.contains("¥"))
            assertFalse(field.contains("超出") || field.contains("已花") || field.contains("还能花"))
            assertFalse(field.contains("58.65") || field.contains("133.60") || field.contains("74.95"))
        }
        // Tap target remains Today for the lock-screen copy as well.
        assertEquals(M5Links.PAGE_TODAY, shadowOf(pub.contentIntent).savedIntent.getStringExtra(M5Links.EXTRA_OPEN_PAGE))
    }

    @Test fun globalHideForcesHiddenOnMainAndPublicWithNoAmountOrMerchantLeak() {
        M5Prefs.updateLockPrivacy(M5LockPrivacy.FULL)
        val s = state(
            budget(planCents = 7495L, usedCents = 13360L, remainingCents = -5865L),
            hideAmounts = true
        )
        val n = NotificationCenter.buildLiveNotification(context, s)
        for (surface in listOf(n, n.publicVersion!!)) {
            assertEquals("今日账本已更新", title(surface))
            assertEquals("点按查看详情", text(surface))
            assertEquals("点按查看详情", bigText(surface))
            assertNoProgressBar(surface, "global hide")
            for (field in listOf(title(surface), text(surface), bigText(surface))) {
                assertFalse(field.contains("¥"))
                assertFalse(field.contains("58.65"))
                assertFalse(field.contains("133.60"))
                assertFalse(field.contains("超出"))
                assertFalse(field.contains("工商"))
                assertFalse(field.contains("Luckin"))
            }
        }
        assertNoCustomViews(n, "hidden")
        assertM6SmallIcon(n, "hidden")
    }

    // ---------------------------------------------------------------- receipt / pending native + matrix + links

    @Test fun receiptIsNativeWithDeepLinkAndPrivacyMatrix() {
        val s = state(budget(planCents = 29642L, usedCents = 6395L, runwayDays = 93))
        NotificationCenter.notifyReceipt(context, s, 9L)
        val n = shadowOf(nm).getNotification("receipt:9", 5209)
        assertNotNull("receipt must be posted with stable tag/id", n)
        assertNoCustomViews(n!!, "receipt")
        assertEquals(NotificationCenter.CHANNEL_RECEIPT, n.channelId)
        assertEquals("已记一笔 ¥23.45", title(n))
        assertEquals("Luckin Coffee · 微信支付 · 今天还能花 ¥232.47 · 跑道约 93 天", text(n))
        assertM6SmallIcon(n, "receipt")
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(9L, intent.getLongExtra(DeepLink.EXTRA_OPEN_TX, -1L))
        assertEquals(5209, shadowOf(n.contentIntent).requestCode)
        // STATE_ONLY public: generic, no amount/merchant.
        val pub = n.publicVersion!!
        assertNoCustomViews(pub, "receipt public")
        assertEquals("已记一笔交易", title(pub))
        assertEquals("解锁后查看交易详情", text(pub))
        assertFalse(text(pub).contains("23.45"))
        assertFalse(text(pub).contains("Luckin"))

        // HIDDEN lock privacy → minimal public; shade stays full.
        M5Prefs.updateLockPrivacy(M5LockPrivacy.HIDDEN)
        NotificationCenter.notifyReceipt(context, s, 9L)
        val nHidden = shadowOf(nm).getNotification("receipt:9", 5209)!!
        assertEquals("已记一笔 ¥23.45", title(nHidden))
        assertEquals("有新动态", title(nHidden.publicVersion!!))
        assertEquals("点按查看", text(nHidden.publicVersion!!))

        // Global hide → generic main + minimal public.
        val hiddenState = s.copy(hideAmounts = true)
        NotificationCenter.notifyReceipt(context, hiddenState, 9L)
        val nGlobal = shadowOf(nm).getNotification("receipt:9", 5209)!!
        assertEquals("已记一笔交易", title(nGlobal))
        assertEquals("解锁后查看交易详情", text(nGlobal))
        assertEquals("有新动态", title(nGlobal.publicVersion!!))
        assertEquals("点按查看", text(nGlobal.publicVersion!!))
        for (field in listOf(title(nGlobal), text(nGlobal), title(nGlobal.publicVersion!!), text(nGlobal.publicVersion!!))) {
            assertFalse(field.contains("¥"))
            assertFalse(field.contains("23.45"))
            assertFalse(field.contains("Luckin"))
        }
    }

    @Test fun ongoingStatusStaysInNotificationShadeAlongsideReceiptFallback() {
        val s = state(budget(planCents = 10_000L, usedCents = 3_250L, runwayDays = 15))

        // A financial event must not replace or cancel the persistent budget status.
        NotificationCenter.updateStatus(context, s)
        NotificationCenter.notifyReceipt(context, s, 9L)

        val live = shadowOf(nm).getNotification(NotificationCenter.ID_STATUS)
        val receipt = shadowOf(nm).getNotification("receipt:9", 5209)
        assertNotNull("budget status must remain posted", live)
        assertNotNull("financial event must have an ordinary fallback", receipt)
        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, live!!.channelId)
        assertEquals(NotificationCenter.CHANNEL_RECEIPT, receipt!!.channelId)
        assertTrue("budget status remains ongoing in the notification shade", live.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue("budget status remains non-dismissible", live.flags and Notification.FLAG_AUTO_CANCEL == 0)
        assertTrue("receipt is dismissible", receipt.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test fun pendingIsNativeDeepLinksToInboxAndUpdatesPrivacyInPlace() {
        val s = state(pendings = listOf(pending()))
        NotificationCenter.updateStatus(context, s)
        val n = shadowOf(nm).getNotification("pending:2", 200002)
        assertNotNull("pending must be posted", n)
        assertNoCustomViews(n!!, "pending")
        assertEquals(NotificationCenter.CHANNEL_PENDING, n.channelId)
        assertEquals("有一笔待确认 ¥133.60", title(n))
        assertEquals("工商银行 · 确认前不计入今天", text(n))
        assertEquals(M5Links.PAGE_INBOX, shadowOf(n.contentIntent).savedIntent.getStringExtra(M5Links.EXTRA_OPEN_PAGE))
        assertTrue("pending auto-cancels on tap", n.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertM6SmallIcon(n, "pending")
        // STATE_ONLY public: generic; no amount/counterparty.
        assertEquals("有交易待确认", title(n.publicVersion!!))
        assertEquals("解锁后查看待处理交易", text(n.publicVersion!!))

        // Global hide: re-posted in place with generic main + minimal public.
        NotificationCenter.updateStatus(context, s.copy(hideAmounts = true))
        val hidden = shadowOf(nm).getNotification("pending:2", 200002)!!
        assertEquals("有交易待确认", title(hidden))
        assertEquals("解锁后查看待处理交易", text(hidden))
        assertEquals("有新动态", title(hidden.publicVersion!!))
        assertEquals("点按查看", text(hidden.publicVersion!!))
        for (field in listOf(title(hidden), text(hidden), title(hidden.publicVersion!!), text(hidden.publicVersion!!))) {
            assertFalse(field.contains("¥"))
            assertFalse(field.contains("133"))
            assertFalse(field.contains("工商"))
        }

        // Pending resolved → notification cancelled (not resurrected).
        NotificationCenter.updateStatus(context, s.copy(pending = emptyList()))
        assertNull(shadowOf(nm).getNotification("pending:2", 200002))
        // Live stays posted on v2 across the updates (same ID, in place).
        val live = shadowOf(nm).getNotification(NotificationCenter.ID_STATUS)
        assertNotNull(live)
        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, live!!.channelId)
    }

    // ---------------------------------------------------------------- diagnostics

    @Test fun diagnosticUsesSameChannelWithoutAnyFinancialContentOrReplacingBudget() {
        NotificationCenter.ensureChannels(context)
        NotificationCenter.updateStatus(context, state())
        val n = LockCheck.build(context)
        assertEquals(NotificationCenter.CHANNEL_STATUS_V2, n.channelId)
        assertEquals(R.drawable.ic_stat_fold, n.smallIcon.resId)
        assertNull(n.getLargeIcon())
        assertEquals(60_000L, n.timeoutAfter)
        assertEquals(Notification.VISIBILITY_PUBLIC, n.visibility)
        assertEquals("锁屏显示测试", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("看见这条通知后，请解锁回到设置。", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(LockCheck.start(context))
        assertTrue(LockCheck.sources(context).testActive)
        assertNotNull(LockCheck.sources(context).small)
        LockCheck.stop(context)
        assertFalse(LockCheck.sources(context).testActive)
        assertTrue(M6NotificationDiagnostics.read(context).liveOnCurrentChannel)
        assertEquals(Notification.VISIBILITY_PRIVATE, shadowOf(nm).getNotification(NotificationCenter.ID_STATUS).visibility)
    }

    @Test fun lockedShadeUsesPublicTextEvenOnSwipeOnlyKeyguard() {
        val km = context.getSystemService(KeyguardManager::class.java)
        val snapshot = state(budget(planCents = 29642L, usedCents = 6395L))
        shadowOf(km).setKeyguardLocked(true)
        try {
            for (mode in M5LockPrivacy.entries) {
                M5Prefs.updateLockPrivacy(mode)
                val active = NotificationCenter.buildLiveNotification(context, snapshot)
                assertEquals(title(active.publicVersion), title(active))
                assertEquals(mode == M5LockPrivacy.FULL, title(active).contains("232.47"))
            }
            M5Prefs.updateLockPrivacy(M5LockPrivacy.FULL)
            val hidden = NotificationCenter.buildLiveNotification(context, snapshot.copy(hideAmounts = true))
            assertFalse(title(hidden).contains("232.47"))
        } finally {
            shadowOf(km).setKeyguardLocked(false)
            M5Prefs.updateLockPrivacy(M5LockPrivacy.HIDDEN)
        }
        assertEquals("今天还能花 ¥232.47", title(NotificationCenter.buildLiveNotification(context, snapshot)))
    }

    @Test fun listenerGrantIsNotAConnection() {
        assertEquals("未授权", setupListenerLabel(false, false))
        assertEquals("未授权", setupListenerLabel(false, true))
        assertEquals("已授权，待连接", setupListenerLabel(true, false))
        assertEquals("已连接", setupListenerLabel(true, true))
    }

    @Test fun diagnosticsReadsChannelLiveStateAndDnd() {
        NotificationCenter.ensureChannels(context)
        var st = M6NotificationDiagnostics.read(context)
        assertTrue(st.notificationsEnabled)
        assertTrue(st.channelExists)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, st.channelImportance)
        assertTrue(st.channelAtLeastDefault)
        assertFalse(st.channelLowered)
        assertFalse(st.channelBlocked)
        assertFalse("Live not posted yet", st.livePosted)
        assertFalse("DND off", st.dndActive)
        assertEquals("默认 · 锁屏需实测", st.channelLabel)
        // Default Robolectric keyguard is insecure.
        assertFalse(st.deviceSecure)

        NotificationCenter.updateStatus(context, state())
        st = M6NotificationDiagnostics.read(context)
        assertTrue(st.livePosted)
        assertTrue(st.liveOnCurrentChannel)
        assertFalse(st.liveOnLegacyChannel)

        // Secure lock detection feeds the guide ("publicVersion only on secure lock screen").
        val km = context.getSystemService(KeyguardManager::class.java)
        shadowOf(km).setIsDeviceSecure(true)
        assertTrue(M6NotificationDiagnostics.read(context).deviceSecure)
        shadowOf(km).setIsDeviceSecure(false)

        // DND on → filter NONE (3), guide must warn.
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        st = M6NotificationDiagnostics.read(context)
        assertTrue("DND active must be detected", st.dndActive)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_NONE, st.interruptionFilter)
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        assertFalse(M6NotificationDiagnostics.read(context).dndActive)
    }

    @Test fun diagnosticsDetectsLoweredChannelAndBlockedNotifications() {
        NotificationCenter.ensureChannels(context)
        // A user can lower the channel in system settings; the app cannot raise it back. Guide must warn.
        nm.createNotificationChannel(
            NotificationChannel(NotificationCenter.CHANNEL_STATUS_V2, "预算状态", NotificationManager.IMPORTANCE_LOW)
        )
        val lowered = M6NotificationDiagnostics.read(context)
        assertTrue(lowered.channelLowered)
        assertFalse(lowered.channelAtLeastDefault)
        assertTrue(lowered.channelLabel.contains("低"))

        // Notifications blocked at app level.
        shadowOf(nm).setNotificationsEnabled(false)
        val blocked = M6NotificationDiagnostics.read(context)
        assertFalse(blocked.notificationsEnabled)
        assertTrue(blocked.channelBlocked)
    }

    @Test fun channelNameLabelAndFormatHelpersAreStable() {
        // Sanity: the copy uses the same ¥ formatting as the rest of the app.
        assertEquals("¥58.25", M5Format.yuan(5825L))
        assertEquals("−¥58.65", M5Format.signedMoney(-5865L))
        assertEquals("默认 · 锁屏需实测", M6NotificationDiagnostics.channelImportanceLabel(NotificationManager.IMPORTANCE_DEFAULT))
        assertTrue(M6NotificationDiagnostics.channelImportanceLabel(NotificationManager.IMPORTANCE_LOW).contains("锁屏可能不显示"))
        assertTrue(M6NotificationDiagnostics.channelImportanceLabel(NotificationManager.IMPORTANCE_NONE).contains("已关闭"))
        assertEquals("未创建", M6NotificationDiagnostics.channelImportanceLabel(null))
    }

    @Test fun receiptThresholdIncludesEqualityAndRejectsReplay() {
        val s = state(txs = listOf(tx(9, 900), tx(10, 1000), tx(11, 1001))).copy(reminderMinimumCents = 1000)
        for (id in 9L..11L) NotificationCenter.notifyCaptureReceipt(context, s, CaptureOutcome("created", id))
        assertNull(shadowOf(nm).getNotification("receipt:9", 5209))
        assertNotNull(shadowOf(nm).getNotification("receipt:10", 5210))
        assertNotNull(shadowOf(nm).getNotification("receipt:11", 5211))
        nm.cancel("receipt:10", 5210)
        for (kind in listOf("linked", "updated", "reclass_pending", "duplicate")) {
            NotificationCenter.notifyCaptureReceipt(context, s, CaptureOutcome(kind, 10L))
        }
        assertNull(shadowOf(nm).getNotification("receipt:10", 5210))
        NotificationCenter.updateStatus(context, s.copy(reminderMinimumCents = 1002))
        assertNull(shadowOf(nm).getNotification("receipt:11", 5211))
        NotificationCenter.updateStatus(context, s.copy(reminderMinimumCents = 0))
        assertNull(shadowOf(nm).getNotification("receipt:11", 5211))
        NotificationCenter.notifyReceipt(context, s.copy(receiptEnabled = false), 11L)
        assertNull(shadowOf(nm).getNotification("receipt:11", 5211))
    }

    @Test fun pendingThresholdKeepsUnknownAndRespectsDismissalAndLiveBudget() {
        val s = state(receiptEnabled = false, pendings = listOf(
            pending(1, 999), pending(2, 1000), pending(3, null))).copy(reminderMinimumCents = 1000)
        NotificationCenter.updateStatus(context, s)
        fun posted(id: Int) = shadowOf(nm).getNotification("pending:$id", 200000 + id)
        assertNull(posted(1))
        assertNotNull(posted(2))
        assertNotNull(posted(3))
        assertNotNull(shadowOf(nm).getNotification(NotificationCenter.ID_STATUS))
        nm.cancel("pending:3", 200003)
        val high = s.copy(reminderMinimumCents = 1001)
        NotificationCenter.updateStatus(context, high)
        NotificationCenter.refreshPostedPrivacy(context, high.copy(hideAmounts = true))
        assertNull(posted(2))
        NotificationCenter.updateStatus(context, s.copy(reminderMinimumCents = 0))
        assertNotNull(posted(1))
        assertNotNull(posted(2))
        assertNull(posted(3))
        NotificationCenter.updateStatus(context, s.copy(pending = emptyList()))
        assertNull(posted(1))
        assertNull(posted(2))
    }

    @Test fun reminderInputRequiresWholeCentsAndRejectsOverflow() {
        assertEquals(0L, parseReminderMinimum("0"))
        assertEquals(1L, parseReminderMinimum("0.01"))
        assertEquals(1000L, parseReminderMinimum(" 10.00 "))
        assertEquals(1050L, parseReminderMinimum("10.5"))
        for (invalid in listOf("", "-1", "0.001", "1,5", "1e3", "NaN", "92233720368547758.08")) {
            assertNull(invalid, parseReminderMinimum(invalid))
        }
    }
}
