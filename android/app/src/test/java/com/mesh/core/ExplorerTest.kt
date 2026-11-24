package com.mesh.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest

class ExplorerTest {
    private suspend fun testStore(test: suspend (File, ExplorerStore, ExplorerEndpoint) -> Unit) {
        val root = Files.createTempDirectory("mesh-explorer-test-").toFile()
        val store = ExplorerStore(listOf(root)); val endpoint = ExplorerEndpoint { store.execute(it) }
        try { test(root, store, endpoint) } finally { store.dispose(); root.deleteRecursively() }
    }
    @Test fun `unicode and binary protocol round trip`() {
        val p = ExplorerPacket("request-1", ExplorerOp.WRITE, true, "/папка", "target", 42, 123, "version", byteArrayOf(0, 1, -1), listOf(ExplorerEntry("файл.txt", "/папка/файл.txt", false, 3, 1234567890, "v1")))
        val bytes = ByteArrayOutputStream(); MeshMessage.write(DataOutputStream(bytes), ExplorerMessage(p))
        assertEquals("CwAAAJUFAQAAAAlyZXF1ZXN0LTEAAAALL9C/0LDQv9C60LAAAAAGdGFyZ2V0AAAAAAAAACoAAAAAAAAAewAAAAd2ZXJzaW9uAAAAAAAAAAMAAf8AAAABAAAADNGE0LDQudC7LnR4dAAAABgv0L/QsNC/0LrQsC/RhNCw0LnQuy50eHQAAAAAAAAAAAMAAAAASZYC0gAAAAJ2MQ==", java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()))
        val r = (MeshMessage.read(DataInputStream(ByteArrayInputStream(bytes.toByteArray()))) as ExplorerMessage).packet
        assertEquals(p.id, r.id); assertEquals(p.path, r.path); assertEquals(p.entries, r.entries); assertEquals(p.op, r.op); assertArrayEquals(p.data, r.data)
    }
    @Test fun `hostile lengths rejected before allocation`() {
        for (size in listOf(-1, ExplorerProtocol.MAX_PACKET_BYTES + 1)) {
            val out = ByteArrayOutputStream(); DataOutputStream(out).writeInt(size)
            assertThrows(IOException::class.java) { ExplorerProtocol.read(DataInputStream(ByteArrayInputStream(out.toByteArray()))) }
        }
    }
    @Test fun `partial and stale writes preserve original`() = runBlocking { testStore { root, _, e ->
        val file = File(root, "note.txt"); file.writeText("old")
        val old = e.request(ExplorerPacket(op = ExplorerOp.STAT, path = file.path)).entries.single()
        var begun = e.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = root.path, target = file.name, size = 6, version = old.version))
        e.request(ExplorerPacket(op = ExplorerOp.WRITE, path = begun.target, data = "new".toByteArray()))
        assertEquals("old", file.readText())
        assertTrue(e.runCatching { request(ExplorerPacket(op = ExplorerOp.COMMIT, path = begun.target)) }.isFailure)
        e.request(ExplorerPacket(op = ExplorerOp.ABORT, path = begun.target))
        assertTrue(root.listFiles()!!.none { it.name.startsWith(".mesh-upload-") })
        begun = e.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = root.path, target = file.name, size = 3, version = old.version))
        e.request(ExplorerPacket(op = ExplorerOp.WRITE, path = begun.target, data = "new".toByteArray()))
        file.writeText("external edit")
        assertTrue(e.runCatching { request(ExplorerPacket(op = ExplorerOp.COMMIT, path = begun.target)) }.isFailure)
        e.request(ExplorerPacket(op = ExplorerOp.ABORT, path = begun.target))
        assertEquals("external edit", file.readText())
    } }
    @Test fun `paged listing create rename read delete`() = runBlocking { testStore { root, _, e ->
        repeat(270) { File(root, "file-$it").writeText("a") }
        assertEquals(270, ExplorerFiles.list(e, root.path).entries.size)
        val dir = e.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = root.path, target = "папка"))
        val file = ExplorerFiles.write(e, dir.path, "note.txt", 5, "missing", ByteArrayInputStream("hello".toByteArray()))
        assertEquals("hello", ExplorerFiles.decodeText(ExplorerFiles.readAll(e, file)))
        val renamed = e.request(ExplorerPacket(op = ExplorerOp.RENAME, path = file.path, target = "new.txt", version = file.version))
        e.request(ExplorerPacket(op = ExplorerOp.DELETE, path = renamed.path, version = renamed.entries.single().version))
        val current = e.request(ExplorerPacket(op = ExplorerOp.STAT, path = dir.path)).entries.single()
        e.request(ExplorerPacket(op = ExplorerOp.DELETE, path = current.path, version = current.version))
        assertFalse(File(dir.path).exists())
    } }
    @Test fun `large recursive move is byte exact`() = runBlocking { testStore { root, _, _ ->
        val a = File(root, "source").apply { mkdir() }; val b = File(root, "destination").apply { mkdir() }
        val nested = File(a, "folder/nested").apply { mkdirs() }
        val bytes = ByteArray(3 * 1024 * 1024 + 7).apply { java.util.Random(42).nextBytes(this) }; File(nested, "large.bin").writeBytes(bytes)
        val sa = ExplorerStore(listOf(a)); val sb = ExplorerStore(listOf(b)); val ea = ExplorerEndpoint { sa.execute(it) }; val eb = ExplorerEndpoint { sb.execute(it) }
        try {
            ExplorerFiles.copy(ea, ExplorerFiles.list(ea, a.path).entries.single(), eb, b.path, { true }, { _, _, _ -> }, move = true)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes), MessageDigest.getInstance("SHA-256").digest(File(b, "folder/nested/large.bin").readBytes()))
            assertEquals(0, a.list()!!.size); assertTrue(b.walk().none { it.name.startsWith(".mesh-upload-") })
        } finally { sa.dispose(); sb.dispose() }
    } }
    @Test fun `traversal symlinks and nonempty nonrecursive deletion rejected`() = runBlocking { testStore { root, _, e ->
        assertTrue(e.runCatching { request(ExplorerPacket(path = root.parent!!)) }.isFailure)
        assertTrue(e.runCatching { request(ExplorerPacket(op = ExplorerOp.MKDIR, path = root.path, target = "../escape")) }.isFailure)
        val dir = File(root, "nested").apply { mkdir() }; File(dir, "keep").writeText("keep")
        val entry = e.request(ExplorerPacket(op = ExplorerOp.STAT, path = dir.path)).entries.single()
        assertTrue(e.runCatching { request(ExplorerPacket(op = ExplorerOp.DELETE, path = dir.path, version = entry.version)) }.isFailure)
        assertTrue(File(dir, "keep").exists())
        val link = File(root, "link"); Files.createSymbolicLink(link.toPath(), root.parentFile!!.toPath())
        assertTrue(e.runCatching { request(ExplorerPacket(path = link.path)) }.isFailure); Files.delete(link.toPath())
    } }
    @Test fun `disposing removes unfinished uploads`() = runBlocking { testStore { root, store, e ->
        e.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = root.path, target = "large.bin", size = 1000, version = "missing"))
        store.dispose(); assertEquals(0, root.list()!!.size)
    } }
    @Test fun `missing phone permission is actionable`() = runBlocking {
        val root = Files.createTempDirectory("mesh-permission-test-").toFile(); val store = ExplorerStore(listOf(root)) { false }
        try { assertTrue(store.execute(ExplorerPacket()).error.contains("allow file access")) } finally { store.dispose(); root.delete() }
    }
}
