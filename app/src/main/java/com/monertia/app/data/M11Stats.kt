package com.monertia.app.data

import com.monertia.core.insights.facts
import java.time.ZoneId

internal fun DashboardState.insightFacts(now: Long, zone: ZoneId) = facts(
    calendar?.transactions.orEmpty(),now,zone,accounts,
    calendar?.valid.orEmpty() + fixedCosts.mapNotNull { it.paidTxId } +
        calendar?.transactions.orEmpty().filter { tx -> tx.allocations.any { it.fixedCostId != null } }.map { it.id },
    preferences.necessary,feeTxIds
)
