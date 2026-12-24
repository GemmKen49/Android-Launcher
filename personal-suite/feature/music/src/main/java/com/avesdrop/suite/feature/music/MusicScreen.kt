package com.avesdrop.suite.feature.music

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.avesdrop.suite.core.media.Playlist
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.PlaylistsPage
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.design.PullToReload
import com.avesdrop.suite.core.media.rescanFolders
import android.os.Environment

private val MusicColors = darkColorScheme(
    primary = Color(0xFFA9A9F5),
    onPrimary = Color(0xFF1B1B3A),
    primaryContainer = Color(0xFF51518F),
    background = Color(0xFF15151B),
    onBackground = Color(0xFFD4D4E0),
    surface = Color(0xFF1E1E26),
    onSurface = Color(0xFFD4D4E0),
    surfaceVariant = Color(0xFF25252E),
    onSurfaceVariant = Color(0xFF9A9AAD),
)

private enum class MusicNav(val label: String, @DrawableRes val icon: Int) {
    Songs("Songs", R.drawable.ic_nav_songs),
    Queue("Queue", R.drawable.ic_nav_queue),
    Playlists("Playlists", R.drawable.ic_nav_playlists),
    Editor("Editor", R.drawable.ic_nav_editor),
}

/** What the UI needs to know about the player, refreshed whenever the player reports a change. */
internal data class PlayerSnapshot(
    val playing: Boolean = false,
    val items: List<MediaItem> = emptyList(),
    val index: Int = -1,
    val shuffle: Boolean = false,
    val repeat: Int = Player.REPEAT_MODE_OFF,
)

private fun snapshotOf(player: Player): PlayerSnapshot {
    val count = player.mediaItemCount
    return PlayerSnapshot(
        playing = count > 0 && player.playWhenReady && player.playbackState != Player.STATE_ENDED,
        items = List(count) { player.getMediaItemAt(it) },
        index = if (count == 0) -1 else player.currentMediaItemIndex,
        shuffle = player.shuffleModeEnabled,
        repeat = player.repeatMode,
    )
}

/** Connects to the music service (which starts it if needed). Null until connected. */
@Composable
internal fun rememberMusicController(enabled: Boolean = true): MediaController? {
    val context = LocalContext.current
    var controller by remember { mutableStateOf<MediaController?>(null) }
    DisposableEffect(context, enabled) {
        if (!enabled) {
            controller = null
            onDispose { }
        } else {
            val token = SessionToken(context, ComponentName(context, MusicService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            future.addListener(
                { if (!future.isCancelled) controller = runCatching { future.get() }.getOrNull() },
                ContextCompat.getMainExecutor(context),
            )
            onDispose {
                MediaController.releaseFuture(future)
                controller = null
            }
        }
    }
    return controller
}

@Composable
internal fun rememberSnapshot(controller: MediaController?): PlayerSnapshot {
    var snapshot by remember { mutableStateOf(PlayerSnapshot()) }
    DisposableEffect(controller) {
        if (controller == null) {
            snapshot = PlayerSnapshot()
            onDispose { }
        } else {
            val listener = object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    snapshot = snapshotOf(player)
                }
            }
            controller.addListener(listener)
            snapshot = snapshotOf(controller)
            onDispose { controller.removeListener(listener) }
        }
    }
    return snapshot
}

/** Play or pause; a finished queue starts over. */
internal fun togglePlay(controller: MediaController?, playing: Boolean) {
    if (controller == null) return
    if (playing) {
        controller.pause()
    } else {
        if (controller.playbackState == Player.STATE_ENDED) controller.seekToDefaultPosition(0)
        if (controller.playbackState == Player.STATE_IDLE) controller.prepare()
        controller.play()
    }
}

/** A playlist or album waiting for the answer to "replace the queue, or open a new one?". */
private class PlayAll(val name: String, val items: List<MediaItem>, val start: Int)

@Composable
internal fun MusicScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    resumeTick: Int,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
    openPlayer: Boolean,
    onOpenPlayerHandled: () -> Unit,
) {
    // The Music window is always dark, like the reference design.
    MaterialTheme(colorScheme = MusicColors) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (hasAccess) {
                MusicShell(resumeTick, openRequest, onOpenRequestHandled, openPlayer, onOpenPlayerHandled)
            } else {
                AllFilesAccessScreen("Music", onRequestAccess)
            }
        }
    }
}

@Composable
private fun MusicShell(
    resumeTick: Int,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
    openPlayer: Boolean,
    onOpenPlayerHandled: () -> Unit,
) {
    val context = LocalContext.current
    val controller = rememberMusicController()
    val snapshot = rememberSnapshot(controller)
    var reloadTick by remember { mutableIntStateOf(0) }
    val songs by produceState<List<Song>?>(null, resumeTick, reloadTick) { value = withContext(Dispatchers.IO) { loadSongs(context) } }
    val byPath = remember(songs) { songs.orEmpty().associateBy { it.path } }
    val store = remember { PlaylistStore.get(context, "music") }
    var nav by rememberSaveable { mutableStateOf(MusicNav.Songs) }
    var nowPlaying by rememberSaveable { mutableStateOf(false) }
    var openPlaylist by rememberSaveable { mutableStateOf<String?>(null) }
    val currentPath = snapshot.items.getOrNull(snapshot.index)?.mediaId

    // The playback notification needs this permission on Android 13+.
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // A song sent from another part of the suite (a double tap in Files).
    LaunchedEffect(openRequest, controller) {
        val path = openRequest ?: return@LaunchedEffect
        val connected = controller ?: return@LaunchedEffect
        val file = File(path)
        if (file.isFile) connected.playNow(byPath[path]?.let(::mediaItemFor) ?: mediaItemForFile(file))
        onOpenRequestHandled()
    }

    // The launcher's player was tapped: show the current song full screen.
    LaunchedEffect(openPlayer) {
        if (openPlayer) {
            nowPlaying = true
            onOpenPlayerHandled()
        }
    }

    var asking by remember { mutableStateOf<PlayAll?>(null) }

    fun playAll(name: String, items: List<MediaItem>, start: Int) {
        if (items.isEmpty()) return
        // With nothing queued there is nothing to lose, so no question.
        if (snapshot.items.isEmpty()) {
            QueueManager.playAll(name, items, start, inNewQueue = false)
        } else {
            asking = PlayAll(name, items, start)
        }
    }

    fun playPlaylist(playlist: Playlist, index: Int) {
        val target = playlist.items.getOrNull(index) ?: return
        val existing = playlist.items.filter { File(it).exists() } // a missing file would stop the player
        playAll(playlist.name, mediaItemsForPaths(existing, byPath), existing.indexOf(target).coerceAtLeast(0))
    }

    BackHandler(enabled = nav == MusicNav.Playlists && openPlaylist != null && !nowPlaying) { openPlaylist = null }
    BackHandler(enabled = nowPlaying) { nowPlaying = false }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                Column {
                    if (snapshot.items.isNotEmpty()) MiniPlayer(snapshot, controller) { nowPlaying = true }
                    NavigationBar {
                        MusicNav.entries.forEach { entry ->
                            NavigationBarItem(
                                selected = nav == entry,
                                onClick = { nav = entry },
                                icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                                label = { Text(entry.label) },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                when (nav) {
                    MusicNav.Songs -> PullToReload(
                        onReload = {
                            rescanFolders(context, Environment.DIRECTORY_MUSIC)
                            reloadTick++
                        },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        SongsPage(songs, store, controller, currentPath, active = !nowPlaying) { name, items ->
                            playAll(name, items, 0)
                        }
                    }
                    MusicNav.Queue -> QueuePage(controller, snapshot, store)
                    MusicNav.Editor -> AudioEditorPage(songs)
                    MusicNav.Playlists -> PlaylistsPage(
                        store = store,
                        scrollKey = "music",
                        openId = openPlaylist,
                        onOpenChange = { openPlaylist = it },
                        onPlay = { playlist, index -> playPlaylist(playlist, index) },
                        itemRow = { path -> PlaylistSongRow(path, byPath, currentPath) },
                    )
                }
            }
        }
        if (nowPlaying) NowPlayingScreen(controller, snapshot, byPath, store) { nowPlaying = false }
    }

    asking?.let { request ->
        fun answer(inNewQueue: Boolean) {
            QueueManager.playAll(request.name, request.items, request.start, inNewQueue)
            asking = null
        }
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text("Play \"${request.name}\"") },
            text = { Text("Replace the current queue, or open a new one and keep the current queue?") },
            confirmButton = { TextButton(onClick = { answer(inNewQueue = true) }) { Text("New queue") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { asking = null }) { Text("Cancel") }
                    TextButton(onClick = { answer(inNewQueue = false) }) { Text("Replace") }
                }
            },
        )
    }
}

@Composable
private fun MiniPlayer(snapshot: PlayerSnapshot, controller: MediaController?, onOpen: () -> Unit) {
    val item = snapshot.items.getOrNull(snapshot.index)
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = item?.mediaMetadata?.title?.toString() ?: item?.mediaId?.let { File(it).nameWithoutExtension } ?: "",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                item?.mediaMetadata?.artist?.let {
                    Text(
                        text = it.toString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconAction(CoreR.drawable.ic_s_prev, "Previous") { controller?.seekToPrevious() }
            IconAction(
                if (snapshot.playing) CoreR.drawable.ic_s_pause else CoreR.drawable.ic_s_play,
                if (snapshot.playing) "Pause" else "Play",
            ) { togglePlay(controller, snapshot.playing) }
            IconAction(CoreR.drawable.ic_s_next, "Next") { controller?.seekToNext() }
        }
    }
}
