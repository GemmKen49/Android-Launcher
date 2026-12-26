package com.avesdrop.suite.feature.workspace

import android.webkit.MimeTypeMap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal fun isAudioPath(path: String): Boolean =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase())?.startsWith("audio/") == true

/** Formats the preview and the export can both show. */
private val PICTURE_FORMATS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp")

/**
 * Picks videos, pictures and songs, kept in the order they were tapped. With [lane] set, only songs are offered, for
 * that extra track.
 */
@Composable
internal fun MediaPickerDialog(
    kind: ClipKind,
    lane: Lane?,
    onKind: (ClipKind) -> Unit,
    onPick: (List<Clip>) -> Unit,
    onDismiss: () -> Unit,
    replacing: Boolean = false, // one file in another's place: [kind] stays of the same sort and a tap picks at once
) {
    var picked by remember { mutableStateOf(emptyList<Clip>()) }
    /** A second tap on the same file takes it out again. */
    fun toggle(clip: Clip) {
        if (replacing) {
            onPick(listOf(clip))
            return
        }
        picked = if (picked.any { it.path == clip.path }) picked.filterNot { it.path == clip.path } else picked + clip
    }
    fun number(path: String): Int = picked.indexOfFirst { it.path == path } + 1
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (replacing) "Replace with" else if (lane == null) "Add to timeline" else "Add ${lane.name.lowercase()}")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (lane == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val options = if (replacing) listOf(ClipKind.Video, ClipKind.Image) else ClipKind.entries.toList()
                        options.filter { !replacing || kind != ClipKind.Audio }.forEach { option ->
                            FilterChip(selected = kind == option, onClick = { onKind(option) }, label = { Text(option.name) })
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(380.dp)) {
                    when (kind) {
                        ClipKind.Video -> VideoList(::number, ::toggle)
                        ClipKind.Image -> ImageGrid(::number, ::toggle)
                        ClipKind.Audio -> AudioList(::number, ::toggle)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(picked) }, enabled = picked.isNotEmpty()) {
                Text(if (picked.isEmpty()) "Add" else "Add (${picked.size})")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** "Loading…", "Nothing found", or [content]. */
@Composable
private fun <T> Loaded(list: List<T>?, content: @Composable (List<T>) -> Unit) {
    when {
        list == null -> Text("Loading…")
        list.isEmpty() -> Text("Nothing found")
        else -> content(list)
    }
}

@Composable
private fun VideoList(number: (String) -> Int, onPick: (Clip) -> Unit) {
    val context = LocalContext.current
    val videos by produceState<List<VideoItem>?>(null) { value = withContext(Dispatchers.IO) { loadVideos(context) } }
    Loaded(videos) { list ->
        LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.path }) { video ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onPick(Clip(System.nanoTime(), video.path, video.name, video.durationMs, 0L, video.durationMs)) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    VideoThumb(video, Modifier.width(80.dp).height(45.dp))
                    PickNumber(number(video.path))
                    Column(Modifier.weight(1f)) {
                        Text(video.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        Text(durationLabel(video.durationMs), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageGrid(number: (String) -> Int, onPick: (Clip) -> Unit) {
    val context = LocalContext.current
    val images by produceState<List<ImageItem>?>(null) {
        value = withContext(Dispatchers.IO) { loadImages(context).filter { File(it.path).extension.lowercase() in PICTURE_FORMATS } }
    }
    Loaded(images) { list ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(80.dp),
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(list, key = { it.path }) { image ->
                Box(
                    Modifier.aspectRatio(1f).clickable {
                        onPick(
                            Clip(
                                System.nanoTime(), image.path, File(image.path).name, IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS,
                                kind = ClipKind.Image,
                            ),
                        )
                    },
                ) {
                    ImageThumb(image, Modifier.fillMaxSize())
                    PickNumber(number(image.path), Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
            }
        }
    }
}

@Composable
private fun AudioList(number: (String) -> Int, onPick: (Clip) -> Unit) {
    val context = LocalContext.current
    val songs by produceState<List<AudioItem>?>(null) { value = withContext(Dispatchers.IO) { loadAudio(context) } }
    Loaded(songs) { list ->
        LazyColumn(Modifier.fillMaxSize()) {
            items(list.filter { it.durationMs > 0 }, key = { it.path }) { song ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            onPick(Clip(System.nanoTime(), song.path, song.title, song.durationMs, 0L, song.durationMs, kind = ClipKind.Audio))
                        }
                        .padding(vertical = 8.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PickNumber(number(song.path))
                        Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(
                        "${song.artist} · ${durationLabel(song.durationMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The place of a picked file in the order, or nothing when it isn't picked. */
@Composable
private fun PickNumber(number: Int, modifier: Modifier = Modifier) {
    if (number > 0) {
        Box(modifier.size(22.dp).background(MaterialTheme.colorScheme.primary, CircleShape), contentAlignment = Alignment.Center) {
            Text("$number", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall)
        }
    }
}
