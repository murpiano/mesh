package com.mesh.core

import org.junit.Assert.*
import org.junit.Test

class CastOrientationOverrideTest {
    @Test fun `repeated video size updates preserve original orientation`() {
        val orientation = CastOrientationOverride()
        assertEquals(0, orientation.apply(-1, 0))
        assertEquals(0, orientation.apply(0, 0))
        assertEquals(1, orientation.apply(0, 1))
        assertEquals(-1, orientation.release())
        assertNull(orientation.release())
    }
    @Test fun `new viewer borrows new baseline after release`() {
        val orientation = CastOrientationOverride()
        orientation.apply(-1, 0)
        orientation.release()
        orientation.apply(1, 0)
        assertEquals(1, orientation.release())
    }
    @Test fun `unchanged orientation needs no restoration`() {
        val orientation = CastOrientationOverride()
        orientation.apply(0, 0)
        assertNull(orientation.release())
    }
}
