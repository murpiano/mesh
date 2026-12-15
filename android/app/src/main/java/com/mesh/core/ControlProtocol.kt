package com.mesh.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Wire values mirror ControlOp in ControlProtocol.cs. Unknown operations remain decodable. */
object ControlOp {
    const val INFO = 1
    const val LIST_APPS = 2
    const val LAUNCH_APP = 3
    const val LIST_WINDOWS = 4
    const val FOCUS_WINDOW = 5
    const val CLOSE_WINDOW = 6
    const val FIT_WINDOW = 7
    const val OPEN_PATH = 8
    const val OPEN_URL = 9
    const val START_DESKTOP = 10
    const val LIST_TERMINALS = 11
    const val START_TERMINAL = 12
    const val CLOSE_TERMINAL = 13
    const val REQUEST_SCREEN = 14
    const val GET_CLIPBOARD = 15
    const val SET_CLIPBOARD = 16
    const val PHONE_ACTION = 17
    const val DESKTOP_FRAME = 18
    const val POINTER_CLICK = 19
    const val TYPE_TEXT = 20
    const val POINTER_SCROLL = 21
}

data class ControlItem(val id: String, val title: String, val detail: String = "", val kind: Int = 0)
data class ControlPacket(
    val id: String = "", val op: Int = ControlOp.INFO, val reply: Boolean = false,
    val text: String = "", val arg: String = "", val number: Long = 0,
    val items: List<ControlItem> = emptyList(), val error: String = ""
)
data class ControlMessage(val packet: ControlPacket) : MeshMessage()

/** Codec only: decoding a command never authorizes or executes it. Do not advertise control
 * until permission checks, request handling and channel negotiation are implemented. */
object ControlProtocol {
    const val MAX_PACKET_BYTES = 1_048_576
    const val MAX_STRING_BYTES = 262_144
    const val MAX_ITEMS = 2000

    fun encode(packet: ControlPacket): ByteArray {
        if (packet.op !in 0..255 || packet.items.size > MAX_ITEMS) throw IOException("Invalid control packet.")
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        fun string(value: String) {
            val encoded = value.toByteArray(Charsets.UTF_8)
            if (encoded.size > MAX_STRING_BYTES || bytes.size().toLong() + 4 + encoded.size > MAX_PACKET_BYTES)
                throw IOException("Control packet or string too large.")
            out.writeInt(encoded.size); out.write(encoded)
        }
        out.writeByte(packet.op); out.writeByte(if (packet.reply) 1 else 0)
        string(packet.id); string(packet.text); string(packet.arg)
        out.writeLong(packet.number); string(packet.error)
        out.writeInt(packet.items.size)
        for (item in packet.items) {
            string(item.id); string(item.title); string(item.detail); out.writeInt(item.kind)
        }
        if (bytes.size() > MAX_PACKET_BYTES) throw IOException("Control packet too large.")
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): ControlPacket {
        if (bytes.size > MAX_PACKET_BYTES) throw IOException("Control packet too large.")
        val input = DataInputStream(ByteArrayInputStream(bytes))
        fun string(): String {
            val count = input.readInt()
            if (count !in 0..MAX_STRING_BYTES || count > input.available())
                throw IOException("Invalid control string length.")
            val value = ByteArray(count); input.readFully(value)
            return String(value, Charsets.UTF_8)
        }
        val op = input.readUnsignedByte()
        val reply = input.readUnsignedByte()
        if (reply > 1) throw IOException("Invalid control reply flag.")
        val id = string(); val text = string(); val arg = string()
        val number = input.readLong(); val error = string()
        val count = input.readInt()
        if (count !in 0..MAX_ITEMS) throw IOException("Invalid control list length.")
        val items = List(count) { ControlItem(string(), string(), string(), input.readInt()) }
        if (input.available() != 0) throw IOException("Trailing control data.")
        return ControlPacket(id, op, reply == 1, text, arg, number, items, error)
    }

    fun read(input: DataInputStream): ControlPacket {
        val length = input.readInt()
        if (length !in 0..MAX_PACKET_BYTES) throw IOException("Invalid control packet length.")
        val bytes = ByteArray(length); input.readFully(bytes)
        return decode(bytes)
    }
}
