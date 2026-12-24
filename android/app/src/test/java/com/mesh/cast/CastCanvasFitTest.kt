package com.mesh.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CastCanvasFitTest {
    @Test
    fun `landscape image retains both edges inside TV safe area`() {
        val (x, y) = CastCanvasFit.insideSafeArea(1280, 720, 2670, 1200)

        assertEquals(0.96f, x, 0.001f)
        assertTrue(y < x)
    }

    @Test
    fun `portrait image keeps its proportions with top and bottom margins`() {
        val (x, y) = CastCanvasFit.insideSafeArea(1280, 720, 1200, 2670)

        assertEquals(0.96f, y, 0.001f)
        assertTrue(x < y)
    }
}
