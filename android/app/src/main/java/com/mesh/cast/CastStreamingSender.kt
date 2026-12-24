package com.mesh.cast

import android.os.SystemClock
import com.mesh.core.CastFrame
import com.mesh.core.CastFrameType
import com.mesh.core.CastFrameWriter
import com.mesh.core.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Sends the phone's already encoded screen and capturable playback audio to the Cast receiver
 * built into a TV. No Mesh receiver is installed on the TV. */
internal class CastStreamingSender private constructor(
    private val control: CastV2Connection,
    private val socket: DatagramSocket,
    private val video: Stream,
    private val audio: Stream?
) : CastFrameWriter {
    private val gate = Mutex()
    private val sendLock = Any()
    private val originUs = System.nanoTime() / 1_000L
    private val videoTimeline = CastRtpTimeline(originUs, 90_000)
    private val audioTimeline = CastRtpTimeline(originUs, 44_100)
    @Volatile private var closed = false
    @Volatile var audioEnabled = false
    val supportsAudio: Boolean get() = audio != null
    var onFailure: ((String) -> Unit)? = null
    var onPictureLoss: (() -> Unit)? = null
    private var videoConfig = byteArrayOf()
    private var feedbackThread: Thread? = null
    private var reportStartNs = SystemClock.elapsedRealtimeNanos()
    private var videoFramesInWindow = 0
    private val audioFramesInWindow = AtomicInteger()
    private val audioAgeMs = AtomicInteger()
    private val feedbackPackets = AtomicInteger()

    private class Stream(val ssrc: Int, val payloadType: Int, val key: ByteArray,
                         val mask: ByteArray, val clockRate: Int) {
        var frameId = 0
        var sequence = 0
        var packetsSent = 0L
        var octetsSent = 0L
        var lastReportNs = 0L
        @Volatile var nackRequests = 0L
        @Volatile var checkpoint: Int? = null
        val saved = arrayOfNulls<Array<ByteArray>>(256)
    }

    companion object {
        private val random = SecureRandom()
        private const val MAX_PAYLOAD = 1449
        private const val PLAYOUT_DELAY_MS = 150

        suspend fun connect(host: String, width: Int, height: Int, frameRate: Int,
                            onFailure: (String) -> Unit): CastStreamingSender = withContext(Dispatchers.IO) {
            var control: CastV2Connection? = null
            var socket: DatagramSocket? = null
            try {
                control = CastV2Connection.open(host)
                val destination = control.launchMirroring()
                val video = stream(96, 90_000)
                val audio = stream(127, 44_100)
                val streams = JSONArray()
                    .put(offerStream(video, 0, "video_source", "h264", PLAYOUT_DELAY_MS, width, height, frameRate))
                    .put(offerStream(audio, 1, "audio_source", "aac", PLAYOUT_DELAY_MS, 0, 0, 0))
                fun offer(supported: JSONArray): JSONObject = control.offer(destination,
                    JSONObject().put("type", "OFFER").put("offer", JSONObject()
                        .put("castMode", "mirroring").put("supportedStreams", supported)))
                var reply = offer(streams)
                if (!reply.optString("result").equals("ok", true))
                    reply = offer(JSONArray().put(offerStream(video, 0, "video_source", "h264",
                        PLAYOUT_DELAY_MS, width, height, frameRate)))
                if (!reply.optString("result").equals("ok", true))
                    throw IOException("TV refused screen sharing: ${reply.optJSONObject("error")?.optString("description", "unknown")}")
                val answer = reply.optJSONObject("answer") ?: throw IOException("TV sent no Cast Streaming answer.")
                val port = answer.optInt("udpPort")
                if (port !in 1..65535) throw IOException("TV sent no valid media port.")
                val indexes = answer.optJSONArray("sendIndexes") ?: throw IOException("TV accepted no media streams.")
                val accepted = (0 until indexes.length()).map { indexes.optInt(it, -1) }.toSet()
                if (0 !in accepted) throw IOException("TV did not accept H.264 screen video.")
                socket = DatagramSocket().apply {
                    connect(InetAddress.getByName(host), port)
                    soTimeout = 1_000
                }
                val sender = CastStreamingSender(control, socket, video, audio.takeIf { 1 in accepted })
                sender.onFailure = onFailure
                sender.startFeedback()
                sender.sendReport(video)
                sender.audio?.let { sender.sendReport(it) }
                control.startKeepAlive(onFailure)
                sender
            } catch (failure: Exception) {
                socket?.close()
                control?.close()
                throw failure
            }
        }

        private fun stream(payloadType: Int, clockRate: Int): Stream = Stream(
            random.nextInt(Int.MAX_VALUE - 1) + 1, payloadType,
            ByteArray(16).also(random::nextBytes), ByteArray(16).also(random::nextBytes), clockRate)

        private fun offerStream(stream: Stream, index: Int, type: String, codec: String,
                                delayMs: Int, width: Int, height: Int, fps: Int): JSONObject {
            val json = JSONObject().put("index", index).put("type", type)
                .put("rtpProfile", "cast").put("rtpPayloadType", stream.payloadType)
                .put("ssrc", stream.ssrc.toLong() and 0xffffffffL)
                .put("targetDelay", delayMs).put("timeBase", "1/${stream.clockRate}")
                .put("aesKey", stream.key.toHex()).put("aesIvMask", stream.mask.toHex())
                .put("codecName", codec)
            if (type == "video_source") json.put("maxFrameRate", "${fps * 1000}/1000")
                .put("maxBitRate", 7_000_000).put("profile", "main").put("level", "4")
                .put("resolutions", JSONArray().apply {
                    (listOf(width to height) + listOf(256 to 144, 640 to 360,
                        1280 to 720, 1920 to 1080).filterNot { it == (width to height) })
                        .forEach { (w, h) ->
                            put(JSONObject().put("width", w).put("height", h))
                        }
                })
            else json.put("bitRate", 128_000).put("channels", 2)
            return json
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    override suspend fun writeFrame(frame: CastFrame) = withContext(Dispatchers.IO) {
        if (frame.type == CastFrameType.AUDIO_DATA) {
            // Audio cannot wait behind a burst of video packets or its small playout buffer
            // underruns. The audio and video RTP streams have independent state.
            if (closed) throw IOException("Cast stream is closed.")
            if (audioEnabled) audio?.let {
                sendFrame(it, adtsAacFrame(frame.payload), true, frame.timestampUs)
            }
            return@withContext
        }
        gate.withLock {
            if (closed) throw IOException("Cast stream is closed.")
            when (frame.type) {
                CastFrameType.VIDEO_CONFIG -> videoConfig = annexB(frame.payload)
                CastFrameType.VIDEO_KEY, CastFrameType.VIDEO_DELTA -> {
                    val key = frame.type == CastFrameType.VIDEO_KEY
                    val body = annexB(frame.payload)
                    val encoded = if (key && videoConfig.isNotEmpty()) videoConfig + body else body
                    sendFrame(video, encoded, key, frame.timestampUs)
                }
                else -> Unit
            }
        }
    }

    private fun sendFrame(stream: Stream, data: ByteArray, keyFrame: Boolean,
                          presentationUs: Long? = null) {
        if (data.isEmpty()) return
        val frameId = stream.frameId++
        val checkpoint = stream.checkpoint
        if (checkpoint != null && !keyFrame) {
            val distance = ((frameId and 255) - checkpoint + 256) and 255
            if (distance >= 60 && distance < 128) return
        }
        val counter = stream.mask.copyOf()
        for (index in 0..3) counter[8 + index] = (counter[8 + index].toInt() xor
            (frameId ushr (24 - index * 8) and 255)).toByte()
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(stream.key, "AES"), IvParameterSpec(counter))
        val encrypted = cipher.doFinal(data)
        val count = (encrypted.size + MAX_PAYLOAD - 1) / MAX_PAYLOAD
        if (count > 65535) throw IOException("Encoded Cast frame is too large.")
        val sendUs = System.nanoTime() / 1_000L
        val timeline = if (stream === video) videoTimeline else audioTimeline
        val timestamp = timeline.frameTimestamp(presentationUs ?: 0L, sendUs)
        val captureAgeMs = if (presentationUs != null &&
            kotlin.math.abs(sendUs - presentationUs) < 30_000_000L)
            ((sendUs - presentationUs) / 1_000L).toInt() else -1
        val packets = Array(count) { packetId ->
            val start = packetId * MAX_PAYLOAD
            val length = minOf(MAX_PAYLOAD, encrypted.size - start)
            ByteArray(19 + length).apply {
                this[0] = 0x80.toByte()
                this[1] = (stream.payloadType or if (packetId == count - 1) 0x80 else 0).toByte()
                put16(this, 2, stream.sequence++ and 0xffff)
                put32(this, 4, timestamp)
                put32(this, 8, stream.ssrc)
                this[12] = (0x40 or if (keyFrame) 0x80 else 0).toByte()
                this[13] = frameId.toByte()
                put16(this, 14, packetId)
                put16(this, 16, count - 1)
                this[18] = (if (keyFrame) frameId else frameId - 1).toByte()
                System.arraycopy(encrypted, start, this, 19, length)
            }
        }
        stream.saved[frameId and 255] = packets
        packets.forEach { packet ->
            synchronized(sendLock) {
                socket.send(DatagramPacket(packet, packet.size))
            }
            stream.packetsSent++
            stream.octetsSent += packet.size - 19
        }
        val now = SystemClock.elapsedRealtimeNanos()
        if (stream === video) {
            videoFramesInWindow++
            val elapsed = now - reportStartNs
            if (elapsed >= 5_000_000_000L) {
                val fps = videoFramesInWindow * 1_000_000_000L / elapsed
                DebugLog.write("Google Cast sender: ${fps}fps video, ${audioFramesInWindow.getAndSet(0)} audio frames in window; " +
                    "capture age video=${captureAgeMs}ms audio=${audioAgeMs.get()}ms; " +
                    "${stream.packetsSent} video and ${audio?.packetsSent ?: 0} audio packets total; " +
                    "feedback=${feedbackPackets.get()} NACK video=${video.nackRequests} audio=${audio?.nackRequests ?: 0}")
                videoFramesInWindow = 0
                reportStartNs = now
            }
        } else if (stream === audio) {
            audioFramesInWindow.incrementAndGet()
            audioAgeMs.set(captureAgeMs)
        }
        if (now - stream.lastReportNs >= 250_000_000L) sendReport(stream)
    }

    private fun sendReport(stream: Stream) {
        val packet = ByteArray(28)
        packet[0] = 0x80.toByte()
        packet[1] = 200.toByte()
        put16(packet, 2, 6)
        put32(packet, 4, stream.ssrc)
        val nowMs = System.currentTimeMillis()
        val ntpSeconds = nowMs / 1000 + 2_208_988_800L
        val ntpFraction = (nowMs % 1000) * 4_294_967_296L / 1000
        put32(packet, 8, ntpSeconds.toInt())
        put32(packet, 12, ntpFraction.toInt())
        val timeline = if (stream === video) videoTimeline else audioTimeline
        put32(packet, 16, timeline.reportTimestamp(System.nanoTime() / 1_000L))
        put32(packet, 20, stream.packetsSent.toInt())
        put32(packet, 24, stream.octetsSent.toInt())
        synchronized(sendLock) { socket.send(DatagramPacket(packet, packet.size)) }
        stream.lastReportNs = SystemClock.elapsedRealtimeNanos()
    }

    private fun startFeedback() {
        feedbackThread = Thread({
            val buffer = ByteArray(1500)
            while (!closed) {
                val packet = DatagramPacket(buffer, buffer.size)
                try { socket.receive(packet) }
                catch (_: java.net.SocketTimeoutException) { continue }
                catch (_: Exception) { break }
                feedbackPackets.incrementAndGet()
                parseFeedback(buffer, packet.length)
            }
        }, "mesh-cast-feedback").apply { isDaemon = true; start() }
    }

    private fun parseFeedback(data: ByteArray, length: Int) {
        var offset = 0
        while (offset + 4 <= length) {
            if ((data[offset].toInt() and 0xc0) != 0x80) return
            val type = data[offset + 1].toInt() and 255
            val size = 4 + get16(data, offset + 2) * 4
            if (size < 4 || offset + size > length) return
            if (type == 206 && (data[offset].toInt() and 31) == 1) onPictureLoss?.invoke()
            if (type == 204 && (data[offset].toInt() and 31) == 15 && size >= 20 &&
                data[offset + 12] == 'C'.code.toByte() && data[offset + 13] == 'A'.code.toByte() &&
                data[offset + 14] == 'S'.code.toByte() && data[offset + 15] == 'T'.code.toByte()) {
                val ssrc = get32(data, offset + 8)
                val stream = when (ssrc) { video.ssrc -> video; audio?.ssrc -> audio; else -> null }
                if (stream != null) {
                    stream.checkpoint = data[offset + 16].toInt() and 255
                    val losses = data[offset + 17].toInt() and 255
                    stream.nackRequests += losses
                    repeat(minOf(losses, (size - 20) / 4)) { index ->
                        val at = offset + 20 + index * 4
                        val frame = data[at].toInt() and 255
                        val packetId = get16(data, at + 1)
                        val bits = data[at + 3].toInt() and 255
                        val saved = stream.saved[frame] ?: return@repeat
                        if (packetId == 0xffff) saved.forEach(::resend)
                        else {
                            saved.getOrNull(packetId)?.let(::resend)
                            for (bit in 0..7) if ((bits and (1 shl bit)) != 0)
                                saved.getOrNull(packetId + bit + 1)?.let(::resend)
                        }
                    }
                }
            }
            offset += size
        }
    }

    private fun resend(data: ByteArray) = runCatching {
        synchronized(sendLock) { socket.send(DatagramPacket(data, data.size)) }
    }.getOrNull()

    override fun close() {
        if (closed) return
        closed = true
        socket.close()
        feedbackThread?.interrupt()
        // TLS close writes a Cast STOP packet and may flush the SSL socket. Android forbids
        // that network I/O on Main (including when Stop is tapped or the Activity is destroyed).
        Thread({ control.close() }, "mesh-cast-close").apply { isDaemon = true; start() }
    }
}

private fun put16(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value ushr 8).toByte()
    bytes[offset + 1] = value.toByte()
}

private fun put32(bytes: ByteArray, offset: Int, value: Int) {
    for (index in 0..3) bytes[offset + index] = (value ushr (24 - index * 8)).toByte()
}

private fun get16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 255) shl 8) or (bytes[offset + 1].toInt() and 255)

private fun get32(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() shl 24) or ((bytes[offset + 1].toInt() and 255) shl 16) or
        ((bytes[offset + 2].toInt() and 255) shl 8) or (bytes[offset + 3].toInt() and 255)

/** Convert an AVC length-prefixed access unit to Annex B only when the codec did not already
 * provide start codes. Cast Streaming's H.264 payload expects Annex B. */
private fun annexB(data: ByteArray): ByteArray {
    if (data.size < 5 || (data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte())))) return data
    val result = java.io.ByteArrayOutputStream(data.size + 16)
    var offset = 0
    while (offset + 4 <= data.size) {
        val length = get32(data, offset)
        offset += 4
        if (length <= 0 || offset + length > data.size) return data
        result.write(byteArrayOf(0, 0, 0, 1))
        result.write(data, offset, length)
        offset += length
    }
    return if (offset == data.size) result.toByteArray() else data
}
