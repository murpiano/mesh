package com.mesh.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CastSenderTest {
    private class Sink : CastFrameWriter {
        val frames = mutableListOf<CastFrame>()
        var fail = false
        var closed = false
        override suspend fun writeFrame(frame: CastFrame) {
            if (fail || closed) throw IOException("Disconnected")
            frames += frame
        }
        override fun close() { closed = true }
    }

    private fun frame(type: CastFrameType) = CastFrame(type, 0, byteArrayOf(1))

    @Test
    fun `reconnect restores codecs and waits for a keyframe instead of sending broken deltas`() = runBlocking {
        val first = Sink()
        val next = Sink()
        var keyframeRequests = 0
        val sender = CastSender(first, { next }, 1)
        sender.onReconnected = { keyframeRequests++ }
        sender.writeFrame(frame(CastFrameType.VIDEO_CONFIG))
        sender.writeFrame(frame(CastFrameType.AUDIO_CONFIG))
        first.fail = true
        sender.writeFrame(frame(CastFrameType.VIDEO_DELTA))
        assertEquals(listOf(CastFrameType.VIDEO_CONFIG, CastFrameType.AUDIO_CONFIG), next.frames.map { it.type })
        assertEquals(1, keyframeRequests)
        sender.writeFrame(frame(CastFrameType.VIDEO_KEY))
        sender.writeFrame(frame(CastFrameType.VIDEO_DELTA))
        assertEquals(CastFrameType.VIDEO_DELTA, next.frames.last().type)
        assertTrue(first.closed)
        sender.close()
    }

    @Test
    fun `retries failed connections and preserves pause across reconnect`() = runBlocking {
        val first = Sink()
        val next = Sink()
        var attempts = 0
        val sender = CastSender(first, {
            if (++attempts <= 2) throw IOException("Network unavailable")
            next
        }, 1)
        sender.writeFrame(frame(CastFrameType.VIDEO_CONFIG))
        sender.writeFrame(frame(CastFrameType.CAPTURE_PAUSED))
        first.fail = true
        sender.writeFrame(frame(CastFrameType.AUDIO_DATA))
        assertEquals(3, attempts)
        assertEquals(listOf(CastFrameType.VIDEO_CONFIG, CastFrameType.CAPTURE_PAUSED, CastFrameType.AUDIO_DATA), next.frames.map { it.type })
        sender.close()
    }

    @Test
    fun `explicit close never reconnects`() = runBlocking {
        val first = Sink()
        var attempts = 0
        val sender = CastSender(first, { attempts++; Sink() }, 1)
        sender.close()
        try {
            sender.writeFrame(frame(CastFrameType.VIDEO_DELTA))
            fail("A closed sender accepted a frame")
        } catch (_: IOException) { }
        assertEquals(0, attempts)
        assertTrue(first.closed)
    }

    @Test
    fun `status is inactive until a waiting sender connects`() = runBlocking {
        val waiting = Sink().apply { fail = true }
        val connected = Sink()
        val states = mutableListOf<Boolean>()
        val sender = CastSender(waiting, { connected }, 1, initiallyConnected = false)
        sender.onConnectionChanged = { active -> states.add(active); Unit }
        assertFalse(sender.isConnected)
        sender.writeFrame(frame(CastFrameType.VIDEO_KEY))
        assertTrue(sender.isConnected)
        assertEquals(listOf(true), states)
        sender.close()
        assertFalse(sender.isConnected)
    }
}
