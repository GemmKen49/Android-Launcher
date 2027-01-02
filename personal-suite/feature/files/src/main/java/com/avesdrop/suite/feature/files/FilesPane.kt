package com.avesdrop.suite.feature.files

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.storage.RecentOpened
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.media.MediaDetailsScreen
import com.avesdrop.suite.core.media.PropertiesScreen
import com.avesdrop.suite.core.design.TruncatedText
import com.avesdrop.suite.core.prefs.FilesPrefs
import com.avesdrop.suite.core.prefs.NameTruncation
import com.avesdrop.suite.core.prefs.SuitePrefs
import com.avesdrop.suite.core.tabs.Tab
import com.avesdrop.suite.core.tabs.TabsController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.text.DateFormat
import java.util.Date
import com.avesdrop.suite.core.design.PullToReload
import com.avesdrop.suite.core.design.EmptyMessage
import com.avesdrop.suite.core.design.rememberKeptListState

private sealed interface PaneDialog {
    data class Rename(val file: File) : PaneDialog
    data object New : PaneDialog
    data class ConfirmDelete(val files: List<File>) : PaneDialog
    data class Properties(val entry: FileEntry) : PaneDialog
    data class Details(val file: File) : PaneDialog
    data class Compare(val files: List<File>) : PaneDialog
    data class Archive(val files: List<File>) : PaneDialog
    data class Encrypt(val file: File) : PaneDialog
    data class EncryptFiles(val files: List<File>) : PaneDialog
    data class DecryptFiles(val files: List<File>) : PaneDialog
}

private class LastTap {
    var path: String? = null
    var time = 0L
    var before: Set<String> = emptySet()
}

private fun itemsText(count: Int): String = if (count == 1) "1 item" else "$count items"

/** One "+" for both: pick Folder or File, then type the name (and, for a file, its extension, which may be anything). */
@Composable
private fun NewItemDialog(onFolder: (String) -> Unit, onFile: (String) -> Unit, onDismiss: () -> Unit) {
    var asFile by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var extension by remember { mutableStateOf("") }
    val fileName = listOf(name.trim(), extension.trim().trimStart('.')).let { (base, ext) ->
        if (ext.isEmpty()) base else "$base.$ext"
    }
    val result = if (asFile) fileName else name.trim()
    // A file may be only an extension (".nomedia"), a folder needs a name.
    val valid = result.isNotEmpty() && result != "." && result != ".." && '/' !in result
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !asFile, onClick = { asFile = false }, label = { Text("Folder") })
                    FilterChip(selected = asFile, onClick = { asFile = true }, label = { Text("File") })
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text(if (asFile) "File name" else "Folder name") },
                )
                if (asFile) {
                    OutlinedTextField(
                        value = extension,
                        onValueChange = { extension = it },
                        singleLine = true,
                        label = { Text("Extension") },
                        placeholder = { Text("txt") },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (asFile) onFile(result) else onFolder(result) }, enabled = valid) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun Set<String>.toggle(path: String): Set<String> = if (path in this) this - path else this + path

/**
 * One tab: a folder browser. The current folder is the tab's data (so it is saved with the session).
 * Tapping a file (or a folder's icon) selects it and shows copy / cut / trash / more along the bottom; a double tap
 * opens a file and holding shows its properties. Pasting goes into this pane's folder.
 */
@Composable
internal fun FilesPane(tab: Tab, roots: List<StorageRoot>, controller: TabsController, focused: Boolean) {
    val context = LocalContext.current
    val prefs = remember { SuitePrefs.get(context) }
    val filesPrefs by prefs.filesPrefs.collectAsState(initial = FilesPrefs())
    val changeTick by FileOps.changes.collectAsState()
    val clipboard by FileOps.clipboard.collectAsState()

    val currentPath = tab.data
    val current = File(currentPath)
    val root = roots.rootOf(current) ?: roots.first()

    var selection by remember { mutableStateOf(emptySet<String>()) }
    var dialog by remember { mutableStateOf<PaneDialog?>(null) }
    var moreOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    // The last tap on a file, to tell a double tap apart. The first tap selects at once, with no waiting.
    val lastTap = remember { LastTap() }
    var query by remember { mutableStateOf("") }

    fun navigate(path: String) {
        selection = emptySet()
        controller.update(tab.id, path)
    }

    /** Going into a folder by choosing it (not by going back up), which counts as opening it. */
    fun openFolder(path: String) {
        RecentOpened.record(context, path)
        navigate(path)
    }

    fun tapFile(entry: FileEntry) {
        val now = SystemClock.uptimeMillis()
        if (lastTap.path == entry.path && now - lastTap.time <= filesPrefs.doubleTapMs) {
            selection = lastTap.before // the first tap's selecting is taken back
            lastTap.path = null
            context.openFileDoubleTap(entry.file, filesPrefs.doubleTapOpenWith)
        } else {
            lastTap.path = entry.path
            lastTap.time = now
            lastTap.before = selection
            selection = selection.toggle(entry.path)
        }
    }

    // A restored tab may point at a folder that no longer exists: fall back to the nearest one that does.
    LaunchedEffect(currentPath) {
        if (!current.isDirectory) {
            navigate(generateSequence(current) { it.parentFile }.firstOrNull { it.isDirectory }?.path ?: root.dir.path)
        }
    }

    // The listing carries its folder, so the old folder's rows are never shown (or scrolled) as the new one's.
    val read by produceState<Pair<String, Listing>>(currentPath to Listing.Loading, currentPath, filesPrefs, changeTick) {
        value = currentPath to withContext(Dispatchers.IO) { readDirectory(File(currentPath), filesPrefs) }
    }
    val listing = read.second.takeIf { read.first == currentPath } ?: Listing.Loading
    val entries = (listing as? Listing.Loaded)?.entries.orEmpty()
    val selectedFiles = entries.filter { it.path in selection }.map { it.file }

    // Folder totals are counted in the background; the rows and the line under the breadcrumbs fill in.
    LaunchedEffect(currentPath, changeTick) { FolderSizes.measure(File(currentPath), changeTick) }

    // File and folder search below the current folder. null = still searching.
    val results by produceState<List<File>?>(null, query, currentPath, searchOpen) {
        if (!searchOpen || query.isBlank()) {
            value = emptyList()
            return@produceState
        }
        value = null
        delay(250)
        value = searchFiles(listOf(current), query.trim(), limit = 300, budgetMs = 8_000)
    }
    fun closeSearch() {
        searchOpen = false
        query = ""
    }

    // Back clears the selection first, then walks up; only the focused pane reacts.
    BackHandler(enabled = focused && (selection.isNotEmpty() || searchOpen || currentPath != root.dir.path)) {
        when {
            selection.isNotEmpty() -> selection = emptySet()
            searchOpen -> closeSearch()
            else -> navigate(current.parent ?: root.dir.path)
        }
    }

    val crumbs = remember(currentPath, root) {
        val relative = currentPath.removePrefix(root.dir.path).split('/').filter { it.isNotEmpty() }
        buildList {
            add((if (root == roots.first()) "0" else root.label) to root.dir)
            var dir = root.dir
            relative.forEach { part ->
                dir = File(dir, part)
                add(part to dir)
            }
        }
    }

    // Keep the folder you are in visible in the breadcrumbs.
    val crumbState = rememberLazyListState()
    LaunchedEffect(crumbs) { crumbState.animateScrollToItem(crumbs.lastIndex) }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LazyRow(
                state = crumbState,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(crumbs) { index, (label, dir) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { navigate(dir.path) }) { Text(label) }
                        if (index < crumbs.lastIndex) Text("›")
                    }
                }
            }
            IconAction(CoreR.drawable.ic_s_search, "Search") { if (searchOpen) closeSearch() else searchOpen = true }
            IconAction(CoreR.drawable.ic_s_add, "New folder or file") { dialog = PaneDialog.New }
        }
        val total = FolderSizes[currentPath]
        Text(
            text = total?.let { "${Formatter.formatShortFileSize(context, it.size)} · ${itemsText(it.items)}" } ?: "Counting…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )

        if (searchOpen && selection.isEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Search this folder and its subfolders") },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
            )
        }

        PullToReload(onReload = { FileOps.changes.value++ }, modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (searchOpen && query.isNotBlank()) {
                val found = results
                when {
                    found == null -> Text("Searching…", Modifier.align(Alignment.Center))
                    found.isEmpty() -> Text("No matches", Modifier.align(Alignment.Center))
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        items(found, key = { it.path }) { file ->
                            SearchRow(
                                file = file,
                                base = current,
                                onClick = {
                                    if (file.isDirectory) {
                                        closeSearch()
                                        openFolder(file.path)
                                    } else {
                                        context.openForView(file)
                                    }
                                },
                                // Long-press: jump to the folder that contains it.
                                onLongClick = {
                                    closeSearch()
                                    navigate(file.parent ?: root.dir.path)
                                },
                            )
                        }
                    }
                }
            } else when (val state = listing) {
                Listing.Loading -> Unit
                Listing.Unreadable -> Text("Can't read this folder", Modifier.align(Alignment.Center))
                is Listing.Loaded ->
                    if (state.entries.isEmpty()) {
                        EmptyMessage("Empty folder")
                    } else {
                        LazyColumn(Modifier.fillMaxSize(), state = rememberKeptListState("files:dir:$currentPath")) {
                            items(state.entries, key = { it.path }) { entry ->
                                FileRow(
                                    entry = entry,
                                    selected = entry.path in selection,
                                    nameMode = filesPrefs.nameTruncation,
                                    nameLines = filesPrefs.nameLines,
                                    onClick = {
                                        when {
                                            !entry.isDirectory -> tapFile(entry)
                                            selection.isNotEmpty() -> selection = selection.toggle(entry.path)
                                            else -> openFolder(entry.path)
                                        }
                                    },
                                    onIconClick = if (entry.isDirectory) {
                                        { selection = selection.toggle(entry.path) }
                                    } else {
                                        null
                                    },
                                    onLongClick = {
                                        dialog = if (entry.isDirectory) PaneDialog.Properties(entry) else PaneDialog.Details(entry.file)
                                    },
                                )
                            }
                        }
                    }
            }
        }

        clipboard?.let { clip ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${if (clip.cut) "Move" else "Copy"} ${clip.files.size} item(s)",
                    modifier = Modifier.weight(1f),
                )
                IconAction(CoreR.drawable.ic_s_paste, "Paste here") { FileOps.paste(context, current) }
                IconAction(CoreR.drawable.ic_s_close, "Cancel") { FileOps.clipboard.value = null }
            }
        }

        if (selection.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${selection.size}", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
                IconAction(CoreR.drawable.ic_s_select_all, "Select all", Modifier.weight(1f)) { selection = entries.map { it.path }.toSet() }
                IconAction(CoreR.drawable.ic_s_copy, "Copy", Modifier.weight(1f)) {
                    FileOps.clipboard.value = Clipboard(selectedFiles, cut = false)
                    selection = emptySet()
                }
                IconAction(CoreR.drawable.ic_s_cut, "Cut", Modifier.weight(1f)) {
                    FileOps.clipboard.value = Clipboard(selectedFiles, cut = true)
                    selection = emptySet()
                }
                IconAction(CoreR.drawable.ic_s_delete, "Move to trash", Modifier.weight(1f)) {
                    FileOps.trash(context, selectedFiles, roots)
                    selection = emptySet()
                }
                IconAction(CoreR.drawable.ic_s_archive, "Archive", Modifier.weight(1f)) {
                    if (selectedFiles.isNotEmpty()) dialog = PaneDialog.Archive(selectedFiles)
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    IconAction(CoreR.drawable.ic_s_more_vert, "More") { moreOpen = true }
                    DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                        if (selectedFiles.size == 1) {
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                onClick = {
                                    moreOpen = false
                                    dialog = PaneDialog.Rename(selectedFiles.first())
                                },
                            )
                            if (selectedFiles.first().isFile) {
                                DropdownMenuItem(
                                    text = { Text("Open with other app") },
                                    onClick = {
                                        moreOpen = false
                                        context.openFileWith(selectedFiles.first())
                                    },
                                )
                            }
                        }
                        if (selectedFiles.size == 1 && isArchive(selectedFiles.first())) {
                            DropdownMenuItem(
                                text = { Text("Add or remove password") },
                                onClick = {
                                    moreOpen = false
                                    dialog = PaneDialog.Encrypt(selectedFiles.first())
                                },
                            )
                        }
                        if (selectedFiles.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { Text("Encrypt") },
                                onClick = {
                                    moreOpen = false
                                    dialog = PaneDialog.EncryptFiles(selectedFiles)
                                },
                            )
                        }
                        if (selectedFiles.isNotEmpty() && selectedFiles.all { it.isFile }) {
                            DropdownMenuItem(
                                text = { Text("Decrypt") },
                                onClick = {
                                    moreOpen = false
                                    dialog = PaneDialog.DecryptFiles(selectedFiles)
                                },
                            )
                        }
                        if (selectedFiles.size == 2 && selectedFiles.all { it.isFile }) {
                            DropdownMenuItem(
                                text = { Text("Compare properties") },
                                onClick = {
                                    moreOpen = false
                                    dialog = PaneDialog.Compare(selectedFiles)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Delete permanently") },
                            onClick = {
                                moreOpen = false
                                if (selectedFiles.isNotEmpty()) dialog = PaneDialog.ConfirmDelete(selectedFiles)
                            },
                        )
                    }
                }
                IconAction(CoreR.drawable.ic_s_close, "Clear selection", Modifier.weight(1f)) { selection = emptySet() }
            }
        }
    }

    when (val d = dialog) {
        null -> Unit
        is PaneDialog.Rename -> NameDialog(
            title = "Rename",
            initial = d.file.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                FileOps.rename(context, d.file, name)
                selection = emptySet()
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        PaneDialog.New -> NewItemDialog(
            onFolder = { name ->
                FileOps.newFolder(context, current, name)
                dialog = null
            },
            onFile = { name ->
                FileOps.newFile(context, current, name)
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        is PaneDialog.ConfirmDelete -> ConfirmDialog(
            title = "Delete permanently?",
            message = "${d.files.size} item(s) will be deleted for good. This can't be undone.",
            confirmLabel = "Delete",
            onConfirm = {
                FileOps.deleteForever(context, d.files)
                selection = emptySet()
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        is PaneDialog.Properties -> PropertiesDialog(entry = d.entry, onDismiss = { dialog = null })
        is PaneDialog.Details -> DetailsDialog(
            file = d.file,
            onDismiss = { dialog = null },
            onChanged = { now ->
                dialog = PaneDialog.Details(now)
                FileOps.changes.value++
            },
        )
        is PaneDialog.Compare -> PropertiesScreen(files = d.files, onClose = { dialog = null })
        is PaneDialog.Archive -> CreateArchiveDialog(
            sources = d.files,
            folder = current,
            onDone = {
                selection = emptySet()
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        is PaneDialog.EncryptFiles -> EncryptFilesDialog(
            sources = d.files,
            folder = current,
            onDone = {
                selection = emptySet()
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        is PaneDialog.DecryptFiles -> DecryptFilesDialog(
            files = d.files,
            onDone = {
                selection = emptySet()
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        is PaneDialog.Encrypt -> EncryptArchiveDialog(
            file = d.file,
            onDone = {
                selection = emptySet()
                dialog = null
            },
            onDismiss = { dialog = null },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(
    entry: FileEntry,
    selected: Boolean,
    nameMode: NameTruncation,
    nameLines: Int,
    onClick: () -> Unit,
    onIconClick: (() -> Unit)?,
    onLongClick: () -> Unit,
) {
    val context = LocalContext.current
    val date = remember(entry.modified) {
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(entry.modified))
    }
    val subtitle = if (entry.isDirectory) {
        val stat = FolderSizes[entry.path]
        if (stat == null) date else "${Formatter.formatShortFileSize(context, stat.size)} · ${itemsText(stat.items)} · $date"
    } else {
        "${Formatter.formatShortFileSize(context, entry.size)} · $date"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_file),
            contentDescription = if (onIconClick != null) "Select folder" else null,
            modifier = Modifier
                .size(36.dp)
                .then(if (onIconClick != null) Modifier.clickable(onClick = onIconClick) else Modifier),
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            TruncatedText(entry.name, mode = nameMode, maxLines = nameLines)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (selected) Text("✓", style = MaterialTheme.typography.titleMedium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchRow(file: File, base: File, onClick: () -> Unit, onLongClick: () -> Unit) {
    val relative = file.parentFile?.path?.removePrefix(base.path)?.trimStart('/').orEmpty()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(if (file.isDirectory) R.drawable.ic_folder else R.drawable.ic_file),
            contentDescription = null,
            modifier = Modifier.size(36.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = relative.ifEmpty { "In this folder" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Full-screen details (file info, and for images camera, location and all EXIF tags). Same screen as the Gallery's. */
@Composable
private fun DetailsDialog(file: File, onDismiss: () -> Unit, onChanged: (File) -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.systemBars)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                HorizontalDivider()
                MediaDetailsScreen(file, Modifier.weight(1f), onChanged = onChanged)
            }
        }
    }
}

private data class FolderStats(val size: Long, val items: Int)

@Composable
private fun PropertiesDialog(entry: FileEntry, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val modified = remember(entry.modified) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(entry.modified))
    }
    // Folder size needs a walk of the whole tree: do it in the background, and stop if the dialog closes.
    val folderStats by produceState<FolderStats?>(null, entry.path) {
        if (entry.isDirectory) {
            value = withContext(Dispatchers.IO) {
                var size = 0L
                var count = 0
                val walk = entry.file.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
                for (file in walk) {
                    ensureActive()
                    if (file != entry.file) count++
                    if (file.isFile) size += file.length()
                }
                FolderStats(size, count)
            }
        }
    }

    val type = if (entry.isDirectory) "Folder" else mimeTypeOf(entry.file) ?: "File"
    val size = if (entry.isDirectory) {
        folderStats?.let { Formatter.formatFileSize(context, it.size) } ?: "Calculating…"
    } else {
        Formatter.formatFileSize(context, entry.size)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PropertyRow("Location", entry.file.parent ?: "/")
                PropertyRow("Type", type)
                PropertyRow("Size", size)
                if (entry.isDirectory) {
                    PropertyRow("Contains", folderStats?.let { "${it.items} items" } ?: "Calculating…")
                }
                PropertyRow("Modified", modified)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PropertyRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value)
    }
}

@Composable
internal fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true) },
        confirmButton = {
            TextButton(onClick = { onConfirm(text.trim()) }, enabled = text.isNotBlank()) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Used for everything irreversible. Never skipped. */
@Composable
internal fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
