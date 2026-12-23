package com.mesh.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class CastSettingsTest {
    private fun sample() = CastSettings(
        quality = 73,
        audio = true,
        placement = CastPlacement(CastPlacementMode.WINDOW, "monitor-2", 10, 20, 1280, 720),
        monitors = listOf(
            CastMonitor("monitor-1", "Dell U2720Q", 3840, 2160, true),
            CastMonitor("monitor-2", "Laptop", 1920, 1080, false)
        )
    )

    private fun roundTrip(settings: CastSettings): CastSettings {
        val out = ByteArrayOutputStream()
        MeshMessage.write(DataOutputStream(out), CastSettingsUpdate("cast-1", settings))
        val received = MeshMessage.read(DataInputStream(ByteArrayInputStream(out.toByteArray())))
        assertTrue(received is CastSettingsUpdate)
        return (received as CastSettingsUpdate).settings
    }

    @Test
    fun `every field round trips`() {
        val sent = sample()
        val received = roundTrip(sent)

        assertEquals(sent.quality, received.quality)
        assertEquals(sent.audio, received.audio)
        assertEquals(sent.placement, received.placement)
        assertEquals(sent.monitors, received.monitors)
    }

    @Test
    fun `receiver relative window sizes survive transport and use the receiver screen`() {
        for ((preset, expected) in listOf(
            CastWindowSize.HALF to (960 to 1080),
            CastWindowSize.QUARTER to (960 to 540)
        )) {
            val sent = sample().copy(placement = sample().placement.copy(
                x = 0, y = 0, width = preset, height = preset))
            val received = roundTrip(sent)
            assertEquals(sent.placement, received.placement)
            assertEquals(expected, CastWindowSize.resolve(received.placement,
                1920, 1080, 960, 540))
        }
    }

    @Test
    fun `in app placement survives transport in the existing window mode`() {
        val placement = sample().placement.copy(mode = CastPlacementMode.WINDOW,
            width = CastWindowSize.IN_APP, height = CastWindowSize.IN_APP)
        val received = roundTrip(sample().copy(placement = placement))
        assertEquals(placement, received.placement)
        assertEquals(CastPlacementMode.WINDOW, received.placement.mode)
    }

    @Test
    fun `ordinary window fills screen and quarter stays in upper left`() {
        val full = sample().placement.copy(x = 0, y = 0, width = 0, height = 0)
        assertEquals(1920 to 1080, CastWindowSize.resolve(full, 1920, 1080, 960, 540))
        val quarter = full.copy(width = CastWindowSize.QUARTER, height = CastWindowSize.QUARTER)
        assertEquals(0 to 0, quarter.x to quarter.y)
        assertEquals(960 to 540, CastWindowSize.resolve(quarter, 1920, 1080, 960, 540))
    }

    @Test
    fun `quality is clamped on read`() {
        assertEquals(0, roundTrip(sample().copy(quality = -5)).quality)
        assertEquals(100, roundTrip(sample().copy(quality = 250)).quality)
        assertEquals(50, roundTrip(sample().copy(quality = 50)).quality)
    }

    @Test
    fun `monitor list longer than the cap is rejected`() {
        val monitors = (0..CastSettings.MAX_MONITORS).map {
            CastMonitor("monitor-$it", "Screen $it", 1920, 1080, it == 0)
        }

        assertThrows(IllegalArgumentException::class.java) {
            MeshMessage.write(
                DataOutputStream(ByteArrayOutputStream()),
                CastSettingsUpdate("cast-1", sample().copy(monitors = monitors))
            )
        }
    }
}
