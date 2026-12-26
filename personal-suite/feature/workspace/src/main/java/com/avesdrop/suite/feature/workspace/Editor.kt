@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.media.MediaScannerConnection
import android.os.Environment
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.R as CoreR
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

internal fun speedLabel(speed: Float): String =
    (if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()) + "×"

/** Which buttons the bar at the bottom shows when no sound is selected. */
private enum class Menu { Root, Edit, Audio, Ratio }

/**
 * The editor of a video or audio project: preview on top, then the timeline (one main track of video, pictures or
 * sound, with a Music and a Voice track under it), then the tools. A project with pictures exports to Movies/Edited
 * (H.264 + AAC, through Media3 Transformer); one with only sound is saved as audio, without re-encoding for a plain
 * trim or cut of one file. Sources are only changed when you choose Overwrite.
 */
@Composable
internal fun EditorPage(
    initial: String,
    onSave: (String) -> Unit,
    onExported: (String) -> Unit,
    onClose: () -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    val context = LocalContext.current

    var json by remember { mutableStateOf(initial) }
    val project = remember(json) { decodeProject(json) }
    val clips = project.clips
    val layers = project.layers
    val clipsNow by rememberUpdatedState(clips)
    val layersNow by rememberUpdatedState(layers)
    var selectedId by remember { mutableStateOf<Long?>(null) }
    val selected = layers.firstOrNull { it.id == selectedId }
    var pickLane by remember { mutableStateOf<Lane?>(null) }
    var askFade by remember { mutableStateOf(false) }
    var undoStack by remember { mutableStateOf(emptyList<String>()) }
    var redoStack by remember { mutableStateOf(emptyList<String>()) }
    var timeMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }

    var picking by remember { mutableStateOf<ClipKind?>(null) }
    var menu by remember { mutableStateOf(Menu.Root) }
    var fullscreen by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    // The newest text of the project, saved shortly after each change and again when the editor closes.
    val latestJson by rememberUpdatedState(json)
    val saveNow by rememberUpdatedState(onSave)
    LaunchedEffect(json) {
        delay(300)
        val text = json
        withContext(Dispatchers.IO) { saveNow(text) }
    }
    DisposableEffect(Unit) { onDispose { saveNow(latestJson) } }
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
        // The preview can't go above 100%; the export can.
        exo.volume = if (decodeProject(json).silenced) 0f else min(1f, clip.volume)
    }

    // Any change to the clips: reload the preview and stay at the same place.
    LaunchedEffect(clips, project.muted) {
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
                    exo.volume = if (decodeProject(json).silenced) 0f else min(1f, clip.volume)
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

    fun commit(new: List<Clip>, newTime: Long = timeMs) = save(decodeProject(json).copy(clips = new), newTime)

    fun commitLayers(new: List<AudioLayer>) = save(decodeProject(json).copy(layers = new))

    fun setTime(t: Long) {
        timeMs = t.coerceIn(0L, clips.totalMs())
        seekPreview(clips, timeMs)
    }

    val located = clips.locate(timeMs)
    val current = located?.let { clips[it.index] }

    /** Adds what was picked: to the main track, or as sounds on [lane]. */
    fun add(picked: List<Clip>, lane: Lane?) {
        val now = decodeProject(json)
        val (new, dropped) = if (lane == null) now.adding(picked, timeMs) else now.addingLayers(picked, lane, timeMs)
        selectedId = null
        if (now.clips.isAudioOnly && picked.any { it.kind != ClipKind.Audio }) {
            toast("Started a new timeline. Undo brings the last one back.")
        }
        if (dropped > 0) toast("No room for $dropped sound(s) here. Move the playhead, or cut or delete what's there.")
        if (new == now) return
        // After adding to the main track, the playhead goes to the first new clip.
        val mainGrew = new.clips.size > now.clips.size
        save(new, if (mainGrew && new.clips.firstOrNull() == now.clips.firstOrNull()) now.clips.totalMs() else timeMs)
        if (lane != null) selectedId = new.layers.lastOrNull()?.id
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
        val played = if (decodeProject(json).silenced) list.map { it.copy(volume = 0f) } else list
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
        runCatching { built.start(buildComposition(played, sounds, size), output.path) }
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
            val ratio = project.ratio
            val resolution = project.resolution
            val size = withContext(Dispatchers.IO) { outputSize(list, ratio, resolution) }
            preparing = false
            render(list, size, output) {
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(output.path), null, null)
                toast("Saved ${output.name} in Movies/Edited")
                onExported(latestJson)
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
                result.onSuccess {
                    toast(if (overwrite) "Saved over ${target.name}" else "Saved ${target.name}")
                    onExported(latestJson)
                }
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
    val density = LocalDensity.current
    val dpPerSecond = (if (audioOnly) AUDIO_DP_PER_SECOND else DP_PER_SECOND) * zoom
    val pxPerMs = with(density) { dpPerSecond.dp.toPx() } / 1000f
    val canExport = clips.isNotEmpty() && transformer == null && !saving && !preparing
    // The shape of the finished picture, for the preview.
    val visual = clips.firstOrNull { it.kind != ClipKind.Audio }?.path
    val shape by produceState<FrameSize?>(null, visual, project.ratio) {
        value = withContext(Dispatchers.IO) { outputSize(clips, project.ratio, 720) }
    }

    fun pick(lane: Lane? = null) {
        pickLane = lane
        picking = if (lane != null || audioOnly) ClipKind.Audio else ClipKind.Video
    }

    /** The clip under the playhead becomes the cover. */
    fun setCover() {
        val at = located ?: return
        val clip = clips[at.index]
        if (clip.kind == ClipKind.Audio) {
            toast("A sound has no picture to use")
            return
        }
        val time = if (clip.kind == ClipKind.Image) 0L else clip.startMs + at.offsetMs
        save(decodeProject(json).copy(coverPath = clip.path, coverMs = time))
        toast("Cover set")
    }

    BackHandler {
        when {
            fullscreen -> fullscreen = false
            selectedId != null -> selectedId = null
            menu != Menu.Root -> menu = Menu.Root
            transformer == null && !saving && !preparing -> onClose()
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (!fullscreen) {
            EditorTopBar(
                resolution = project.resolution.takeUnless { audioOnly },
                exportEnabled = canExport,
                onClose = { if (transformer == null && !saving && !preparing) onClose() },
                onHelp = { help = true },
                onResolution = { save(decodeProject(json).copy(resolution = it)) },
                onExport = { askExport = true },
            )
        }

        // Preview
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                clips.isEmpty() -> Button(onClick = { pick() }) { Text("Add media") }
                audioOnly -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(current?.name.orEmpty(), color = Color.White, style = MaterialTheme.typography.titleMedium)
                    current?.let {
                        WaveStrip(it.path, it.sourceDurationMs, it.startMs, it.endMs, Modifier.fillMaxWidth().height(96.dp).padding(top = 16.dp))
                    }
                }
                else -> {
                    val ratio = shape?.let { it.width.toFloat() / it.height }
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                useController = false
                                this.player = exo
                                setBackgroundColor(android.graphics.Color.BLACK)
                            }
                        },
                        update = { view -> view.keepScreenOn = playing },
                        modifier = if (ratio != null) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize(),
                    )
                }
            }
        }

        TransportBar(
            timeMs = timeMs,
            totalMs = clips.totalMs(),
            playing = playing,
            canUndo = undoStack.isNotEmpty(),
            canRedo = redoStack.isNotEmpty(),
            fullscreen = fullscreen,
            onPlay = { togglePlay() },
            onUndo = { undo() },
            onRedo = { redo() },
            onFullscreen = { fullscreen = !fullscreen },
        )

        if (!fullscreen) {
            Timeline(
                state = TimelineState(
                    project = project,
                    timeMs = timeMs,
                    pxPerMs = pxPerMs,
                    selectedClip = located?.index?.takeIf { menu == Menu.Edit && selected == null },
                    selectedLayer = selected?.id,
                ),
                actions = TimelineActions(
                    scrubStart = {
                        if (exo.isPlaying) exo.pause()
                        dragging = true
                    },
                    scrub = { dx -> setTime(timeMs - (dx / pxPerMs).toLong()) },
                    scrubEnd = { dragging = false },
                    zoom = { zoom = (zoom * it).coerceIn(0.1f, 6f) },
                    clip = { index ->
                        selectedId = null
                        menu = Menu.Edit
                        if (located?.index != index) setTime(clips.startOf(index))
                    },
                    layer = { selectedId = it },
                    addClip = { pick() },
                    addSound = { pick(Lane.Music) },
                    mute = { save(decodeProject(json).copy(muted = !project.muted)) },
                    cover = { setCover() },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))

            val hasClip = current != null
            val tools = when {
                selected != null -> listOf(
                    Tool("Move here", R.drawable.ic_ws_move_here) { moveLayer(selected) },
                    Tool("Split", R.drawable.ic_ws_split) { splitLayer(selected) },
                    Tool("Cut before", R.drawable.ic_ws_cut_before) {
                        cutPoint(selected, needBefore = false, needAfter = true)?.let {
                            updateLayer(selected.copy(startMs = selected.startMs + it, atMs = timeMs))
                        }
                    },
                    Tool("Cut after", R.drawable.ic_ws_cut_after) {
                        cutPoint(selected, needBefore = true, needAfter = false)?.let {
                            updateLayer(selected.copy(endMs = selected.startMs + it))
                        }
                    },
                    Tool("Volume", R.drawable.ic_ws_volume) { askVolume = true },
                    Tool("Fade", R.drawable.ic_ws_fade) { askFade = true },
                    Tool("Delete", CoreR.drawable.ic_s_delete) { commitLayers(layers.filterNot { it.id == selected.id }) },
                )
                menu == Menu.Edit -> listOfNotNull(
                    Tool("Split", R.drawable.ic_ws_split, hasClip) { split() },
                    Tool("Cut before", R.drawable.ic_ws_cut_before, hasClip) { cutBefore() },
                    Tool("Cut after", R.drawable.ic_ws_cut_after, hasClip) { cutAfter() },
                    if (current?.kind == ClipKind.Image) {
                        Tool("Length", R.drawable.ic_ws_length) { askLength = true }
                    } else {
                        Tool("Speed", R.drawable.ic_ws_speed, hasClip) { askSpeed = true }
                    },
                    Tool("Volume", R.drawable.ic_ws_volume, hasClip && current?.kind != ClipKind.Image) { askVolume = true },
                    Tool("Move left", CoreR.drawable.ic_s_prev, hasClip && (located?.index ?: 0) > 0) { move(-1) },
                    Tool("Move right", CoreR.drawable.ic_s_next, hasClip && (located?.index ?: 0) < clips.lastIndex) { move(1) },
                    Tool("Delete", CoreR.drawable.ic_s_delete, hasClip) { deleteClip() },
                )
                menu == Menu.Audio -> Lane.entries.map { lane ->
                    Tool("Add ${lane.name.lowercase()}", if (lane == Lane.Music) R.drawable.ic_ws_music else R.drawable.ic_ws_voice, hasClip) {
                        pick(lane)
                    }
                }
                menu == Menu.Ratio -> RATIOS.map { ratio ->
                    Tool(ratio.ifEmpty { "Original" }, R.drawable.ic_ws_ratio, selected = project.ratio == ratio) {
                        save(decodeProject(json).copy(ratio = ratio))
                    }
                }
                else -> listOfNotNull(
                    Tool("Edit", CoreR.drawable.ic_s_cut, hasClip) { menu = Menu.Edit },
                    Tool("Audio", R.drawable.ic_ws_music, hasClip) { menu = Menu.Audio },
                    if (audioOnly) null else Tool("Aspect ratio", R.drawable.ic_ws_ratio, hasClip) { menu = Menu.Ratio },
                    Tool("Clear", CoreR.drawable.ic_s_clear_all, clips.isNotEmpty() || layers.isNotEmpty()) {
                        save(decodeProject(json).copy(clips = emptyList(), layers = emptyList()), 0L)
                    },
                )
            }
            ToolBar(
                tools = tools,
                onBack = when {
                    selected != null -> ({ selectedId = null })
                    menu != Menu.Root -> ({ menu = Menu.Root })
                    else -> null
                },
            )
        }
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
            onPick = { picked ->
                add(picked, pickLane)
                picking = null
                pickLane = null
            },
            onDismiss = {
                picking = null
                pickLane = null
            },
        )
    }

    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text("Using the editor") },
            text = {
                Text(
                    "Drag the timeline to move through time and pinch it to zoom.\n\n" +
                        "Tap a clip to edit it at the white line. Tap a sound to change it.\n\n" +
                        "The white + adds to the end. Your work is saved as a draft as you go.",
                )
            },
            confirmButton = { TextButton(onClick = { help = false }) { Text("Close") } },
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
