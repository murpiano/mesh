package com.mesh.core

import java.io.Closeable

/** Local storage operations, independent of File paths or Android document grants. */
interface ExplorerBackend : Closeable {
    suspend fun execute(packet: ExplorerPacket): ExplorerPacket
    suspend fun dispose()
}
