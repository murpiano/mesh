package com.mesh.core

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CastCodecConfigTest {
    private fun config(columns: Int = 120, rows: Int = 68, cropBottom: Int = 4, profile: Int = 66): ByteArray {
        val bits = StringBuilder()
        fun n(value: Int, size: Int) { bits.append(value.toString(2).padStart(size, '0')) }
        fun ue(value: Int) { val binary = (value + 1).toString(2); bits.append("0".repeat(binary.length - 1)); bits.append(binary) }
        n(profile, 8); n(0, 8); n(40, 8); ue(0)
        if (profile == 100) { ue(1); ue(0); ue(0); n(0, 1); n(0, 1) }
        ue(0); ue(0); ue(0); ue(1); n(0, 1)
        ue(columns - 1); ue(rows - 1); n(1, 1); n(1, 1)
        n(1, 1); ue(0); ue(0); ue(0); ue(cropBottom); n(0, 1); n(1, 1)
        while (bits.length % 8 != 0) bits.append('0')
        val raw = bits.chunked(8).map { it.toInt(2).toByte() }
        val escaped = ArrayList<Byte>(); var zeros = 0
        for (byte in raw) {
            if (zeros >= 2 && (byte.toInt() and 255) <= 3) { escaped.add(3); zeros = 0 }
            escaped.add(byte); zeros = if (byte == 0.toByte()) zeros + 1 else 0
        }
        return byteArrayOf(0,0,0,1,0x67) + escaped.toByteArray() + byteArrayOf(0,0,1,0x68,0xCE.toByte(),6,0xE2.toByte())
    }

    @Test fun `baseline and high profile dimensions include cropping`() {
        for (profile in listOf(66, 100)) {
            val c = CastCodecConfig.video(config(profile = profile))
            assertEquals(1920, c.width); assertEquals(1080, c.height)
            assertArrayEquals(byteArrayOf(0,0,0,1), c.sps.take(4).toByteArray())
        }
        val portrait = CastCodecConfig.video(config(68, 120, 0))
        assertEquals(1088, portrait.width); assertEquals(1920, portrait.height)
    }

    @Test fun `malformed and excessive video configurations fail before decoding`() {
        for (data in listOf(byteArrayOf(), ByteArray(65537), byteArrayOf(0,0,1,0x67,0,0,1,0x68), config(1000), config(cropBottom = 10000)))
            assertThrows(IOException::class.java) { CastCodecConfig.video(data) }
        val full = config()
        for (length in 0 until full.size - 4)
            assertThrows(IOException::class.java) { CastCodecConfig.video(full.copyOf(length)) }
    }

    @Test fun `AAC LC sample rate and channel configuration are bounded`() {
        assertEquals(CastCodecConfig.Audio(48000, 2), CastCodecConfig.audio(byteArrayOf(0x11, 0x90.toByte())))
        assertEquals(CastCodecConfig.Audio(44100, 1), CastCodecConfig.audio(byteArrayOf(0x12, 0x08)))
        for (data in listOf(byteArrayOf(), byteArrayOf(0x11), byteArrayOf(0x09,0x90.toByte()), byteArrayOf(0x11,0xF8.toByte()), ByteArray(65)))
            assertThrows(IOException::class.java) { CastCodecConfig.audio(data) }
    }
}
