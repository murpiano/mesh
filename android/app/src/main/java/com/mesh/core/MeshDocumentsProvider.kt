package com.mesh.core

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import com.mesh.R
import com.mesh.ui.MainActivity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.URLConnection
import java.util.Base64
import java.util.UUID

/** Makes offered peer folders appear as mesh-[device name] in Android's system Files picker. */
class MeshDocumentsProvider : DocumentsProvider() {
    private val roots = arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID,
        DocumentsContract.Root.COLUMN_TITLE, DocumentsContract.Root.COLUMN_SUMMARY,
        DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.COLUMN_ICON)
    private val documents = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_FLAGS)

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: roots
        val cursor = MatrixCursor(columns)
        val prefs = providerContext().getSharedPreferences("mesh_sharing", 0)
        prefs.all.keys.filter { it.startsWith("remote_") && prefs.getBoolean(it, false) }
            .map { it.removePrefix("remote_") }.filter { runCatching { UUID.fromString(it) }.isSuccess }
            .forEach { peer ->
                val name = prefs.getString("name_$peer", peer) ?: peer
                cursor.addRow(columns.map { column -> when (column) {
                    DocumentsContract.Root.COLUMN_ROOT_ID -> peer
                    DocumentsContract.Root.COLUMN_DOCUMENT_ID -> "r:$peer"
                    DocumentsContract.Root.COLUMN_TITLE -> SharedFolder.folderName(name)
                    DocumentsContract.Root.COLUMN_SUMMARY -> "Mesh"
                    DocumentsContract.Root.COLUMN_FLAGS -> DocumentsContract.Root.FLAG_SUPPORTS_CREATE
                    DocumentsContract.Root.COLUMN_ICON -> R.mipmap.ic_launcher
                    else -> null
                } })
            }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val columns = projection ?: documents
        val cursor = MatrixCursor(columns)
        val (peer, path) = decode(documentId)
        val entry = if (path == null) null else io {
            endpoint(peer).request(ExplorerPacket(op = ExplorerOp.STAT, path = path)).entries.single()
        }
        addDocument(cursor, columns, documentId, peer, entry)
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: documents
        val cursor = MatrixCursor(columns)
        val (peer, path) = decode(parentDocumentId)
        val target = path ?: rootPath(peer)
        val listing = io { ExplorerFiles.list(endpoint(peer), target) }
        listing.entries.forEach { addDocument(cursor, columns, encode(peer, it.path), peer, it) }
        cursor.setNotificationUri(providerContext().contentResolver,
            DocumentsContract.buildChildDocumentsUri(authority(), parentDocumentId))
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val (peer, path) = decode(documentId)
        if (path == null) throw FileNotFoundException("Choose a file inside the shared Mesh folder.")
        val entry = io { endpoint(peer).request(ExplorerPacket(op = ExplorerOp.STAT, path = path)).entries.single() }
        if (entry.directory) throw FileNotFoundException("Cannot open a folder as a file.")
        if (!mode.contains('w') && !mode.contains('a')) {
            val pipe = ParcelFileDescriptor.createReliablePipe()
            Thread {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                        io { ExplorerFiles.readTo(endpoint(peer), entry, output) }
                    }
                } catch (e: Exception) { runCatching { pipe[1].closeWithError(e.message ?: "Network folder unavailable") } }
            }.start()
            return pipe[0]
        }
        val temp = File.createTempFile("mesh-document-", ".tmp", providerContext().cacheDir)
        if (mode.contains('r') || mode.contains('a'))
            io { temp.outputStream().use { ExplorerFiles.readTo(endpoint(peer), entry, it) } }
        val callbackThread = HandlerThread("Mesh document upload").apply { start() }
        return ParcelFileDescriptor.open(temp, ParcelFileDescriptor.parseMode(mode), Handler(callbackThread.looper)) {
            try {
                io { temp.inputStream().use { ExplorerFiles.write(endpoint(peer), parentPath(path), entry.name,
                    temp.length(), entry.version, it) } }
                providerContext().contentResolver.notifyChange(
                    DocumentsContract.buildChildDocumentsUri(authority(), "r:$peer"), null)
            } finally { temp.delete(); callbackThread.quitSafely() }
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val (peer, path) = decode(parentDocumentId)
        val parent = path ?: io { rootPath(peer) }
        val entry = io {
            val remote = endpoint(peer)
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR)
                remote.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = parent, target = displayName)).entries.single()
            else ExplorerFiles.write(remote, parent, displayName, 0, "missing", ByteArrayInputStream(byteArrayOf()))
        }
        notifyParent(parentDocumentId)
        return encode(peer, entry.path)
    }

    override fun deleteDocument(documentId: String) {
        val (peer, path) = decode(documentId)
        if (path == null) throw FileNotFoundException("Cannot delete a shared root.")
        io {
            val remote = endpoint(peer)
            val entry = remote.request(ExplorerPacket(op = ExplorerOp.STAT, path = path)).entries.single()
            remote.request(ExplorerPacket(op = ExplorerOp.DELETE, path = path, version = entry.version))
        }
        notifyParent("r:$peer")
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val (peer, path) = decode(documentId)
        if (path == null) throw FileNotFoundException("Cannot rename a shared root.")
        val changed = io {
            val remote = endpoint(peer)
            val entry = remote.request(ExplorerPacket(op = ExplorerOp.STAT, path = path)).entries.single()
            remote.request(ExplorerPacket(op = ExplorerOp.RENAME, path = path,
                target = displayName, version = entry.version)).entries.single()
        }
        notifyParent("r:$peer")
        return encode(peer, changed.path)
    }

    private fun addDocument(cursor: MatrixCursor, columns: Array<out String>, id: String,
                            peer: String, entry: ExplorerEntry?) {
        val prefs = providerContext().getSharedPreferences("mesh_sharing", 0)
        val name = if (entry == null) SharedFolder.folderName(prefs.getString("name_$peer", peer) ?: peer) else entry.name
        cursor.addRow(columns.map { column -> when (column) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
            DocumentsContract.Document.COLUMN_MIME_TYPE -> if (entry?.directory != false)
                DocumentsContract.Document.MIME_TYPE_DIR else mime(entry.name)
            DocumentsContract.Document.COLUMN_SIZE -> entry?.size ?: 0L
            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> entry?.modified ?: 0L
            DocumentsContract.Document.COLUMN_FLAGS -> if (entry?.directory != false)
                DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                    (if (entry == null) 0 else DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                        DocumentsContract.Document.FLAG_SUPPORTS_RENAME)
                else DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            else -> null
        } })
    }

    private fun rootPath(peer: String): String {
        val roots = io { ExplorerFiles.list(endpoint(peer), "") }
        return roots.entries.firstOrNull { it.directory && it.name.startsWith("mesh-") }?.path
            ?: roots.entries.firstOrNull { it.directory && it.name == "my-mesh" }?.path
            ?: throw FileNotFoundException("The device has not shared its Mesh folder.")
    }

    private fun endpoint(peer: String) = MainActivity.networkEndpoint(peer)
        ?: throw FileNotFoundException("Could not connect to the Mesh network folder.")

    private fun encode(peer: String, path: String) = "f:$peer:" +
        Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))

    private fun decode(id: String): Pair<String, String?> {
        val parts = id.split(':', limit = 3)
        if (parts.size < 2 || parts[0] !in listOf("r", "f") ||
            runCatching { UUID.fromString(parts[1]) }.isFailure)
            throw FileNotFoundException("Unknown Mesh network folder.")
        val prefs = providerContext().getSharedPreferences("mesh_sharing", 0)
        if (!prefs.getBoolean("remote_${parts[1]}", false)) throw FileNotFoundException("Folder is no longer shared.")
        val path = if (parts[0] == "r") null else {
            if (parts.size != 3) throw FileNotFoundException("Invalid document ID.")
            runCatching { String(Base64.getUrlDecoder().decode(parts[2]), Charsets.UTF_8) }
                .getOrElse { throw FileNotFoundException("Invalid document ID.") }
        }
        return parts[1] to path
    }

    private fun mime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
    }

    private fun parentPath(path: String): String {
        val cut = path.lastIndexOfAny(charArrayOf('/', '\\'))
        if (cut < 1) throw FileNotFoundException("Invalid shared file path.")
        return path.substring(0, cut)
    }

    private fun authority() = "${providerContext().packageName}.network"
    private fun providerContext() = context ?: throw FileNotFoundException("Mesh is unavailable.")
    private fun notifyParent(parent: String) = providerContext().contentResolver.notifyChange(
        DocumentsContract.buildChildDocumentsUri(authority(), parent), null)
    private fun <T> io(action: suspend () -> T): T = runBlocking { withTimeout(45_000) { action() } }
}
