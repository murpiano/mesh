package com.mesh.cast

import com.mesh.ui.DeviceRow
import org.junit.Assert.*
import org.junit.Test

class CastDeviceRowTest {
    @Test fun `Google Cast routes do not need pairing to show connection state`() {
        val row = DeviceRow("google-cast:tv", "TV", true, false, false, false, "", 0,
            googleCastRouteId = "tv", isTelevision = true)
        assertEquals("Available", row.stateLabel)
        assertEquals("Connecting", row.copy(isConnecting = true).stateLabel)
        assertEquals("Connected", row.copy(isConnectedNow = true).stateLabel)
        assertTrue(row.copy(isConnecting = true).isSwitchOn)
        assertFalse(row.isPaired)
        assertFalse(row.supportsCast)
    }
    @Test fun `Mesh state and capabilities remain separate`() {
        val row = DeviceRow("peer", "PC", true, false, false, false, "", 0)
        assertEquals("", row.stateLabel)
        assertEquals("Trusted", row.copy(isPaired = true).stateLabel)
        assertNull(row.googleCastRouteId)
    }
}
