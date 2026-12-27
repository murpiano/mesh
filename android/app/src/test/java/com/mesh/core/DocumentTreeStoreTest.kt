package com.mesh.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files

class DocumentTreeStoreTest {
    private class Tree : DocumentTreeAccess {
        data class Node(var doc: TreeDocument, val parent: String, var bytes: ByteArray = byteArrayOf())
        override val rootId = "root"
        val nodes = linkedMapOf(rootId to Node(TreeDocument(rootId, "mesh-TV", true, 0, 1), ""))
        var sequence = 1
        var failFinalRename = false
        override fun stat(id: String) = nodes.getValue(id).doc
        override fun children(id: String) = nodes.values.filter { it.parent == id }.map { it.doc }
        override fun create(parent: String, name: String, directory: Boolean): TreeDocument {
            check(nodes.getValue(parent).doc.directory)
            check(children(parent).none { it.name == name })
            val id = (++sequence).toString()
            val doc = TreeDocument(id, name, directory, 0, sequence.toLong())
            nodes[id] = Node(doc, parent)
            return doc
        }
        override fun rename(id: String, name: String): TreeDocument {
            val node = nodes.getValue(id)
            if (failFinalRename && node.doc.name.startsWith(".mesh-upload-")) throw IOException("Provider rename failed")
            check(children(node.parent).none { it.name == name })
            node.doc = node.doc.copy(name = name)
            return node.doc
        }
        override fun delete(id: String) {
            children(id).forEach { delete(it.id) }
            nodes.remove(id)
        }
        override fun read(id: String, offset: Long, count: Int) =
            nodes.getValue(id).bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        override fun write(id: String) = object : ByteArrayOutputStream() {
            override fun close() {
                val node = nodes.getValue(id)
                node.bytes = toByteArray()
                node.doc = node.doc.copy(size = size().toLong(), modified = (++sequence).toLong())
                super.close()
            }
        }
    }
    private fun endpoint(store: ExplorerBackend) = ExplorerEndpoint { store.execute(it) }
    private suspend fun write(ep: ExplorerEndpoint, name: String, value: String, version: String = "missing") =
        ExplorerFiles.write(ep, "/mesh-TV", name, value.toByteArray().size.toLong(), version, value.byteInputStream())

    @Test fun `writes and reads only inside the granted shared directory`() = runBlocking {
        val tree = Tree(); val store = DocumentTreeStore(tree, "mesh-TV"); val ep = endpoint(store)
        val file = write(ep, "score.pdf", "sheet")
        val bytes = ByteArrayOutputStream()
        ExplorerFiles.readTo(ep, file, bytes)
        assertEquals("sheet", bytes.toString())
        assertEquals(listOf("mesh-TV"), ExplorerFiles.list(ep, "").entries.map { it.name })
        for (path in listOf("/other", "/mesh-TV/../private", "content://provider/secret", "/mesh-TV//file")) {
            assertTrue(store.execute(ExplorerPacket(op = ExplorerOp.LIST, path = path)).error.isNotEmpty())
        }
        assertEquals(2, tree.nodes.size)
        store.dispose()
    }

    @Test fun `incomplete transfer and stale overwrite leave the original intact`() = runBlocking {
        val tree = Tree(); val store = DocumentTreeStore(tree, "mesh-TV"); val ep = endpoint(store)
        val original = write(ep, "score.pdf", "original")
        val begun = ep.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = "/mesh-TV",
            target = "score.pdf", version = original.version, size = 10))
        assertTrue(store.execute(ExplorerPacket(op = ExplorerOp.COMMIT, path = begun.target)).error.isNotEmpty())
        assertEquals(listOf("score.pdf"), ExplorerFiles.list(ep, "/mesh-TV").entries.map { it.name })
        ep.request(ExplorerPacket(op = ExplorerOp.ABORT, path = begun.target))
        assertTrue(store.execute(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = "/mesh-TV",
            target = "score.pdf", version = "stale", size = 1)).error.isNotEmpty())
        assertEquals("original", String(tree.nodes.values.single { it.doc.name == "score.pdf" }.bytes))
        store.dispose()
        assertEquals(2, tree.nodes.size)
    }

    @Test fun `replacement stages content and restores original if provider rename fails`() = runBlocking {
        val tree = Tree(); val store = DocumentTreeStore(tree, "mesh-TV"); val ep = endpoint(store)
        val original = write(ep, "score.pdf", "original")
        tree.failFinalRename = true
        try { write(ep, "score.pdf", "new", original.version); fail("Rename failure was ignored") }
        catch (_: IOException) { }
        assertEquals("original", String(tree.nodes.values.single { it.doc.name == "score.pdf" }.bytes))
        assertEquals(2, tree.nodes.size)
        tree.failFinalRename = false
        val updated = write(ep, "score.pdf", "replacement", original.version)
        assertEquals(11L, updated.size)
        assertEquals(2, tree.nodes.size)
        store.dispose()
    }

    @Test fun `shared root cannot be renamed or deleted and invalid names create nothing`() = runBlocking {
        val tree = Tree(); val store = DocumentTreeStore(tree, "mesh-TV")
        for (op in listOf(ExplorerOp.DELETE, ExplorerOp.RENAME)) {
            assertTrue(store.execute(ExplorerPacket(op = op, path = "/mesh-TV",
                target = "new", version = tree.stat(tree.rootId).version, size = 1)).error.isNotEmpty())
        }
        for (name in listOf("..", "../escape", "a/b", "a\\b", "", "a\u0000")) {
            assertTrue(store.execute(ExplorerPacket(op = ExplorerOp.MKDIR, path = "/mesh-TV", target = name)).error.isNotEmpty())
        }
        assertEquals(1, tree.nodes.size)
        store.dispose()
    }

    @Test fun `mirror copies nested documents both ways and keeps conflicts`() = runBlocking {
        val tree = Tree(); val docs = DocumentTreeStore(tree, "mesh-TV")
        val base = Files.createTempDirectory("mesh-tree-mirror").toFile()
        try {
            val remoteFolder = java.io.File(base, "mesh-TV").apply { mkdir() }
            java.io.File(remoteFolder, "sub").mkdir()
            java.io.File(remoteFolder, "sub/score.pdf").writeText("initial")
            val remoteStore = ExplorerStore(listOf(remoteFolder)); val remote = endpoint(remoteStore)
            val state = java.io.File(base, "state")
            FolderMirror("peer", "TV", state, remote, docs.rootPath, docs).use { mirror ->
                mirror.sync()
                assertTrue(tree.nodes.values.any { it.doc.name == "score.pdf" })
                val ep = endpoint(docs)
                write(ep, "local.txt", "from TV")
                mirror.sync()
                assertEquals("from TV", java.io.File(remoteFolder, "local.txt").readText())
                val local = ExplorerFiles.list(ep, "/mesh-TV/sub").entries.single()
                ExplorerFiles.write(ep, "/mesh-TV/sub", "score.pdf", 8, local.version, "TV edits".byteInputStream())
                java.io.File(remoteFolder, "sub/score.pdf").writeText("phone edits")
                mirror.sync()
                assertTrue(tree.nodes.values.any { it.doc.name.contains("conflict") && String(it.bytes) == "TV edits" })
                assertEquals("phone edits", String(tree.nodes.values.single { it.doc.name == "score.pdf" }.bytes))
            }
            docs.dispose(); remoteStore.dispose()
        } finally { base.deleteRecursively() }
    }
}
