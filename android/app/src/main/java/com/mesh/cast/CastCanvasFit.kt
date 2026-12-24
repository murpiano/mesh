package com.mesh.cast

import kotlin.math.min

/** Fit the complete captured display inside the TV's overscan-safe part of the frame. */
internal object CastCanvasFit {
    private const val EDGE_MARGIN = 0.02f

    fun insideSafeArea(frameW: Int, frameH: Int, contentW: Int, contentH: Int): Pair<Float, Float> {
        require(frameW > 0 && frameH > 0 && contentW > 0 && contentH > 0)
        val usable = 1f - 2f * EDGE_MARGIN
        val scale = min(frameW * usable / contentW, frameH * usable / contentH)
        return contentW * scale / frameW to contentH * scale / frameH
    }
}
