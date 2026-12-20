package com.monertia.app.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 长截图 OCR 分片窗口纯计算测试：覆盖整段高度、相邻重叠、无空隙、短图不切。 */
class ScanTilingTest {

    @Test
    fun `short image is one full window`() {
        val w = ScanTiling.windows(2340)
        assertEquals(listOf(ScanTileWindow(0, 2340)), w)
    }

    @Test
    fun `empty height yields no windows`() {
        assertTrue(ScanTiling.windows(0).isEmpty())
        assertTrue(ScanTiling.windows(-10).isEmpty())
    }

    @Test
    fun `long image windows cover full height with overlap and no gaps`() {
        val height = 9000
        val windows = ScanTiling.windows(height, tileHeight = 2600, overlap = 180)
        assertTrue(windows.size >= 4)
        assertEquals(0, windows.first().start)
        assertEquals(height, windows.last().endExclusive)
        for (i in 0 until windows.size - 1) {
            val cur = windows[i]
            val next = windows[i + 1]
            // 下一个窗口在上一个结束前 overlap 行开始（有重叠、无空隙）
            assertEquals(cur.endExclusive - 180, next.start)
            assertTrue(next.start < cur.endExclusive)
            assertTrue(cur.endExclusive - cur.start <= 2600)
            assertTrue(next.endExclusive > next.start)
        }
        for (w in windows) {
            assertTrue(w.start >= 0 && w.endExclusive <= height && w.height > 0)
        }
        // 任意一行都至少落在一个窗口内
        for (y in 0 until height step 37) {
            assertTrue(windows.any { y >= it.start && y < it.endExclusive })
        }
    }

    @Test
    fun `window exactly at threshold is not split`() {
        val w = ScanTiling.windows(2780, tileHeight = 2600, overlap = 180)
        assertEquals(1, w.size)
        assertEquals(0, w.single().start)
        assertEquals(2780, w.single().endExclusive)
    }

    @Test
    fun `extreme parameters are clamped safely`() {
        val w = ScanTiling.windows(1000, tileHeight = 10, overlap = 10000)
        assertTrue(w.isNotEmpty())
        assertEquals(0, w.first().start)
        assertEquals(1000, w.last().endExclusive)
        assertTrue(w.all { it.height > 0 })
    }
}
