package com.mesh.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.IOException
import java.util.UUID

class ClipboardPeer(private val send: suspend (ClipboardPacket) -> Unit, private val readText: () -> String) : Closeable {
    private val gate = Any()
    private var pending: CompletableDeferred<ClipboardPacket>? = null
    private var id: String? = null
    private var closed = false
    private var reading = false

    suspend fun request(): String {
        val key = UUID.randomUUID().toString()
        val completion = CompletableDeferred<ClipboardPacket>()
        synchronized(gate) {
            if (closed) throw IOException("Device disconnected.")
            if (pending != null) throw IOException("A clipboard request is already in progress.")
            id = key; pending = completion
        }
        try {
            val reply = withTimeout(15_000) { send(ClipboardPacket(key)); completion.await() }
            if (reply.error.isNotEmpty()) throw IOException(reply.error)
            return reply.text
        } finally { synchronized(gate) { if (id == key) { id = null; pending = null } } }
    }

    suspend fun receive(packet: ClipboardPacket) {
        synchronized(gate) {
            if (closed) return
            if (packet.reply) {
                if (id == packet.id) pending?.complete(packet)
                return
            }
            if (reading) return
            reading = true
        }
        try {
            val reply = try {
                val text = readText()
                if (text.toByteArray(Charsets.UTF_8).size > ClipboardProtocol.MAX_TEXT_BYTES)
                    throw IOException("Clipboard text is larger than 1 MiB.")
                ClipboardPacket(packet.id, reply = true, text = text)
            } catch (e: Exception) {
                ClipboardPacket(packet.id, reply = true, error = if (e is IOException) e.message ?: "Cannot read clipboard."
                    else "Cannot read the clipboard. Try again on the other device.")
            }
            runCatching { send(reply) }
        } finally { synchronized(gate) { reading = false } }
    }

    override fun close() {
        synchronized(gate) {
            closed = true
            pending?.completeExceptionally(IOException("Device disconnected. Request the clipboard again after reconnecting."))
            pending = null; id = null
        }
    }
}
