package com.mesh.core

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream

/** Uses only the user-granted tree URI, never turns a content URI into a raw File path. */
class AndroidDocumentTree(private val resolver: ContentResolver, val treeUri: Uri,
                          override val rootId: String = DocumentsContract.getTreeDocumentId(treeUri)) : DocumentTreeAccess {
    fun uri(id: String = rootId): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
    private val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
    private fun query(uri: Uri): List<TreeDocument> = resolver.query(uri, columns, null, null, null)?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(TreeDocument(cursor.getString(0), cursor.getString(1),
                cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                if (cursor.isNull(3)) 0 else cursor.getLong(3), if (cursor.isNull(4)) 0 else cursor.getLong(4)))
        }
    } ?: throw IOException("The document provider is unavailable.")
    override fun stat(id: String) = query(uri(id)).singleOrNull() ?: throw IOException("Document no longer exists.")
    override fun children(id: String) = query(DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, id))
    override fun create(parent: String, name: String, directory: Boolean): TreeDocument {
        val result = DocumentsContract.createDocument(resolver, uri(parent),
            if (directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream", TreeStorePath.name(name))
            ?: throw IOException("Cannot create a document in the selected folder.")
        return stat(DocumentsContract.getDocumentId(result))
    }
    override fun rename(id: String, name: String): TreeDocument {
        val result = DocumentsContract.renameDocument(resolver, uri(id), TreeStorePath.name(name))
            ?: throw IOException("Cannot rename a document in the selected folder.")
        return stat(DocumentsContract.getDocumentId(result))
    }
    override fun delete(id: String) {
        if (!DocumentsContract.deleteDocument(resolver, uri(id))) throw IOException("Cannot delete this document.")
    }
    override fun read(id: String, offset: Long, count: Int): ByteArray =
        (resolver.openInputStream(uri(id)) ?: throw IOException("Cannot read this document.")).use { stream ->
            var remaining = offset
            while (remaining > 0) {
                val skipped = stream.skip(remaining)
                if (skipped > 0) remaining -= skipped
                else { if (stream.read() < 0) throw EOFException("Document ended before requested offset."); remaining-- }
            }
            val bytes = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = stream.read(bytes, read, count - read)
                if (n < 0) throw EOFException("Document changed during transfer.")
                if (n == 0) throw IOException("Document provider stopped returning data.")
                read += n
            }
            bytes
        }
    override fun write(id: String): OutputStream = resolver.openOutputStream(uri(id), "wt")
        ?: throw IOException("Cannot write this document.")
}
