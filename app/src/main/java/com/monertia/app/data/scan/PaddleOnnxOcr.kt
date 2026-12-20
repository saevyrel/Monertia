package com.monertia.app.data.scan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 纯 Kotlin 本地离线 OCR 引擎（零 OpenCV、零 NDK、零 Google ML Kit）：
 * - 推理框架：ONNX Runtime Android（MIT）
 * - 模型：PaddleOCR PP-OCRv5 Mobile Detection + Recognition（Apache-2.0）
 * - 后处理：纯 Kotlin 4-邻域 BFS 连通域 + 非对称 DBNet unclip（ux=1.5, uy=0.8）+ CTC 贪心解码。
 *
 * 隐私边界：全部推理在本机离线执行；原始图片、裁剪块和识别文本仅在内存中短暂存在，不写日志不落库。
 */
internal object PaddleOnnxOcr {
    private const val ASSET_DET = "ocr/det_v5.onnx"
    private const val ASSET_REC = "ocr/rec_v5.onnx"
    private const val ASSET_DICT = "ocr/ppocrv5_dict.txt"

    private const val DET_LIMIT_SIDE = 960
    private const val DET_THRESH = 0.30f
    private const val DET_BOX_THRESH = 0.50f
    private const val DET_UNCLIP_X = 1.50f
    private const val DET_UNCLIP_Y = 0.80f
    private const val REC_HEIGHT = 48
    private const val REC_MIN_WIDTH = 8
    private const val REC_MAX_WIDTH = 1600
    private const val REC_MIN_CONF = 0.50f

    private val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    internal data class TextBox(val left: Int, val top: Int, val right: Int, val bottom: Int)
    internal data class OcrLine(
        val text: String,
        val confidence: Float,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    )

    private val lock = Any()
    @Volatile private var initialized = false
    private var env: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var vocab: List<String> = emptyList()

    private fun ensureLoaded(context: Context) {
        if (initialized && detSession != null && recSession != null && vocab.isNotEmpty()) return
        synchronized(lock) {
            if (initialized && detSession != null && recSession != null && vocab.isNotEmpty()) return
            val app = context.applicationContext
            val modelDir = File(app.noBackupFilesDir, "ocr_models").apply { mkdirs() }
            val detFile = ensureAssetFile(app, ASSET_DET, File(modelDir, "det_v5.onnx"))
            val recFile = ensureAssetFile(app, ASSET_REC, File(modelDir, "rec_v5.onnx"))
            val dictLines = app.assets.open(ASSET_DICT).bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readLines()
            }
            // CTC 输出 18385 类：0 = blank，1..18383 = dict，18384 = 空格
            val fullVocab = ArrayList<String>(dictLines.size + 2)
            fullVocab.add("")
            fullVocab.addAll(dictLines)
            fullVocab.add(" ")

            val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
            val threads = max(1, min(4, Runtime.getRuntime().availableProcessors() / 2))
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            }
            val det = ortEnv.createSession(detFile.absolutePath, opts)
            val rec = ortEnv.createSession(recFile.absolutePath, opts)
            opts.close()
            detSession = det
            recSession = rec
            vocab = fullVocab
            initialized = true
        }
    }

    private fun ensureAssetFile(context: Context, assetPath: String, target: File): File {
        val expectedLen = context.assets.openFd(assetPath).use { it.length }
        if (target.isFile && target.length() == expectedLen) return target
        val tmp = File(target.parentFile, target.name + ".tmp")
        context.assets.open(assetPath).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    fun recognize(context: Context, bitmap: Bitmap): List<OcrLine> {
        ensureLoaded(context)
        return synchronized(lock) {
            val ortEnv = env ?: error("ONNX Runtime 未初始化")
            val det = detSession ?: error("检测模型未加载")
            val rec = recSession ?: error("识别模型未加载")
            val currentVocab = vocab
            val boxes = detectBoxes(ortEnv, det, bitmap)
            if (boxes.isEmpty()) return@synchronized emptyList()
            val results = ArrayList<OcrLine>(boxes.size)
            for (box in boxes) {
                val cw = box.right - box.left
                val ch = box.bottom - box.top
                if (cw < 2 || ch < 2) continue
                val crop = Bitmap.createBitmap(bitmap, box.left, box.top, cw, ch)
                try {
                    val decoded = recognizeCrop(ortEnv, rec, crop, currentVocab) ?: continue
                    results.add(OcrLine(decoded.first, decoded.second, box.left, box.top, box.right, box.bottom))
                } finally {
                    if (crop !== bitmap && !crop.isRecycled) crop.recycle()
                }
            }
            results
        }
    }

    private fun detectBoxes(env: OrtEnvironment, session: OrtSession, bitmap: Bitmap): List<TextBox> {
        val origW = bitmap.width
        val origH = bitmap.height
        val maxSide = max(origW, origH).coerceAtLeast(1)
        val ratio = min(1f, DET_LIMIT_SIDE.toFloat() / maxSide.toFloat())
        val nw = max(32, ((origW * ratio) / 32f).roundToInt() * 32)
        val nh = max(32, ((origH * ratio) / 32f).roundToInt() * 32)
        val scaled = if (nw == origW && nh == origH) bitmap else Bitmap.createScaledBitmap(bitmap, nw, nh, true)
        try {
            val pixels = IntArray(nw * nh)
            scaled.getPixels(pixels, 0, nw, 0, 0, nw, nh)
            val planeSize = nw * nh
            val input = FloatArray(planeSize * 3)
            for (i in 0 until planeSize) {
                val px = pixels[i]
                val r = ((px shr 16) and 0xFF) / 255f
                val g = ((px shr 8) and 0xFF) / 255f
                val b = (px and 0xFF) / 255f
                // PaddleOCR 模型使用 BGR 顺序
                input[i] = (b - DET_MEAN[0]) / DET_STD[0]
                input[planeSize + i] = (g - DET_MEAN[1]) / DET_STD[1]
                input[planeSize * 2 + i] = (r - DET_MEAN[2]) / DET_STD[2]
            }
            val shape = longArrayOf(1L, 3L, nh.toLong(), nw.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { tensor ->
                val inputName = session.inputNames.iterator().next()
                session.run(mapOf(inputName to tensor)).use { output ->
                    @Suppress("UNCHECKED_CAST")
                    val outValue = output[0].value
                    val probMap = flattenProbMap(outValue, nh, nw)
                    return extractTextBoxes(probMap, nw, nh, origW, origH)
                }
            }
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun flattenProbMap(value: Any?, mh: Int, mw: Int): FloatArray {
        val batch = value as Array<Array<Array<FloatArray>>>
        val grid = batch[0][0]
        val out = FloatArray(mh * mw)
        for (y in 0 until mh) {
            System.arraycopy(grid[y], 0, out, y * mw, mw)
        }
        return out
    }

    private fun recognizeCrop(
        env: OrtEnvironment,
        session: OrtSession,
        crop: Bitmap,
        vocab: List<String>
    ): Pair<String, Float>? {
        val cw = crop.width
        val ch = crop.height
        val nw = max(REC_MIN_WIDTH, min(REC_MAX_WIDTH, (cw * REC_HEIGHT.toFloat() / ch.toFloat()).roundToInt()))
        val resized = if (cw == nw && ch == REC_HEIGHT) crop else Bitmap.createScaledBitmap(crop, nw, REC_HEIGHT, true)
        try {
            val pixels = IntArray(nw * REC_HEIGHT)
            resized.getPixels(pixels, 0, nw, 0, 0, nw, REC_HEIGHT)
            val planeSize = nw * REC_HEIGHT
            val input = FloatArray(planeSize * 3)
            for (i in 0 until planeSize) {
                val px = pixels[i]
                val r = ((px shr 16) and 0xFF) / 255f
                val g = ((px shr 8) and 0xFF) / 255f
                val b = (px and 0xFF) / 255f
                // PaddleOCR Rec: BGR, (x - 0.5) / 0.5
                input[i] = (b - 0.5f) / 0.5f
                input[planeSize + i] = (g - 0.5f) / 0.5f
                input[planeSize * 2 + i] = (r - 0.5f) / 0.5f
            }
            val shape = longArrayOf(1L, 3L, REC_HEIGHT.toLong(), nw.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { tensor ->
                val inputName = session.inputNames.iterator().next()
                session.run(mapOf(inputName to tensor)).use { output ->
                    @Suppress("UNCHECKED_CAST")
                    val batch = output[0].value as Array<Array<FloatArray>>
                    val steps = batch[0]
                    val t = steps.size
                    if (t == 0) return null
                    val c = steps[0].size
                    return ctcDecode(steps, t, c, vocab, REC_MIN_CONF)
                }
            }
        } finally {
            if (resized !== crop && !resized.isRecycled) resized.recycle()
        }
    }

    /**
     * 纯 Kotlin 4-邻域 BFS DBNet 文本框提取 + 非对称 unclip（横向 1.5、纵向 0.8，防止紧排账单上下串行）。
     */
    internal fun extractTextBoxes(
        probMap: FloatArray,
        mw: Int,
        mh: Int,
        origW: Int,
        origH: Int,
        thresh: Float = DET_THRESH,
        boxThresh: Float = DET_BOX_THRESH,
        unclipX: Float = DET_UNCLIP_X,
        unclipY: Float = DET_UNCLIP_Y
    ): List<TextBox> {
        val total = mw * mh
        if (probMap.size < total || mw <= 0 || mh <= 0 || origW <= 0 || origH <= 0) return emptyList()
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val boxes = ArrayList<TextBox>()
        val scaleX = origW.toFloat() / mw.toFloat()
        val scaleY = origH.toFloat() / mh.toFloat()

        for (y0 in 0 until mh) {
            val rowOff = y0 * mw
            for (x0 in 0 until mw) {
                val start = rowOff + x0
                if (visited[start] || probMap[start] <= thresh) continue
                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = true
                var minX = x0
                var maxX = x0
                var minY = y0
                var maxY = y0
                var sum = probMap[start].toDouble()
                var count = 1

                while (head < tail) {
                    val idx = queue[head++]
                    val y = idx / mw
                    val x = idx - y * mw
                    if (x > 0) {
                        val n = idx - 1
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true; queue[tail++] = n; sum += probMap[n]; count++
                            if (x - 1 < minX) minX = x - 1
                        }
                    }
                    if (x + 1 < mw) {
                        val n = idx + 1
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true; queue[tail++] = n; sum += probMap[n]; count++
                            if (x + 1 > maxX) maxX = x + 1
                        }
                    }
                    if (y > 0) {
                        val n = idx - mw
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true; queue[tail++] = n; sum += probMap[n]; count++
                            if (y - 1 < minY) minY = y - 1
                        }
                    }
                    if (y + 1 < mh) {
                        val n = idx + mw
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true; queue[tail++] = n; sum += probMap[n]; count++
                            if (y + 1 > maxY) maxY = y + 1
                        }
                    }
                }
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < 3 || bh < 3 || count < 6) continue
                if (sum / count < boxThresh) continue

                val areaOverPerim = (bw * bh).toFloat() / (2f * (bw + bh))
                val dx = areaOverPerim * unclipX
                val dy = areaOverPerim * unclipY
                val left = max(0, ((minX - dx) * scaleX).roundToInt())
                val top = max(0, ((minY - dy) * scaleY).roundToInt())
                val right = min(origW, ((maxX + 1 + dx) * scaleX).roundToInt())
                val bottom = min(origH, ((maxY + 1 + dy) * scaleY).roundToInt())
                if (right - left >= 4 && bottom - top >= 4) {
                    boxes.add(TextBox(left, top, right, bottom))
                }
            }
        }
        boxes.sortWith(compareBy({ it.top }, { it.left }))
        return boxes
    }

    /** CTC 贪心解码（跳过 blank=0，折叠连续重复索引，按平均置信度过滤）。 */
    internal fun ctcDecode(
        steps: Array<FloatArray>,
        timeSteps: Int,
        numClasses: Int,
        vocab: List<String>,
        minConf: Float = REC_MIN_CONF
    ): Pair<String, Float>? {
        val sb = StringBuilder()
        var confSum = 0.0
        var charCount = 0
        var prev = -1
        val limit = min(numClasses, vocab.size)
        for (t in 0 until timeSteps) {
            val row = steps[t]
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (c in 0 until numClasses) {
                val v = row[c]
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = c
                }
            }
            if (bestIdx != 0 && bestIdx != prev && bestIdx < limit) {
                sb.append(vocab[bestIdx])
                confSum += bestVal.toDouble()
                charCount++
            }
            prev = bestIdx
        }
        val text = sb.toString().trim()
        if (text.isEmpty() || charCount == 0) return null
        val avgConf = (confSum / charCount).toFloat()
        if (avgConf < minConf) return null
        return text to avgConf
    }
}
