package com.monertia.app.data

/** M5 quick-add dry-run preview. All numbers are produced by the same engine evaluation as the real budget; nothing is written. */
data class QuickAddPreview(
    val kind: String,
    val amountCents: Long,
    val remainingBeforeCents: Long,
    val remainingAfterCents: Long,
    val planBeforeCents: Long,
    val planAfterCents: Long,
    val runwayBeforeDays: Int?,
    val runwayAfterDays: Int?,
    val runwayBeforeEndEpochDay: Long?,
    val runwayAfterEndEpochDay: Long?,
    val isToday: Boolean
)

/** M5 runway pace dry-run: uses the engine's aPlan and observed cash burn; nothing is written. */
data class RunwayPacePreview(
    val deltaPerDayCents: Long,
    val burnDailyCents: Long,
    val runwayDays: Int,
    val runwayEndEpochDay: Long
)
