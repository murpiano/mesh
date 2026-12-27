package com.mesh.cast

import com.mesh.ui.DeviceRow
import org.junit.Assert.*
import org.junit.Test

class CastDeviceRowTest {
    @Test fun `cached trusted row follows live session and clears stale connection`() {
        val row = DeviceRow("phone", "Phone", false, true, false, false, "", 0)
        val connected = row.withMeshSession("phone", "phone")
        assertEquals("Connected", connected.stateLabel)
        assertTrue(connected.isOnline)
        assertFalse(connected.isConnecting)
        assertEquals("Trusted", connected.withMeshSession(null, null).stateLabel)
        assertEquals("Trusted", connected.withMeshSession("other", null).stateLabel)
        assertEquals("Connecting", row.withMeshSession(null, "phone").stateLabel)
    }

    @Test fun `live session reconciliation cannot grant trust or connect Cast only rows`() {
        val row = DeviceRow("phone", "Phone", true, false, false, false, "", 0)
        assertEquals("Available", row.withMeshSession("phone", null).stateLabel)
        val cast = row.copy(uuid = "google-cast:tv", isConnecting = true)
        assertEquals(cast, cast.withMeshSession(null, null))
    }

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
