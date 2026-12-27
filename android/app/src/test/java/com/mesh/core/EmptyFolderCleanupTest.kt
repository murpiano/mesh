package com.mesh.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class EmptyFolderCleanupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun removesNestedGhostsButKeepsRootFilesAndMarkedEmptyFolders() {
        val root = temp.newFolder("mesh-TV")
        File(root, "obsolete/nested").mkdirs()
        val active = File(root, "active").apply { mkdir() }
        File(active, "note.txt").writeText("current")
        val empty = File(root, "intentional-empty").apply { mkdir() }
        File(empty, "marker").writeText("")
        assertEquals(2, EmptyFolderCleanup.prune(root))
        assertTrue(root.isDirectory)
        assertFalse(File(root, "obsolete").exists())
        assertEquals("current", File(active, "note.txt").readText())
        assertTrue(empty.isDirectory)
        assertEquals(0, EmptyFolderCleanup.prune(root))
    }

    @Test fun neverTraversesLinksOrOtherSharedRoots() {
        val root = temp.newFolder("mesh-TV")
        val other = temp.newFolder("mesh-PC")
        val untouched = File(other, "empty").apply { mkdir() }
        Files.createSymbolicLink(File(root, "link").toPath(), other.toPath())
        assertEquals(0, EmptyFolderCleanup.prune(root))
        assertTrue(untouched.isDirectory)
        assertTrue(Files.isSymbolicLink(File(root, "link").toPath()))
    }
}
