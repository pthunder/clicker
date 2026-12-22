package dev.clicker.remote

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.clicker.remote.appletv.AppleTvClient
import dev.clicker.remote.appletv.AppleTvException
import dev.clicker.remote.appletv.CompanionDiscovery
import dev.clicker.remote.appletv.HidCommand
import dev.clicker.remote.ir.IrBlaster
import dev.clicker.remote.ir.IrCodes
import dev.clicker.remote.ir.IrSignal
import dev.clicker.remote.lgtv.WebOsClient
import dev.clicker.remote.lgtv.WebOsDiscovery
import dev.clicker.remote.help.HelpAlerts
import dev.clicker.remote.shows.AppleTvLinks
import dev.clicker.remote.shows.Show
import dev.clicker.remote.shows.ShowStore
import dev.clicker.remote.shows.StreamingApps
import dev.clicker.remote.xbox.Xbox
import dev.clicker.remote.xbox.XboxCloud
import dev.clicker.remote.yamaha.YamahaClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

enum class LinkState { NOT_SET_UP, OFFLINE, CONNECTING, CONNECTED }

/**
 * A shortcut tile. [match] is matched against installed app names on the device, unless
 * [atvBundle] names the exact Apple TV app. [storeBundle] is the App Store id used for artwork
 * when it differs from the tvOS one.
 */
data class AppShortcut(
    val label: String,
    val match: String,
    val atvBundle: String? = null,
    val storeBundle: String? = null,
)

val DEFAULT_SHORTCUTS = listOf(
    AppShortcut("Apple TV", "Apple TV", atvBundle = "com.apple.TVWatchList", storeBundle = "com.apple.tv"),
    AppShortcut("Netflix", "Netflix"),
    AppShortcut("Prime Video", "Prime Video"),
    AppShortcut("YouTube", "YouTube"),
    AppShortcut("Hulu", "Hulu"),
    AppShortcut("Peacock", "Peacock"),
    AppShortcut("Paramount+", "Paramount"),
    AppShortcut("HBO Max", "Max"),
    AppShortcut("Disney+", "Disney"),
)

/**
 * Tiles for the Living Room's Xbox activity: the same streaming apps, then Game Pass and games,
 * matched by name against what's installed on the console.
 */
val XBOX_SHORTCUTS = DEFAULT_SHORTCUTS.map { it.copy(atvBundle = null) } + listOf(
    AppShortcut("Game Pass", "Game Pass"),
    AppShortcut("GTA VI", "Grand Theft Auto VI"),
    AppShortcut("Destiny 2", "Destiny 2"),
)

data class UiState(
    val room: Room = Room.DEN,
    /** The Living Room's current activity. */
    val activity: Activity = Activity.XBOX,
    val target: Target = Target.APPLE_TV,
    val volumeTarget: VolumeTarget = VolumeTarget.APPLE_TV,
    val atv: LinkState = LinkState.NOT_SET_UP,
    val lg: LinkState = LinkState.NOT_SET_UP,
    /** Whether the room's TV is on, as the TV itself last reported. */
    val tvOn: Boolean = false,
    val message: String? = null,
    val awaitingAtvPin: Boolean = false,
    val busy: Boolean = false,
    val atvFound: List<CompanionDiscovery.Found> = emptyList(),
    val lgFound: List<WebOsDiscovery.Found> = emptyList(),
    val irAvailable: Boolean = false,
    val background: BackgroundMode = BackgroundMode.VIDEO,
    /** Shortcut label to cached icon file path. */
    val artwork: Map<String, String> = emptyMap(),
    /** When the Apple TV will give up waiting for the pairing code (epoch ms). */
    val pairingDeadline: Long? = null,
    /** Last button press (epoch ms): lights the "pressed" indicator. */
    val pressedAt: Long = 0,
    /** Last command a device confirmed (epoch ms): lights the "sent" indicator. */
    val sentAt: Long = 0,
    val receiver: LinkState = LinkState.NOT_SET_UP,
    /** The receiver's power, input and volume, read every few seconds while the app is open. */
    val receiverStatus: YamahaClient.Status? = null,
    /** When the volume last changed from this remote (epoch ms): shows the big volume readout. */
    val volumeShownAt: Long = 0,
    val receiverInputs: List<YamahaClient.Input> = emptyList(),
    val yamahaFound: List<Pair<String, String>> = emptyList(),
    val xboxFound: List<Xbox.Found> = emptyList(),
    /** While signing in to Xbox: the code to enter at microsoft.com/link. */
    val xboxCode: XboxCloud.DeviceCode? = null,
    val xboxSignedIn: Boolean = false,
    /** What's on the Xbox right now, e.g. "Destiny 2". */
    val xboxNowPlaying: String? = null,
    /** Recently played Xbox games not already pinned, as extra tiles. */
    val xboxRecent: List<AppShortcut> = emptyList(),
)

enum class Key { UP, DOWN, LEFT, RIGHT, OK, BACK, HOME, PLAY_PAUSE, MENU, FAST_FORWARD, REWIND }

/**
 * Everything the screen can do. Commands run one at a time, in order, off the main thread.
 * Each device is connected on first use and reconnected after a dropped connection.
 */
class RemoteController(app: Application) : AndroidViewModel(app) {
    val settings = Settings(app)
    private val ir = IrBlaster(app)
    private val discovery = CompanionDiscovery(app)
    private val registration = app.assets.open("webos_registration.json").bufferedReader().readText()

    /**
     * One room's connections and its own settings. Work carries the room it was started for in
     * its coroutine context (see [here]), so switching rooms halfway can't point it at the other
     * room's devices or save one TV's pairing under the other.
     */
    private class RoomLink(val room: Room, val settings: Settings) : AbstractCoroutineContextElement(RoomLink) {
        companion object Element : CoroutineContext.Key<RoomLink>

        @Volatile var atv: AppleTvClient? = null
        @Volatile var lg: WebOsClient? = null
        @Volatile var atvApps: Map<String, String> = emptyMap()
        @Volatile var lgApps: List<WebOsClient.App> = emptyList()

        /** Held while connecting, so a button waits for a connection being made instead of racing it. */
        val atvLock = Mutex()
        val lgLock = Mutex()

        /** Set once the remote has moved to another room: no new connections. */
        @Volatile var closed = false

        /** The last power command from this remote, and when. */
        @Volatile var lastPowerOn: Boolean? = null
        @Volatile var lastPowerAt = 0L
        /** What the TV last said about being on, and when it was asked. */
        @Volatile var tvOn: Boolean? = null
        @Volatile var tvCheckedAt = 0L
    }

    @Volatile private var link = RoomLink(settings.room, settings.forRoom(settings.room))

    /** The room this work belongs to. */
    private suspend fun here(): RoomLink = coroutineContext[RoomLink] ?: link

    /** Updates the screen, unless the remote has moved to another room meanwhile. */
    private fun show(l: RoomLink, change: (UiState) -> UiState) { if (l === link) _state.update(change) }

    private val artwork = Artwork(app)

    /** The household's followed shows. */
    val shows = ShowStore(app, viewModelScope)

    /** Help requests sent to a phone (Pushover). */
    val help = HelpAlerts(app, viewModelScope) { settings.room.label }

    private val _state = MutableStateFlow(
        UiState(
            room = settings.room,
            activity = settings.activity,
            receiver = if (settings.yamahaHost.isNotEmpty()) LinkState.OFFLINE else LinkState.NOT_SET_UP,
            xboxSignedIn = settings.xboxRefreshToken != null,
            target = settings.target,
            volumeTarget = settings.volumeTarget,
            atv = if (settings.atvCredentials != null && settings.atvHost.isNotEmpty()) LinkState.OFFLINE else LinkState.NOT_SET_UP,
            lg = if (settings.lgHost.isNotEmpty()) LinkState.OFFLINE else LinkState.NOT_SET_UP,
            irAvailable = ir.available,
            background = settings.backgroundMode,
            artwork = (DEFAULT_SHORTCUTS + XBOX_SHORTCUTS).distinctBy { it.label }
                .mapNotNull { s -> Artwork(app).cached(s.label)?.let { s.label to it.path } }.toMap(),
        ),
    )
    val state: StateFlow<UiState> = _state

    /** A queued action. [signal] marks a button press, which drives the on-screen lights. */
    private class Queued(
        val name: String,
        val signal: Boolean,
        val link: RoomLink,
        /** Skipped if it has waited longer than this: late button presses do more harm than good. */
        val staleAfterMs: Long = Long.MAX_VALUE,
        val action: suspend () -> Unit,
    ) {
        val at: Long = SystemClock.elapsedRealtime()
        val stale: Boolean get() = SystemClock.elapsedRealtime() - at > staleAfterMs
    }

    private val queue = Channel<Queued>(capacity = 16)

    /** Keys pressed while the screen is off. */
    private val mediaKeys: MediaKeys

    init {
        viewModelScope.launch(Dispatchers.IO) {
            for (job in queue) {
                try {
                    if (job.stale) { Log.w(TAG, "skip ${job.name}: waited too long"); continue }
                    Log.w(TAG, "run ${job.name}")
                    withContext(job.link) { job.action() }
                    if (job.signal) _state.update { it.copy(sentAt = System.currentTimeMillis()) }
                } catch (e: Exception) {
                    Log.w(TAG, "${job.name} failed", e)
                    say(e.message ?: "${job.name} failed")
                }
            }
        }
        mediaKeys = MediaKeys(app, onPlayPause = { key(Key.PLAY_PAUSE) }, onVolume = ::volumeNudge)
        // The activity calls reconnect() as soon as it starts, so the first button press is quick.
        shows.importPending()
        help.importPending()
        shows.startAutoRefresh()
        watchDevices()
    }

    private var reconnecting: Job? = null

    /** The first look at the receiver after waking: another remote may have changed the activity. */
    @Volatile private var firstLook: Job? = null

    private suspend fun awaitFirstLook() { withTimeoutOrNull(1000) { firstLook?.join() } }

    /**
     * Connects any configured device that isn't connected. Called whenever the remote wakes up.
     * Runs beside the command queue, so a device that's off can't hold up buttons for another.
     */
    fun reconnect() {
        shows.importPending() // retries a list that couldn't be fully imported while offline
        shows.refreshIfStale()
        val l = link
        if (l.room == Room.LIVING_ROOM) firstLook = viewModelScope.launch(Dispatchers.IO + l) { refreshReceiver(show = false) }
        reconnecting?.cancel()
        reconnecting = viewModelScope.launch(Dispatchers.IO + l) {
            launch {
                if (l.settings.atvCredentials != null && l.settings.atvHost.isNotEmpty() && !_state.value.awaitingAtvPin) {
                    runCatching { appleTv() }.onFailure { Log.w(TAG, "Apple TV: $it") }
                }
            }
            // Only a TV that's already paired: connecting to a new one puts a prompt on its screen.
            launch { if (l.settings.lgClientKey != null) checkTv() }
            if (l.room == Room.LIVING_ROOM) {
                firstLook?.join()
                if (_state.value.activity == Activity.XBOX) refreshXbox()
            }
        }
    }

    private fun newAppleTv(l: RoomLink, port: Int) = AppleTvClient(l.settings.atvHost, port, settings.identity).apply {
        onDisconnected = { show(l) { if (it.atv == LinkState.CONNECTED) it.copy(atv = LinkState.OFFLINE) else it } }
    }

    private fun newLgTv(l: RoomLink) = WebOsClient(l.settings.lgHost, registration, l.settings.lgCertPin).apply {
        onDisconnected = { show(l) { if (it.lg == LinkState.CONNECTED) it.copy(lg = LinkState.OFFLINE) else it } }
    }

    /** Queues a button action; the "pressed" light comes on now, "sent" when it completes. */
    private fun run(name: String, staleAfterMs: Long = Long.MAX_VALUE, action: suspend () -> Unit) =
        enqueue(Queued(name, true, link, staleAfterMs, action))

    /** Queues background work (connecting, setup) that shouldn't flash the lights. */
    private fun background(name: String, action: suspend () -> Unit) { enqueue(Queued(name, false, link, action = action)) }

    private fun enqueue(job: Queued): Boolean {
        if (job.signal) _state.update { it.copy(pressedAt = System.currentTimeMillis()) }
        val queued = queue.trySend(job).isSuccess
        if (!queued) say("Busy, try again")
        return queued
    }

    private fun say(text: String?) = _state.update { it.copy(message = text) }
    fun clearMessage() = say(null)

    // ---- Rooms ---------------------------------------------------------------------------------

    /** Switches which room the remote drives: drops the old room's connections and connects the new one's. */
    fun setRoom(room: Room) {
        if (room == settings.room) return
        releaseVolume() // while the volume keys still belong to the old room
        val old = link
        settings.room = room
        link = RoomLink(room, settings.forRoom(room))
        // The old room's connections close once commands already queued for it have run.
        viewModelScope.launch {
            queue.send(Queued("leave ${old.room.label}", false, old) {
                old.closed = true
                viewModelScope.launch(Dispatchers.IO) {
                    old.atvLock.withLock { old.atv?.close(); old.atv = null }
                    old.lgLock.withLock { old.lg?.close(); old.lg = null }
                }
            })
        }
        _state.update {
            it.copy(
                room = room,
                target = settings.target,
                volumeTarget = settings.volumeTarget,
                atv = if (settings.atvCredentials != null && settings.atvHost.isNotEmpty()) LinkState.OFFLINE else LinkState.NOT_SET_UP,
                lg = if (settings.lgHost.isNotEmpty()) LinkState.OFFLINE else LinkState.NOT_SET_UP,
                tvOn = false,
                atvFound = emptyList(),
                lgFound = emptyList(),
                awaitingAtvPin = false,
                pairingDeadline = null,
                message = "Now controlling the ${room.label}",
            )
        }
        reconnect()
    }

    private val livingRoom get() = settings.room == Room.LIVING_ROOM

    /** Activity changes this remote is making (or about to): the receiver's input isn't followed meanwhile. */
    private val startsPending = AtomicInteger(0)
    /** Counts finished changes, so a status read before one can't undo it. */
    private val startsDone = AtomicInteger(0)

    /** Picks a Living Room activity and starts it: the devices it needs come on and the receiver switches over. */
    fun selectActivity(activity: Activity) {
        startsPending.incrementAndGet()
        settings.activity = activity
        _state.update { it.copy(activity = activity) }
        val queued = run("start ${activity.label}") {
            try { startActivity(activity) } finally { startsDone.incrementAndGet(); startsPending.decrementAndGet() }
        }
        if (!queued) { startsDone.incrementAndGet(); startsPending.decrementAndGet() }
        if (activity == Activity.XBOX) refreshXbox()
    }

    private suspend fun startActivity(activity: Activity) {
        startsPending.incrementAndGet()
        try { startDevices(activity) } finally { startsDone.incrementAndGet(); startsPending.decrementAndGet() }
    }

    /** Follows the receiver when something else (another remote, its front panel) switched its input. */
    private fun followReceiver(status: YamahaClient.Status, startsBefore: Int) {
        if (!status.on || startsPending.get() > 0 || startsDone.get() != startsBefore) return
        val current = settings.activity
        val actual = Activity.forInput(status.input, current, settings::activityInput) ?: return
        if (actual == current) return
        Log.i(TAG, "receiver is on ${status.input}: now ${actual.label}")
        settings.activity = actual
        _state.update { it.copy(activity = actual) }
        if (actual == Activity.XBOX) refreshXbox()
    }

    private suspend fun startDevices(activity: Activity) {
        val settings = here().settings
        markPower(true)
        val errors = mutableListOf<String>()
        // The TV first: it takes the longest to come up.
        if (activity.usesTv) {
            settings.lgMac?.let { mac -> runCatching { WebOsClient.wakeOnLan(mac) } }
            if (ir.available) ir.send(IrCodes.LgTv.powerOn)
        } else {
            runCatching { withLg(IrCodes.LgTv.powerOff) { it.powerOff() } }
        }
        runCatching { receiverOn(activity) }.onFailure { errors += "Receiver: ${it.message}" }
        when (activity) {
            Activity.XBOX -> {
                if (settings.xboxLiveId.isNotEmpty()) {
                    runCatching { Xbox.powerOn(settings.xboxHost.ifEmpty { "255.255.255.255" }, settings.xboxLiveId) }
                        .onFailure { errors += "Xbox: ${it.message}" }
                }
                // The cloud wake works even when the console ignores the local one.
                if (xboxCloud.signedIn && settings.xboxConsoleId.isNotEmpty()) {
                    viewModelScope.launch(Dispatchers.IO) { runCatching { xboxCloud.wake(settings.xboxConsoleId) } }
                }
            }
            Activity.APPLE_TV -> if (settings.atvCredentials != null) {
                runCatching { withAtv { it.wake() } }.onFailure { errors += "Apple TV: ${it.message}" }
            }
            // The Switch wakes from its controller; the Blu-ray player has only a power toggle,
            // so it's turned on by hand (its button on the Controls page).
            Activity.SWITCH, Activity.BLURAY, Activity.RECORDS -> Unit
        }
        say(errors.joinToString("\n").ifEmpty { null })
        if (activity.usesTv) switchTvToAppleTvWhenReady()
    }

    /** Turns the receiver on and selects the activity's input. */
    private suspend fun receiverOn(activity: Activity) {
        val input = settings.activityInput(activity)
        val client = receiverClient()
        if (client == null) {
            if (!ir.available) throw IllegalStateException("Set up the receiver in Settings")
            ir.send(IrCodes.Yamaha.powerOn)
            throw IllegalStateException("Turned on by IR; set up its Wi-Fi address in Settings to switch inputs")
        }
        try {
            client.power(true)
        } catch (e: Exception) {
            if (ir.available) ir.send(IrCodes.Yamaha.powerOn)
            markReceiver(LinkState.OFFLINE)
            throw e
        }
        // Right after waking, the receiver can refuse an input change for a moment.
        if (runCatching { client.input(input) }.isFailure) {
            delay(1500)
            runCatching { client.input(input) }.onFailure { throw IllegalStateException("Couldn't switch to ${input.uppercase()}") }
        }
        refreshReceiver(show = false)
    }

    /** Turns the Living Room off: receiver, TV and Apple TV. The Xbox and Blu-ray follow the TV over HDMI-CEC. */
    private suspend fun livingRoomOff() {
        val settings = here().settings
        markPower(false)
        val errors = mutableListOf<String>()
        val client = receiverClient()
        if (client != null) {
            runCatching { client.power(false) }.onFailure { if (ir.available) ir.send(IrCodes.Yamaha.standby) else errors += "Receiver: ${it.message}" }
        } else if (ir.available) {
            ir.send(IrCodes.Yamaha.standby)
        }
        runCatching { withLg(IrCodes.LgTv.powerOff) { it.powerOff() } }.onFailure { errors += "TV: ${it.message}" }
        if (settings.atvCredentials != null) {
            runCatching { withAtv { it.sleep() } }.onFailure { errors += "Apple TV: ${it.message}" }
        }
        if (xboxCloud.signedIn && settings.xboxConsoleId.isNotEmpty()) {
            runCatching { xboxCloud.turnOff(settings.xboxConsoleId) }.onFailure { errors += "Xbox: ${it.message}" }
        }
        say(errors.joinToString("\n").ifEmpty { null })
        refreshReceiver(show = false)
    }

    /** In the Living Room, apps and shows play on the Apple TV, so switch to it first. */
    private suspend fun showAppleTv() {
        awaitFirstLook()
        if (here().room != Room.LIVING_ROOM || _state.value.activity == Activity.APPLE_TV) return
        settings.activity = Activity.APPLE_TV
        _state.update { it.copy(activity = Activity.APPLE_TV) }
        startActivity(Activity.APPLE_TV)
    }

    /** The power button for the current activity's own device, when it has one that isn't automatic. */
    fun devicePower() = run("device power") {
        when (_state.value.activity) {
            Activity.XBOX -> {
                val id = settings.xboxConsoleId
                if (xboxCloud.signedIn && id.isNotEmpty()) {
                    val on = xboxConsole().powerState.equals("On", true)
                    if (on) xboxCloud.turnOff(id) else xboxCloud.wake(id)
                    say(if (on) "Turning the Xbox off" else "Turning the Xbox on")
                } else {
                    ir.send(IrCodes.Xbox.power)
                }
            }
            Activity.BLURAY -> ir.send(IrCodes.PanasonicBluray.power)
            else -> Unit
        }
    }

    /** Opens or closes the Blu-ray player's disc tray. */
    fun eject() = run("eject") { ir.send(IrCodes.PanasonicBluray.eject) }

    // ---- Receiver ------------------------------------------------------------------------------

    private var yamaha: YamahaClient? = null

    private fun receiverClient(): YamahaClient? {
        val host = settings.yamahaHost.ifEmpty { return null }
        return yamaha ?: YamahaClient(host).also { yamaha = it }
    }

    private fun markReceiver(link: LinkState) = _state.update { it.copy(receiver = link) }

    /** Reads the receiver's status; [show] pops up the big volume readout. */
    private suspend fun refreshReceiver(show: Boolean) {
        val client = receiverClient() ?: return
        val startsBefore = startsDone.get()
        val status = try {
            client.status()
        } catch (e: Exception) {
            markReceiver(LinkState.OFFLINE)
            return
        }
        _state.update {
            it.copy(
                receiver = LinkState.CONNECTED,
                receiverStatus = status,
                volumeShownAt = if (show) System.currentTimeMillis() else it.volumeShownAt,
            )
        }
        if (livingRoom) followReceiver(status, startsBefore)
    }

    @Volatile private var foreground = false

    /** The activity reports when it's on screen, so devices are only polled while someone is looking. */
    fun setForeground(on: Boolean) { foreground = on }

    /** Keeps the screen true while it's being looked at: another remote may have changed things. */
    private fun watchDevices() {
        viewModelScope.launch(Dispatchers.IO) {
            var round = 0
            while (true) {
                if (foreground) {
                    val l = link
                    if (l.room == Room.LIVING_ROOM) {
                        if (settings.yamahaHost.isNotEmpty()) refreshReceiver(show = false)
                    } else if (round % 3 == 2) {
                        withContext(l) { checkTv() }
                    }
                }
                round++
                delay(3000)
            }
        }
    }

    // ---- Is it on? -----------------------------------------------------------------------------

    private suspend fun markPower(on: Boolean) {
        val l = here()
        l.lastPowerOn = on
        l.lastPowerAt = SystemClock.elapsedRealtime()
        l.tvCheckedAt = 0
        show(l) { it.copy(tvOn = on) }
    }

    /** True just after a power command, while devices are still coming up or shutting down. */
    private fun RoomLink.powerSettling() = lastPowerOn != null && SystemClock.elapsedRealtime() - lastPowerAt < POWER_SETTLE_MS

    /** Whether anything answers at an address, without waiting long for one that's off. */
    private suspend fun answers(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 1200) } }.isSuccess
    }

    /** Asks the paired TV whether it's on. Null when that can't be told, such as with no network. */
    private suspend fun tvIsOn(): Boolean? {
        val l = here()
        val s = l.settings
        if (s.lgHost.isEmpty() || s.lgClientKey == null) return null
        if (l.lg?.isConnected != true && !answers(s.lgHost, LG_PORT)) {
            // A silent TV is off, provided the network itself works.
            val networkUp = s.atvHost.isNotEmpty() && answers(s.atvHost, s.atvPort)
            return if (networkUp) false else null
        }
        return try {
            lgTv().isOn()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "LG TV: $e")
            null
        }
    }

    private suspend fun checkTv() {
        val l = here()
        val on = tvIsOn()
        if (l.powerSettling()) return
        l.tvOn = on
        l.tvCheckedAt = SystemClock.elapsedRealtime()
        show(l) { it.copy(tvOn = on ?: false) }
    }

    /**
     * Whether the room is on, asking the devices rather than trusting this remote's last command:
     * another remote may have been used since.
     */
    private suspend fun roomIsOn(): Boolean {
        val l = here()
        if (l.powerSettling()) return l.lastPowerOn == true
        if (l.room == Room.LIVING_ROOM) {
            receiverClient()?.let { client -> runCatching { client.status() }.getOrNull()?.let { return it.on } }
        }
        if (SystemClock.elapsedRealtime() - l.tvCheckedAt < TV_FRESH_MS) l.tvOn?.let { return it }
        return tvIsOn() ?: l.lastPowerOn ?: false
    }

    private suspend fun receiverVolumeStep(direction: Int) {
        val client = receiverClient()
        if (client == null) {
            ir.send(if (direction > 0) IrCodes.Yamaha.volumeUp else IrCodes.Yamaha.volumeDown)
            return
        }
        try {
            client.volumeStep(direction)
        } catch (e: Exception) {
            if (!ir.available) throw e
            ir.send(if (direction > 0) IrCodes.Yamaha.volumeUp else IrCodes.Yamaha.volumeDown)
            return
        }
        refreshReceiver(show = true)
    }

    fun findYamaha() = background("find receiver") {
        _state.update { it.copy(busy = true, yamahaFound = emptyList()) }
        try {
            val found = YamahaClient.discover()
            _state.update { it.copy(yamahaFound = found) }
            if (found.isEmpty()) say("No Yamaha receiver found. Is it on Wi-Fi, with Network Standby on?")
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun setYamahaAddress(host: String) {
        settings.yamahaHost = host
        yamaha = null
        _state.update {
            it.copy(
                receiver = if (host.isBlank()) LinkState.NOT_SET_UP else LinkState.OFFLINE,
                receiverStatus = null, receiverInputs = emptyList(), yamahaFound = emptyList(),
            )
        }
        if (host.isNotBlank()) loadReceiverInputs()
    }

    /** Reads the receiver's inputs and, for activities not set by hand, picks the input named after them. */
    fun loadReceiverInputs() = background("receiver inputs") {
        val client = receiverClient() ?: throw IllegalStateException("Set the receiver's address first")
        val inputs = client.inputs()
        for (activity in Activity.entries) {
            if (settings.hasActivityInput(activity)) continue
            // Only a single clear match counts: two inputs both named "Apple TV" says nothing.
            inputs.filter { input -> input.id.startsWith("hdmi") || input.id == "phono" }
                .filter { input -> activity.nameHints.any { input.name.contains(it, ignoreCase = true) } }
                .singleOrNull()?.let { settings.setActivityInput(activity, it.id) }
        }
        _state.update { it.copy(receiverInputs = inputs, receiver = LinkState.CONNECTED) }
        refreshReceiver(show = false)
    }

    fun setActivityInput(activity: Activity, input: String) {
        settings.setActivityInput(activity, input)
    }

    // ---- Xbox apps (through Microsoft's cloud) ---------------------------------------------------

    private val xboxCloud = XboxCloud(
        BuildConfig.XBOX_CLIENT_ID,
        loadRefreshToken = { settings.xboxRefreshToken },
        saveRefreshToken = { token ->
            settings.xboxRefreshToken = token
            _state.update { it.copy(xboxSignedIn = token != null) }
        },
    )
    val xboxCloudAvailable: Boolean get() = xboxCloud.configured
    private var xboxApps: List<XboxCloud.App> = emptyList()

    /** Shows a code to enter at microsoft.com/link, then waits for the sign-in. */
    fun signInToXbox() = viewModelScope.launch(Dispatchers.IO) {
        try {
            val code = xboxCloud.startSignIn()
            _state.update { it.copy(xboxCode = code) }
            xboxCloud.finishSignIn(code)
            _state.update { it.copy(xboxCode = null) }
            xboxConsole()
            say("Xbox signed in")
            loadXboxApps()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(xboxCode = null) }
            say(e.message ?: "Xbox sign-in failed")
        }
    }

    fun signOutOfXbox() {
        xboxCloud.signOut()
        xboxApps = emptyList()
    }

    /** The console's id in Microsoft's device list: the one matching the console found on Wi-Fi, else the first. */
    private suspend fun xboxConsole(): XboxCloud.Console {
        val consoles = xboxCloud.consoles()
        Log.i(TAG, "Xbox consoles: ${consoles.joinToString { "${it.name} ${it.type} ${it.powerState}" }}")
        val console = consoles.firstOrNull { it.id.equals(settings.xboxConsoleId, true) }
            ?: consoles.firstOrNull { it.id.equals(settings.xboxLiveId, true) }
            ?: consoles.firstOrNull()
            ?: throw IllegalStateException("No Xbox on this Microsoft account. Turn on Remote features on the console.")
        settings.xboxConsoleId = console.id
        return console
    }

    private suspend fun loadXboxApps(): List<XboxCloud.App> {
        if (xboxApps.isEmpty()) {
            val id = settings.xboxConsoleId.ifEmpty { xboxConsole().id }
            xboxApps = xboxCloud.installedApps(id)
            Log.i(TAG, "Xbox apps: ${xboxApps.joinToString { if (it.productId.isEmpty()) "${it.name} [${it.aumid}]" else it.name }}")
            fetchXboxArtworkLater()
        }
        return xboxApps
    }

    private suspend fun launchOnXbox(shortcut: AppShortcut) {
        if (!xboxCloud.signedIn) throw IllegalStateException("Sign in to Xbox in Settings to open apps there")
        val console = xboxConsole()
        if (!console.powerState.equals("On", true)) {
            runCatching { xboxCloud.wake(console.id) }
            if (settings.xboxLiveId.isNotEmpty()) runCatching { Xbox.powerOn(settings.xboxHost.ifEmpty { "255.255.255.255" }, settings.xboxLiveId) }
            delay(6000)
        }
        val app = xboxAppFor(shortcut, loadXboxApps())
            ?: throw IllegalStateException("${shortcut.label} isn't installed on the Xbox")
        xboxCloud.launch(console.id, app)
        _state.update { it.copy(xboxNowPlaying = null) }
        viewModelScope.launch { delay(8000); refreshXbox() }
    }

    private fun xboxAppFor(shortcut: AppShortcut, apps: List<XboxCloud.App>): XboxCloud.App? =
        pick(apps.mapIndexed { i, a -> i.toString() to a.name }, shortcut.match)?.let { apps[it.toInt()] }
            // Game Pass may not be listed as an app: fall back to its store product.
            ?: if (shortcut.match == "Game Pass") XboxCloud.App(GAME_PASS_PRODUCT, "Game Pass") else null

    private fun xboxProductFor(shortcut: AppShortcut, apps: List<XboxCloud.App>): String? =
        xboxAppFor(shortcut, apps)?.productId?.takeIf { it.isNotEmpty() }

    /** Refreshes "Now playing" and the recent games beside the queue (several cloud calls). */
    fun refreshXbox() {
        if (!xboxCloud.signedIn || !livingRoom) return
        viewModelScope.launch(Dispatchers.IO) {
            if (XBOX_SHORTCUTS.any { it.label !in _state.value.artwork }) {
                runCatching { loadXboxApps() }
                fetchXboxArtworkLater()
            }
            runCatching { xboxCloud.nowPlaying() }.onSuccess { name -> _state.update { it.copy(xboxNowPlaying = name) } }
            runCatching { xboxCloud.recentGames() }.onSuccess { recent ->
                val pinned = XBOX_SHORTCUTS.map { it.match.lowercase() }
                val extra = recent.filter { r -> pinned.none { r.name.lowercase().contains(it) } }.take(3)
                val found = mutableMapOf<String, String>()
                for (r in extra) {
                    val url = r.imageUrl ?: continue
                    val https = url.replaceFirst(Regex("^http://"), "https://")
                    artwork.fromLoader(r.name) { downloadBytes("$https?w=300&h=300") }?.let { found[r.name] = it.path }
                }
                _state.update { s -> s.copy(xboxRecent = extra.map { AppShortcut(it.name, it.name) }, artwork = s.artwork + found) }
            }.onFailure { Log.w(TAG, "Xbox recent: $it") }
        }
    }

    private fun downloadBytes(url: String): ByteArray {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 5000; conn.readTimeout = 8000
        return try { conn.inputStream.use { it.readBytes() } } finally { conn.disconnect() }
    }

    /** A button sent to the Xbox over the cloud when signed in (no aiming needed), else by IR. */
    private suspend fun xboxKey(cloudKey: String?, irCode: IrSignal) {
        val id = settings.xboxConsoleId
        if (cloudKey != null && xboxCloud.signedIn && id.isNotEmpty()) {
            try {
                val started = System.currentTimeMillis()
                xboxCloud.press(id, cloudKey)
                Log.i(TAG, "Xbox $cloudKey took ${System.currentTimeMillis() - started} ms")
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Xbox cloud key: $e")
            }
        }
        ir.send(irCode)
    }

    private fun fetchXboxArtworkLater() {
        viewModelScope.launch(Dispatchers.IO) {
            val found = mutableMapOf<String, String>()
            for (s in XBOX_SHORTCUTS.filter { it.label !in _state.value.artwork }) {
                val id = xboxProductFor(s, xboxApps) ?: continue
                artwork.fromMicrosoftStore(s.label, id)?.let { found[s.label] = it.path }
            }
            if (found.isNotEmpty()) _state.update { it.copy(artwork = it.artwork + found) }
        }
    }

    fun findXbox() = background("find Xbox") {
        _state.update { it.copy(busy = true, xboxFound = emptyList()) }
        try {
            val found = Xbox.discover()
            _state.update { it.copy(xboxFound = found) }
            if (found.isEmpty()) say("No Xbox found. Is it on (or in Sleep mode) and on the same network?")
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun chooseXbox(found: Xbox.Found) {
        settings.xboxHost = found.host
        settings.xboxLiveId = found.liveId
        _state.update { it.copy(xboxFound = emptyList(), message = "Xbox saved: ${found.liveId}") }
    }

    // ---- Connections --------------------------------------------------------------------------

    private suspend fun appleTv(): AppleTvClient {
        val l = here()
        return l.atvLock.withLock { connectAppleTv(l) }
    }

    private suspend fun connectAppleTv(l: RoomLink): AppleTvClient {
        val s = l.settings
        val creds = s.atvCredentials ?: throw AppleTvException("Pair the Apple TV in Settings first")
        val host = s.atvHost.ifEmpty { throw AppleTvException("Set the Apple TV address in Settings") }
        if (l.closed) throw AppleTvException("The remote switched rooms")
        l.atv?.let { if (it.isConnected && it.isAlive()) return it }
        show(l) { it.copy(atv = LinkState.CONNECTING) }
        try {
            var client = l.atv ?: newAppleTv(l, s.atvPort).also { l.atv = it }
            try {
                client.connect(creds)
            } catch (e: AppleTvException) {
                // The Companion port can change after a reboot: look it up again and retry once.
                val found = discovery.scan(3000).firstOrNull { it.host == host } ?: throw e
                if (found.port == s.atvPort || s.atvHost != host) throw e
                s.atvPort = found.port
                client.close()
                client = newAppleTv(l, found.port).also { l.atv = it }
                client.connect(creds)
            }
            show(l) { it.copy(atv = LinkState.CONNECTED) }
            if (DEFAULT_SHORTCUTS.any { it.label !in _state.value.artwork }) fetchArtworkLater(l)
            return client
        } catch (e: Exception) {
            show(l) { it.copy(atv = LinkState.OFFLINE) }
            throw e
        }
    }

    private suspend fun lgTv(): WebOsClient {
        val l = here()
        return l.lgLock.withLock { connectLgTv(l) }
    }

    private suspend fun connectLgTv(l: RoomLink): WebOsClient {
        val s = l.settings
        val host = s.lgHost.ifEmpty { throw IllegalStateException("Set the LG TV address in Settings") }
        if (l.closed) throw IllegalStateException("The remote switched rooms")
        l.lg?.let { if (it.isConnected && it.isAlive()) return it }
        show(l) { it.copy(lg = LinkState.CONNECTING) }
        try {
            val client = l.lg ?: newLgTv(l).also { l.lg = it }
            val key = client.connect(s.lgClientKey) { say("Accept the prompt on the TV") }
            if (s.lgHost != host) { // a different TV was chosen while this one was connecting
                client.close()
                throw IllegalStateException("The TV's address changed; try again")
            }
            if (key != s.lgClientKey) s.lgClientKey = key
            // Pin the TV's certificate the first time it pairs (trust on first use).
            if (s.lgCertPin == null) client.seenCertificate?.let { s.lgCertPin = it }
            if (s.lgMac == null) runCatching { client.macAddresses().firstOrNull()?.let { s.lgMac = it } }
            show(l) { it.copy(lg = LinkState.CONNECTED) }
            if (DEFAULT_SHORTCUTS.any { it.label !in _state.value.artwork }) fetchArtworkLater(l)
            return client
        } catch (e: Exception) {
            show(l) { it.copy(lg = LinkState.OFFLINE) }
            throw e
        }
    }

    /** Runs an Apple TV command, reconnecting once if the connection dropped. */
    private suspend fun withAtv(block: suspend (AppleTvClient) -> Unit) {
        try {
            block(appleTv())
        } catch (e: AppleTvException) {
            if (here().atv?.isConnected == true) throw e
            block(appleTv())
        }
    }

    /**
     * Runs an LG command over Wi-Fi, sending [irFallback] instead if the TV can't be reached. If
     * the command itself fails after connecting, the TV may already have applied it, so IR is
     * only used then when [retryWithIr] says repeating it is harmless (not for toggles like mute).
     */
    private suspend fun withLg(irFallback: IrSignal?, retryWithIr: Boolean = true, block: suspend (WebOsClient) -> Unit) {
        val l = here()
        // Don't spend a full connection attempt on a TV that isn't there when IR can do the job.
        if (irFallback != null && ir.available && l.settings.lgHost.isNotEmpty() &&
            l.lg?.isConnected != true && !answers(l.settings.lgHost, LG_PORT)
        ) {
            ir.send(irFallback)
            return
        }
        val client = try {
            lgTv()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (irFallback != null && ir.available) {
                ir.send(irFallback)
                return
            }
            throw e
        }
        try {
            block(client)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (retryWithIr && irFallback != null && ir.available) ir.send(irFallback) else throw e
        }
    }

    /** Queues an icon download for shortcuts that have none yet: Apple TV first, then the LG. */
    private val artworkFetching = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Downloads missing icons beside the command queue, so buttons never wait behind downloads. */
    private fun fetchArtworkLater(l: RoomLink) {
        if (!artworkFetching.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try { fetchArtwork(l) } catch (e: Exception) { Log.w(TAG, "artwork: $e") } finally { artworkFetching.set(false) }
        }
    }

    private suspend fun fetchArtwork(l: RoomLink) {
        val missing = DEFAULT_SHORTCUTS.filter { it.label !in _state.value.artwork }
        if (missing.isEmpty()) return
        val found = mutableMapOf<String, String>()
        l.atv?.takeIf { it.isConnected }?.let { client ->
            if (l.atvApps.isEmpty()) l.atvApps = runCatching { client.apps() }.getOrDefault(emptyMap())
            for (s in missing) {
                val bundle = s.storeBundle ?: atvBundleFor(l, s) ?: continue
                artwork.fromAppStore(s.label, bundle)?.let { found[s.label] = it.path }
            }
        }
        l.lg?.takeIf { it.isConnected }?.let { client ->
            if (l.lgApps.isEmpty()) l.lgApps = runCatching { client.apps() }.getOrDefault(emptyList())
            for (s in missing.filter { it.label !in found }) {
                val app = l.lgApps.firstOrNull { it.id == pick(l.lgApps.map { a -> a.id to a.title }, s.match) } ?: continue
                app.icon?.let { url -> artwork.fromLoader(s.label) { client.download(url) }?.let { found[s.label] = it.path } }
            }
        }
        if (found.isNotEmpty()) _state.update { it.copy(artwork = it.artwork + found) }
    }

    // ---- Buttons -------------------------------------------------------------------------------

    fun setTarget(target: Target) {
        settings.target = target
        _state.update { it.copy(target = target) }
    }

    fun setBackground(mode: BackgroundMode) {
        settings.backgroundMode = mode
        _state.update { it.copy(background = mode) }
    }

    fun setAtvTvInput(input: String) {
        settings.atvTvInput = input
    }

    fun setVolumeTarget(target: VolumeTarget) {
        settings.volumeTarget = target
        _state.update { it.copy(volumeTarget = target) }
    }

    fun key(key: Key) = run(key.name, staleAfterMs = KEY_STALE_MS) {
        if (here().room == Room.LIVING_ROOM) {
            awaitFirstLook()
            return@run livingRoomKey(key)
        }
        when (_state.value.target) {
            Target.APPLE_TV -> appleTvKey(key)
            Target.LG_TV -> {
                val (button, code) = when (key) {
                    Key.UP -> "UP" to IrCodes.LgTv.up
                    Key.DOWN -> "DOWN" to IrCodes.LgTv.down
                    Key.LEFT -> "LEFT" to IrCodes.LgTv.left
                    Key.RIGHT -> "RIGHT" to IrCodes.LgTv.right
                    Key.OK -> "ENTER" to IrCodes.LgTv.ok
                    Key.BACK -> "BACK" to IrCodes.LgTv.back
                    Key.HOME -> "HOME" to IrCodes.LgTv.home
                    Key.PLAY_PAUSE -> "PLAY" to null
                    Key.MENU -> "MENU" to IrCodes.LgTv.settings
                    Key.FAST_FORWARD -> "FASTFORWARD" to null
                    Key.REWIND -> "REWIND" to null
                }
                withLg(code) { it.button(button) }
            }
        }
    }

    private suspend fun appleTvKey(key: Key) = withAtv { atv ->
        when (key) {
            Key.UP -> atv.press(HidCommand.Up)
            Key.DOWN -> atv.press(HidCommand.Down)
            Key.LEFT -> atv.press(HidCommand.Left)
            Key.RIGHT -> atv.press(HidCommand.Right)
            Key.OK -> atv.press(HidCommand.Select)
            Key.BACK -> atv.press(HidCommand.Menu)
            Key.HOME -> atv.press(HidCommand.Home)
            Key.PLAY_PAUSE -> atv.press(HidCommand.PlayPause)
            Key.MENU -> atv.press(HidCommand.Home, holdMs = 1000) // long-press Home: Control Center
            // tvOS has no skip buttons over Companion; the Siri Remote skips by pressing the ring's sides.
            Key.FAST_FORWARD -> atv.press(HidCommand.Right)
            Key.REWIND -> atv.press(HidCommand.Left)
        }
    }

    /** The player has separate Play and Pause, so Play/Pause alternates between them. */
    private var blurayPlaying = false

    private suspend fun livingRoomKey(key: Key) {
        when (_state.value.activity) {
            Activity.APPLE_TV -> appleTvKey(key)
            Activity.XBOX -> when (key) {
                Key.UP -> xboxKey("Up", IrCodes.Xbox.up)
                Key.DOWN -> xboxKey("Down", IrCodes.Xbox.down)
                Key.LEFT -> xboxKey("Left", IrCodes.Xbox.left)
                Key.RIGHT -> xboxKey("Right", IrCodes.Xbox.right)
                Key.OK -> xboxKey("A", IrCodes.Xbox.a)
                Key.BACK -> xboxKey("B", IrCodes.Xbox.b)
                Key.MENU -> xboxKey("Menu", IrCodes.Xbox.menu)
                // Playback and Home go by IR: instant, where the cloud takes most of a second.
                Key.HOME -> ir.send(IrCodes.Xbox.home)
                Key.PLAY_PAUSE -> ir.send(IrCodes.Xbox.playPause)
                Key.FAST_FORWARD -> ir.send(IrCodes.Xbox.fastForward)
                Key.REWIND -> ir.send(IrCodes.Xbox.rewind)
            }
            Activity.BLURAY -> ir.send(
                when (key) {
                    Key.UP -> IrCodes.PanasonicBluray.up
                    Key.DOWN -> IrCodes.PanasonicBluray.down
                    Key.LEFT -> IrCodes.PanasonicBluray.left
                    Key.RIGHT -> IrCodes.PanasonicBluray.right
                    Key.OK -> IrCodes.PanasonicBluray.ok
                    Key.BACK -> IrCodes.PanasonicBluray.back
                    Key.HOME -> IrCodes.PanasonicBluray.home
                    Key.MENU -> IrCodes.PanasonicBluray.popUp
                    Key.FAST_FORWARD -> IrCodes.PanasonicBluray.fastForward
                    Key.REWIND -> IrCodes.PanasonicBluray.rewind
                    Key.PLAY_PAUSE -> {
                        blurayPlaying = !blurayPlaying
                        if (blurayPlaying) IrCodes.PanasonicBluray.play else IrCodes.PanasonicBluray.pause
                    }
                },
            )
            Activity.SWITCH -> say("Use the Switch's controller; this remote handles power and volume")
            Activity.RECORDS -> say("Records: volume and mute work here")
        }
    }

    // ---- Volume ----------------------------------------------------------------------------------
    //
    // Holding a volume key must never build a backlog that keeps changing the volume after the
    // key is released. Through the Apple TV this is a real press-and-hold (button down, button
    // up), so tvOS repeats it itself and stops the moment the key is released. For the other
    // targets one step is sent at a time while held, and the next only after the previous one
    // has been delivered.

    private var volumeRepeat: Job? = null
    private var volumeWatchdog: Job? = null
    private var heldVolumeCommand: HidCommand? = null
    @Volatile private var volumeHeld = false
    @Volatile private var volumeDirection = 1
    private val volumePresses = AtomicInteger(0)

    /** Lets go of any held volume key, e.g. when the app goes to the background. */
    fun releaseVolume() {
        heldVolumeCommand?.let { volumeHold(if (it == HidCommand.VolumeUp) 1 else -1, down = false) }
        volumeHeld = false
    }

    /** Call with down=true when a volume key or button is pressed and down=false on release. */
    fun volumeHold(direction: Int, down: Boolean) {
        when (_state.value.volumeTarget) {
            VolumeTarget.APPLE_TV -> {
                val command = if (direction > 0) HidCommand.VolumeUp else HidCommand.VolumeDown
                if (down) {
                    if (heldVolumeCommand != null) return
                    heldVolumeCommand = command
                    run("volume ${if (direction > 0) "up" else "down"}") { withAtv { it.hid(command, down = true) } }
                    // Safety net: if the release is ever lost, let go after a few seconds anyway.
                    volumeWatchdog = viewModelScope.launch { delay(4000); volumeHold(direction, down = false) }
                } else {
                    val held = heldVolumeCommand ?: return
                    heldVolumeCommand = null
                    volumeWatchdog?.cancel()
                    // The release must never be dropped (a full queue would leave the key held), so
                    // wait for room in the queue rather than giving up.
                    val l = link
                    viewModelScope.launch {
                        queue.send(Queued("volume release", false, l) { withAtv { it.hid(held, down = false) } })
                    }
                }
            }
            VolumeTarget.LG_TV, VolumeTarget.SOUNDBAR_IR, VolumeTarget.RECEIVER -> {
                // Every press sends at least one step, even a quick tap or one that arrives while
                // the last step is still on its way; holding repeats until release.
                volumeHeld = down
                if (!down) return
                volumeDirection = direction
                volumePresses.incrementAndGet()
                if (volumeRepeat?.isActive == true) return
                volumeRepeat = viewModelScope.launch(Dispatchers.IO + link) {
                    var steps = 0
                    while (true) {
                        val tapped = volumePresses.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
                        if (!tapped && !volumeHeld) break
                        _state.update { it.copy(pressedAt = System.currentTimeMillis()) }
                        runCatching { volumeStep(volumeDirection) }.onFailure { volumePresses.set(0); say(it.message); return@launch }
                        _state.update { it.copy(sentAt = System.currentTimeMillis()) }
                        steps++
                        // A held key waits a moment before repeating, like a real remote.
                        if (volumeHeld && volumePresses.get() == 0) delay(if (steps == 1) 450 else 180)
                    }
                }
            }
        }
    }

    /** One volume step, for presses that arrive without a release (screen off). */
    private fun volumeNudge(direction: Int) {
        run("volume step", staleAfterMs = KEY_STALE_MS) {
            if (_state.value.volumeTarget == VolumeTarget.APPLE_TV) {
                withAtv { it.press(if (direction > 0) HidCommand.VolumeUp else HidCommand.VolumeDown) }
            } else {
                volumeStep(direction)
            }
        }
    }

    private suspend fun volumeStep(direction: Int) {
        when (_state.value.volumeTarget) {
            VolumeTarget.LG_TV ->
                if (direction > 0) withLg(IrCodes.LgTv.volumeUp) { it.volumeUp() }
                else withLg(IrCodes.LgTv.volumeDown) { it.volumeDown() }
            VolumeTarget.RECEIVER -> receiverVolumeStep(direction)
            else -> ir.send(if (direction > 0) IrCodes.DenonSoundbar.volumeUp else IrCodes.DenonSoundbar.volumeDown)
        }
    }

    /**
     * Mute. tvOS has no mute command, so with the Apple TV handling volume this sends the
     * soundbar's own IR mute.
     */
    fun mute() = run("mute") {
        when (_state.value.volumeTarget) {
            VolumeTarget.LG_TV -> withLg(IrCodes.LgTv.mute, retryWithIr = false) { it.setMute(!it.isMuted()) }
            VolumeTarget.RECEIVER -> {
                val client = receiverClient()
                val status = client?.let { runCatching { it.status() }.getOrNull() }
                if (client != null && status != null) {
                    client.mute(!status.muted)
                    refreshReceiver(show = true)
                } else {
                    ir.send(IrCodes.Yamaha.mute)
                }
            }
            VolumeTarget.APPLE_TV, VolumeTarget.SOUNDBAR_IR -> {
                if (!ir.available) throw IllegalStateException("No IR emitter on this device")
                ir.send(IrCodes.DenonSoundbar.mute)
            }
        }
    }

    /** One button for both: turns everything off if the room is on, else on. */
    fun powerToggle() = run("power") { if (roomIsOn()) turnOff() else turnOn() }

    fun powerOn() = run("power on") { turnOn() }

    fun powerOff() = run("power off") { turnOff() }

    /** Turns everything on: wakes the Apple TV (which wakes the TV over HDMI-CEC) and the TV itself. */
    private suspend fun turnOn() {
        if (here().room == Room.LIVING_ROOM) {
            awaitFirstLook()
            return startActivity(_state.value.activity)
        }
        val settings = here().settings
        markPower(true)
        val errors = mutableListOf<String>()
        if (settings.lgHost.isNotEmpty()) {
            settings.lgMac?.let { mac -> runCatching { WebOsClient.wakeOnLan(mac) } }
            if (ir.available) ir.send(IrCodes.LgTv.powerOn)
        }
        if (settings.atvCredentials != null) {
            runCatching { withAtv { it.wake() } }.onFailure { errors += "Apple TV: ${it.message}" }
        }
        say(errors.joinToString("\n").ifEmpty { null })
        switchTvToAppleTvWhenReady()
    }

    /**
     * After power-on, waits for the TV's network control to come up (it takes a few seconds after
     * the screen lights) and then selects the Apple TV's input. Runs beside the command queue so
     * buttons keep working meanwhile.
     */
    private suspend fun switchTvToAppleTvWhenReady() {
        val l = here()
        val input = l.settings.atvTvInput
        if (input.isEmpty() || l.settings.lgHost.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO + l) {
            repeat(15) { attempt ->
                if (l.closed || l.lastPowerOn == false) return@launch // moved on, or turned off again
                val switched = runCatching { lgTv().switchInput(input); true }.getOrDefault(false)
                if (switched) {
                    Log.i(TAG, "TV switched to $input after ${attempt + 1} tries")
                    return@launch
                }
                delay(2000)
            }
            say("Couldn't switch the TV to ${input.replace('_', ' ')}")
        }
    }

    /** Turns everything off. */
    private suspend fun turnOff() {
        if (here().room == Room.LIVING_ROOM) return livingRoomOff()
        val settings = here().settings
        markPower(false)
        val errors = mutableListOf<String>()
        if (settings.atvCredentials != null) {
            runCatching { withAtv { it.sleep() } }.onFailure { errors += "Apple TV: ${it.message}" }
        }
        if (settings.lgHost.isNotEmpty()) {
            runCatching { withLg(IrCodes.LgTv.powerOff) { it.powerOff() } }.onFailure { errors += "TV: ${it.message}" }
        }
        say(errors.joinToString("\n").ifEmpty { null })
    }

    /** Opens the TV's input picker. The LG network API has no picker, so this always uses IR. */
    fun tvInput() = run("input") {
        if (!ir.available) throw IllegalStateException("No IR emitter on this device")
        ir.send(IrCodes.LgTv.input)
    }

    /**
     * Opens an app on the Apple TV, where the streaming apps live, whatever the device switch
     * says (that switch only steers the D-pad and keys).
     */
    fun launch(shortcut: AppShortcut) = run("open ${shortcut.label}") {
        val l = here()
        if (l.room == Room.LIVING_ROOM) {
            awaitFirstLook()
            if (_state.value.activity == Activity.XBOX) return@run launchOnXbox(shortcut)
        }
        showAppleTv()
        withAtv { atv ->
            if (l.atvApps.isEmpty()) l.atvApps = atv.apps()
            val bundle = atvBundleFor(l, shortcut)
                ?: throw IllegalStateException("${shortcut.label} isn't installed on the Apple TV")
            atv.launchApp(bundle)
        }
    }

    /** Opens a link on the Apple TV, e.g. a show's page in its streaming app. */
    fun openUrl(url: String) = run("open link") { showAppleTv(); withAtv { it.launchUrl(url) } }

    /**
     * Opens a show. Most services' shows open on their page in the Apple TV app, whose Play
     * button hands off to the right app; Netflix and a few others don't list their shows there
     * (and ignore links), so those open their own app.
     */
    fun openShow(show: Show) {
        val app = StreamingApps.appFor(show) ?: return say("Choose an app for ${show.name} first")
        if (!AppleTvLinks.listsShowsFrom(app)) { launch(app); return }
        run("open ${show.name}") {
            val link = shows.appleTvLink(show)
            showAppleTv()
            withAtv { it.launchUrl(link) }
        }
    }

    /** Opens the show's streaming app itself, at its home screen. */
    fun openShowApp(show: Show) {
        val app = StreamingApps.appFor(show) ?: return say("Choose an app for ${show.name} first")
        launch(app)
    }

    /**
     * Runs a change (such as marking a show watched) on the app's own scope, so closing the
     * screen or dialog that started it can't cancel it halfway.
     */
    fun work(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.message ?: "That didn't work")
            }
        }
    }

    /** Shows a short message under the main screen. */
    fun notify(text: String) = say(text)

    /** The Apple TV bundle id for a shortcut: its fixed id if set (and installed), else by name. */
    private fun atvBundleFor(l: RoomLink, shortcut: AppShortcut): String? =
        shortcut.atvBundle?.takeIf { l.atvApps.isEmpty() || it in l.atvApps }
            ?: pick(l.atvApps.entries.map { it.key to it.value }, shortcut.match)

    /** Picks the app whose name equals [match], else the shortest name containing it. */
    private fun pick(apps: List<Pair<String, String>>, match: String): String? =
        apps.firstOrNull { it.second.equals(match, true) }?.first
            ?: apps.filter { it.second.contains(match, true) }.minByOrNull { it.second.length }?.first

    // ---- Setup ---------------------------------------------------------------------------------

    fun findAppleTvs() = background("find Apple TVs") {
        _state.update { it.copy(busy = true, atvFound = emptyList()) }
        try {
            val found = discovery.scan()
            _state.update { it.copy(atvFound = found) }
            if (found.isEmpty()) say("No Apple TV found. Is it on and on the same Wi-Fi?")
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun chooseAppleTv(found: CompanionDiscovery.Found) {
        if (found.host != settings.atvHost) {
            settings.atvCredentials = null
            link.atv?.close(); link.atv = null
        }
        settings.atvHost = found.host
        settings.atvPort = found.port
        settings.atvName = found.name
        _state.update { it.copy(atv = LinkState.NOT_SET_UP, atvFound = emptyList()) }
    }

    fun setAppleTvAddress(host: String) {
        if (host.trim() == settings.atvHost) return
        settings.atvHost = host
        settings.atvCredentials = null
        link.atv?.close(); link.atv = null
        _state.update { it.copy(atv = LinkState.NOT_SET_UP) }
    }

    fun startAppleTvPairing() = background("pair Apple TV") {
        val l = here()
        if (l.settings.atvHost.isEmpty()) throw IllegalStateException("Find or enter the Apple TV first")
        val client = l.atvLock.withLock {
            l.atv?.close()
            newAppleTv(l, l.settings.atvPort).also { l.atv = it }
        }
        _state.update { it.copy(busy = true) }
        try {
            client.beginPairing()
            _state.update {
                it.copy(
                    awaitingAtvPin = true,
                    pairingDeadline = System.currentTimeMillis() + PAIRING_WINDOW_MS,
                    message = "Enter the code shown on the TV",
                )
            }
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun finishAppleTvPairing(pin: String) = background("pair Apple TV") {
        val l = here()
        val client = l.atv ?: throw IllegalStateException("Start pairing again")
        _state.update { it.copy(awaitingAtvPin = false, pairingDeadline = null, busy = true) }
        try {
            l.settings.atvCredentials = client.finishPairing(pin)
            l.atvApps = emptyMap()
            say("Apple TV paired")
            appleTv()
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun cancelAppleTvPairing() {
        link.atv?.close(); link.atv = null
        _state.update { it.copy(awaitingAtvPin = false, pairingDeadline = null, message = null) }
    }

    fun findLgTvs() = background("find LG TVs") {
        _state.update { it.copy(busy = true, lgFound = emptyList()) }
        try {
            val found = WebOsDiscovery.scan()
            _state.update { it.copy(lgFound = found) }
            if (found.isEmpty()) say("No LG TV found. Is it on and on the same Wi-Fi?")
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun setLgAddress(host: String) {
        if (host.trim() == settings.lgHost) return
        settings.lgHost = host
        settings.lgClientKey = null
        settings.lgCertPin = null
        settings.lgMac = null
        link.lg?.close(); link.lg = null
        link.lgApps = emptyList()
        _state.update { it.copy(lg = if (host.isBlank()) LinkState.NOT_SET_UP else LinkState.OFFLINE, lgFound = emptyList()) }
    }

    fun connectLg() = background("connect LG TV") {
        _state.update { it.copy(busy = true) }
        try {
            // Connecting by hand re-trusts the TV's current certificate (for example after a
            // TV firmware update replaced it).
            val l = here()
            l.lgLock.withLock {
                if (l.lg?.isConnected != true) {
                    l.settings.lgCertPin = null
                    l.lg?.close(); l.lg = null
                }
            }
            lgTv()
            say("LG TV connected")
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun testIr(signal: IrSignal) = run("IR") { ir.send(signal) }

    override fun onCleared() {
        mediaKeys.release()
        link.atv?.close()
        link.lg?.close()
    }

    companion object {
        private const val TAG = "Clicker"

        /** The TV's secure control port. */
        private const val LG_PORT = 3001

        /** A button press that waited longer than this is dropped rather than arriving late. */
        private const val KEY_STALE_MS = 3_000L

        /** How long devices take to come up or shut down after a power command. */
        private const val POWER_SETTLE_MS = 20_000L

        /** How long the TV's last answer about being on is trusted when the power button is pressed. */
        private const val TV_FRESH_MS = 12_000L

        /** Xbox Game Pass's store product, opened when no installed app is called Game Pass. */
        private const val GAME_PASS_PRODUCT = "CFQ7TTC0K6L8"

        /** tvOS closes a pair-setup connection about 30 seconds after showing the code. */
        const val PAIRING_WINDOW_MS = 28_000L
    }
}
