package com.mesh.core

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Build
import android.view.Surface
import com.mesh.cast.CastVideoCanvas
import com.mesh.cast.GoogleCastProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The sending half of a cast: the screen, through a virtual display, into a hardware H.264
 * encoder, out as [CastFrame]s on the media plane.
 *
 * What it captures is what the phone is showing — Android gives a normal app no way to put one
 * app on a far screen and leave the phone free (see the design document). The quality scale is
 * the only control over the picture, and it arrives here as a [CastProfile].
 */
class ScreenCaster(
    private val projection: MediaProjection,
    private val channel: CastFrameWriter,
    private val scope: CoroutineScope,
    private val screenDpi: Int,
    private val googleCastCanvas: Boolean = false
) {
    /** Called once when the cast ends by itself: the system revoked the capture, the encoder
     * failed, or the media plane died. Never called by [stop]. */
    var onEnded: ((String) -> Unit)? = null
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCanvas: CastVideoCanvas? = null
    private var turns = 0
    private var pump: Job? = null
    private val profileUpdates = Channel<CastProfile>(Channel.CONFLATED)
    private var reconfigure: Job? = null
    private var profile: CastProfile? = null
    private var quality = 50
    private var captureWidth = 0
    private var captureHeight = 0
    private var stopped = false
    @Volatile private var capturedVisible = true
    @Volatile private var waitingForVisibleKeyframe = false
    @Volatile private var audioRequested = false
    private val visibilityChanges = Channel<Boolean>(Channel.CONFLATED)
    private var visibilityWorker: Job? = null
    private val audio = AudioCaster(projection, channel, scope, googleCastCanvas).apply {
        onFailed = { reason -> audioRequested = false; onAudioFailed?.invoke(reason) }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (stopped || capturedVisible == isVisible) return
            capturedVisible = isVisible
            waitingForVisibleKeyframe = true
            visibilityChanges.trySend(isVisible)
            onVisibilityChanged?.invoke(isVisible)
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (stopped || width <= 0 || height <= 0 || (captureWidth == width && captureHeight == height)) return
            DebugLog.write("ScreenCaster: capture resize ${captureWidth}x${captureHeight} -> ${width}x${height}")
            captureWidth = width
            captureHeight = height
            if (googleCastCanvas) {
                try {
                    videoCanvas?.resizeSource(width, height)
                    virtualDisplay?.resize(width, height, screenDpi)
                } catch (failure: Exception) {
                    end("Screen resize failed: ${failure.message ?: failure.javaClass.simpleName}")
                }
            } else applyProfile(profileFor(quality, width, height))
        }

        override fun onStop() {
            if (!stopped) end("The phone stopped sharing its screen.")
        }
    }

    fun start(quality: Int, width: Int, height: Int) {
        this.quality = quality
        captureWidth = width
        captureHeight = height
        visibilityWorker = scope.launch {
            for (visible in visibilityChanges) {
                try {
                    channel.writeFrame(CastFrame(if (visible) CastFrameType.CAPTURE_RESUMED else CastFrameType.CAPTURE_PAUSED, 0, byteArrayOf()))
                    if (visible) requestKeyframe()
                    if (visible && audioRequested) startAudio() else audio.stop()
                    DebugLog.write("ScreenCaster: capture visible=$visible")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { end("The connection to the other device dropped."); break }
            }
        }
        projection.registerCallback(projectionCallback, null)
        startEncoder(profileFor(quality, width, height))
        if (!stopped) reconfigure = scope.launch {
            // Finish each rebuild before applying the latest slider value. Concurrent rebuilds
            // can otherwise tear down the encoder another update has just started.
            for (next in profileUpdates) {
                if (!stopped) updateEncoder(next)
            }
        }
    }

    /**
     * Applies a new point on the quality scale. A bitrate-only change is handed to the running
     * encoder; a different size or frame rate restarts it, which re-sends the codec
     * configuration the receiver needs before it can decode anything.
     */
    fun applyProfile(next: CastProfile) {
        if (!stopped) profileUpdates.trySend(next)
    }

    fun applyQuality(next: Int) {
        quality = next
        applyProfile(profileFor(next, captureWidth, captureHeight))
    }

    private suspend fun updateEncoder(next: CastProfile) {
        val current = profile
        if (current == next) return
        if (current != null &&
            current.width == next.width &&
            current.height == next.height &&
            current.frameRate == next.frameRate
        ) {
            profile = next
            runCatching {
                codec?.setParameters(Bundle().apply {
                    val range = codec?.codecInfo?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities?.bitrateRange
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, range?.clamp(next.bitrate) ?: next.bitrate)
                })
            }
            return
        }
        restart(next)
    }

    /** The screen rotated or otherwise changed size: the encoder has to be rebuilt around the
     * new dimensions, exactly as a resolution change from the quality scale is. */
    fun applyScreenSize(quality: Int, screenWidth: Int, screenHeight: Int) {
        // On Android 14+, projection callbacks report the actual captured app, which may have
        // different bounds from this activity or the phone's complete display.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        this.quality = quality
        captureWidth = screenWidth
        captureHeight = screenHeight
        applyProfile(profileFor(quality, screenWidth, screenHeight))
    }

    private fun profileFor(quality: Int, width: Int, height: Int): CastProfile =
        if (googleCastCanvas) GoogleCastProfile.forQuality(quality)
        else CastQuality.profileFor(quality, width, height)

    fun rotateGoogleCast(turns: Int) {
        this.turns = turns and 3
        videoCanvas?.rotate(this.turns)
    }

    /** Switches the phone's sound on or off while the cast runs. Only apps that allow being
     * captured are heard — see [AudioCaster]. */
    fun setAudioEnabled(enabled: Boolean) {
        audioRequested = enabled
        if (!audio.isSupported) {
            audioRequested = false
            if (enabled) onAudioFailed?.invoke("Sharing device sound requires Android 10 or later.")
            return
        }
        if (enabled && capturedVisible) startAudio() else audio.stop()
    }

    private fun startAudio() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching { audio.start() }.onFailure {
            audioRequested = false
            audio.stop()
            onAudioFailed?.invoke("The phone could not capture its audio: ${it.message ?: it.javaClass.simpleName}")
        }
    }

    var onAudioFailed: ((String) -> Unit)? = null

    fun requestKeyframe() {
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    fun stop() {
        stopped = true
        visibilityChanges.close()
        visibilityWorker?.cancel()
        profileUpdates.close()
        reconfigure?.cancel()
        audio.stop()
        // Cancel the pump and let its finally block release the codec; don't wait here since
        // stop() may be called from the main thread and blocking for up to 100 ms is undesirable.
        pump?.cancel()
        pump = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        videoCanvas?.close()
        videoCanvas = null
        codec = null  // pumpFrames holds its own local reference and releases it in finally
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { projection.unregisterCallback(projectionCallback) }
        runCatching { projection.stop() }
    }

    private suspend fun restart(next: CastProfile) {
        releaseEncoder()
        if (!stopped) startEncoder(next)
    }

    private fun startEncoder(next: CastProfile) {
        profile = next
        try {
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = encoder
            val capabilities = encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val bitrate = capabilities.videoCapabilities.bitrateRange.clamp(next.bitrate)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, next.width, next.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                if (capabilities.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR))
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, next.frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, next.keyframeIntervalSeconds)
                setInteger(MediaFormat.KEY_LATENCY, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // KEY_FRAME_RATE alone does not throttle a surface-input encoder.
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, next.frameRate.toFloat())
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            inputSurface = surface
            encoder.start()
            DebugLog.write("ScreenCaster: ${encoder.name} ${next.width}x${next.height} ${next.frameRate}fps bitrate=$bitrate quality=$quality")

            val display = virtualDisplay
            val captureSurface = if (googleCastCanvas) CastVideoCanvas(surface,
                next.width, next.height, captureWidth, captureHeight, turns, ::end).also {
                    videoCanvas = it
                }.inputSurface else surface
            if (display == null) virtualDisplay = projection.createVirtualDisplay(
                "mesh-cast",
                if (googleCastCanvas) captureWidth else next.width,
                if (googleCastCanvas) captureHeight else next.height,
                screenDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                captureSurface,
                null,
                null)
            else {
                // Android 14+ permits createVirtualDisplay only once per projection consent.
                // Keep the capture alive and replace only the encoder's input surface.
                display.resize(if (googleCastCanvas) captureWidth else next.width,
                    if (googleCastCanvas) captureHeight else next.height, screenDpi)
                display.surface = captureSurface
            }
            pump = scope.launch(Dispatchers.IO) { pumpFrames(encoder) }
        } catch (e: Exception) {
            // pump was never started, so clean up the partial encoder directly
            runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null
            videoCanvas?.close(); videoCanvas = null
            runCatching { inputSurface?.release() }; inputSurface = null
            end("The phone could not start encoding: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun pumpFrames(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val assembler = CastVideoFrameAssembler()
        var sampleStarted = System.nanoTime()
        var sampleFrames = 0
        var sampleBytes = 0L
        var sampleWriteNs = 0L
        var sampleMaxWriteNs = 0L
        try {
        while (currentCoroutineContext().isActive && !stopped) {
            val index = try {
                encoder.dequeueOutputBuffer(info, 100_000)
            } catch (e: IllegalStateException) {
                return
            }
            if (index < 0) continue
            val buffer = encoder.getOutputBuffer(index)
            if (buffer == null) {
                encoder.releaseOutputBuffer(index, false)
                continue
            }
            val payload = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.get(payload)
            encoder.releaseOutputBuffer(index, false)

            val type = when {
                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> CastFrameType.VIDEO_CONFIG
                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> CastFrameType.VIDEO_KEY
                else -> CastFrameType.VIDEO_DELTA
            }
            val partial = info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0
            if (partial) DebugLog.write("ScreenCaster: partial video buffer size=${payload.size} flags=${info.flags}")
            val frame = assembler.offer(type, info.presentationTimeUs, payload, partial) ?: continue
            if (frame.type != CastFrameType.VIDEO_CONFIG) {
                if (!capturedVisible) continue
                if (waitingForVisibleKeyframe && frame.type != CastFrameType.VIDEO_KEY) continue
                if (frame.type == CastFrameType.VIDEO_KEY) waitingForVisibleKeyframe = false
            }
            try {
                val writeStarted = System.nanoTime()
                channel.writeFrame(frame)
                if (frame.type != CastFrameType.VIDEO_CONFIG) {
                    val now = System.nanoTime()
                    val writeNs = now - writeStarted
                    sampleFrames++
                    sampleBytes += frame.payload.size
                    sampleWriteNs += writeNs
                    sampleMaxWriteNs = maxOf(sampleMaxWriteNs, writeNs)
                    val elapsedNs = now - sampleStarted
                    if (elapsedNs >= 5_000_000_000L) {
                        DebugLog.write("ScreenCaster: output fps=${sampleFrames * 1_000_000_000L / elapsedNs} " +
                            "kbps=${sampleBytes * 8_000_000L / elapsedNs} " +
                            "writeAvgMs=${sampleWriteNs / sampleFrames / 1_000_000L} " +
                            "writeMaxMs=${sampleMaxWriteNs / 1_000_000L}")
                        sampleStarted = now
                        sampleFrames = 0
                        sampleBytes = 0L
                        sampleWriteNs = 0L
                        sampleMaxWriteNs = 0L
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.write("ScreenCaster: frame send failed: ${e.javaClass.simpleName}: ${e.message}")
                end("The connection to the other device dropped.")
                return
            }
        }
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
        }
    }

    // Suspend so callers on the restart path can cancelAndJoin the pump before starting a new
    // encoder. The codec itself is released inside pumpFrames' finally block — this function
    // just waits for that to finish, then nulls the field.
    private suspend fun releaseEncoder() {
        val job = pump
        pump = null
        runCatching { virtualDisplay?.surface = null }
        job?.cancelAndJoin()
        videoCanvas?.close()
        videoCanvas = null
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    private fun end(reason: String) {
        if (stopped) return
        stopped = true
        visibilityChanges.close()
        visibilityWorker?.cancel()
        profileUpdates.close()
        reconfigure?.cancel()
        audio.stop()
        pump?.cancel()
        pump = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        videoCanvas?.close()
        videoCanvas = null
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { projection.unregisterCallback(projectionCallback) }
        runCatching { projection.stop() }
        onEnded?.invoke(reason)
    }
}
