package com.mesh.core

import kotlin.math.roundToInt

/** What the encoder is set to for one point on the quality scale. */
data class CastProfile(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val bitrate: Int,
    val keyframeIntervalSeconds: Int
)

/**
 * The one control the user has over the picture, turned into encoder settings.
 *
 * 0 favors motion at 60 fps. From the middle of the scale, retain every source pixel;
 * the upper half spends more bits per frame as the frame rate falls towards 30 fps.
 */
object CastQuality {
    /** Bound network load while allowing detailed phone screens and motion on a local LAN. */
    const val MAX_BITRATE = 32_000_000

    /** Below this even a still page looks mushy after a scene change. */
    const val MIN_BITRATE = 1_000_000

    private const val SMOOTH_FRAME_RATE = 60
    private const val SHARP_FRAME_RATE = 30

    /** Keep a lighter 60 fps option, but stop downscaling at the default quality of 50. */
    private const val SMOOTH_LONG_SIDE = 1920

    /** A higher motion budget avoids smearing text and fine detail during scrolling. */
    private const val SMOOTH_BITS_PER_PIXEL = 0.10
    private const val SHARP_BITS_PER_PIXEL = 0.30

    fun profileFor(quality: Int, screenWidth: Int, screenHeight: Int): CastProfile {
        val q = quality.coerceIn(CastSettings.MIN_QUALITY, CastSettings.MAX_QUALITY) / 100.0

        val frameRate = (SMOOTH_FRAME_RATE - (SMOOTH_FRAME_RATE - SHARP_FRAME_RATE) * q).roundToInt()

        val nativeLongSide = maxOf(screenWidth, screenHeight)
        // Never scale up: a screen already smaller than the cap stays as it is at every point on
        // the scale.
        val longSide = if (nativeLongSide <= SMOOTH_LONG_SIDE) nativeLongSide
        else (SMOOTH_LONG_SIDE + (nativeLongSide - SMOOTH_LONG_SIDE) * (q * 2).coerceAtMost(1.0)).roundToInt()
        val scale = longSide.toDouble() / nativeLongSide
        val width = even((screenWidth * scale).roundToInt())
        val height = even((screenHeight * scale).roundToInt())

        val bitsPerPixel = SMOOTH_BITS_PER_PIXEL + (SHARP_BITS_PER_PIXEL - SMOOTH_BITS_PER_PIXEL) * q
        val bitrate = (width.toLong() * height * frameRate * bitsPerPixel).toLong()
            .coerceIn(MIN_BITRATE.toLong(), MAX_BITRATE.toLong()).toInt()

        // The receiver can discard a stale GOP and recover within one second at any quality.
        val keyframeIntervalSeconds = 1

        return CastProfile(width, height, frameRate, bitrate, keyframeIntervalSeconds)
    }

    /** H.264 wants even dimensions; some encoders reject an odd one outright. */
    private fun even(value: Int): Int = if (value % 2 == 0) value else value - 1
}
