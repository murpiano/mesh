package com.mesh.cast

/** Android's AAC encoder emits raw access units; Cast Streaming expects ADTS per frame. */
internal fun adtsAacFrame(raw: ByteArray): ByteArray {
    val frameLength = raw.size + 7
    require(raw.isNotEmpty() && frameLength <= 0x1fff) { "Invalid AAC access unit length" }
    // AAC-LC, 44.1 kHz (sampling index 4), stereo (channel configuration 2).
    return ByteArray(frameLength).apply {
        this[0] = 0xff.toByte()
        this[1] = 0xf1.toByte() // MPEG-4, no CRC.
        this[2] = 0x50.toByte()
        this[3] = (0x80 or (frameLength ushr 11)).toByte()
        this[4] = (frameLength ushr 3).toByte()
        this[5] = (((frameLength and 7) shl 5) or 0x1f).toByte()
        this[6] = 0xfc.toByte()
        raw.copyInto(this, 7)
    }
}

/** RTP and RTCP use one monotonic capture timeline for both media streams. */
internal class CastRtpTimeline(private val originUs: Long, private val ticksPerSecond: Int) {
    fun frameTimestamp(presentationUs: Long, sendUs: Long): Int {
        // A non-monotonic source timestamp is not comparable with the capture clock.
        val captureUs = if (presentationUs > 0 &&
            kotlin.math.abs(sendUs - presentationUs) < 30_000_000L) presentationUs else sendUs
        return reportTimestamp(captureUs)
    }

    fun reportTimestamp(referenceUs: Long): Int =
        ((referenceUs - originUs) * ticksPerSecond / 1_000_000L).toInt()
}
