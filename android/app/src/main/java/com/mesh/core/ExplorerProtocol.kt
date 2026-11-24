package com.mesh.core

import java.io.*

enum class ExplorerOp(val tag: Int) { LIST(1), STAT(2), READ(3), BEGIN_WRITE(4), WRITE(5), COMMIT(6), ABORT(7), MKDIR(8), RENAME(9), DELETE(10) }
data class ExplorerEntry(val name: String, val path: String, val directory: Boolean, val size: Long, val modified: Long, val version: String)
data class ExplorerPacket(val id: String = "", val op: ExplorerOp = ExplorerOp.LIST, val reply: Boolean = false,
    val path: String = "", val target: String = "", val offset: Long = 0, val size: Long = 0,
    val version: String = "", val data: ByteArray = byteArrayOf(), val entries: List<ExplorerEntry> = emptyList(), val error: String = "")
data class ExplorerMessage(val packet: ExplorerPacket) : MeshMessage()

/** Version 1 RPC. Fields and bounds mirror Mesh.Core/ExplorerProtocol.cs. */
object ExplorerProtocol {
    const val CHUNK_SIZE = 65536
    const val PAGE_SIZE = 256
    const val MAX_PACKET_BYTES = 512 * 1024
    fun page(items: List<ExplorerEntry>): List<ExplorerEntry> {
        var budget = 256 * 1024
        val result = mutableListOf<ExplorerEntry>()
        for (entry in items) {
            val size = 40 + entry.name.toByteArray(Charsets.UTF_8).size + entry.path.toByteArray(Charsets.UTF_8).size + entry.version.toByteArray(Charsets.UTF_8).size
            if (result.size == PAGE_SIZE || size > budget) break
            result += entry; budget -= size
        }
        return result
    }
    fun write(output: DataOutputStream, p: ExplorerPacket) {
        val bytes = ByteArrayOutputStream()
        val b = DataOutputStream(bytes)
        b.writeByte(p.op.tag); b.writeBoolean(p.reply)
        string(b, p.id); string(b, p.path); string(b, p.target)
        b.writeLong(p.offset); b.writeLong(p.size); string(b, p.version); string(b, p.error)
        require(p.data.size <= CHUNK_SIZE) { "Explorer chunk too large." }
        b.writeInt(p.data.size); b.write(p.data)
        require(p.entries.size <= PAGE_SIZE) { "Explorer page too large." }
        b.writeInt(p.entries.size)
        for (e in p.entries) {
            string(b, e.name); string(b, e.path); b.writeBoolean(e.directory)
            b.writeLong(e.size); b.writeLong(e.modified); string(b, e.version)
        }
        require(bytes.size() <= MAX_PACKET_BYTES) { "Explorer packet too large." }
        output.writeInt(bytes.size()); output.write(bytes.toByteArray())
    }
    fun read(input: DataInputStream): ExplorerPacket {
        val size = input.readInt()
        if (size !in 0..MAX_PACKET_BYTES) throw IOException("Invalid explorer packet length.")
        val bytes = ByteArray(size); input.readFully(bytes)
        val b = DataInputStream(ByteArrayInputStream(bytes))
        val tag = b.readUnsignedByte()
        val op = ExplorerOp.entries.firstOrNull { it.tag == tag } ?: throw IOException("Unknown explorer operation.")
        val reply = boolean(b); val id = string(b); val path = string(b); val target = string(b)
        val offset = b.readLong(); val length = b.readLong(); val version = string(b); val error = string(b)
        val n = b.readInt()
        if (n !in 0..CHUNK_SIZE) throw IOException("Invalid explorer chunk length.")
        val data = ByteArray(n); b.readFully(data)
        val count = b.readInt()
        if (count !in 0..PAGE_SIZE) throw IOException("Invalid explorer page length.")
        val entries = List(count) { ExplorerEntry(string(b), string(b), boolean(b), b.readLong(), b.readLong(), string(b)) }
        if (b.available() != 0) throw IOException("Trailing explorer packet data.")
        return ExplorerPacket(id, op, reply, path, target, offset, length, version, data, entries, error)
    }
    private fun string(b: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 32768) { "Explorer string too long." }; b.writeInt(bytes.size); b.write(bytes)
    }
    private fun string(b: DataInputStream): String {
        val n = b.readInt(); if (n !in 0..32768) throw IOException("Invalid explorer string length.")
        val bytes = ByteArray(n); b.readFully(bytes)
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }
    private fun boolean(b: DataInputStream): Boolean = when (b.readUnsignedByte()) { 0 -> false; 1 -> true; else -> throw IOException("Invalid explorer boolean.") }
}
