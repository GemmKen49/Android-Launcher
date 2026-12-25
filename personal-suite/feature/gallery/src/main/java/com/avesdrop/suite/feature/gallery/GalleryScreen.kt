package com.avesdrop.suite.feature.gallery

import com.avesdrop.suite.core.storage.RecentOpened
import android.media.MediaScannerConnection
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.media.PropertiesScreen
import com.avesdrop.suite.core.prefs.LocalAppearance
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import com.avesdrop.suite.core.storage.SuiteTrash
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import com.avesdrop.suite.core.design.PullToReload
import com.avesdrop.suite.core.design.EmptyMessage
import com.avesdrop.suite.core.media.rescanFolders
import android.os.Environment

private enum class GalleryPage(val label: String, @DrawableRes val icon: Int) {
    Search("Search", R.drawable.ic_nav_search),
    Photos("Photos", R.drawable.ic_nav_photos),
    Albums("Albums", R.drawable.ic_nav_albums),
    Editor("Editor", R.drawable.ic_nav_editor),
}

/** Trashing runs on an app-wide scope, so leaving the screen can't cut it short. */
private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private fun dayOf(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

@Composable
private fun SelectionBar(
    count: Int,
    canShowProperties: Boolean,
    onThisDay: () -> Unit,
    onShare: () -> Unit,
    onTrash: () -> Unit,
    onProperties: () -> Unit,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("$count selected", Modifier.padding(horizontal = 8.dp))
        TextButton(onClick = onThisDay) { Text("This day") }
        TextButton(onClick = onShare) { Text("Share") }
        TextButton(onClick = onTrash) { Text("Trash") }
        TextButton(onClick = onProperties, enabled = canShowProperties) { Text("Properties") }
        TextButton(onClick = onClear) { Text("✕") }
    }
}

@Composable
fun GalleryScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    resumeTick: Int,
    openPath: String?,
    onOpenHandled: () -> Unit,
) {
    if (hasAccess) {
        GalleryContent(resumeTick, openPath, onOpenHandled)
    } else {
        AllFilesAccessScreen("Gallery", onRequestAccess)
    }
}

@Composable
private fun GalleryContent(resumeTick: Int, openPath: String?, onOpenHandled: () -> Unit) {
    val context = LocalContext.current
    val columns = LocalAppearance.current.galleryColumns
    val dynamic = LocalAppearance.current.galleryDynamic
    // Bumped when the Gallery itself changed a file (a saved crop), so the lists reload right away.
    var reloadTick by remember { mutableIntStateOf(0) }
    // Reloaded each time the Gallery comes back to the front, so changes made in Files show up.
    val media by produceState<List<MediaItem>?>(null, resumeTick, reloadTick) {
        value = withContext(Dispatchers.IO) { queryImages(context) }
    }
    var page by rememberSaveable { mutableStateOf(GalleryPage.Photos) }
    var albumId by rememberSaveable { mutableStateOf<Long?>(null) }
    var viewer by remember { mutableStateOf<ViewerRequest?>(null) }
    LaunchedEffect(viewer) {
        viewer?.let { open -> open.items.getOrNull(open.index)?.let { RecentOpened.record(context, it.path) } }
    }
    // Selection (paths) with the photo touched last, so "This day" knows which day is meant.
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var lastSelected by remember { mutableStateOf<MediaItem?>(null) }
    var properties by remember { mutableStateOf<List<File>?>(null) }
    var shareItems by remember { mutableStateOf<List<MediaItem>?>(null) }
    var searchResults by remember { mutableStateOf<List<MediaItem>>(emptyList()) }

    // The photo being edited, kept in storage so it is still there after switching tabs or closing the app.
    var edit by remember { mutableStateOf(EditStore.load(context)) }
    var replaceEditWith by remember { mutableStateOf<MediaItem?>(null) }
    val latestEdit by rememberUpdatedState(edit)
    LaunchedEffect(edit) {
        delay(300)
        withContext(Dispatchers.IO) { EditStore.save(context, edit) }
    }
    DisposableEffect(Unit) { onDispose { EditStore.save(context, latestEdit) } }

    val all = media.orEmpty()
    val albums = remember(all) {
        all.groupBy { it.bucketId }
            .map { (id, list) -> Album(id, list.first().bucketName, list) }
            .sortedBy { it.name.lowercase() }
    }
    val openAlbum = albums.firstOrNull { it.id == albumId }

    // Another part of the suite asked to show an image: open it among the images of its folder.
    LaunchedEffect(openPath, media) {
        val path = openPath ?: return@LaunchedEffect
        val list = media ?: return@LaunchedEffect
        val index = list.indexOfFirst { it.path == path }
        if (index >= 0) {
            val siblings = list.filter { it.bucketId == list[index].bucketId }
            viewer = ViewerRequest(siblings, siblings.indexOfFirst { it.path == path })
        } else {
            val file = File(path)
            if (file.isFile) viewer = ViewerRequest(listOf(adHocItem(file)), 0)
        }
        onOpenHandled()
    }

    // Photos that were trashed or removed elsewhere drop out of the selection.
    LaunchedEffect(media) {
        if (media != null) {
            val known = all.mapTo(HashSet()) { it.path }
            selection = selection.filter { it in known }.toSet()
        }
    }

    fun toggle(item: MediaItem) {
        selection = if (item.path in selection) selection - item.path else selection + item.path
        lastSelected = item
    }

    fun toggleDay(dayItems: List<MediaItem>) {
        val paths = dayItems.map { it.path }
        selection = if (paths.all { it in selection }) selection - paths.toSet() else selection + paths
        lastSelected = dayItems.firstOrNull()
    }

    /** Opens [item] in the Editor. An edit already in progress on another photo is only replaced after asking. */
    fun startEditing(item: MediaItem) {
        val current = edit
        if (current != null && current.path != item.path && current.isChanged) {
            replaceEditWith = item
            return
        }
        if (current == null || current.path != item.path) edit = EditRecipe(path = item.path)
        viewer = null
        albumId = null
        selection = emptySet()
        page = GalleryPage.Editor
    }

    fun trashSelected() {
        val targets = all.filter { it.path in selection }
        selection = emptySet()
        val app = context.applicationContext
        workScope.launch {
            val moved = targets.filter { SuiteTrash.trash(app, File(it.path)) }
            if (moved.isNotEmpty()) {
                MediaScannerConnection.scanFile(app, moved.map { it.path }.toTypedArray(), null, null)
            }
            withContext(Dispatchers.Main) {
                val text = "${moved.size} moved to trash" + if (moved.size < targets.size) ", ${targets.size - moved.size} failed" else ""
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
                reloadTick++
            }
        }
    }

    BackHandler(enabled = viewer == null && openAlbum != null) { albumId = null }
    BackHandler(enabled = selection.isNotEmpty() && viewer == null && properties == null) { selection = emptySet() }
    BackHandler(enabled = page == GalleryPage.Editor && viewer == null) { page = GalleryPage.Photos }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                Column {
                    if (selection.isNotEmpty()) {
                        Surface(tonalElevation = 3.dp) {
                    SelectionBar(
                        count = selection.size,
                        canShowProperties = selection.size in 1..2,
                        onThisDay = {
                            val anchor = lastSelected
                            if (anchor != null) {
                                val day = dayOf(anchor.dateMs)
                                val visible = when {
                                    page == GalleryPage.Search -> searchResults
                                    page == GalleryPage.Albums && openAlbum != null -> openAlbum.items
                                    else -> all
                                }
                                selection = selection + visible.filter { dayOf(it.dateMs) == day }.map { it.path }
                            }
                        },
                        onShare = {
                            val chosen = all.filter { it.path in selection }
                            if (chosen.size == 1) shareFiles(context, chosen) else shareItems = chosen
                        },
                        onTrash = { trashSelected() },
                        onProperties = { properties = all.filter { it.path in selection }.map { File(it.path) } },
                        onClear = { selection = emptySet() },
                    )
                        }
                    }
                NavigationBar {
                    GalleryPage.entries.forEach { entry ->
                        NavigationBarItem(
                            selected = page == entry,
                            onClick = {
                                page = entry
                                albumId = null
                                selection = emptySet()
                            },
                            icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                            label = { Text(entry.label) },
                        )
                    }
                }
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                PullToReload(
                    onReload = {
                        rescanFolders(context, Environment.DIRECTORY_DCIM, Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DOWNLOADS)
                        reloadTick++
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    when {
                        media == null -> Text("Loading…", Modifier.align(Alignment.Center))
                        all.isEmpty() -> EmptyMessage("No images found")
                        page == GalleryPage.Search ->
                            GallerySearchPage(
                                all = all,
                                columns = columns,
                                onOpen = { list, index -> viewer = ViewerRequest(list, index) },
                                selection = selection,
                                onSelect = { toggle(it) },
                                onSelectDay = { toggleDay(it) },
                                onResults = { searchResults = it },
                            )
                        page == GalleryPage.Editor -> {
                            val current = edit
                            if (current == null) {
                                Column {
                                    Text(
                                        "Pick a photo to edit",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    )
                                    PhotosGrid(
                                        items = all,
                                        columns = columns,
                                        dynamic = false,
                                        onOpen = { startEditing(all[it]) },
                                        scrollKey = "gallery:editor",
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            } else {
                                val item = all.firstOrNull { it.path == current.path } ?: adHocItem(File(current.path))
                                key(current.path) {
                                    EditorScreen(
                                        item = item,
                                        recipe = current,
                                        onRecipe = { edit = it },
                                        onSaved = { output ->
                                            edit = null
                                            val message = if (output.overwritten) "Original replaced" else "Saved ${output.file.name}"
                                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                        },
                                        onDiscard = { edit = null },
                                        onLibraryChanged = { reloadTick++ },
                                    )
                                }
                            }
                        }
                        page == GalleryPage.Photos ->
                            PhotosGrid(
                                items = all,
                                columns = columns,
                                dynamic = dynamic,
                                onOpen = { viewer = ViewerRequest(all, it) },
                                scrollKey = "gallery:photos",
                                selection = selection,
                                onSelect = { toggle(it) },
                                onSelectDay = { toggleDay(it) },
                            )
                        openAlbum != null -> Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "‹",
                                    style = MaterialTheme.typography.headlineMedium,
                                    modifier = Modifier
                                        .clickable { albumId = null }
                                        .padding(horizontal = 16.dp, vertical = 4.dp),
                                )
                                Text(openAlbum.name, style = MaterialTheme.typography.titleLarge)
                            }
                            PhotosGrid(
                                items = openAlbum.items,
                                columns = columns,
                                dynamic = false, // the ratio layout is for the Photos timeline only
                                onOpen = { viewer = ViewerRequest(openAlbum.items, it) },
                                scrollKey = "gallery:album:${openAlbum.id}",
                                modifier = Modifier.weight(1f),
                                selection = selection,
                                onSelect = { toggle(it) },
                                onSelectDay = { toggleDay(it) },
                            )
                        }
                        else -> AlbumsGrid(albums, onOpen = { albumId = it.id })
                    }
                }
            }
        }

        viewer?.let { request ->
            Viewer(
                items = request.items,
                startIndex = request.index,
                onClose = { viewer = null },
                onEdit = { startEditing(it) },
            )
        }

        properties?.let { files -> PropertiesScreen(files = files, onClose = { properties = null }) }

        shareItems?.let { chosen ->
            ShareOrderDialog(
                items = chosen,
                onDismiss = { shareItems = null },
                onShare = { ordered ->
                    shareItems = null
                    shareFiles(context, ordered)
                },
            )
        }

        replaceEditWith?.let { next ->
            AlertDialog(
                onDismissRequest = { replaceEditWith = null },
                title = { Text("Replace the edit in progress?") },
                text = { Text("You are editing ${edit?.let { File(it.path).name } ?: "another photo"}. Starting a new edit throws that progress away.") },
                confirmButton = {
                    TextButton(onClick = {
                        replaceEditWith = null
                        edit = EditRecipe(path = next.path)
                        viewer = null
                        albumId = null
                        selection = emptySet()
                        page = GalleryPage.Editor
                    }) { Text("Replace") }
                },
                dismissButton = { TextButton(onClick = { replaceEditWith = null }) { Text("Keep it") } },
            )
        }
    }
}

/** An image that MediaStore doesn't know yet (just saved): show it anyway, straight from its file. */
private fun adHocItem(file: File) = MediaItem(
    id = -1L,
    uri = Uri.fromFile(file),
    path = file.path,
    name = file.name,
    dateMs = file.lastModified(),
    width = 0,
    height = 0,
    size = file.length(),
    mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()).orEmpty(),
    bucketId = 0L,
    bucketName = file.parentFile?.name.orEmpty(),
)
