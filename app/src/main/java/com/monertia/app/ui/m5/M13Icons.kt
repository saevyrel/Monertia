package com.monertia.app.ui.m5

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp

// The 24-unit paths and strokes come from the approved local M13 artwork.
internal val m13Lines = mapOf(
    "home" to "M3 11 12 3l9 8v9a1 1 0 0 1-1 1h-5v-7H9v7H4a1 1 0 0 1-1-1z",
    "ledger" to "M6 3h13v18H6q-2 0-2-2V5q0-2 2-2ZM8 8h7M8 12h5M4 17h15",
    "plus" to "M12 4v16M4 12h16",
    "calendar" to "M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2M7 3v4M17 3v4M3 10h18M8 15h2m4 0h2",
    "settings" to "M9 4l1-2h4l1 2 3 2 2 .1 2 4-1.5 2 0 2 1 2-2 3-3 .3-2 1-1 2h-4l-1-2-2-1-2-.3-2-3 1-2 0-3-1-2 2-3 3-.1zM15.5 12a3.5 3.5 0 1 1-7 0 3.5 3.5 0 1 1 7 0",
    "chev" to "M9 5l7 7-7 7",
    "arrowRight" to "M4 12H20m-7-7 7 7-7 7",
    "arrow" to "M20 12H4m7-7-7 7 7 7",
    "down" to "M5 9l7 7 7-7",
    "inbox" to "M3 14l3-9h12l3 9v5H3ZM3 14h5l2 2h4l2-2h5",
    "coffee" to "M4 9h13v6q0 5-6 5h-1q-6 0-6-5ZM17 10h2a3 3 0 0 1 0 6h-2M8 3v2m5-2v2",
    "credit" to "M3 5h18v14H3zM3 10h18M7 15h3",
    "trend" to "M4 20v-7m6 7V4m6 16V9m5 11V6",
    "scan" to "M3 8V4h5m8 0h5v4m0 8v4h-5m-8 0H3v-4M4 12h16",
    "layers" to "M3 8l9-5 9 5-9 5zM3 12l9 5 9-5M3 16l9 5 9-5",
    "check" to "m4 12 5 5 11-11",
    "close" to "M6 6l12 12M6 18 18 6",
    "food" to "M4 3v6a3 3 0 0 0 6 0V3M7 3v18M19 21V3c-3 1-5 6-5 11h5",
    "palette" to "M21.5 12A9.5 9.5 0 1 0 12 21.5c4.3 0-1.6-6 3.5-6h2a4 4 0 0 0 4-3.5M6.5 12h.6M9 7.5h.6M14 6.5h.6M17 10h.6",
    "bell" to "M5 10a7 7 0 0 1 14 0v4l2 3H3l2-3ZM10 20q2 2 4 0",
    "auto" to "M9 3H5q-2 0-2 2v4M15 3h4q2 0 2 2v4M21 15v4q0 2-2 2h-4M9 21H5q-2 0-2-2v-4M3 12h18M9 8h6M9 16h4",
    "sound" to "M2 12h5l3-8 4 16 3-8h5",
    "key" to "M13 11a5.5 5.5 0 1 0-5 4l2-1 7 7h4v-4l-2-2h-3v-2zM7 8h.1",
    "menu" to "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z",
    "file" to "M6 3h8l5 5v13H5V3zM14 3v6h5M9 13h6M9 17h4",
    "picture" to "M3 5h18v15H3zM3 17l6-6 5 5 3-3 4 4M15 9h.5",
    "pie" to "M10 3a9 9 0 1 0 11 11H10zM14 2a8 8 0 0 1 8 8h-8zM10 14l-5 5",
    "split" to "M4 5h16M4 12h11M4 19h6",
    "folder" to "M2 6q0-2 2-2h5l2 3h9q2 0 2 2v9q0 2-2 2H4q-2 0-2-2zM3 11h18",
    "info" to "M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20M12 11v5M12 7h.1",
    "search" to "M20.5 20.5 16 16 M10.7 3a7.7 7.7 0 1 0 0 15.4 7.7 7.7 0 1 0 0-15.4",
    "more" to "M5 12h.1M12 12h.1M19 12h.1",
    "filter" to "M4 6h16M7 12h10M10 18h4",
    "download" to "M12 3v12m-4-4 4 4 4-4M4 15v4q0 2 2 2h12q2 0 2-2v-4",
    "house" to "M2 11 12 3l10 8M5 10v10h5v-6h4v6h5V10",
    "shopping" to "M4 8h16l1 13H3L4 8m5 2V6a3 3 0 0 1 6 0v4",
    "salary" to "M3 8h18v12H3z M9 8V5h6v3M3 12q9 4 18 0M12 13v3",
    "transfer" to "M3 8h17l-4-4M21 16H4l4 4",
    "refund" to "M8 4 3 9l5 5M4 9h10a5 5 0 0 1 0 10h-3",
    "bank" to "M2 9 12 3l10 6H2M5 12v6m5-6v6m4-6v6m5-6v6M3 21h18",
    "wallet" to "M4 6h15v14H4a2 2 0 0 1-2-2V6q0-2 3-2h11M21 11h-6a2 2 0 0 0 0 4h6z",
    "plug" to "M7 3v5m10-5v5M5 8h14v2a7 7 0 0 1-14 0zM12 17v4",
    "phone" to "M7 2h10q2 0 2 2v16q0 2-2 2H7q-2 0-2-2V4q0-2 2-2M11 19h2",
    "clock" to "M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20M12 6v6l4 2",
    "transit" to "M7 3h10q2 0 2 2v10q0 2-2 2H7q-2 0-2-2V5q0-2 2-2M5 11h14M9 14h.2M15 14h.2M8 17l-3 4m11-4 3 4",
    "heart" to "M12 21 3 12C-2 5 7 0 12 7 17 0 26 5 21 12Z",
    "edit" to "M4 15 16 3l5 5-12 12-6 1 1-6M14 5l5 5",
    "chart" to "M5 19v-6m7 6V4m7 15V9",
    "target" to "M12 3a9 9 0 1 0 9 9M12 8a4 4 0 1 0 4 4M12 12 21 3M17 3h4v4",
    "shield" to "M12 2 3 6v5q0 6 9 11 9-5 9-11V6zM8 11l3 3 5-5",
    "addRule" to "M15 3v4M7 3v4M3 10h17M11 21H5q-2 0-2-2V7q0-2 2-2h13q2 0 2 2v5M18 14v8M14 18h8",
    "forward" to "M4 12h16m-6-6 6 6-6 6",
)

@Composable
internal fun M13LineIcon(name: String, data: String, tint: Color, extent: Dp, description: String?) {
    val path = remember(data) { PathParser().parsePathString(data).toPath() }
    val stroke = remember(name) {
        Stroke(if (name == "more") 3.4f else 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }
    Canvas(Modifier.size(extent).then(
        if (description == null) Modifier else Modifier.semantics { contentDescription = description }
    )) {
        scale(size.minDimension / 24f, Offset.Zero) {
            drawPath(path, tint, style = stroke)
        }
    }
}
