package dev.clicker.remote.xbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Opens apps and games on an Xbox through Microsoft's cloud ("Remote features" on the console),
 * the same service the Xbox phone app uses. Signing in uses a device code: the remote shows a
 * short code, and the person enters it at microsoft.com/link on a phone, so no password is ever
 * typed on the remote. Only the refresh token is kept (via [saveRefreshToken]).
 *
 * Flow: Microsoft account token -> Xbox user token -> XSTS token -> "XBL3.0" requests.
 */
class XboxCloud(
    private val clientId: String,
    private val loadRefreshToken: () -> String?,
    private val saveRefreshToken: (String?) -> Unit,
) {
    data class DeviceCode(val userCode: String, val url: String, val deviceCode: String, val intervalSec: Int, val expiresAt: Long)
    data class Console(val id: String, val name: String, val powerState: String, val type: String)
    data class Recent(val name: String, val imageUrl: String?)
    /** An installed app or game. Built-in apps may have only an [aumid] and no store id. */
    data class App(val productId: String, val name: String, val aumid: String = "")

    val configured: Boolean get() = clientId.isNotEmpty()
    val signedIn: Boolean get() = loadRefreshToken() != null

    private val lock = Mutex()
    private var auth: String? = null
    private var authExpires: Instant = Instant.EPOCH
    private var xuid: String? = null

    // ---- Sign-in -------------------------------------------------------------------------------

    suspend fun startSignIn(): DeviceCode {
        val j = post(
            "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode",
            FormBody.Builder().add("client_id", clientId).add("scope", SCOPE).build(),
        )
        return DeviceCode(
            userCode = j.getString("user_code"),
            url = j.optString("verification_uri", "https://www.microsoft.com/link"),
            deviceCode = j.getString("device_code"),
            intervalSec = j.optInt("interval", 5),
            expiresAt = System.currentTimeMillis() + j.optLong("expires_in", 900) * 1000,
        )
    }

    /** Waits until the code has been entered (or expires). */
    suspend fun finishSignIn(code: DeviceCode) {
        while (System.currentTimeMillis() < code.expiresAt) {
            delay(code.intervalSec * 1000L)
            val form = FormBody.Builder()
                .add("client_id", clientId)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("device_code", code.deviceCode)
                .build()
            val j = post(TOKEN_URL, form, allowError = true)
            when (j.optString("error")) {
                "" -> {
                    saveRefreshToken(j.getString("refresh_token"))
                    lock.withLock { exchange(j.getString("access_token")) }
                    return
                }
                "authorization_pending" -> continue
                "slow_down" -> delay(5000)
                "authorization_declined" -> throw XboxCloudException("Sign-in was declined")
                else -> throw XboxCloudException(j.optString("error_description", "Sign-in failed").substringBefore("\r\n"))
            }
        }
        throw XboxCloudException("The code expired. Try again.")
    }

    fun signOut() {
        saveRefreshToken(null)
        auth = null
    }

    // ---- Console -------------------------------------------------------------------------------

    suspend fun consoles(): List<Console> {
        val list = get("https://xccs.xboxlive.com/lists/devices?queryCurrentDevice=false&includeStorageDevices=true")
            .optJSONArray("result") ?: JSONArray()
        return (0 until list.length()).map { list.getJSONObject(it) }
            .map { Console(it.getString("id"), it.optString("name"), it.optString("powerState"), it.optString("consoleType")) }
    }

    suspend fun installedApps(consoleId: String): List<App> {
        val list = get("https://xccs.xboxlive.com/lists/installedApps?deviceId=$consoleId").optJSONArray("result") ?: JSONArray()
        return (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.optString("oneStoreProductId").isNotEmpty() || it.optString("aumid").isNotEmpty() }
            .map { App(it.optString("oneStoreProductId"), it.optString("name"), it.optString("aumid")) }
    }

    suspend fun launch(consoleId: String, app: App) =
        if (app.productId.isNotEmpty()) {
            command(consoleId, "Shell", "ActivateApplicationWithOneStoreProductId", JSONObject().put("oneStoreProductId", app.productId))
        } else {
            command(consoleId, "Shell", "ActivateApplicationWithAumid", JSONObject().put("Aumid", app.aumid))
        }

    suspend fun wake(consoleId: String) = command(consoleId, "Power", "WakeUp", null)
    suspend fun turnOff(consoleId: String) = command(consoleId, "Power", "TurnOff", null)

    /** A controller button: Up, Down, Left, Right, A, B, X, Y, Nexus (the Xbox button), View, Menu. */
    suspend fun press(consoleId: String, key: String) =
        command(consoleId, "Shell", "InjectKey", JSONObject().put("keyType", key))

    /** Playback in the app on screen: Play, Pause, Next, Previous, Stop, Rewind, FastForward. */
    suspend fun media(consoleId: String, action: String) = command(consoleId, "Media", action, null)

    /** The name of the game or app in front on this account's console, if it's on. */
    suspend fun nowPlaying(): String? {
        val devices = get("https://userpresence.xboxlive.com/users/me?level=all", contract = 3).optJSONArray("devices") ?: return null
        for (d in 0 until devices.length()) {
            val titles = devices.getJSONObject(d).optJSONArray("titles") ?: continue
            val all = (0 until titles.length()).map { titles.getJSONObject(it) }
            val front = all.firstOrNull { it.optString("placement") == "Full" && it.optString("name") != "Home" }
                ?: all.firstOrNull { it.optString("placement") == "Full" }
            front?.optString("name")?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    /** Games played most recently on Xbox consoles, newest first. */
    suspend fun recentGames(limit: Int = 6): List<Recent> {
        val xuid = this.xuid ?: run { authorization(); this.xuid } ?: return emptyList()
        val titles = get("https://titlehub.xboxlive.com/users/xuid($xuid)/titles/titlehistory/decoration/detail", contract = 2)
            .optJSONArray("titles") ?: return emptyList()
        return (0 until titles.length()).map { titles.getJSONObject(it) }
            .filter { t ->
                t.optString("type") == "Game" &&
                    t.optJSONArray("devices")?.let { d -> (0 until d.length()).any { d.getString(it).startsWith("Xbox") } } == true
            }
            .take(limit)
            .map { Recent(it.getString("name"), it.optString("displayImage").takeIf(String::isNotEmpty)) }
    }

    private suspend fun command(consoleId: String, type: String, command: String, parameter: JSONObject?) {
        val body = JSONObject()
            .put("destination", "Xbox")
            .put("type", type)
            .put("command", command)
            .put("sessionId", UUID.randomUUID().toString())
            .put("sourceId", "com.microsoft.smartglass")
            .put("parameters", JSONArray().apply { parameter?.let { put(it) } ?: put(JSONObject()) })
            .put("linkedXboxId", consoleId)
        val j = send(Request.Builder().url("https://xccs.xboxlive.com/commands").post(body.toString().toRequestBody(JSON)))
        val status = j.optJSONObject("result")?.optString("errorCode") ?: j.optJSONObject("status")?.optString("errorCode")
        if (!status.isNullOrEmpty() && status != "OK") throw XboxCloudException("The Xbox said: $status")
    }

    // ---- Tokens --------------------------------------------------------------------------------

    private suspend fun authorization(): String = lock.withLock {
        auth?.takeIf { Instant.now().isBefore(authExpires.minusSeconds(120)) }?.let { return it }
        val refresh = loadRefreshToken() ?: throw XboxCloudException("Sign in to Xbox in Settings first")
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .add("scope", SCOPE)
            .build()
        val j = post(TOKEN_URL, form, allowError = true)
        if (j.has("error")) {
            if (j.optString("error") == "invalid_grant") saveRefreshToken(null)
            throw XboxCloudException("Xbox sign-in expired. Sign in again in Settings.")
        }
        j.optString("refresh_token").takeIf { it.isNotEmpty() }?.let(saveRefreshToken)
        exchange(j.getString("access_token"))
    }

    /** Microsoft account token -> Xbox user token -> XSTS; returns the request header. */
    private suspend fun exchange(accessToken: String): String {
        val user = postJson(
            "https://user.auth.xboxlive.com/user/authenticate",
            JSONObject()
                .put("RelyingParty", "http://auth.xboxlive.com")
                .put("TokenType", "JWT")
                .put("Properties", JSONObject().put("AuthMethod", "RPS").put("SiteName", "user.auth.xboxlive.com").put("RpsTicket", "d=$accessToken")),
        )
        val xsts = postJson(
            "https://xsts.auth.xboxlive.com/xsts/authorize",
            JSONObject()
                .put("RelyingParty", "http://xboxlive.com")
                .put("TokenType", "JWT")
                .put("Properties", JSONObject().put("SandboxId", "RETAIL").put("UserTokens", JSONArray().put(user.getString("Token")))),
        )
        val claims = xsts.getJSONObject("DisplayClaims").getJSONArray("xui").getJSONObject(0)
        val uhs = claims.getString("uhs")
        xuid = claims.optString("xid").takeIf { it.isNotEmpty() }
        val header = "XBL3.0 x=$uhs;${xsts.getString("Token")}"
        auth = header
        authExpires = runCatching { Instant.parse(xsts.getString("NotAfter").replace(Regex("\\.\\d+Z$"), "Z")) }
            .getOrDefault(Instant.now().plusSeconds(3600))
        return header
    }

    // ---- HTTP ----------------------------------------------------------------------------------

    private suspend fun get(url: String, contract: Int = 4) = send(Request.Builder().url(url).get(), contract)

    private suspend fun send(builder: Request.Builder, contract: Int = 4): JSONObject {
        val request = builder
            .header("Authorization", authorization())
            .header("x-xbl-contract-version", contract.toString())
            .header("skillplatform", "RemoteManagement")
            .header("Accept-Language", "en-US")
            .build()
        return execute(request, allowError = false)
    }

    private suspend fun postJson(url: String, body: JSONObject) = execute(
        Request.Builder().url(url).header("x-xbl-contract-version", "1").header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON)).build(),
        allowError = false,
    )

    private suspend fun post(url: String, form: FormBody, allowError: Boolean = false) =
        execute(Request.Builder().url(url).post(form).build(), allowError)

    private suspend fun execute(request: Request, allowError: Boolean): JSONObject = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful && !allowError) {
                throw XboxCloudException(
                    when (response.code) {
                        401, 403 -> "Xbox refused the sign-in (${response.code})"
                        404 -> "The Xbox isn't reachable through Microsoft. Is Remote features on?"
                        else -> "Xbox service error ${response.code}"
                    },
                )
            }
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    companion object {
        private const val SCOPE = "XboxLive.signin offline_access"
        private const val TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
        private val JSON = "application/json".toMediaType()
        private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    }
}

class XboxCloudException(message: String) : Exception(message)
