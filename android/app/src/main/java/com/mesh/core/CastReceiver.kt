package com.mesh.core

import android.media.*
import android.view.Surface
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.Closeable
import java.io.IOException
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.nio.ByteBuffer

/** Decoder resources have one owner/worker. Closing the socket unblocks a pending read. */
class CastReceiver(
    identity: Pair<X509Certificate, PrivateKey>, fingerprint: String,
    surface: Surface?, private val scope: CoroutineScope,
    private val state: (String) -> Unit, private val size: (Int, Int) -> Unit,
    private val jpeg: (ByteArray) -> Unit,
    private val audioFailure: (String) -> Unit, private val ended: (String) -> Unit
) : Closeable {
    val token = CastChannel.newToken()
    private val listener = CastChannelListener.start(identity, token, fingerprint)
    val port get() = listener.port
    @Volatile private var closed = false
    @Volatile private var channel: CastChannel? = null
    @Volatile var audioEnabled = false
    @Volatile var outputSurface: Surface? = surface
    private var job: Job? = null
    private var watchdog: Job? = null
    @Volatile private var waitingSince = System.nanoTime()
    @Volatile private var firstPicture = false

    fun start() {
        check(job == null)
        watchdog = scope.launch {
            while (isActive && !closed) {
                delay(1000)
                if ((channel == null || !firstPicture) && System.nanoTime() - waitingSince > 30_000_000_000L) {
                    close(); ended("No picture from the sender within 30 seconds. Start casting again.")
                }
            }
        }
        job = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed) {
                    state("Waiting for the sender...")
                    val connection = try { listener.accept() } catch (e: IOException) {
                        if (closed) break else continue
                    }
                    channel = connection
                    firstPicture = false
                    if (closed) { connection.close(); break }
                    try {
                        coroutineScope {
                            // Rendezvous: at most one network frame plus decoder input buffers.
                            val frames = Channel<CastFrame>(Channel.RENDEZVOUS)
                            val reader = launch(Dispatchers.IO) {
                                try { while (isActive) frames.send(connection.readFrame()) }
                                catch (e: IOException) { frames.close(e) }
                                finally { frames.close() }
                            }
                            val decoder = Decoder()
                            try {
                                while (isActive && !closed) {
                                    val next = frames.receiveCastFrameOrTick()
                                    if (next != null) {
                                        if (next.isClosed) break
                                        decoder.push(next.getOrThrow())
                                    }
                                    decoder.drain()
                                }
                            } finally {
                                connection.close(); reader.cancel(); decoder.close()
                            }
                        }
                        if (!closed) state("Connection lost. Waiting for the sender to reconnect...")
                    } finally { connection.close(); waitingSince = System.nanoTime(); channel = null }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed) {
                    DebugLog.write("CastReceiver: ${e.javaClass.simpleName}: ${e.message ?: "no detail"}")
                    ended("Cannot receive this cast: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    override fun close() {
        closed = true
        listener.close(); channel?.close(); job?.cancel(); watchdog?.cancel()
    }

    private inner class Decoder : Closeable {
        private var video: MediaCodec? = null
        private var videoConfig: CastCodecConfig.Video? = null
        private var activeSurface: Surface? = null
        private var audio: MediaCodec? = null
        private var track: AudioTrack? = null
        private var waitingKey = true
        private var muted = true
        private var announced = false
        private var audioBroken = false

        fun push(frame: CastFrame) {
            rebindVideoSurface()
            when (frame.type) {
                CastFrameType.VIDEO_JPEG -> {
                    firstPicture = true
                    if (!announced) { announced = true; state("Receiving screen") }
                    jpeg(frame.payload)
                }
                CastFrameType.VIDEO_CONFIG -> {
                    release(video); video = null; waitingKey = true; announced = false
                    videoConfig = CastCodecConfig.video(frame.payload)
                    videoConfig?.let { size(it.width, it.height) }
                    configureVideo()
                }
                CastFrameType.VIDEO_KEY, CastFrameType.VIDEO_DELTA -> {
                    if (videoConfig == null) throw IOException("Video arrived before its configuration.")
                    if (frame.type == CastFrameType.VIDEO_KEY) firstPicture = true
                    val codec = video ?: return
                    if (waitingKey && frame.type != CastFrameType.VIDEO_KEY) return
                    waitingKey = false
                    queue(codec, frame)
                }
                CastFrameType.AUDIO_CONFIG -> audioWork {
                    release(audio); audio = null; releaseTrack(); audioBroken = false
                    val config = CastCodecConfig.audio(frame.payload)
                    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, config.sampleRate, config.channels).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(frame.payload))
                        setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    }
                    audio = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                        try { it.configure(format, null, null, 0); it.start() }
                        catch (e: Exception) { release(it); throw e }
                    }
                }
                CastFrameType.AUDIO_DATA -> if (!audioBroken) audioWork { audio?.let { queue(it, frame) } }
                CastFrameType.AUDIO_PCM_CONFIG -> audioWork {
                    release(audio); audio = null; releaseTrack(); audioBroken = false
                    if (frame.payload.size != 5) throw IOException("Invalid PCM audio configuration.")
                    val rate = ByteBuffer.wrap(frame.payload, 0, 4).int
                    val channels = frame.payload[4].toInt() and 0xff
                    track = createTrack(rate, channels)
                }
                CastFrameType.AUDIO_PCM_DATA -> if (!audioBroken && audioEnabled) audioWork {
                    val player = track ?: return@audioWork
                    if (muted) { player.play(); muted = false }
                    if (player.write(frame.payload, 0, frame.payload.size, AudioTrack.WRITE_NON_BLOCKING) < 0)
                        throw IOException("Audio playback failed.")
                }
                CastFrameType.CAPTURE_PAUSED -> state("Paused — return to the shared app on the sending device.")
                CastFrameType.CAPTURE_RESUMED -> state("Receiving screen")
            }
        }

        private fun rebindVideoSurface() {
            val next = outputSurface?.takeIf { it.isValid }
            if (next === activeSurface) return
            // A window transition can briefly have no Surface. Keep decoding references,
            // but do not render to the destroyed window while its replacement is created.
            if (next == null) {
                activeSurface = null
                return
            }
            val current = video
            if (current != null) {
                try {
                    current.setOutputSurface(next)
                    activeSurface = next
                    return
                } catch (e: Exception) {
                    DebugLog.write("CastReceiver: surface switch requires decoder restart: ${e.javaClass.simpleName}")
                }
            }
            release(video); video = null; waitingKey = true; announced = false
            activeSurface = next
            configureVideo()
        }

        private fun configureVideo() {
            val config = videoConfig ?: return
            val target = activeSurface?.takeIf { it.isValid } ?: return
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                config.width, config.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(config.sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(config.pps))
            }
            // Use the decoder's normal buffering/reordering. Vendor low-latency paths
            // are not reliable on every TV; intact reference pictures take priority.
            val candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                candidate.configure(format, target, null, 0)
                candidate.start()
            } catch (first: Exception) {
                val codecName = candidate.name
                release(candidate)
                throw IOException("Video decoder $codecName failed at ${config.width}x${config.height}: ${first.javaClass.simpleName}", first)
            }
            video = candidate
            DebugLog.write("CastReceiver: video decoder ${candidate.name} ${config.width}x${config.height} normal buffering")
            size(config.width, config.height)
        }

        private fun queue(codec: MediaCodec, frame: CastFrame) {
            // Bound stalls; never silently drop reference frames and then decode dependent ones.
            var input = codec.dequeueInputBuffer(0)
            var retries = 0
            while (input < 0 && !closed && retries++ < 100) { drain(); input = codec.dequeueInputBuffer(10_000) }
            if (closed) return
            if (input < 0) throw IOException("The decoder stalled. Restart the cast.")
            val buffer = codec.getInputBuffer(input) ?: throw IOException("Decoder has no input buffer.")
            buffer.clear()
            if (frame.payload.size > buffer.remaining()) throw IOException("Encoded frame exceeds this device's decoder limit. Lower quality.")
            buffer.put(frame.payload)
            codec.queueInputBuffer(input, 0, frame.payload.size, frame.timestampUs.coerceAtLeast(0), 0)
        }

        fun drain() {
            rebindVideoSurface()
            video?.let { codec ->
                val info = MediaCodec.BufferInfo()
                repeat(32) {
                    val output = codec.dequeueOutputBuffer(info, 0)
                    if (output >= 0) {
                        codec.releaseOutputBuffer(output,
                            activeSurface?.isValid == true && activeSurface === outputSurface)
                        if (!announced) { announced = true; firstPicture = true; state("Receiving screen") }
                    } else if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val format = codec.outputFormat
                        val width = if (format.containsKey("crop-right")) format.getInteger("crop-right") - format.getInteger("crop-left") + 1 else format.getInteger(MediaFormat.KEY_WIDTH)
                        val height = if (format.containsKey("crop-bottom")) format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1 else format.getInteger(MediaFormat.KEY_HEIGHT)
                        size(width, height)
                    } else return@let
                }
            }
            if (!audioBroken) audioWork {
                if (!audioEnabled && !muted) { track?.pause(); track?.flush(); muted = true }
                val codec = audio ?: return@audioWork
                val info = MediaCodec.BufferInfo()
                repeat(32) {
                    val output = codec.dequeueOutputBuffer(info, 0)
                    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        releaseTrack()
                        val f = codec.outputFormat
                        val channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (channels !in 1..2 || rate !in 8000..96000 ||
                            (f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT))
                            throw IOException("Unsupported decoded audio format.")
                        track = createTrack(rate, channels)
                    } else if (output >= 0) {
                        try {
                            if (audioEnabled && info.size > 0) {
                                val pcm = codec.getOutputBuffer(output) ?: throw IOException("Missing decoded audio.")
                                pcm.position(info.offset); pcm.limit(info.offset + info.size)
                                val player = track ?: throw IOException("Audio output unavailable.")
                                if (muted) { player.play(); muted = false }
                                // Keep latency bounded: an overloaded audio device cannot block video/control.
                                if (player.write(pcm, info.size, AudioTrack.WRITE_NON_BLOCKING) < 0) throw IOException("Audio playback failed.")
                            }
                        } finally { codec.releaseOutputBuffer(output, false) }
                    } else return@audioWork
                }
            }
        }

        private fun audioWork(action: () -> Unit) {
            try { action() } catch (e: Exception) {
                release(audio); audio = null; releaseTrack(); audioBroken = true
                audioFailure("Sound unavailable: ${e.message}. Video continues.")
            }
        }
        private fun createTrack(rate: Int, channels: Int): AudioTrack {
            if (channels !in 1..2 || rate !in 8000..96000) throw IOException("Unsupported audio format.")
            val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) throw IOException("Audio output unavailable.")
            return AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum, rate * channels * 2 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
        }
        private fun release(codec: MediaCodec?) { runCatching { codec?.stop() }; runCatching { codec?.release() } }
        private fun releaseTrack() { runCatching { track?.pause() }; runCatching { track?.flush() }; runCatching { track?.release() }; track = null; muted = true }
        override fun close() { release(video); release(audio); releaseTrack() }
    }
}
