package com.mesh.cast

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class CastMediaServerTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val content = "0123456789".toByteArray()
    private fun server(receiver: InetAddress = local, opened: AtomicInteger = AtomicInteger()) =
        CastMediaServer(local, receiver, content.size.toLong(), "video/mp4") {
            opened.incrementAndGet(); ByteArrayInputStream(content)
        }.also { it.start() }

    private fun request(server: CastMediaServer, method: String = "GET", headers: String = "", path: String? = null): String {
        val uri = URI(server.url)
        return Socket(local, uri.port).use {
            it.soTimeout = 3000
            it.getOutputStream().write(("$method ${path ?: uri.path} HTTP/1.1\r\nHost: localhost\r\n$headers\r\n").toByteArray())
            it.getInputStream().readBytes().toString(Charsets.US_ASCII)
        }
    }

    @Test fun `selected file supports full get head ranges and CORS`() {
        server().use {
            val full = request(it)
            assertTrue(full.startsWith("HTTP/1.1 200 OK"))
            assertEquals("0123456789", full.substringAfter("\r\n\r\n"))
            assertEquals("", request(it, "HEAD").substringAfter("\r\n\r\n"))
            val part = request(it, headers = "Range: bytes=2-5\r\n")
            assertTrue(part.startsWith("HTTP/1.1 206"))
            assertTrue(part.contains("Content-Range: bytes 2-5/10"))
            assertEquals("2345", part.substringAfter("\r\n\r\n"))
            assertEquals("789", request(it, headers = "Range: bytes=-3\r\n").substringAfter("\r\n\r\n"))
            assertTrue(request(it, "OPTIONS").contains("Access-Control-Allow-Headers: Range"))
        }
    }

    @Test fun `invalid token path methods ranges and other clients never open the file`() {
        val opened = AtomicInteger()
        server(opened = opened).use {
            assertTrue(request(it, path = "/wrong").startsWith("HTTP/1.1 404"))
            assertTrue(request(it, path = "/../private").startsWith("HTTP/1.1 404"))
            assertTrue(request(it, "POST").startsWith("HTTP/1.1 405"))
            assertTrue(request(it, headers = "Range: bytes=20-30\r\n").startsWith("HTTP/1.1 416"))
            assertTrue(request(it, headers = "Range: bytes=0-1\r\nRange: bytes=2-3\r\n").startsWith("HTTP/1.1 400"))
        }
        server(InetAddress.getByName("127.0.0.2"), opened).use {
            assertTrue(request(it).startsWith("HTTP/1.1 403"))
        }
        assertEquals(0, opened.get())
    }

    @Test fun `range parser rejects overflow and multiple ranges and clamps valid requests`() {
        for (range in listOf("bytes=-0", "bytes=-", "bytes=9-3", "bytes=10-", "bytes=0-1,4-5",
            "bytes=99999999999999999999-", "items=0-1", "bytes=+1-4")) {
            assertNull(range, CastMediaServer.byteRange(range, 10))
        }
        assertEquals(2L..9L, CastMediaServer.byteRange("bytes=2-999", 10))
        assertEquals(0L..9L, CastMediaServer.byteRange("bytes=-999", 10))
        assertEquals(9L..9L, CastMediaServer.byteRange("bytes=9-", 10))
        assertNull(CastMediaServer.byteRange(null, 0))
    }

    @Test fun `closing revokes URL and closes waiting clients`() {
        val server = server()
        val uri = URI(server.url)
        val socket = Socket(local, uri.port)
        socket.soTimeout = 3000
        socket.getOutputStream().write("GET ".toByteArray())
        server.close()
        socket.use {
            try { assertEquals(-1, it.getInputStream().read()) } catch (_: java.net.SocketException) { }
        }
        assertThrows(java.io.IOException::class.java) { Socket(local, uri.port).close() }
    }

    @Test fun `missing selected file returns service unavailable`() {
        CastMediaServer(local, local, 10, "video/mp4") { throw java.io.IOException("missing") }.use {
            it.start()
            assertTrue(request(it).startsWith("HTTP/1.1 503"))
        }
    }
}
