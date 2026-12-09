package dev.clicker.remote.xbox

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class XboxTest {
    @Test fun powerOnPacket() {
        val packet = Xbox.powerOnRequest("F4000123456789AB")
        val expected = byteArrayOf(0xDD.toByte(), 0x02, 0x00, 0x13, 0x00, 0x00, 0x00, 0x10) +
            "F4000123456789AB".toByteArray() + 0.toByte()
        assertArrayEquals(expected, packet)
    }

    @Test fun parsesDiscoveryReply() {
        val name = "XBOX".toByteArray()
        val uuid = "00000000-1111-2222-3333-444444444444".toByteArray()
        val reply = byteArrayOf(0xDD.toByte(), 0x01, 0x02, 0x86.toByte(), 0x00, 0x02, 0, 0, 0, 6, 0, 1) +
            byteArrayOf(0, name.size.toByte()) + name + 0.toByte() +
            byteArrayOf(0, uuid.size.toByte()) + uuid + 0.toByte() +
            "\u0000\u0002L0...CN=F4000123456789AB rest".toByteArray()
        assertEquals("XBOX" to "F4000123456789AB", Xbox.parseDiscovery(reply))
    }
}
