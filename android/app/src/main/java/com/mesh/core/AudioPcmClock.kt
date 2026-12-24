package com.mesh.core

/** Encoder presentation time follows captured PCM samples, not scheduler wakeups. */
internal class AudioPcmClock(private val sampleRate: Int, private val frameBytes: Int) {
    private var frames = 0L

    fun advance(bytes: Int): Long {
        require(bytes >= 0 && bytes % frameBytes == 0)
        val timestampUs = frames * 1_000_000L / sampleRate
        frames += bytes / frameBytes
        return timestampUs
    }
}

/** Map AudioRecord's frame position onto the same monotonic clock as screen frames. */
internal fun audioCaptureStartUs(sampleRate: Int, framesRead: Long, readEndUs: Long,
                                 timestampFrame: Long?, timestampUs: Long?): Long {
    val valid = timestampFrame != null && timestampUs != null && timestampFrame >= 0 &&
        kotlin.math.abs(readEndUs - timestampUs) < 2_000_000L
    return if (valid) timestampUs!! - timestampFrame!! * 1_000_000L / sampleRate
    else readEndUs - framesRead * 1_000_000L / sampleRate
}
