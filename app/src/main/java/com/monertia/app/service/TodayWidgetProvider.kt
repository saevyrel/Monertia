package com.monertia.app.service

import android.content.Context

/**
 * 4×2 "今日" home-screen widget (V3.2 widget-main): theme gradient card with brand mark, "Monertia",
 * real update time, "今天还能花", hero amount, 16-segment ruler and "已用 / 今日额度" (+ runway foot when tall).
 *
 * Rendered from the same `DashboardState` as the app and Monertia Live; hidden mode masks the amount with
 * "••••" and never shows amounts; ended → "周期已结束"; credit unknown → "待确认". Tap opens Today.
 */
class TodayWidgetProvider : M5WidgetProviderBase() {
    override val kind: M5WidgetKind = M5WidgetKind.TODAY

    companion object {
        /**
         * Existing refresh entry point kept for BootReceiver / RolloverScheduler / CaptureListenerService /
         * SmsCaptureReceiver; refreshes **all three** M5 widgets from the current repository state.
         */
        fun refresh(context: Context) {
            runCatching { M5WidgetUpdater.refreshAll(context) }
        }
    }
}
