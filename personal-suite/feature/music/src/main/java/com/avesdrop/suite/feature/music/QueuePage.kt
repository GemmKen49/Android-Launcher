package com.avesdrop.suite.feature.music

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import com.avesdrop.suite.core.media.NamePromptDialog
import com.avesdrop.suite.core.media.PlaylistStore
import java.io.File

/** The play queue: tap to jump, ↑ ↓ to reorder, ✕ to remove, and the whole queue can be saved as a playlist. */
@Composable
internal fun QueuePage(
    controller: MediaController?,
    snapshot: PlayerSnapshot,
    store: PlaylistStore,
    modifier: Modifier = Modifier,
) {
    var saving by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue (${snapshot.items.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { saving = true }, enabled = snapshot.items.isNotEmpty()) { Text("Save as playlist") }
            TextButton(onClick = { controller?.clearMediaItems() }, enabled = snapshot.items.isNotEmpty()) { Text("Clear") }
        }
        if (snapshot.items.isEmpty()) {
            Text(
                "The queue is empty. Play a song from Songs or a playlist.",
                modifier = Modifier.padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(snapshot.items, key = { index, item -> "$index:${item.mediaId}" }) { index, item ->
                val current = index == snapshot.index
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            controller?.seekToDefaultPosition(index)
                            controller?.play()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(start = 16.dp, top = 8.dp, bottom = 8.dp)) {
                        Text(
                            text = item.mediaMetadata.title?.toString() ?: File(item.mediaId).nameWithoutExtension,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        item.mediaMetadata.artist?.let {
                            Text(
                                text = it.toString(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    TextButton(onClick = { controller?.moveMediaItem(index, index - 1) }, enabled = index > 0) { Text("↑") }
                    TextButton(onClick = { controller?.moveMediaItem(index, index + 1) }, enabled = index < snapshot.items.lastIndex) { Text("↓") }
                    TextButton(onClick = { controller?.removeMediaItem(index) }) { Text("✕") }
                }
            }
        }
    }

    if (saving) {
        NamePromptDialog(
            title = "Save queue as playlist",
            initial = "",
            confirmLabel = "Save",
            onConfirm = { name ->
                store.create(name, snapshot.items.map { it.mediaId })
                saving = false
            },
            onDismiss = { saving = false },
        )
    }
}
