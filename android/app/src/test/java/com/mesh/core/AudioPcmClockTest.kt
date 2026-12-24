package com.mesh.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioPcmClockTest {
    @Test
    fun `presentation time follows samples rather than processing delays`() {
        val clock = AudioPcmClock(44_100, 4)

        assertEquals(0, clock.advance(4096))
        assertEquals(23_219, clock.advance(4096))
        assertEquals(46_439, clock.advance(2048))
    }

    @Test
    fun `partial stereo samples cannot advance the clock`() {
        val clock = AudioPcmClock(44_100, 4)
        assertThrows(IllegalArgumentException::class.java) { clock.advance(3) }
        assertEquals(0, clock.advance(4096))
    }

    @Test
    fun `audio capture uses recorder frame position when available`() {
        assertEquals(2_000_000, audioCaptureStartUs(44_100, 1024, 2_030_000,
            882, 2_020_000))
        assertEquals(2_006_781, audioCaptureStartUs(44_100, 1024, 2_030_000,
            null, null))
    }
}
