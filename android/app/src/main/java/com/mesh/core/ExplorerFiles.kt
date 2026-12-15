package com.mesh.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.*
import java.nio.ByteBuffer

object ExplorerFiles {
    const val TEXT_LIMIT = 1024 * 1024
    data class Listing(val path: String, val parent: String, val entries: List<ExplorerEntry>)
    suspend fun list(endpoint: ExplorerEndpoint, path: String): Listing {
        val entries = mutableListOf<ExplorerEntry>()
        var reply: ExplorerPacket
        do {
            reply = endpoint.request(ExplorerPacket(path = path, offset = entries.size.toLong()))
            entries += reply.entries
            if (reply.entries.isEmpty()) break
        } while (entries.size < reply.size)
        return Listing(reply.path, reply.target, entries)
    }
    suspend fun readAll(endpoint: ExplorerEndpoint, entry: ExplorerEntry): ByteArray {
        if (entry.size > TEXT_LIMIT) throw IOException("Text editor supports files up to 1 MiB. Copy larger files to edit in another app.")
        val bytes = ByteArrayOutputStream()
        readTo(endpoint, entry, bytes)
        return bytes.toByteArray()
    }
    fun decodeText(bytes: ByteArray): String {
        if (bytes.contains(0)) throw IOException("This is a binary file. Copy it to open in another app.")
        try { return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: java.nio.charset.CharacterCodingException) { throw IOException("The text editor supports UTF-8 files. Copy this file to edit in another app.") }
    }
    suspend fun readTo(endpoint: ExplorerEndpoint, entry: ExplorerEntry, output: OutputStream, progress: (Long) -> Unit = {}) {
        var offset = 0L
        while (offset < entry.size) {
            val reply = endpoint.request(ExplorerPacket(op = ExplorerOp.READ, path = entry.path, offset = offset, version = entry.version))
            if (reply.data.isEmpty() || reply.data.size > entry.size - offset) throw IOException("File changed or transfer ended early.")
            output.write(reply.data); offset += reply.data.size; progress(offset)
        }
    }
    suspend fun write(endpoint: ExplorerEndpoint, folder: String, name: String, size: Long, expected: String, input: InputStream,
        progress: (Long) -> Unit = {}): ExplorerEntry {
        val begun = endpoint.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = folder, target = name, size = size, version = expected))
        var committed = false
        try {
            val bytes = ByteArray(ExplorerProtocol.CHUNK_SIZE); var offset = 0L
            while (offset < size) {
                currentCoroutineContext().ensureActive()
                val count = input.read(bytes, 0, minOf(bytes.size.toLong(), size - offset).toInt())
                if (count <= 0) throw IOException("Source file changed or ended early.")
                endpoint.request(ExplorerPacket(op = ExplorerOp.WRITE, path = begun.target, offset = offset, data = bytes.copyOf(count)))
                offset += count; progress(offset)
            }
            currentCoroutineContext().ensureActive()
            val completed = endpoint.request(ExplorerPacket(op = ExplorerOp.COMMIT, path = begun.target))
            committed = true; return completed.entries.single()
        } finally {
            if (!committed) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(5000) { runCatching { endpoint.request(ExplorerPacket(op = ExplorerOp.ABORT, path = begun.target)) } }
            }
        }
    }
    suspend fun copy(source: ExplorerEndpoint, entry: ExplorerEntry, destination: ExplorerEndpoint, folder: String,
        replace: suspend (ExplorerEntry) -> Boolean, progress: (String, Long, Long) -> Unit, move: Boolean = false, depth: Int = 0) {
        if (depth > 64) throw IOException("Folder nesting is too deep.")
        if (folder.isEmpty()) throw IOException("Choose a destination folder first.")
        if (source === destination && (folder.equals(entry.path, true) || folder.startsWith(entry.path.trimEnd('/', '\\') + "/", true) || folder.startsWith(entry.path.trimEnd('/', '\\') + "\\", true)))
            throw IOException("A folder cannot be copied into itself.")
        val listing = list(destination, folder)
        val existing = listing.entries.firstOrNull { it.name == entry.name }
        if (source === destination && existing?.path == entry.path) throw IOException("Source and destination are the same. Choose another folder.")
        if (entry.directory) {
            val target = if (existing != null) {
                if (!existing.directory) throw IOException("A file already uses this folder name.")
                existing.path
            } else destination.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = folder, target = entry.name)).path
            val children = list(source, entry.path)
            for (child in children.entries) copy(source, child, destination, target, replace, progress, move, depth + 1)
        } else {
            if (existing != null && (existing.directory || !replace(existing))) throw IOException("Replacement cancelled.")
            // The network source is read one chunk per write; no entire-file allocation.
            val begun = destination.request(ExplorerPacket(op = ExplorerOp.BEGIN_WRITE, path = folder, target = entry.name, size = entry.size, version = existing?.version ?: "missing"))
            var committed = false
            try {
                var offset = 0L
                while (offset < entry.size) {
                    val chunk = source.request(ExplorerPacket(op = ExplorerOp.READ, path = entry.path, offset = offset, version = entry.version)).data
                    if (chunk.isEmpty() || chunk.size > entry.size - offset) throw IOException("Source changed during transfer.")
                    destination.request(ExplorerPacket(op = ExplorerOp.WRITE, path = begun.target, offset = offset, data = chunk))
                    offset += chunk.size; progress(entry.name, offset, entry.size)
                }
                destination.request(ExplorerPacket(op = ExplorerOp.COMMIT, path = begun.target)); committed = true
            } finally {
                if (!committed) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    kotlinx.coroutines.withTimeoutOrNull(5000) { runCatching { destination.request(ExplorerPacket(op = ExplorerOp.ABORT, path = begun.target)) } }
                }
            }
        }
        if (move) {
            val current = if (entry.directory) source.request(ExplorerPacket(op = ExplorerOp.STAT, path = entry.path)).entries.single() else entry
            source.request(ExplorerPacket(op = ExplorerOp.DELETE, path = current.path, version = current.version))
        }
    }
}
