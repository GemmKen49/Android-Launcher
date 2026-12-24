@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.player

import android.content.Context
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.avesdrop.suite.core.design.ScreenOrientation
import com.avesdrop.suite.core.design.SystemBarsHidden
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.prefs.LocalAppearance
import com.avesdrop.suite.core.media.SUBTITLE_EXTENSIONS
import com.avesdrop.suite.core.media.findSidecars
import com.avesdrop.suite.core.media.sidecarLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** The videos of a tab's queue as player items, and where to start. */
private class PreparedQueue(val paths: List<String>, val items: List<MediaItem>, val startIndex: Int)

private fun subtitleMime(extension: String): String = when (extension.lowercase()) {
    "srt" -> MimeTypes.APPLICATION_SUBRIP
    "vtt" -> MimeTypes.TEXT_VTT
    else -> MimeTypes.TEXT_SSA // .ass and .ssa
}

/**
 * One video as a player item, with the subtitle files that sit next to it attached (video-1.webm picks up
 * video-1.srt). The first one found, SRT before the other formats, is switched on by default.
 */
private fun buildVideoItem(file: File, listings: MutableMap<File, Array<File>?>): MediaItem {
    val folder = file.parentFile
    val siblings = if (folder == null) null else listings.getOrPut(folder) { folder.listFiles() }
    val subtitles = findSidecars(file, SUBTITLE_EXTENSIONS, siblings).mapIndexed { index, subtitle ->
        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(subtitle))
            .setMimeType(subtitleMime(subtitle.extension))
            .setLanguage(sidecarLanguage(file, subtitle))
            .setLabel(subtitle.name)
            .setSelectionFlags(if (index == 0) C.SELECTION_FLAG_DEFAULT else 0)
            .build()
    }
    return MediaItem.Builder()
        .setMediaId(file.path)
        .setUri(Uri.fromFile(file))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(file.nameWithoutExtension).build())
        .setSubtitleConfigurations(subtitles)
        .build()
}

private fun resolveQueue(context: Context, src: String): List<String> = when {
    src.startsWith("folder:") -> {
        val folderId = src.removePrefix("folder:")
        loadVideos(context).filter { it.folderId == folderId }
            .sortedWith { a, b -> com.avesdrop.suite.core.media.naturalCompare(a.name, b.name) }
            .map { it.path }
    }
    src.startsWith("movie:") -> {
        val rest = src.removePrefix("movie:")
        movieSectionPaths(File(rest.substringBefore('|')), rest.substringAfter('|', "Episodes"))
    }
    src.startsWith("playlist:") ->
        PlaylistStore.get(context, "video").get(src.removePrefix("playlist:"))?.items.orEmpty().filter { File(it).exists() }
    else -> emptyList()
}

/** Blocking: call off the main thread. */
private fun prepareQueue(context: Context, page: PlayingPage): PreparedQueue {
    var paths = resolveQueue(context, page.src)
    val wanted = if (page.cur in paths) page.cur else page.start
    if (wanted !in paths) paths = listOf(page.start)
    val listings = HashMap<File, Array<File>?>()
    val items = paths.map { buildVideoItem(File(it), listings) }
    return PreparedQueue(paths, items, paths.indexOf(wanted).coerceAtLeast(0))
}

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is android.content.ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}

/**
 * A playing tab: the video, its queue (the folder or playlist it was opened from) and the subtitles paired by name.
 * [insets] = the tab fills the whole window, so it keeps clear of the system bars itself.
 */
@Composable
internal fun PlayingContent(
    page: PlayingPage,
    focused: Boolean,
    insets: Boolean,
    onUpdate: (PlayingPage) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val latestPage by rememberUpdatedState(page)
    val prepared by produceState<PreparedQueue?>(null, page.src, page.start) {
        value = withContext(Dispatchers.IO) { prepareQueue(context, latestPage) }
    }

    // Set when leaving the player, so closing it doesn't save the playing page over the library page.
    val leaving = remember { BooleanArray(1) }
    BackHandler(enabled = focused) {
        leaving[0] = true
        onBack()
    }

    val queue = prepared
    if (queue == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else {
        VideoSurface(queue, page, insets, leaving, onUpdate, onBack)
    }
}

@Composable
private fun VideoSurface(
    queue: PreparedQueue,
    page: PlayingPage,
    insets: Boolean,
    leaving: BooleanArray,
    onUpdate: (PlayingPage) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    remember { WatchStore.ensureLoaded(context) }
    val latestPage by rememberUpdatedState(page)
    val latestUpdate by rememberUpdatedState(onUpdate)

    val appearance = LocalAppearance.current
    val player = remember(queue) {
        ExoPlayer.Builder(context)
            .setSeekBackIncrementMs(appearance.seekSeconds * 1000L)
            .setSeekForwardIncrementMs(appearance.seekSeconds * 1000L)
            .build().also { exo ->
            // Subtitle files usually have no language tag, so let such tracks be picked. The setting decides
            // whether they start switched on; the subtitle button in the controls switches them either way.
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setSelectUndeterminedTextLanguage(true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !appearance.subtitlesDefaultOn)
                .build()
            // Where this tab was, or else where this video was left the last time.
            val startAt = if (latestPage.pos > 0) latestPage.pos else WatchStore.resumeFrom(queue.paths[queue.startIndex])
            exo.setMediaItems(queue.items, queue.startIndex, startAt)
            exo.prepare()
            exo.playWhenReady = latestPage.play
        }
    }

    var lastDuration = 0L // of the video playing now, for the progress of the one that just ended

    fun save() {
        val current = queue.paths.getOrNull(player.currentMediaItemIndex) ?: latestPage.cur
        val duration = player.duration
        if (duration > 0) lastDuration = duration
        WatchStore.record(context, current, player.currentPosition, duration)
        latestUpdate(latestPage.copy(cur = current, pos = player.currentPosition.coerceAtLeast(0L), play = false))
    }

    DisposableEffect(player) {
        onDispose {
            if (!leaving[0]) save()
            player.release()
        }
    }
    LaunchedEffect(player) {
        if (latestPage.play) latestUpdate(latestPage.copy(play = false)) // a restored tab starts paused
        while (true) {
            delay(5000)
            if (player.isPlaying) save()
        }
    }

    // Leaving the app pauses the video.
    val activity = remember(context) { context.findComponentActivity() }
    DisposableEffect(activity, player) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    var error by remember(player) { mutableStateOf<String?>(null) }
    var title by remember(player) { mutableStateOf(File(queue.paths[queue.startIndex]).name) }
    // Screen turning: a video fits itself (if the setting is on) until Rotate is pressed.
    var autoLandscape by remember(player) { mutableStateOf<Boolean?>(null) }
    var manualLandscape by remember(player) { mutableStateOf<Boolean?>(null) }
    // The screen stays on while a video is playing or buffering, and may sleep when it is paused or over.
    var keepAwake by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                keepAwake = player.playWhenReady &&
                    (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                title = File(mediaItem?.mediaId ?: "").name
                error = null
                // Moving to another video (next, previous, or the next one starting) continues where that one was left.
                val id = mediaItem?.mediaId
                if (id != null && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                    val resume = WatchStore.resumeFrom(id)
                    if (resume > 0) player.seekTo(resume)
                }
                save()
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                // The video that was just left: finished (watched) or stopped part-way.
                val leftPath = oldPosition.mediaItem?.mediaId
                if (leftPath != null && oldPosition.mediaItemIndex != newPosition.mediaItemIndex) {
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                        WatchStore.markWatched(context, leftPath)
                    } else {
                        WatchStore.record(context, leftPath, oldPosition.positionMs, lastDuration)
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    queue.paths.getOrNull(player.currentMediaItemIndex)?.let { WatchStore.markWatched(context, it) }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val turned = videoSize.unappliedRotationDegrees % 180 != 0
                    val width = if (turned) videoSize.height else videoSize.width
                    val height = if (turned) videoSize.width else videoSize.height
                    autoLandscape = width > height
                }
            }

            override fun onPlayerError(playbackError: PlaybackException) {
                error = playbackError.message ?: "This file can't be played"
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // The video starts focused: no controls until the screen is tapped.
    var barVisible by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var infoRequest by remember { mutableStateOf<PlayRequest?>(null) }
    val white = ButtonDefaults.textButtonColors(contentColor = Color.White)
    val many = queue.paths.size > 1
    val landscape = manualLandscape ?: (appearance.videoAutoRotate && autoLandscape == true)
    if (insets) {
        // Only when the player fills the window; in split view the window stays as it is.
        ScreenOrientation(landscape)
        SystemBarsHidden(appearance.viewerImmersive && !barVisible)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    setShowNextButton(many)
                    setShowPreviousButton(many)
                    setShowSubtitleButton(true)
                    controllerAutoShow = false
                    hideController()
                    // The explicit type picks this overload (a bare lambda would be ambiguous with the deprecated one).
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { visibility -> barVisible = visibility == View.VISIBLE },
                    )
                }
            },
            update = { view ->
                view.player = player
                view.keepScreenOn = keepAwake
            },
            modifier = Modifier.fillMaxSize().then(if (insets) Modifier.windowInsetsPadding(WindowInsets.navigationBars) else Modifier),
        )

        error?.let { message ->
            Text(
                text = "Can't play this file\n$message",
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }

        // An error shows the bar too, so there is a visible way back.
        if (barVisible || error != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.5f))
                    .then(if (insets) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The triple dot is the leftmost: Info and Rotate live in it.
                Box {
                    TextButton(onClick = { menuOpen = true }, colors = white) { Text("⋮", fontSize = 22.sp) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Info") },
                            onClick = {
                                menuOpen = false
                                val path = queue.paths.getOrNull(player.currentMediaItemIndex) ?: latestPage.cur
                                val file = File(path)
                                infoRequest = PlayRequest(Uri.fromFile(file), file.name, file)
                                showInfo = true
                            },
                        )
                        if (insets) {
                            DropdownMenuItem(
                                text = { Text("Rotate screen") },
                                onClick = {
                                    menuOpen = false
                                    manualLandscape = !landscape
                                },
                            )
                        }
                    }
                }
                TextButton(
                    onClick = {
                        leaving[0] = true
                        onBack()
                    },
                    colors = white,
                ) { Text("‹ Back") }
                Text(
                    text = title,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    val request = infoRequest
    if (showInfo && request != null) PlayerInfoDialog(request, player.currentTracks) { showInfo = false }
}
