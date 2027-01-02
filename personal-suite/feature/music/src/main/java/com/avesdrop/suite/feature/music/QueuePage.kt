package com.avesdrop.suite.feature.music

import androidx.compose.foundation.lazy.rememberLazyListState
import com.avesdrop.suite.core.tabs.ScrollToSelected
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
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import com.avesdrop.suite.core.design.rememberKeptListState

/**
 * The play queues, one per tab. The selected tab is the one in the player: tap a song to jump, reorder or remove with
 * the buttons, and save the whole queue as a playlist.
 */
@Composable
internal fun QueuePage(
    controller: MediaController?,
    snapshot: PlayerSnapshot,
    store: PlaylistStore,
    modifier: Modifier = Modifier,
) {
    var saving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SavedQueue?>(null) }
    val board by QueueManager.board.collectAsState()

    Column(modifier.fillMaxSize()) {
        val queueTabs = rememberLazyListState()
        ScrollToSelected(queueTabs, board.queues.indexOfFirst { it.id == board.active.id }, board.queues.size)
        Row(verticalAlignment = Alignment.CenterVertically) {
            LazyRow(
                state = queueTabs,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(board.queues, key = { it.id }) { queue ->
                    FilterChip(
                        selected = queue.id == board.active.id,
                        onClick = { QueueManager.switchTo(queue.id) },
                        label = { Text(queue.name, maxLines = 1) },
                    )
                }
            }
            IconAction(CoreR.drawable.ic_s_add, "New queue") { QueueManager.newQueue() }
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue (${snapshot.items.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconAction(CoreR.drawable.ic_s_playlist_add, "Save as playlist", enabled = snapshot.items.isNotEmpty()) { saving = true }
            IconAction(CoreR.drawable.ic_s_clear_all, "Clear queue", enabled = snapshot.items.isNotEmpty()) { controller?.clearMediaItems() }
            IconAction(
                CoreR.drawable.ic_s_delete,
                "Delete queue",
                enabled = board.queues.size > 1 || snapshot.items.isNotEmpty(),
            ) { deleting = board.active }
        }
        if (snapshot.items.isEmpty()) {
            Text(
                "The queue is empty. Play a song from Songs or a playlist.",
                modifier = Modifier.padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(Modifier.weight(1f), state = rememberKeptListState("music:queue:${board.active.id}")) {
            itemsIndexed(snapshot.items, key = { index, item -> "$index:${item.mediaId}" }) { index, item ->
                val current = index == snapshot.index
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            controller?.seekToDefaultPosition(index)
                            controller?.prepare()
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
                    IconAction(CoreR.drawable.ic_s_up, "Move up", enabled = index > 0) { controller?.moveMediaItem(index, index - 1) }
                    IconAction(CoreR.drawable.ic_s_down, "Move down", enabled = index < snapshot.items.lastIndex) {
                        controller?.moveMediaItem(index, index + 1)
                    }
                    IconAction(CoreR.drawable.ic_s_close, "Remove") { controller?.removeMediaItem(index) }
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
    deleting?.let { queue ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete queue?") },
            text = { Text("\"${queue.name}\" is removed. The songs themselves are not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    QueueManager.delete(queue.id)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
