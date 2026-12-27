package com.mesh.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class DownloadsTreeTest {
    @get:Rule val temp = TemporaryFolder()
    private class Downloads : DownloadsAccess {
        val rows = linkedMapOf<String, DownloadItem>()
        val content = mutableMapOf<String, ByteArray>()
        val pending = mutableMapOf<String, Boolean>()
        val pruned = mutableListOf<String>()
        var sequence = 0
        override fun items() = rows.values.toList()
        override fun insert(path: String, name: String, pending: Boolean): DownloadItem {
            val id = (++sequence).toString()
            return DownloadItem(id, path, name, 0, sequence.toLong()).also {
                rows[id] = it; content[id] = byteArrayOf(); this.pending[id] = pending
            }
        }
        override fun move(id: String, path: String, name: String, pending: Boolean) {
            rows[id] = rows.getValue(id).copy(path = path, name = name)
            this.pending[id] = pending
        }
        override fun delete(id: String) { rows.remove(id); content.remove(id); pending.remove(id) }
        override fun pruneEmptyDirectory(path: String) { pruned += path }
        override fun size(id: String) = content.getValue(id).size.toLong()
        override fun read(id: String, offset: Long, count: Int) = content.getValue(id).copyOfRange(offset.toInt(), offset.toInt() + count)
        override fun write(id: String) = object : ByteArrayOutputStream() {
            override fun close() {
                content[id] = toByteArray()
                rows[id] = rows.getValue(id).copy(size = size().toLong(), modified = (++sequence).toLong())
                super.close()
            }
        }
    }
    private fun endpoint(store: ExplorerBackend) = ExplorerEndpoint { store.execute(it) }

    @Test fun publishesOnlyCompletedFilesAndKeepsEmptyFolders() = runBlocking {
        val access = Downloads(); val tree = DownloadsTree(access, "mesh-TV")
        tree.ensureRoot()
        val store = DocumentTreeStore(tree, tree.folderName); val ep = endpoint(store)
        val dir = ep.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = store.rootPath, target = "scores")).path
        assertEquals(listOf("scores"), ExplorerFiles.list(ep, store.rootPath).entries.map { it.name })
        val started = ep.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = dir, target = "note.pdf", size = 5, version = "missing"))
        assertTrue(access.pending.values.any { it })
        assertTrue(ExplorerFiles.list(ep, dir).entries.isEmpty())
        ep.request(ExplorerPacket(op = ExplorerOp.WRITE, path = started.target, data = "notes".toByteArray()))
        val saved = ep.request(ExplorerPacket(op = ExplorerOp.COMMIT, path = started.target)).entries.single()
        assertFalse(access.pending.values.any { it })
        assertEquals("Download/Mesh/mesh-TV/scores/", access.rows.values.single { it.name == "note.pdf" }.path)
        assertEquals("notes", ExplorerFiles.readAll(ep, saved).toString(Charsets.UTF_8))
        val updated = ExplorerFiles.write(ep, dir, "note.pdf", 3, saved.version, "new".byteInputStream())
        assertEquals("new", ExplorerFiles.readAll(ep, updated).toString(Charsets.UTF_8))
        store.dispose()
    }

    @Test fun isolatesRootsAndRejectsTraversal() {
        val access = Downloads(); val a = DownloadsTree(access, "mesh-A"); val b = DownloadsTree(access, "mesh-B")
        a.ensureRoot(); b.ensureRoot()
        val secret = b.create(b.rootId, "private.txt", false)
        assertTrue(runCatching { a.stat(secret.id) }.isFailure)
        assertTrue(runCatching { a.children("d:../mesh-B/") }.isFailure)
        assertTrue(runCatching { a.create(a.rootId, DownloadsTree.MARKER, false) }.isFailure)
        assertTrue(a.children(a.rootId).isEmpty())
    }

    @Test fun renamesAndDeletesNestedFoldersWithoutTouchingOtherRoots() {
        val access = Downloads(); val tree = DownloadsTree(access, "mesh-A"); tree.ensureRoot()
        val other = DownloadsTree(access, "mesh-B"); other.ensureRoot()
        val folder = tree.create(tree.rootId, "scores", true)
        tree.create(folder.id, "note.pdf", false)
        val renamed = tree.rename(folder.id, "music")
        assertEquals(listOf("Download/Mesh/mesh-A/scores/"), access.pruned)
        assertEquals("note.pdf", tree.children(renamed.id).single().name)
        tree.delete(renamed.id)
        assertTrue(tree.children(tree.rootId).isEmpty())
        assertTrue(other.exists())
        assertEquals(listOf("Download/Mesh/mesh-A/scores/", "Download/Mesh/mesh-A/music/"), access.pruned)
    }

    @Test fun mirrorsOfferedFolderEvenWhenPeerDisplayNameIsStale() = runBlocking {
        val source = temp.newFolder("mesh-Actual-PC")
        File(source, "score.pdf").writeText("score")
        File(source, "empty.txt").writeText("")
        File(source, "empty-folder").mkdir()
        val sourceStore = ExplorerStore(listOf(source))
        val tree = DownloadsTree(Downloads(), "mesh-PC"); tree.ensureRoot()
        val local = DocumentTreeStore(tree, tree.folderName)
        val mirror = FolderMirror("peer", "PC", temp.newFolder("state"), endpoint(sourceStore), local.rootPath, local)
        try {
            mirror.sync()
            val listing = ExplorerFiles.list(endpoint(local), local.rootPath).entries
            assertEquals(3, listing.size)
            assertEquals(0L, listing.single { it.name == "empty.txt" }.size)
            assertTrue(listing.single { it.name == "empty-folder" }.directory)
            val received = listing.single { it.name == "score.pdf" }
            assertEquals("score", ExplorerFiles.readAll(endpoint(local), received).toString(Charsets.UTF_8))
            ExplorerFiles.write(endpoint(local), local.rootPath, "from-tv.txt", 2, "missing", "tv".byteInputStream())
            mirror.sync()
            assertEquals("tv", File(source, "from-tv.txt").readText())
        } finally { mirror.close(); sourceStore.dispose() }
    }

    @Test fun canonicalizesPlatformStorageAliasBeforeUsingFileBackend() = runBlocking {
        val real = temp.newFolder("real")
        val alias = File(temp.root, "alias")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), real.toPath())
        val folder = File(alias, "mesh-TV").apply { mkdir() }
        val selected = ExplorerStorage.localFolder(folder, "mesh-TV")
        assertEquals(File(real, "mesh-TV").path, selected.path)
        val store = selected.store()
        try {
            ExplorerFiles.write(endpoint(store), selected.path, "empty.txt", 0, "missing", "".byteInputStream())
            assertEquals("empty.txt", ExplorerFiles.list(endpoint(store), selected.path).entries.single().name)
        } finally { store.dispose() }
    }

    @Test fun importsOldFilesWithoutDeletingOriginalsAndDoesNotRepeat() = runBlocking {
        val source = temp.newFolder("legacy")
        File(source, "notes.txt").writeText("original")
        val tree = DownloadsTree(Downloads(), "mesh-TV"); tree.ensureRoot()
        val target = DocumentTreeStore(tree, tree.folderName)
        val marker = File(temp.root, "import/done")
        val imported = ImportingExplorerBackend(target, target.rootPath, source, marker)
        try {
            val folder = ExplorerFiles.list(endpoint(imported), target.rootPath).entries.single()
            val file = ExplorerFiles.list(endpoint(imported), folder.path).entries.single()
            assertEquals("original", ExplorerFiles.readAll(endpoint(imported), file).toString(Charsets.UTF_8))
            assertEquals("original", File(source, "notes.txt").readText())
            assertTrue(marker.isFile)
            assertEquals(1, ExplorerFiles.list(endpoint(imported), target.rootPath).entries.size)
        } finally { imported.dispose() }
    }
}
