package com.mesh.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CastAacFramesTest {
    @Test
    fun `raw AAC is wrapped for the Cast receiver`() {
        val raw = byteArrayOf(1, 2, 3)
        val framed = adtsAacFrame(raw)

        assertArrayEquals(byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50, 0x80.toByte(),
            1, 0x5f, 0xfc.toByte(), 1, 2, 3), framed)
        assertArrayEquals(raw, framed.copyOfRange(7, framed.size))
    }

    @Test
    fun `ADTS length field matches the complete access unit`() {
        val framed = adtsAacFrame(ByteArray(1024))
        val length = ((framed[3].toInt() and 3) shl 11) or
            ((framed[4].toInt() and 255) shl 3) or ((framed[5].toInt() and 0xe0) ushr 5)

        assertEquals(1031, length)
        assertThrows(IllegalArgumentException::class.java) { adtsAacFrame(ByteArray(0)) }
    }

    @Test
    fun `audio and video share capture time despite different send delays`() {
        val audio = CastRtpTimeline(1_000_000, 44_100)
        val video = CastRtpTimeline(1_000_000, 90_000)

        assertEquals(4_410, audio.frameTimestamp(1_100_000, 1_300_000))
        assertEquals(9_000, video.frameTimestamp(1_100_000, 1_150_000))
        assertEquals(13_230, audio.reportTimestamp(1_300_000))
        assertEquals(27_000, video.reportTimestamp(1_300_000))
        assertEquals(13_230, audio.frameTimestamp(0, 1_300_000)) // Unknown timebase.
    }
}
