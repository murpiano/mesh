package com.mesh.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CastQualityTest {
    private val screenWidth = 1080
    private val screenHeight = 2400

    @Test
    fun `144p caps both screen dimensions and keeps 60 fps`() {
        val profile = CastQuality.profileFor(0, screenWidth, screenHeight)

        assertEquals(60, profile.frameRate)
        assertEquals(144, minOf(profile.width, profile.height))
        assertEquals(320, maxOf(profile.width, profile.height))
        assertEquals(1, profile.keyframeIntervalSeconds)
    }

    @Test
    fun `1080p caps portrait screen at full frame rate`() {
        val profile = CastQuality.profileFor(100, screenWidth, screenHeight)

        assertEquals(60, profile.frameRate)
        assertEquals(screenWidth, profile.width)
        assertEquals(screenHeight, profile.height)
        assertEquals(1, profile.keyframeIntervalSeconds)
    }

    @Test
    fun `four selectable presets use increasing resolution caps`() {
        assertEquals(listOf("144p", "360p", "720p", "1080p"), CastQualityTier.labels.toList())
        assertEquals(listOf(144, 360, 720, 1080), CastQualityTier.values.map {
            minOf(CastQuality.profileFor(it, screenWidth, screenHeight).width,
                CastQuality.profileFor(it, screenWidth, screenHeight).height)
        })
    }

    @Test
    fun `bitrate stays within the cap and the picture stays encodable`() {
        for (quality in 0..100) {
            val profile = CastQuality.profileFor(quality, screenWidth, screenHeight)
            assertTrue("bitrate too high at $quality", profile.bitrate <= CastQuality.MAX_BITRATE)
            assertTrue("bitrate too low at $quality", profile.bitrate >= CastQuality.MIN_BITRATE)
            // H.264 wants even dimensions; an odd one is rejected by some encoders outright.
            assertEquals("odd width at $quality", 0, profile.width % 2)
            assertEquals("odd height at $quality", 0, profile.height % 2)
            assertEquals("slow keyframe recovery at $quality", 1, profile.keyframeIntervalSeconds)
            assertTrue("frame rate below live-video minimum at $quality", profile.frameRate >= 30)
        }
    }

    @Test
    fun `a screen smaller than the cap is never scaled up`() {
        val profile = CastQuality.profileFor(100, 720, 1280)

        assertEquals(720, profile.width)
        assertEquals(1280, profile.height)
    }

    @Test
    fun `default quality selects 720p`() {
        val profile = CastQuality.profileFor(50, 1200, 2670)
        assertEquals(720, profile.width)
        assertEquals(1602, profile.height)
        assertEquals(60, profile.frameRate)
    }

    @Test
    fun `small preset retains a useful compression budget`() {
        val profile = CastQuality.profileFor(0, screenWidth, screenHeight)
        assertTrue("144p motion budget too small", profile.bitrate >= CastQuality.MIN_BITRATE)
    }

    @Test
    fun `a quality outside the range is clamped`() {
        assertEquals(
            CastQuality.profileFor(0, screenWidth, screenHeight),
            CastQuality.profileFor(-20, screenWidth, screenHeight))
        assertEquals(
            CastQuality.profileFor(100, screenWidth, screenHeight),
            CastQuality.profileFor(250, screenWidth, screenHeight))
    }
}
