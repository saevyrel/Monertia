package com.monertia.app.ui.m5

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.monertia.app.ui.m5.theme.M5Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class M13PressFeedbackShapeTest {

    private val density = Density(density = 2f, fontScale = 1f) // 1dp = 2px

    private fun insideRoundedRect(outline: Outline.Rounded, px: Float, py: Float): Boolean {
        val rr = outline.roundRect
        if (px < rr.left || px > rr.right || py < rr.top || py > rr.bottom) return false
        fun insideCorner(cx: Float, cy: Float, rx: Float, ry: Float): Boolean {
            if (rx <= 0f || ry <= 0f) return true
            val dx = (px - cx) / rx
            val dy = (py - cy) / ry
            return dx * dx + dy * dy <= 1f + 1e-4f
        }
        if (px < rr.left + rr.topLeftCornerRadius.x && py < rr.top + rr.topLeftCornerRadius.y) {
            return insideCorner(rr.left + rr.topLeftCornerRadius.x, rr.top + rr.topLeftCornerRadius.y,
                rr.topLeftCornerRadius.x, rr.topLeftCornerRadius.y)
        }
        if (px > rr.right - rr.topRightCornerRadius.x && py < rr.top + rr.topRightCornerRadius.y) {
            return insideCorner(rr.right - rr.topRightCornerRadius.x, rr.top + rr.topRightCornerRadius.y,
                rr.topRightCornerRadius.x, rr.topRightCornerRadius.y)
        }
        if (px < rr.left + rr.bottomLeftCornerRadius.x && py > rr.bottom - rr.bottomLeftCornerRadius.y) {
            return insideCorner(rr.left + rr.bottomLeftCornerRadius.x, rr.bottom - rr.bottomLeftCornerRadius.y,
                rr.bottomLeftCornerRadius.x, rr.bottomLeftCornerRadius.y)
        }
        if (px > rr.right - rr.bottomRightCornerRadius.x && py > rr.bottom - rr.bottomRightCornerRadius.y) {
            return insideCorner(rr.right - rr.bottomRightCornerRadius.x, rr.bottom - rr.bottomRightCornerRadius.y,
                rr.bottomRightCornerRadius.x, rr.bottomRightCornerRadius.y)
        }
        return true
    }

    @Test
    fun m5ButtonUsesExactFieldCornerRadiusNotFixed12dp() {
        val outline = computePressOutline(M13Style.field, Size(400f, 96f), LayoutDirection.Ltr, density)
        assertTrue(outline is Outline.Rounded)
        val rr = (outline as Outline.Rounded).roundRect
        assertEquals(28f, rr.topLeftCornerRadius.x, 0.01f) // 14.dp * 2 = 28px (not 24px!)
        assertEquals(28f, rr.bottomRightCornerRadius.x, 0.01f)
    }

    @Test
    fun m5IconButtonCircleExcludesSquareCornerOverflow() {
        val outline = computePressOutline(CircleShape, Size(96f, 96f), LayoutDirection.Ltr, density) as Outline.Rounded
        assertEquals(48f, outline.roundRect.topLeftCornerRadius.x, 0.01f)
        // Corner (2, 2) is inside a 12.dp round rect (radius 24px) but MUST be outside CircleShape!
        assertFalse(insideRoundedRect(outline, 2f, 2f))
        assertTrue(insideRoundedRect(outline, 48f, 48f))
    }

    @Test
    fun captureCardUses22dpPaperShapeAndClipsOuterCorners() {
        val outline = computePressOutline(M13Style.paper, Size(320f, 240f), LayoutDirection.Ltr, density) as Outline.Rounded
        assertEquals(44f, outline.roundRect.topLeftCornerRadius.x, 0.01f) // 22.dp * 2 = 44px
        // Corner (6, 6) would be hit by old 12.dp (24px) radius, must be OUTSIDE 22.dp card outline
        assertFalse(insideRoundedRect(outline, 6f, 6f))
        assertTrue(insideRoundedRect(outline, 160f, 120f))
    }

    @Test
    fun asymmetricGroupRowShapeIsPreservedExactly() {
        val shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = 0.dp, bottomStart = 0.dp)
        val outline = computePressOutline(shape, Size(400f, 128f), LayoutDirection.Ltr, density) as Outline.Rounded
        assertEquals(44f, outline.roundRect.topLeftCornerRadius.x, 0.01f)
        assertEquals(0f, outline.roundRect.bottomLeftCornerRadius.x, 0.01f)
        assertFalse(insideRoundedRect(outline, 4f, 4f))
        assertTrue(insideRoundedRect(outline, 4f, 124f))
    }

    @Test
    fun rectangleShapeAndPressScaleRestCleanly() {
        val outline = computePressOutline(RectangleShape, Size(100f, 50f), LayoutDirection.Ltr, density)
        assertTrue(outline is Outline.Rectangle)
        for (target in PressTarget.entries) {
            assertEquals(1f, target.pressScale(M5Motion.FULL, 0f), 0.0001f)
            assertEquals(1f, target.pressScale(M5Motion.SIMPLE, 1f), 0.0001f)
            assertEquals(1f, target.pressScale(M5Motion.STATIC, 1f), 0.0001f)
        }
    }

    @Test
    fun renderedOutlinePixelsNeverBleedOutsideCircleOrRoundedShape() {
        fun render(shape: androidx.compose.ui.graphics.Shape, w: Int, h: Int): Bitmap {
            val outline = computePressOutline(shape, Size(w.toFloat(), h.toFloat()), LayoutDirection.Ltr, density) as Outline.Rounded
            val rr = outline.roundRect
            val path = Path().apply {
                addRoundRect(
                    RectF(rr.left, rr.top, rr.right, rr.bottom),
                    floatArrayOf(
                        rr.topLeftCornerRadius.x, rr.topLeftCornerRadius.y,
                        rr.topRightCornerRadius.x, rr.topRightCornerRadius.y,
                        rr.bottomRightCornerRadius.x, rr.bottomRightCornerRadius.y,
                        rr.bottomLeftCornerRadius.x, rr.bottomLeftCornerRadius.y
                    ),
                    Path.Direction.CW
                )
            }
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.TRANSPARENT)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(128, 0, 0, 0)
                style = Paint.Style.FILL
            }
            canvas.drawPath(path, paint)
            return bitmap
        }

        val circleBmp = render(CircleShape, 96, 96)
        assertEquals(0, Color.alpha(circleBmp.getPixel(1, 1)))
        assertEquals(0, Color.alpha(circleBmp.getPixel(94, 1)))
        assertEquals(0, Color.alpha(circleBmp.getPixel(1, 94)))
        assertEquals(0, Color.alpha(circleBmp.getPixel(94, 94)))
        assertTrue(Color.alpha(circleBmp.getPixel(48, 48)) > 0)

        val cardBmp = render(M13Style.paper, 320, 240)
        assertEquals(0, Color.alpha(cardBmp.getPixel(4, 4)))
        assertEquals(0, Color.alpha(cardBmp.getPixel(315, 235)))
        assertTrue(Color.alpha(cardBmp.getPixel(160, 120)) > 0)
    }

    @Test
    fun allUiCallSitesProvideExplicitShapeAndNeverClipAfterPress() {
        val candidates = listOf(
            File("src/main/java/com/monertia/app/ui/m5"),
            File("app/src/main/java/com/monertia/app/ui/m5")
        )
        val root = candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 ui/m5 源码目录")
        val callPattern = Regex("""\.(m5Pressable|m5Toggleable)\b""")
        val violations = mutableListOf<String>()
        var count = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("import ") || trimmed.startsWith("internal fun Modifier.") || trimmed.startsWith("fun Modifier.")) return@forEachIndexed
                val match = callPattern.find(line) ?: return@forEachIndexed
                count++
                val window = lines.subList(idx, minOf(lines.size, idx + 5)).joinToString("\n")
                if (!window.contains("shape")) {
                    violations.add("missing shape: ${file.name}:${idx + 1}")
                }
                val afterCall = line.substring(match.range.first)
                if (afterCall.contains(".clip(")) {
                    violations.add("clip after press: ${file.name}:${idx + 1}")
                }
            }
        }
        assertTrue("应扫描到全部调用点（当前=$count）", count >= 60)
        assertTrue("发现按压反馈违规：$violations", violations.isEmpty())
    }

    @Test
    fun m13DisclosureWrapsAnimatedVisibilityContentInColumn() {
        val candidates = listOf(
            File("src/main/java/com/monertia/app/ui/m5/M13Forms.kt"),
            File("app/src/main/java/com/monertia/app/ui/m5/M13Forms.kt")
        )
        val file = candidates.firstOrNull { it.isFile } ?: error("找不到 M13Forms.kt")
        val text = file.readText()
        val idx = text.indexOf("internal fun M13Disclosure")
        assertTrue(idx >= 0)
        val endIdx = text.indexOf("internal fun M13PickerRow", idx).let { if (it > idx) it else minOf(text.length, idx + 3200) }
        val slice = text.substring(idx, endIdx)
        val animIdx = slice.indexOf("AnimatedVisibility(")
        assertTrue(animIdx >= 0)
        val body = slice.substring(animIdx)
        val colIdx = body.indexOf("Column(")
        val divIdx = body.indexOf("M5Divider()")
        assertTrue("M13Disclosure 必须在 AnimatedVisibility 内用 Column 包裹内容", colIdx in 1 until divIdx)
    }
}
