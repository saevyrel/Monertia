package com.monertia.app.service

/**
 * M5 system-surface deep links (notifications + widgets).
 *
 * Key/values are a contract with MainActivity / M5Root:
 * - [EXTRA_OPEN_PAGE] is a String extra. `inbox` (pending-notification tap), `runway` (2×2 预计可用 widget),
 *   `credit` (2×2 近期应还 widget). `today` / absent opens Today (Home).
 * - Receipt notifications keep using [com.monertia.app.DeepLink.EXTRA_OPEN_TX] (Long txId).
 */
object M5Links {
    /** Same literal as `DeepLink.EXTRA_OPEN_PAGE` (single source: MainActivity/M5Root consume it). */
    const val EXTRA_OPEN_PAGE = com.monertia.app.DeepLink.EXTRA_OPEN_PAGE
    const val PAGE_TODAY = "today"
    const val PAGE_INBOX = "inbox"
    const val PAGE_RUNWAY = "runway"
    const val PAGE_CREDIT = "credit"
}
