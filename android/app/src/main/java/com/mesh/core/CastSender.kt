package com.mesh.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException

interface CastFrameWriter : Closeable {
    suspend fun writeFrame(frame: CastFrame)
}

/** Reopens the media connection without discarding projection consent or buffering old video. */
class CastSender(
    initial: CastFrameWriter,
    private val reconnect: suspend () -> CastFrameWriter,
    private val retryDelayMs: Long = 500,
    initiallyConnected: Boolean = true
) : CastFrameWriter {
    @Volatile private var channel: CastFrameWriter? = initial
    @Volatile private var closed = false
    @Volatile var isConnected = initiallyConnected
        private set
    private val gate = Mutex()
    private var videoConfig: CastFrame? = null
    private var audioConfig: CastFrame? = null
    private var visibility: CastFrame? = null
    private var waitingForKeyframe = false
    var onReconnected: (() -> Unit)? = null
    var onConnectionChanged: ((Boolean) -> Unit)? = null

    override suspend fun writeFrame(frame: CastFrame) = gate.withLock {
        when (frame.type) {
            CastFrameType.VIDEO_CONFIG -> videoConfig = frame
            CastFrameType.AUDIO_CONFIG -> audioConfig = frame
            CastFrameType.CAPTURE_PAUSED, CastFrameType.CAPTURE_RESUMED -> visibility = frame
            else -> Unit
        }
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (closed) throw IOException("The cast was closed.")
            try {
                var target = channel
                if (target == null) {
                    target = reconnect()
                    if (closed) { target.close(); throw IOException("The cast was closed.") }
                    channel = target
                    isConnected = true
                    onConnectionChanged?.invoke(true)
                    videoConfig?.let { target.writeFrame(it) }
                    audioConfig?.let { target.writeFrame(it) }
                    visibility?.let { target.writeFrame(it) }
                    waitingForKeyframe = true
                    onReconnected?.invoke()
                }
                if (waitingForKeyframe && frame.type == CastFrameType.VIDEO_DELTA) return@withLock
                target.writeFrame(frame)
                if (frame.type == CastFrameType.VIDEO_KEY) waitingForKeyframe = false
                return@withLock
            } catch (e: IOException) {
                channel?.close()
                channel = null
                if (isConnected) {
                    isConnected = false
                    onConnectionChanged?.invoke(false)
                }
                if (closed) throw e
                if (attempt++ == 0) DebugLog.write("CastSender: reconnecting media (${e.message})")
                delay((retryDelayMs * attempt).coerceAtMost(5_000))
            }
        }
    }

    override fun close() {
        closed = true
        isConnected = false
        channel?.close()
    }
}
