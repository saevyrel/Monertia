package com.monertia.app.service

/**
 * 2×2 "预计可用" home-screen widget (V3.2 widget small 1): theme accent card, brand mark, "预计可用",
 * "N 天" (or "待确认" / "观察数据不足"), progress bar and "至 M月d日". Tap deep-links to the Runway page
 * via `M5Links.EXTRA_OPEN_PAGE = "runway"`. Global hide shows "••••" / "点按查看" (privacy-first: days reveal
 * spending pace, so they are masked when amounts are hidden).
 */
class RunwayWidgetProvider : M5WidgetProviderBase() {
    override val kind: M5WidgetKind = M5WidgetKind.RUNWAY
}
