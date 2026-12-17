package com.mesh.core

import android.os.Environment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

/** A real, user-visible Android folder mirroring a peer's offered folder. */
class FolderMirror(private val peerId: String, private val name: String, private val stateDir: File,
                   private val remote: ExplorerEndpoint) : AutoCloseable {
    private val folderName = SharedFolder.folderName(name).also {
        require(name.isNotBlank() && name.none { c -> c == '/' || c == '\\' || c.isISOControl() }) {
            "Invalid device name for a local folder."
        }
    }
    val folder = File(Environment.getExternalStorageDirectory(), folderName)
    private val stateFile = File(stateDir, "$peerId.properties")
    private val state = Properties()
    private val localStore: ExplorerStore
    private val local: ExplorerEndpoint

    init {
        if (!stateDir.isDirectory && !stateDir.mkdirs()) throw IOException("Cannot create mirror state.")
        if (stateFile.isFile) stateFile.inputStream().use(state::load)
        val oldName = state.getProperty("@name")
        if (oldName != null && oldName != name) {
            val old = File(folder.parentFile, SharedFolder.folderName(oldName))
            if (old.isDirectory && !folder.exists() && !old.renameTo(folder))
                throw IOException("Cannot rename the network folder.")
        }
        if (Files.isSymbolicLink(folder.toPath())) throw IOException("Network folder is a symbolic link.")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create the network folder.")
        state.setProperty("@name", name)
        localStore = ExplorerStore(listOf(folder))
        local = ExplorerEndpoint { localStore.execute(it) }
    }

    /** One metadata pass. Transfer time is additional to the one-second polling interval. */
    suspend fun sync() {
        val root = ExplorerFiles.list(remote, "").entries.firstOrNull {
            it.directory && it.name == SharedFolder.folderName(name)
        } ?: throw IOException("The peer has not shared its folder.")
        repeat(256) {
            currentCoroutineContext().ensureActive()
            val localTree = scan(local, folder.path)
            val remoteTree = scan(remote, root.path)
            val changed = reconcile(localTree, remoteTree, root.path)
            if (!changed) {
                // Record only states that are known to agree. Subsequent passes can then
                // distinguish a deletion from a newly added file.
                for (path in localTree.keys.intersect(remoteTree.keys)) {
                    val l = localTree.getValue(path); val r = remoteTree.getValue(path)
                    if (l.directory == r.directory && state.getProperty(key(path)) == null)
                        state.setProperty(key(path), signature(l) + "|" + signature(r))
                }
                save()
                return
            }
        }
        save() // A large initial folder continues on the next poll.
    }

    private suspend fun scan(endpoint: ExplorerEndpoint, root: String): Map<String, ExplorerEntry> {
        val result = linkedMapOf<String, ExplorerEntry>()
        suspend fun visit(path: String, relative: String, depth: Int) {
            if (depth > 32 || result.size > 10_000) throw IOException("Network folder is too large or deeply nested.")
            for (entry in ExplorerFiles.list(endpoint, path).entries) {
                if (entry.name.startsWith(".mesh-upload-") || entry.name.startsWith(".mesh-mirror-")) continue
                if (entry.name.isEmpty() || entry.name == "." || entry.name == ".." ||
                    entry.name.any { it == '/' || it == '\\' || it.isISOControl() }) continue
                val key = if (relative.isEmpty()) entry.name else "$relative/${entry.name}"
                result[key] = entry
                if (entry.directory) visit(entry.path, key, depth + 1)
            }
        }
        visit(root, "", 0)
        return result
    }

    private suspend fun reconcile(localTree: Map<String, ExplorerEntry>, remoteTree: Map<String, ExplorerEntry>,
                                  remoteRoot: String): Boolean {
        val paths = (localTree.keys + remoteTree.keys + state.stringPropertyNames()
            .filter { it.startsWith("p:") }.map { it.removePrefix("p:") })
            .distinct().sortedWith(compareBy<String> { it.count { c -> c == '/' } }.thenBy { it })
        for (path in paths) {
            val l = localTree[path]; val r = remoteTree[path]
            val previous = state.getProperty(key(path))?.split('|', limit = 2)
            val wasLocal = previous?.getOrNull(0); val wasRemote = previous?.getOrNull(1)
            if (l == null && r == null) { state.remove(key(path)); continue }
            if (l != null && r != null && l.directory != r.directory) {
                throw IOException("File and folder have the same name: $path")
            }
            if (l?.directory == true || r?.directory == true) {
                if (l == null && r != null) {
                    if (wasLocal != null && subtreeUnchanged(path, remoteTree, false)) {
                        remote.request(ExplorerPacket(op = ExplorerOp.DELETE, path = r.path, version = r.version, size = 1))
                        forgetSubtree(path)
                    } else local.request(ExplorerPacket(op = ExplorerOp.MKDIR,
                        path = localParent(path), target = r.name))
                    recordAfter(path, remoteRoot)
                    return true
                }
                if (r == null && l != null) {
                    if (wasRemote != null && subtreeUnchanged(path, localTree, true)) {
                        local.request(ExplorerPacket(op = ExplorerOp.DELETE, path = l.path, version = l.version, size = 1))
                        forgetSubtree(path)
                    } else remote.request(ExplorerPacket(op = ExplorerOp.MKDIR,
                        path = remoteParent(path, remoteTree, remoteRoot), target = l.name))
                    recordAfter(path, remoteRoot)
                    return true
                }
                if (previous == null && l != null && r != null) {
                    state.setProperty(key(path), "d|d"); save()
                }
                continue
            }
            if (l == null && r != null) {
                if (wasLocal != null && wasRemote == signature(r)) {
                    remote.request(ExplorerPacket(op = ExplorerOp.DELETE, path = r.path, version = r.version))
                    state.remove(key(path))
                } else copy(remote, r, local, localParent(path))
                recordAfter(path, remoteRoot)
                return true
            }
            if (r == null && l != null) {
                if (wasRemote != null && wasLocal == signature(l)) {
                    local.request(ExplorerPacket(op = ExplorerOp.DELETE, path = l.path, version = l.version))
                    state.remove(key(path))
                } else copy(local, l, remote, remoteParent(path, remoteTree, remoteRoot))
                recordAfter(path, remoteRoot)
                return true
            }
            if (l == null || r == null) continue
            val localChanged = wasLocal != null && wasLocal != signature(l)
            val remoteChanged = wasRemote != null && wasRemote != signature(r)
            if (previous == null) {
                // Existing files at the same path may be unrelated. Keep the local one
                // under a conflict name, then make the original match the remote file.
                if (l.size != r.size || !sameContent(l, r)) {
                    copyWithConflict(l, r, path)
                    recordAfter(path, remoteRoot)
                    return true
                }
                state.setProperty(key(path), signature(l) + "|" + signature(r))
            } else if (localChanged && remoteChanged) {
                copyWithConflict(l, r, path)
                recordAfter(path, remoteRoot)
                return true
            } else if (localChanged) {
                copy(local, l, remote, remoteParent(path, remoteTree, remoteRoot))
                recordAfter(path, remoteRoot)
                return true
            } else if (remoteChanged) {
                copy(remote, r, local, localParent(path))
                recordAfter(path, remoteRoot)
                return true
            }
        }
        return false
    }

    private fun subtreeUnchanged(path: String, tree: Map<String, ExplorerEntry>, localSide: Boolean): Boolean {
        for ((key, entry) in tree) {
            if (key != path && !key.startsWith("$path/")) continue
            val previous = state.getProperty(key(key))?.split('|', limit = 2) ?: return false
            if (previous[if (localSide) 0 else 1] != signature(entry)) return false
        }
        return state.stringPropertyNames().filter { it.startsWith("p:") }
            .map { it.removePrefix("p:") }.filter { it == path || it.startsWith("$path/") }
            .all { it in tree }
    }

    private fun localParent(path: String): String = path.substringBeforeLast('/', "")
        .takeIf { it.isNotEmpty() }?.let { File(folder, it).path } ?: folder.path
    private fun remoteParent(path: String, tree: Map<String, ExplorerEntry>, root: String): String =
        path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let {
            tree[it]?.path ?: throw IOException("Parent folder disappeared: $it")
        } ?: root

    private suspend fun copy(source: ExplorerEndpoint, entry: ExplorerEntry, destination: ExplorerEndpoint, parent: String) {
        ExplorerFiles.copy(source, entry, destination, parent, replace = { true }, progress = { _, _, _ -> })
    }

    private suspend fun copyWithConflict(localEntry: ExplorerEntry, remoteEntry: ExplorerEntry, path: String) {
        val conflict = keepConflict(localEntry)
        try { copy(remote, remoteEntry, local, localParent(path)) }
        catch (e: Exception) { conflict.delete(); throw e }
    }

    private fun keepConflict(entry: ExplorerEntry): File {
        val source = File(entry.path)
        val stem = source.nameWithoutExtension; val ext = source.extension.let { if (it.isEmpty()) "" else ".$it" }
        var index = 1
        var target: File
        do { target = File(source.parentFile, "$stem (conflict $index)$ext"); index++ } while (target.exists())
        Files.copy(source.toPath(), target.toPath())
        return target
    }

    private suspend fun sameContent(localEntry: ExplorerEntry, remoteEntry: ExplorerEntry): Boolean {
        if (localEntry.size != remoteEntry.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        File(localEntry.path).inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val localHash = digest.digest()
        ExplorerFiles.readTo(remote, remoteEntry, object : java.io.OutputStream() {
            override fun write(value: Int) { digest.update(value.toByte()) }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { digest.update(bytes, offset, length) }
        })
        return localHash.contentEquals(digest.digest())
    }

    private suspend fun recordAfter(path: String, remoteRoot: String) {
        val l = scan(local, folder.path)[path]
        val r = scan(remote, remoteRoot)[path]
        if (l == null || r == null) state.remove(key(path))
        else state.setProperty(key(path), signature(l) + "|" + signature(r))
        save()
    }

    private fun forgetSubtree(path: String) {
        state.stringPropertyNames().filter { it.startsWith("p:") }
            .filter { it.removePrefix("p:").let { p -> p == path || p.startsWith("$path/") } }
            .forEach(state::remove)
    }

    private fun key(path: String) = "p:$path"

    private fun signature(entry: ExplorerEntry) = if (entry.directory) "d" else "f:${entry.version}"

    private fun save() {
        val temp = File(stateDir, "$peerId.properties.tmp")
        temp.outputStream().use { state.store(it, "Mesh folder mirror") }
        Files.move(temp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    override fun close() { localStore.close() }
}
