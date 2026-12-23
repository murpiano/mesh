package com.mesh.cast

import com.mesh.core.CastProfile
import com.mesh.core.CastQualityTier

/** Fixed 16:9 canvas: portrait capture is pillarboxed rather than stretched by the TV. */
internal object GoogleCastProfile {
    private val dimensions = arrayOf(256 to 144, 640 to 360, 1280 to 720, 1920 to 1080)
    private val bitrates = intArrayOf(500_000, 1_500_000, 4_000_000, 7_000_000)

    fun forQuality(quality: Int): CastProfile {
        val index = CastQualityTier.index(quality)
        val (width, height) = dimensions[index]
        return CastProfile(width, height, 30, bitrates[index], 1)
    }
}
