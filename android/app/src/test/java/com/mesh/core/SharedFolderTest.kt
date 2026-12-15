package com.mesh.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SharedFolderTest {
    @Test fun `visible Mesh folder is shared but parent files stay outside remote store`() = runBlocking {
        val storage = Files.createTempDirectory("mesh-visible-").toFile()
        try {
            val root = SharedFolder.openVisible(storage)
            assertEquals(File(storage, "Mesh").canonicalFile, root)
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
