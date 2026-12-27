package com.mesh.core

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Local browser boundary. Never follows links outside the one opened shared folder. */
class FolderBrowser(root: File) {
    val root = root.canonicalFile

    fun checked(file: File): File {
        val path = file.canonicalFile
        require(path == root || path.toPath().startsWith(root.toPath())) { "Outside shared folder." }
        var current: File? = file.absoluteFile
        while (current != null && current != root.parentFile) {
            require(!Files.isSymbolicLink(current.toPath())) { "Symbolic links are not supported." }
            current = current.parentFile
        }
        return path
    }

    fun list(directory: File): List<File> = (checked(directory).listFiles()
        ?: throw IOException("Cannot read folder."))
        .filter { !Files.isSymbolicLink(it.toPath()) && !it.name.startsWith(".mesh-") }
        .sortedWith(compareBy<File> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}
