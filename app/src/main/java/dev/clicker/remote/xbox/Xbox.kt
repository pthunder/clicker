package dev.clicker.remote.xbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Xbox One / Series consoles on the local network (the SmartGlass discovery protocol, UDP 5050).
 * Finding a console gives its live id, which is all that's needed to turn it on from sleep.
 * Everything else is sent by IR.
 */
object Xbox {
    data class Found(val host: String, val name: String, val liveId: String)

    private const val PORT = 5050

    /** Broadcasts a discovery request and lists the consoles that answer. */
    suspend fun discover(timeoutMs: Int = 2500): List<Found> = withContext(Dispatchers.IO) {
        val found = mutableMapOf<String, Found>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 300
            val request = discoveryRequest()
            socket.send(DatagramPacket(request, request.size, InetAddress.getByName("255.255.255.255"), PORT))
            val end = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < end) {
                val packet = DatagramPacket(buf, buf.size)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                parseDiscovery(buf.copyOf(packet.length))?.let { (name, liveId) ->
                    val host = packet.address.hostAddress ?: return@let
                    found[host] = Found(host, name, liveId)
                }
            }
        }
        found.values.toList()
    }

    /** Wakes a console in Sleep mode. Sent several times, as UDP can drop packets. */
    suspend fun powerOn(host: String, liveId: String) = withContext(Dispatchers.IO) {
        val packet = powerOnRequest(liveId)
        DatagramSocket().use { socket ->
            socket.broadcast = true
            repeat(5) {
                socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(host), PORT))
                socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName("255.255.255.255"), PORT))
                delay(100)
            }
        }
    }

    // Packet layouts follow OpenXbox's xbox-smartglass-core (MIT), reimplemented.

    internal fun discoveryRequest(): ByteArray =
        byteArrayOf(0xDD.toByte(), 0x00, 0x00, 0x0A, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x02)

    internal fun powerOnRequest(liveId: String): ByteArray {
        val id = liveId.toByteArray(Charsets.US_ASCII)
        val payload = byteArrayOf((id.size shr 8).toByte(), id.size.toByte()) + id + 0.toByte()
        return byteArrayOf(0xDD.toByte(), 0x02, (payload.size shr 8).toByte(), payload.size.toByte(), 0x00, 0x00) + payload
    }

    /** Discovery response: header(6), flags u32, client type u16, then length-prefixed name and uuid, then the certificate. */
    internal fun parseDiscovery(data: ByteArray): Pair<String, String>? {
        if (data.size < 16 || data[0] != 0xDD.toByte() || data[1] != 0x01.toByte()) return null
        var i = 12
        fun str(): String {
            val len = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            val s = String(data, i + 2, len, Charsets.UTF_8)
            i += 2 + len + 1
            return s
        }
        return runCatching {
            val name = str()
            str() // uuid
            // The live id is the certificate's subject common name, e.g. F4000123456789AB.
            val liveId = Regex("F[0-9A-F]{15}").find(String(data, i, data.size - i, Charsets.ISO_8859_1))?.value ?: return null
            name to liveId
        }.getOrNull()
    }
}
