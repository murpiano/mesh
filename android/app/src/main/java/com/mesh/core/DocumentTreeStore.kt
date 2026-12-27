package com.mesh.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

data class TreeDocument(val id: String, val name: String, val directory: Boolean,
                        val size: Long, val modified: Long) {
    val version: String get() = "$id:$modified:$size"
}

/** Opaque provider IDs stay local. The wire exposes only paths below the shared root. */
interface DocumentTreeAccess {
    val rootId: String
    fun stat(id: String): TreeDocument
    fun children(id: String): List<TreeDocument>
    fun create(parent: String, name: String, directory: Boolean): TreeDocument
    fun rename(id: String, name: String): TreeDocument
    fun delete(id: String)
    fun read(id: String, offset: Long, count: Int): ByteArray
    fun write(id: String): OutputStream
}

object TreeStorePath {
    fun name(value: String): String {
        require(value.isNotBlank() && value != "." && value != ".." &&
            value.none { it == '/' || it == '\\' || it.isISOControl() }) { "Invalid document name." }
        return value
    }
    fun parts(root: String, path: String): List<String> {
        require(path == root || path.startsWith("$root/")) { "Path is outside the shared folder." }
        return if (path == root) emptyList() else path.removePrefix("$root/").split('/').map(::name)
    }
}

/** SAF backend. Writes use sibling staging documents; replacements preserve a recovery copy. */
class DocumentTreeStore(private val tree: DocumentTreeAccess, rootName: String) : ExplorerBackend {
    val rootPath = "/${TreeStorePath.name(rootName)}"
    private data class Upload(val parent: String, val name: String, val expected: String,
        val size: Long, val staged: String, val output: OutputStream, var written: Long = 0)
    private val uploads = mutableMapOf<String, Upload>()
    private val gate = Mutex()
    @Volatile private var closed = false

    override suspend fun execute(packet: ExplorerPacket): ExplorerPacket = withContext(Dispatchers.IO) {
        gate.withLock {
            try {
                check(!closed) { "Device disconnected." }
                run(packet)
            } catch (e: Exception) {
                packet.copy(reply = true, data = byteArrayOf(), entries = emptyList(),
                    error = e.message ?: "Document operation failed.")
            }
        }
    }

    private fun resolve(path: String): TreeDocument {
        var doc = tree.stat(tree.rootId)
        for (part in TreeStorePath.parts(rootPath, path)) {
            check(doc.directory) { "Parent is not a folder." }
            doc = tree.children(doc.id).singleOrNull { it.name == part }
                ?: throw IOException("File or folder no longer exists.")
        }
        return doc
    }
    private fun entry(doc: TreeDocument, path: String) = ExplorerEntry(
        if (path == rootPath) rootPath.substring(1) else doc.name, path, doc.directory,
        if (doc.directory) 0 else doc.size, doc.modified, doc.version)
    private fun child(parent: String, name: String) = "$parent/${TreeStorePath.name(name)}"
    private fun find(parent: String, name: String) = tree.children(resolve(parent).id).singleOrNull { it.name == name }
    private fun checkVersion(doc: TreeDocument?, expected: String) {
        if (expected == "missing") check(doc == null) { "An item with this name already exists." }
        else check(doc != null && !doc.directory && expected.isNotEmpty() && doc.version == expected) {
            "File changed. Refresh before overwriting it."
        }
    }
    private fun protectRoot(path: String) { check(path != rootPath) { "A shared root cannot be changed." } }
    private fun run(q: ExplorerPacket): ExplorerPacket {
        fun reply(path: String = "", target: String = "", size: Long = 0,
                  data: ByteArray = byteArrayOf(), entries: List<ExplorerEntry> = emptyList(), version: String = "") =
            ExplorerPacket(q.id, q.op, true, path, target, size = size, data = data, entries = entries, version = version)
        when (q.op) {
            ExplorerOp.LIST -> {
                require(q.offset in 0..Int.MAX_VALUE.toLong()) { "Invalid page offset." }
                val items = if (q.path.isEmpty()) listOf(entry(tree.stat(tree.rootId), rootPath)) else {
                    val dir = resolve(q.path); check(dir.directory) { "Choose a folder." }
                    tree.children(dir.id).filterNot { it.name.startsWith(".mesh-upload-") }
                        .map { entry(it, child(q.path, it.name)) }
                        .sortedWith(compareByDescending<ExplorerEntry> { it.directory }.thenBy { it.name.lowercase() })
                }
                return reply(q.path, if (q.path == rootPath) "" else q.path.substringBeforeLast('/', ""),
                    items.size.toLong(), entries = ExplorerProtocol.page(items.drop(q.offset.toInt())))
            }
            ExplorerOp.STAT -> return reply(entries = listOf(entry(resolve(q.path), q.path)))
            ExplorerOp.READ -> {
                val doc = resolve(q.path); checkVersion(doc, q.version)
                require(q.offset in 0..doc.size) { "Invalid read offset." }
                val bytes = tree.read(doc.id, q.offset, minOf(ExplorerProtocol.CHUNK_SIZE.toLong(), doc.size - q.offset).toInt())
                check(tree.stat(doc.id).version == doc.version) { "File changed during transfer." }
                return reply(q.path, size = doc.size, data = bytes, version = doc.version)
            }
            ExplorerOp.BEGIN_WRITE -> {
                check(uploads.size < 4 && q.size >= 0) { "Invalid or too many transfers." }
                child(q.path, q.target)
                val parent = resolve(q.path); check(parent.directory) { "Choose a folder." }
                checkVersion(find(q.path, q.target), q.version)
                val id = UUID.randomUUID().toString()
                val staged = tree.create(parent.id, ".mesh-upload-$id.tmp", false)
                val output = try { tree.write(staged.id) } catch (e: Exception) { tree.delete(staged.id); throw e }
                uploads[id] = Upload(q.path, q.target, q.version, q.size, staged.id, output)
                return reply(target = id)
            }
            ExplorerOp.WRITE -> {
                val u = uploads[q.path] ?: throw IOException("Transfer expired.")
                check(q.offset == u.written && q.data.size <= ExplorerProtocol.CHUNK_SIZE &&
                    q.data.size <= u.size - u.written) { "Transfer offset or length mismatch." }
                u.output.write(q.data); u.written += q.data.size
                return reply(size = u.written)
            }
            ExplorerOp.COMMIT -> {
                val u = uploads[q.path] ?: throw IOException("Transfer expired.")
                check(u.written == u.size) { "Transfer is incomplete." }
                val existing = find(u.parent, u.name); checkVersion(existing, u.expected)
                u.output.close()
                check(tree.stat(u.staged).size == u.size) { "Provider did not save the complete file." }
                // Providers need not offer atomic replacement. Keep the old contents until
                // the new document has its final name; rollback failure leaves a visible backup.
                val backup = existing?.let { tree.rename(it.id, "${u.name} (Mesh backup ${UUID.randomUUID()})") }
                val completed = try {
                    tree.rename(u.staged, u.name).also { check(it.name == u.name) { "Provider changed the destination name." } }
                } catch (e: Exception) {
                    if (backup != null) runCatching { tree.rename(backup.id, u.name) }
                    throw e
                }
                uploads.remove(q.path)
                if (backup != null) runCatching { tree.delete(backup.id) }
                val path = child(u.parent, u.name)
                return reply(path, entries = listOf(entry(completed, path)))
            }
            ExplorerOp.ABORT -> { abort(q.path); return reply() }
            ExplorerOp.MKDIR -> {
                val path = child(q.path, q.target)
                check(find(q.path, q.target) == null) { "Name already exists." }
                val created = tree.create(resolve(q.path).id, q.target, true)
                check(created.name == q.target) { "Provider changed the folder name." }
                return reply(path, entries = listOf(entry(created, path)))
            }
            ExplorerOp.RENAME, ExplorerOp.DELETE -> {
                protectRoot(q.path)
                val doc = resolve(q.path)
                check(q.version.isNotEmpty() && doc.version == q.version) { "Item changed. Refresh first." }
                if (q.op == ExplorerOp.DELETE) {
                    check(!doc.directory || q.size == 1L || tree.children(doc.id).isEmpty()) { "Folder is not empty." }
                    tree.delete(doc.id)
                    return reply()
                }
                val parent = q.path.substringBeforeLast('/')
                val path = child(parent, q.target)
                check(find(parent, q.target) == null) { "Name already exists." }
                val renamed = tree.rename(doc.id, q.target)
                return reply(path, entries = listOf(entry(renamed, path)))
            }
        }
    }
    private fun abort(id: String) {
        uploads.remove(id)?.let { u -> runCatching { u.output.close() }; runCatching { tree.delete(u.staged) } }
    }
    override fun close() { closed = true }
    override suspend fun dispose() = withContext(Dispatchers.IO) {
        gate.withLock { closed = true; uploads.keys.toList().forEach(::abort) }
    }
}
