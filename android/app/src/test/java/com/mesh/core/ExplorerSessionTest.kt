package com.mesh.core

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

class ExplorerSessionTest {
    private fun identity(name: String): Pair<X509Certificate, PrivateKey> {
        val keys = KeyStore.getInstance("PKCS12")
        javaClass.getResourceAsStream("/$name")!!.use { keys.load(it, "testpass".toCharArray()) }
        return keys.getCertificate("mesh") as X509Certificate to keys.getKey("mesh", "testpass".toCharArray()) as PrivateKey
    }
    @Test fun `file RPC over TLS preserves bytes and disconnected file commands are never queued`() = runBlocking {
        val root = Files.createTempDirectory("mesh-explorer-tls-").toFile()
        val a = identity("identity_a.p12"); val b = identity("identity_b.p12")
        val pair = coroutineScope {
            PairingListener(a, 0).use { listener ->
                val accepted = async { listener.accept() }
                val client = PairingSession.connect(b, "127.0.0.1", listener.port, null)
                accepted.await() to client
            }
        }
        lateinit var server: MeshSession; lateinit var client: MeshSession
        val storeServer = ExplorerStore(listOf(root)); val storeClient = ExplorerStore(listOf(root))
        val serverPeer = ExplorerPeer(storeServer) { server.send(ExplorerMessage(it)) }
        val clientPeer = ExplorerPeer(storeClient) { client.send(ExplorerMessage(it)) }
        server = MeshSession.fromTransport(pair.first.detachTransport(), "client", "127.0.0.1", 0,
            onMessageReceived = { if (it is ExplorerMessage) serverPeer.receive(it.packet) })
        client = MeshSession.fromTransport(pair.second.detachTransport(), "server", "127.0.0.1", 0,
            onMessageReceived = { if (it is ExplorerMessage) clientPeer.receive(it.packet) })
        try {
            val bytes = ByteArray(1024 * 1024 + 17).apply { java.util.Random(42).nextBytes(this) }
            val entry = ExplorerFiles.write(clientPeer.remote, root.path, "network.bin", bytes.size.toLong(), "missing", ByteArrayInputStream(bytes))
            val output = ByteArrayOutputStream(); ExplorerFiles.readTo(clientPeer.remote, entry, output)
            assertArrayEquals(bytes, output.toByteArray())
            assertEquals(MeshSessionState.CONNECTED, client.state)
            server.close()
            withTimeout(5000) { while (client.state == MeshSessionState.CONNECTED) delay(10) }
            var refused = false
            try { client.send(ExplorerMessage(ExplorerPacket(op = ExplorerOp.DELETE, path = entry.path, version = entry.version))) } catch (_: IOException) { refused = true }
            assertTrue(refused); assertTrue(client.drainPendingSends().none { it is ExplorerMessage }); assertTrue(File(entry.path).exists())
            refused = false
            try { client.send(ClipboardMessage(ClipboardPacket("late"))) } catch (_: IOException) { refused = true }
            assertTrue(refused); assertTrue(client.drainPendingSends().none { it is ClipboardMessage })
            refused = false
            try { client.send(CastStart("expired")) } catch (_: IOException) { refused = true }
            assertTrue(refused); assertTrue(client.drainPendingSends().none { it is CastStart })
        } finally {
            server.close(); client.close(); serverPeer.close(); clientPeer.close(); storeServer.dispose(); storeClient.dispose(); root.deleteRecursively()
        }
    }
}
