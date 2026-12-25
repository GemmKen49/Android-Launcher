@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.media.MediaScannerConnection
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
import kotlinx.coroutines.launch
import com.avesdrop.suite.core.media.WaveformCache
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private const val DP_PER_SECOND = 50f

/** Songs are minutes long, so their timeline is drawn tighter. */
private const val AUDIO_DP_PER_SECOND = 12f

/** How far a Music or Voice preview may drift from the picture before it is put back. */
private const val MAX_DRIFT_MS = 200L
private val SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f)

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

private fun speedLabel(speed: Float): String =
    (if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()) + "×"

/**
 * Workspace > Editor: one single-track timeline for video, pictures and sound. The playhead stays in the middle and the
 * timeline moves under it when you drag. Split, cut before/after the playhead, delete, move, speed and volume per clip,
 * and undo/redo. A timeline with pictures exports to Movies/Edited (H.264 + AAC, through Media3 Transformer); one with
 * only sound is saved as audio, without re-encoding for a plain trim or cut of one file. Under either there is a Music
 * and a Voice track for more sound, each with volume and fades. Sources are only changed when you choose Overwrite.
 */
@Composable
internal fun EditorPage(incoming: String?, onIncomingHandled: () -> Unit, onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current

    var json by rememberSaveable { mutableStateOf(Project().encode()) }
    val project = remember(json) { decodeProject(json) }
    val clips = project.clips
    val layers = project.layers
    val clipsNow by rememberUpdatedState(clips)
    val layersNow by rememberUpdatedState(layers)
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    val selected = layers.firstOrNull { it.id == selectedId }
    var pickLane by remember { mutableStateOf<Lane?>(null) }
    var askFade by remember { mutableStateOf(false) }
    var undoStack by remember { mutableStateOf(emptyList<String>()) }
    var redoStack by remember { mutableStateOf(emptyList<String>()) }
    var timeMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }

    var picking by remember { mutableStateOf<ClipKind?>(null) }
    var askLength by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var rendering by remember { mutableStateOf<File?>(null) } // the half-written file, removed on cancel
    var preparing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var askSpeed by remember { mutableStateOf(false) }
    var askVolume by remember { mutableStateOf(false) }
    var askExport by remember { mutableStateOf(false) }
    var transformer by remember { mutableStateOf<Transformer?>(null) }
    var exportProgress by remember { mutableFloatStateOf(0f) }

    val exo = remember { ExoPlayer.Builder(context).build() }
    // One more preview player for each extra track, and which part of which file each has loaded.
    val lanePlayers = remember { Lane.entries.associateWith { ExoPlayer.Builder(context).build() } }
    val loaded = remember { mutableMapOf<Lane, String>() }
    DisposableEffect(exo) {
        onDispose {
            transformer?.cancel()
            exo.release()
            lanePlayers.values.forEach { it.release() }
        }
    }

    /** Keeps the Music and Voice previews in step with the main one. */
    fun syncLanes() {
        val total = clipsNow.totalMs()
        lanePlayers.forEach { (lane, player) ->
            val heard = if (exo.isPlaying) {
                layersNow.heard(lane, total).firstOrNull { timeMs >= it.layer.atMs && timeMs < it.endAtMs }
            } else {
                null
            }
            if (heard == null) {
                player.pause()
                return@forEach
            }
            val layer = heard.layer
            val offset = timeMs - layer.atMs
            val key = "${layer.path}|${layer.startMs}|${layer.endMs}"
            if (loaded[lane] != key) {
                loaded[lane] = key
                val part = Clip(layer.id, layer.path, layer.name, layer.sourceDurationMs, layer.startMs, layer.endMs, kind = ClipKind.Audio)
                player.setMediaItem(part.toMediaItem(), offset)
                player.prepare()
            } else if (!player.isPlaying && player.playbackState != Player.STATE_BUFFERING ||
                player.playbackState == Player.STATE_READY && abs(player.currentPosition - offset) > MAX_DRIFT_MS
            ) {
                player.seekTo(offset)
            }
            // The preview can't go above 100%; the export can.
            player.volume = min(1f, layer.volume) * fadeGain(offset, heard.lengthMs, layer.fadeInMs, layer.fadeOutMs)
            player.play()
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
    LaunchedEffect(clips) {
        if (clips.isEmpty()) {
            exo.clearMediaItems()
            timeMs = 0L
            return@LaunchedEffect
        }
        exo.setMediaItems(clips.map { it.toMediaItem() })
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
            syncLanes()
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

    fun save(new: Project, newTime: Long = timeMs) {
        if (exo.isPlaying) exo.pause()
        undoStack = (undoStack + json).takeLast(50)
        redoStack = emptyList()
        timeMs = newTime.coerceIn(0L, new.clips.totalMs())
        json = new.encode()
    }

    fun commit(new: List<Clip>, newTime: Long = timeMs) = save(Project(new, decodeProject(json).layers), newTime)

    fun commitLayers(new: List<AudioLayer>) = save(Project(decodeProject(json).clips, new))

    fun setTime(t: Long) {
        timeMs = t.coerceIn(0L, clips.totalMs())
        seekPreview(clips, timeMs)
    }

    val located = clips.locate(timeMs)
    val current = located?.let { clips[it.index] }

    /** Starts [clip] on an extra track at the playhead, or right after what is already playing there. */
    fun addLayer(clip: Clip, lane: Lane) {
        val now = decodeProject(json)
        val at = now.layers.freeSpot(lane, timeMs, now.clips.totalMs())
        if (at == null) {
            toast("No room on the ${lane.name.lowercase()} track here. Move the playhead, or cut or delete what's there.")
            return
        }
        val layer = AudioLayer(clip.id, clip.path, clip.name, clip.sourceDurationMs, clip.startMs, clip.endMs, at, lane)
        commitLayers(now.layers + layer)
        selectedId = layer.id
    }

    /**
     * Puts [clip] on the end of the timeline. Sound added to pictures goes on the music track. Pictures added to a
     * sound-only timeline start a new one, which Undo takes back.
     */
    fun add(clip: Clip) {
        val list = decodeProject(json).clips
        selectedId = null
        when {
            list.accepts(clip.kind) -> commit(list + clip, list.totalMs())
            clip.kind == ClipKind.Audio -> addLayer(clip, Lane.Music)
            else -> {
                save(Project(listOf(clip)), 0L)
                toast("Started a new timeline. Undo brings the last one back.")
            }
        }
    }

    fun updateLayer(layer: AudioLayer) = commitLayers(layers.map { if (it.id == layer.id) layer else it })

    /** How far into [layer] the playhead is, or null (with a hint) when a piece cut there would be too short. */
    fun cutPoint(layer: AudioLayer, needBefore: Boolean, needAfter: Boolean): Long? {
        val offset = timeMs - layer.atMs
        if (offset <= 0 || offset >= layer.lengthMs ||
            needBefore && offset < MIN_CLIP_MS || needAfter && layer.lengthMs - offset < MIN_CLIP_MS
        ) {
            toast("Move the playhead further inside the sound")
            return null
        }
        return offset
    }

    fun splitLayer(layer: AudioLayer) {
        val offset = cutPoint(layer, needBefore = true, needAfter = true) ?: return
        val first = layer.copy(endMs = layer.startMs + offset, fadeOutMs = 0L)
        val second = layer.copy(id = System.nanoTime(), startMs = layer.startMs + offset, atMs = timeMs, fadeInMs = 0L)
        commitLayers(layers.flatMap { if (it.id == layer.id) listOf(first, second) else listOf(it) })
    }

    fun moveLayer(layer: AudioLayer) {
        val at = layers.freeSpot(layer.lane, timeMs, clips.totalMs(), ignore = layer.id)
        if (at == null) toast("No room on the ${layer.lane.name.lowercase()} track here") else updateLayer(layer.copy(atMs = at))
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

    /** Runs the export into [output]; [done] is called on the main thread when the file is complete. */
    fun render(list: List<Clip>, size: FrameSize?, output: File, done: () -> Unit) {
        val sounds = layers
        exportProgress = 0f
        val builder = Transformer.Builder(context)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    done()
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    runCatching { output.delete() }
                    toast("Export failed: ${exportException.message ?: exportException.errorCodeName}")
                }
            })
        if (size != null) builder.setVideoMimeType(MimeTypes.VIDEO_H264)
        val built = builder.build()
        runCatching { built.start(buildComposition(list, sounds, size), output.path) }
            .onSuccess {
                rendering = output
                transformer = built
            }
            .onFailure { toast("Export failed: ${it.message}") }
    }

    fun exportVideo() {
        val list = clips
        if (list.isEmpty()) return
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Edited").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val output = File(folder, "edit_$stamp.mp4")
        preparing = true
        scope.launch {
            val size = withContext(Dispatchers.IO) { outputSize(list) }
            preparing = false
            render(list, size, output) {
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(output.path), null, null)
                toast("Saved ${output.name} in Movies/Edited")
            }
        }
    }

    /**
     * Saves a sound-only timeline: a copy beside the source (or in Music/Edited when it mixes several files), or over the
     * source. A plain trim or cut of one file in a supported format keeps the original sound data.
     */
    fun saveAudio(overwrite: Boolean, lossless: CutTarget?) {
        val list = clips
        if (!list.isAudioOnly) return
        val source = File(list.first().path)
        val mixed = Lane.entries.any { layers.heard(it, list.totalMs()).isNotEmpty() }
        val single = !mixed && list.all { it.path == source.path }
        val cut = if (lossless != null && !mixed) list.simpleCut() else null
        val extension = if (cut != null) lossless!!.extension else "m4a"
        val folder = if (single) {
            source.parentFile!!
        } else {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Edited").apply { mkdirs() }
        }
        val name = if (single) source else File(folder, source.name)
        val target = if (overwrite) source else editedCopy(name, extension)
        // Always written to a temporary file first, so a failure never damages the original.
        val temp = File(folder, ".edit_${System.nanoTime()}.$extension")

        fun finish() {
            saving = true
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (overwrite || !temp.renameTo(target)) temp.copyTo(target, overwrite = overwrite)
                        MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.path), null, null)
                    }.also { temp.delete() }
                }
                saving = false
                result.onSuccess { toast(if (overwrite) "Saved over ${target.name}" else "Saved ${target.name}") }
                    .onFailure { toast("Couldn't save: ${it.message ?: "unknown error"}") }
            }
        }

        if (cut == null) {
            render(list, null, temp) { finish() }
        } else {
            saving = true
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { AudioCutter.write(source, temp, lossless!!, cut.startMs, cut.endMs, cut.keepSelection) }
                }
                result.onSuccess { finish() }.onFailure {
                    saving = false
                    toast("Couldn't save: ${it.message ?: "unknown error"}")
                }
            }
        }
    }

    val audioOnly = clips.isAudioOnly
    // The drag handler and the timeline below both use this.
    val dpPerSecond = if (audioOnly) AUDIO_DP_PER_SECOND else DP_PER_SECOND

    Column(Modifier.fillMaxSize()) {
        // Preview
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                clips.isEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Add something to start editing", color = Color.White)
                    Button(onClick = { picking = ClipKind.Video }) { Text("Add video") }
                    Button(onClick = { picking = ClipKind.Image }) { Text("Add image") }
                    Button(onClick = { picking = ClipKind.Audio }) { Text("Add audio") }
                }
                audioOnly -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(current?.name.orEmpty(), color = Color.White, style = MaterialTheme.typography.titleMedium)
                    current?.let {
                        Waveform(it, Modifier.fillMaxWidth().height(96.dp).padding(top = 16.dp), MaterialTheme.colorScheme.primary)
                    }
                }
                else -> AndroidView(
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
        val pxPerMs = with(density) { dpPerSecond.dp.toPx() } / 1000f
        // The drag handler below lives across recompositions, so it must call the newest version of this.
        val scrub by rememberUpdatedState({ dx: Float -> setTime(timeMs - (dx / pxPerMs).toLong()) })
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(if (layers.isEmpty()) 88.dp else 156.dp)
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
                    .align(if (layers.isEmpty()) Alignment.CenterStart else Alignment.TopStart)
                    .wrapContentWidth(Alignment.Start, unbounded = true)
                    .offset { IntOffset((halfPx - timeMs * pxPerMs).roundToInt(), 0) }
                    .padding(top = if (layers.isEmpty()) 0.dp else 8.dp)
                    .height(64.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                clips.forEachIndexed { index, clip ->
                    val highlighted = selected == null && index == located?.index
                    Box(
                        Modifier
                            .width(with(density) { (clip.timelineMs * pxPerMs).toDp() })
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (highlighted) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                            )
                            .clickable {
                                selectedId = null
                                setTime(clips.startOf(index))
                            },
                    ) {
                        if (clip.kind == ClipKind.Audio) {
                            Waveform(clip, Modifier.fillMaxSize().padding(top = 18.dp, bottom = 4.dp), MaterialTheme.colorScheme.primary)
                        }
                        Text(
                            text = (if (clip.kind == ClipKind.Image) "Image · " else "") + clip.name +
                                if (clip.speed != 1f) "  ${speedLabel(clip.speed)}" else "",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.padding(6.dp),
                        )
                    }
                }
            }
            // The Music and Voice tracks. A sound with nothing left to play (past the end) is drawn faded.
            val total = clips.totalMs()
            Lane.entries.forEachIndexed { row, lane ->
                val heard = layers.heard(lane, total).associate { it.layer.id to it.lengthMs }
                layers.filter { it.lane == lane }.forEach { layer ->
                    val length = heard[layer.id] ?: layer.lengthMs
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .wrapContentWidth(Alignment.Start, unbounded = true)
                            .offset { IntOffset((halfPx + (layer.atMs - timeMs) * pxPerMs).roundToInt(), 0) }
                            .padding(top = (78 + row * 36).dp)
                            .width(with(density) { (length * pxPerMs).toDp() })
                            .height(32.dp)
                            .alpha(if (layer.id in heard) 1f else 0.4f)
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (layer.id == selectedId) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.secondaryContainer,
                            )
                            .clickable { selectedId = layer.id },
                    ) {
                        Waveform(
                            Clip(layer.id, layer.path, layer.name, layer.sourceDurationMs, layer.startMs, layer.startMs + length, kind = ClipKind.Audio),
                            Modifier.fillMaxSize().padding(vertical = 4.dp),
                            MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "${lane.name} · ${layer.name}",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 6.dp),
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
            if (selected == null) {
                val hasClip = current != null
                OutlinedButton(onClick = { picking = if (audioOnly) ClipKind.Audio else ClipKind.Video }) { Text("Add") }
                Lane.entries.forEach { lane ->
                    OutlinedButton(
                        onClick = {
                            pickLane = lane
                            picking = ClipKind.Audio
                        },
                        enabled = clips.isNotEmpty(),
                    ) { Text("Add ${lane.name.lowercase()}") }
                }
                OutlinedButton(onClick = { split() }, enabled = hasClip) { Text("Split") }
                OutlinedButton(onClick = { cutBefore() }, enabled = hasClip) { Text("Cut before") }
                OutlinedButton(onClick = { cutAfter() }, enabled = hasClip) { Text("Cut after") }
                OutlinedButton(onClick = { deleteClip() }, enabled = hasClip) { Text("Delete") }
                OutlinedButton(onClick = { move(-1) }, enabled = hasClip && (located?.index ?: 0) > 0) { Text("◀ Move") }
                OutlinedButton(onClick = { move(1) }, enabled = hasClip && (located?.index ?: 0) < clips.lastIndex) { Text("Move ▶") }
                if (current?.kind == ClipKind.Image) {
                    OutlinedButton(onClick = { askLength = true }) { Text("Length ${editorClock(current.timelineMs)}") }
                } else {
                    OutlinedButton(onClick = { askSpeed = true }, enabled = hasClip) { Text("Speed ${speedLabel(current?.speed ?: 1f)}") }
                    OutlinedButton(onClick = { askVolume = true }, enabled = hasClip) { Text("Volume ${((current?.volume ?: 1f) * 100).roundToInt()}%") }
                }
            } else {
                OutlinedButton(onClick = { selectedId = null }) { Text("Done") }
                OutlinedButton(onClick = { moveLayer(selected) }) { Text("Move here") }
                OutlinedButton(onClick = { splitLayer(selected) }) { Text("Split") }
                OutlinedButton(onClick = {
                    cutPoint(selected, needBefore = false, needAfter = true)?.let {
                        updateLayer(selected.copy(startMs = selected.startMs + it, atMs = timeMs))
                    }
                }) { Text("Cut before") }
                OutlinedButton(onClick = {
                    cutPoint(selected, needBefore = true, needAfter = false)?.let {
                        updateLayer(selected.copy(endMs = selected.startMs + it))
                    }
                }) { Text("Cut after") }
                OutlinedButton(onClick = { commitLayers(layers.filterNot { it.id == selected.id }) }) { Text("Delete") }
                OutlinedButton(onClick = { askVolume = true }) { Text("Volume ${(selected.volume * 100).roundToInt()}%") }
                OutlinedButton(onClick = { askFade = true }) { Text("Fade") }
            }
            OutlinedButton(onClick = { save(Project(), 0L) }, enabled = clips.isNotEmpty() || layers.isNotEmpty()) { Text("Clear") }
            Button(onClick = { askExport = true }, enabled = clips.isNotEmpty() && transformer == null && !saving && !preparing) {
                Text(if (audioOnly) "Save" else "Export")
            }
        }
    }

    // A video or song sent from another part of the suite goes onto the end of the timeline.
    LaunchedEffect(incoming) {
        val path = incoming ?: return@LaunchedEffect
        val clip = withContext(Dispatchers.IO) {
            val audio = isAudioPath(path)
            if (audio) {
                readAudio(path)?.let { Clip(System.nanoTime(), it.path, it.title, it.durationMs, 0L, it.durationMs, kind = ClipKind.Audio) }
            } else {
                readVideo(path)?.let { Clip(System.nanoTime(), it.path, it.name, it.durationMs, 0L, it.durationMs) }
            }
        }
        if (clip == null) toast("Couldn't read this file") else add(clip)
        onIncomingHandled()
    }

    // While saving or exporting, the screen must not be swapped for another one.
    val busy = transformer != null || saving || preparing
    DisposableEffect(busy) {
        onBusy(busy)
        onDispose { onBusy(false) }
    }

    picking?.let { kind ->
        MediaPickerDialog(
            kind = kind,
            lane = pickLane,
            onKind = { picking = it },
            onPick = { clip ->
                val lane = pickLane
                if (lane == null) add(clip) else addLayer(clip, lane)
                picking = null
                pickLane = null
            },
            onDismiss = {
                picking = null
                pickLane = null
            },
        )
    }

    if (askLength && current != null) {
        var seconds by remember(current.id) { mutableFloatStateOf(current.timelineMs / 1000f) }
        AlertDialog(
            onDismissRequest = { askLength = false },
            title = { Text("Show this picture for ${String.format(Locale.US, "%.1f", seconds)} s") },
            text = { Slider(value = seconds, onValueChange = { seconds = it }, valueRange = 0.5f..30f) },
            confirmButton = {
                TextButton(onClick = {
                    askLength = false
                    val length = (seconds * 10).roundToInt() * 100L
                    updateCurrent({ it.copy(startMs = 0L, endMs = length) }, { _, _ -> timeMs })
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askLength = false }) { Text("Cancel") } },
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

    if (askVolume && (selected != null || current != null)) {
        val old = selected?.volume ?: current?.volume ?: 1f
        var volume by remember(selected?.id ?: current?.id) { mutableFloatStateOf(old) }
        AlertDialog(
            onDismissRequest = { askVolume = false },
            title = { Text("Volume: ${(volume * 100).roundToInt()}%") },
            text = {
                Column {
                    Slider(value = volume, onValueChange = { volume = it }, valueRange = 0f..2f)
                    Text("The preview plays at most 100%; the export applies the full value.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askVolume = false
                    val new = (volume * 20).roundToInt() / 20f
                    if (selected != null) {
                        updateLayer(selected.copy(volume = new))
                    } else {
                        updateCurrent({ it.copy(volume = new) }, { _, _ -> timeMs })
                    }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askVolume = false }) { Text("Cancel") } },
        )
    }

    if (askFade && selected != null) {
        // A fade can't be longer than the sound that is heard.
        val length = layers.heard(selected.lane, clips.totalMs()).firstOrNull { it.layer.id == selected.id }?.lengthMs
            ?: selected.lengthMs
        val longest = (min(length, MAX_FADE_MS) / 1000f).coerceAtLeast(0.1f)
        var fadeIn by remember(selected.id) { mutableFloatStateOf(min(selected.fadeInMs / 1000f, longest)) }
        var fadeOut by remember(selected.id) { mutableFloatStateOf(min(selected.fadeOutMs / 1000f, longest)) }
        AlertDialog(
            onDismissRequest = { askFade = false },
            title = { Text("Fade") },
            text = {
                Column {
                    Text("Fade in: ${String.format(Locale.US, "%.1f", fadeIn)} s")
                    Slider(value = fadeIn, onValueChange = { fadeIn = it }, valueRange = 0f..longest)
                    Text("Fade out: ${String.format(Locale.US, "%.1f", fadeOut)} s")
                    Slider(value = fadeOut, onValueChange = { fadeOut = it }, valueRange = 0f..longest)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askFade = false
                    updateLayer(
                        selected.copy(fadeInMs = (fadeIn * 10).roundToInt() * 100L, fadeOutMs = (fadeOut * 10).roundToInt() * 100L),
                    )
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askFade = false }) { Text("Cancel") } },
        )
    }

    if (askExport && !audioOnly) {
        AlertDialog(
            onDismissRequest = { askExport = false },
            title = { Text("Export") },
            text = { Text("${clips.size} clip(s)${if (layers.isEmpty()) "" else " and ${layers.size} added sound(s)"}, ${editorClock(clips.totalMs())}. Saved as an H.264 .mp4 in Movies/Edited; your original files are not changed.") },
            confirmButton = { TextButton(onClick = { askExport = false; exportVideo() }) { Text("Export") } },
            dismissButton = { TextButton(onClick = { askExport = false }) { Text("Cancel") } },
        )
    }

    if (askExport && audioOnly) {
        val source = File(clips.first().path)
        val mixed = Lane.entries.any { layers.heard(it, clips.totalMs()).isNotEmpty() }
        val single = !mixed && clips.all { it.path == source.path }
        val simple = !mixed && clips.simpleCut() != null
        // The first value says whether the file has been looked at yet.
        val format by produceState<Pair<Boolean, CutTarget?>>(false to null, source.path, simple) {
            value = true to withContext(Dispatchers.IO) { if (simple) AudioCutter.targetFor(source) else null }
        }
        val lossless = format.second
        val extension = lossless?.extension ?: "m4a"
        // Overwriting is only offered when the result has the same file type as the original.
        val canOverwrite = single && extension.equals(source.extension, ignoreCase = true)
        AlertDialog(
            onDismissRequest = { askExport = false },
            title = { Text("Save") },
            text = {
                Text(
                    (if (lossless != null) "The sound is copied without re-encoding. " else "The sound is re-encoded as AAC. ") +
                        when {
                            !single -> "Saved in Music/Edited."
                            canOverwrite -> "Make a copy next to the original, or replace the original file?"
                            else -> "A .$extension copy is made next to the original."
                        },
                )
            },
            confirmButton = {
                TextButton(onClick = { askExport = false; saveAudio(overwrite = false, lossless) }, enabled = format.first) {
                    Text("Save a copy")
                }
            },
            dismissButton = {
                Row {
                    if (canOverwrite) {
                        TextButton(onClick = { askExport = false; saveAudio(overwrite = true, lossless) }, enabled = format.first) {
                            Text("Overwrite")
                        }
                    }
                    TextButton(onClick = { askExport = false }) { Text("Cancel") }
                }
            },
        )
    }

    if (saving || preparing) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(if (preparing) "Preparing" else "Saving") },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = {},
        )
    }

    if (transformer != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(if (audioOnly) "Saving" else "Exporting") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(progress = { exportProgress }, modifier = Modifier.fillMaxWidth())
                    Text("${(exportProgress * 100).roundToInt()}%")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    transformer?.cancel()
                    transformer = null
                    rendering?.delete()
                }) { Text("Cancel") }
            },
        )
    }
}

/** The loudness shape of the part of the song this clip plays. */
@Composable
private fun Waveform(clip: Clip, modifier: Modifier, color: Color) {
    val context = LocalContext.current
    val peaks by produceState<FloatArray?>(null, clip.path) { value = WaveformCache.peaks(context, clip.path) }
    Canvas(modifier) {
        val bars = peaks ?: return@Canvas
        val length = clip.sourceDurationMs.coerceAtLeast(1L).toFloat()
        val from = (clip.startMs / length * bars.size).toInt().coerceIn(0, bars.lastIndex)
        val until = kotlin.math.ceil(clip.endMs / length * bars.size).toInt().coerceIn(from + 1, bars.size)
        val slot = size.width / (until - from)
        for (i in from until until) {
            val height = (size.height * bars[i]).coerceAtLeast(2f)
            drawRect(color.copy(alpha = 0.7f), Offset((i - from) * slot + slot * 0.2f, (size.height - height) / 2), Size(slot * 0.6f, height))
        }
    }
}
