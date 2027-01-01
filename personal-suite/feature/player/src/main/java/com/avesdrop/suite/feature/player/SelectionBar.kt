package com.avesdrop.suite.feature.player

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.media.AddToPlaylistDialog
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.PropertiesScreen
import com.avesdrop.suite.core.media.rescanFiles
import com.avesdrop.suite.core.storage.SuiteTrash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.avesdrop.suite.core.R as CoreR

// Moving to the trash outlasts the screen it was asked from.
private val trashing = MainScope()

/** Adds [item] to the selection, or takes it out. The order picked is kept. */
internal fun MutableList<String>.toggle(item: String) {
    if (!remove(item)) add(item)
}

private fun share(context: Context, files: List<File>) {
    val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) })
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    send.setType("video/*")
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // A clip with every uri makes the read permission cover all of them.
    val clip = ClipData.newRawUri(null, uris[0])
    for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
    send.clipData = clip
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app to share with", Toast.LENGTH_SHORT).show()
    }
}

/**
 * The bar at the bottom while something is selected. [count] is what is selected (videos, folders, films or
 * playlists) and [files] the videos that stands for.
 */
@Composable
internal fun VideoSelectionBar(
    count: Int,
    files: List<File>,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onPlay: (List<String>) -> Unit,
    trash: List<File> = emptyList(), // what Delete moves to the trash; none hides it
    trashNote: String = "",
    properties: Boolean = false, // whether the selection is files that have them
    onRenamed: (String, String) -> Unit = { _, _ -> },
    onChanged: () -> Unit = {}, // files were trashed or edited: read the list again
    onRename: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null, // out of a playlist, or the playlist itself
    removeLabel: String = "Remove from playlist",
) {
    val context = LocalContext.current
    remember { WatchStore.ensureLoaded(context) }
    val store = remember { PlaylistStore.get(context, "video") }
    var adding by remember { mutableStateOf(false) }
    var confirmTrash by remember { mutableStateOf(false) }
    var showing by remember { mutableStateOf<List<File>?>(null) }
    BackHandler { onClear() }

    val paths = files.map { it.path }.distinct()
    val watched = paths.isNotEmpty() && paths.all { WatchStore.get(it)?.watched == true }

    Surface(tonalElevation = 6.dp) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(CoreR.drawable.ic_s_close, "Clear selection", onClick = onClear)
                Text("$count selected", Modifier.weight(1f))
                IconAction(CoreR.drawable.ic_s_select_all, "Select all", onClick = onSelectAll)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                val any = paths.isNotEmpty()
                IconAction(CoreR.drawable.ic_s_play, "Play", enabled = any) {
                    onClear()
                    onPlay(paths)
                }
                IconAction(CoreR.drawable.ic_s_playlist_add, "Add to playlist", enabled = any) { adding = true }
                IconAction(
                    if (watched) CoreR.drawable.ic_s_unwatched else CoreR.drawable.ic_s_watched,
                    if (watched) "Mark as not watched" else "Mark as watched",
                    enabled = any,
                ) { WatchStore.setWatched(context, paths, !watched) }
                IconAction(CoreR.drawable.ic_s_share, "Share", enabled = any) { share(context, paths.map(::File)) }
                if (onRename != null) IconAction(CoreR.drawable.ic_s_edit, "Rename", onClick = onRename)
                if (onRemove != null) IconAction(CoreR.drawable.ic_s_playlist_remove, removeLabel, onClick = onRemove)
                if (trash.isNotEmpty()) IconAction(CoreR.drawable.ic_s_delete, "Move to trash") { confirmTrash = true }
                if (properties) {
                    IconAction(CoreR.drawable.ic_s_info, "Properties", enabled = paths.size in 1..2) {
                        showing = paths.map(::File)
                    }
                }
            }
        }
    }

    if (adding) {
        AddToPlaylistDialog(store, paths, onAdded = onClear) { adding = false }
    }
    if (confirmTrash) {
        AlertDialog(
            onDismissRequest = { confirmTrash = false },
            title = { Text("Move to trash?") },
            text = { Text(trashNote) },
            confirmButton = {
                TextButton(onClick = {
                    confirmTrash = false
                    val app = context.applicationContext
                    val doomed = trash.toList()
                    val gone = paths
                    val changed = onChanged
                    onClear()
                    trashing.launch {
                        val failed = withContext(Dispatchers.IO) { doomed.count { !SuiteTrash.trash(app, it) } }
                        rescanFiles(app, gone)
                        if (failed > 0) Toast.makeText(app, "Couldn't move $failed to the trash", Toast.LENGTH_LONG).show()
                        changed()
                    }
                }) { Text("Move to trash") }
            },
            dismissButton = { TextButton(onClick = { confirmTrash = false }) { Text("Cancel") } },
        )
    }
    showing?.let { shown ->
        var renamed by remember { mutableStateOf(false) }
        PropertiesScreen(
            shown,
            onChanged = { old, now ->
                if (old.path != now.path) {
                    store.replacePath(old.path, now.path)
                    WatchStore.replacePath(context, old.path, now.path)
                    onRenamed(old.path, now.path)
                    renamed = true
                }
                onChanged()
            },
        ) {
            showing = null
            // The selection still names the old file.
            if (renamed) onClear()
        }
    }
}
