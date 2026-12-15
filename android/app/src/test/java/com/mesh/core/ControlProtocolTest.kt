package com.mesh.core

import java.io.*
import org.junit.Assert.*
import org.junit.Test

class ControlProtocolTest {
    @Test fun `wire fixture matches Windows and commands never replay`() {
        val packet = ControlPacket(id = "q")
        val bytes = ByteArrayOutputStream()
        MeshMessage.write(DataOutputStream(bytes), ControlMessage(packet))
        // Tag, length, op/flag, id, text, arg, number, error, count. Same fixture in C#.
        val expected = "0C0000001F" + "0100" + "0000000171" + "00000000" +
            "00000000" + "0000000000000000" + "00000000" + "00000000"
        assertEquals(expected, bytes.toByteArray().joinToString("") { "%02X".format(it.toInt() and 255) })
        assertEquals(packet, (MeshMessage.read(DataInputStream(ByteArrayInputStream(bytes.toByteArray()))) as ControlMessage).packet)
        assertFalse(ControlMessage(packet).replayable)
    }

    @Test fun `reply Unicode lists signed values and unknown operations round trip`() {
        val packet = ControlPacket("request", 255, true, "Экран 👋", "window", -2,
            listOf(ControlItem("id", "Окно", "detail", -1)), "denied")
        assertEquals(packet, ControlProtocol.decode(ControlProtocol.encode(packet)))
    }

    @Test fun `invalid flags trailing bytes and truncation are rejected`() {
        val valid = ControlProtocol.encode(ControlPacket("q"))
        val badFlag = valid.copyOf().also { it[1] = 2 }
        for (bytes in listOf(badFlag, valid + byteArrayOf(0), valid.copyOf(valid.size - 1),
            valid.copyOf().also { it[2] = 127 }, valid.copyOf().also { it[it.lastIndex] = -1 })) {
            assertThrows(IOException::class.java) { ControlProtocol.decode(bytes) }
        }
        for (length in listOf(-1, ControlProtocol.MAX_PACKET_BYTES + 1)) {
            val out = ByteArrayOutputStream(); DataOutputStream(out).writeInt(length)
            assertThrows(IOException::class.java) { ControlProtocol.read(DataInputStream(ByteArrayInputStream(out.toByteArray()))) }
        }
    }

    @Test fun `outbound bounds fail before writing a partial message`() {
        val large = "x".repeat(ControlProtocol.MAX_STRING_BYTES)
        val packets = listOf(ControlPacket(text = large + "x"),
            ControlPacket(items = List(ControlProtocol.MAX_ITEMS + 1) { ControlItem("", "") }),
            ControlPacket(text = large, arg = large, items = listOf(ControlItem(large, large))))
        for (packet in packets) {
            val out = ByteArrayOutputStream()
            assertThrows(IOException::class.java) { MeshMessage.write(DataOutputStream(out), ControlMessage(packet)) }
            assertEquals(0, out.size())
        }
    }
}
