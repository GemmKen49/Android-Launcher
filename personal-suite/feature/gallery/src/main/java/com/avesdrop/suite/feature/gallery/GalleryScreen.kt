package com.avesdrop.suite.feature.gallery

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.storage.RecentOpened
import android.media.MediaScannerConnection
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import com.avesdrop.suite.core.registry.launchAppWithPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import com.avesdrop.suite.core.design.PullToReload
import com.avesdrop.suite.core.design.EmptyMessage
import com.avesdrop.suite.core.media.rescanFolders
import android.os.Environment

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
        modifier = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("$count selected", Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1)
        BarButton(R.drawable.ic_select_day, "Select this day", onThisDay)
        BarButton(CoreR.drawable.ic_s_share, "Share", onShare)
        BarButton(CoreR.drawable.ic_s_delete, "Move to trash", onTrash)
        BarButton(CoreR.drawable.ic_s_info, "Properties", onProperties, enabled = canShowProperties)
        BarButton(CoreR.drawable.ic_s_close, "Clear selection", onClear)
    }
}

@Composable
private fun BarButton(icon: Int, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(painterResource(icon), contentDescription = label) }
}

/** The search field that stays above the photos. */
@Composable
private fun SearchBar(query: String, onQuery: (String) -> Unit) {
    val focus = LocalFocusManager.current
    Surface {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            placeholder = { Text("Search name, date or camera") },
            leadingIcon = { Icon(painterResource(CoreR.drawable.ic_s_search), contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) BarButton(CoreR.drawable.ic_s_close, "Clear search", { onQuery("") })
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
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
        AllFilesAccessScreen("Images", onRequestAccess)
    }
}

@Composable
private fun GalleryContent(resumeTick: Int, openPath: String?, onOpenHandled: () -> Unit) {
    val context = LocalContext.current
    val columns = LocalAppearance.current.galleryColumns
    val dynamic = LocalAppearance.current.galleryDynamic
    // Bumped when the Gallery itself changed a file, so the lists reload right away.
    var reloadTick by remember { mutableIntStateOf(0) }
    // Reloaded each time the Gallery comes back to the front, so changes made in Files show up.
    val media by produceState<List<MediaItem>?>(null, resumeTick, reloadTick) {
        value = withContext(Dispatchers.IO) { queryImages(context) }
    }
    // A photo rewritten elsewhere (an edit saved over it in Workspace) needs a fresh thumbnail.
    val sizes = remember { HashMap<Long, Long>() }
    LaunchedEffect(media) {
        media?.forEach { if (sizes.put(it.id, it.size).let { before -> before != null && before != it.size }) ThumbCache.invalidate(it.id) }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var viewer by remember { mutableStateOf<ViewerRequest?>(null) }
    LaunchedEffect(viewer) {
        viewer?.let { open -> open.items.getOrNull(open.index)?.let { RecentOpened.record(context, it.path) } }
    }
    // Selection (paths) with the photo touched last, so "This day" knows which day is meant.
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var lastSelected by remember { mutableStateOf<MediaItem?>(null) }
    var properties by remember { mutableStateOf<List<File>?>(null) }
    var shareItems by remember { mutableStateOf<List<MediaItem>?>(null) }
    var confirmTrash by remember { mutableStateOf(false) }

    val all = media.orEmpty()
    val search = rememberPhotoSearch(all, query)
    val shown = if (search.active) search.results else all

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

    /** One photo from the viewer to the trashcan; the viewer moves on to a neighbour, or closes with the last one. */
    fun trashViewed(item: MediaItem) {
        val app = context.applicationContext
        workScope.launch {
            val moved = SuiteTrash.trash(app, File(item.path))
            if (moved) MediaScannerConnection.scanFile(app, arrayOf(item.path), null, null)
            withContext(Dispatchers.Main) {
                Toast.makeText(app, if (moved) "Moved to trash" else "Couldn't move it to trash", Toast.LENGTH_SHORT).show()
                if (!moved) return@withContext
                val open = viewer
                if (open != null) {
                    val at = open.items.indexOfFirst { it.path == item.path }
                    if (at >= 0) {
                        val left = open.items.filterIndexed { index, _ -> index != at }
                        viewer = if (left.isEmpty()) null else ViewerRequest(left, at.coerceAtMost(left.lastIndex))
                    }
                }
                reloadTick++
            }
        }
    }

    /** A file's details were edited: follow it if it was renamed, and read the list again. */
    fun changed(old: File, now: File) {
        if (old.path != now.path) {
            if (old.path in selection) selection = selection - old.path + now.path
            viewer?.let { open ->
                val at = open.items.indexOfFirst { it.path == old.path }
                if (at >= 0) {
                    val renamed = open.items[at].copy(path = now.path, name = now.name, uri = Uri.fromFile(now))
                    viewer = ViewerRequest(open.items.toMutableList().also { it[at] = renamed }, at)
                }
            }
        }
        reloadTick++
    }

    BackHandler(enabled = viewer == null && query.isNotEmpty()) { query = "" }
    BackHandler(enabled = selection.isNotEmpty() && viewer == null && properties == null) { selection = emptySet() }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            topBar = { SearchBar(query) { query = it } },
            bottomBar = {
                if (selection.isNotEmpty()) {
                    Surface(tonalElevation = 3.dp) {
                        SelectionBar(
                            count = selection.size,
                            canShowProperties = selection.size in 1..2,
                            onThisDay = {
                                val anchor = lastSelected
                                if (anchor != null) {
                                    val day = dayOf(anchor.dateMs)
                                    selection = selection + shown.filter { dayOf(it.dateMs) == day }.map { it.path }
                                }
                            },
                            onShare = {
                                val chosen = all.filter { it.path in selection }
                                if (chosen.size == 1) shareFiles(context, chosen) else shareItems = chosen
                            },
                            onTrash = { confirmTrash = true },
                            onProperties = { properties = all.filter { it.path in selection }.map { File(it.path) } },
                            onClear = { selection = emptySet() },
                        )
                    }
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                if (search.active && search.indexed < all.size) {
                    Text(
                        text = "Reading camera info… ${search.indexed} / ${all.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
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
                        !search.active ->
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
                        search.results.isEmpty() -> EmptyMessage("No matches")
                        else ->
                            PhotosGrid(
                                items = search.results,
                                columns = columns,
                                dynamic = dynamic,
                                onOpen = { viewer = ViewerRequest(search.results, it) },
                                selection = selection,
                                onSelect = { toggle(it) },
                                onSelectDay = { toggleDay(it) },
                            )
                    }
                }
            }
        }

        viewer?.let { request ->
            Viewer(
                items = request.items,
                startIndex = request.index,
                onClose = { viewer = null },
                onEdit = { context.launchAppWithPath("workspace", it.path) },
                onTrash = { trashViewed(it) },
                onChanged = ::changed,
            )
        }

        properties?.let { files -> PropertiesScreen(files = files, onClose = { properties = null }, onChanged = ::changed) }

        if (confirmTrash && selection.isNotEmpty()) {
            val count = selection.size
            AlertDialog(
                onDismissRequest = { confirmTrash = false },
                title = { Text("Move to trash?") },
                text = { Text(if (count == 1) "1 image" else "$count images") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmTrash = false
                            trashSelected()
                        },
                    ) { Text("Move to trash") }
                },
                dismissButton = { TextButton(onClick = { confirmTrash = false }) { Text("Cancel") } },
            )
        }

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
    }
}

/** An image that MediaStore doesn't know yet (just saved): show it anyway, straight from its file. */
internal fun adHocItem(file: File) = MediaItem(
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
