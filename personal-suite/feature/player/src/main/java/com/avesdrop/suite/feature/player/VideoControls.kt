@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.player

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import com.avesdrop.suite.core.R as CoreR

/** How the screen is turned for a video. [screen] is what is asked of the system for the fixed ones. */
internal enum class Rotation(val label: String, val screen: Int) {
    Video("Video shape", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
    Phone("Follow phone", ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR),
    Degrees0("0°", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
    Degrees90("90°", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
    Degrees180("180°", ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT),
    Degrees270("270°", ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
    ;

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("player_ui", Context.MODE_PRIVATE)

        fun load(context: Context): Rotation = entries.firstOrNull { it.name == prefs(context).getString("rotation", null) } ?: Video

        fun save(context: Context, rotation: Rotation) = prefs(context).edit().putString("rotation", rotation.name).apply()
    }
}

private tailrec fun Context.activity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** Turns the screen while this is shown; the app goes back to upright afterwards. */
@Composable
internal fun RequestOrientation(orientation: Int) {
    val context = LocalContext.current
    val activity = remember(context) { context.activity() }
    LaunchedEffect(activity, orientation) { activity?.requestedOrientation = orientation }
    DisposableEffect(activity) {
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
    }
}

private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private const val HIDE_AFTER_MS = 3500L
private const val PILL_MS = 800L
private const val SKIP_MS = 1000L // single taps keep skipping for this long after the last skip

private fun speedText(speed: Float): String = "×" + speed.toString().removeSuffix(".0")

private enum class GearPage { Main, Speed, Rotate, Subtitles, Audio }

/**
 * The picture and its controls. A tap shows or hides them; a double tap on the left or right skips; holding there
 * plays slower or faster until let go.
 */
@Composable
internal fun VideoStage(
    player: ExoPlayer,
    controls: MutableState<Boolean>,
    tracks: Tracks,
    queueSize: Int,
    index: Int,
    seekSeconds: Int,
    keepAwake: Boolean,
    error: String?,
    minimizable: Boolean,
    rotation: Rotation,
    autoplay: Boolean,
    onAutoplay: (Boolean) -> Unit,
    full: Boolean,
    onLeave: () -> Unit,
    onRotation: (Rotation) -> Unit,
    onFill: () -> Unit,
    onMediaInfo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var playing by remember(player) { mutableStateOf(player.playWhenReady) }
    var ended by remember(player) { mutableStateOf(false) }
    var position by remember(player) { mutableLongStateOf(0L) }
    var duration by remember(player) { mutableLongStateOf(0L) }
    var speed by remember(player) { mutableFloatStateOf(1f) } // the one picked in the menu
    var captions by remember(player) {
        mutableStateOf(C.TRACK_TYPE_TEXT !in player.trackSelectionParameters.disabledTrackTypes)
    }
    var dragged by remember(player) { mutableStateOf<Float?>(null) }
    var menu by remember { mutableStateOf<GearPage?>(null) }
    var pill by remember(player) { mutableStateOf<String?>(null) }
    var skipped by remember(player) { mutableIntStateOf(0) } // seconds, while the pill adds them up
    var holding by remember(player) { mutableStateOf(false) }
    var touches by remember { mutableIntStateOf(0) } // restarts the wait before the controls hide
    val scope = rememberCoroutineScope()

    LaunchedEffect(player) {
        while (true) {
            playing = player.playWhenReady
            ended = player.playbackState == Player.STATE_ENDED
            position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.coerceAtLeast(0L)
            delay(200)
        }
    }
    LaunchedEffect(controls.value, playing, ended, menu, dragged == null, touches) {
        if (controls.value && playing && !ended && menu == null && dragged == null) {
            delay(HIDE_AFTER_MS)
            controls.value = false
        }
    }
    LaunchedEffect(pill, skipped, holding) {
        if (pill != null && !holding) {
            delay(if (skipped != 0) SKIP_MS else PILL_MS)
            pill = null
            skipped = 0
        }
    }

    fun skip(seconds: Int) {
        val target = (player.currentPosition + seconds * 1000L).coerceAtLeast(0L)
        player.seekTo(if (player.duration > 0) target.coerceAtMost(player.duration) else target)
        // Taps one after another in the same direction show what they add up to.
        skipped = if (skipped != 0 && (skipped > 0) == (seconds > 0)) skipped + seconds else seconds
        pill = if (skipped > 0) "+$skipped" else "$skipped"
    }

    val textTracks = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
    val audioTracks = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }

    fun showCaptions(group: Tracks.Group?) {
        val builder = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        if (group != null) builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
        player.trackSelectionParameters = builder.build()
        captions = true
    }

    fun hideCaptions() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        captions = false
    }

    Box(modifier.background(Color.Black)) {
        AndroidView(
            factory = { context -> PlayerView(context).apply { useController = false } },
            update = { view ->
                view.player = player
                view.keepScreenOn = keepAwake
            },
            modifier = Modifier.fillMaxSize(),
        )

        // The gestures, under the buttons so that those come first.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(player, seekSeconds) {
                    var waiting: Job? = null // a first tap that may still become a double tap

                    /** -1 for the left third, 1 for the right third, 0 for the middle. */
                    fun side(x: Float): Int = when {
                        x < size.width / 3f -> -1
                        x > size.width * 2f / 3f -> 1
                        else -> 0
                    }

                    awaitEachGesture {
                        val down = awaitFirstDown()
                        var lifted = false
                        var held = false
                        try {
                            withTimeout(viewConfiguration.longPressTimeoutMillis) {
                                lifted = waitForUpOrCancellation()?.also { it.consume() } != null
                            }
                        } catch (_: PointerEventTimeoutCancellationException) {
                            held = true
                        }
                        val at = side(down.position.x)
                        if (held) {
                            if (at == 0) {
                                waitForUpOrCancellation()
                            } else {
                                waiting?.cancel()
                                waiting = null
                                val faster = if (at < 0) 0.5f else 2f
                                holding = true
                                skipped = 0
                                player.setPlaybackSpeed(faster)
                                pill = speedText(faster)
                                try {
                                    waitForUpOrCancellation()?.consume()
                                } finally {
                                    holding = false
                                    player.setPlaybackSpeed(speed)
                                    pill = null
                                }
                            }
                        } else if (lifted) {
                            val first = waiting?.takeIf { it.isActive }
                            when {
                                // Already skipping this way: every further tap skips at once.
                                at != 0 && skipped != 0 && (skipped > 0) == (at > 0) -> {
                                    first?.cancel()
                                    waiting = null
                                    skip(at * seekSeconds)
                                }
                                first != null -> {
                                    first.cancel()
                                    waiting = null
                                    if (at != 0) skip(at * seekSeconds) else controls.value = !controls.value
                                }
                                else -> waiting = scope.launch {
                                    delay(viewConfiguration.doubleTapTimeoutMillis)
                                    controls.value = !controls.value
                                }
                            }
                        }
                    }
                },
        )

        error?.let { message ->
            Text(
                text = "Can't play this file\n$message",
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }

        // An error shows the buttons too, so there is a visible way out.
        if (controls.value || error != null) {
            val top = if (full) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier
            Row(Modifier.align(Alignment.TopStart).fillMaxWidth().then(top).padding(4.dp)) {
                ControlButton(
                    if (minimizable) CoreR.drawable.ic_s_down else CoreR.drawable.ic_s_back,
                    if (minimizable) "Minimize" else "Close",
                    onClick = onLeave,
                )
                Spacer(Modifier.weight(1f))
                ControlButton(
                    CoreR.drawable.ic_s_captions,
                    if (captions) "Hide subtitles" else "Show subtitles",
                    enabled = textTracks.isNotEmpty(),
                    faded = !captions,
                ) {
                    touches++
                    if (captions) hideCaptions() else showCaptions(null)
                }
                Box {
                    ControlButton(CoreR.drawable.ic_s_settings, "Player settings") { menu = GearPage.Main }
                    PlainMenu(expanded = menu != null, onDismiss = { menu = null }) {
                        when (menu) {
                            GearPage.Main -> {
                                MenuEntry("Playback speed: " + speedText(speed)) { menu = GearPage.Speed }
                                MenuEntry("Autoplay next: " + if (autoplay) "On" else "Off") { onAutoplay(!autoplay) }
                                MenuEntry("Rotation: " + rotation.label) { menu = GearPage.Rotate }
                                if (textTracks.isNotEmpty()) MenuEntry("Subtitles") { menu = GearPage.Subtitles }
                                if (audioTracks.size > 1) MenuEntry("Audio track") { menu = GearPage.Audio }
                                MenuEntry("Media info") {
                                    menu = null
                                    onMediaInfo()
                                }
                            }
                            GearPage.Speed -> SPEEDS.forEach { choice ->
                                MenuEntry(speedText(choice), choice == speed) {
                                    speed = choice
                                    player.setPlaybackSpeed(choice)
                                    menu = null
                                }
                            }
                            GearPage.Rotate -> Rotation.entries.forEach { choice ->
                                MenuEntry(choice.label, choice == rotation) {
                                    onRotation(choice)
                                    menu = null
                                }
                            }
                            GearPage.Subtitles -> {
                                MenuEntry("Off", !captions) {
                                    hideCaptions()
                                    menu = null
                                }
                                textTracks.forEachIndexed { number, group ->
                                    val format = group.getTrackFormat(0)
                                    MenuEntry(format.label ?: format.language ?: "Subtitles ${number + 1}", captions && group.isSelected) {
                                        showCaptions(group)
                                        menu = null
                                    }
                                }
                            }
                            GearPage.Audio -> audioTracks.forEachIndexed { number, group ->
                                val format = group.getTrackFormat(0)
                                MenuEntry(format.label ?: format.language ?: "Audio ${number + 1}", group.isSelected) {
                                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
                                        .build()
                                    menu = null
                                }
                            }
                            null -> Unit
                        }
                    }
                }
            }

            Row(
                Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ControlButton(CoreR.drawable.ic_s_prev, "Previous", enabled = index > 0) {
                    touches++
                    player.seekToPreviousMediaItem()
                }
                val pause = playing && !ended
                ControlButton(
                    if (pause) CoreR.drawable.ic_s_pause else CoreR.drawable.ic_s_play,
                    if (pause) "Pause" else "Play",
                    size = 56,
                ) {
                    touches++
                    if (pause) {
                        player.pause()
                    } else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                        player.play()
                    }
                    playing = !pause
                    ended = false
                }
                ControlButton(CoreR.drawable.ic_s_next, "Next", enabled = index < queueSize - 1) {
                    touches++
                    player.seekToNextMediaItem()
                }
            }

            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val shown = dragged?.let { (it * duration).toLong() } ?: position
                    Surface(color = Color.Black.copy(alpha = 0.5f), shape = RoundedCornerShape(50)) {
                        Text(
                            durationText(shown) + " / " + durationText(duration),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    ControlButton(
                        if (full) CoreR.drawable.ic_s_fullscreen_exit else CoreR.drawable.ic_s_fullscreen,
                        if (full) "Leave full screen" else "Full screen",
                        onClick = onFill,
                    )
                }
                Slider(
                    value = dragged ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                    onValueChange = { dragged = it },
                    onValueChangeFinished = {
                        dragged?.let {
                            position = (it * duration).toLong()
                            player.seekTo(position)
                        }
                        dragged = null
                    },
                    enabled = duration > 0,
                    modifier = Modifier.fillMaxWidth().height(32.dp),
                )
            }
        }

        pill?.let { text ->
            Surface(
                color = Color.Black.copy(alpha = 0.6f),
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .then(if (full) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
                    .padding(top = 12.dp),
            ) {
                Text(text, color = Color.White, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
        }
    }
}

/** A menu under its button that appears and goes at once, without the stock menu's animation. */
@Composable
private fun PlainMenu(expanded: Boolean, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (!expanded) return
    val below = with(LocalDensity.current) { 48.dp.roundToPx() }
    Popup(
        alignment = Alignment.TopEnd,
        offset = IntOffset(0, below),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(shape = RoundedCornerShape(8.dp), tonalElevation = 3.dp, shadowElevation = 6.dp) {
            Column(
                Modifier
                    .width(IntrinsicSize.Max)
                    .widthIn(min = 160.dp, max = 280.dp)
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun MenuEntry(text: String, chosen: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text) },
        trailingIcon = if (chosen) {
            { Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Chosen") }
        } else {
            null
        },
        onClick = onClick,
    )
}

/** A white icon on a dim disc, readable over any picture. */
@Composable
private fun ControlButton(
    @DrawableRes icon: Int,
    label: String,
    enabled: Boolean = true,
    faded: Boolean = false,
    size: Int = 40,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size((size + 8).dp),
    ) {
        Surface(color = Color.Black.copy(alpha = 0.4f), shape = RoundedCornerShape(50), modifier = Modifier.size(size.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(icon),
                    contentDescription = label,
                    tint = Color.White.copy(alpha = if (!enabled || faded) 0.4f else 1f),
                    modifier = Modifier.size((size * 3 / 5).dp),
                )
            }
        }
    }
}
