package com.mesh.core

import org.junit.Assert.*
import org.junit.Test

class DownloadsNamesTest {
    @Test fun survivesAndroid11HiddenNameRewriting() {
        for (logical in listOf(DownloadsTree.MARKER, ".mesh-upload-123.tmp", ".ноты.pdf",
                "mesh-encoded-user.bin", "score.pdf", "mesh-AI PONT (dev)")) {
            val physical = DownloadsNames.encode(logical)
            // Android 11 MediaProvider FileUtils.sanitizeDisplayName(name, true).
            val sanitized = if (physical.startsWith('.')) "_$physical" else physical
            assertEquals(physical, sanitized)
            assertEquals(logical, DownloadsNames.decode(sanitized))
        }
    }
    @Test fun preservesNestedNamesAndDoesNotCollideWithOrdinaryFiles() {
        val path = "Download/Mesh/mesh-AI PONT (dev)/.scores/"
        assertEquals(path, DownloadsNames.decodePath(DownloadsNames.encodePath(path)))
        val encoded = DownloadsNames.encode(".score.pdf")
        assertNotEquals(encoded, DownloadsNames.encode(encoded))
        assertEquals(encoded, DownloadsNames.decode(DownloadsNames.encode(encoded)))
        assertEquals("mesh-encoded-xx.bin", DownloadsNames.decode("mesh-encoded-xx.bin"))
    }
    @Test fun acceptsCollisionSuffixForMarkersHiddenAndOrdinaryFiles() {
        for (name in listOf(DownloadsTree.MARKER, ".score.pdf", "score.pdf", "notes")) {
            val encoded = DownloadsNames.encode(name)
            val dot = encoded.lastIndexOf('.')
            val suffixed = if (dot > 0) encoded.substring(0, dot) + " (1)" + encoded.substring(dot)
                else "$encoded (1)"
            val path = "Download/Mesh/mesh-PC/"
            val saved = DownloadsNames.alias(path, suffixed, name)
            assertTrue(DownloadsNames.isCollisionName(name, suffixed))
            assertEquals(name, DownloadsNames.resolve(path, suffixed, saved))
            assertEquals(suffixed, DownloadsNames.resolve(path, suffixed, null))
        }
    }
    @Test fun doesNotGuessAliasesOrAcceptUnrelatedProviderRewrites() {
        val path = "Download/Mesh/mesh-PC/"
        val physical = "score (2).pdf"
        val saved = DownloadsNames.alias(path, physical, "score.pdf")
        assertEquals(physical, DownloadsNames.resolve(path + "other/", physical, saved))
        assertEquals("renamed.pdf", DownloadsNames.resolve(path, "renamed.pdf", saved))
        assertEquals(physical, DownloadsNames.resolve(path, physical, "broken"))
        for (other in listOf("score (0).pdf", "score (x).pdf", "score (1).txt", "other (1).pdf"))
            assertFalse(DownloadsNames.isCollisionName("score.pdf", other))
        assertTrue(DownloadsNames.isCollisionName("score (1).pdf", "score (1) (2).pdf"))
    }
}
