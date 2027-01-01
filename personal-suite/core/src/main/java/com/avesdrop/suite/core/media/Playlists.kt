package com.avesdrop.suite.core.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.graphics.Color
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import com.avesdrop.suite.core.R
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.design.rememberKeptListState

/** A named list of file paths. Playlists only point at files; nothing is copied. */
data class Playlist(val id: String, val name: String, val items: List<String>)

/**
 * The playlists of one kind ("video" or "music"), kept in a small JSON file in the app's storage. One shared instance
 * per kind, so every tab and screen sees the same lists. [playlists] is Compose state: UI reading it updates itself.
 */
class PlaylistStore private constructor(private val file: File) {

    var playlists by mutableStateOf(load())
        private set

    private fun load(): List<Playlist> =
        runCatching {
            val array = JSONArray(file.readText())
            (0 until array.length()).map { index ->
                val entry = array.getJSONObject(index)
                val items = entry.getJSONArray("items")
                Playlist(entry.getString("id"), entry.getString("name"), (0 until items.length()).map { items.getString(it) })
            }
        }.getOrDefault(emptyList())

    private fun commit(next: List<Playlist>) {
        playlists = next
        val array = JSONArray()
        for (playlist in next) {
            array.put(
                JSONObject()
                    .put("id", playlist.id)
                    .put("name", playlist.name)
                    .put("items", JSONArray(playlist.items)),
            )
        }
        runCatching { file.writeText(array.toString()) }
    }

    fun get(id: String): Playlist? = playlists.firstOrNull { it.id == id }

    fun create(name: String, items: List<String> = emptyList()): Playlist {
        val playlist = Playlist(UUID.randomUUID().toString(), name.trim().ifEmpty { "Playlist" }, items)
        commit(playlists + playlist)
        return playlist
    }

    fun rename(id: String, name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        commit(playlists.map { if (it.id == id) it.copy(name = clean) else it })
    }

    fun delete(id: String) = commit(playlists.filter { it.id != id })

    /** Adds [paths] to the end of the playlist (a path already in it is added again; a playlist may repeat a file). */
    fun add(id: String, paths: List<String>) =
        commit(playlists.map { if (it.id == id) it.copy(items = it.items + paths) else it })

    /** Favorites is an ordinary playlist with a fixed name, so it also shows up in the Playlists page. */
    fun isFavorite(path: String): Boolean = playlists.firstOrNull { it.name == FAVORITES }?.items?.contains(path) == true

    /** Adds [path] to Favorites (making the playlist if needed), or takes it out when it is already there. */
    fun toggleFavorite(path: String) {
        val favorites = playlists.firstOrNull { it.name == FAVORITES }
        when {
            favorites == null -> create(FAVORITES, listOf(path))
            path in favorites.items ->
                commit(playlists.map { if (it.id == favorites.id) it.copy(items = it.items.filter { item -> item != path }) else it })
            else -> add(favorites.id, listOf(path))
        }
    }

    /** After a folder was renamed: points every item inside it at the new location. */
    fun replacePrefix(oldPrefix: String, newPrefix: String) =
        commit(playlists.map { playlist ->
            playlist.copy(items = playlist.items.map { if (it.startsWith(oldPrefix)) newPrefix + it.removePrefix(oldPrefix) else it })
        })

    /** After one file was renamed: points every item that was it at its new name. */
    fun replacePath(oldPath: String, newPath: String) {
        if (playlists.none { oldPath in it.items }) return
        commit(playlists.map { playlist -> playlist.copy(items = playlist.items.map { if (it == oldPath) newPath else it }) })
    }

    fun removeAt(id: String, index: Int) =
        commit(playlists.map { playlist ->
            if (playlist.id == id && index in playlist.items.indices) {
                playlist.copy(items = playlist.items.filterIndexed { i, _ -> i != index })
            } else {
                playlist
            }
        })

    companion object {
        const val FAVORITES = "Favorites"

        private val instances = HashMap<String, PlaylistStore>()

        fun get(context: Context, kind: String): PlaylistStore = synchronized(instances) {
            instances.getOrPut(kind) { PlaylistStore(File(context.applicationContext.filesDir, "playlists_$kind.json")) }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Shared playlist UI
// ---------------------------------------------------------------------------------------------------------------

/** A dialog with one text field, for naming or renaming a playlist. */
@Composable
fun NamePromptDialog(title: String, initial: String, confirmLabel: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true) },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }, enabled = text.isNotBlank()) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Pick a playlist (or make a new one) to add [paths] to. */
@Composable
fun AddToPlaylistDialog(
    store: PlaylistStore,
    paths: List<String>,
    onAdded: () -> Unit = {}, // only when the songs went somewhere, not on Cancel
    onDismiss: () -> Unit,
) {
    var naming by remember { mutableStateOf(false) }
    if (naming) {
        NamePromptDialog(
            title = "New playlist",
            initial = "",
            confirmLabel = "Create",
            onConfirm = { name ->
                store.create(name, paths)
                onAdded()
                onDismiss()
            },
            onDismiss = { naming = false },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to playlist") },
        text = {
            Column {
                store.playlists.forEach { playlist ->
                    TextButton(onClick = {
                        store.add(playlist.id, paths)
                        onAdded()
                        onDismiss()
                    }) { Text(playlist.name + "  (" + playlist.items.size + ")") }
                }
                TextButton(onClick = { naming = true }) { Text("New playlist…") }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** What is picked on the playlists page: playlists in the list, or places in the open one, in the order picked. */
class PlaylistSelection {
    val lists = mutableStateListOf<String>()
    val items = mutableStateListOf<Int>()

    fun clear() {
        lists.clear()
        items.clear()
    }
}

/**
 * The playlists page: the list of playlists, or (when [openId] is set) one playlist's items.
 * [itemRow] draws one item; [onPlay] gets the playlist and the index of the item to start from. With [selection]
 * a long press selects, and the caller shows what can be done with it; without, a playlist has a menu of its own.
 * [showTitle] is off where the caller already names the page.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlaylistsPage(
    store: PlaylistStore,
    openId: String?,
    onOpenChange: (String?) -> Unit,
    onPlay: (Playlist, Int) -> Unit,
    itemRow: @Composable (path: String) -> Unit,
    modifier: Modifier = Modifier,
    scrollKey: String = "video", // keeps the scroll positions of the video and music playlists apart
    selection: PlaylistSelection? = null,
    showTitle: Boolean = true,
) {
    val playlists = store.playlists
    val open = openId?.let { id -> playlists.firstOrNull { it.id == id } }
    var naming by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Playlist?>(null) }
    var deleting by remember { mutableStateOf<Playlist?>(null) }

    Column(modifier.fillMaxSize()) {
        if (open == null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (showTitle) {
                    Text("Playlists", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                IconAction(R.drawable.ic_s_add, "New playlist") { naming = true }
            }
            if (playlists.isEmpty()) {
                Text(
                    "No playlists yet. Long-press a file and choose Add to playlist, or create an empty one.",
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(Modifier.weight(1f), state = rememberKeptListState("playlists:$scrollKey")) {
                itemsIndexed(playlists, key = { _, playlist -> playlist.id }) { _, playlist ->
                    var menu by remember { mutableStateOf(false) }
                    Column {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(picked(selection?.lists?.contains(playlist.id) == true))
                                .combinedClickable(
                                    onClick = {
                                        if (selection != null && selection.lists.isNotEmpty()) {
                                            selection.lists.toggle(playlist.id)
                                        } else {
                                            onOpenChange(playlist.id)
                                        }
                                    },
                                    onLongClick = { if (selection != null) selection.lists.toggle(playlist.id) else menu = true },
                                )
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(playlist.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            Text("${playlist.items.size} items", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; renaming = playlist })
                            DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; deleting = playlist })
                        }
                        HorizontalDivider()
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(R.drawable.ic_s_back, "Back to playlists") { onOpenChange(null) }
                if (showTitle) {
                    Text(open.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                IconAction(R.drawable.ic_s_play, "Play", enabled = open.items.isNotEmpty()) { onPlay(open, 0) }
                IconAction(R.drawable.ic_s_edit, "Rename") { renaming = open }
                IconAction(R.drawable.ic_s_delete, "Delete") { deleting = open }
            }
            HorizontalDivider()
            if (open.items.isEmpty()) {
                Text("This playlist is empty.", modifier = Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(Modifier.weight(1f), state = rememberKeptListState("playlists:$scrollKey:${open.id}")) {
                itemsIndexed(open.items, key = { index, path -> "$index:$path" }) { index, path ->
                    val selecting = selection != null && selection.items.isNotEmpty()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(picked(selection?.items?.contains(index) == true))
                            .combinedClickable(
                                onClick = { if (selecting) selection?.items?.toggle(index) else onPlay(open, index) },
                                onLongClick = { selection?.items?.toggle(index) },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) { itemRow(path) }
                        if (!selecting) IconAction(R.drawable.ic_s_close, "Remove") { store.removeAt(open.id, index) }
                    }
                }
            }
        }
    }

    if (naming) {
        NamePromptDialog(
            title = "New playlist",
            initial = "",
            confirmLabel = "Create",
            onConfirm = { name ->
                store.create(name)
                naming = false
            },
            onDismiss = { naming = false },
        )
    }
    renaming?.let { playlist ->
        NamePromptDialog(
            title = "Rename playlist",
            initial = playlist.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                store.rename(playlist.id, name)
                renaming = null
            },
            onDismiss = { renaming = null },
        )
    }
    deleting?.let { playlist ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete playlist?") },
            text = { Text("\"${playlist.name}\" is deleted. The files in it are not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    store.delete(playlist.id)
                    if (open?.id == playlist.id) onOpenChange(null)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

private fun <T> MutableList<T>.toggle(item: T) {
    if (!remove(item)) add(item)
}

@Composable
private fun picked(selected: Boolean): Color =
    if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
