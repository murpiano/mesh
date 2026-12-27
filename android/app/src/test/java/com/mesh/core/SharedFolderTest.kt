package com.mesh.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SharedFolderTest {
    @Test fun `received folder stays absent until directory exists`() {
        val storage = Files.createTempDirectory("mesh-received-visible-").toFile()
        try {
            assertNull(SharedFolder.receivedFolder(storage, "Phone", "TV"))
            val folder = File(storage, "mesh-Phone")
            folder.writeText("not a directory")
            assertNull(SharedFolder.receivedFolder(storage, "Phone", "TV"))
            assertTrue(folder.delete())
            assertTrue(folder.mkdir())
            assertEquals(folder, SharedFolder.receivedFolder(storage, "Phone", "TV"))
        } finally { storage.deleteRecursively() }
    }

    @Test fun `received folder never aliases own folder or a symlink`() {
        val storage = Files.createTempDirectory("mesh-received-alias-").toFile()
        try {
            val own = File(storage, "mesh-TV").apply { mkdir() }
            assertNull(SharedFolder.receivedFolder(storage, "TV", "TV"))
            Files.createSymbolicLink(File(storage, "mesh-Phone").toPath(), own.toPath())
            assertNull(SharedFolder.receivedFolder(storage, "Phone", "TV"))
            assertNull(SharedFolder.receivedFolder(storage, "", "TV"))
        } finally { storage.deleteRecursively() }
    }

    @Test fun `renaming device preserves visible shared files`() {
        val storage = Files.createTempDirectory("mesh-device-name-").toFile()
        try {
            val first = SharedFolder.openVisible(storage, "Phone")
            File(first, "note.txt").writeText("kept")
            val renamed = SharedFolder.openVisible(storage, "Xiaomi 14", "Phone")
            assertEquals("mesh-Xiaomi 14", renamed.name)
            assertEquals("kept", File(renamed, "note.txt").readText())
            assertFalse(first.exists())
        } finally { storage.deleteRecursively() }
    }

    @Test fun `renaming into existing named folder keeps both versions`() {
        val storage = Files.createTempDirectory("mesh-name-collision-").toFile()
        try {
            val old = SharedFolder.openVisible(storage, "Old")
            File(old, "note.txt").writeText("old")
            val target = File(storage, "mesh-New").apply { mkdir() }
            File(target, "note.txt").writeText("new")
            SharedFolder.openVisible(storage, "New", "Old")
            assertEquals("new", File(target, "note.txt").readText())
            assertEquals("old", File(target, "note.txt (from previous 1)").readText())
        } finally { storage.deleteRecursively() }
    }
    @Test fun `existing Mesh files migrate without replacing my-mesh files`() {
        val storage = Files.createTempDirectory("mesh-migrate-").toFile()
        try {
            val old = File(storage, "Mesh").apply { mkdir() }
            File(old, "note.txt").writeText("old")
            val current = File(storage, "my-mesh").apply { mkdir() }
            File(current, "note.txt").writeText("current")
            SharedFolder.openVisible(storage)
            assertEquals("current", File(current, "note.txt").readText())
            assertEquals("old", File(current, "note.txt (from Mesh 1)").readText())
            assertFalse(old.exists())
        } finally { storage.deleteRecursively() }
    }

    @Test fun `visible Mesh folder is shared but parent files stay outside remote store`() = runBlocking {
        val storage = Files.createTempDirectory("mesh-visible-").toFile()
        try {
            val root = SharedFolder.openVisible(storage)
            assertEquals(File(storage, "my-mesh").canonicalFile, root)
            File(storage, "private.txt").writeText("private")
            val store = ExplorerStore(listOf(root))
            try {
                val endpoint = ExplorerEndpoint { store.execute(it) }
                endpoint.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = root.path, target = "from-pc"))
                assertTrue(File(root, "from-pc").isDirectory)
                try { ExplorerFiles.list(endpoint, storage.path); fail("Storage root must be inaccessible") }
                catch (_: IOException) {}
            } finally { store.dispose() }
        } finally { storage.deleteRecursively() }
    }

    @Test fun `host agrees and pair folders survive reconnect without exposing other files`() = runBlocking {
        val data = Files.createTempDirectory("mesh-shared-").toFile()
        try {
            assertTrue(SharedFolder.isHost("a", "b")); assertFalse(SharedFolder.isHost("b", "a"))
            val root = SharedFolder.open(data, "phone-a")
            val other = SharedFolder.open(data, "phone-b")
            File(other, "private.txt").writeText("private")
            val store = ExplorerStore(listOf(root))
            val endpoint = ExplorerEndpoint { store.execute(it) }
            try {
                assertEquals(root.path, ExplorerFiles.list(endpoint, "").entries.single().path)
                endpoint.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = root.path, target = "from-pc"))
                assertEquals("from-pc", ExplorerFiles.list(endpoint, root.path).entries.single().name)
                try { ExplorerFiles.list(endpoint, other.path); fail("Other pair must be inaccessible") } catch (_: IOException) {}
                try { ExplorerFiles.list(endpoint, File(root, "..").path); fail("Parent must be inaccessible") } catch (_: IOException) {}
            } finally { store.dispose() }
            assertTrue(File(SharedFolder.open(data, "phone-a"), "from-pc").isDirectory)
            assertTrue(File(other, "private.txt").isFile)
            assertEquals(File(data, "Shared").canonicalFile, SharedFolder.open(data, "../../unsafe").parentFile)
        } finally { data.deleteRecursively() }
    }
}
