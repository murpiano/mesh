package com.mesh.core

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.io.File
import android.os.Environment

/** Android 10+: app-owned Downloads, without broad filesystem grants or a document picker. */
class AndroidDownloads(context: Context) : DownloadsAccess {
    companion object { private val insertLock = Any() }
    private val resolver = context.contentResolver
    private val owner = context.packageName
    private val aliases = context.getSharedPreferences("mesh_download_names", Context.MODE_PRIVATE)
    private val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    fun uri(id: String): Uri = ContentUris.withAppendedId(collection, id.toLong())
    override fun items(): List<DownloadItem> = synchronized(insertLock) {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
        resolver.query(MediaStore.setIncludePending(collection), columns, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
            arrayOf(owner), null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0).toString()
                    val path = cursor.getString(1).orEmpty()
                    add(DownloadItem(id, DownloadsNames.decodePath(path),
                        DownloadsNames.resolve(path, cursor.getString(2), aliases.getString(id, null)),
                        cursor.getLong(3), cursor.getLong(4) * 1000))
                }
            }
        } ?: throw IOException("Downloads provider is unavailable.")
    }
    private fun values(path: String, name: String, pending: Boolean) = ContentValues().apply {
        require(path.startsWith("Download/Mesh/")) { "Outside Mesh Downloads." }
        path.trimEnd('/').split('/').forEach(TreeStorePath::name)
        put(MediaStore.MediaColumns.RELATIVE_PATH, DownloadsNames.encodePath(path))
        val physicalName = DownloadsNames.encode(name)
        put(MediaStore.MediaColumns.DISPLAY_NAME, physicalName)
        put(MediaStore.MediaColumns.MIME_TYPE, android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(physicalName.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream")
        put(MediaStore.MediaColumns.IS_PENDING, if (pending) 1 else 0)
    }
    override fun insert(path: String, name: String, pending: Boolean): DownloadItem = synchronized(insertLock) {
        // The UI and background mirror can prepare the same empty root concurrently.
        if (name == DownloadsTree.MARKER) {
            items().singleOrNull { it.path == path && it.name == name }?.let { return@synchronized it }
        }
        val content = values(path, name, pending)
        val result = resolver.insert(collection, content) ?: throw IOException("Cannot create a file in Downloads.")
        val id = ContentUris.parseId(result).toString()
        try {
            rememberName(result, path, name)
            // Materialize the zero-byte file too, so empty-directory markers exist on disk.
            (resolver.openOutputStream(result, "w") ?: throw IOException("Cannot create the download file.")).close()
        } catch (e: Exception) {
            runCatching { resolver.delete(result, null, null) }
            aliases.edit().remove(id).commit()
            throw e
        }
        items().single { it.id == id }
    }
    private fun rememberName(uri: Uri, path: String, name: String) {
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME)
        val actual = resolver.query(MediaStore.setIncludePending(uri), columns, null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0).orEmpty() to it.getString(1) else null
        } ?: throw IOException("Cannot read the created download.")
        if (actual.first != DownloadsNames.encodePath(path) || !DownloadsNames.isCollisionName(name, actual.second))
            throw IOException("Downloads changed '$path$name' to '${actual.first}${actual.second}'.")
        // Old installations may leave files this package cannot own or delete. Keep the
        // provider's new row and persist its logical name instead of touching those files.
        val record = DownloadsNames.alias(actual.first, actual.second, name)
        if (!aliases.edit().putString(ContentUris.parseId(uri).toString(), record).commit())
            throw IOException("Cannot save the download name.")
    }
    private fun owned(id: String): Uri {
        require(items().any { it.id == id && it.path.startsWith("Download/Mesh/") }) { "File is not owned by Mesh." }
        return MediaStore.setIncludePending(uri(id))
    }
    override fun move(id: String, path: String, name: String, pending: Boolean): Unit = synchronized(insertLock) {
        if (resolver.update(owned(id), values(path, name, pending), null, null) != 1)
            throw IOException("Cannot rename the download.")
        rememberName(uri(id), path, name)
    }
    override fun delete(id: String) {
        if (resolver.delete(owned(id), null, null) != 1) throw IOException("Cannot delete the download.")
        aliases.edit().remove(id).commit()
    }
    override fun pruneEmptyDirectory(path: String) {
        require(path.startsWith("Download/Mesh/")) { "Outside Mesh Downloads." }
        val parts = path.trimEnd('/').split('/').onEach(TreeStorePath::name)
        require(parts.size > 3) { "A shared root cannot be deleted." }
        val file = File(Environment.getExternalStorageDirectory(), DownloadsNames.encodePath(path))
        // Never follow a symlink, recurse, or remove files not owned by Mesh.
        if (file.canonicalFile != file.absoluteFile) return
        if (file.isDirectory && file.list()?.isEmpty() == true && !file.delete())
            DebugLog.write("Downloads cannot remove empty directory: $path")
    }
    override fun pruneEmptyDescendants(path: String) {
        require(path.startsWith("Download/Mesh/")) { "Outside Mesh Downloads." }
        val parts = path.trimEnd('/').split('/').onEach(TreeStorePath::name)
        require(parts.size == 3) { "Expected one shared root." }
        val root = File(Environment.getExternalStorageDirectory(), DownloadsNames.encodePath(path))
        val removed = EmptyFolderCleanup.prune(root)
        if (removed > 0) DebugLog.write("Downloads removed $removed obsolete empty folders in $path")
    }
    override fun size(id: String): Long = resolver.openFileDescriptor(owned(id), "r")?.use { it.statSize }
        ?: throw IOException("Cannot read file size.")
    override fun read(id: String, offset: Long, count: Int): ByteArray =
        (resolver.openInputStream(owned(id)) ?: throw IOException("Cannot read the download.")).use { stream ->
            var remaining = offset
            while (remaining > 0) {
                val skipped = stream.skip(remaining)
                if (skipped > 0) remaining -= skipped
                else { if (stream.read() < 0) throw EOFException(); remaining-- }
            }
            val result = ByteArray(count)
            var at = 0
            while (at < count) {
                val n = stream.read(result, at, count - at)
                if (n <= 0) throw EOFException("File changed during transfer.")
                at += n
            }
            result
        }
    override fun write(id: String): OutputStream = resolver.openOutputStream(owned(id), "wt")
        ?: throw IOException("Cannot write the download.")
}
