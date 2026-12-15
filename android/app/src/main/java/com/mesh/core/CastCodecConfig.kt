package com.mesh.core

import java.io.IOException

/** Bounded parsing before passing peer-controlled configuration to a hardware decoder. */
object CastCodecConfig {
    data class Video(val width: Int, val height: Int, val sps: ByteArray, val pps: ByteArray)
    data class Audio(val sampleRate: Int, val channels: Int)

    fun video(data: ByteArray): Video {
        if (data.size !in 8..65536) throw IOException("Invalid H.264 configuration size.")
        val starts = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i + 3 <= data.size) {
            val n = when {
                i + 4 <= data.size && data[i] == 0.toByte() && data[i+1] == 0.toByte() && data[i+2] == 0.toByte() && data[i+3] == 1.toByte() -> 4
                data[i] == 0.toByte() && data[i+1] == 0.toByte() && data[i+2] == 1.toByte() -> 3
                else -> 0
            }
            if (n > 0) { starts.add(i to n); i += n } else i++
        }
        fun nal(type: Int): ByteArray {
            val index = starts.indexOfFirst { (p, n) -> p + n < data.size && (data[p+n].toInt() and 31) == type }
            if (index < 0) throw IOException("Missing H.264 configuration.")
            val (p, n) = starts[index]
            val end = starts.getOrNull(index + 1)?.first ?: data.size
            return data.copyOfRange(p+n, end)
        }
        val sps = nal(7); val pps = nal(8)
        val raw = ArrayList<Byte>()
        var zeros = 0
        for (byte in sps.drop(1)) {
            if (zeros >= 2 && byte == 3.toByte()) { zeros = 0; continue }
            raw.add(byte); zeros = if (byte == 0.toByte()) zeros + 1 else 0
        }
        val b = Bits(raw.toByteArray())
        val profile = b.read(8); b.read(16); b.ue()
        var chroma = 1
        var separate = 0
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = b.ue()
            if (chroma !in 0..3) throw IOException("Invalid H.264 chroma format.")
            if (chroma == 3) separate = b.read(1)
            b.ue(); b.ue(); b.read(1)
            if (b.read(1) == 1) repeat(if (chroma == 3) 12 else 8) { list ->
                if (b.read(1) == 1) {
                    var last = 8; var next = 8
                    repeat(if (list < 6) 16 else 64) {
                        if (next != 0) next = (last + b.se() + 256) and 255
                        if (next != 0) last = next
                    }
                }
            }
        }
        b.ue()
        when (b.ue()) {
            0 -> b.ue()
            1 -> { b.read(1); b.se(); b.se(); val count = b.ue(); if (count > 256) throw IOException("Invalid H.264 cycle."); repeat(count) { b.se() } }
            2 -> Unit
            else -> throw IOException("Invalid H.264 picture order.")
        }
        b.ue(); b.read(1)
        val columns = b.ue().toLong() + 1; val rows = b.ue().toLong() + 1
        val frame = b.read(1)
        if (frame == 0) b.read(1)
        b.read(1)
        var left = 0; var right = 0; var top = 0; var bottom = 0
        if (b.read(1) == 1) { left = b.ue(); right = b.ue(); top = b.ue(); bottom = b.ue() }
        val chromaArray = if (separate == 1) 0 else chroma
        val cropX = if (chromaArray == 1 || chromaArray == 2) 2 else 1
        val cropY = (if (chromaArray == 1) 2 else 1) * (2 - frame)
        val width = columns * 16 - (left.toLong() + right) * cropX
        val height = rows * 16 * (2-frame) - (top.toLong() + bottom) * cropY
        if (width !in 1..8192 || height !in 1..8192 || width * height > 33_554_432)
            throw IOException("Unsupported cast dimensions.")
        val prefix = byteArrayOf(0, 0, 0, 1)
        return Video(width.toInt(), height.toInt(), prefix + sps, prefix + pps)
    }

    fun audio(data: ByteArray): Audio {
        if (data.size !in 2..64) throw IOException("Invalid AAC configuration size.")
        val b = Bits(data)
        if (b.read(5) != 2) throw IOException("Only AAC-LC audio is supported.")
        val index = b.read(4)
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val rate = if (index == 15) b.read(24) else rates.getOrNull(index) ?: throw IOException("Invalid AAC rate.")
        val channels = b.read(4)
        if (rate !in 8000..96000 || channels !in 1..2) throw IOException("Unsupported AAC format.")
        return Audio(rate, channels)
    }

    private class Bits(private val data: ByteArray) {
        private var position = 0
        fun read(count: Int): Int {
            if (count !in 0..30 || position + count > data.size * 8) throw IOException("Truncated codec configuration.")
            var value = 0
            repeat(count) { value = (value shl 1) or ((data[position / 8].toInt() ushr (7 - position % 8)) and 1); position++ }
            return value
        }
        fun ue(): Int {
            var zeros = 0
            while (read(1) == 0) { zeros++; if (zeros > 20) throw IOException("Invalid H.264 integer.") }
            return (1 shl zeros) - 1 + read(zeros)
        }
        fun se(): Int { val n = ue(); return if (n % 2 == 0) -n / 2 else (n+1) / 2 }
    }
}
