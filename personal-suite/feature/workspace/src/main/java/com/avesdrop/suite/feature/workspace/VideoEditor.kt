@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.media.MediaScannerConnection
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

private const val DP_PER_SECOND = 50f
private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f)

private fun speedLabel(speed: Float): String =
    (if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()) + "×"

/**
 * Workspace > Video: a single-track timeline. The playhead stays in the middle and the timeline moves under it
 * when you drag. Split, cut before/after the playhead, delete, move, speed and volume per clip, undo/redo, and export
 * to Movies/Edited (H.264 + AAC, through Media3 Transformer). The source videos are never modified.
 */
@Composable
internal fun VideoEditorPage(incoming: String?, onIncomingHandled: () -> Unit, onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current

    var json by rememberSaveable { mutableStateOf("[]") }
    val clips = remember(json) { decodeClips(json) }
    val clipsNow by rememberUpdatedState(clips)
    var undoStack by remember { mutableStateOf(emptyList<String>()) }
    var redoStack by remember { mutableStateOf(emptyList<String>()) }
    var timeMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }

    var picking by remember { mutableStateOf(false) }
    var askSpeed by remember { mutableStateOf(false) }
    var askVolume by remember { mutableStateOf(false) }
    var askExport by remember { mutableStateOf(false) }
    var transformer by remember { mutableStateOf<Transformer?>(null) }
    var exportProgress by remember { mutableFloatStateOf(0f) }

    val exo = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(exo) {
        onDispose {
            transformer?.cancel()
            exo.release()
        }
    }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    /** Points the preview player at timeline position [t] and applies that clip's speed and volume. */
    fun seekPreview(list: List<Clip>, t: Long) {
        val located = list.locate(t) ?: return
        val clip = list[located.index]
        exo.seekTo(located.index, located.offsetMs)
        exo.playbackParameters = PlaybackParameters(clip.speed)
        exo.volume = min(1f, clip.volume) // the preview can't go above 100%; the export can
    }

    // Any change to the clips: reload the preview and stay at the same place.
    LaunchedEffect(json) {
        if (clips.isEmpty()) {
            exo.clearMediaItems()
            timeMs = 0L
            return@LaunchedEffect
        }
        exo.setMediaItems(
            clips.map { c ->
                MediaItem.Builder()
                    .setUri(android.net.Uri.fromFile(File(c.path)))
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(c.startMs).setEndPositionMs(c.endMs).build(),
                    )
                    .build()
            },
        )
        exo.prepare()
        timeMs = timeMs.coerceIn(0L, clips.totalMs())
        seekPreview(clips, timeMs)
    }

    // While playing, the playhead follows the player.
    LaunchedEffect(exo) {
        var lastIndex = -1
        while (true) {
            playing = exo.isPlaying
            val list = clipsNow
            if (exo.isPlaying && !dragging && list.isNotEmpty()) {
                val index = exo.currentMediaItemIndex.coerceIn(0, list.lastIndex)
                val clip = list[index]
                if (index != lastIndex) {
                    exo.playbackParameters = PlaybackParameters(clip.speed)
                    exo.volume = min(1f, clip.volume)
                    lastIndex = index
                }
                timeMs = list.startOf(index) + (exo.currentPosition / clip.speed).toLong()
            } else if (!exo.isPlaying) {
                lastIndex = -1
                if (exo.playbackState == Player.STATE_ENDED && list.isNotEmpty()) timeMs = list.totalMs()
            }
            delay(33)
        }
    }

    // Export progress.
    LaunchedEffect(transformer) {
        val running = transformer ?: return@LaunchedEffect
        val holder = ProgressHolder()
        while (transformer === running) {
            if (running.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) exportProgress = holder.progress / 100f
            delay(300)
        }
    }

    fun commit(new: List<Clip>, newTime: Long = timeMs) {
        if (exo.isPlaying) exo.pause()
        undoStack = (undoStack + json).takeLast(50)
        redoStack = emptyList()
        timeMs = newTime.coerceIn(0L, new.totalMs())
        json = new.encode()
    }

    fun setTime(t: Long) {
        timeMs = t.coerceIn(0L, clips.totalMs())
        seekPreview(clips, timeMs)
    }

    val located = clips.locate(timeMs)
    val current = located?.let { clips[it.index] }

    fun addVideo(video: VideoItem) {
        val clip = Clip(System.nanoTime(), video.path, video.name, video.durationMs, 0L, video.durationMs)
        commit(clips + clip, if (clips.isEmpty()) 0L else timeMs)
    }

    fun split() {
        val at = located ?: return
        val clip = clips[at.index]
        val point = clip.startMs + at.offsetMs
        if (point - clip.startMs < MIN_CLIP_MS || clip.endMs - point < MIN_CLIP_MS) {
            toast("Move the playhead further inside the clip")
            return
        }
        val first = clip.copy(id = System.nanoTime(), endMs = point)
        val second = clip.copy(id = System.nanoTime() + 1, startMs = point)
        commit(clips.toMutableList().also { it.removeAt(at.index); it.addAll(at.index, listOf(first, second)) })
    }

    fun cutBefore() {
        val at = located ?: return
        val clip = clips[at.index]
        val point = clip.startMs + at.offsetMs
        if (clip.endMs - point < MIN_CLIP_MS) {
            toast("Move the playhead further from the end")
            return
        }
        commit(clips.toMutableList().also { it[at.index] = clip.copy(startMs = point) }, at.clipStartMs)
    }

    fun cutAfter() {
        val at = located ?: return
        val clip = clips[at.index]
        val point = clip.startMs + at.offsetMs
        if (point - clip.startMs < MIN_CLIP_MS) {
            toast("Move the playhead further from the start")
            return
        }
        val updated = clip.copy(endMs = point)
        commit(clips.toMutableList().also { it[at.index] = updated }, at.clipStartMs + updated.timelineMs)
    }

    fun deleteClip() {
        val at = located ?: return
        commit(clips.toMutableList().also { it.removeAt(at.index) }, at.clipStartMs)
    }

    fun move(direction: Int) {
        val at = located ?: return
        val target = at.index + direction
        if (target !in clips.indices) return
        val list = clips.toMutableList()
        list.add(target, list.removeAt(at.index))
        commit(list, list.startOf(target) + (timeMs - at.clipStartMs))
    }

    fun updateCurrent(change: (Clip) -> Clip, newTime: (Clip, Clip) -> Long) {
        val at = located ?: return
        val old = clips[at.index]
        val updated = change(old)
        commit(clips.toMutableList().also { it[at.index] = updated }, newTime(old, updated))
    }

    fun undo() {
        val previous = undoStack.lastOrNull() ?: return
        if (exo.isPlaying) exo.pause()
        redoStack = redoStack + json
        undoStack = undoStack.dropLast(1)
        json = previous
    }

    fun redo() {
        val next = redoStack.lastOrNull() ?: return
        if (exo.isPlaying) exo.pause()
        undoStack = undoStack + json
        redoStack = redoStack.dropLast(1)
        json = next
    }

    fun togglePlay() {
        if (clips.isEmpty()) return
        if (exo.isPlaying) {
            exo.pause()
        } else {
            if (timeMs >= clips.totalMs() - 50) setTime(0L)
            exo.play()
        }
    }

    fun startExport() {
        val list = clips
        if (list.isEmpty()) return
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Edited").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val output = File(folder, "edit_$stamp.mp4")
        exportProgress = 0f
        val built = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    MediaScannerConnection.scanFile(context.applicationContext, arrayOf(output.path), null, null)
                    toast("Saved ${output.name} in Movies/Edited")
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    runCatching { output.delete() }
                    toast("Export failed: ${exportException.message ?: exportException.errorCodeName}")
                }
            })
            .build()
        transformer = built
        built.start(buildComposition(list), output.path)
    }

    Column(Modifier.fillMaxSize()) {
        // Preview
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            if (clips.isEmpty()) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Add a video to start editing", color = Color.White)
                    Button(onClick = { picking = true }) { Text("Add video") }
                }
            } else {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            this.player = exo
                            setBackgroundColor(android.graphics.Color.BLACK)
                        }
                    },
                    update = { view -> view.keepScreenOn = playing },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Transport
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(onClick = { togglePlay() }, enabled = clips.isNotEmpty()) { Text(if (playing) "Pause" else "Play") }
            Text(
                text = "${editorClock(timeMs)} / ${editorClock(clips.totalMs())}",
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = { undo() }, enabled = undoStack.isNotEmpty()) { Text("Undo") }
            TextButton(onClick = { redo() }, enabled = redoStack.isNotEmpty()) { Text("Redo") }
        }

        // Timeline: the playhead is fixed in the middle, dragging moves the clips under it.
        val pxPerMs = with(density) { DP_PER_SECOND.dp.toPx() } / 1000f
        // The drag handler below lives across recompositions, so it must call the newest version of this.
        val scrub by rememberUpdatedState({ dx: Float -> setTime(timeMs - (dx / pxPerMs).toLong()) })
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(88.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            if (exo.isPlaying) exo.pause()
                            dragging = true
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, dx ->
                        change.consume()
                        scrub(dx)
                    }
                },
        ) {
            val halfPx = with(density) { maxWidth.toPx() } / 2f
            Row(
                Modifier
                    .align(Alignment.CenterStart)
                    .wrapContentWidth(Alignment.Start, unbounded = true)
                    .offset { IntOffset((halfPx - timeMs * pxPerMs).roundToInt(), 0) }
                    .height(64.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                clips.forEachIndexed { index, clip ->
                    val highlighted = index == located?.index
                    Box(
                        Modifier
                            .width(with(density) { (clip.timelineMs * pxPerMs).toDp() })
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (highlighted) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                            )
                            .clickable { setTime(clips.startOf(index)) },
                    ) {
                        Text(
                            text = clip.name + if (clip.speed != 1f) "  ${speedLabel(clip.speed)}" else "",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.padding(6.dp),
                        )
                    }
                }
            }
            Box(
                Modifier
                    .align(Alignment.Center)
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.onSurface),
            )
        }

        // Tools
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val hasClip = current != null
            OutlinedButton(onClick = { picking = true }) { Text("Add") }
            OutlinedButton(onClick = { split() }, enabled = hasClip) { Text("Split") }
            OutlinedButton(onClick = { cutBefore() }, enabled = hasClip) { Text("Cut before") }
            OutlinedButton(onClick = { cutAfter() }, enabled = hasClip) { Text("Cut after") }
            OutlinedButton(onClick = { deleteClip() }, enabled = hasClip) { Text("Delete") }
            OutlinedButton(onClick = { move(-1) }, enabled = hasClip && (located?.index ?: 0) > 0) { Text("◀ Move") }
            OutlinedButton(onClick = { move(1) }, enabled = hasClip && (located?.index ?: 0) < clips.lastIndex) { Text("Move ▶") }
            OutlinedButton(onClick = { askSpeed = true }, enabled = hasClip) { Text("Speed ${speedLabel(current?.speed ?: 1f)}") }
            OutlinedButton(onClick = { askVolume = true }, enabled = hasClip) { Text("Volume ${((current?.volume ?: 1f) * 100).roundToInt()}%") }
            Button(onClick = { askExport = true }, enabled = clips.isNotEmpty() && transformer == null) { Text("Export") }
        }
    }

    // A video sent from another part of the suite goes onto the end of the timeline.
    LaunchedEffect(incoming) {
        val path = incoming ?: return@LaunchedEffect
        val video = withContext(Dispatchers.IO) { readVideo(path) }
        if (video == null) {
            toast("Couldn't read this video")
        } else {
            val list = decodeClips(json)
            commit(list + Clip(System.nanoTime(), video.path, video.name, video.durationMs, 0L, video.durationMs), list.totalMs())
        }
        onIncomingHandled()
    }

    // While exporting, the screen must not be swapped for another one.
    DisposableEffect(transformer != null) {
        onBusy(transformer != null)
        onDispose { onBusy(false) } // also when the editor closes itself right after saving
    }

    if (picking) {
        val videos by produceState<List<VideoItem>?>(null) { value = withContext(Dispatchers.IO) { loadVideos(context) } }
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Add a video") },
            text = {
                val list = videos
                when {
                    list == null -> Text("Loading…")
                    list.isEmpty() -> Text("No videos found")
                    else -> LazyColumn(Modifier.height(380.dp)) {
                        items(list, key = { it.path }) { video ->
                            Row(
                                Modifier.fillMaxWidth().clickable { addVideo(video); picking = false }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                VideoThumb(video, Modifier.width(80.dp).height(45.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(video.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                    Text(durationLabel(video.durationMs), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        )
    }

    if (askSpeed && current != null) {
        AlertDialog(
            onDismissRequest = { askSpeed = false },
            title = { Text("Speed of this clip") },
            text = {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SPEEDS.forEach { speed ->
                        FilterChip(
                            selected = current.speed == speed,
                            onClick = {
                                askSpeed = false
                                updateCurrent(
                                    change = { it.copy(speed = speed) },
                                    // Keep the playhead on the same frame of the clip.
                                    newTime = { old, new -> (located?.clipStartMs ?: 0L) + ((timeMs - (located?.clipStartMs ?: 0L)) * old.speed / new.speed).toLong() },
                                )
                            },
                            label = { Text(speedLabel(speed)) },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { askSpeed = false }) { Text("Close") } },
        )
    }

    if (askVolume && current != null) {
        var volume by remember(current.id) { mutableFloatStateOf(current.volume) }
        AlertDialog(
            onDismissRequest = { askVolume = false },
            title = { Text("Volume of this clip: ${(volume * 100).roundToInt()}%") },
            text = {
                Column {
                    Slider(value = volume, onValueChange = { volume = it }, valueRange = 0f..2f)
                    Text("The preview plays at most 100%; the export applies the full value.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askVolume = false
                    updateCurrent({ it.copy(volume = (volume * 20).roundToInt() / 20f) }, { _, _ -> timeMs })
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askVolume = false }) { Text("Cancel") } },
        )
    }

    if (askExport) {
        AlertDialog(
            onDismissRequest = { askExport = false },
            title = { Text("Export") },
            text = { Text("${clips.size} clip(s), ${editorClock(clips.totalMs())}. Saved as an H.264 .mp4 in Movies/Edited; your original videos are not changed.") },
            confirmButton = { TextButton(onClick = { askExport = false; startExport() }) { Text("Export") } },
            dismissButton = { TextButton(onClick = { askExport = false }) { Text("Cancel") } },
        )
    }

    if (transformer != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Exporting") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(progress = { exportProgress }, modifier = Modifier.fillMaxWidth())
                    Text("${(exportProgress * 100).roundToInt()}%")
                }
            },
            confirmButton = { TextButton(onClick = { transformer?.cancel(); transformer = null }) { Text("Cancel") } },
        )
    }
}
