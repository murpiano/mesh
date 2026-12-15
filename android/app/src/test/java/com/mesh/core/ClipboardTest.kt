package com.mesh.core

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*

class ClipboardTest {
    @Test fun `wire fixture matches Windows and Unicode survives`() {
        val out = ByteArrayOutputStream()
        MeshMessage.write(DataOutputStream(out), ClipboardMessage(ClipboardPacket("q", true, "Hi")))
        assertEquals("0D00000001710100000002486900000000", out.toByteArray().joinToString("") { "%02X".format(it.toInt() and 255) })
        for (text in listOf("Hi", "Буфер 👋\nстрока", "")) {
            out.reset(); val packet = ClipboardPacket("q", true, text)
            MeshMessage.write(DataOutputStream(out), ClipboardMessage(packet))
            assertEquals(packet, (MeshMessage.read(DataInputStream(ByteArrayInputStream(out.toByteArray()))) as ClipboardMessage).packet)
        }
    }
    @Test fun `invalid lengths and flags are rejected`() {
        for (hex in listOf("0D000000017101FFFFFFFF", "0D00000001710100100001", "0D00000001710200000000")) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            assertThrows(IOException::class.java) { MeshMessage.read(DataInputStream(ByteArrayInputStream(bytes))) }
        }
    }
    @Test fun `invalid outbound data never writes a partial frame`() {
        val bytes = ByteArrayOutputStream(); val out = DataOutputStream(bytes)
        assertThrows(IOException::class.java) { MeshMessage.write(out, ClipboardMessage(ClipboardPacket("q", true, "x".repeat(ClipboardProtocol.MAX_TEXT_BYTES + 1)))) }
        assertThrows(IOException::class.java) { MeshMessage.write(out, ClipboardMessage(ClipboardPacket("q", text = "bad request"))) }
        assertEquals(0, bytes.size())
    }
    @Test fun `both sides request explicitly and foreground errors propagate`() = runBlocking {
        lateinit var a: ClipboardPeer; lateinit var b: ClipboardPeer
        a = ClipboardPeer({ b.receive(it) }, { "PC text" })
        b = ClipboardPeer({ a.receive(it) }, { "Телефон" })
        a.use { b.use { assertEquals("Телефон", a.request()); assertEquals("PC text", b.request()) } }
        lateinit var caller: ClipboardPeer
        val phone = ClipboardPeer({ caller.receive(it) }, { throw IOException("Open Mesh on the phone.") })
        caller = ClipboardPeer({ phone.receive(it) }, { "unused" })
        caller.use { phone.use {
            try { caller.request(); fail("Expected a foreground error") }
            catch (e: IOException) { assertEquals("Open Mesh on the phone.", e.message) }
        } }
    }
    @Test fun `late reply cannot fulfil another request and close cancels pending`() = runBlocking {
        val peer = ClipboardPeer({}, { "unused" })
        val pending = async { runCatching { peer.request() } }
        yield()
        peer.receive(ClipboardPacket("wrong-id", true, "must not be copied"))
        assertFalse(pending.isCompleted)
        peer.close()
        assertTrue(pending.await().exceptionOrNull() is IOException)
    }
}
