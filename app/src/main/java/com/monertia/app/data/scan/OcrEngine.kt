package com.monertia.app.data.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** OCR 失败原因（脱敏；不携带原文/异常堆栈）。 */
enum class ScanOcrError { READ_FAILED, DECODE_FAILED, NO_TEXT, ENGINE_UNAVAILABLE, TOO_LARGE, UNKNOWN }

/** OCR 引擎返回：成功时只带结构化合并结果与计数，不携带原始 OCR 文本/原图。 */
sealed interface ScanOcrOutcome {
    data class Success(
        val merged: ScanMergeResult,
        val route: ScreenshotRoute,
        val imageCount: Int,
        val pagesWithText: Int,
        val emptyImageCount: Int,
        val failedImageCount: Int,
        val warnings: List<String> = emptyList(),
        val batchPlan: ScanBatchPlan? = null
    ) : ScanOcrOutcome

    data class Failure(
        val error: ScanOcrError,
        val message: String
    ) : ScanOcrOutcome
}

/** A mixed batch is intentionally rejected because one review/import draft can represent one bill type. */
internal fun ScanOcrOutcome.Success.mixedBatchMessage(): String =
    "本次识别完成：已读取 ${pagesWithText}/${imageCount} 张图片，但选择内容包含不同账单类型，不能放进同一张月表。未导入任何账目，请按同一平台、同一类型重新选择。"

/**
 * M6 本地截图识别引擎：
 *  - 通过 SAF 只读 URI，把图片字节读入内存后**只解码一次**为 Bitmap（按需降采样；长图按重叠窗口分片识别）；
 *  - 使用开源离线 PP-OCRv5 Mobile（Apache-2.0）+ ONNX Runtime Android（MIT），不联网、不上传图片/文本；
 *  - 原始 OCR 文本只在函数内短暂存在，解析为结构化月份/金额/退款计数后即丢弃；
 *    不写日志、不写 DB、不保留原图、不保存原始文本/商户名/订单号；
 *  - 任何失败都返回可操作的中文提示，由 UI 引导手填；手填与识别共用同一预览/验算/撤销流程。
 */
object ScanOcrEngine {

    /** 单张图片读取上限（防止异常大文件耗尽内存）。 */
    private const val MAX_INPUT_BYTES = 48 * 1024 * 1024
    private const val MAX_BITMAP_PIXELS = 24_000_000L
    private const val MAX_BITMAP_SIDE = 12_000

    private const val MSG_ENGINE = "本地文字识别组件不可用，无法识别图片。请改用手填月份与金额；图片不会上传。"
    private const val MSG_NO_TEXT = "没有从图片中识别到文字，请确认选的是清晰的账单截图；也可以改用手填月份与金额。"
    private const val MSG_DECODE = "所选图片无法读取（可能已损坏或格式不受支持），请重新选择；也可以改用手填月份与金额。"
    private const val MSG_READ = "读取图片失败，请重新选择；也可以改用手填月份与金额。"
    private const val MSG_TOO_LARGE = "图片过大，内存不足无法识别。请裁剪后重试，或改用手填月份与金额。"
    private const val MSG_UNKNOWN = "本地识别失败，请重试或改用手填月份与金额。"

    /**
     * 本地识别多张截图并直接合并为结构化草稿。
     * [onProgress] 在后台线程回调（UI 自行切回主线程）；不暴露任何原始文本。
     */
    suspend fun analyzeUris(
        context: Context,
        uris: List<Uri>,
        options: ScanParseOptions = ScanParseOptions(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): ScanOcrOutcome {
        if (uris.isEmpty()) {
            return ScanOcrOutcome.Failure(ScanOcrError.NO_TEXT, "未选择图片，请先选择账单截图或改用手填月份与金额。")
        }
        return try {
            withContext(Dispatchers.IO) {
                val pages = mutableListOf<String>()
                val routes = mutableListOf<ScreenshotRoute>()
                val batchPages = mutableListOf<ScanBatchPage>()
                var longImage: ScanMergeResult? = null
                var recovered: ScanMergeResult? = null
                var blankImages = 0
                var failedImages = 0
                var processed = 0
                for (uri in uris) {
                    val bytes = readBytesLimited(context, uri)
                    if (bytes == null) {
                        failedImages++
                        processed++
                        onProgress(processed, uris.size)
                        continue
                    }
                    val bitmap = decodeForOcr(bytes)
                    if (bitmap == null) {
                        failedImages++
                        processed++
                        onProgress(processed, uris.size)
                        continue
                    }
                    try {
                        var lines = recognizeBitmapLines(context, bitmap)
                        // 明细可能有同名同额的不同交易。按行中心分配重叠区，避免重叠分片产生重复行。
                        if (ScanTiling.windows(bitmap.height).size > 1 &&
                            (routes.firstOrNull()?.kind == ScreenshotKind.DETAIL ||
                            ScanPageRouter.classify(lines.joinToString("\n")).kind == ScreenshotKind.DETAIL)) {
                            lines = recognizeBitmapLines(context, bitmap, ReadMode.DETAIL)
                        }
                        if (lines.isEmpty()) blankImages++ else pages.add(lines.joinToString("\n"))
                        if (lines.isNotEmpty()) {
                            val pageText = pages.last()
                            val pageRoute = ScanPageRouter.classify(
                                pageText,
                                if (uris.size == 1) scanDigest(bytes) else ""
                            )
                            routes += pageRoute
                            val pageSchedule = if (pageRoute.kind == ScreenshotKind.SCHEDULE ||
                                pageRoute.kind == ScreenshotKind.SUMMARY
                            ) runCatching {
                                ScheduleMerger.mergeTexts(listOf(pageText), options)
                            }.getOrNull() else null
                            batchPages += ScanBatchPage(
                                pageIndex = batchPages.size,
                                route = pageRoute,
                                schedule = pageSchedule
                            )
                        }
                        if (uris.size == 1 && routes.singleOrNull()?.kind == ScreenshotKind.SCHEDULE && bitmap.height > ScanTiling.DEFAULT_TILE_HEIGHT) {
                            val first = ScheduleMerger.mergeTexts(pages, options)
                            longImage = first
                            if (first.parsedTotalCents != null && first.conflicts.isEmpty() &&
                                (first.singleGap() != null || first.monthSumCents > first.parsedTotalCents!!)) {
                                // 先错位放大。仍缺月时单独强化浅灰小字，分轮验算，避免把两轮结果相加。
                                for (mode in listOf(ReadMode.ENLARGE, ReadMode.CONTRAST)) {
                                    if (mode == ReadMode.CONTRAST && first.singleGap() == null) break
                                    recovered = try {
                                        val text = recognizeBitmapLines(context, bitmap, mode).joinToString("\n")
                                        val retry = ScheduleMerger.mergeTexts(listOf(text), options)
                                        first.recoverGap(retry) ?: first.offerAlternateTotal(retry)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
                                    if (recovered != null) break
                                }
                            }
                        }
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                    processed++
                    onProgress(processed, uris.size)
                }

                if (pages.isEmpty()) {
                    val err = when {
                        failedImages == uris.size -> ScanOcrError.DECODE_FAILED
                        blankImages > 0 -> ScanOcrError.NO_TEXT
                        else -> ScanOcrError.NO_TEXT
                    }
                    val msg = when (err) {
                        ScanOcrError.DECODE_FAILED -> MSG_DECODE
                        else -> MSG_NO_TEXT
                    }
                    return@withContext ScanOcrOutcome.Failure(err, msg)
                }

                val route = if (uris.size != pages.size)
                    ScreenshotRoute(ScreenshotKind.UNKNOWN, "", warning = "部分图片未读到内容。请移除空白或损坏的图片后重新选择。")
                else ScanPageRouter.routePages(routes,pages)
                val first = if (route.kind == ScreenshotKind.SCHEDULE)
                    longImage ?: ScheduleMerger.mergeTexts(pages, options) else ScanMergeResult.EMPTY
                val merged = (recovered ?: first).copy(productHint = route.hint)
                val warnings = buildList {
                    if (recovered?.totalConflict == true) add("重读发现不同的总额，请对照原账单选择。")
                    else if (recovered != null) add("已重读并补齐${monthLabel(first.singleGap()!!)}，请核对该月金额。")
                    if (failedImages > 0) add("有 $failedImages 张图片无法读取，已忽略")
                    if (blankImages > 0) add("有 $blankImages 张图片未识别到文字，已忽略")
                    if (merged.months.isEmpty() && merged.totalCandidates.isEmpty()) {
                        add("未识别到账单月份或金额；可重新选择更清晰的截图，或改用手填月份与金额。")
                    }
                }
                val batchPlan = ScanBatchPlanner.plan(
                    pages = batchPages,
                    imageCount = uris.size,
                    pagesWithText = pages.size,
                    emptyImageCount = blankImages,
                    failedImageCount = failedImages
                )
                ScanOcrOutcome.Success(
                    merged = merged, route = route,
                    imageCount = uris.size,
                    pagesWithText = pages.size,
                    emptyImageCount = blankImages,
                    failedImageCount = failedImages,
                    warnings = warnings + batchPlan.warnings,
                    batchPlan = batchPlan
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: OutOfMemoryError) {
            ScanOcrOutcome.Failure(ScanOcrError.TOO_LARGE, MSG_TOO_LARGE)
        } catch (e: LinkageError) {
            ScanOcrOutcome.Failure(ScanOcrError.ENGINE_UNAVAILABLE, MSG_ENGINE)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("onnx", ignoreCase = true) || msg.contains("model", ignoreCase = true) && msg.contains("not", ignoreCase = true)) {
                ScanOcrOutcome.Failure(ScanOcrError.ENGINE_UNAVAILABLE, MSG_ENGINE)
            } else {
                ScanOcrOutcome.Failure(ScanOcrError.UNKNOWN, MSG_UNKNOWN)
            }
        }
    }

    // ------------------------------------------------------------------ 解码（只解码一次 Bitmap）

    private fun readBytesLimited(context: Context, uri: Uri): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.use { input -> readLimited(input, MAX_INPUT_BYTES) }
    } catch (e: SecurityException) {
        null
    } catch (e: Exception) {
        null
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 只解码一次 Bitmap：先用 inJustDecodeBounds 读头部尺寸，再按需降采样解码。 */
    private fun decodeForOcr(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } catch (e: OutOfMemoryError) {
            return null
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (sample < 8) {
            val sw = w / sample
            val sh = h / sample
            if (sw <= 1600 && sh <= MAX_BITMAP_SIDE && sw.toLong() * sh.toLong() <= MAX_BITMAP_PIXELS) break
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    // ------------------------------------------------------------------ 开源 PP-OCRv5 Mobile（ONNX Runtime，本地离线）

    private enum class ReadMode { NORMAL, DETAIL, ENLARGE, CONTRAST }

    private fun enhanceLightText(chunk: Bitmap): Bitmap {
        // 白底灰字拉开亮度差，限制单片内存，避免整张长图再分配一份。
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                2f,0f,0f,0f,-255f,
                0f,2f,0f,0f,-255f,
                0f,0f,2f,0f,-255f,
                0f,0f,0f,1f,0f
            )))
        }
        return Bitmap.createBitmap(chunk.width, chunk.height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(chunk, 0f, 0f, paint)
        }
    }

    private fun recognizeBitmapLines(context: Context, bitmap: Bitmap, mode: ReadMode = ReadMode.NORMAL): List<String> {
        val windows = when (mode) {
            ReadMode.NORMAL, ReadMode.DETAIL -> ScanTiling.windows(bitmap.height)
            ReadMode.ENLARGE -> ScanTiling.windows(bitmap.height, 1680, 320)
            ReadMode.CONTRAST -> ScanTiling.windows(bitmap.height, 2000, 400)
        }
        val lines = mutableListOf<String>()
        for (window in windows) {
            val chunk = if (windows.size == 1) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, window.start, bitmap.width, window.height)
            }
            try {
                val input = when (mode) {
                    ReadMode.NORMAL, ReadMode.DETAIL -> chunk
                    ReadMode.ENLARGE -> Bitmap.createScaledBitmap(chunk, chunk.width * 5 / 3, chunk.height * 5 / 3, true)
                    ReadMode.CONTRAST -> enhanceLightText(chunk)
                }
                val text = try {
                    val startBand = if (mode == ReadMode.DETAIL && window.start > 0) ScanTiling.DEFAULT_OVERLAP / 2 else 0
                    val endBand = if (mode == ReadMode.DETAIL && window.endExclusive < bitmap.height)
                        window.height - ScanTiling.DEFAULT_OVERLAP / 2 else Int.MAX_VALUE
                    val scale = if (mode == ReadMode.ENLARGE) 5f / 3f else 1f
                    val ocrItems = PaddleOnnxOcr.recognize(context, input)
                    val items = ocrItems.map {
                        OcrRowItem(
                            text = it.text,
                            top = (it.top / scale).toInt(),
                            bottom = (it.bottom / scale).toInt(),
                            left = (it.left / scale).toInt()
                        )
                    }
                    groupRowsByGeometry(items.filter { (it.top + it.bottom) / 2 in startBand until endBand })
                        .joinToString("\n")
                } finally {
                    if (input !== chunk && !input.isRecycled) input.recycle()
                }
                if (text.isNotBlank()) {
                    lines.addAll(text.split('\n').map { it.trim() }.filter { it.isNotEmpty() })
                }
            } finally {
                if (chunk !== bitmap && !chunk.isRecycled) chunk.recycle()
            }
        }
        return lines
    }

    private data class OcrRowItem(val text: String, val top: Int, val bottom: Int, val left: Int)

    /**
     * 按几何位置把同一水平基线的文字行拼成“行”：截图里“日期在左、金额在右”的表格列
     * 可能被 OCR 拆成不同框；按 boundingBox 的纵向中心聚成一行、行内按 x 排序，
     * 再交给解析层。这样即使 OCR 按列输出，也能还原成 “2027年1月22日 ¥100.00”。
     */
    private fun groupRowsByGeometry(items: List<OcrRowItem>): List<String> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedWith(compareBy({ (it.top + it.bottom) / 2 }, { it.left }))
        val rows = mutableListOf<MutableList<OcrRowItem>>()
        for (item in sorted) {
            val cy = (item.top + item.bottom) / 2
            val h = (item.bottom - item.top).coerceAtLeast(1)
            val current = rows.lastOrNull()
            if (current != null) {
                val ref = current.first()
                val refCy = (ref.top + ref.bottom) / 2
                val refH = (ref.bottom - ref.top).coerceAtLeast(1)
                val tol = maxOf(refH, h) * 3 / 5
                if (kotlin.math.abs(cy - refCy) <= tol) {
                    current.add(item)
                    continue
                }
            }
            rows.add(mutableListOf(item))
        }
        return rows.map { row ->
            row.sortedBy { it.left }.joinToString(" ") { it.text }.trim()
        }.filter { it.isNotEmpty() }
    }
}
