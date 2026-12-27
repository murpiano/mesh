package com.mesh.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.io.File

object ExplorerStorage {
    fun usesPrivateFolders(context: Context): Boolean = Build.VERSION.SDK_INT >= 29 && context.resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_TYPE_MASK == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    fun fullAccess(context: Context): Boolean = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    fun selectedTree(context: Context): Uri? {
        val saved = context.getSharedPreferences("mesh_storage", Context.MODE_PRIVATE).getString("tree", null) ?: return null
        val uri = Uri.parse(saved)
        return uri.takeIf { context.contentResolver.persistedUriPermissions.any { grant ->
            grant.uri == uri && grant.isReadPermission && grant.isWritePermission
        } }
    }
    fun permitted(context: Context): Boolean = usesPrivateFolders(context) || fullAccess(context) || selectedTree(context) != null
    fun rememberTree(context: Context, uri: Uri, flags: Int) {
        val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        require(flags and access == access) { "Select a folder with read and write access." }
        context.contentResolver.takePersistableUriPermission(uri, access)
        require(AndroidDocumentTree(context.contentResolver, uri).stat(
            android.provider.DocumentsContract.getTreeDocumentId(uri)).directory) { "Select a folder." }
        context.getSharedPreferences("mesh_storage", Context.MODE_PRIVATE).edit().putString("tree", uri.toString()).apply()
    }
    data class Folder(val path: String, val file: File? = null, val uri: Uri? = null,
                      val tree: DocumentTreeAccess? = null, val name: String,
                      val displayPath: String = "../$name", val legacy: File? = null, val imported: File? = null) {
        fun store(): ExplorerBackend {
            val backend = file?.let { ExplorerStore(listOf(it)) } ?: DocumentTreeStore(requireNotNull(tree), name)
            return if (legacy != null && imported != null) ImportingExplorerBackend(backend, path, legacy, imported) else backend
        }
    }
    internal fun localFolder(file: File, name: String): Folder = file.canonicalFile.let {
        Folder(it.path, file = it, name = name)
    }
    /** TV uses app-owned public Downloads; phones keep public or explicitly selected folders. */
    fun folder(context: Context, deviceName: String, create: Boolean = true,
               own: Boolean = false, previousName: String? = null): Folder? {
        val name = SharedFolder.folderName(deviceName)
        TreeStorePath.name(name)
        if (usesPrivateFolders(context) && Build.VERSION.SDK_INT >= 29) {
            val tree = DownloadsTree(AndroidDownloads(context), name)
            if (create) tree.ensureRoot() else if (!tree.exists()) return null
            return Folder("/$name", tree = tree, name = name, displayPath = tree.location.trimEnd('/'),
                legacy = File(context.filesDir, "tv-shared/$name"), imported = File(context.filesDir, "tv-download-import/$name"))
        }
        if (selectedTree(context) == null && fullAccess(context)) {
            val root = Environment.getExternalStorageDirectory()
            val file = if (own && create) SharedFolder.openVisible(root, deviceName, previousName)
                else File(root, name)
            require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Shared folder is a symbolic link." }
            if (!file.exists() && create && !file.mkdirs()) throw java.io.IOException("Cannot create shared folder.")
            if (!file.isDirectory) return null
            return localFolder(file, name)
        }
        val uri = selectedTree(context) ?: return null
        val parent = AndroidDocumentTree(context.contentResolver, uri)
        val children = parent.children(parent.rootId)
        var doc = children.singleOrNull { it.name == name }
        if (doc == null && create && previousName != null && previousName != deviceName) {
            children.singleOrNull { it.name == SharedFolder.folderName(previousName) }?.let {
                require(it.directory) { "Previous shared path is not a folder." }
                doc = parent.rename(it.id, name)
            }
        }
        if (doc == null && create) doc = parent.create(parent.rootId, name, true)
        val found = doc ?: return null
        require(found.directory && found.name == name) { "The shared path is not the requested folder." }
        val tree = AndroidDocumentTree(context.contentResolver, uri, found.id)
        return Folder("/$name", uri = tree.uri(), tree = tree, name = name)
    }
    fun sharedStore(context: Context, name: String, enabled: Boolean): ExplorerBackend =
        if (enabled) (folder(context, name, own = true)
            ?: throw java.io.IOException("Choose a shared folder first.")).store() else ExplorerStore(emptyList())
    fun store(context: Context): ExplorerStore {
        val app = context.applicationContext
        val roots = mutableListOf(Environment.getExternalStorageDirectory().canonicalFile)
        app.getExternalFilesDirs(null).filterNotNull().forEach {
            val marker = it.path.indexOf("/Android/")
            if (marker > 0) roots += File(it.path.substring(0, marker)).canonicalFile
        }
        return ExplorerStore(roots.distinct()) { fullAccess(app) }
    }
}
