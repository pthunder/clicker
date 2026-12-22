package dev.clicker.remote.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Input
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clicker.remote.Activity
import dev.clicker.remote.AppShortcut
import dev.clicker.remote.Room
import dev.clicker.remote.yamaha.YamahaClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.VideogameAsset
import dev.clicker.remote.DEFAULT_SHORTCUTS
import dev.clicker.remote.XBOX_SHORTCUTS
import dev.clicker.remote.Key
import dev.clicker.remote.LinkState
import dev.clicker.remote.RemoteController
import dev.clicker.remote.Target
import kotlinx.coroutines.delay

/**
 * Main screen. Apps come first, then the household's Shows. The D-pad, Back/Home/Play and
 * volume are folded away behind "Controls" because the remote's physical keys already do those jobs.
 */
@Composable
fun RemoteScreen(controller: RemoteController, onSettings: () -> Unit) {
    val state by controller.state.collectAsState()
    var page by rememberSaveable { mutableStateOf(Page.APPS) }

    LaunchedEffect(state.message) {
        if (state.message != null) {
            delay(5000)
            controller.clearMessage()
        }
    }

    val livingRoom = state.room == Room.LIVING_ROOM
    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // One compact row: what to watch, power, and Settings (rooms are switched there).
        // The Shows and Help pages hide it to make room for their lists.
        if (page != Page.SHOWS && page != Page.HELP) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                if (livingRoom) {
                    Activity.entries.forEach { a ->
                        val short = when (a) { Activity.APPLE_TV -> "Apple"; Activity.SWITCH -> "Switch"; else -> a.label }
                        SourceIcon(a.icon, short, a.color, selected = state.activity == a) { controller.selectActivity(a) }
                    }
                } else {
                    SourceIcon(Icons.Default.Tv, "Apple", Color(0xFFB0BEC5), state.target == Target.APPLE_TV, link = state.atv) {
                        controller.setTarget(Target.APPLE_TV)
                    }
                    SourceIcon(Icons.Default.Monitor, "LG", Color(0xFFE91E63), state.target == Target.LG_TV, link = state.lg) {
                        controller.setTarget(Target.LG_TV)
                    }
                }
                Spacer(Modifier.weight(1f))
                // One power button: red when things are on (tap turns them off), green when off.
                val on = if (livingRoom) state.receiverStatus?.on == true else state.tvOn
                Labeled(if (on) "Off" else "On", 40) {
                    RoundIcon(
                        Icons.Default.PowerSettingsNew, if (on) "Turn off" else "Turn on",
                        if (on) Color(0xFFEF5350) else Color(0xFF66BB6A),
                        onLongClick = { controller.powerOff() },
                    ) { if (on) controller.powerOff() else controller.powerOn() }
                }
                Box(Modifier.padding(top = 10.dp)) { SignalLights(state.pressedAt, state.sentAt) }
                Labeled("Settings", 40) {
                    IconButton(onClick = onSettings, modifier = Modifier.size(36.dp)) { Icon(Icons.Default.Settings, "Settings and rooms") }
                }
            }
        }

        AnimatedContent(page, Modifier.weight(1f), label = "main") { shown ->
            when (shown) {
                Page.APPS -> if (livingRoom && state.activity == Activity.XBOX) {
                    Column {
                        state.xboxNowPlaying?.let { NowPlaying(it) }
                        AppGrid(XBOX_SHORTCUTS + state.xboxRecent, state.artwork, onLaunch = controller::launch)
                    }
                } else {
                    AppGrid(DEFAULT_SHORTCUTS, state.artwork, onLaunch = controller::launch)
                }
                Page.SHOWS -> ShowsScreen(controller)
                Page.CONTROLS -> Controls(controller)
                Page.HELP -> HelpScreen(controller)
            }
        }

        if (page != Page.HELP) HelpBanner(controller.help)

        if (state.message != null) {
            Text(
                state.message ?: "",
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xAA000000)).padding(6.dp),
                color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 3,
            )
        }

        PageBar(page, onPick = { page = it })
    }
    if (livingRoom) VolumePopup(state.receiverStatus, state.volumeShownAt)
    }
}

/** A slim bar naming what's on the Xbox right now. */
@Composable
private fun NowPlaying(name: String) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(14.dp))
            .background(Color(0x99107C10)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.SportsEsports, null, Modifier.size(18.dp), tint = Color.White)
        Spacer(Modifier.size(8.dp))
        Text("Now playing  ", fontSize = 12.sp, color = Color(0xCCFFFFFF))
        Text(name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
    }
}

/** Each activity's own colour: Xbox green, Nintendo red, and so on. */
private val Activity.color: Color
    get() = when (this) {
        Activity.XBOX -> Color(0xFF107C10)
        Activity.APPLE_TV -> Color(0xFFB0BEC5)
        Activity.SWITCH -> Color(0xFFE60012)
        Activity.BLURAY -> Color(0xFF1E88E5)
        Activity.RECORDS -> Color(0xFFFFB300)
    }

/** A round source button: filled with its colour when selected, else its icon in that colour. */
@Composable
private fun SourceIcon(icon: ImageVector, label: String, color: Color, selected: Boolean, link: LinkState? = null, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Labeled(label, 42) { Box {
        Surface(
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onClick() },
            modifier = Modifier.size(38.dp),
            shape = CircleShape,
            color = if (selected) color else MaterialTheme.colorScheme.surfaceVariant,
            shadowElevation = if (selected) 6.dp else 0.dp,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, label, Modifier.size(21.dp), tint = if (selected) (if (color.luminance() > 0.5f) Color.Black else Color.White) else color)
            }
        }
        if (link != null) Box(Modifier.align(Alignment.TopEnd)) { StatusDot(link) }
    } }
}

/** An icon with a tiny name under it, in a fixed-width slot so the header row lines up. */
@Composable
private fun Labeled(label: String, width: Int, content: @Composable () -> Unit) {
    Column(Modifier.width(width.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        content()
        Text(
            label, fontSize = 9.sp, color = Color(0xDDFFFFFF), maxLines = 1, softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Visible, modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoundIcon(icon: ImageVector, label: String, tint: Color, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(
                onClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onClick() },
                onLongClick = onLongClick?.let { { haptics.performHapticFeedback(HapticFeedbackType.LongPress); it() } },
            ),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, Modifier.size(21.dp), tint = tint) }
}

private val Activity.icon: ImageVector
    get() = when (this) {
        Activity.XBOX -> Icons.Default.SportsEsports
        Activity.APPLE_TV -> Icons.Default.Tv
        Activity.SWITCH -> Icons.Default.VideogameAsset
        Activity.BLURAY -> Icons.Default.Album
        Activity.RECORDS -> Icons.Default.Radio
    }

/** The receiver's volume, as a slim bar with its dB reading. */
@Composable
fun VolumeMeter(status: YamahaClient.Status?, modifier: Modifier = Modifier, big: Boolean = false) {
    val level by animateFloatAsState(status?.level ?: 0f, label = "volume")
    val muted = status?.muted == true
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            when {
                status == null -> "Receiver"
                muted -> "Muted"
                else -> status.display ?: "${status.volume}"
            },
            fontSize = if (big) 30.sp else 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
        )
        Box(
            Modifier.padding(top = if (big) 10.dp else 4.dp).fillMaxWidth().height(if (big) 12.dp else 6.dp)
                .clip(RoundedCornerShape(6.dp)).background(Color(0x33FFFFFF)),
        ) {
            Box(
                Modifier.fillMaxWidth(level.coerceIn(0f, 1f)).fillMaxHeight()
                    .background(Brush.horizontalGradient(if (muted) listOf(Color(0xFF757575), Color(0xFF9E9E9E)) else listOf(Color(0xFF26C6DA), Color(0xFF7C4DFF)))),
            )
        }
    }
}

/** A big volume readout that pops up for two seconds whenever the volume changes from this remote. */
@Composable
private fun BoxScope.VolumePopup(status: YamahaClient.Status?, shownAt: Long) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(shownAt, status?.volume, status?.muted) {
        if (shownAt == 0L || System.currentTimeMillis() - shownAt > 2500) return@LaunchedEffect
        visible = true
        delay(2000)
        visible = false
    }
    AnimatedVisibility(visible, Modifier.align(Alignment.Center), enter = fadeIn() + scaleIn(initialScale = 0.9f), exit = fadeOut()) {
        Surface(shape = RoundedCornerShape(28.dp), color = Color(0xDD101018), shadowElevation = 12.dp) {
            Column(Modifier.width(240.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    if (status?.muted == true) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    null, Modifier.size(36.dp), tint = Color.White,
                )
                Spacer(Modifier.height(6.dp))
                VolumeMeter(status, Modifier.fillMaxWidth(), big = true)
            }
        }
    }
}

private enum class Page(val label: String, val icon: ImageVector) {
    APPS("Apps", Icons.Default.Apps),
    SHOWS("Shows", Icons.Default.Tv),
    CONTROLS("Controls", Icons.Default.Gamepad),
    HELP("Help", Icons.Default.NotificationsActive),
}

/** The bottom bar: four equal tabs, each an icon centred over its label. */
@Composable
private fun PageBar(page: Page, onPick: (Page) -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Page.entries.forEach { p ->
                val selected = p == page
                Surface(
                    onClick = { onPick(p) },
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.30f) else Color.Transparent,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Icon(p.icon, null, Modifier.size(20.dp), tint = if (selected) Color.White else Color(0xCCFFFFFF))
                        Text(
                            p.label, fontSize = 11.sp, maxLines = 1,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) Color.White else Color(0xCCFFFFFF),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppGrid(apps: List<AppShortcut>, artwork: Map<String, String>, onLaunch: (AppShortcut) -> Unit) {
    // Two columns for up to four apps, three beyond that; scrolls when they don't all fit.
    val columns = if (apps.size <= 4) 2 else 3
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(apps, key = { it.label }) { app ->
            AppTile(app, artwork[app.label], Modifier) { onLaunch(app) }
        }
    }
}

@Composable
private fun AppTile(app: AppShortcut, iconPath: String?, modifier: Modifier, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val bitmap = remember(iconPath) { iconPath?.let { BitmapFactory.decodeFile(it)?.asImageBitmap() } }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onClick() },
            modifier = Modifier.fillMaxWidth().aspectRatio(1f),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            shadowElevation = 6.dp,
        ) {
            if (bitmap != null) {
                Image(bitmap, app.label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Box(contentAlignment = Alignment.Center) {
                    Text(app.label, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                }
            }
        }
        Text(
            app.label, Modifier.padding(top = 4.dp), fontSize = 12.sp, color = Color.White,
            fontWeight = FontWeight.Medium, maxLines = 1,
        )
    }
}

@Composable
private fun Controls(controller: RemoteController) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
        val state by controller.state.collectAsState()
        if (state.room == Room.LIVING_ROOM) {
            VolumeMeter(state.receiverStatus, Modifier.fillMaxWidth(0.8f))
        }
        DPad(onKey = controller::key)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Back", Icons.AutoMirrored.Filled.ArrowBack, Modifier.weight(1f)) { controller.key(Key.BACK) }
            PillButton("Home", Icons.Default.Home, Modifier.weight(1f)) { controller.key(Key.HOME) }
            PillButton("Play", Icons.Default.PlayArrow, Modifier.weight(1f)) { controller.key(Key.PLAY_PAUSE) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HoldButton("Vol", Icons.Default.Remove, Modifier.weight(1f)) { down -> controller.volumeHold(-1, down) }
            PillButton("Mute", Icons.AutoMirrored.Filled.VolumeOff, Modifier.weight(0.8f), height = 52.dp) { controller.mute() }
            HoldButton("Vol", Icons.Default.Add, Modifier.weight(1f)) { down -> controller.volumeHold(+1, down) }
        }
        // Less-used buttons that left the header: the TV's input picker, and power for players
        // that can't be turned on automatically.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val lr = state.room == Room.LIVING_ROOM
            if (lr && state.activity == Activity.XBOX) {
                PillButton("Xbox", Icons.Default.PowerSettingsNew, Modifier.weight(1f)) { controller.devicePower() }
            }
            if (lr && state.activity == Activity.BLURAY) {
                PillButton("Player", Icons.Default.PowerSettingsNew, Modifier.weight(1f)) { controller.devicePower() }
                PillButton("Eject", Icons.Default.Eject, Modifier.weight(1f)) { controller.eject() }
            }
            PillButton("TV input", Icons.Default.Input, Modifier.weight(1f)) { controller.tvInput() }
        }
    }
}

@Composable
fun StatusDot(state: LinkState) {
    val color = when (state) {
        LinkState.CONNECTED -> Color(0xFF4CAF50)
        LinkState.CONNECTING -> Color(0xFFFFC107)
        LinkState.OFFLINE -> Color(0xFFE57373)
        LinkState.NOT_SET_UP -> Color.Gray
    }
    Box(Modifier.requiredSize(9.dp).clip(CircleShape).background(color))
}

/**
 * Two small lights: amber the moment a button is pressed, green when the device confirms the
 * command. A gap between them shows network lag.
 */
@Composable
private fun SignalLights(pressedAt: Long, sentAt: Long) {
    var pressedLit by remember { mutableStateOf(false) }
    var sentLit by remember { mutableStateOf(false) }
    LaunchedEffect(pressedAt) {
        if (pressedAt == 0L) return@LaunchedEffect
        pressedLit = true
        delay(250)
        pressedLit = false
    }
    LaunchedEffect(sentAt) {
        if (sentAt == 0L) return@LaunchedEffect
        sentLit = true
        delay(250)
        sentLit = false
    }
    Column(Modifier.padding(start = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Light(pressedLit, Color(0xFFFFB300))
        Light(sentLit, Color(0xFF66BB6A))
    }
}

@Composable
private fun Light(on: Boolean, color: Color) {
    Box(
        Modifier.requiredSize(7.dp).clip(CircleShape)
            .background(if (on) color else color.copy(alpha = 0.18f)),
    )
}

/** A button that reports press and release separately, for press-and-hold volume. */
@Composable
private fun HoldButton(label: String, icon: ImageVector, modifier: Modifier, onHold: (down: Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier.height(52.dp).pointerInput(Unit) {
            detectTapGestures(onPress = {
                pressed = true
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onHold(true)
                try {
                    tryAwaitRelease()
                } finally {
                    // Also runs if the button leaves the screen mid-hold, so volume never sticks.
                    onHold(false)
                    pressed = false
                }
            })
        },
        shape = RoundedCornerShape(22.dp),
        color = if (pressed) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, label, modifier = Modifier.size(20.dp))
            Spacer(Modifier.size(4.dp))
            Text(label, fontSize = 13.sp)
        }
    }
}

@Composable
private fun PillButton(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    Surface(
        onClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onClick() },
        modifier = modifier.height(height),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, label, tint = tint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.size(4.dp))
            Text(label, fontSize = 13.sp)
        }
    }
}

@Composable
private fun DPad(onKey: (Key) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val press = { key: Key -> haptics.performHapticFeedback(HapticFeedbackType.LongPress); onKey(key) }
    Surface(Modifier.size(210.dp), shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
            ArrowButton(Icons.Default.KeyboardArrowUp, "Up") { press(Key.UP) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ArrowButton(Icons.Default.KeyboardArrowLeft, "Left") { press(Key.LEFT) }
                Surface(
                    onClick = { press(Key.OK) },
                    modifier = Modifier.size(78.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("OK", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
                ArrowButton(Icons.Default.KeyboardArrowRight, "Right") { press(Key.RIGHT) }
            }
            ArrowButton(Icons.Default.KeyboardArrowDown, "Down") { press(Key.DOWN) }
        }
    }
}

@Composable
private fun ArrowButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(66.dp)) {
        Icon(icon, label, Modifier.size(40.dp))
    }
}
