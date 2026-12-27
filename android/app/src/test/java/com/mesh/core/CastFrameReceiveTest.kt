package com.mesh.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastFrameReceiveTest {
    @Test
    fun `decoder ticks preserve every frame at the timeout boundary`() = runTest {
        val frames = Channel<CastFrame>(Channel.RENDEZVOUS)
        launch {
            repeat(300) { index ->
                delay(listOf(9L, 10L, 11L)[index % 3])
                frames.send(CastFrame(CastFrameType.VIDEO_DELTA, index.toLong(), byteArrayOf(1)))
            }
            frames.close()
        }
        val received = mutableListOf<Long>()
        while (true) {
            val result = frames.receiveCastFrameOrTick() ?: continue
            if (result.isClosed) break
            received += result.getOrThrow().timestampUs
        }
        assertEquals((0L until 300L).toList(), received)
    }

    @Test
    fun `idle decoder gets a tick and closed channel remains distinguishable`() = runTest {
        val frames = Channel<CastFrame>()
        assertNull(frames.receiveCastFrameOrTick())
        frames.close()
        assertTrue(frames.receiveCastFrameOrTick()!!.isClosed)
    }
}
