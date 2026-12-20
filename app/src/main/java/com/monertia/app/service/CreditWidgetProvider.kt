package com.monertia.app.service

/**
 * 2×2 "近期应还" home-screen widget (V3.2 widget small 2): surface card with brand text, brand mark,
 * "近期应还", upcoming amount (no decimals) and the nearest real due ("MM.dd 产品名", never a hardcoded demo
 * value). Empty → "¥0 / 近期没有应还"; credit unknown → "待确认"; global hide → "••••" / "点按查看".
 * Tap deep-links to the Credit page via `M5Links.EXTRA_OPEN_PAGE = "credit"`.
 */
class CreditWidgetProvider : M5WidgetProviderBase() {
    override val kind: M5WidgetKind = M5WidgetKind.CREDIT
}
