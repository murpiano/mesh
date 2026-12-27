package com.mesh.core

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.io.File
import android.os.Environment
import android.provider.MediaStore

/** Real MediaStore contract test; creates and removes only a unique test folder's rows. */
class DownloadsInstrumentedTest {
    @Test fun publishesNestedDownloadsAndReplacesContents() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val access = AndroidDownloads(context)
        val tree = DownloadsTree(access, "mesh-verification-AI PONT (dev)-${UUID.randomUUID()}")
        val store = DocumentTreeStore(tree, tree.folderName)
        val ep = ExplorerEndpoint { store.execute(it) }
        try {
            tree.ensureRoot()
            tree.ensureRoot()
            val hidden = tree.create(tree.rootId, ".scores", true)
            assertEquals(".scores", hidden.name)
            tree.delete(hidden.id)
            val folder = ep.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = store.rootPath, target = "nested")).path
            val file = ExplorerFiles.write(ep, folder, "check.txt", 5, "missing", "hello".byteInputStream())
            assertEquals("hello", ExplorerFiles.readAll(ep, file).toString(Charsets.UTF_8))
            val diskFile = File(Environment.getExternalStorageDirectory(), tree.location + "nested/check.txt")
            assertEquals("The filesystem must match the Mesh listing", "hello", diskFile.readText())
            val updated = ExplorerFiles.write(ep, folder, "check.txt", 7, file.version, "updated".byteInputStream())
            assertEquals("updated", ExplorerFiles.readAll(ep, updated).toString(Charsets.UTF_8))
            assertEquals("A replacement must update the public file without reconnecting", "updated", diskFile.readText())
            val published = access.items().single { it.path == tree.location + "nested/" && it.name == "check.txt" }
            context.contentResolver.query(access.uri(published.id), arrayOf(MediaStore.MediaColumns.IS_PENDING),
                null, null, null)!!.use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Completed files must be visible to other applications", 0, cursor.getInt(0))
            }
            assertEquals(tree.location + "nested/", access.items().single {
                it.path.startsWith(tree.location) && it.name == "check.txt"
            }.path)
            ep.request(ExplorerPacket(op = ExplorerOp.DELETE, path = updated.path, version = updated.version))
            assertTrue(ExplorerFiles.list(ep, folder).entries.isEmpty())
            assertFalse("Deleted files must disappear from the public filesystem", diskFile.exists())
            val directory = ExplorerFiles.list(ep, store.rootPath).entries.single { it.name == "nested" }
            ep.request(ExplorerPacket(op = ExplorerOp.DELETE, path = directory.path, version = directory.version, size = 1))
            assertFalse("Deleted directories must not remain as ghosts in file managers", diskFile.parentFile!!.exists())
        } finally {
            store.dispose()
            access.items().filter { it.path.startsWith(tree.location) }.forEach { access.delete(it.id) }
        }
    }
}
