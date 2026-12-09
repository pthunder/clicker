package dev.clicker.remote.yamaha

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Yamaha receivers (MusicCast models such as the TSR-7850 / RX-V6A) over Yamaha Extended
 * Control: plain HTTP GETs on the receiver's address that return JSON.
 */
class YamahaClient(private val host: String) {
    data class Status(
        val on: Boolean,
        val input: String,
        val muted: Boolean,
        /** Raw volume step and the receiver's maximum step. */
        val volume: Int,
        val maxVolume: Int,
        /** The volume as the receiver's display shows it, e.g. "-32.5 dB". */
        val display: String?,
    ) {
        val level: Float get() = if (maxVolume > 0) volume.toFloat() / maxVolume else 0f
    }

    data class Input(val id: String, val name: String)

    suspend fun status(): Status = call("main/getStatus").let { j ->
        val actual = j.optJSONObject("actual_volume")
        val display = actual?.let {
            val v = it.optDouble("value")
            if (it.optString("unit") == "dB") "%.1f dB".format(v) else "%.0f".format(v)
        }
        Status(
            on = j.optString("power") == "on",
            input = j.optString("input"),
            muted = j.optBoolean("mute"),
            volume = j.optInt("volume"),
            maxVolume = j.optInt("max_volume", 161),
            display = display,
        )
    }

    suspend fun power(on: Boolean) { call("main/setPower?power=${if (on) "on" else "standby"}") }
    suspend fun input(id: String) { call("main/setInput?input=$id&mode=autoplay_disabled") }
    suspend fun volumeStep(direction: Int) { call("main/setVolume?volume=${if (direction > 0) "up" else "down"}&step=1") }
    suspend fun mute(muted: Boolean) { call("main/setMute?enable=$muted") }

    /** The main zone's inputs, with any names given to them on the receiver. */
    suspend fun inputs(): List<Input> {
        val features = call("system/getFeatures")
        val zone = features.optJSONArray("zone")?.let { z -> (0 until z.length()).map { z.getJSONObject(it) } }
            ?.firstOrNull { it.optString("id") == "main" }
        val ids = zone?.optJSONArray("input_list")?.let { l -> (0 until l.length()).map { l.getString(it) } }.orEmpty()
        val names = runCatching {
            val list = call("system/getNameText?id=").optJSONArray("input_list")
            (0 until (list?.length() ?: 0)).associate { list!!.getJSONObject(it).let { o -> o.getString("id") to o.getString("text") } }
        }.getOrDefault(emptyMap())
        return ids.map { Input(it, names[it] ?: it.replaceFirstChar(Char::uppercase)) }
    }

    suspend fun modelName(): String = call("system/getDeviceInfo").optString("model_name")

    /**
     * One GET over a plain socket. The receiver only speaks HTTP, and Android's cleartext policy
     * (which keeps the rest of the app on HTTPS) applies to HTTP libraries, not to sockets.
     */
    private suspend fun call(path: String): JSONObject = withContext(Dispatchers.IO) {
        val body = java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, 80), 1500)
            socket.soTimeout = 3000
            val request = "GET /YamahaExtendedControl/v1/$path HTTP/1.0\r\nHost: $host\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply { write(request.toByteArray()); flush() }
            val response = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val status = response.substringBefore("\r\n").split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            if (status != 200) throw YamahaException("The receiver answered $status")
            response.substringAfter("\r\n\r\n")
        }
        val json = JSONObject(body)
        val code = json.optInt("response_code", 0)
        if (code != 0) throw YamahaException("The receiver refused that (code $code)")
        json
    }

    companion object {
        /** Asks every host on the network (SSDP) and keeps the ones that answer as Yamaha receivers. */
        suspend fun discover(timeoutMs: Int = 3000): List<Pair<String, String>> = withContext(Dispatchers.IO) {
            val hosts = mutableSetOf<String>()
            java.net.DatagramSocket().use { socket ->
                socket.soTimeout = 300
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray()
                socket.send(java.net.DatagramPacket(msg, msg.size, java.net.InetAddress.getByName("239.255.255.250"), 1900))
                val end = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < end) {
                    val packet = java.net.DatagramPacket(buf, buf.size)
                    try { socket.receive(packet) } catch (_: java.net.SocketTimeoutException) { continue }
                    packet.address.hostAddress?.let { hosts += it }
                }
            }
            hosts.mapNotNull { host -> runCatching { host to YamahaClient(host).modelName() }.getOrNull()?.takeIf { it.second.isNotEmpty() } }
        }
    }
}

class YamahaException(message: String) : Exception(message)
