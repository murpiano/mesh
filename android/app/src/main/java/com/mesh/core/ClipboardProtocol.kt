package com.mesh.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

data class ClipboardPacket(val id: String, val reply: Boolean = false, val text: String = "", val error: String = "")
data class ClipboardMessage(val packet: ClipboardPacket) : MeshMessage()

/** Wire-compatible with ClipboardProtocol.cs. Never stored in chat or replayed. */
object ClipboardProtocol {
    const val MAX_TEXT_BYTES = 1_048_576
    fun write(output: DataOutputStream, packet: ClipboardPacket) {
        val text = packet.text.toByteArray(Charsets.UTF_8)
        if (text.size > MAX_TEXT_BYTES) throw IOException("Clipboard text is larger than 1 MiB.")
        validate(packet)
        PairingProtocol.writeString(output, packet.id)
        output.writeByte(if (packet.reply) 1 else 0)
        output.writeInt(text.size); output.write(text)
        PairingProtocol.writeString(output, packet.error)
    }
    fun read(input: DataInputStream): ClipboardPacket {
        val id = PairingProtocol.readString(input)
        val reply = input.readUnsignedByte()
        if (reply > 1) throw IOException("Invalid clipboard reply flag.")
        val count = input.readInt()
        if (count !in 0..MAX_TEXT_BYTES) throw IOException("Clipboard text is larger than 1 MiB.")
        val text = ByteArray(count); input.readFully(text)
        return ClipboardPacket(id, reply == 1, String(text, Charsets.UTF_8), PairingProtocol.readString(input)).also(::validate)
    }
    private fun validate(packet: ClipboardPacket) {
        if (packet.id.isBlank() || (!packet.reply && (packet.text.isNotEmpty() || packet.error.isNotEmpty())) ||
            (packet.text.isNotEmpty() && packet.error.isNotEmpty())) throw IOException("Invalid clipboard packet.")
    }
}
