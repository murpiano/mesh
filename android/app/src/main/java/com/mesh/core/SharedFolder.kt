package com.mesh.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/** One persistent folder per authenticated peer; the lower device ID owns the shared view. */
object SharedFolder {
    fun isHost(localId: String, peerId: String) = localId < peerId

    fun folderName(deviceName: String): String = "mesh-" + deviceName.trim()
        .map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("")
        .trimEnd('.', ' ').ifBlank { "device" }

    /** A received path is visible only after a real, distinct local directory exists. */
    fun receivedFolder(storageRoot: File, peerName: String, localName: String): File? {
        if (peerName.isBlank() || folderName(peerName) == folderName(localName)) return null
        val folder = File(storageRoot, folderName(peerName))
        return folder.takeIf { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
    }

    /** One user-visible folder for this device, shared with each authenticated peer. */
    fun openVisible(storageRoot: File, deviceName: String = "my-mesh", previousName: String? = null): File {
        val folder = File(storageRoot, if (deviceName == "my-mesh") deviceName else folderName(deviceName))
        val legacy = File(storageRoot, "Mesh")
        val old = previousName?.let { File(storageRoot, folderName(it)) }
            ?.takeIf { it != folder && it.isDirectory } ?: File(storageRoot, "my-mesh")
        if (Files.isSymbolicLink(legacy.toPath()) || Files.isSymbolicLink(folder.toPath()))
            throw IOException("The shared folder cannot be a symbolic link.")
        if (Files.isSymbolicLink(old.toPath())) throw IOException("The shared folder cannot be a symbolic link.")
        if (old.isDirectory && old != folder) {
            if (!folder.exists() && !old.renameTo(folder)) throw IOException("Cannot rename the shared folder.")
            if (old.isDirectory) {
                for (file in old.listFiles() ?: throw IOException("Cannot read the old shared folder.")) {
                    if (Files.isSymbolicLink(file.toPath())) throw IOException("The shared folder contains a symbolic link.")
                    var target = File(folder, file.name)
                    var suffix = 1
                    while (target.exists()) target = File(folder, "${file.name} (from previous ${suffix++})")
                    if (!file.renameTo(target)) throw IOException("Cannot move ${file.name} into the renamed folder.")
                }
                old.delete()
            }
        }
        if (legacy.isDirectory && !folder.exists() && !legacy.renameTo(folder))
            throw IOException("Cannot move the existing Mesh folder to my-mesh.")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Allow file access to create the my-mesh folder.")
        if (legacy.isDirectory && legacy != folder) {
            for (file in legacy.listFiles() ?: throw IOException("Cannot read the existing Mesh folder.")) {
                if (Files.isSymbolicLink(file.toPath())) throw IOException("The existing Mesh folder contains a symbolic link.")
                var target = File(folder, file.name)
                var suffix = 1
                while (target.exists()) target = File(folder, "${file.name} (from Mesh ${suffix++})")
                if (!file.renameTo(target)) throw IOException("Cannot move ${file.name} to my-mesh.")
            }
            legacy.delete()
        }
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
