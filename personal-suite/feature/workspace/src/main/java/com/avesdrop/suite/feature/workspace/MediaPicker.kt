package com.avesdrop.suite.feature.workspace

import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import android.webkit.MimeTypeMap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.graphics.Color
import com.avesdrop.suite.core.design.FullScreenDialog
import com.avesdrop.suite.core.design.TruncatedText
import com.avesdrop.suite.core.design.rememberKeptGridState
import com.avesdrop.suite.core.prefs.SuitePrefs
import com.avesdrop.suite.core.prefs.WorkspacePrefs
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
 * Picks videos, pictures and songs, kept in the order they were tapped. With [soundsOnly], only songs are offered.
 */
@Composable
internal fun MediaPickerDialog(
    kind: ClipKind,
    onKind: (ClipKind) -> Unit,
    onPick: (List<Clip>) -> Unit,
    onDismiss: () -> Unit,
    soundsOnly: Boolean = false,
    replacing: Boolean = false, // one file in another's place: [kind] stays of the same sort and a tap picks at once
    single: String? = null, // only one file is wanted, and this is the title
    kinds: List<ClipKind> = emptyList(), // with [single]: the sorts to choose between
    onColor: ((List<Clip>) -> Unit)? = null, // for a new video: offers a plain color, along with what was picked so far
) {
    var picked by remember { mutableStateOf(emptyList<Clip>()) }
    /** A second tap on the same file takes it out again. */
    fun toggle(clip: Clip) {
        if (replacing || single != null) {
            onPick(listOf(clip))
            return
        }
        picked = if (picked.any { it.path == clip.path }) picked.filterNot { it.path == clip.path } else picked + clip
    }
    fun number(path: String): Int = picked.indexOfFirst { it.path == path } + 1
    val title = single ?: if (replacing) "Replace with" else if (soundsOnly) "Add audio" else "Add to timeline"
    FullScreenDialog(
        title = title,
        onDismiss = onDismiss,
        actions = {
            if (!replacing && single == null) {
                TextButton(onClick = { onPick(picked) }, enabled = picked.isNotEmpty()) {
                    Text(if (picked.isEmpty()) "Add" else "Add (${picked.size})")
                }
            }
        },
    ) {
        if (!soundsOnly && (single == null || kinds.size > 1)) {
            Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val options = when {
                    single != null -> kinds
                    replacing -> listOf(ClipKind.Video, ClipKind.Image)
                    else -> listOf(ClipKind.Video, ClipKind.Image, ClipKind.Audio)
                }
                options.filter { !replacing || kind != ClipKind.Audio }.forEach { option ->
                    FilterChip(selected = kind == option, onClick = { onKind(option) }, label = { Text(option.name) })
                }
            }
        }
        if (onColor != null) {
            OutlinedButton(onClick = { onColor(picked) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Icon(painterResource(R.drawable.ic_ws_brush), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Select colour")
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp)) {
            when (kind) {
                ClipKind.Video -> VideoGrid(::number, ::toggle)
                ClipKind.Image -> ImageGrid(::number, ::toggle)
                ClipKind.Audio -> AudioList(::number, ::toggle)
                ClipKind.Text -> Unit // words are typed in the editor, not picked
            }
        }
    }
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

/** Videos as cards; how many across and how long names are shown come from the settings. */
@Composable
private fun VideoGrid(number: (String) -> Int, onPick: (Clip) -> Unit) {
    val context = LocalContext.current
    val prefs = remember { SuitePrefs.get(context) }
    val look by prefs.workspacePrefs.collectAsState(initial = WorkspacePrefs())
    val videos by produceState<List<VideoItem>?>(null) { value = withContext(Dispatchers.IO) { loadVideos(context) } }
    Loaded(videos) { list ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(look.videoColumns),
            modifier = Modifier.fillMaxSize(),
            state = rememberKeptGridState("workspace:videos"),
            contentPadding = PaddingValues(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(list, key = { it.path }) { video ->
                Card(onClick = { onPick(Clip(System.nanoTime(), video.path, video.name, video.durationMs, 0L, video.durationMs)) }) {
                    Box {
                        VideoThumb(video, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                        PickNumber(number(video.path), Modifier.align(Alignment.TopEnd).padding(6.dp))
                        Text(
                            durationLabel(video.durationMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(6.dp)
                                .background(Color.Black.copy(alpha = 0.6f))
                                .padding(horizontal = 4.dp),
                        )
                    }
                    TruncatedText(
                        video.name,
                        mode = look.truncation,
                        maxLines = look.titleLines,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                    )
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
