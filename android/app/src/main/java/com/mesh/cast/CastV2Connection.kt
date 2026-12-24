package com.mesh.cast

import com.mesh.core.DebugLog
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** A CASTV2 connection to a user-selected Cast route. The device's private-CA certificate
 * cannot be checked against Android's public trust store; the connection is encrypted but the
 * receiver identity is the IP supplied by Google Cast discovery, not the TLS certificate. */
internal class CastV2Connection private constructor(private val socket: SSLSocket) : AutoCloseable {
    private val input = DataInputStream(socket.inputStream)
    private val output = DataOutputStream(socket.outputStream)
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private var requestId = 0
    private var seqNum = 0
    private var appSessionId: String? = null
    private var background: Thread? = null
    private var heartbeat: Thread? = null

    companion object {
        const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val WEBRTC = "urn:x-cast:com.google.cast.webrtc"
        const val MIRRORING_APP = "0F5096E8"

        fun open(host: String): CastV2Connection {
            val address = java.net.InetAddress.getByName(host)
            require(!address.isAnyLocalAddress && !address.isLoopbackAddress) { "Invalid Cast receiver address." }
            val tcp = Socket()
            tcp.connect(InetSocketAddress(address, 8009), 8_000)
            tcp.tcpNoDelay = true
            tcp.soTimeout = 20_000
            try {
                val context = SSLContext.getInstance("TLS")
                context.init(null, arrayOf<TrustManager>(object : X509TrustManager {
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                }), SecureRandom())
                val ssl = context.socketFactory.createSocket(tcp, host, 8009, true) as SSLSocket
                ssl.startHandshake()
                return CastV2Connection(ssl).also { it.connectTo("receiver-0") }
            } catch (failure: Exception) {
                tcp.close()
                throw failure
            }
        }
    }

    fun launchMirroring(): String {
        val reply = request("receiver-0", RECEIVER, JSONObject()
            .put("type", "LAUNCH").put("appId", MIRRORING_APP))
        val type = reply.optString("type")
        if (type == "LAUNCH_ERROR" || type == "INVALID_REQUEST")
            throw IOException("TV rejected screen mirroring: ${reply.optString("reason", type)}")
        val apps = reply.optJSONObject("status")?.optJSONArray("applications")
        val app = (0 until (apps?.length() ?: 0)).mapNotNull { apps?.optJSONObject(it) }
            .firstOrNull { it.optString("appId").equals(MIRRORING_APP, true) }
            ?: throw IOException("TV did not start its screen receiver.")
        val namespaces = app.optJSONArray("namespaces")
        if ((0 until (namespaces?.length() ?: 0)).none {
                namespaces?.optJSONObject(it)?.optString("name") == WEBRTC
            }) throw IOException("This TV has no Cast Streaming receiver.")
        val transportId = app.optString("transportId")
        if (transportId.isBlank()) throw IOException("TV did not provide a Cast transport.")
        appSessionId = app.optString("sessionId")
        connectTo(transportId)
        return transportId
    }

    fun offer(destination: String, payload: JSONObject): JSONObject = request(destination, WEBRTC, payload, true)

    private fun connectTo(destination: String) = send(destination, CONNECTION, JSONObject()
        .put("type", "CONNECT").put("userAgent", "Mesh").put("connType", 0)
        .put("origin", JSONObject()))

    private fun request(destination: String, namespace: String, payload: JSONObject,
                        streaming: Boolean = false): JSONObject {
        val number = if (streaming) ++seqNum else ++requestId
        payload.put(if (streaming) "seqNum" else "requestId", number)
        send(destination, namespace, payload)
        while (true) {
            val message = read() ?: throw EOFException("TV closed the Cast connection.")
            if (message.first == HEARTBEAT) {
                if (message.second.optString("type") == "PING")
                    send("receiver-0", HEARTBEAT, JSONObject().put("type", "PONG"))
                continue
            }
            if (message.first == namespace &&
                message.second.optInt(if (streaming) "seqNum" else "requestId", -1) == number)
                return message.second
        }
    }

    fun startKeepAlive(onFailure: (String) -> Unit) {
        socket.soTimeout = 7_000
        background = Thread({
            try {
                while (!closed.get()) {
                    val message = try { read() } catch (_: java.net.SocketTimeoutException) { continue }
                        ?: throw EOFException("TV closed the Cast connection.")
                    if (message.first == HEARTBEAT && message.second.optString("type") == "PING")
                        send("receiver-0", HEARTBEAT, JSONObject().put("type", "PONG"))
                    if (message.first == RECEIVER) {
                        val apps = message.second.optJSONObject("status")?.optJSONArray("applications")
                        val appIds = (0 until (apps?.length() ?: 0)).mapNotNull { index ->
                            apps?.optJSONObject(index)?.optString("appId")?.takeIf { it.isNotBlank() }
                        }
                        DebugLog.write("Cast receiver: ${message.second.optString("type")} apps=$appIds")
                    } else if (message.first == WEBRTC) {
                        DebugLog.write("Cast streaming control: ${message.second.optString("type")}")
                    }
                }
            } catch (failure: Exception) {
                DebugLog.write("Cast control closed: ${failure.javaClass.simpleName}: ${failure.message}")
                if (!closed.get()) onFailure(failure.message ?: "Cast connection closed.")
            }
        }, "mesh-cast-control").apply { isDaemon = true; start() }
        heartbeat = Thread({
            try {
                while (!closed.get()) {
                    Thread.sleep(5_000)
                    if (!closed.get()) send("receiver-0", HEARTBEAT, JSONObject().put("type", "PING"))
                }
            } catch (_: Exception) { /* the control reader reports the disconnect */ }
        }, "mesh-cast-heartbeat").apply { isDaemon = true; start() }
    }

    fun send(destination: String, namespace: String, payload: JSONObject) {
        if (closed.get()) throw IOException("Cast connection is closed.")
        val body = ByteArrayOutputStream().apply {
            writeVarintField(this, 1, 0)
            writeStringField(this, 2, "sender-0")
            writeStringField(this, 3, destination)
            writeStringField(this, 4, namespace)
            writeVarintField(this, 5, 0)
            writeStringField(this, 6, payload.toString())
        }.toByteArray()
        synchronized(writeLock) { output.writeInt(body.size); output.write(body); output.flush() }
    }

    private fun read(): Pair<String, JSONObject>? {
        val size = try { input.readInt() } catch (_: EOFException) { return null }
        if (size <= 0 || size > 1_048_576) throw IOException("Invalid Cast message length $size.")
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val source = ByteArrayInputStream(bytes)
        var namespace = ""
        var json = ""
        while (source.available() > 0) {
            val tag = readVarint(source).toInt()
            when (tag and 7) {
                0 -> readVarint(source)
                2 -> {
                    val length = readVarint(source).toInt()
                    if (length < 0 || length > source.available()) throw IOException("Invalid Cast field length.")
                    val value = ByteArray(length)
                    if (source.read(value) != length) throw EOFException()
                    when (tag ushr 3) {
                        4 -> namespace = String(value, StandardCharsets.UTF_8)
                        6 -> json = String(value, StandardCharsets.UTF_8)
                    }
                }
                1 -> source.skip(8)
                5 -> source.skip(4)
                else -> throw IOException("Invalid Cast wire type.")
            }
        }
        return namespace to try { JSONObject(json) } catch (_: Exception) { JSONObject() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        appSessionId?.takeIf { it.isNotBlank() }?.let { session ->
            runCatching {
                val payload = JSONObject().put("type", "STOP").put("sessionId", session)
                    .put("requestId", ++requestId)
                val body = ByteArrayOutputStream().apply {
                    writeVarintField(this, 1, 0)
                    writeStringField(this, 2, "sender-0")
                    writeStringField(this, 3, "receiver-0")
                    writeStringField(this, 4, RECEIVER)
                    writeVarintField(this, 5, 0)
                    writeStringField(this, 6, payload.toString())
                }.toByteArray()
                synchronized(writeLock) { output.writeInt(body.size); output.write(body); output.flush() }
            }
        }
        socket.close()
        heartbeat?.interrupt()
    }
}

private fun writeVarintField(out: ByteArrayOutputStream, field: Int, value: Long) {
    writeVarint(out, (field * 8).toLong())
    writeVarint(out, value)
}

private fun writeStringField(out: ByteArrayOutputStream, field: Int, value: String) {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    writeVarint(out, (field * 8 + 2).toLong())
    writeVarint(out, bytes.size.toLong())
    out.write(bytes)
}

private fun writeVarint(out: ByteArrayOutputStream, input: Long) {
    var value = input
    while (value >= 128) {
        out.write(((value and 127) or 128).toInt())
        value = value ushr 7
    }
    out.write(value.toInt())
}

private fun readVarint(input: ByteArrayInputStream): Long {
    var value = 0L
    for (shift in 0..63 step 7) {
        val next = input.read()
        if (next < 0) throw EOFException()
        value = value or ((next and 127).toLong() shl shift)
        if ((next and 128) == 0) return value
    }
    throw IOException("Invalid Cast varint.")
}
