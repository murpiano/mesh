package com.mesh.core

import kotlin.math.abs
import kotlin.math.roundToInt

/** Five resolution ceilings carried by the existing 0..100 quality field. Keep in sync with
 * Mesh.Core.CastQualityTier; older paired builds still understand the packet. */
object CastQualityTier {
    val values = intArrayOf(0, 25, 50, 75, 100)
    val labels = arrayOf("144p", "360p", "720p", "1080p", "1440p")
    private val bounds = arrayOf(256 to 144, 640 to 360, 1280 to 720, 1920 to 1080, 2560 to 1440)

    fun index(quality: Int): Int = values.indices.minBy { abs(values[it] - quality) }

    fun fit(sourceWidth: Int, sourceHeight: Int, quality: Int): Pair<Int, Int> {
        val shortSide = bounds[index(quality)].second
        val sourceShort = minOf(sourceWidth, sourceHeight)
        if (sourceShort <= 0) return 2 to 2
        val scale = minOf(1.0, shortSide.toDouble() / sourceShort)
        fun even(value: Int) = maxOf(2, (value * scale).roundToInt() and -2)
        return even(sourceWidth) to even(sourceHeight)
    }
}
