package com.monertia.app.data.scan

/** 长图分片窗口（像素行区间，[start, endExclusive)）；纯计算，便于单测。 */
data class ScanTileWindow(val start: Int, val endExclusive: Int) {
    val height: Int get() = endExclusive - start
}

/**
 * 长截图 OCR 分片：整图低于 [tileHeight] 时不切；否则按 [tileHeight] 切块并保留 [overlap] 行重叠，
 * 避免一行文字正好落在切缝上。窗口覆盖整个高度且相邻窗口重叠、无空隙。
 */
object ScanTiling {
    const val DEFAULT_TILE_HEIGHT = 2600
    const val DEFAULT_OVERLAP = 180

    fun windows(height: Int, tileHeight: Int = DEFAULT_TILE_HEIGHT, overlap: Int = DEFAULT_OVERLAP): List<ScanTileWindow> {
        if (height <= 0) return emptyList()
        val tile = tileHeight.coerceAtLeast(256)
        val ov = overlap.coerceIn(0, tile / 2)
        if (height <= tile + ov) return listOf(ScanTileWindow(0, height))
        val result = mutableListOf<ScanTileWindow>()
        var start = 0
        while (start < height) {
            val end = minOf(height, start + tile)
            result.add(ScanTileWindow(start, end))
            if (end >= height) break
            start = end - ov
        }
        return result
    }
}
