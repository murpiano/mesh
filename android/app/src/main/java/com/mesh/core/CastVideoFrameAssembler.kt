package com.mesh.core

import java.io.IOException

/** Joins MediaCodec partial output buffers into one decodable video access unit. */
class CastVideoFrameAssembler {
    private val chunks = ArrayList<ByteArray>()
    private var bytes = 0
    private var firstType = CastFrameType.VIDEO_DELTA
    private var firstTimestampUs = 0L

    fun offer(type: CastFrameType, timestampUs: Long, payload: ByteArray, partial: Boolean): CastFrame? {
        if (chunks.isEmpty() && !partial) return CastFrame(type, timestampUs, payload)
        if (chunks.isEmpty()) {
            firstType = type
            firstTimestampUs = timestampUs
        }
        if (bytes > CastFrame.MAX_PAYLOAD_BYTES - payload.size) {
            clear()
            throw IOException("Encoded video frame exceeds the cast frame limit.")
        }
        chunks.add(payload)
        bytes += payload.size
        if (partial) return null

        val combined = ByteArray(bytes)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(combined, offset)
            offset += chunk.size
        }
        val resultType = when {
            firstType == CastFrameType.VIDEO_CONFIG || type == CastFrameType.VIDEO_CONFIG -> CastFrameType.VIDEO_CONFIG
            firstType == CastFrameType.VIDEO_KEY || type == CastFrameType.VIDEO_KEY -> CastFrameType.VIDEO_KEY
            else -> CastFrameType.VIDEO_DELTA
        }
        val result = CastFrame(resultType, firstTimestampUs, combined)
        clear()
        return result
    }

    private fun clear() {
        chunks.clear()
        bytes = 0
    }
}
