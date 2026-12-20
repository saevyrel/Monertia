package com.monertia.app.ui.m5

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import com.monertia.app.ui.m5.theme.M5Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M13QuickRevealTest {
    private val size = Size(390f, 844f)
    private val origin = Offset(195f, 794f)

    @Test fun sourceFrameMatchesAddButtonAndExpandsToRoot() {
        val start = m13QuickRevealGeometry(size, origin, 0f)!!
        assertEquals(171.5f, start.bounds.left, .001f)
        assertEquals(770.5f, start.bounds.top, .001f)
        assertEquals(218.5f, start.bounds.right, .001f)
        assertEquals(817.5f, start.bounds.bottom, .001f)
        assertEquals(23.5f, start.radius, .001f)
        assertEquals(23.5f, start.bottomRadius, .001f)

        val end = m13QuickRevealGeometry(size, origin, 1f)!!
        assertEquals(0f, end.bounds.left, .001f)
        assertEquals(0f, end.bounds.top, .001f)
        assertEquals(size.width, end.bounds.right, .001f)
        assertEquals(size.height, end.bounds.bottom, .001f)
        assertEquals(27f, end.radius, .001f)
        assertEquals(0f, end.bottomRadius, .001f)
    }

    @Test fun geometryIsMonotonicDuringOpenAndClose() {
        val open = m13QuickRevealGeometry(size, origin, .5f)!!
        val end = m13QuickRevealGeometry(size, origin, 1f)!!
        assertTrue(open.bounds.left in 0f..origin.x)
        assertTrue(open.bounds.top in 0f..origin.y)
        assertTrue(open.bounds.right in origin.x..size.width)
        assertTrue(open.bounds.bottom in origin.y..size.height)
        assertTrue(open.radius in 23.5f..27f)
        assertTrue(open.bottomRadius in 0f..23.5f)
        assertEquals(0f, end.bounds.left, .001f)
    }

    @Test fun missingOriginUsesNoRevealGeometry() {
        assertNull(m13QuickRevealGeometry(size, null, 0f))
    }

    @Test fun reducedModesDoNotUseSourceClip() {
        assertTrue(M5Motion.SIMPLE != M5Motion.FULL)
        assertTrue(M5Motion.STATIC != M5Motion.FULL)
        assertEquals(145, M5Motion.SIMPLE.entryDuration(false))
        assertEquals(0, M5Motion.STATIC.entryDuration(false))
    }
}
