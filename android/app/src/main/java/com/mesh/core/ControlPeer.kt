package com.mesh.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Requests belong to one authenticated session. Replies from another session never complete them. */
class ControlPeer(private val send: suspend (ControlPacket) -> Unit) : Closeable {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ControlPacket>>()
    @Volatile private var closed = false

    suspend fun request(op: Int, text: String = "", arg: String = "", number: Long = 0): ControlPacket {
        if (closed) throw IOException("Device disconnected.")
        val id = UUID.randomUUID().toString()
        val response = CompletableDeferred<ControlPacket>()
        pending[id] = response
        try {
            val reply = withTimeout(75_000) {
                send(ControlPacket(id = id, op = op, text = text, arg = arg, number = number))
                response.await()
            }
            if (reply.error.isNotEmpty()) throw IOException(reply.error)
            return reply
        } finally { pending.remove(id) }
    }

    fun receive(packet: ControlPacket) {
        if (packet.reply && !closed) pending[packet.id]?.complete(packet)
    }

    override fun close() {
        closed = true
        pending.values.forEach { it.completeExceptionally(IOException("Device disconnected.")) }
        pending.clear()
    }
}
