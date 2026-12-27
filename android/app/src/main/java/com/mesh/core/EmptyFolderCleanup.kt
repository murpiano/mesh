package com.mesh.core

import java.io.File

/** Remove obsolete empty physical directories; never delete files or follow links. */
internal object EmptyFolderCleanup {
    fun prune(root: File): Int {
        if (root.canonicalFile != root.absoluteFile || !root.isDirectory) return 0
        fun visit(directory: File, depth: Int): Int {
            if (depth > 64 || directory.canonicalFile != directory.absoluteFile) return 0
            val entries = directory.listFiles() ?: return 0
            var removed = 0
            for (entry in entries) {
                if (entry.isDirectory) removed += visit(entry, depth + 1)
            }
            // Recheck after traversal. A failed/non-readable listing is not empty.
            if (directory != root && directory.list()?.isEmpty() == true && directory.delete()) removed++
            return removed
        }
        return visit(root, 0)
    }
}
