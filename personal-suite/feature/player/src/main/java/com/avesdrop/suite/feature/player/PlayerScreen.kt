package com.avesdrop.suite.feature.player

import com.avesdrop.suite.core.storage.RecentOpened
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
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
import com.avesdrop.suite.core.media.AddToPlaylistDialog
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.PlaylistsPage
import com.avesdrop.suite.core.media.PropertiesScreen
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import com.avesdrop.suite.core.tabs.Tab
import com.avesdrop.suite.core.tabs.TabStrip
import com.avesdrop.suite.core.tabs.TabbedContent
import com.avesdrop.suite.core.tabs.TabsController
import com.avesdrop.suite.core.tabs.rememberTabsController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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
}

@Composable
internal fun PlayerScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    onAllTabsClosed: () -> Unit,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
) {
    if (hasAccess) {
        PlayerShell(onAllTabsClosed, openRequest, onOpenRequestHandled)
    } else {
        AllFilesAccessScreen("Videos", onRequestAccess)
    }
}

/**
 * Tabs on top (Videos and Movies each have their own set), the active tab(s), and the bottom navigation.
 * A single playing tab fills the window.
 */
@Composable
private fun PlayerShell(onAllTabsClosed: () -> Unit, openRequest: String?, onOpenRequestHandled: () -> Unit) {
    val videoTabs = rememberTabsController(
        key = "player",
        newTabData = { LibraryPage().encode() },
        onAllClosed = onAllTabsClosed,
    )
    val movieTabs = rememberTabsController(
        key = "movies",
        newTabData = { LibraryPage(view = "movies", label = "Movies").encode() },
        onAllClosed = onAllTabsClosed,
    )
    var nav by rememberSaveable { mutableStateOf(PlayerNav.Videos) }
    // The one minimized video, as its page; opening another video replaces it.
    var minimized by rememberSaveable { mutableStateOf<String?>(null) }

    // Another part of the suite asked for a video (a double tap in Files): it opens in a new Videos tab.
    LaunchedEffect(openRequest, videoTabs) {
        val path = openRequest ?: return@LaunchedEffect
        val tabs = videoTabs ?: return@LaunchedEffect
        nav = PlayerNav.Videos
        minimized = null
        tabs.openNewTab(PlayingPage("file", path, path, 0L, true, LibraryPage()).encode())
        onOpenRequestHandled()
    }

    val controller = when (nav) {
        PlayerNav.Videos -> videoTabs
        PlayerNav.Movies -> movieTabs
    }
    val activeTab = controller?.let { c -> c.session.tabs.firstOrNull { it.id == c.activeId } }
    val fullScreen = controller != null && !controller.isSplit && activeTab != null && decodePage(activeTab.data) is PlayingPage

    Scaffold(
        bottomBar = {
            if (!fullScreen) {
                Column {
                    val waiting = minimized?.let { decodePage(it) as? PlayingPage }
                    if (nav == PlayerNav.Videos && waiting != null && videoTabs != null && activeTab != null) {
                        MiniVideoBar(
                            page = waiting,
                            onExpand = {
                                // Back to it in the current tab, which Back will then return to where it is now.
                                val here = decodePage(activeTab.data) as? LibraryPage ?: waiting.back
                                videoTabs.update(activeTab.id, waiting.copy(back = here, play = false).encode())
                                minimized = null
                            },
                            onClose = { minimized = null },
                        )
                    }
                    NavigationBar {
                        PlayerNav.entries.forEach { entry ->
                            NavigationBarItem(
                                selected = nav == entry,
                                onClick = { nav = entry },
                                icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                                label = { Text(entry.label) },
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.then(if (fullScreen) Modifier else Modifier.padding(padding))) {
            if (controller != null) {
                if (!fullScreen) TabStrip(controller = controller, title = { pageTitle(it.data) }, modifier = Modifier.fillMaxWidth())
                TabbedContent(controller, Modifier.weight(1f)) { tab, focused ->
                    PlayerTabContent(
                        tab = tab,
                        focused = focused,
                        controller = controller,
                        onMinimize = { minimized = it.encode() },
                        onVideoOpened = { minimized = null },
                        onRenamed = { old, now ->
                            val waiting = minimized?.let { decodePage(it) as? PlayingPage }
                            if (waiting != null) {
                                minimized = waiting.copy(
                                    start = if (waiting.start == old) now else waiting.start,
                                    cur = if (waiting.cur == old) now else waiting.cur,
                                ).encode()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerTabContent(
    tab: Tab,
    focused: Boolean,
    controller: TabsController,
    onMinimize: (PlayingPage) -> Unit,
    onVideoOpened: () -> Unit,
    onRenamed: (String, String) -> Unit,
) {
    val page = remember(tab.data) { decodePage(tab.data) }
    val context = LocalContext.current
    when (page) {
        is LibraryPage -> LibraryContent(
            page = page,
            focused = focused,
            onChange = { controller.update(tab.id, it.encode()) },
            onRenamed = onRenamed,
            onPlay = { src, path ->
                RecentOpened.record(context, path)
                if (!src.startsWith("movie:")) onVideoOpened()
                controller.update(tab.id, PlayingPage(src, path, path, 0L, true, page).encode())
            },
        )
        is PlayingPage -> PlayingContent(
            page = page,
            focused = focused,
            insets = !controller.isSplit,
            onUpdate = { controller.update(tab.id, it.encode()) },
            onBack = { controller.update(tab.id, page.back.encode()) },
            onMinimize = { now ->
                onMinimize(now)
                controller.update(tab.id, now.back.encode())
            },
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Library
// ---------------------------------------------------------------------------------------------------------------

private fun sizeText(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) String.format(Locale.ROOT, "%.1f GB", mb / 1024) else String.format(Locale.ROOT, "%.0f MB", mb)
}

@Composable
private fun LibraryContent(
    page: LibraryPage,
    focused: Boolean,
    onChange: (LibraryPage) -> Unit,
    onRenamed: (String, String) -> Unit,
    onPlay: (src: String, path: String) -> Unit,
) {
    if (page.view == "movies") {
        MoviesContent(page, focused, onChange, onPlay)
        return
    }
    val context = LocalContext.current
    val store = remember { PlaylistStore.get(context, "video") }
    var reloadTick by remember { mutableIntStateOf(0) }
    val videos by produceState<List<VideoItem>?>(null, reloadTick) { value = withContext(Dispatchers.IO) { loadVideos(context) } }
    val folders = remember(videos) { videos?.let { groupByFolder(it) } }
    var addTo by remember { mutableStateOf<List<String>?>(null) }
    var properties by remember { mutableStateOf<List<File>?>(null) }

    BackHandler(enabled = focused && (page.folder != null || page.playlist != null)) {
        onChange(page.copy(folder = null, playlist = null, label = "Videos"))
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = page.view == "folders",
                onClick = { onChange(LibraryPage(view = "folders")) },
                label = { Text("Folders") },
            )
            FilterChip(
                selected = page.view == "playlists",
                onClick = { onChange(LibraryPage(view = "playlists")) },
                label = { Text("Playlists") },
            )
        }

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
                            onChange(page.copy(playlist = id, label = id?.let { store.get(it)?.name } ?: "Videos"))
                        },
                        onPlay = { playlist, index -> onPlay("playlist:" + playlist.id, playlist.items[index]) },
                        itemRow = { path -> PlaylistVideoRow(path, videos.orEmpty()) },
                        modifier = Modifier.weight(1f),
                    )
                    folders == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Loading…") }
                    folders.isEmpty() -> EmptyMessage("No videos found", Modifier.weight(1f))
                    page.folder == null -> LazyColumn(Modifier.weight(1f), state = rememberKeptListState("video:folders")) {
                        items(folders, key = { it.id }) { folder ->
                            FolderRow(folder) { onChange(page.copy(folder = folder.id, label = folder.name)) }
                        }
                    }
                    else -> {
                        val folder = folders.firstOrNull { it.id == page.folder }
                        if (folder == null) {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("This folder is empty now") }
                        } else {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { onChange(page.copy(folder = null, label = "Videos")) }) { Text("‹ Folders") }
                                Text(folder.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f))
                            }
                            LazyColumn(Modifier.weight(1f), state = rememberKeptListState("video:folder:${folder.id}")) {
                                items(folder.videos, key = { it.id }) { video ->
                                    VideoRow(
                                        video = video,
                                        onClick = { onPlay("folder:" + folder.id, video.path) },
                                        onAddToPlaylist = { addTo = listOf(video.path) },
                                        onProperties = { properties = listOf(File(video.path)) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    addTo?.let { paths -> AddToPlaylistDialog(store, paths) { addTo = null } }
    properties?.let { files ->
        PropertiesScreen(
            files,
            onChanged = { old, now ->
                if (old.path != now.path) {
                    store.replacePath(old.path, now.path)
                    WatchStore.replacePath(context, old.path, now.path)
                    onRenamed(old.path, now.path)
                }
                reloadTick++
            },
        ) { properties = null }
    }
}

@Composable
private fun FolderRow(folder: VideoFolder, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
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
private fun VideoRow(video: VideoItem, onClick: () -> Unit, onAddToPlaylist: () -> Unit, onProperties: () -> Unit) {
    val context = LocalContext.current
    remember { WatchStore.ensureLoaded(context) }
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = { menu = true })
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
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Play") }, onClick = { menu = false; onClick() })
            DropdownMenuItem(text = { Text("Add to playlist") }, onClick = { menu = false; onAddToPlaylist() })
            DropdownMenuItem(text = { Text("Properties") }, onClick = { menu = false; onProperties() })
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
