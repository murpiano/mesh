package com.mesh.cast

import com.mesh.core.CastProfile
import com.mesh.core.CastQualityTier

/** Fixed 16:9 canvas: portrait capture is pillarboxed rather than stretched by the TV. */
internal object GoogleCastProfile {
    private val dimensions = arrayOf(256 to 144, 640 to 360, 1280 to 720, 1920 to 1080, 2560 to 1440)
    private val bitrates = intArrayOf(500_000, 1_500_000, 4_000_000, 7_000_000, 10_000_000)

    fun forQuality(quality: Int): CastProfile {
        val index = CastQualityTier.index(quality)
        val (width, height) = dimensions[index]
        // A receiver may accept a 60 fps offer and then close the Cast session as soon as
        // video starts. Keep the screen route at the interoperable 30 fps rate; Media Cast
        // can still play a movie at its native frame rate without screen re-encoding.
        return CastProfile(width, height, 30, bitrates[index], 1)
    }
}
