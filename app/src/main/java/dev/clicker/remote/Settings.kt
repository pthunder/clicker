package dev.clicker.remote

import android.content.Context
import android.content.SharedPreferences
import dev.clicker.remote.appletv.ClientIdentity
import dev.clicker.remote.appletv.CompanionCredentials
import kotlin.random.Random

enum class VolumeTarget(val label: String) {
    APPLE_TV("Apple TV (HDMI-CEC)"),
    LG_TV("LG TV"),
    SOUNDBAR_IR("Denon soundbar (IR, experimental)"),
    RECEIVER("Yamaha receiver"),
}

enum class Target { APPLE_TV, LG_TV }

enum class BackgroundMode(val label: String) { VIDEO("Intro video"), PHOTO("Photo"), NONE("None") }

/** App settings, stored in SharedPreferences. Credentials stay on the device. */
class Settings private constructor(private val prefs: SharedPreferences, private val fixedRoom: Room?) {
    constructor(context: Context) : this(context.getSharedPreferences("clicker", Context.MODE_PRIVATE), null)

    /** The same settings, always for [room] even after the remote switches to another one. */
    fun forRoom(room: Room) = Settings(prefs, room)

    /** The room being controlled. Device settings below belong to the current room. */
    var room: Room
        get() = fixedRoom ?: runCatching { Room.valueOf(prefs.getString("room", "")!!) }.getOrDefault(Room.DEN)
        set(v) = prefs.edit().putString("room", v.name).apply()

    /** The Den keeps the original (unprefixed) keys, so existing setups carry over. */
    private fun k(key: String) = if (room == Room.DEN) key else "lr_$key"

    // ---- Living Room

    var yamahaHost: String
        get() = prefs.getString("yamaha_host", "") ?: ""
        set(v) = prefs.edit().putString("yamaha_host", v.trim()).apply()

    var xboxHost: String
        get() = prefs.getString("xbox_host", "") ?: ""
        set(v) = prefs.edit().putString("xbox_host", v.trim()).apply()

    var xboxLiveId: String
        get() = prefs.getString("xbox_live_id", "") ?: ""
        set(v) = prefs.edit().putString("xbox_live_id", v.trim()).apply()

    /** Microsoft sign-in for opening Xbox apps through the cloud. Stays on the device. */
    var xboxRefreshToken: String?
        get() = prefs.getString("xbox_refresh_token", null)
        set(v) = prefs.edit().putString("xbox_refresh_token", v).apply()

    /** The console's id in Microsoft's device list (usually the same as its live id). */
    var xboxConsoleId: String
        get() = prefs.getString("xbox_console_id", "") ?: ""
        set(v) = prefs.edit().putString("xbox_console_id", v).apply()

    var activity: Activity
        get() = runCatching { Activity.valueOf(prefs.getString("activity", "")!!) }.getOrDefault(Activity.XBOX)
        set(v) = prefs.edit().putString("activity", v.name).apply()

    /** The receiver input for an activity, as a Yamaha Extended Control id such as "hdmi1". */
    fun activityInput(a: Activity): String = prefs.getString("input_${a.name}", null) ?: a.defaultInput
    fun hasActivityInput(a: Activity): Boolean = prefs.contains("input_${a.name}")
    fun setActivityInput(a: Activity, input: String) = prefs.edit().putString("input_${a.name}", input).apply()

    var atvHost: String
        get() = prefs.getString(k("atv_host"), "") ?: ""
        set(v) = prefs.edit().putString(k("atv_host"), v.trim()).apply()

    var atvPort: Int
        get() = prefs.getInt(k("atv_port"), 49153)
        set(v) = prefs.edit().putInt(k("atv_port"), v).apply()

    var atvName: String
        get() = prefs.getString(k("atv_name"), "") ?: ""
        set(v) = prefs.edit().putString(k("atv_name"), v).apply()

    var atvCredentials: CompanionCredentials?
        get() = CompanionCredentials.parse(prefs.getString(k("atv_credentials"), null))
        set(v) = prefs.edit().putString(k("atv_credentials"), v?.serialize()).apply()

    var lgHost: String
        get() = prefs.getString(k("lg_host"), "") ?: ""
        set(v) = prefs.edit().putString(k("lg_host"), v.trim()).apply()

    /** SHA-256 of the LG TV's certificate, pinned at first pairing. */
    var lgCertPin: String?
        get() = prefs.getString(k("lg_cert_pin"), null)
        set(v) = prefs.edit().putString(k("lg_cert_pin"), v).apply()

    var lgClientKey: String?
        get() = prefs.getString(k("lg_client_key"), null)
        set(v) = prefs.edit().putString(k("lg_client_key"), v).apply()

    var lgMac: String?
        get() = prefs.getString(k("lg_mac"), null)
        set(v) = prefs.edit().putString(k("lg_mac"), v).apply()

    var volumeTarget: VolumeTarget
        get() = runCatching { VolumeTarget.valueOf(prefs.getString(k("volume_target"), "")!!) }.getOrDefault(if (room == Room.DEN) VolumeTarget.APPLE_TV else VolumeTarget.RECEIVER)
        set(v) = prefs.edit().putString(k("volume_target"), v.name).apply()

    var target: Target
        get() = runCatching { Target.valueOf(prefs.getString(k("target"), "")!!) }.getOrDefault(Target.APPLE_TV)
        set(v) = prefs.edit().putString(k("target"), v.name).apply()

    /** The LG input the Apple TV is plugged into (webOS id such as "HDMI_1"); "" = don't switch. */
    var atvTvInput: String
        get() = prefs.getString(k("atv_tv_input"), null) ?: if (room == Room.DEN) "HDMI_1" else ""
        set(v) = prefs.edit().putString(k("atv_tv_input"), v).apply()

    var backgroundMode: BackgroundMode
        get() = runCatching { BackgroundMode.valueOf(prefs.getString("background", "")!!) }.getOrDefault(BackgroundMode.VIDEO)
        set(v) = prefs.edit().putString("background", v.name).apply()

    /** Stable identity this remote presents to the Apple TV. Generated on first use. */
    val identity: ClientIdentity
        get() {
            val rpId = prefs.getString("rp_id", null) ?: List(6) { "%02x".format(Random.nextInt(256)) }.joinToString("")
                .also { prefs.edit().putString("rp_id", it).apply() }
            val pubId = prefs.getString("pub_id", null)
                ?: (listOf(0x02) + List(5) { Random.nextInt(256) }).joinToString(":") { "%02X".format(it) }
                    .also { prefs.edit().putString("pub_id", it).apply() }
            return ClientIdentity(name = "Clicker", rpId = rpId, publicId = pubId)
        }
}
