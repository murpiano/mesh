package com.mesh.core

/** Encoder settings for one resolution preset. */
data class CastProfile(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val bitrate: Int,
    val keyframeIntervalSeconds: Int
)

/**
 * One of the five user-visible resolution tiers turned into encoder settings.
 */
object CastQuality {
    /** Bound network load while allowing detailed phone screens and motion on a local LAN. */
    const val MAX_BITRATE = 32_000_000

    /** Below this even a still page looks mushy after a scene change. */
    const val MIN_BITRATE = 1_000_000

    private const val FRAME_RATE = 60
    private const val BITS_PER_PIXEL = 0.14

    fun profileFor(quality: Int, screenWidth: Int, screenHeight: Int): CastProfile {
        val (width, height) = CastQualityTier.fit(screenWidth, screenHeight, quality)
        val bitrate = (width.toLong() * height * FRAME_RATE * BITS_PER_PIXEL).toLong()
            .coerceIn(MIN_BITRATE.toLong(), MAX_BITRATE.toLong()).toInt()

        // The receiver can discard a stale GOP and recover within one second at any quality.
        val keyframeIntervalSeconds = 1

        return CastProfile(width, height, FRAME_RATE, bitrate, keyframeIntervalSeconds)
    }
}
