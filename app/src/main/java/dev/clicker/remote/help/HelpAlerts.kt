package dev.clicker.remote.help

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Help requests ("Water please") sent as Pushover emergency alerts: the phone keeps alerting
 * every 30 seconds, even on silent, until someone taps Acknowledge, and the remote then shows
 * who saw it and when.
 *
 * Not a medical alert system: it depends on Wi-Fi, the internet and Pushover.
 */
class HelpAlerts(
    context: Context,
    private val scope: CoroutineScope,
    private val defaultName: () -> String = { "" },
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("help", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    enum class Stage { SENDING, WAITING, SEEN, FAILED, CANCELLED, EXPIRED }

    data class Alert(
        /** The request button's text, with its urgent mark. */
        val request: String,
        val stage: Stage,
        val sentAt: Long = System.currentTimeMillis(),
        val seenAt: Long? = null,
        val seenOn: String? = null,
        val error: String? = null,
        /** True while sending has failed at least once and is being tried again. */
        val retrying: Boolean = false,
        /** Marks this alert on Pushover, so everything sent for it can be silenced at once. */
        val tag: String = "clicker-" + UUID.randomUUID().toString().take(12),
    ) {
        val text: String get() = label(request)
        val urgent: Boolean get() = isUrgent(request)
        val active: Boolean get() = stage == Stage.SENDING || stage == Stage.WAITING
    }

    /** A tapped request counting down to being sent. */
    data class Armed(val request: String, val secondsLeft: Int)

    private val _alerts = MutableStateFlow<List<Alert>>(emptyList())

    /** Every request still open or not yet dismissed. They're independent: a new one never stops another. */
    val alerts: StateFlow<List<Alert>> = _alerts

    private val _armed = MutableStateFlow<Armed?>(null)
    val armed: StateFlow<Armed?> = _armed
    private var countdown: Job? = null

    private fun change(tag: String, change: (Alert) -> Alert) =
        _alerts.update { list -> list.map { if (it.tag == tag) change(it) else it } }

    private fun stageOf(tag: String) = _alerts.value.firstOrNull { it.tag == tag }?.stage

    var appToken: String?
        get() = prefs.getString("token", null)
        set(v) = prefs.edit().putString("token", v?.trim()?.takeIf { it.isNotEmpty() }).apply()
    var userKey: String?
        get() = prefs.getString("user", null)
        set(v) = prefs.edit().putString("user", v?.trim()?.takeIf { it.isNotEmpty() }).apply()
    /** Who is asking, shown as the alert's title ("Sam"). */
    var sender: String
        get() = prefs.getString("sender", "") ?: ""
        set(v) = prefs.edit().putString("sender", v.trim()).apply()
    /** Who gets the alert, shown on the remote ("Alex saw it"). */
    var recipient: String
        get() = prefs.getString("recipient", "") ?: ""
        set(v) = prefs.edit().putString("recipient", v.trim()).apply()
    /** This remote's name, added to every alert so it's clear where it came from. Defaults to its room. */
    var remoteName: String
        get() = prefs.getString("remoteName", null)?.takeIf { it.isNotEmpty() } ?: defaultName()
        set(v) = prefs.edit().putString("remoteName", v.trim()).apply()
    /** The request buttons, one per line. A line starting with "!" is urgent (see [isUrgent]). */
    var requests: List<String>
        get() = prefs.getString("requests", null)?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() } ?: DEFAULT_REQUESTS
        set(v) = prefs.edit().putString("requests", v.joinToString("\n")).apply()

    val configured: Boolean get() = appToken != null && userKey != null

    /**
     * Settings can be dropped in as help.json in the app's folder (picked up at start, then
     * deleted): {"appToken": "...", "userKey": "...", "sender": "...", "recipient": "...",
     * "requests": ["Water", "Coffee"]}
     */
    fun importPending() = scope.launch(Dispatchers.IO) {
        val file = File(app.getExternalFilesDir(null) ?: return@launch, "help.json").takeIf { it.isFile } ?: return@launch
        runCatching {
            val o = JSONObject(file.readText())
            o.optString("appToken").takeIf { it.isNotEmpty() }?.let { appToken = it }
            o.optString("userKey").takeIf { it.isNotEmpty() }?.let { userKey = it }
            o.optString("sender").takeIf { it.isNotEmpty() }?.let { sender = it }
            o.optString("recipient").takeIf { it.isNotEmpty() }?.let { recipient = it }
            o.optString("remoteName").takeIf { it.isNotEmpty() }?.let { remoteName = it }
            o.optJSONArray("requests")?.let { a -> requests = (0 until a.length()).map { a.getString(it) } }
        }.onFailure { Log.w(TAG, "help.json: $it") }
        file.delete()
    }

    /**
     * Starts a short countdown, then sends. It runs here rather than on the Help page, so leaving
     * the page can't lose the request. Tapping a second request sends the first one right away.
     */
    fun arm(request: String) {
        val counting = _armed.value
        if (counting?.request == request) return
        countdown?.cancel()
        if (counting != null) send(counting.request)
        _armed.value = Armed(request, COUNTDOWN_SECONDS)
        countdown = scope.launch {
            for (s in COUNTDOWN_SECONDS downTo 1) {
                _armed.value = Armed(request, s)
                delay(1000)
            }
            _armed.value = null
            send(request)
        }
    }

    /** Cancels the countdown before anything was sent. */
    fun disarm() {
        countdown?.cancel()
        _armed.value = null
    }

    /** Sends a request, trying again for a while if the network isn't there (Wi-Fi may be waking up). */
    fun send(request: String) {
        val token = appToken
        val user = userKey
        if (token == null || user == null) {
            add(Alert(request, Stage.FAILED, error = "Help alerts aren't set up yet (Settings → Help alerts)"))
            return
        }
        val alert = Alert(request, Stage.SENDING)
        // The same request sent again takes over from its earlier self, once it has gone out.
        val earlier = _alerts.value.filter { it.active && it.text == alert.text }
        add(alert)
        scope.launch(Dispatchers.IO) {
            val receipt = awake { deliver(token, user, alert) } ?: return@launch
            earlier.forEach { silence(it.tag, token) }
            watchReceipt(token, receipt, alert.tag)
        }
    }

    private fun add(alert: Alert) = _alerts.update { afterAdding(it, alert) }

    /** Posts until it gets through, is cancelled, is refused, or [RETRY_FOR_MS] is up. Returns the receipt. */
    private suspend fun deliver(token: String, user: String, alert: Alert): String? {
        val started = SystemClock.elapsedRealtime()
        var attempt = 0
        while (stageOf(alert.tag) == Stage.SENDING) {
            try {
                val receipt = post(token, user, alert)
                change(alert.tag) { if (it.stage == Stage.SENDING) it.copy(stage = Stage.WAITING, retrying = false) else it }
                if (stageOf(alert.tag) == Stage.WAITING) return receipt
                break // cancelled while it was going out
            } catch (e: Refused) {
                change(alert.tag) { it.copy(stage = Stage.FAILED, error = "“${it.text}” was NOT sent: ${e.message?.substringBefore(", see")}") }
                return null
            } catch (e: Exception) {
                Log.w(TAG, "help alert attempt ${attempt + 1} failed: $e")
                if (SystemClock.elapsedRealtime() - started > RETRY_FOR_MS) {
                    change(alert.tag) { it.copy(stage = Stage.FAILED, error = "“${it.text}” was NOT sent. Is the remote on Wi-Fi?") }
                    return null
                }
                change(alert.tag) { it.copy(retrying = true) }
                delay(retryDelay(attempt++))
            }
        }
        silence(alert.tag, token)
        return null
    }

    /** Keeps the processor running while a request goes out, even if the screen turns off. */
    private suspend fun <T> awake(block: suspend () -> T): T {
        val lock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clicker:help")
        lock.acquire(RETRY_FOR_MS + 60_000)
        try { return block() } finally { if (lock.isHeld) lock.release() }
    }

    /** Stops the phone alerting (for example, when the request was sent by mistake). */
    fun cancel(alert: Alert) {
        // One still going out silences itself when it lands.
        change(alert.tag) { if (it.active) it.copy(stage = Stage.CANCELLED) else it }
        silence(alert.tag, appToken ?: return)
    }

    fun dismiss(alert: Alert) = _alerts.update { list -> list.filterNot { it.tag == alert.tag && !it.active } }

    /** Pushover said no (a wrong key, say), so trying again won't help. */
    private class Refused(message: String) : Exception(message)

    private fun post(token: String, user: String, alert: Alert): String {
        val from = sender.ifEmpty { "Clicker" }
        val body = FormBody.Builder()
            .add("token", token)
            .add("user", user)
            .add("title", if (alert.urgent) "URGENT from $from" else "$from needs something")
            .add("message", messageText(alert.text, remoteName))
            .add("priority", "2") // emergency: repeats until acknowledged
            .add("retry", "30") // Pushover's shortest repeat
            .add("expire", if (alert.urgent) "10800" else "3600")
            .add("sound", if (alert.urgent) "siren" else "persistent")
            .add("tags", alert.tag)
            .build()
        val request = Request.Builder().url("$API/messages.json").post(body).build()
        http.newCall(request).execute().use { response ->
            val json = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrDefault(JSONObject())
            val problem = json.optJSONArray("errors")?.optString(0) ?: "Pushover answered ${response.code}"
            if (response.code in 400..499) throw Refused(problem)
            if (!response.isSuccessful || json.optInt("status") != 1) throw IOException(problem)
            return json.getString("receipt")
        }
    }

    /** Checks every 10 seconds whether the alert was acknowledged, until it is, expires or is cancelled. */
    private suspend fun watchReceipt(token: String, receipt: String, tag: String) {
        while (true) {
            delay(10_000)
            if (stageOf(tag) != Stage.WAITING) return
            val status = runCatching {
                http.newCall(Request.Builder().url("$API/receipts/$receipt.json?token=$token").build()).execute().use {
                    JSONObject(it.body?.string() ?: "{}")
                }
            }.getOrNull() ?: continue
            if (status.optInt("acknowledged") == 1) {
                change(tag) {
                    if (it.stage != Stage.WAITING) it else it.copy(
                        stage = Stage.SEEN,
                        seenAt = status.optLong("acknowledged_at") * 1000,
                        seenOn = status.optString("acknowledged_by_device").takeIf { d -> d.isNotEmpty() },
                    )
                }
                // A retry can deliver the same request twice; seeing one is enough.
                silence(tag, token)
                return
            }
            if (status.optInt("expired") == 1) {
                change(tag) { if (it.stage == Stage.WAITING) it.copy(stage = Stage.EXPIRED) else it }
                return
            }
        }
    }

    /** Stops everything sent under [tag] from alerting. */
    private fun silence(tag: String, token: String) {
        scope.launch(Dispatchers.IO) {
            for (attempt in 0 until 5) {
                val done = runCatching {
                    val body = FormBody.Builder().add("token", token).build()
                    http.newCall(Request.Builder().url("$API/receipts/cancel_by_tag/$tag.json").post(body).build())
                        .execute().use { it.code < 500 }
                }.getOrDefault(false)
                if (done) return@launch
                delay(retryDelay(attempt))
            }
        }
    }

    companion object {
        private const val TAG = "Clicker"
        private const val API = "https://api.pushover.net/1"
        private const val COUNTDOWN_SECONDS = 3
        /** How long to keep trying to send before saying it failed. */
        private const val RETRY_FOR_MS = 2 * 60_000L

        /** Waits between tries: quick at first, then every 10 seconds. */
        internal fun retryDelay(attempt: Int): Long = listOf(1_000L, 2_000L, 4_000L).getOrElse(attempt) { 10_000L }

        internal fun messageText(text: String, remote: String): String {
            val name = remote.trim().removeSuffix(" remote").removeSuffix(" Remote")
            return if (name.isEmpty()) text else "$text (from the $name remote)"
        }

        /** Adds a request, newest first, clearing settled ones and any older copy of the same request. */
        internal fun afterAdding(list: List<Alert>, new: Alert): List<Alert> = listOf(new) +
            list.filter { it.text != new.text && it.stage != Stage.SEEN && it.stage != Stage.CANCELLED }

        val DEFAULT_REQUESTS = listOf("!Air machine", "Water please", "Coffee please", "Can you come here?")

        /** Urgent requests ("!Air machine") get their own sound and title and a red button. */
        fun isUrgent(request: String) = request.trimStart().startsWith("!")

        /** The request as shown and sent, without the urgent mark. */
        fun label(request: String) = request.trimStart().removePrefix("!").trim()
    }
}
