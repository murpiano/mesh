package com.mesh.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FolderBrowserTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun listsDirectoriesFirstAndHidesTransferFiles() {
        val root = temp.newFolder("share")
        File(root, "b.txt").writeText("b")
        File(root, "a.txt").writeText("a")
        File(root, "z").mkdir()
        File(root, ".mesh-upload-test").writeText("incomplete")
        assertEquals(listOf("z", "a.txt", "b.txt"), FolderBrowser(root).list(root).map { it.name })
    }

    @Test fun refusesOutsidePathsAndSymbolicLinks() {
        val root = temp.newFolder("share")
        val outside = temp.newFolder("private")
        File(outside, "secret.txt").writeText("private")
        val browser = FolderBrowser(root)
        assertTrue(runCatching { browser.checked(outside) }.isFailure)
        assertTrue(runCatching { browser.checked(File(root, "../private/secret.txt")) }.isFailure)
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertTrue(browser.list(root).isEmpty())
        assertTrue(runCatching { browser.checked(File(link, "secret.txt")) }.isFailure)
    }

    @Test fun browsesNestedFilesWithoutNetwork() {
        val root = temp.newFolder("share")
        val nested = File(root, "nested").apply { mkdir() }
        File(nested, "offline.txt").writeText("cached")
        val browser = FolderBrowser(root)
        assertEquals(nested.canonicalFile, browser.checked(nested))
        assertEquals("cached", browser.list(nested).single().readText())
    }
}
