package com.mesh.cast

import com.mesh.ui.DeviceRow
import org.junit.Assert.*
import org.junit.Test

class CastDeviceRowTest {
    @Test fun `TV without Mesh stays available during Cast connection`() {
        val row = DeviceRow("google-cast:tv", "TV", true, false, false, false, "", 0,
            googleCastRouteId = "tv", isTelevision = true)
        assertEquals("Available", row.stateLabel)
        assertEquals("Available", row.copy(isConnecting = true).stateLabel)
        assertEquals("Available", row.copy(isConnectedNow = true).stateLabel)
        assertEquals("Available", row.copy(uuid = "system-cast:tv", systemCastRouteId = "tv",
            googleCastRouteId = null, isConnectedNow = true).stateLabel)
        assertTrue(row.hasCastOption)
        assertFalse(row.isPaired)
        assertFalse(row.supportsCast)
    }
    @Test fun `Mesh state and capabilities remain separate`() {
        val row = DeviceRow("peer", "PC", true, false, false, false, "", 0)
        assertEquals("Available", row.stateLabel)
        assertEquals("Trusted", row.copy(isPaired = true).stateLabel)
        assertEquals("Connected", row.copy(isPaired = true, isConnectedNow = true).stateLabel)
        assertNull(row.googleCastRouteId)
    }

    @Test fun `Mesh cast guidance follows pairing and connection state`() {
        val row = DeviceRow("peer", "PC", true, false, false, false, "", 59330,
            supportsCast = true)
        assertEquals(DeviceRow.MeshCastSetup.PAIR, row.meshCastSetup)
        assertEquals(DeviceRow.MeshCastSetup.CONNECT, row.copy(isPaired = true).meshCastSetup)
        assertEquals(DeviceRow.MeshCastSetup.OFFLINE,
            row.copy(isPaired = true, isOnline = false).meshCastSetup)
        assertNull(row.copy(isPaired = true, isConnectedNow = true).meshCastSetup)
        assertNull(row.copy(uuid = "google-cast:tv", isPaired = false).meshCastSetup)
        assertNull(row.copy(supportsCast = false).meshCastSetup)
    }
}
