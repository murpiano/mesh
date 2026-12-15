package com.mesh.cast

import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Serves exactly one user-selected file to exactly one receiver. No filesystem routes.
 * Temporary HTTP is required by the default Cast receiver; never expose tokens in logs. */
class CastMediaServer(bindAddress: InetAddress, private val receiver: InetAddress,
    private val size: Long, private val mime: String, private val open: () -> InputStream) : AutoCloseable {
    init {
        require(size > 0) { "Select a non-empty local file with a known size." }
        require(mime.matches(Regex("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+"))) { "Invalid media type." }
    }
    private val token = UUID.randomUUID().toString()
    private val server = ServerSocket(0, 4, bindAddress)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, ArrayBlockingQueue(4))
    @Volatile private var closed = false
    val url: String = "http://${if (bindAddress.hostAddress!!.contains(':')) "[${bindAddress.hostAddress}]" else bindAddress.hostAddress}:${server.localPort}/$token"

    fun start() {
        Thread({
            while (!closed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                clients.add(socket)
                if (closed) { clients.remove(socket); socket.close(); break }
                try { workers.execute {
                    try { socket.use { serve(it) } } catch (_: Exception) { /* request/socket ended */ }
                    finally { clients.remove(socket) }
                } } catch (_: Exception) { clients.remove(socket); socket.close() }
            }
        }, "cast-media-http").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream().buffered()
        fun respond(status: String, length: Long, extra: String = "") {
            output.write(("HTTP/1.1 $status\r\nContent-Length: $length\r\n" +
                "Connection: close\r\nCache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Range, Accept-Ranges\r\n" +
                extra + "\r\n").toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        if (socket.inetAddress != receiver) { respond("403 Forbidden", 0); return }
        val request = readLine(input)?.split(' ') ?: return
        if (request.size != 3 || request[1] != "/$token") { respond("404 Not Found", 0); return }
        var range: String? = null
        var headerBytes = 0
        var headerCount = 0
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            headerBytes += line.length
            if (++headerCount > 40 || headerBytes > 16_384) { respond("431 Request Header Fields Too Large", 0); return }
            if (line.startsWith("Range:", ignoreCase = true)) {
                if (range != null) { respond("400 Bad Request", 0); return }
                range = line.substringAfter(':').trim()
            }
        }
        val method = request[0]
        if (method == "OPTIONS") {
            respond("204 No Content", 0, "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: Range\r\n"); return
        }
        if (method != "GET" && method != "HEAD") { respond("405 Method Not Allowed", 0); return }
        val selected = byteRange(range, size)
        if (selected == null) { respond("416 Range Not Satisfiable", 0, "Content-Range: bytes */$size\r\n"); return }
        val count = selected.last - selected.first + 1
        val headers = "Content-Type: $mime\r\nAccept-Ranges: bytes\r\n" +
            if (range != null) "Content-Range: bytes ${selected.first}-${selected.last}/$size\r\n" else ""
        if (method == "HEAD") { respond(if (range == null) "200 OK" else "206 Partial Content", count, headers); return }
        val source = try { open() } catch (_: Exception) { respond("503 Service Unavailable", 0); return }
        source.use {
            var skip = selected.first
            while (skip > 0 && !closed) {
                val skipped = it.skip(skip)
                if (skipped > 0) skip -= skipped
                else { if (it.read() < 0) throw EOFException(); skip-- }
            }
            respond(if (range == null) "200 OK" else "206 Partial Content", count, headers)
            val buffer = ByteArray(64 * 1024)
            var remaining = count
            while (remaining > 0 && !closed) {
                val n = it.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n < 0) throw EOFException()
                if (n == 0) continue
                output.write(buffer, 0, n); remaining -= n
            }
            output.flush()
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }; clients.clear()
        workers.shutdownNow()
    }

    companion object {
        internal fun byteRange(header: String?, size: Long): LongRange? {
            if (size <= 0) return null
            if (header == null) return 0L..size - 1
            val match = Regex("bytes=([0-9]*)-([0-9]*)").matchEntire(header) ?: return null
            val first = match.groupValues[1]; val last = match.groupValues[2]
            if (first.isEmpty()) {
                val suffix = last.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - minOf(size, suffix))..size - 1
            }
            val start = first.toLongOrNull()?.takeIf { it < size } ?: return null
            val end = if (last.isEmpty()) size - 1 else last.toLongOrNull() ?: return null
            if (end < start) return null
            return start..minOf(end, size - 1)
        }

        private fun readLine(input: InputStream): String? {
            val line = StringBuilder()
            while (line.length < 4096) {
                val b = input.read()
                if (b < 0) return null
                if (b == 10) return line.toString().removeSuffix("\r")
                line.append(b.toChar())
            }
            throw java.io.IOException("HTTP line too long.")
        }
    }
}
