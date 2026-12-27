package com.mesh.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Preserve the old app-private TV files in a separate recovery directory, never overwrite. */
class ImportingExplorerBackend(private val destination: ExplorerBackend, private val root: String,
    source: File, private val completed: File) : ExplorerBackend {
    private val source = source.canonicalFile
    private val gate = Mutex()
    private var ready = completed.isFile || !source.isDirectory
    override suspend fun execute(packet: ExplorerPacket): ExplorerPacket = gate.withLock {
        try {
        if (!ready) {
            val sourceStore = ExplorerStore(listOf(source))
            try {
                val local = ExplorerEndpoint { sourceStore.execute(it) }
                val target = ExplorerEndpoint { destination.execute(it) }
                val files = ExplorerFiles.list(local, source.path).entries
                if (files.isNotEmpty()) {
                    // Copy as a directory; retry skips already imported files, originals stay intact.
                    val name = "Recovered Mesh files"
                    val existing = ExplorerFiles.list(target, root).entries.singleOrNull { it.name == name }
                    val path = existing?.also { check(it.directory) { "Recovery path is not a folder." } }?.path
                        ?: target.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = root, target = name)).path
                    copyMissing(local, source.path, target, path)
                }
                check(completed.parentFile!!.isDirectory || completed.parentFile!!.mkdirs())
                completed.writeText("Imported; original files retained.")
                ready = true
            } finally { sourceStore.dispose() }
        }
            destination.execute(packet)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { packet.copy(reply = true, error = e.message ?: "Cannot import previous TV files.") }
    }
    private suspend fun copyMissing(source: ExplorerEndpoint, from: String, target: ExplorerEndpoint, to: String) {
        val existing = ExplorerFiles.list(target, to).entries.associateBy { it.name }
        for (entry in ExplorerFiles.list(source, from).entries) {
            val found = existing[entry.name]
            if (found == null) ExplorerFiles.copy(source, entry, target, to, { false }, { _, _, _ -> })
            else if (found.directory && entry.directory) copyMissing(source, entry.path, target, found.path)
            // Existing copies are retained; the original is never removed if a conflict exists.
        }
    }
    override fun close() = destination.close()
    override suspend fun dispose() = destination.dispose()
}
