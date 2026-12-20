package com.monertia.app.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.widget.RemoteViews
import com.monertia.app.AppGraph
import com.monertia.app.BuildConfig
import com.monertia.app.MainActivity
import com.monertia.app.R
import com.monertia.app.data.DashboardState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** The three real M5/M6 home-screen widgets (V3.2 §7.4). */
enum class M5WidgetKind(
    val providerClass: Class<out AppWidgetProvider>,
    val layoutRes: Int,
    val label: String
) {
    TODAY(TodayWidgetProvider::class.java, R.layout.widget_today, "Monertia 今日"),
    RUNWAY(RunwayWidgetProvider::class.java, R.layout.widget_runway, "Monertia 预计可用"),
    CREDIT(CreditWidgetProvider::class.java, R.layout.widget_credit, "Monertia 近期应还")
}

/**
 * Shared widget updater (0.6.1): builds each widget as a **native RemoteViews layout** through
 * [M6WidgetRenderer] (real TextViews / ImageViews + themed gradient background + tiny bar bitmap).
 *
 * The 0.6.0 updater rendered a whole-card Canvas bitmap at a logical size and showed it in a single
 * `fitXY` ImageView; any mismatch between that logical size and the launcher's real cell aspect stretched the
 * whole card and squashed every glyph (the real vivo report). Native views keep system font proportions
 * whatever the cell size; the renderer re-lays out from the widget's actual size on resize.
 *
 * Updates are in place (`updateAppWidget`) and only happen on data/theme/privacy change, resize, boot or the
 * fallback 30-minute `updatePeriodMillis`; there are no animations (static theme material).
 */
internal object M5WidgetUpdater {

    private const val REQ_TODAY = 6011
    private const val REQ_RUNWAY = 6012
    private const val REQ_CREDIT = 6013
    private const val TAG = "M6Widget"

    fun refreshAll(context: Context) {
        val app = context.applicationContext
        val state = runCatching { AppGraph.repoOrNull()?.dashboard?.value }.getOrNull() ?: return
        updateAll(app, state)
    }

    fun updateAll(context: Context, state: DashboardState) {
        val app = context.applicationContext
        for (kind in M5WidgetKind.entries) updateKind(app, kind, state)
    }

    fun updateKind(context: Context, kind: M5WidgetKind, state: DashboardState) {
        val app = context.applicationContext
        val manager = runCatching { AppWidgetManager.getInstance(app) }.getOrNull() ?: return
        val ids = runCatching { manager.getAppWidgetIds(ComponentName(app, kind.providerClass)) }.getOrNull()
            ?: return
        if (ids.isEmpty()) return
        val colors = M6WidgetRenderer.colors(app)
        val click = widgetClick(app, kind)
        val portrait = app.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        for (id in ids) {
            runCatching {
                val options = manager.getAppWidgetOptions(id)
                val (widthDp, heightDp) = widgetSizeDp(kind, options, portrait)
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "kind=$kind id=$id size=${widthDp}x${heightDp}dp options=${describeOptions(options)}")
                }
                val views: RemoteViews = when (kind) {
                    M5WidgetKind.TODAY -> M6WidgetRenderer.renderToday(app, state, colors, widthDp, heightDp, click)
                    M5WidgetKind.RUNWAY -> M6WidgetRenderer.renderRunway(app, state, colors, widthDp, heightDp, click)
                    M5WidgetKind.CREDIT -> M6WidgetRenderer.renderCredit(app, state, colors, widthDp, heightDp, click)
                }
                manager.updateAppWidget(id, views)
            }
        }
    }

    /**
     * Current widget size in dp.
     *
     * Android 12+ launchers publish the real bindable sizes in `OPTION_APPWIDGET_SIZES` (portrait + landscape),
     * and that is the only reliable source: on the Pixel 5×5 launcher `OPTION_APPWIDGET_MIN_WIDTH/MIN_HEIGHT`
     * mix orientations (e.g. Today 4×3: min=(333,179) while the actual current size is 333×311; 2×2 is actually
     * 151×197 in portrait, not the 151×114 landscape height). Picking the portrait/landscape entry of
     * `OPTION_APPWIDGET_SIZES` gives the real aspect; the old whole-card bitmap was rendered from the mixed
     * min pair and then stretched by `fitXY`, which is exactly what flattened the text.
     *
     * Older launchers fall back to the estimated minimum (portrait) or maximum (landscape); if nothing is
     * available the V3.2 target size is used. The renderer treats the result as a hint and keeps content fluid,
     * so a few dp of launcher rounding never clips or stretches text.
     */
    @Suppress("DEPRECATION")
    internal fun widgetSizeDp(kind: M5WidgetKind, options: Bundle, portrait: Boolean = true): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sizes: List<SizeF>? = runCatching {
                options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            }.getOrNull()
            if (!sizes.isNullOrEmpty()) {
                val best = if (portrait) sizes.maxByOrNull { it.height } else sizes.maxByOrNull { it.width }
                if (best != null && best.width > 0f && best.height > 0f) {
                    return clampSize(kind, best.width, best.height)
                }
            }
        }
        val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
        val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
        val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
        val defaultW = if (kind == M5WidgetKind.TODAY) 300 else 150
        val defaultH = if (kind == M5WidgetKind.TODAY) 150 else 150
        val rawW = when {
            portrait && minW > 0 -> minW
            !portrait && maxW > 0 -> maxW
            minW > 0 -> minW
            maxW > 0 -> maxW
            else -> defaultW
        }
        val rawH = when {
            portrait && minH > 0 -> minH
            !portrait && maxH > 0 -> maxH
            minH > 0 -> minH
            maxH > 0 -> maxH
            else -> defaultH
        }
        return clampSize(kind, rawW.toFloat(), rawH.toFloat())
    }

    private fun clampSize(kind: M5WidgetKind, w: Float, h: Float): Pair<Float, Float> =
        if (kind == M5WidgetKind.TODAY) {
            w.coerceIn(180f, 560f) to h.coerceIn(96f, 360f)
        } else {
            w.coerceIn(90f, 360f) to h.coerceIn(90f, 360f)
        }

    @Suppress("DEPRECATION")
    private fun describeOptions(options: Bundle): String = buildString {
        append("minW=").append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH))
        append(",minH=").append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT))
        append(",maxW=").append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH))
        append(",maxH=").append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sizes: List<SizeF>? = runCatching {
                options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            }.getOrNull()
            if (!sizes.isNullOrEmpty()) {
                append(",sizes=").append(sizes.joinToString("|") { "${it.width}x${it.height}" })
            }
        }
    }

    private fun widgetClick(context: Context, kind: M5WidgetKind): PendingIntent {
        val page = when (kind) {
            M5WidgetKind.TODAY -> M5Links.PAGE_TODAY
            M5WidgetKind.RUNWAY -> M5Links.PAGE_RUNWAY
            M5WidgetKind.CREDIT -> M5Links.PAGE_CREDIT
        }
        val requestCode = when (kind) {
            M5WidgetKind.TODAY -> REQ_TODAY
            M5WidgetKind.RUNWAY -> REQ_RUNWAY
            M5WidgetKind.CREDIT -> REQ_CREDIT
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(M5Links.EXTRA_OPEN_PAGE, page)
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/**
 * Common AppWidgetProvider behavior: onUpdate refreshes the repository on a background thread and then
 * re-renders all widgets from the same `DashboardState`; resize re-renders from the cached state.
 */
abstract class M5WidgetProviderBase : AppWidgetProvider() {
    protected abstract val kind: M5WidgetKind

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching {
                    AppGraph.init(app)
                    val repo = AppGraph.repoOrNull()
                    if (repo != null) {
                        runCatching { repo.refresh() }
                        M5WidgetUpdater.updateAll(app, repo.dashboard.value)
                    } else {
                        M5WidgetUpdater.updateAll(app, DashboardState())
                    }
                }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val app = context.applicationContext
        val cached = runCatching { AppGraph.repoOrNull()?.dashboard?.value }.getOrNull()
        if (cached != null) {
            // Fast path while the app process is alive (StatusService keeps the repository warm): re-lay out now.
            runCatching { M5WidgetUpdater.updateKind(app, kind, cached) }
            return
        }
        // Resize delivered to a cold widget process: initialise the repository first so the widget does not
        // fall back to an empty "待确认" card just because the launcher resized it while the app was dead.
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                var state: DashboardState? = null
                runCatching {
                    AppGraph.init(app)
                    val repo = AppGraph.repoOrNull()
                    if (repo != null) {
                        runCatching { repo.refresh() }
                        state = repo.dashboard.value
                    }
                }
                runCatching { M5WidgetUpdater.updateKind(app, kind, state ?: DashboardState()) }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
