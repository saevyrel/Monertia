package com.monertia.app.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PaddleOnnxOcrTest {

    @Test
    fun extractTextBoxesFindsMultipleLinesWithAsymmetricUnclip() {
        val mw = 60
        val mh = 40
        val map = FloatArray(mw * mh)
        // Line 1: (10..30, 5..9)
        for (y in 5..9) for (x in 10..30) map[y * mw + x] = 0.9f
        // Line 2: (10..25, 20..24)
        for (y in 20..24) for (x in 10..25) map[y * mw + x] = 0.85f
        // Weak noise box (below boxThresh 0.5)
        for (y in 32..35) for (x in 40..48) map[y * mw + x] = 0.35f

        val boxes = PaddleOnnxOcr.extractTextBoxes(map, mw, mh, origW = 600, origH = 400)
        assertEquals(2, boxes.size)
        // First box must be Line 1, expanded more horizontally (ux=1.5) than vertically (uy=0.8)
        val b1 = boxes[0]
        assertTrue(b1.left < 100)
        assertTrue(b1.right > 310)
        assertTrue(b1.top < 50)
        assertTrue(b1.bottom > 100)
        assertTrue(boxes[1].top > b1.bottom) // No vertical bleed between rows
    }

    @Test
    fun ctcDecodeCollapsesRepeatsSkipsBlankAndFiltersLowConfidence() {
        val vocab = listOf("", "2", "0", "月", "日", "¥", ".")
        val steps = arrayOf(
            floatArrayOf(0.99f, 0f, 0f, 0f, 0f, 0f, 0f), // blank
            floatArrayOf(0f, 0.95f, 0f, 0f, 0f, 0f, 0f), // 2
            floatArrayOf(0f, 0.95f, 0f, 0f, 0f, 0f, 0f), // repeat 2 -> collapsed
            floatArrayOf(0f, 0f, 0.92f, 0f, 0f, 0f, 0f), // 0
            floatArrayOf(0.99f, 0f, 0f, 0f, 0f, 0f, 0f), // blank
            floatArrayOf(0f, 0.91f, 0f, 0f, 0f, 0f, 0f), // 2 (after blank -> kept!)
            floatArrayOf(0f, 0f, 0f, 0.96f, 0f, 0f, 0f)  // 月
        )
        val decoded = PaddleOnnxOcr.ctcDecode(steps, steps.size, vocab.size, vocab)
        assertNotNull(decoded)
        assertEquals("202月", decoded!!.first)
        assertTrue(decoded.second > 0.9f)

        val low = arrayOf(floatArrayOf(0f, 0.30f, 0f, 0f, 0f, 0f, 0f))
        assertNull(PaddleOnnxOcr.ctcDecode(low, 1, vocab.size, vocab, minConf = 0.5f))
    }

    @Test
    fun ppocrv5ModelsAndDictAssetsAreBundledWithExpectedSize() {
        val candidates = listOf(File("src/main/assets/ocr"), File("app/src/main/assets/ocr"))
        val dir = candidates.firstOrNull { it.isDirectory } ?: error("找不到 assets/ocr 目录")
        val det = File(dir, "det_v5.onnx")
        val rec = File(dir, "rec_v5.onnx")
        val dict = File(dir, "ppocrv5_dict.txt")
        val notice = File(dir, "NOTICE.txt")
        assertTrue(det.isFile && det.length() == 4_826_518L)
        assertTrue(rec.isFile && rec.length() == 16_534_782L)
        assertTrue(dict.isFile)
        assertEquals(18383, dict.readLines(Charsets.UTF_8).size)
        assertTrue(notice.isFile && notice.readText(Charsets.UTF_8).contains("Apache License 2.0"))
    }
}
