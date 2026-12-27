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
}
