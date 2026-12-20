package com.monertia.app.ui.m5

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import com.monertia.app.ui.m5.screens.StatsView
import com.monertia.app.ui.m5.theme.M5Motion
import com.monertia.core.insights.*
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.LocalDate

// Store identities and presentation choices only. Always re-read the ledger on entry.
private val destinations = mapOf(
    "Inbox" to M5Route.Inbox,
    "RecoverNotifications" to M5Route.RecoverNotifications,
    "Accounts" to M5Route.Accounts,
    "Reconcile" to M5Route.Reconcile,
    "Habits" to M5Route.Habits,
    "Import" to M5Route.Import,
    "Cycles" to M5Route.Cycles,
    "Installments" to M5Route.Installments,
    "Capture" to M5Route.Capture,
    "Sources" to M5Route.Sources,
    "Sms" to M5Route.Sms,
    "Diagnostics" to M5Route.Diagnostics,
    "LedgerHealth" to M5Route.LedgerHealth,
    "Backup" to M5Route.Backup,
    "Appearance" to M5Route.Appearance,
    "About" to M5Route.About,
    "Runway" to M5Route.Runway,
    "Credit" to M5Route.Credit,
    "Start" to M5Route.Start,
    "RepayTrial" to M5Route.RepayTrial,
    "Scan" to M5Route.Scan,
    "SystemSurfaces" to M5Route.SystemSurfaces,
    "LegacyReview" to M5Route.LegacyReview(),
    "Receipt" to M5Route.Receipt,
    "Calendar" to M5Route.Calendar,
    "Rules" to M5Route.Rules,
    "Traces" to M5Route.Traces,
    "Shortcuts" to M5Route.Shortcuts,
    "FixedCosts" to M5Route.FixedCosts,
    "Reserve" to M5Route.Reserve,
    "Temporary" to M5Route.Temporary,
)

private fun encodeStatsState(view: StatsView): String {
    val heat = view.heatWindow?.let { "${it.span.name},${it.start},${it.end}" }.orEmpty()
    val steps = view.steps.joinToString(";") { step ->
        val facets = step.filter.facets.joinToString(",") { (axis, value) ->
            "${axis.name}=${URLEncoder.encode(value, "UTF-8")}"
        }
        listOf(step.pane.name, step.filter.kind.name, step.filter.index, step.expanded,
            step.axis?.name.orEmpty(), facets).joinToString("~")
    }
    return URLEncoder.encode("$heat|$steps", "UTF-8")
}

private fun restoreStatsState(view: StatsView, encoded: String) {
    val decoded = URLDecoder.decode(encoded, "UTF-8")
    val parts = decoded.split('|', limit = 2)
    parts.firstOrNull()?.takeIf { it.isNotBlank() }?.split(',')?.let { p ->
        if (p.size == 3) view.heatWindow = Window(Span.valueOf(p[0]), LocalDate.parse(p[1]), LocalDate.parse(p[2]))
    }
    val restored = mutableListOf<com.monertia.app.ui.m5.screens.StatsStep>()
    for (item in parts.getOrNull(1).orEmpty().split(';')) {
        if (item.isBlank()) continue
        val fields = item.split('~', limit = 6)
        if (fields.size < 6) continue
        val facets = fields[5].split(',').filter { it.isNotBlank() }.mapNotNull { facet ->
            val pair = facet.split('=', limit = 2)
            if (pair.size != 2) null else runCatching { Axis.valueOf(pair[0]) to URLDecoder.decode(pair[1], "UTF-8") }.getOrNull()
        }
        val filter = runCatching {
            com.monertia.app.ui.m5.screens.SliceFilter(
                kind = com.monertia.app.ui.m5.screens.SliceKind.valueOf(fields[1]),
                index = fields[2].toInt(), facets = facets
            )
        }.getOrNull() ?: continue
        val pane = runCatching { com.monertia.app.ui.m5.screens.StatsPane.valueOf(fields[0]) }.getOrNull() ?: continue
        restored += com.monertia.app.ui.m5.screens.StatsStep(pane, filter).also { step ->
            step.expanded = fields[3].toBooleanStrictOrNull() ?: false
            step.axis = fields[4].takeIf { it.isNotBlank() }?.let { runCatching { Axis.valueOf(it) }.getOrNull() }
        }
    }
    if (restored.isNotEmpty()) {
        view.steps.clear()
        view.steps.addAll(restored)
    }
}

internal fun M5Route.encode(): String = when(this) {
    is M5Route.ScheduleItem -> "occurrence/$original/${java.net.URLEncoder.encode(ruleId, "UTF-8")}"
    is M5Route.InboxItem -> "pending/$pendingId"
    is M5Route.AccountDetail -> "account/$accountId"
    is M5Route.Bills -> "bills/$productId" + (billId?.let { "/focus/$it" } ?: "")
    is M5Route.Unbilled -> "unbilled/$productId"
    is M5Route.Payments -> "payments/$productId"
    is M5Route.ProductMore -> "productmore/$productId"
    is M5Route.Product -> when {
        billId != null -> "product/$productId/bill/$billId"
        periodId != null -> "product/$productId/period/$periodId"
        else -> "product/$productId"
    }
    is M5Route.TxDetail -> "tx/$txId"
    is M5Route.MonthlyPay -> "monthly/$productId"
    is M5Route.CreditInstallments -> "schedule/$productId"
    is M5Route.InstallmentMonths -> "months/$productId"
    is M5Route.InstallmentDetail -> "installment/$productId/$planId" + (periodId?.let { "/$it" } ?: "")
    is M5Route.LegacyReview -> if (productId == null) "LegacyReview" else
        "legacy/$productId" + (txId?.let { "/tx/$it" } ?: "")
    is M5Route.FixErrors -> "fix/${productId ?: ""}"
    is M5Route.Stats -> with(view) {
        listOf("stats",window.span.name,window.start,window.end,metric.name,axis.name,parts,privateMode,
            encodeStatsState(this)).joinToString("/")
    }
    else -> destinations.entries.first { it.value == this }.key
}

internal fun restoreRoute(key: String): M5Route? = runCatching {
    destinations[key]?.let { return it }
    val fields = key.split('/')
    fun id() = fields[1].toLong().also { require(it > 0 && fields.size == 2) }
    when(fields.first()) {
        "occurrence" -> {
            require(fields.size == 3)
            val rule = java.net.URLDecoder.decode(fields[2], "UTF-8")
            require(rule.isNotBlank() && java.net.URLEncoder.encode(rule, "UTF-8") == fields[2])
            M5Route.ScheduleItem(rule, LocalDate.parse(fields[1]))
        }
        "legacy" -> if (fields.size == 4 && fields[2] == "tx") {
            val product = fields[1].toLong()
            val transaction = fields[3].toLong()
            require(product > 0L && transaction > 0L)
            M5Route.LegacyReview(product,transaction)
        } else M5Route.LegacyReview(id())
        "pending" -> M5Route.InboxItem(id())
        "account" -> M5Route.AccountDetail(id())
        "bills" -> if (fields.size == 4 && fields[2] == "focus") {
            val product = fields[1].toLong()
            val bill = fields[3].toLong()
            require(product > 0L && bill > 0L)
            M5Route.Bills(product, bill)
        } else M5Route.Bills(id())
        "unbilled" -> M5Route.Unbilled(id())
        "payments" -> M5Route.Payments(id())
        "productmore" -> M5Route.ProductMore(id())
        "product" -> if (fields.size == 4) {
            val product = fields[1].toLong()
            val focus = fields[3].toLong()
            require(product > 0L && focus > 0L)
            when (fields[2]) {
                "bill" -> M5Route.Product(product, billId = focus)
                "period" -> M5Route.Product(product, periodId = focus)
                else -> null
            }
        } else M5Route.Product(id())
        "tx" -> M5Route.TxDetail(id())
        "monthly" -> M5Route.MonthlyPay(id())
        "schedule" -> M5Route.CreditInstallments(id())
        "months" -> M5Route.InstallmentMonths(id())
        "installment" -> {
            require(fields.size in 3..4)
            val ids = fields.drop(1).map { it.toLong().also { n -> require(n > 0) } }
            M5Route.InstallmentDetail(ids[0], ids[1], ids.getOrNull(2))
        }
        "fix" -> M5Route.FixErrors(if (key == "fix/") null else id())
        "stats" -> if (fields.size !in 8..9) null else M5Route.Stats(StatsView(null,fields[7].toBooleanStrict()).apply {
            window = Window(Span.valueOf(fields[1]), LocalDate.parse(fields[2]), LocalDate.parse(fields[3]))
            metric = Metric.valueOf(fields[4])
            axis = Axis.valueOf(fields[5])
            parts = fields[6].toBooleanStrict()
            if (fields.size == 9) restoreStatsState(this, fields[8])
        })
        else -> null
    }
}.getOrNull()

internal fun M5Route.pageKey(depth: Int) = "page/$depth/" + if (this is M5Route.Stats) "stats" else encode()

internal val routeSaver = listSaver<SnapshotStateList<M5Route>,String>(
    save = { stack -> stack.map { it.encode() } },
    restore = { keys -> mutableStateListOf<M5Route>().apply {
        for (key in keys) add(restoreRoute(key) ?: break)
    } }
)

// Only the active screen may own back handlers, collectors and payment forms.
@Composable
internal fun Modifier.pageEntry(token: String, direction: Int, isTab: Boolean): Modifier {
    // Tab changes already have the prototype's bottom-nav slider and icon
    // lift. Do not add a second full-page flight to the tab content.
    if (isTab) return this
    val mode = rememberM6MotionEnv().activeMode()
    // Direction is part of the transition identity. A pop can reveal the same
    // destination token again and still needs its own reverse flight.
    val progress = remember(token, direction) {
        Animatable(if (direction == 0 || mode == M5Motion.STATIC) 1f else 0f)
    }
    LaunchedEffect(token, direction, mode) {
        if (mode == M5Motion.STATIC) progress.snapTo(1f)
        else if (progress.value != 1f) progress.animateTo(
            1f,
            tween(
                if (mode == M5Motion.SIMPLE) 140 else if (isTab) 260 else 245,
                easing = pageEase
            )
        )
    }
    return graphicsLayer {
        alpha = when (mode) {
            M5Motion.SIMPLE -> .65f + .35f * progress.value
            M5Motion.FULL -> .48f + .52f * progress.value
            M5Motion.STATIC -> 1f
        }
        translationX = if (mode == M5Motion.FULL) direction * size.width * (if (isTab) .045f else .085f) * (1-progress.value) else 0f
    }
}

/** Recovery links can lead back to the source list. Details always push, so
 * returning from a candidate explicitly rescans without discarding the caller. */
internal fun recoveryReturnIndex(stack: List<M5Route>, route: M5Route): Int {
    if (route == M5Route.RecoverNotifications) return stack.lastIndexOf(route)
    if (stack.lastOrNull() != M5Route.RecoverNotifications) return -1
    return when (route) {
        M5Route.Inbox, M5Route.Import, M5Route.Sources, M5Route.Diagnostics -> stack.lastIndexOf(route)
        else -> -1
    }
}
