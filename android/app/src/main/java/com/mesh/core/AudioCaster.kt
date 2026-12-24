package com.mesh.core

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The sound half of a cast: what the phone is playing, captured through the same
 * MediaProjection as the picture and encoded as AAC onto the same media plane.
 *
 * Only apps that allow being captured are heard. Players that opt out, and most DRM playback,
 * come through silent — that is Android's rule for AudioPlaybackCapture, not something to work
 * around, so nothing here tries to detect or hide it.
 */
class AudioCaster(
    private val projection: MediaProjection,
    private val channel: CastFrameWriter,
    private val scope: CoroutineScope,
    private val castCaptureTime: Boolean = false
) {
    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var pump: Job? = null
    var onFailed: ((String) -> Unit)? = null

    val isRunning: Boolean get() = pump?.isActive == true

    /** True when this device can capture playback at all: the API arrived in Android 10. */
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested before this is ever called
    @RequiresApi(Build.VERSION_CODES.Q)
    fun start() {
        if (isRunning) return
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val bufferSize = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT),
            READ_SIZE_BYTES)

        val recorder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(capture)
            .build()

        val encoderFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            recorder.startRecording()
            record = recorder
            codec = encoder
            pump = scope.launch(Dispatchers.IO) {
                try { pumpAudio(recorder, encoder) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { onFailed?.invoke("Audio capture failed: ${e.message ?: e.javaClass.simpleName}") }
                finally {
                    runCatching { recorder.stop() }
                    runCatching { recorder.release() }
                    runCatching { encoder.stop() }
                    runCatching { encoder.release() }
                }
            }
        } catch (e: Exception) {
            runCatching { recorder.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            throw e
        }
    }

    fun stop() {
        pump?.cancel()
        pump = null
        runCatching { record?.stop() }
        record = null
        codec = null
    }

    private suspend fun pumpAudio(recorder: AudioRecord, encoder: MediaCodec) {
        val pcm = ByteArray(READ_SIZE_BYTES)
        val info = MediaCodec.BufferInfo()
        val clock = AudioPcmClock(SAMPLE_RATE, CHANNELS * 2)
        val recorderTimestamp = AudioTimestamp()
        var captureStartUs: Long? = null
        var peakPcm = 0
        var measuredAtNs = System.nanoTime()
        while (currentCoroutineContext().isActive) {
            val read = recorder.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
            if (read < 0 && currentCoroutineContext().isActive)
                throw java.io.IOException("Audio recorder returned error $read.")
            if (read > 0) {
                if (castCaptureTime) {
                    for (sample in 0 until read - 1 step 2) {
                        val value = ((pcm[sample].toInt() and 0xff) or
                            (pcm[sample + 1].toInt() shl 8)).toShort().toInt()
                        peakPcm = maxOf(peakPcm, kotlin.math.abs(value))
                    }
                    val nowNs = System.nanoTime()
                    if (nowNs - measuredAtNs >= 5_000_000_000L) {
                        DebugLog.write("AudioCaster: captured PCM peak=$peakPcm")
                        peakPcm = 0
                        measuredAtNs = nowNs
                    }
                }
                if (castCaptureTime && captureStartUs == null) {
                    val readEndUs = System.nanoTime() / 1_000L
                    val status = recorder.getTimestamp(recorderTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                    captureStartUs = audioCaptureStartUs(SAMPLE_RATE, read.toLong() / (CHANNELS * 2),
                        readEndUs, recorderTimestamp.framePosition.takeIf { status == AudioRecord.SUCCESS },
                        (recorderTimestamp.nanoTime / 1_000L).takeIf { status == AudioRecord.SUCCESS })
                }
                var index = encoder.dequeueInputBuffer(TIMEOUT_US)
                while (index < 0 && currentCoroutineContext().isActive) {
                    // Dropping a captured PCM block creates a crackle even when the network
                    // continues sending AAC at the expected frame rate.
                    drainEncoded(encoder, info)
                    index = encoder.dequeueInputBuffer(TIMEOUT_US)
                }
                if (!currentCoroutineContext().isActive) return
                val buffer = requireNotNull(encoder.getInputBuffer(index))
                buffer.clear()
                buffer.put(pcm, 0, read)
                encoder.queueInputBuffer(index, 0, read, clock.advance(read) + (captureStartUs ?: 0L), 0)
            }
            drainEncoded(encoder, info)
        }
    }

    private suspend fun drainEncoded(encoder: MediaCodec, info: MediaCodec.BufferInfo) {
        while (currentCoroutineContext().isActive) {
            val index = try {
                encoder.dequeueOutputBuffer(info, 0)
            } catch (e: IllegalStateException) {
                if (currentCoroutineContext().isActive) throw e
                return // released under us by stop()
            }
            if (index < 0) break
            val buffer = encoder.getOutputBuffer(index)
            if (buffer == null) {
                encoder.releaseOutputBuffer(index, false)
                continue
            }
            val payload = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.get(payload)
            encoder.releaseOutputBuffer(index, false)

            val type = if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                CastFrameType.AUDIO_CONFIG
            } else {
                CastFrameType.AUDIO_DATA
            }
            channel.writeFrame(CastFrame(type, info.presentationTimeUs, payload))
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 2
        const val BITRATE = 128_000
        const val READ_SIZE_BYTES = 4096
        const val TIMEOUT_US = 10_000L
    }
}
