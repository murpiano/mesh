package com.mesh.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastVideoFrameAssemblerTest {
    @Test
    fun `complete buffer passes through`() {
        val frame = CastVideoFrameAssembler().offer(CastFrameType.VIDEO_KEY, 42, byteArrayOf(1, 2), false)!!
        assertEquals(CastFrameType.VIDEO_KEY, frame.type)
        assertEquals(42, frame.timestampUs)
        assertArrayEquals(byteArrayOf(1, 2), frame.payload)
    }

    @Test
    fun `partial buffers become one keyframe`() {
        val assembler = CastVideoFrameAssembler()
        assertNull(assembler.offer(CastFrameType.VIDEO_KEY, 42, byteArrayOf(1, 2), true))
        assertNull(assembler.offer(CastFrameType.VIDEO_DELTA, 42, byteArrayOf(3), true))
        val frame = assembler.offer(CastFrameType.VIDEO_DELTA, 42, byteArrayOf(4, 5), false)!!
        assertEquals(CastFrameType.VIDEO_KEY, frame.type)
        assertEquals(42, frame.timestampUs)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), frame.payload)
        assertArrayEquals(byteArrayOf(6), assembler.offer(CastFrameType.VIDEO_DELTA, 43, byteArrayOf(6), false)!!.payload)
    }
}
