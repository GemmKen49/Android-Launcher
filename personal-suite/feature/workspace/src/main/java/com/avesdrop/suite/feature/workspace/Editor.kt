@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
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
import androidx.media3.common.C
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private const val DP_PER_SECOND = 50f

/** The middle of [picture] in the shape [width] to [height]. */
private fun croppedTo(picture: Bitmap, width: Int, height: Int): Bitmap {
    val scale = minOf(picture.width.toFloat() / width, picture.height.toFloat() / height)
    val w = (width * scale).roundToInt().coerceIn(1, picture.width)
    val h = (height * scale).roundToInt().coerceIn(1, picture.height)
    return Bitmap.createBitmap(picture, (picture.width - w) / 2, (picture.height - h) / 2, w, h)
}

/** The longer side of a cover picture put into an exported video. */
private const val COVER_SIDE = 1280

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

private fun hasSound(path: String): Boolean {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null
    } catch (e: Exception) {
        false
    } finally {
        retriever.release()
    }
}

/** Which buttons the bar at the bottom shows when no sound is selected. */
private enum class Menu { Root, Edit, Audio, Ratio }

private enum class Panel { Filters, Adjust }

/** An end of a timeline item being dragged, [px] pixels from where it was. */
private data class Trim(val kind: TrimKind, val id: Long, val atStart: Boolean, val px: Float)

/** The sound of a video on top, [lengthMs] of it. */
private fun Overlay.sound(lengthMs: Long): Heard = Heard(
    AudioLayer(id, path, "", sourceMs, startMs, startMs + lengthMs, atMs, Lane.Music, volume = volume),
    lengthMs,
)

/**
 * The editor of a video or audio project: preview on top, then the timeline (one main track of video, pictures or
 * sound, with a Music and a Voice track under it), then the tools. A project with pictures exports to Movies/Edited
 * (H.264 + AAC, through Media3 Transformer); one with only sound is saved as audio, without re-encoding for a plain
 * trim or cut of one file. Sources are only changed when you choose Overwrite.
 */
@Composable
internal fun EditorPage(
    initial: String,
    newFrameFile: () -> File,
    newReverseFile: () -> File,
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
    val overlaysNow by rememberUpdatedState(project.overlays)
    var selectedId by remember { mutableStateOf<Long?>(null) }
    val selected = layers.firstOrNull { it.id == selectedId }
    var pickLane by remember { mutableStateOf<Lane?>(null) }
    var askFade by remember { mutableStateOf(false) }
    var selectedOverlayId by remember { mutableStateOf<Long?>(null) }
    val selectedOverlay = project.overlays.firstOrNull { it.id == selectedOverlayId }
    var editing by remember { mutableStateOf<Overlay?>(null) } // the text or picture whose panel is open
    var pickOverlay by remember { mutableStateOf(false) }
    var pickingColor by remember { mutableStateOf(false) } // tapping the picture picks the green screen color
    LaunchedEffect(editing?.id) { pickingColor = false }
    var overlayKind by remember { mutableStateOf(ClipKind.Video) }
    var askOverlayLength by remember { mutableStateOf(false) }
    var askClear by remember { mutableStateOf(false) }
    var askCover by remember { mutableStateOf(false) }
    var choosingCover by remember { mutableStateOf(false) } // the timeline is being moved to the cover's moment
    var pickCover by remember { mutableStateOf(false) } // an image is being chosen as cover
    var fadeAfter by remember { mutableStateOf<Long?>(null) } // the clip whose transition is being chosen
    var trim by remember { mutableStateOf<Trim?>(null) } // an end being dragged; saved when it is let go
    var reversing by remember { mutableStateOf<Float?>(null) } // how far along, or null
    var reverseJob by remember { mutableStateOf<Job?>(null) }
    // One player for the sound of each video on top.
    val topPlayers = remember { mutableMapOf<Long, ExoPlayer>() }
    val topLoaded = remember { mutableMapOf<Long, String>() }
    var undoStack by remember { mutableStateOf(emptyList<String>()) }
    var redoStack by remember { mutableStateOf(emptyList<String>()) }
    var timeMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }

    var picking by remember { mutableStateOf<ClipKind?>(null) }
    var menu by remember { mutableStateOf(Menu.Root) }
    var fullscreen by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    // The filter or adjust panel: which clip it is changing, and the colors being tried out.
    var panel by remember { mutableStateOf<Panel?>(null) }
    var panelClip by remember { mutableStateOf(0L) }
    var draft by remember { mutableStateOf(Look()) }
    var cropping by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf<Long?>(null) } // the clip another file will take the place of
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
    var exportName by remember { mutableStateOf("") }
    var videoFormat by remember { mutableStateOf(VIDEO_MP4) }
    var soundFormat by remember { mutableStateOf(0) }
    var converting by remember { mutableStateOf<Job?>(null) }
    var convertProgress by remember { mutableFloatStateOf(0f) }
    var transformer by remember { mutableStateOf<Transformer?>(null) }
    var exportProgress by remember { mutableFloatStateOf(0f) }

    val exo = remember { ExoPlayer.Builder(context).build() }
    // One more preview player for each extra track, and which part of which file each has loaded.
    val lanePlayers = remember {
        Lane.entries.associateWith {
            ExoPlayer.Builder(context).build().also { player ->
                // These tracks are only heard; a sound taken from a video must not decode its pictures.
                player.trackSelectionParameters =
                    player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
            }
        }
    }
    val loaded = remember { mutableMapOf<Lane, String>() }
    DisposableEffect(exo) {
        onDispose {
            transformer?.cancel()
            exo.release()
            lanePlayers.values.forEach { it.release() }
            topPlayers.values.forEach { it.release() }
        }
    }

    /** Plays [heard] on [player] in step with the playhead. [same] says the file is already loaded. */
    fun follow(player: ExoPlayer, heard: Heard, same: Boolean) {
        val layer = heard.layer
        val offset = timeMs - layer.atMs
        if (!same) {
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

    /** Keeps the Music and Voice previews, and the sound of videos on top, in step with the main one. */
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
            val key = "${heard.layer.path}|${heard.layer.startMs}|${heard.layer.endMs}"
            follow(player, heard, loaded[lane] == key)
            loaded[lane] = key
        }
        val playingNow = if (exo.isPlaying) {
            overlaysNow.filter { it.kind == OverlayKind.Video && it.volume > 0f && it.isShownAt(timeMs) }
        } else {
            emptyList()
        }
        playingNow.forEach { overlay ->
            val player = topPlayers.getOrPut(overlay.id) {
                ExoPlayer.Builder(context).build().also {
                    it.trackSelectionParameters =
                        it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                }
            }
            val key = "${overlay.path}|${overlay.startMs}|${overlay.durationMs}|${overlay.atMs}"
            follow(player, overlay.sound(overlay.durationMs), topLoaded[overlay.id] == key)
            topLoaded[overlay.id] = key
        }
        topPlayers.forEach { (id, player) -> if (playingNow.none { it.id == id }) player.pause() }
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

    fun updateClip(id: Long, change: (Clip) -> Clip) {
        commit(decodeProject(json).clips.map { if (it.id == id) change(it) else it })
    }

    fun duplicateClip() {
        val at = located ?: return
        val copy = clips[at.index].copy(id = System.nanoTime())
        commit(clips.toMutableList().also { it.add(at.index + 1, copy) }, at.clipStartMs + clips[at.index].timelineMs)
    }

    /** Holds the frame under the playhead as a picture, put into the clip at that point. */
    fun freezeFrame() {
        val at = located ?: return
        val clip = clips[at.index]
        val point = clip.startMs + at.offsetMs
        if (exo.isPlaying) exo.pause()
        preparing = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val bitmap = requireNotNull(decodeFrame(clip.path, point, 3840, exact = true))
                    val file = newFrameFile()
                    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    file
                }.getOrNull()
            }
            preparing = false
            if (saved == null) {
                toast("Couldn't take that frame")
                return@launch
            }
            val still = Clip(
                System.nanoTime(), saved.path, "Freeze frame", IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS, kind = ClipKind.Image,
                turns = clip.turns, mirror = clip.mirror, crop = clip.crop, look = clip.look,
            )
            val list = decodeProject(json).clips
            val index = list.indexOfFirst { it.id == clip.id }
            if (index >= 0) commit(list.insertingAt(index, point, still))
        }
    }

    fun extractSound() {
        val at = located ?: return
        val clip = clips[at.index]
        if (clip.speed != 1f) {
            toast("Set the clip's speed to 1× before taking its sound out")
            return
        }
        if (clip.volume == 0f) {
            toast("This clip is already silent")
            return
        }
        scope.launch {
            val hasSound = withContext(Dispatchers.IO) { hasSound(clip.path) }
            if (!hasSound) {
                toast("This video has no sound")
                return@launch
            }
            val now = decodeProject(json)
            val index = now.clips.indexOfFirst { it.id == clip.id }
            if (index < 0) return@launch
            val id = System.nanoTime()
            val new = now.extractingSound(index, id)
            if (new == null) {
                toast("Both sound tracks are in use there")
            } else {
                save(new)
                selectedId = id
            }
        }
    }

    fun commitOverlays(new: List<Overlay>) = save(decodeProject(json).copy(overlays = new))

    fun updateOverlay(overlay: Overlay) {
        val now = decodeProject(json).overlays
        val new = now.replacingOrAdding(overlay)
        if (new != now) commitOverlays(new)
    }

    fun selectOverlay(id: Long) {
        selectedId = null
        selectedOverlayId = id
    }

    /** Opens the panel for a new text or picture at the playhead; nothing is kept until it is applied. */
    fun newOverlay(kind: OverlayKind, path: String = "", sourceMs: Long = 0L) {
        if (exo.isPlaying) exo.pause()
        // A video is shown for as long as it is, or as much of it as fits.
        val (at, length) = overlaySpan(timeMs, clips.totalMs(), if (kind == OverlayKind.Video) sourceMs else OVERLAY_DEFAULT_MS)
        val size = if (kind == OverlayKind.Text) TEXT_DEFAULT_SIZE else IMAGE_DEFAULT_SIZE
        selectedId = null
        selectedOverlayId = null
        editing = Overlay(System.nanoTime(), kind, at, length, size, path = path, sourceMs = sourceMs)
        if (!editing!!.isShownAt(timeMs)) setTime(at)
    }

    fun editOverlay(overlay: Overlay) {
        if (exo.isPlaying) exo.pause()
        editing = overlay
        if (!overlay.isShownAt(timeMs)) setTime(overlay.atMs)
    }

    fun applyOverlay() {
        val draft = editing ?: return
        editing = null
        updateOverlay(draft)
        selectedOverlayId = draft.id
    }

    /** The project as it would be with the end being dragged let go here. */
    fun trimmed(now: Project, drag: Trim, pxPerMs: Float): Project {
        val delta = (drag.px / pxPerMs).toLong()
        return when (drag.kind) {
            TrimKind.Clip -> now.copy(clips = now.clips.map { if (it.id == drag.id) it.trimmed(drag.atStart, delta) else it })
            TrimKind.Sound -> now.copy(layers = now.layers.map { if (it.id == drag.id) it.trimmed(drag.atStart, delta) else it })
            TrimKind.Top -> now.copy(overlays = now.overlays.map { if (it.id == drag.id) it.trimmed(drag.atStart, delta) else it })
        }
    }

    /** Dragging a clip's start keeps the other clips still on screen, so the playhead moves over instead. */
    fun timeWhileTrimming(now: Project, after: Project, drag: Trim): Long {
        if (drag.kind != TrimKind.Clip || !drag.atStart) return timeMs
        return timeMs + after.clips.totalMs() - now.clips.totalMs()
    }

    fun endTrim(pxPerMs: Float) {
        val drag = trim ?: return
        trim = null
        val now = decodeProject(json)
        val new = trimmed(now, drag, pxPerMs)
        if (new == now) {
            seekPreview(now.clips, timeMs)
            return
        }
        var time = timeWhileTrimming(now, new, drag)
        // The clip stays selected: the playhead stays inside it.
        val index = new.clips.indexOfFirst { drag.kind == TrimKind.Clip && it.id == drag.id }
        if (index >= 0) {
            val from = new.clips.startOf(index)
            time = time.coerceIn(from, from + (new.clips[index].timelineMs - 1).coerceAtLeast(0L))
        }
        save(new, time)
        seekPreview(new.clips, timeMs)
    }

    /** While a clip's end is dragged, the preview shows the frame it now starts or ends on. */
    fun showTrimmedEnd(pxPerMs: Float) {
        val drag = trim ?: return
        if (drag.kind != TrimKind.Clip) return
        val now = decodeProject(json).clips
        val index = now.indexOfFirst { it.id == drag.id }
        val old = now.getOrNull(index) ?: return
        val new = old.trimmed(drag.atStart, (drag.px / pxPerMs).toLong())
        if (old.kind == ClipKind.Image) return
        val into = if (drag.atStart) new.startMs - old.startMs else new.endMs - old.startMs - 30
        exo.seekTo(index, into.coerceIn(0L, old.endMs - old.startMs))
    }

    fun reverseClip() {
        val at = located ?: return
        val clip = clips[at.index]
        if (clip.endMs - clip.startMs > REVERSE_MAX_MS) {
            toast("Only up to ${REVERSE_MAX_MS / 60_000} minutes can be reversed. Cut the clip shorter first.")
            return
        }
        if (exo.isPlaying) exo.pause()
        reversing = 0f
        reverseJob = scope.launch {
            // However this ends, cancelled or not, the progress box goes away.
            try {
                val output = newReverseFile()
                val job = coroutineContext
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        writeReversed(clip.path, clip.startMs, clip.endMs, output, { !job.isActive }) { reversing = it }
                        requireNotNull(readVideo(output.path)) { "The reversed video can't be read" }
                    }
                }
                val made = result.getOrNull()
                if (made == null) {
                    output.delete()
                    toast("Couldn't reverse this clip: ${result.exceptionOrNull()?.message ?: "unknown error"}")
                } else {
                    updateClip(clip.id) {
                        it.copy(
                            path = output.path, name = "${clip.name} (reversed)",
                            sourceDurationMs = made.durationMs, startMs = 0L, endMs = made.durationMs,
                        )
                    }
                }
            } finally {
                reversing = null
            }
        }
    }

    fun openPanel(which: Panel) {
        val clip = current ?: return
        if (exo.isPlaying) exo.pause()
        panelClip = clip.id
        draft = clip.look
        panel = which
    }

    fun applyLook(toAll: Boolean) {
        val look = draft
        val id = panelClip
        panel = null
        val list = decodeProject(json).clips
        val new = list.map { if (it.kind != ClipKind.Audio && (toAll || it.id == id)) it.copy(look = look) else it }
        if (new != list) commit(new)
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
    fun render(
        list: List<Clip>,
        size: FrameSize?,
        output: File,
        overlays: List<Pair<Overlay, Bitmap?>> = emptyList(),
        topSounds: List<Heard> = emptyList(),
        videoMime: String = MimeTypes.VIDEO_H264,
        done: () -> Unit,
    ) {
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
        if (size != null) builder.setVideoMimeType(videoMime)
        val built = builder.build()
        runCatching { built.start(buildComposition(played, sounds, size, overlays, topSounds), output.path) }
            .onSuccess {
                rendering = output
                transformer = built
            }
            .onFailure { toast("Export failed: ${it.message}") }
    }

    /**
     * The second half of an export: what Transformer can't do itself. [convert] may put the result at [output] and delete
     * [rendered]; if it leaves [rendered], that becomes the result. It returns a remark for the message, or null.
     */
    fun finishExport(
        rendered: File,
        output: File,
        done: String,
        convert: ((cancelled: () -> Boolean, progress: (Float) -> Unit) -> String?),
    ) {
        convertProgress = 0f
        converting = scope.launch {
            try {
                val note = withContext(Dispatchers.IO) {
                    val note = convert({ !isActive }, { convertProgress = it.coerceIn(0f, 1f) })
                    // Nothing left to move when [convert] has put the result in place itself.
                    if (rendered.isFile && !rendered.renameTo(output)) rendered.copyTo(output, overwrite = true)
                    MediaScannerConnection.scanFile(context.applicationContext, arrayOf(output.path), null, null)
                    note
                }
                toast(if (note == null) done else "$done, $note")
                onExported(latestJson)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Cancelling also surfaces as a failure of whatever was being done.
                if (isActive) toast("Couldn't save: ${e.message ?: "unknown error"}")
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    rendered.delete()
                }
                converting = null
            }
        }
    }

    fun exportVideo(format: Int, typed: String) {
        val list = clips
        if (list.isEmpty()) return
        val gif = format == VIDEO_GIF
        // A GIF is a picture to the rest of the phone.
        val place = if (gif) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        val folder = File(Environment.getExternalStoragePublicDirectory(place), "Edited").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val output = freeFile(folder, cleanName(typed).ifEmpty { "edit_$stamp" }, VIDEO_FORMATS[format].extension)
        val convertedLater = format == VIDEO_WEBM || gif
        val rendered = File(if (convertedLater) context.cacheDir else folder, ".render_${System.nanoTime()}.mp4")
        preparing = true
        scope.launch {
            val ratio = project.ratio
            val resolution = if (gif) RESOLUTIONS.minOf { it } else project.resolution
            val size = withContext(Dispatchers.IO) { outputSize(list, ratio, resolution) }
            val tops = project.overlays.filter { it.atMs < list.totalMs() }
            val drawn = withContext(Dispatchers.IO) {
                if (size == null) {
                    emptyList()
                } else {
                    tops.mapNotNull { o ->
                        // A video's frames are read during the export; here its file only has to be there.
                        if (o.kind == OverlayKind.Video) {
                            if (File(o.path).isFile) o to null else null
                        } else {
                            renderOverlay(o, size.width)?.let { o to it }
                        }
                    }
                }
            }
            val topSounds = withContext(Dispatchers.IO) {
                val total = list.totalMs()
                tops.filter { it.kind == OverlayKind.Video && it.volume > 0f && hasSound(it.path) }
                    .map { it.sound(minOf(it.durationMs, total - it.atMs, it.longestMs)) }
            }
            preparing = false
            if (size != null && drawn.size < tops.size) {
                toast("Couldn't draw something on top. Is its file still there?")
                return@launch
            }
            val coverPath = project.coverPath
            val coverMs = project.coverMs
            val coverImage = project.coverImage
            val coverAtMs = project.coverAtMs
            val mime = if (format == VIDEO_HEVC) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
            render(list, size, rendered, drawn, topSounds, mime) {
                finishExport(rendered, output, "Saved ${output.name} in $place/Edited") { cancelled, progress ->
                    // The chosen cover, as it looks in the finished video; from its own file if that part was cut away.
                    // A chosen picture is trimmed to the video's shape; a chosen moment looks as it does in the finished
                    // video, or comes from its own file when that part was cut away afterwards.
                    val cover = if (coverPath.isEmpty()) {
                        null
                    } else if (coverImage) {
                        val shape = decodeFrame(rendered.path, 0L, COVER_SIDE, exact = true)
                        val picture = decodeFrame(coverPath, 0L, COVER_SIDE, exact = true)
                        if (shape == null || picture == null) picture else croppedTo(picture, shape.width, shape.height)
                    } else {
                        val at = if (coverAtMs >= 0) {
                            coverAtMs.coerceAtMost(maxOf(0L, list.totalMs() - 100))
                        } else {
                            list.timelineOf(coverPath, coverMs)
                        }
                        if (at != null) {
                            decodeFrame(rendered.path, at, COVER_SIDE, exact = true)
                        } else {
                            decodeFrame(coverPath, coverMs, COVER_SIDE, exact = true)
                        }
                    }
                    val part = File(folder, ".edit_${System.nanoTime()}.${output.extension}")
                    val lost = coverPath.isNotEmpty() && cover == null
                    var failed = false
                    try {
                        if (format == VIDEO_WEBM) {
                            toWebm(rendered.path, part, cover, cancelled, progress)
                        } else if (gif) {
                            toGif(rendered.path, part, cover, cancelled, progress)
                        } else if (cover != null) {
                            val jpeg = ByteArrayOutputStream()
                            cover.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)
                            failed = runCatching { addCover(rendered, jpeg.toByteArray()) }.isFailure
                        }
                        if (part.isFile && !part.renameTo(output)) part.copyTo(output, overwrite = true)
                        if (output.isFile) rendered.delete()
                    } finally {
                        part.delete()
                    }
                    cover?.recycle()
                    if (lost || failed) "without the cover" else null
                }
            }
        }
    }

    /**
     * Saves a sound-only timeline: a copy beside the source (or in Music/Edited when it mixes several files), or over the
     * source. A plain trim or cut of one file in a supported format keeps the original sound data.
     */
    fun saveAudio(overwrite: Boolean, lossless: CutTarget?, extension: String, typed: String) {
        val list = clips
        if (!list.isAudioOnly) return
        val source = File(list.first().path)
        val mixed = Lane.entries.any { layers.heard(it, list.totalMs()).isNotEmpty() }
        val single = !mixed && list.all { it.path == source.path }
        val cut = if (lossless != null && !mixed) list.simpleCut() else null
        val folder = if (single) {
            source.parentFile!!
        } else {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Edited").apply { mkdirs() }
        }
        val named = cleanName(typed)
        val target = when {
            overwrite -> source
            named.isNotEmpty() -> freeFile(folder, named, extension)
            else -> editedCopy(if (single) source else File(folder, source.name), extension)
        }
        // Always written to a temporary file first, so a failure never damages the original.
        val temp = File(folder, ".edit_${System.nanoTime()}.$extension")
        val done = if (overwrite) "Saved over ${target.name}" else "Saved ${target.name}"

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
                    toast(done)
                    onExported(latestJson)
                }
                    .onFailure { toast("Couldn't save: ${it.message ?: "unknown error"}") }
            }
        }

        if (cut != null) {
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
        } else if (extension == "m4a") {
            render(list, null, temp) { finish() }
        } else {
            // Transformer writes AAC; other formats are made from that in a second pass.
            val rendered = File(context.cacheDir, ".render_${System.nanoTime()}.m4a")
            render(list, null, rendered) {
                finishExport(rendered, target, done) { cancelled, progress ->
                    try {
                        if (extension == "wav") {
                            toWav(rendered.path, temp, cancelled, progress)
                        } else {
                            toOgg(rendered.path, temp, cancelled, progress)
                        }
                        if (overwrite || !temp.renameTo(target)) temp.copyTo(target, overwrite = overwrite)
                    } finally {
                        temp.delete()
                    }
                    rendered.delete()
                    null
                }
            }
        }
    }

    val audioOnly = clips.isAudioOnly
    val density = LocalDensity.current
    val dpPerSecond = (if (audioOnly) AUDIO_DP_PER_SECOND else DP_PER_SECOND) * zoom
    val pxPerMs = with(density) { dpPerSecond.dp.toPx() } / 1000f
    val canExport = clips.isNotEmpty() && transformer == null && !saving && !preparing && reversing == null && converting == null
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
    /** Makes what is on screen now the cover. */
    fun setCover() {
        val at = located ?: return
        val clip = clips[at.index]
        if (clip.kind == ClipKind.Audio) {
            toast("A sound has no picture to use")
            return
        }
        val time = if (clip.kind == ClipKind.Image) 0L else clip.startMs + at.offsetMs
        save(decodeProject(json).copy(coverPath = clip.path, coverMs = time, coverImage = false, coverAtMs = timeMs))
        choosingCover = false
        toast("Cover set")
    }

    BackHandler(enabled = choosingCover) { choosingCover = false }

    BackHandler(enabled = !choosingCover) {
        when {
            editing != null -> editing = null
            panel != null -> panel = null
            fullscreen -> fullscreen = false
            selectedId != null -> selectedId = null
            selectedOverlayId != null -> selectedOverlayId = null
            menu != Menu.Root -> menu = Menu.Root
            transformer == null && !saving && !preparing && reversing == null -> onClose()
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (!fullscreen) {
            EditorTopBar(
                resolution = project.resolution.takeUnless { audioOnly },
                exportEnabled = canExport,
                onClose = { if (transformer == null && !saving && !preparing && reversing == null) onClose() },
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
                current != null -> {
                    val ratio = shape?.let { it.width.toFloat() / it.height }
                    // While the panel is open its clip shows the colors being tried.
                    val shown = if (panel != null && current.id == panelClip) current.copy(look = draft) else current
                    Box(if (ratio != null) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize()) {
                        ClipPreview(exo, shown, playing, Modifier.fillMaxSize())
                        // Overlays need the picture's true shape to be placed right.
                        if (ratio != null) {
                            val draftTop = editing
                            val tops = if (draftTop == null) project.overlays else project.overlays.replacingOrAdding(draftTop)
                            val at = timeMs.coerceAtMost(clips.totalMs() - 1)
                            OverlayLayer(
                                overlays = tops.filter { it.id == draftTop?.id || it.isShownAt(at) },
                                selectedId = draftTop?.id ?: selectedOverlayId.takeUnless { fullscreen },
                                pickId = draftTop?.id?.takeIf { pickingColor },
                                onPick = { color ->
                                    val open = editing
                                    if (open != null) {
                                        editing = open.copy(keys = (open.keys + (color or (0xFF shl 24))).distinct().takeLast(8))
                                        pickingColor = false
                                    }
                                },
                                timeMs = { timeMs },
                                onSelect = { if (editing == null && panel == null) selectOverlay(it) },
                                onChange = { changed ->
                                    val open = editing
                                    if (open != null && open.id == changed.id) {
                                        editing = changed
                                    } else if (open == null) {
                                        updateOverlay(changed)
                                    }
                                },
                                modifier = Modifier.matchParentSize(),
                            )
                            clips.fadings().forEach { fading ->
                                val amount = fading.amountAt(timeMs)
                                if (amount > 0f) Box(Modifier.matchParentSize().background(Color(fading.color).copy(alpha = amount)))
                            }
                        }
                    }
                }
            }
        }

        TransportBar(
            timeMs = timeMs,
            totalMs = clips.totalMs(),
            playing = playing,
            canUndo = undoStack.isNotEmpty() && editing == null,
            canRedo = redoStack.isNotEmpty() && editing == null,
            fullscreen = fullscreen,
            onPlay = { togglePlay() },
            onUndo = { undo() },
            onRedo = { redo() },
            onFullscreen = { fullscreen = !fullscreen },
        )

        val panelTarget = clips.firstOrNull { it.id == panelClip }
        val open = editing
        if (!fullscreen && open != null) {
            OverlayPanel(open, { editing = it }, { editing = null }, { applyOverlay() }, pickingColor, { pickingColor = it })
        } else if (!fullscreen && panel != null && panelTarget != null) {
            if (panel == Panel.Filters) {
                FilterPanel(panelTarget, draft, { draft = it }, { panel = null }, { applyLook(true) }, { applyLook(false) })
            } else {
                AdjustPanel(draft, { draft = it }, { panel = null }, { applyLook(true) }, { applyLook(false) })
            }
        } else if (!fullscreen) {
            if (choosingCover) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Move to the moment you want", Modifier.weight(1f))
                    TextButton(onClick = { choosingCover = false }) { Text("Cancel") }
                    TextButton(onClick = { setCover() }) { Text("Set cover") }
                }
            }
            val drag = trim
            val drawn = if (drag == null) project else trimmed(project, drag, pxPerMs)
            Timeline(
                state = TimelineState(
                    project = drawn,
                    timeMs = if (drag == null) timeMs else timeWhileTrimming(project, drawn, drag),
                    pxPerMs = pxPerMs,
                    selectedClip = located?.index?.takeIf { menu == Menu.Edit && selected == null && selectedOverlay == null },
                    selectedLayer = selected?.id,
                    selectedOverlay = selectedOverlay?.id,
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
                        selectedOverlayId = null
                        menu = Menu.Edit
                        if (located?.index != index) setTime(clips.startOf(index))
                    },
                    layer = {
                        selectedOverlayId = null
                        selectedId = it
                    },
                    overlay = { selectOverlay(it) },
                    addClip = { pick() },
                    addSound = { pick(Lane.Music) },
                    mute = { save(decodeProject(json).copy(muted = !project.muted)) },
                    cover = { askCover = true },
                    transition = { index ->
                        if (exo.isPlaying) exo.pause()
                        fadeAfter = clips.getOrNull(index)?.id
                    },
                    trimStart = { kind, id, atStart ->
                        if (exo.isPlaying) exo.pause()
                        trim = Trim(kind, id, atStart, 0f)
                    },
                    trimBy = { dx ->
                        trim?.let { trim = it.copy(px = it.px + dx) }
                        showTrimmedEnd(pxPerMs)
                    },
                    trimEnd = { endTrim(pxPerMs) },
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
                selectedOverlay != null -> listOf(
                    Tool("Edit", CoreR.drawable.ic_s_edit) { editOverlay(selectedOverlay) },
                    Tool("Move here", R.drawable.ic_ws_move_here) {
                        updateOverlay(selectedOverlay.copy(atMs = overlaySpan(timeMs, clips.totalMs(), selectedOverlay.durationMs).first))
                    },
                    Tool("Start here", R.drawable.ic_ws_cut_before) {
                        selectedOverlay.startingAt(timeMs)?.let { updateOverlay(it) } ?: toast("It can't start at the playhead")
                    },
                    Tool("End here", R.drawable.ic_ws_cut_after) {
                        selectedOverlay.endingAt(timeMs)?.let { updateOverlay(it) } ?: toast("It can't end at the playhead")
                    },
                    Tool("Length", R.drawable.ic_ws_length) { askOverlayLength = true },
                    Tool("Duplicate", CoreR.drawable.ic_s_copy) {
                        val copy = selectedOverlay.copy(id = System.nanoTime(), y = (selectedOverlay.y + 0.1f).coerceAtMost(1f))
                        updateOverlay(copy)
                        selectedOverlayId = copy.id
                    },
                    Tool("Delete", CoreR.drawable.ic_s_delete) { commitOverlays(project.overlays.filterNot { it.id == selectedOverlay.id }) },
                )
                menu == Menu.Edit -> {
                    val visualClip = hasClip && current?.kind != ClipKind.Audio
                    val video = hasClip && current?.kind == ClipKind.Video
                    listOfNotNull(
                        Tool("Split", R.drawable.ic_ws_split, hasClip) { split() },
                        Tool("Cut before", R.drawable.ic_ws_cut_before, hasClip) { cutBefore() },
                        Tool("Cut after", R.drawable.ic_ws_cut_after, hasClip) { cutAfter() },
                        if (current?.kind == ClipKind.Image) {
                            Tool("Length", R.drawable.ic_ws_length) { askLength = true }
                        } else {
                            Tool("Speed", R.drawable.ic_ws_speed, hasClip) { askSpeed = true }
                        },
                        Tool("Volume", R.drawable.ic_ws_volume, hasClip && current?.kind != ClipKind.Image) { askVolume = true },
                        Tool("Filters", R.drawable.ic_ws_filter, visualClip) { openPanel(Panel.Filters) },
                        Tool("Adjust", R.drawable.ic_ws_adjust, visualClip) { openPanel(Panel.Adjust) },
                        Tool("Crop", R.drawable.ic_ws_crop, visualClip) {
                            if (exo.isPlaying) exo.pause()
                            cropping = true
                        },
                        Tool("Rotate", R.drawable.ic_ws_rotate, visualClip) { current?.let { c -> updateClip(c.id) { it.rotated() } } },
                        Tool("Mirror", R.drawable.ic_ws_mirror, visualClip) { current?.let { c -> updateClip(c.id) { it.mirrored() } } },
                        Tool("Duplicate", CoreR.drawable.ic_s_copy, hasClip) { duplicateClip() },
                        Tool("Replace", R.drawable.ic_ws_replace, hasClip) { replacing = current?.id },
                        Tool("Freeze", R.drawable.ic_ws_freeze, video) { freezeFrame() },
                        Tool("Reverse", R.drawable.ic_ws_reverse, video) { reverseClip() },
                        Tool("Extract audio", R.drawable.ic_ws_music, video) { extractSound() },
                        Tool("Move left", CoreR.drawable.ic_s_prev, hasClip && (located?.index ?: 0) > 0) { move(-1) },
                        Tool("Move right", CoreR.drawable.ic_s_next, hasClip && (located?.index ?: 0) < clips.lastIndex) { move(1) },
                        Tool("Delete", CoreR.drawable.ic_s_delete, hasClip) { deleteClip() },
                    )
                }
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
                    if (audioOnly) null else Tool("Text", R.drawable.ic_ws_text, hasClip) { newOverlay(OverlayKind.Text) },
                    if (audioOnly) null else Tool("Overlay", R.drawable.ic_ws_overlay, hasClip) { pickOverlay = true },
                    if (audioOnly) null else Tool("Aspect ratio", R.drawable.ic_ws_ratio, hasClip) { menu = Menu.Ratio },
                    Tool("Clear", CoreR.drawable.ic_s_clear_all, clips.isNotEmpty() || layers.isNotEmpty() || project.overlays.isNotEmpty()) {
                        askClear = true
                    },
                )
            }
            ToolBar(
                tools = tools,
                onBack = when {
                    selected != null -> ({ selectedId = null })
                    selectedOverlay != null -> ({ selectedOverlayId = null })
                    menu != Menu.Root -> ({ menu = Menu.Root })
                    else -> null
                },
            )
        }
    }

    // While saving or exporting, the screen must not be swapped for another one.
    val busy = transformer != null || saving || preparing || reversing != null || converting != null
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

    if (pickOverlay) {
        MediaPickerDialog(
            kind = overlayKind,
            lane = null,
            onKind = { overlayKind = it },
            onPick = { picked ->
                pickOverlay = false
                picked.firstOrNull()?.let {
                    if (it.kind == ClipKind.Video) {
                        newOverlay(OverlayKind.Video, it.path, it.sourceDurationMs)
                    } else {
                        newOverlay(OverlayKind.Image, it.path)
                    }
                }
            },
            onDismiss = { pickOverlay = false },
            single = "Add on top",
            kinds = listOf(ClipKind.Video, ClipKind.Image),
        )
    }

    if (askOverlayLength && selectedOverlay != null) {
        var seconds by remember(selectedOverlay.id) { mutableFloatStateOf(selectedOverlay.durationMs / 1000f) }
        val longest = minOf(selectedOverlay.longestMs, maxOf(30_000L, clips.totalMs(), selectedOverlay.durationMs)) / 1000f
        AlertDialog(
            onDismissRequest = { askOverlayLength = false },
            title = { Text("Show for") },
            text = {
                NumberField("Seconds", seconds, 0.3f..maxOf(0.3f, longest), { seconds = it }, step = 0.1f, decimals = 1)
            },
            confirmButton = {
                TextButton(onClick = {
                    askOverlayLength = false
                    updateOverlay(selectedOverlay.copy(durationMs = (seconds * 10).roundToInt() * 100L))
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askOverlayLength = false }) { Text("Cancel") } },
        )
    }

    if (cropping && current != null) {
        CropDialog(
            clip = current,
            timeMs = if (current.kind == ClipKind.Image) 0L else current.startMs + (located?.offsetMs ?: 0L),
            onDismiss = { cropping = false },
            onApply = { cropped ->
                cropping = false
                updateClip(cropped.id) { cropped }
            },
        )
    }

    replacing?.let { id ->
        val old = clips.firstOrNull { it.id == id }
        if (old != null) {
            var kind by remember(id) { mutableStateOf(old.kind) }
            MediaPickerDialog(
                kind = kind,
                // A sound is replaced by a sound: the picker then offers songs only.
                lane = if (old.kind == ClipKind.Audio) Lane.Music else null,
                onKind = { kind = it },
                onPick = { picked ->
                    replacing = null
                    picked.firstOrNull()?.let { new -> updateClip(id) { replacement(it, new) } }
                },
                onDismiss = { replacing = null },
                replacing = true,
            )
        }
    }

    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text("Using the editor") },
            text = {
                Text(
                    "Drag the timeline to move through time and pinch it to zoom.\n\n" +
                        "Tap a clip to edit it at the white line; the bar at the bottom scrolls sideways. Tap a sound to change it.\n\n" +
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
            title = { Text("Show this picture for") },
            text = {
                NumberField("Seconds", seconds, 0.5f..IMAGE_MAX_MS / 1000f, { seconds = it }, step = 0.5f, decimals = 1)
            },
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
            title = { Text("Volume") },
            text = {
                Column {
                    NumberField("Volume", volume * 100, 0f..200f, { volume = it / 100 }, step = 5f, unit = "%")
                    Text("The preview plays at most 100%; the export applies the full value.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askVolume = false
                    val new = (volume * 100).roundToInt() / 100f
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
                    NumberField("Fade in", fadeIn, 0f..longest, { fadeIn = it }, step = 0.1f, decimals = 1, unit = "s")
                    NumberField("Fade out", fadeOut, 0f..longest, { fadeOut = it }, step = 0.1f, decimals = 1, unit = "s")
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

    if (askCover) {
        AlertDialog(
            onDismissRequest = { askCover = false },
            title = { Text("Cover") },
            text = {
                Column {
                    TextButton(onClick = { askCover = false; choosingCover = true }) { Text("Pick a moment in the video") }
                    TextButton(onClick = { askCover = false; pickCover = true }) { Text("Use an image") }
                    if (project.coverPath.isNotEmpty()) {
                        TextButton(onClick = {
                            askCover = false
                            save(decodeProject(json).copy(coverPath = "", coverMs = 0L, coverImage = false, coverAtMs = -1L))
                        }) { Text("Remove the cover") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { askCover = false }) { Text("Cancel") } },
        )
    }

    if (pickCover) {
        MediaPickerDialog(
            kind = ClipKind.Image,
            lane = null,
            onKind = {},
            onPick = { picked ->
                pickCover = false
                picked.firstOrNull()?.let {
                    save(decodeProject(json).copy(coverPath = it.path, coverMs = 0L, coverImage = true, coverAtMs = -1L))
                    toast("Cover set")
                }
            },
            onDismiss = { pickCover = false },
            single = "Choose a cover",
            kinds = listOf(ClipKind.Image),
        )
    }

    if (askClear) {
        AlertDialog(
            onDismissRequest = { askClear = false },
            title = { Text("Clear the whole project?") },
            text = { Text("All clips, sounds, text and pictures on top are removed from the timeline. Your files are not deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    askClear = false
                    save(decodeProject(json).copy(clips = emptyList(), layers = emptyList(), overlays = emptyList()), 0L)
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { askClear = false }) { Text("Cancel") } },
        )
    }

    clips.firstOrNull { it.id == fadeAfter }?.let { clip ->
        var kind by remember(clip.id) { mutableIntStateOf(clip.transition) }
        var seconds by remember(clip.id) { mutableFloatStateOf(clip.transitionMs / 1000f) }
        fun apply(all: Boolean) {
            fadeAfter = null
            val length = (seconds * 10).roundToInt() * 100L
            val now = decodeProject(json).clips
            // "All" means between the clips; a fade out at the very end is only set on the last clip itself.
            val new = now.mapIndexed { i, it ->
                if (it.id == clip.id || all && i < now.lastIndex) it.copy(transition = kind, transitionMs = length) else it
            }
            if (new != now) commit(new)
        }
        AlertDialog(
            onDismissRequest = { fadeAfter = null },
            title = { Text(if (clip.id == clips.last().id) "Fade out at the end" else "Transition") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("None" to TRANSITION_NONE, "Black" to TRANSITION_BLACK, "White" to TRANSITION_WHITE)
                            .forEach { (label, value) ->
                                FilterChip(selected = kind == value, onClick = { kind = value }, label = { Text(label) })
                            }
                    }
                    if (kind != TRANSITION_NONE) {
                        NumberField("Length", seconds, 0.2f..3f, { seconds = it }, step = 0.1f, decimals = 1, unit = "s")
                    }
                    TextButton(onClick = { apply(true) }, enabled = clips.size > 1) { Text("Use between all clips") }
                }
            },
            confirmButton = { TextButton(onClick = { apply(false) }) { Text("Apply") } },
            dismissButton = { TextButton(onClick = { fadeAfter = null }) { Text("Cancel") } },
        )
    }

    reversing?.let { done ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Reversing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(progress = { done }, modifier = Modifier.fillMaxWidth())
                    Text("${(done * 100).roundToInt()}%")
                }
            },
            confirmButton = {
                TextButton(onClick = { reverseJob?.cancel() }) { Text("Cancel") }
            },
        )
    }

    if (askExport && !audioOnly) {
        val tooLong = videoFormat == VIDEO_GIF && clips.totalMs() > GIF_MAX_MS
        ExportDialog(
            title = "Export",
            info = "${editorClock(clips.totalMs())}, saved in ${if (videoFormat == VIDEO_GIF) "Pictures" else "Movies"}/Edited. " +
                "Your original files are not changed." + if (tooLong) " Too long for a GIF: cut it to 60 seconds." else "",
            name = exportName,
            onName = { exportName = it },
            formats = VIDEO_FORMATS,
            selected = videoFormat,
            onSelect = { videoFormat = it },
            onDismiss = { askExport = false },
            confirmButton = {
                TextButton(onClick = { askExport = false; exportVideo(videoFormat, exportName) }, enabled = !tooLong) { Text("Export") }
            },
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
        val chosen = SOUND_FORMATS[soundFormat].extension
        // Copying without re-encoding works when the chosen format holds the kind of sound the file already has.
        val opus = format.second?.extension == "opus"
        val lossless = format.second?.takeIf { chosen == if (opus) "ogg" else "m4a" }
        // An .opus file stays one; it is the same thing as Opus in .ogg.
        val extension = if (chosen == "ogg" && source.extension.equals("opus", ignoreCase = true)) "opus" else chosen
        // Overwriting is only offered when the result has the same file type as the original.
        val canOverwrite = single && extension.equals(source.extension, ignoreCase = true)
        ExportDialog(
            title = "Save",
            info = (if (lossless != null) "The sound is copied without re-encoding. " else "") +
                if (single) "Saved next to the original." else "Saved in Music/Edited.",
            name = exportName,
            onName = { exportName = it },
            formats = SOUND_FORMATS,
            selected = soundFormat,
            onSelect = { soundFormat = it },
            onDismiss = { askExport = false },
            confirmButton = {
                TextButton(
                    onClick = { askExport = false; saveAudio(overwrite = false, lossless, extension, exportName) },
                    enabled = format.first,
                ) { Text(if (canOverwrite) "Save a copy" else "Save") }
            },
            dismissButton = {
                Row {
                    if (canOverwrite) {
                        TextButton(
                            onClick = { askExport = false; saveAudio(overwrite = true, lossless, extension, exportName) },
                            enabled = format.first,
                        ) { Text("Overwrite") }
                    }
                    TextButton(onClick = { askExport = false }) { Text("Cancel") }
                }
            },
        )
    }

    if (converting != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Converting") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(progress = { convertProgress }, modifier = Modifier.fillMaxWidth())
                    Text("${(convertProgress * 100).roundToInt()}%")
                }
            },
            confirmButton = { TextButton(onClick = { converting?.cancel() }) { Text("Cancel") } },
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
