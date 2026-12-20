package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import com.monertia.core.insights.*
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal enum class StatsPane(val title: String) {
    MAIN("收支统计"), HEAT("收支热力图"), RANK("多维排行"), PARTS("支出构成"), ROWS("统计明细")
}

internal enum class SliceKind { TOTAL, BAR, CELL, PREVIOUS, LARGEST, CATEGORY, GROSS, REFUNDS, SPENDING, FEES, FIXED, UNUSUAL }

/** A drill stores its criteria, never a copy of an old sum or a captured list of transactions. */
internal data class SliceFilter(
    val kind: SliceKind = SliceKind.TOTAL,
    val index: Int = -1,
    val facets: List<Pair<Axis,String>> = emptyList()
) {
    fun resolve(s: Insights): Slice? {
        val base = when (kind) {
            SliceKind.TOTAL,SliceKind.CATEGORY -> s.total
            SliceKind.BAR -> s.bars.getOrNull(index)
            SliceKind.CELL -> s.cells.getOrNull(index)
            SliceKind.PREVIOUS -> s.previous
            SliceKind.LARGEST -> s.largest
            SliceKind.GROSS -> s.gross
            SliceKind.REFUNDS -> s.refunds
            SliceKind.SPENDING -> s.spending
            SliceKind.FEES -> s.fees
            SliceKind.FIXED -> s.fixed
            SliceKind.UNUSUAL -> s.unusual
        } ?: return null
        if (facets.isEmpty()) return base
        val rows = base.rows.filter { f -> facets.all { (axis,value) -> f.label(axis) == value } }
        return Slice(facets.joinToString(" · ") { it.second },rows,base.metric)
    }
}

internal class StatsStep(val pane: StatsPane, val filter: SliceFilter = SliceFilter()) {
    val list = LazyListState()
    var expanded by mutableStateOf(false)
    var axis by mutableStateOf<Axis?>(null)
}

/** Identity of an asynchronous statistics calculation. Content must not be
 * treated as current while any of these inputs differs from the request. */
internal data class StatsQueryKey(
    val loadedAt: Long,
    val window: Window,
    val metric: Metric,
    val parts: Boolean,
    val zoneId: String
) {
    companion object {
        fun create(loadedAt: Long, window: Window, metric: Metric, parts: Boolean, zone: ZoneId) =
            StatsQueryKey(loadedAt, window, metric, parts, zone.id)
    }
}

internal data class StatsComputation(
    val query: StatsQueryKey,
    val value: Result<Insights>
)

class StatsView(month: YearMonth?, hidden: Boolean) {
    var window by mutableStateOf(Window.at(if (month == null) Span.SEVEN else Span.MONTH, month?.atDay(1) ?: LocalDate.now()))
    var metric by mutableStateOf(Metric.OUT)
    var axis by mutableStateOf(Axis.CATEGORY)
    var parts by mutableStateOf(false)
    var privateMode by mutableStateOf(hidden)
    internal var heatWindow by mutableStateOf<Window?>(null)
    internal val steps = mutableStateListOf(StatsStep(StatsPane.MAIN))
    internal val step get() = steps.last()
    internal var direction by mutableIntStateOf(1)
    internal fun push(pane: StatsPane, filter: SliceFilter = SliceFilter()) {
        if (pane == StatsPane.HEAT) {
            heatWindow = if (window.span == Span.SEVEN || window.span == Span.WEEK)
                Window.at(Span.MONTH,minOf(LocalDate.now(),window.end)) else window
        }
        direction = 1
        steps.add(StatsStep(pane,filter))
    }
    internal fun drill(filter: SliceFilter = SliceFilter()) = push(StatsPane.ROWS,filter)
    internal fun back() {
        direction = -1
        if (steps.size > 1) steps.removeAt(steps.lastIndex)
        if (step.pane == StatsPane.MAIN) heatWindow = null
    }
    internal fun home() { while (steps.size > 1) back() }
}

