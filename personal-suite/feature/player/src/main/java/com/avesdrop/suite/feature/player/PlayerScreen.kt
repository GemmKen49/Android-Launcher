package com.avesdrop.suite.feature.player

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.media.NamePromptDialog
import com.avesdrop.suite.core.media.Playlist
import com.avesdrop.suite.core.media.PlaylistSelection
import kotlinx.coroutines.launch
import com.avesdrop.suite.core.storage.RecentOpened
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.PlaylistsPage
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.avesdrop.suite.core.R as CoreR
import java.util.Locale
import com.avesdrop.suite.core.design.PullToReload
import com.avesdrop.suite.core.design.EmptyMessage
import com.avesdrop.suite.core.design.rememberKeptListState
import com.avesdrop.suite.core.media.rescanFolders
import android.os.Environment
import androidx.compose.runtime.mutableIntStateOf

private enum class PlayerNav(val label: String, @DrawableRes val icon: Int) {
    Videos("Videos", R.drawable.ic_nav_videos),
    Movies("Movies", R.drawable.ic_nav_movies),
    Playlists("Playlists", CoreR.drawable.ic_s_playlist_add),
}

private fun rootPage(nav: PlayerNav): LibraryPage = when (nav) {
    PlayerNav.Videos -> LibraryPage()
    PlayerNav.Movies -> LibraryPage(view = "movies", label = "Movies")
    PlayerNav.Playlists -> LibraryPage(view = "playlists", label = "Playlists")
}

/** What the bar at the top calls [page]. */
private fun heading(page: LibraryPage): String =
    if (page.view == "folders" && page.folder == null) "Folders" else page.label

@Composable
internal fun PlayerScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
) {
    if (hasAccess) {
        PlayerShell(openRequest, onOpenRequestHandled)
    } else {
        AllFilesAccessScreen("Videos", onRequestAccess)
    }
}

/**
 * The side bar chooses between folders, films and playlists, each of which remembers where it was. A playing video
 * fills the window.
 */
@Composable
private fun PlayerShell(openRequest: String?, onOpenRequestHandled: () -> Unit) {
    val context = LocalContext.current
    // Kept in storage, so that closing the window keeps the place, and where a video was.
    val prefs = remember { context.getSharedPreferences("player_ui", Context.MODE_PRIVATE) }
    var nav by remember {
        mutableStateOf(PlayerNav.entries.firstOrNull { it.name == prefs.getString("nav", null) } ?: PlayerNav.Videos)
    }
    val pages = remember {
        mutableStateMapOf<PlayerNav, String>().apply {
            for (entry in PlayerNav.entries) put(entry, prefs.getString("page_" + entry.name, null) ?: rootPage(entry).encode())
        }
    }
    // The one minimized video, as its page; opening another video replaces it.
    var minimized by rememberSaveable { mutableStateOf<String?>(null) }
    // Goes up when a video is sent in from outside, so that the one it replaces can't write over it.
    var generation by remember { mutableIntStateOf(0) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    fun show(entry: PlayerNav) {
        nav = entry
        prefs.edit().putString("nav", entry.name).apply()
    }

    fun setPage(entry: PlayerNav, page: PlayerPage) {
        val encoded = page.encode()
        pages[entry] = encoded
        prefs.edit().putString("page_" + entry.name, encoded).apply()
    }

    // Another part of the suite asked for a video (a double tap in Files).
    LaunchedEffect(openRequest) {
        val path = openRequest ?: return@LaunchedEffect
        generation++
        show(PlayerNav.Videos)
        minimized = null
        setPage(PlayerNav.Videos, PlayingPage("file", path, path, 0L, true, LibraryPage()))
        onOpenRequestHandled()
    }

    val current = nav
    val page = decodePage(pages[current].orEmpty())

    ModalNavigationDrawer(
        drawerState = drawer,
        // Only to swipe it away: a swipe to open would fight with the strips that scroll sideways.
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            ModalDrawerSheet(Modifier.width(260.dp)) {
                IconAction(CoreR.drawable.ic_s_close, "Close side bar", Modifier.padding(4.dp)) { scope.launch { drawer.close() } }
                PlayerNav.entries.forEach { entry ->
                    NavigationDrawerItem(
                        label = { Text(entry.label) },
                        icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                        selected = entry == current,
                        onClick = {
                            show(entry)
                            scope.launch { drawer.close() }
                        },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
        },
    ) {
        if (page is PlayingPage) {
            val shown = generation
            key(current, shown) {
                PlayingContent(
                    page = page,
                    focused = true,
                    onUpdate = { if (generation == shown) setPage(current, it) },
                    onBack = { setPage(current, page.back) },
                    onMinimize = { now ->
                        minimized = now.encode()
                        setPage(current, now.back)
                    },
                )
            }
        } else if (page is LibraryPage) {
            Scaffold(
                topBar = {
                    Row(
                        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconAction(CoreR.drawable.ic_s_menu, "Open side bar") { scope.launch { drawer.open() } }
                        Text(
                            heading(page),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(start = 8.dp),
                        )
                    }
                },
                bottomBar = {
                    Box(Modifier.navigationBarsPadding()) {
                        val waiting = minimized?.let { decodePage(it) as? PlayingPage }
                        if (current != PlayerNav.Movies && waiting != null) {
                            MiniVideoBar(
                                page = waiting,
                                onExpand = {
                                    // Back will return to where things are now.
                                    setPage(current, waiting.copy(back = page, play = false))
                                    minimized = null
                                },
                                onClose = { minimized = null },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.padding(padding).fillMaxSize()) {
                    key(current) {
                        LibraryContent(
                            page = page,
                            focused = true,
                            onChange = { setPage(current, it) },
                            onRenamed = { old, now ->
                                val waiting = minimized?.let { decodePage(it) as? PlayingPage }
                                if (waiting != null) {
                                    minimized = waiting.copy(
                                        start = if (waiting.start == old) now else waiting.start,
                                        cur = if (waiting.cur == old) now else waiting.cur,
                                    ).encode()
                                }
                            },
                            onPlay = { src, path ->
                                RecentOpened.record(context, path)
                                if (!src.startsWith("movie")) minimized = null
                                setPage(current, PlayingPage(src, path, path, 0L, true, page))
                            },
                        )
                    }
                }
            }
        }
    }
    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
}

// ---------------------------------------------------------------------------------------------------------------
// Library
// ---------------------------------------------------------------------------------------------------------------

private fun sizeText(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) String.format(Locale.ROOT, "%.1f GB", mb / 1024) else String.format(Locale.ROOT, "%.0f MB", mb)
}

private fun rootLabel(page: LibraryPage): String = if (page.view == "playlists") "Playlists" else "Videos"

@Composable
private fun LibraryContent(
    page: LibraryPage,
    focused: Boolean,
    onChange: (LibraryPage) -> Unit,
    onRenamed: (String, String) -> Unit,
    onPlay: (src: String, path: String) -> Unit,
) {
    if (page.view == "movies") {
        MoviesContent(page, focused, onChange, onPlay, onRenamed)
        return
    }
    val context = LocalContext.current
    val store = remember { PlaylistStore.get(context, "video") }
    var reloadTick by remember { mutableIntStateOf(0) }
    val videos by produceState<List<VideoItem>?>(null, reloadTick) { value = withContext(Dispatchers.IO) { loadVideos(context) } }
    val folders = remember(videos) { videos?.let { groupByFolder(it) } }
    // Folder ids in the list of folders, video paths inside one; playlists have their own.
    val picked = remember(page.folder) { mutableStateListOf<String>() }
    val playlistPicked = remember(page.playlist) { PlaylistSelection() }
    var renaming by remember { mutableStateOf<Playlist?>(null) }
    var deleting by remember { mutableStateOf<List<String>?>(null) }
    val play: (List<String>) -> Unit = { paths -> onPlay("list:" + paths.joinToString("\n"), paths.first()) }

    BackHandler(enabled = focused && (page.folder != null || page.playlist != null)) {
        onChange(page.copy(folder = null, playlist = null, label = rootLabel(page)))
    }

    Column(Modifier.fillMaxSize()) {
        PullToReload(
            onReload = {
                rescanFolders(context, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_DCIM, Environment.DIRECTORY_DOWNLOADS)
                reloadTick++
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxSize()) {
                when {
                    page.view == "playlists" -> PlaylistsPage(
                        store = store,
                        openId = page.playlist,
                        onOpenChange = { id ->
                            onChange(page.copy(playlist = id, label = id?.let { store.get(it)?.name } ?: "Playlists"))
                        },
                        onPlay = { playlist, index -> onPlay("playlist:" + playlist.id, playlist.items[index]) },
                        itemRow = { path -> PlaylistVideoRow(path, videos.orEmpty()) },
                        modifier = Modifier.weight(1f),
                        selection = playlistPicked,
                        showTitle = false,
                    )
                    folders == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Loading…") }
                    folders.isEmpty() -> EmptyMessage("No videos found", Modifier.weight(1f))
                    page.folder == null -> LazyColumn(Modifier.weight(1f), state = rememberKeptListState("video:folders")) {
                        items(folders, key = { it.id }) { folder ->
                            FolderRow(
                                folder = folder,
                                selected = folder.id in picked,
                                onClick = {
                                    if (picked.isEmpty()) {
                                        onChange(page.copy(folder = folder.id, label = folder.name))
                                    } else {
                                        picked.toggle(folder.id)
                                    }
                                },
                                onLongClick = { picked.toggle(folder.id) },
                            )
                        }
                    }
                    else -> {
                        val folder = folders.firstOrNull { it.id == page.folder }
                        if (folder == null) {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("This folder is empty now") }
                        } else {
                            TextButton(onClick = { onChange(page.copy(folder = null, label = "Videos")) }) { Text("‹ Folders") }
                            LazyColumn(Modifier.weight(1f), state = rememberKeptListState("video:folder:${folder.id}")) {
                                items(folder.videos, key = { it.id }) { video ->
                                    VideoRow(
                                        video = video,
                                        selected = video.path in picked,
                                        onClick = {
                                            if (picked.isEmpty()) onPlay("folder:" + folder.id, video.path) else picked.toggle(video.path)
                                        },
                                        onLongClick = { picked.toggle(video.path) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val open = page.playlist?.let { store.get(it) }
        when {
            page.view == "playlists" && open == null && playlistPicked.lists.isNotEmpty() -> {
                val lists = playlistPicked.lists.mapNotNull { store.get(it) }
                VideoSelectionBar(
                    count = lists.size,
                    files = lists.flatMap { it.items }.map(::File).filter { it.exists() },
                    onSelectAll = {
                        playlistPicked.lists.clear()
                        playlistPicked.lists.addAll(store.playlists.map { it.id })
                    },
                    onClear = { playlistPicked.clear() },
                    onPlay = play,
                    onRename = lists.singleOrNull()?.let { only -> { renaming = only } },
                    onRemove = { deleting = lists.map { it.id } },
                    removeLabel = "Delete playlist",
                )
            }
            page.view == "playlists" && open != null && playlistPicked.items.isNotEmpty() -> {
                val places = playlistPicked.items.filter { it in open.items.indices }
                val files = places.map { File(open.items[it]) }.filter { it.exists() }
                VideoSelectionBar(
                    count = places.size,
                    files = files,
                    onSelectAll = {
                        playlistPicked.items.clear()
                        playlistPicked.items.addAll(open.items.indices)
                    },
                    onClear = { playlistPicked.clear() },
                    onPlay = play,
                    trash = files.distinct(),
                    trashNote = "${files.distinct().size} video(s) move to the trash.",
                    properties = true,
                    onRenamed = onRenamed,
                    onChanged = { reloadTick++ },
                    onRemove = {
                        // From the end, so that the places still to go don't move.
                        places.sortedDescending().forEach { store.removeAt(open.id, it) }
                        playlistPicked.clear()
                    },
                )
            }
            page.view == "folders" && picked.isNotEmpty() && folders != null -> {
                val inFolder = page.folder?.let { id -> folders.firstOrNull { it.id == id } }
                val files = if (page.folder == null) {
                    picked.flatMap { id -> folders.firstOrNull { it.id == id }?.videos.orEmpty() }.map { File(it.path) }
                } else {
                    picked.map(::File)
                }
                VideoSelectionBar(
                    count = picked.size,
                    files = files,
                    onSelectAll = {
                        val all = inFolder?.videos?.map { it.path } ?: folders.map { it.id }
                        picked.clear()
                        picked.addAll(all)
                    },
                    onClear = { picked.clear() },
                    onPlay = play,
                    trash = files,
                    trashNote = "${files.size} video(s) move to the trash." +
                        if (page.folder == null) " Other files in the folders stay." else "",
                    properties = page.folder != null,
                    onRenamed = onRenamed,
                    onChanged = { reloadTick++ },
                )
            }
        }
    }

    renaming?.let { playlist ->
        NamePromptDialog(
            title = "Rename playlist",
            initial = playlist.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                store.rename(playlist.id, name)
                renaming = null
                playlistPicked.clear()
            },
            onDismiss = { renaming = null },
        )
    }
    deleting?.let { ids ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete playlist?") },
            text = { Text("${ids.size} playlist(s) are deleted. The files in them are not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    ids.forEach { store.delete(it) }
                    deleting = null
                    playlistPicked.clear()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderRow(folder: VideoFolder, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        VideoThumb(folder.videos.first(), Modifier.width(96.dp).height(54.dp))
        Column(Modifier.weight(1f)) {
            Text(folder.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${folder.videos.size} videos",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoRow(video: VideoItem, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val context = LocalContext.current
    remember { WatchStore.ensureLoaded(context) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            VideoThumb(video, Modifier.width(96.dp).height(54.dp))
            Column(Modifier.weight(1f)) {
                Text(video.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    durationText(video.durationMs) + " · " + sizeText(video.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val watch = WatchStore.get(video.path)
                if (watch != null) {
                    Text(
                        if (watch.watched) "Watched ✓" else "${(watch.fraction * 100).toInt()}% watched",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

/** A playlist item: the thumbnail row when the video is known to MediaStore, otherwise just the name. */
@Composable
private fun PlaylistVideoRow(path: String, videos: List<VideoItem>) {
    val video = videos.firstOrNull { it.path == path }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (video != null) VideoThumb(video, Modifier.width(96.dp).height(54.dp))
        Column(Modifier.weight(1f)) {
            Text(File(path).name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (video != null) {
                Text(
                    durationText(video.durationMs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text("Not found", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
