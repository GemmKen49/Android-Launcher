@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.player

import com.avesdrop.suite.core.prefs.SuitePrefs
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.avesdrop.suite.core.design.SystemBarsHidden
import com.avesdrop.suite.core.media.MediaDetailsScreen
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.SUBTITLE_EXTENSIONS
import com.avesdrop.suite.core.media.findSidecars
import com.avesdrop.suite.core.media.naturalCompare
import com.avesdrop.suite.core.media.sidecarLanguage
import com.avesdrop.suite.core.prefs.LocalAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import com.avesdrop.suite.core.R as CoreR

/** The videos of a tab's queue as player items, where to start, and what the library knows about them. */
private class PreparedQueue(
    val paths: List<String>,
    val items: List<MediaItem>,
    val startIndex: Int,
    val known: Map<String, VideoItem>,
)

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

/** The other videos lying beside [start], for one opened from Files. */
private fun folderPaths(start: File): List<String> =
    start.parentFile?.listFiles { file -> file.isFile && file.extension.lowercase() in VIDEO_EXTENSIONS }
        ?.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        ?.map { it.path }
        .orEmpty()

private fun resolveQueue(context: Context, page: PlayingPage, library: List<VideoItem>): List<String> {
    val src = page.src
    return when {
        src.startsWith("folder:") -> {
            val folderId = src.removePrefix("folder:")
            library.filter { it.folderId == folderId }.sortedWith { a, b -> naturalCompare(a.name, b.name) }.map { it.path }
        }
        src.startsWith("movie:") -> {
            val rest = src.removePrefix("movie:")
            movieSectionPaths(File(rest.substringBefore('|')), rest.substringAfter('|', "Episodes"))
        }
        // Videos picked by hand, played in the order they were picked.
        src.startsWith("list:") || src.startsWith("movielist:") ->
            src.substringAfter(':').split('\n').filter { File(it).exists() }
        src.startsWith("playlist:") ->
            PlaylistStore.get(context, "video").get(src.removePrefix("playlist:"))?.items.orEmpty().filter { File(it).exists() }
        else -> folderPaths(File(page.start))
    }
}

/** Blocking: call off the main thread. */
private fun prepareQueue(context: Context, page: PlayingPage): PreparedQueue {
    val library = loadVideos(context)
    var paths = resolveQueue(context, page, library)
    val wanted = if (page.cur in paths) page.cur else page.start
    if (wanted !in paths) paths = listOf(wanted)
    val listings = HashMap<File, Array<File>?>()
    val items = paths.map { buildVideoItem(File(it), listings) }
    return PreparedQueue(paths, items, paths.indexOf(wanted).coerceAtLeast(0), library.associateBy { it.path })
}

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is android.content.ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}

/** Whether a video can be kept as a bar at the bottom. Films are just closed. */
internal val PlayingPage.minimizable: Boolean get() = !src.startsWith("movie")

/** The playing page: the video, its queue (what it was opened from) and the subtitles paired by name. */
@Composable
internal fun PlayingContent(
    page: PlayingPage,
    focused: Boolean,
    onUpdate: (PlayingPage) -> Unit,
    onBack: () -> Unit,
    onMinimize: (PlayingPage) -> Unit,
    standalone: Boolean = false, // in a window of its own: there is no bar to shrink into
) {
    val context = LocalContext.current
    val latestPage by rememberUpdatedState(page)
    var revision by remember { mutableIntStateOf(0) } // goes up when the file that plays was changed
    val prepared by produceState<PreparedQueue?>(null, page.src, page.start, revision) {
        value = withContext(Dispatchers.IO) { prepareQueue(context, latestPage) }
    }

    val queue = prepared
    if (queue == null) {
        BackHandler(enabled = focused) { if (page.minimizable) onMinimize(page) else onBack() }
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else {
        VideoSurface(queue, page, focused, standalone, onUpdate, onBack, onMinimize, onReload = { revision++ })
    }
}

@Composable
private fun VideoSurface(
    queue: PreparedQueue,
    page: PlayingPage,
    focused: Boolean,
    standalone: Boolean,
    onUpdate: (PlayingPage) -> Unit,
    onBack: () -> Unit,
    onMinimize: (PlayingPage) -> Unit,
    onReload: () -> Unit,
) {
    val context = LocalContext.current
    remember { WatchStore.ensureLoaded(context) }
    val latestPage by rememberUpdatedState(page)
    val latestUpdate by rememberUpdatedState(onUpdate)

    val appearance = LocalAppearance.current
    val scope = rememberCoroutineScope()
    val player = remember(queue) {
        ExoPlayer.Builder(context).build().also { exo ->
            // Subtitle files usually have no language tag, so let such tracks be picked. The setting decides
            // whether they start switched on; the subtitle button switches them either way.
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

    // Set when the page is already dealt with, so that closing the player doesn't write it again.
    val skipSave = remember { BooleanArray(1) }
    val lastDuration = remember { LongArray(1) } // of the video playing now, for the progress of the one just left
    var index by remember(player) { mutableIntStateOf(queue.startIndex) }

    /** Notes the progress and returns the page as it stands. */
    fun snapshot(): PlayingPage {
        val current = queue.paths.getOrNull(player.currentMediaItemIndex) ?: latestPage.cur
        val duration = player.duration
        if (duration > 0) lastDuration[0] = duration
        WatchStore.record(context, current, player.currentPosition, duration)
        return latestPage.copy(cur = current, pos = player.currentPosition.coerceAtLeast(0L), play = false)
    }

    fun save() = latestUpdate(snapshot())

    DisposableEffect(player) {
        skipSave[0] = false
        onDispose {
            if (!skipSave[0]) save()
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

    // With autoplay off, playback stops at the end of each video; play then goes on.
    LaunchedEffect(player, appearance.videoAutoplay) { player.pauseAtEndOfMediaItems = !appearance.videoAutoplay }

    // Leaving the app pauses the video.
    val activity = remember(context) { context.findComponentActivity() }
    DisposableEffect(activity, player) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    /** Back and the button at the top left: a video shrinks to the bar at the bottom, a film closes. */
    fun leave() {
        player.pause()
        val now = snapshot()
        skipSave[0] = true
        if (now.minimizable) onMinimize(now) else onBack()
    }
    BackHandler(enabled = focused) { leave() }

    var error by remember(player) { mutableStateOf<String?>(null) }
    var wide by remember(player) { mutableStateOf(false) }
    var tracks by remember(player) { mutableStateOf(Tracks.EMPTY) }
    // The screen stays on while a video is playing or buffering, and may sleep when it is paused or over.
    var keepAwake by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                keepAwake = player.playWhenReady &&
                    (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)
            }

            override fun onTracksChanged(changed: Tracks) {
                tracks = changed
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                index = player.currentMediaItemIndex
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
                        WatchStore.record(context, leftPath, oldPosition.positionMs, lastDuration[0])
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    queue.paths.getOrNull(player.currentMediaItemIndex)?.let { WatchStore.markWatched(context, it) }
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
                    wide = width > height
                }
            }

            override fun onPlayerError(playbackError: PlaybackException) {
                error = playbackError.message ?: "This file can't be played"
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Filling the screen and turning it.
    var rotation by remember { mutableStateOf(Rotation.load(context)) }
    var fill by rememberSaveable { mutableStateOf(false) }
    var upright by rememberSaveable { mutableStateOf(false) } // the phone is sideways, but the page was asked for
    val sideways = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val full = fill || (rotation == Rotation.Phone && sideways && !upright)
    val controls = remember { mutableStateOf(false) } // the video starts with nothing over it
    var infoOpen by rememberSaveable { mutableStateOf(false) }
    var mediaInfo by remember { mutableStateOf<PlayRequest?>(null) }

    RequestOrientation(
        when {
            rotation == Rotation.Phone && !upright -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            !fill -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            rotation == Rotation.Video ->
                if (wide && appearance.videoAutoRotate) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
            else -> rotation.screen
        },
    )
    SystemBarsHidden(full && appearance.viewerImmersive && !controls.value)

    val path = queue.paths.getOrNull(index) ?: page.cur
    val title = File(path).nameWithoutExtension

    Column(
        Modifier
            .fillMaxSize()
            .background(if (full) Color.Black else MaterialTheme.colorScheme.surface)
            .then(if (!full) Modifier.windowInsetsPadding(WindowInsets.systemBars) else Modifier),
    ) {
        VideoStage(
            player = player,
            controls = controls,
            tracks = tracks,
            queueSize = queue.paths.size,
            index = index,
            seekSeconds = appearance.seekSeconds,
            keepAwake = keepAwake,
            error = error,
            minimizable = page.minimizable && !standalone,
            rotation = rotation,
            autoplay = appearance.videoAutoplay,
            onAutoplay = { on ->
                scope.launch { SuitePrefs.get(context).setAppearance(appearance.copy(videoAutoplay = on)) }
            },
            full = full,
            onLeave = ::leave,
            onRotation = { picked ->
                rotation = picked
                Rotation.save(context, picked)
                upright = false
                // A fixed angle means turn now, which only shows with the video filling the screen.
                if (picked != Rotation.Video && picked != Rotation.Phone) fill = true
            },
            onFill = {
                if (full) {
                    fill = false
                    if (sideways) upright = true
                } else {
                    fill = true
                    upright = false
                }
            },
            onMediaInfo = {
                val file = File(path)
                mediaInfo = PlayRequest(Uri.fromFile(file), file.name, file)
            },
            modifier = if (full) {
                Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars)
            } else {
                Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            },
        )

        if (!full) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp).clickable { infoOpen = !infoOpen }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        painterResource(if (infoOpen) CoreR.drawable.ic_s_up else CoreR.drawable.ic_s_down),
                        contentDescription = if (infoOpen) "Hide details" else "Show details",
                    )
                }
            }
            if (infoOpen) {
                val shown = File(path)
                MediaDetailsScreen(
                    shown,
                    Modifier.weight(1f).fillMaxWidth(),
                    onChanged = { now ->
                        if (now.path != shown.path) {
                            PlaylistStore.get(context, "video").replacePath(shown.path, now.path)
                            WatchStore.replacePath(context, shown.path, now.path)
                        }
                        // The player still holds the old file: it is opened again where it was.
                        player.pause()
                        val at = snapshot()
                        val start = if (at.start == shown.path) now.path else at.start
                        val cur = if (at.cur == shown.path) now.path else at.cur
                        skipSave[0] = true
                        latestUpdate(at.copy(start = start, cur = cur))
                        onReload()
                    },
                )
            } else if (page.src.startsWith("movie:")) {
                MovieStrips(
                    folder = File(page.src.removePrefix("movie:").substringBefore('|')),
                    current = path,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { section, file ->
                    val picked = file.file.path
                    val here = queue.paths.indexOf(picked)
                    if (here >= 0) {
                        if (here != player.currentMediaItemIndex) {
                            player.seekTo(here, 0L)
                            player.play()
                        }
                    } else {
                        // Another strip: its videos become the queue.
                        player.pause()
                        val left = snapshot()
                        skipSave[0] = true
                        val src = "movie:" + section.folder.path + "|" + section.title
                        latestUpdate(left.copy(src = src, start = picked, cur = picked, pos = 0L, play = true))
                    }
                }
            } else {
                QueueList(queue, index, Modifier.weight(1f).fillMaxWidth()) { picked ->
                    if (picked != player.currentMediaItemIndex) {
                        player.seekTo(picked, 0L)
                        player.play()
                    }
                }
            }
        }
    }

    mediaInfo?.let { request -> PlayerInfoDialog(request, player.currentTracks) { mediaInfo = null } }
}

/** The film's seasons, extras and recaps under its video, the one playing filled in. */
@Composable
private fun MovieStrips(
    folder: File,
    current: String,
    modifier: Modifier,
    onPick: (MovieSection, MovieFile) -> Unit,
) {
    val sections by produceState(emptyList<MovieSection>(), folder.path) {
        value = withContext(Dispatchers.IO) { movieStrips(folder) }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(bottom = 24.dp)) {
        items(sections, key = { it.folder.path + "|" + it.title }) { section ->
            SectionStrip(section, current, selected = emptyList(), onClick = { onPick(section, it) })
        }
    }
}

@Composable
private fun QueueList(queue: PreparedQueue, current: Int, modifier: Modifier, onPick: (Int) -> Unit) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = current)
    LazyColumn(modifier, state = state) {
        itemsIndexed(queue.paths) { index, path ->
            val video = queue.known[path]
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(if (index == current) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable { onPick(index) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val thumb = Modifier.width(96.dp).height(54.dp)
                if (video != null) VideoThumb(video, thumb) else Box(thumb.background(Color.DarkGray))
                Column(Modifier.weight(1f)) {
                    Text(
                        File(path).nameWithoutExtension,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val duration = video?.durationMs ?: WatchStore.get(path)?.durationMs
                    if (duration != null && duration > 1) {
                        Text(
                            durationText(duration),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
