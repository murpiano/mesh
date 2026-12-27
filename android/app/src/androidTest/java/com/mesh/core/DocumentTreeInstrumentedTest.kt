package com.mesh.core

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID

/** Run after granting a test folder through the actual system picker. */
class DocumentTreeInstrumentedTest {
    @Test fun grantedDirectorySupportsReadWriteReplacementAndDeletion() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uri = requireNotNull(ExplorerStorage.selectedTree(context)) { "Choose a test folder in Mesh first." }
        val parent = AndroidDocumentTree(context.contentResolver, uri)
        val scratch = parent.create(parent.rootId, "Mesh verification ${UUID.randomUUID()}", true)
        val tree = AndroidDocumentTree(context.contentResolver, uri, scratch.id)
        val store = DocumentTreeStore(tree, "mesh-test")
        val endpoint = ExplorerEndpoint { store.execute(it) }
        try {
            val text = "Shared document verification"
            val first = ExplorerFiles.write(endpoint, store.rootPath, "check.txt", text.length.toLong(),
                "missing", text.byteInputStream())
            val output = ByteArrayOutputStream()
            ExplorerFiles.readTo(endpoint, first, output)
            assertEquals(text, output.toString())
            val next = ExplorerFiles.write(endpoint, store.rootPath, "check.txt", 7,
                first.version, "updated".byteInputStream())
            assertEquals(7L, next.size)
            val renamed = endpoint.request(ExplorerPacket(op = ExplorerOp.RENAME, path = next.path,
                target = "renamed.txt", version = next.version)).entries.single()
            endpoint.request(ExplorerPacket(op = ExplorerOp.DELETE, path = renamed.path, version = renamed.version))
            assertTrue(ExplorerFiles.list(endpoint, store.rootPath).entries.isEmpty())
        } finally {
            store.dispose()
            parent.delete(scratch.id)
        }
    }
}
