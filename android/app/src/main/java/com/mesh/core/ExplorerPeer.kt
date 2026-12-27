package com.mesh.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class ExplorerEndpoint(private val request: suspend (ExplorerPacket) -> ExplorerPacket) {
    suspend fun request(packet: ExplorerPacket): ExplorerPacket {
        val reply = request.invoke(packet)
        if (reply.error.isNotEmpty()) throw IOException(reply.error)
        return reply
    }
}

class ExplorerPeer(private val store: ExplorerBackend, private val send: suspend (ExplorerPacket) -> Unit) : Closeable {
    val local = ExplorerEndpoint { store.execute(it) }
    var remoteSupported = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ExplorerPacket>>()
    private val requests = Channel<ExplorerPacket>(32)
    val remote = ExplorerEndpoint { packet ->
        val q = packet.copy(id = UUID.randomUUID().toString(), reply = false)
        val answer = CompletableDeferred<ExplorerPacket>()
        pending[q.id] = answer
        try { withTimeout(45_000) { send(q); answer.await() } }
        finally { pending.remove(q.id) }
    }
    init {
        scope.launch {
            try { for (q in requests) { val reply = store.execute(q); runCatching { send(reply) } } }
            finally { withContext(NonCancellable) { store.dispose() } }
        }
    }
    fun receive(packet: ExplorerPacket) {
        if (!scope.isActive) return
        if (packet.reply) pending.remove(packet.id)?.complete(packet)
        else if (!requests.trySend(packet).isSuccess) scope.launch { runCatching { send(ExplorerPacket(packet.id, packet.op, reply = true, error = "Explorer is busy. Try again.")) } }
    }
    override fun close() {
        requests.close(); scope.cancel(); store.close()
        pending.values.forEach { it.completeExceptionally(IOException("Device disconnected. Refresh to reconnect. The last operation may need checking.")) }
        pending.clear()
    }
}
