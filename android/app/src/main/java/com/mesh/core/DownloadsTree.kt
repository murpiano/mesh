package com.mesh.core

import java.io.IOException
import java.io.OutputStream

data class DownloadItem(val id: String, val path: String, val name: String, val size: Long, val modified: Long)

/** Only entries owned by this application may be returned by the adapter. */
interface DownloadsAccess {
    fun items(): List<DownloadItem>
    fun insert(path: String, name: String, pending: Boolean): DownloadItem
    fun move(id: String, path: String, name: String, pending: Boolean)
    fun delete(id: String)
    fun size(id: String): Long
    fun read(id: String, offset: Long, count: Int): ByteArray
    fun write(id: String): OutputStream
    fun pruneEmptyDirectory(path: String) {}
    fun pruneEmptyDescendants(path: String) {}
}

/** Directories are inferred from relative paths. A tiny marker preserves empty directories. */
class DownloadsTree(private val access: DownloadsAccess, val folderName: String) : DocumentTreeAccess {
    companion object { const val MARKER = ".mesh-directory" }
    val location = "Download/Mesh/${TreeStorePath.name(folderName)}/"
    override val rootId = "d:"
    private fun rows() = access.items().filter { it.path.startsWith(location) }
    private fun directory(id: String): String {
        require(id.startsWith("d:")) { "Choose a folder." }
        val relative = id.removePrefix("d:")
        if (relative.isNotEmpty()) {
            require(relative.endsWith('/')) { "Invalid directory." }
            relative.dropLast(1).split('/').forEach(TreeStorePath::name)
        }
        return location + relative
    }
    private fun file(id: String): DownloadItem {
        require(id.startsWith("f:")) { "Choose a file." }
        return rows().singleOrNull { it.id == id.removePrefix("f:") && it.name != MARKER }
            ?: throw IOException("File no longer exists.")
    }
    private fun document(item: DownloadItem, actualSize: Boolean = false) = TreeDocument(
        "f:${item.id}", item.name, false, if (actualSize) access.size(item.id) else item.size, item.modified)
    private fun folder(id: String) = TreeDocument(id,
        if (id == rootId) folderName else id.removePrefix("d:").trimEnd('/').substringAfterLast('/'), true, 0, 0)
    fun exists(): Boolean = rows().isNotEmpty()
    fun ensureRoot() {
        if (!exists()) access.insert(location, MARKER, false)
        // Also remove ghosts left by versions predating physical directory cleanup.
        access.pruneEmptyDescendants(location)
    }
    override fun stat(id: String): TreeDocument {
        if (id.startsWith("f:")) return document(file(id), true)
        val path = directory(id)
        check(rows().any { it.path.startsWith(path) }) { "Folder no longer exists." }
        return folder(id)
    }
    override fun children(id: String): List<TreeDocument> {
        val path = directory(id)
        stat(id)
        val items = rows().filter { it.path.startsWith(path) }
        val directories = items.mapNotNull {
            it.path.removePrefix(path).substringBefore('/').takeIf(String::isNotEmpty)
        }.distinct().map { folder("d:" + path.removePrefix(location) + it + "/") }
        return directories + items.filter { it.path == path && it.name != MARKER }.map { document(it) }
    }
    override fun create(parent: String, name: String, directory: Boolean): TreeDocument {
        TreeStorePath.name(name)
        require(name != MARKER) { "Reserved Mesh directory marker." }
        check(children(parent).none { it.name == name }) { "Name already exists." }
        val path = this.directory(parent)
        return if (directory) {
            access.insert("$path$name/", MARKER, false)
            folder("d:" + path.removePrefix(location) + name + "/")
        } else document(access.insert(path, name, name.startsWith(".mesh-upload-")))
    }
    override fun rename(id: String, name: String): TreeDocument {
        TreeStorePath.name(name)
        require(name != MARKER && id != rootId) { "Reserved directory." }
        if (id.startsWith("f:")) {
            val old = file(id)
            check(rows().none { it.path == old.path && it.name == name && it.id != old.id }) { "Name already exists." }
            access.move(old.id, old.path, name, name.startsWith(".mesh-upload-"))
            return stat(id)
        }
        val oldPath = directory(id)
        val parent = oldPath.trimEnd('/').substringBeforeLast('/') + "/"
        val newPath = "$parent$name/"
        check(rows().none { it.path.startsWith(newPath) || (it.path == parent && it.name == name) }) { "Name already exists." }
        val moved = mutableListOf<DownloadItem>()
        try {
            rows().filter { it.path.startsWith(oldPath) }.forEach {
                access.move(it.id, newPath + it.path.removePrefix(oldPath), it.name, it.name.startsWith(".mesh-upload-"))
                moved += it
            }
        } catch (e: Exception) {
            moved.asReversed().forEach { runCatching { access.move(it.id, it.path, it.name, it.name.startsWith(".mesh-upload-")) } }
            throw e
        }
        (moved.map { it.path } + oldPath).distinct().sortedByDescending { it.length }
            .forEach(access::pruneEmptyDirectory)
        return folder("d:" + newPath.removePrefix(location))
    }
    override fun delete(id: String) {
        require(id != rootId) { "A shared root cannot be deleted." }
        if (id.startsWith("f:")) { access.delete(file(id).id); return }
        val path = directory(id)
        val removed = rows().filter { it.path.startsWith(path) }
        removed.forEach { access.delete(it.id) }
        // MediaStore deletes file rows, not their now-empty physical directories.
        // Without this the Mesh listing changes but file managers retain ghosts.
        (removed.map { it.path } + path).distinct().sortedByDescending { it.length }
            .forEach(access::pruneEmptyDirectory)
    }
    override fun read(id: String, offset: Long, count: Int) = access.read(file(id).id, offset, count)
    override fun write(id: String) = access.write(file(id).id)
    fun fileId(id: String) = file(id).id
}
