package com.mesh.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/** One persistent folder per authenticated peer; the lower device ID owns the shared view. */
object SharedFolder {
    fun isHost(localId: String, peerId: String) = localId < peerId

    /** One user-visible folder for this phone, shared with each authenticated peer. */
    fun openVisible(storageRoot: File): File {
        val folder = File(storageRoot, "Mesh")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Allow file access to create the Mesh folder.")
        if (Files.isSymbolicLink(folder.toPath())) throw IOException("The Mesh folder cannot be a symbolic link.")
        return folder.canonicalFile
    }

    fun open(dataDirectory: File, peerId: String): File {
        require(peerId.isNotBlank()) { "A paired device is required." }
        val key = MessageDigest.getInstance("SHA-256").digest(peerId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val folder = File(dataDirectory, "Shared/$key")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create the shared folder.")
        // Android may resolve platform-owned parent paths; reject user-controlled share links.
        if (Files.isSymbolicLink(folder.toPath()) || Files.isSymbolicLink(folder.parentFile!!.toPath()))
            throw IOException("The shared folder cannot be a symbolic link.")
        return folder.canonicalFile
    }
}
