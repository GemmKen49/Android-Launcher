package com.avesdrop.suite.feature.workspace

import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import com.avesdrop.suite.core.media.WaveformCache
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.design.rememberKeptListState

private fun preciseLabel(ms: Long): String {
    val total = ms.coerceAtLeast(0)
    val minutes = total / 60_000
    val seconds = (total % 60_000) / 1000.0
    return String.format(Locale.US, "%d:%04.1f", minutes, seconds)
}

/** A file that does not exist yet next to [base] ("name (edit).ext", then "name (edit 2).ext", …). */
private fun editedCopy(base: File, extension: String): File {
    var n = 1
    while (true) {
        val suffix = if (n == 1) "(edit)" else "(edit $n)"
        val candidate = File(base.parentFile, "${base.nameWithoutExtension} $suffix.$extension")
        if (!candidate.exists()) return candidate
        n++
    }
}

/**
 * Workspace > Audio: pick a song, choose a part with the two handles, then trim (keep that part) or cut (remove it).
 * The audio is copied, not re-encoded. Saving asks whether to make a copy or overwrite the original.
 */
@Composable
internal fun AudioEditorPage(incoming: String?, onIncomingHandled: () -> Unit, onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    val songs by produceState<List<AudioItem>?>(null) { value = withContext(Dispatchers.IO) { loadAudio(context) } }
    var pickedPath by rememberSaveable { mutableStateOf<String?>(null) }
    // Looked up on its own when the library doesn't have the file (yet).
    val picked by produceState<AudioItem?>(null, pickedPath, songs) {
        val path = pickedPath
        value = if (path == null) null else songs?.firstOrNull { it.path == path } ?: withContext(Dispatchers.IO) { readAudio(path) }
    }
    LaunchedEffect(incoming) {
        if (incoming != null) {
            pickedPath = incoming
            onIncomingHandled()
        }
    }

    val song = picked
    if (song == null || song.path != pickedPath) {
        SongPicker(songs) { pickedPath = it.path }
    } else {
        BackHandler { pickedPath = null }
        key(song.path) { AudioEditorScreen(song, onClose = { pickedPath = null }, onBusy = onBusy) }
    }
}

@Composable
private fun SongPicker(songs: List<AudioItem>?, onPick: (AudioItem) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Text("Pick a song to edit", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(16.dp))
        when {
            songs == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            songs.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No songs found") }
            else -> LazyColumn(Modifier.fillMaxSize(), state = rememberKeptListState("workspace:audio")) {
                items(songs, key = { it.path }) { song ->
                    Column(Modifier.fillMaxWidth().clickable { onPick(song) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = "${song.artist} · ${durationLabel(song.durationMs)}",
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
}

@Composable
private fun AudioEditorScreen(song: AudioItem, onClose: () -> Unit, onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember(song.path) { File(song.path) }
    val duration = song.durationMs.coerceAtLeast(1000L)
    val target by produceState<CutTarget?>(null, song.path) { value = withContext(Dispatchers.IO) { AudioCutter.targetFor(file) } }
    val peaks by produceState<FloatArray?>(null, song.path) { value = WaveformCache.peaks(context, song.path) }

    var range by remember(song.path) { mutableStateOf(0f..duration.toFloat()) }
    var keepSelection by rememberSaveable(song.path) { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    DisposableEffect(saving) {
        onBusy(saving)
        onDispose { onBusy(false) } // also when the editor closes itself right after saving
    }
    var asking by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var playhead by remember { mutableStateOf<Float?>(null) }

    // Preview of the selected part. The player is released when the editor closes.
    val player = remember(song.path) { MediaPlayer() }
    DisposableEffect(player) { onDispose { runCatching { player.release() } } }
    LaunchedEffect(playing) {
        if (!playing) {
            runCatching { if (player.isPlaying) player.pause() }
            playhead = null
            return@LaunchedEffect
        }
        runCatching {
            player.reset()
            player.setDataSource(song.path)
            player.prepare()
            player.seekTo(range.start.toInt())
            player.start()
        }.onFailure {
            playing = false
            return@LaunchedEffect
        }
        while (playing) {
            val position = runCatching { player.currentPosition }.getOrDefault(0)
            playhead = position.toFloat()
            if (position >= range.endInclusive || !player.isPlaying) playing = false
            kotlinx.coroutines.delay(50)
        }
    }

    fun toast(text: String) = Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }

    fun save(overwrite: Boolean) {
        val outType = target ?: return
        val start = range.start.toLong()
        val end = range.endInclusive.toLong()
        saving = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val finalFile = if (overwrite) file else editedCopy(file, outType.extension)
                    // Always written to a temp file first, so a failure never damages the original.
                    val temp = File(file.parentFile, ".edit_${System.nanoTime()}.${outType.extension}")
                    AudioCutter.write(file, temp, outType, start, end, keepSelection)
                    if (overwrite) {
                        temp.copyTo(finalFile, overwrite = true)
                        temp.delete()
                    } else {
                        if (!temp.renameTo(finalFile)) {
                            temp.copyTo(finalFile)
                            temp.delete()
                        }
                    }
                    MediaScannerConnection.scanFile(context.applicationContext, arrayOf(finalFile.path), null, null)
                    finalFile
                }
            }
            saving = false
            result.onSuccess { toast(if (overwrite) "Saved over ${it.name}" else "Saved ${it.name}") }
                .onFailure { toast("Couldn't save: ${it.message ?: "unknown error"}") }
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconAction(CoreR.drawable.ic_s_back, "Back to songs", onClick = onClose)
            Column(Modifier.weight(1f)) {
                Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }

        val outType = target
        if (outType == null) {
            Text(
                text = "This format can't be cut without re-encoding yet. Songs in AAC (.m4a, .aac) and Opus (.opus, .webm, .ogg) are supported.",
                color = MaterialTheme.colorScheme.error,
            )
        }

        // Waveform with the chosen part highlighted.
        val bars = peaks
        val inactive = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
        val active = MaterialTheme.colorScheme.primary
        val removed = MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            if (bars == null) return@Canvas
            val slot = size.width / bars.size
            val barWidth = slot * 0.6f
            bars.forEachIndexed { i, value ->
                val midMs = (i + 0.5f) / bars.size * duration
                val inside = midMs in range.start..range.endInclusive
                val color = if (inside == keepSelection) active else if (keepSelection) inactive else removed
                val h = (size.height * value).coerceAtLeast(4f)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(i * slot + (slot - barWidth) / 2, (size.height - h) / 2),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 2),
                )
            }
            playhead?.let { x ->
                val px = (x / duration).coerceIn(0f, 1f) * size.width
                drawRect(color = active, topLeft = Offset(px, 0f), size = Size(2f, size.height))
            }
        }

        RangeSlider(
            value = range,
            onValueChange = { range = it; if (playing) playing = false },
            valueRange = 0f..duration.toFloat(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Start ${preciseLabel(range.start.toLong())}")
            Text("Selection ${preciseLabel((range.endInclusive - range.start).toLong())}")
            Text("End ${preciseLabel(range.endInclusive.toLong())}")
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = keepSelection, onClick = { keepSelection = true })
            Text("Trim: keep the selection", Modifier.clickable { keepSelection = true })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = !keepSelection, onClick = { keepSelection = false })
            Text("Cut: remove the selection", Modifier.clickable { keepSelection = false })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconAction(
                if (playing) CoreR.drawable.ic_s_stop else CoreR.drawable.ic_s_play,
                if (playing) "Stop" else "Preview selection",
            ) { playing = !playing }
            IconAction(
                CoreR.drawable.ic_s_save,
                "Save",
                enabled = outType != null && !saving && range.endInclusive - range.start >= 500f,
            ) { asking = true }
        }
    }

    if (asking) {
        // Overwriting is only offered when the result has the same file type as the original.
        val canOverwrite = target?.extension.equals(file.extension, ignoreCase = true)
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Save") },
            text = {
                Text(
                    if (canOverwrite) "Make a copy next to the original, or replace the original file?"
                    else "Make a copy next to the original (as .${target?.extension}). Replacing the original is only offered when the file type stays the same."
                )
            },
            confirmButton = {
                TextButton(onClick = { asking = false; save(overwrite = false) }) { Text("Save a copy") }
            },
            dismissButton = {
                Row {
                    if (canOverwrite) TextButton(onClick = { asking = false; save(overwrite = true) }) { Text("Overwrite") }
                    TextButton(onClick = { asking = false }) { Text("Cancel") }
                }
            },
        )
    }
    if (saving) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Saving") },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = {},
        )
    }
}
