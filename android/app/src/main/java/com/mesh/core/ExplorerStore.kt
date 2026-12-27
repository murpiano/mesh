package com.mesh.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Shared-storage backend; it never escalates OS access and never edits a file in place. */
class ExplorerStore(roots: List<File>, private val permitted: () -> Boolean = { true }) : ExplorerBackend {
    private data class Upload(val destination: File, val temporary: File, val expected: String, val size: Long, val stream: RandomAccessFile)
    private val roots = roots.map { it.canonicalFile }
    private val uploads = mutableMapOf<String, Upload>()
    private val gate = Mutex()
    @Volatile private var closed = false
    override suspend fun execute(q: ExplorerPacket): ExplorerPacket = withContext(Dispatchers.IO) {
        gate.withLock {
            try {
                check(!closed) { "Device disconnected." }
                if (!permitted()) throw IOException("On the phone, open Explorer and allow file access.")
                executeLocal(q)
            } catch (e: Exception) { q.copy(reply = true, data = byteArrayOf(), entries = emptyList(), error = e.message ?: "File operation failed.") }
        }
    }
    private fun executeLocal(q: ExplorerPacket): ExplorerPacket {
        fun answer(path: String = "", target: String = "", size: Long = 0, data: ByteArray = byteArrayOf(), entries: List<ExplorerEntry> = emptyList(), version: String = "") =
            ExplorerPacket(q.id, q.op, true, path, target, size = size, data = data, entries = entries, version = version)
        when (q.op) {
            ExplorerOp.LIST -> {
                if (q.offset !in 0..Int.MAX_VALUE.toLong()) throw IOException("Invalid page offset.")
                val file = if (q.path.isEmpty()) null else resolve(q.path)
                val items = if (file == null) roots.map(::entry) else {
                    val list = file.listFiles() ?: throw IOException("Cannot open this folder. Check file access on the phone.")
                    list.filterNot { it.name.startsWith(".mesh-upload-") }.mapNotNull { runCatching { entry(it) }.getOrNull() }
                        .sortedWith(compareByDescending<ExplorerEntry> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                }
                return answer(file?.path ?: "", if (file == null || isRoot(file)) "" else file.parent ?: "", items.size.toLong(), entries = ExplorerProtocol.page(items.drop(q.offset.toInt())))
            }
            ExplorerOp.STAT -> return answer(entries = listOf(entry(resolve(q.path))))
            ExplorerOp.READ -> {
                val file = resolve(q.path); val before = entry(file)
                if (before.directory || before.version != q.version) throw IOException("File changed. Refresh and try again.")
                if (q.offset !in 0..before.size) throw IOException("Invalid read offset.")
                val bytes = ByteArray(minOf(ExplorerProtocol.CHUNK_SIZE.toLong(), before.size - q.offset).toInt())
                RandomAccessFile(file, "r").use { it.seek(q.offset); it.readFully(bytes) }
                if (entry(file).version != q.version) throw IOException("File changed during transfer.")
                return answer(file.path, size = before.size, data = bytes, version = before.version)
            }
            ExplorerOp.BEGIN_WRITE -> {
                if (uploads.size >= 4) throw IOException("Too many unfinished transfers. Cancel a transfer first.")
                if (q.size < 0) throw IOException("Invalid file size.")
                val destination = child(q.path, q.target); checkVersion(destination, q.version)
                val id = UUID.randomUUID().toString()
                val temporary = File(destination.parentFile, ".mesh-upload-$id.tmp")
                if (!temporary.createNewFile()) throw IOException("Cannot create transfer file.")
                val stream = try { RandomAccessFile(temporary, "rw") } catch (e: Exception) { temporary.delete(); throw e }
                uploads[id] = Upload(destination, temporary, q.version, q.size, stream)
                return answer(target = id)
            }
            ExplorerOp.WRITE -> {
                val u = upload(q.path)
                if (q.data.size > ExplorerProtocol.CHUNK_SIZE || u.stream.filePointer != q.offset || q.data.size > u.size - q.offset)
                    throw IOException("Transfer offset or length mismatch.")
                u.stream.write(q.data); return answer(size = u.stream.filePointer)
            }
            ExplorerOp.COMMIT -> {
                val u = upload(q.path)
                if (u.stream.filePointer != u.size) throw IOException("Transfer is incomplete.")
                checkVersion(u.destination, u.expected)
                u.stream.fd.sync(); u.stream.close()
                try {
                    if (u.expected == "missing") Files.move(u.temporary.toPath(), u.destination.toPath())
                    else Files.move(u.temporary.toPath(), u.destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: Exception) { abort(q.path); throw e }
                uploads.remove(q.path)
                return answer(u.destination.path, entries = listOf(entry(u.destination)))
            }
            ExplorerOp.ABORT -> { abort(q.path); return answer() }
            ExplorerOp.MKDIR -> {
                val file = child(q.path, q.target)
                if (file.exists() || !file.mkdir()) throw IOException("Cannot create folder. Name already exists or access is denied.")
                return answer(file.path, entries = listOf(entry(file)))
            }
            ExplorerOp.RENAME -> {
                val file = resolve(q.path); protectRoot(file); checkVersion(file, q.version)
                val destination = child(file.parent!!, q.target)
                if (destination.exists() || !file.renameTo(destination)) throw IOException("Cannot rename. Name already exists or access is denied.")
                return answer(destination.path, entries = listOf(entry(destination)))
            }
            ExplorerOp.DELETE -> {
                val file = resolve(q.path); protectRoot(file); checkVersion(file, q.version)
                if (file.isDirectory && q.size != 1L) { if (!file.delete()) throw IOException("Folder is not empty or access is denied.") } else delete(file)
                return answer()
            }
        }
    }
    private fun delete(file: File) {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("Symbolic links cannot be deleted recursively.")
        if (file.isDirectory) (file.listFiles() ?: throw IOException("Cannot open folder for deletion.")).forEach(::delete)
        if (!file.delete()) throw IOException("Cannot delete ${file.name}. Check access.")
    }
    private fun upload(id: String) = uploads[id] ?: throw IOException("Transfer expired or disconnected. Start again.")
    private fun abort(id: String) { uploads.remove(id)?.let { runCatching { it.stream.close() }; it.temporary.delete() } }
    private fun child(parent: String, name: String): File {
        if (parent.isEmpty()) throw IOException("Choose a destination folder first.")
        if (name.isBlank() || name == "." || name == ".." || name.any { it in "/\\\u0000" }) throw IOException("Enter a valid name without path separators.")
        val dir = resolve(parent)
        if (!dir.isDirectory) throw IOException("Choose a destination folder.")
        return resolve(File(dir, name).path)
    }
    private fun resolve(value: String): File {
        val file = File(value).toPath().toAbsolutePath().normalize().toFile()
        if (!roots.any { within(file, it) }) throw IOException("Path is outside this device's shared storage.")
        var part: File? = file
        while (part != null && !isRoot(part)) {
            if (Files.isSymbolicLink(part.toPath())) throw IOException("Symbolic links are not supported.")
            part = part.parentFile
        }
        return file
    }
    private fun within(file: File, root: File) = file == root || file.path.startsWith(root.path.trimEnd('/') + "/")
    private fun isRoot(file: File) = file in roots
    private fun protectRoot(file: File) { if (isRoot(file)) throw IOException("A storage root cannot be changed.") }
    private fun entry(file: File): ExplorerEntry {
        if (!file.exists()) throw FileNotFoundException("File or folder no longer exists: ${file.name}")
        val size = if (file.isDirectory) 0 else file.length()
        return ExplorerEntry(file.name.ifEmpty { file.path }, file.path, file.isDirectory, size, file.lastModified(), "${file.lastModified()}:$size")
    }
    private fun checkVersion(file: File, expected: String) {
        if (expected == "missing") { if (file.exists()) throw IOException("An item with this name already exists.") }
        else if (!file.exists() || expected.isEmpty() || entry(file).version != expected) throw IOException("File changed. Refresh before overwriting or deleting it.")
    }
    override fun close() { closed = true }
    override suspend fun dispose() = withContext(Dispatchers.IO) { gate.withLock { closed = true; uploads.keys.toList().forEach(::abort) } }
}
