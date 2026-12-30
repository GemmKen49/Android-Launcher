@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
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
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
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
import kotlin.math.min
import kotlin.math.roundToInt

private const val DP_PER_SECOND = 50f

/** Songs are minutes long, so their timeline is drawn tighter. */
private const val AUDIO_DP_PER_SECOND = 12f

/** How far a Music or Voice preview may drift from the picture before it is put back. */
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

private enum class Panel { Adjust }

/** An end of a timeline item being dragged, [px] pixels from where it was. */
private data class Trim(val id: Long, val atStart: Boolean, val px: Float)

/** A clip held and dragged along the timeline, [px] pixels from where it was. */
private data class Move(val id: Long, val px: Float)

private fun List<Clip>.replacingOrAdding(clip: Clip): List<Clip> =
    if (any { it.id == clip.id }) map { if (it.id == clip.id) clip else it } else this + clip

/** The longer side of an exported GIF. */
private const val GIF_SIDE = 480

/**
 * The editor of a video or audio project: preview on top, then the timeline (rows of videos, pictures and texts, or one
 * row of sound, with a Music and a Voice track under them), then the tools. A project with pictures exports to
 * Movies/Edited; one with only sound is saved as audio, without re-encoding for a plain trim or cut of one file.
 * Sources are only changed when you choose Overwrite. [still] is where the project's thumbnail is kept.
 */
@Composable
internal fun EditorPage(
    initial: String,
    still: File,
    newFrameFile: () -> File,
    newReverseFile: () -> File,
    newDrawingFile: () -> File,
    onSave: (String) -> Unit,
    onExported: (String) -> Unit,
    onClose: () -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    val context = LocalContext.current

    var json by remember { mutableStateOf(initial) }
    val project = remember(json) { decodeProject(json) }
    val clips = project.clips
    val clipsNow by rememberUpdatedState(clips)
    var selectedClipId by remember { mutableStateOf<Long?>(null) }
    var pickSounds by remember { mutableStateOf(false) } // only sounds are being picked
    var drawing by remember { mutableStateOf<Clip?>(null) } // the drawing being painted
    var askFade by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Clip?>(null) } // the clip being changed in a panel
    var editingWhich by remember { mutableStateOf(ItemEdit.Transform) }
    var pickOverlay by remember { mutableStateOf(false) }
    var askBackground by remember { mutableStateOf(false) }
    var pickBackground by remember { mutableStateOf<ClipKind?>(null) }
    var newColor by remember { mutableStateOf(false) } // a color for a new background is being chosen
    var recolor by remember { mutableStateOf<Long?>(null) } // the color background being given another
    var pickingColor by remember { mutableStateOf(false) } // tapping the picture picks the green screen color
    LaunchedEffect(editing?.id) { pickingColor = false }
    var overlayKind by remember { mutableStateOf(ClipKind.Video) }
    var askClear by remember { mutableStateOf(false) }
    var askCover by remember { mutableStateOf(false) }
    var askCanvas by remember { mutableStateOf(false) }
    val stageView = remember { StageView() } // how the preview is zoomed and moved
    var choosingCover by remember { mutableStateOf(false) } // the timeline is being moved to the cover's moment
    var pickCover by remember { mutableStateOf(false) } // an image is being chosen as cover
    var fadeAfter by remember { mutableStateOf<Long?>(null) } // the clip whose transition is being chosen
    var trim by remember { mutableStateOf<Trim?>(null) } // an end being dragged; saved when it is let go
    var reversing by remember { mutableStateOf<Float?>(null) } // how far along, or null
    var reverseJob by remember { mutableStateOf<Job?>(null) }
    var moving by remember { mutableStateOf<Move?>(null) } // saved when it is let go
    val rowPlayers = remember { RowPlayers(context) }
    var going by remember { mutableStateOf(false) } // the preview's own clock is running
    var stillStamp by remember { mutableLongStateOf(still.lastModified()) }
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
        // The thumbnail follows, a little later.
        delay(700)
        stillStamp = withContext(Dispatchers.IO) {
            saveStill(decodeProject(text), still)
            still.lastModified()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val text = latestJson
            saveNow(text)
            CoroutineScope(Dispatchers.IO).launch { saveStill(decodeProject(text), still) }
        }
    }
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

    DisposableEffect(rowPlayers) {
        onDispose {
            transformer?.cancel()
            rowPlayers.release()
        }
    }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    fun pause() {
        going = false
        rowPlayers.pause()
    }

    /** The last moment that has something, so the end doesn't show black. */
    fun shownTime(list: List<Clip>, t: Long): Long = t.coerceIn(0L, maxOf(0L, list.totalMs() - 1))

    /** Points the preview at timeline position [t]. */
    fun seekPreview(list: List<Clip>, t: Long) {
        rowPlayers.sync(shownTime(list, t), playing = going, muted = decodeProject(json).silenced)
    }

    // The equaliser panel is heard as it is changed.
    SideEffect { rowPlayers.tried = editing?.takeIf { editingWhich == ItemEdit.Sound }?.let { it.id to it.eq } }

    // Any change to the clips: reload the preview and stay at the same place.
    LaunchedEffect(clips, project.muted) {
        rowPlayers.load(clips.played())
        timeMs = timeMs.coerceIn(0L, clips.totalMs())
        seekPreview(clips, timeMs)
    }

    // While playing, the playhead moves by the clock and the players are kept with it.
    LaunchedEffect(rowPlayers) {
        var before = SystemClock.elapsedRealtime()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val passed = now - before
            before = now
            val list = clipsNow
            val waiting = going && rowPlayers.isLoading(shownTime(list, timeMs))
            if (going && !dragging && !waiting) {
                timeMs = (timeMs + passed).coerceAtMost(list.totalMs())
                if (timeMs >= list.totalMs()) going = false
            }
            playing = going
            rowPlayers.sync(shownTime(list, timeMs), going && !dragging && !waiting, decodeProject(json).silenced)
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
        pause()
        val settled = new.copy(clips = new.clips.settled())
        undoStack = (undoStack + json).takeLast(50)
        redoStack = emptyList()
        timeMs = newTime.coerceIn(0L, settled.clips.totalMs())
        json = settled.encode()
    }

    fun commit(new: List<Clip>, newTime: Long = timeMs) = save(decodeProject(json).copy(clips = new), newTime)

    fun setTime(t: Long) {
        timeMs = t.coerceIn(0L, clips.totalMs())
        seekPreview(clips, timeMs)
    }

    // The clip the tools work on: the selected one, or else the one at the playhead, the lowest row's first. While the
    // sounds are being worked on it is a sound, and otherwise something seen.
    val soundsFirst = menu == Menu.Audio || clips.isAudioOnly
    val underPlayhead = if (soundsFirst) {
        val heard = clips.played().filter { it.isSound && it.isShownAt(shownTime(clips, timeMs)) }.minByOrNull { it.row }
        clips.firstOrNull { it.id == heard?.id }
    } else {
        // The background is under everything, so it is only the one meant when nothing else is there.
        val there = clips.played().shownAt(shownTime(clips, timeMs))
        val top = there.firstOrNull { !it.background } ?: there.firstOrNull()
        clips.firstOrNull { it.id == top?.id }
    }
    val current = clips.firstOrNull { it.id == selectedClipId && (menu != Menu.Audio || it.isSound) } ?: underPlayhead

    /** Adds what was picked: videos and pictures to the end of the first row, sounds at the playhead. */
    fun add(picked: List<Clip>) {
        val now = decodeProject(json)
        val new = now.adding(picked, timeMs)
        selectedClipId = null
        val left = picked.count { sound -> sound.isSound && new.clips.none { it.id == sound.id } }
        if (left > 0) toast("$left not added: the video ends there")
        if (new == now) return
        // After adding, the playhead goes to the first new clip.
        val first = if (now.clips.isEmpty()) null else new.clips.firstOrNull { added -> now.clips.none { it.id == added.id } }
        save(new, first?.atMs ?: timeMs)
        if (picked.all { it.isSound }) {
            selectedClipId = picked.lastOrNull { sound -> new.clips.any { it.id == sound.id } }?.id
            menu = Menu.Audio
        }
    }

    /** Where something [lengthMs] long added at the playhead starts. */
    fun startFor(lengthMs: Long): Long {
        val total = clips.totalMs()
        return if (total > 0 && total - timeMs < MIN_CLIP_MS) maxOf(0L, total - lengthMs) else timeMs
    }

    /** Puts a picture or video in a row above what is shown at the playhead. */
    fun addOnTop(picked: Clip) {
        val at = startFor(picked.timelineMs)
        val clip = picked.copy(atMs = at, row = clips.rowAbove(at, picked.timelineMs), scale = 0.5f)
        save(decodeProject(json).copy(clips = decodeProject(json).clips + clip), at)
        selectedClipId = clip.id
        menu = Menu.Edit
    }

    /** Puts a picture or video in the background row at the playhead, three seconds of it. */
    fun addBackground(picked: Clip) {
        if (clips.any { it.background && it.entire }) {
            toast("The background already covers the entire video")
            return
        }
        val end = if (picked.isStill) {
            picked.endMs
        } else {
            min(picked.endMs, picked.startMs + (IMAGE_DEFAULT_MS * picked.speed).toLong())
        }
        val behind = picked.copy(endMs = end, background = true, row = BACKGROUND_ROW, scale = 1f)
        val at = startFor(behind.timelineMs)
        val now = decodeProject(json)
        save(now.copy(clips = now.clips + behind.copy(atMs = at)), at)
        selectedClipId = behind.id
        menu = Menu.Edit
    }

    /** A picture of nothing but [color], which is what a color background is made of. */
    fun colorPicture(color: Int): File {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val file = newDrawingFile()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return file
    }

    fun addColorBackground(color: Int) {
        val solid = color or (0xFF shl 24)
        scope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { colorPicture(solid) }.getOrNull() }
            if (file == null) {
                toast("Couldn't make that background")
                return@launch
            }
            addBackground(
                Clip(System.nanoTime(), file.path, "Color", IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS, kind = ClipKind.Image, fill = solid),
            )
        }
    }

    fun updateClip(id: Long, change: (Clip) -> Clip) {
        val list = decodeProject(json).clips
        val clip = list.firstOrNull { it.id == id } ?: return
        // A change of length makes room or closes up; anything else just replaces the clip.
        val new = list.resized(change(clip))
        if (new != list) commit(new)
    }

    fun split() {
        val clip = current ?: return
        if (!clip.canCutAt(timeMs)) {
            toast("Move the playhead further inside the clip")
            return
        }
        val second = System.nanoTime()
        commit(clips.splitAt(clip.id, timeMs, second))
        selectedClipId = second
    }

    fun cutBefore() {
        val clip = current ?: return
        if (timeMs <= clip.atMs || clip.endAtMs - timeMs < MIN_CLIP_MS) {
            toast("Move the playhead further inside the clip")
            return
        }
        val new = clips.resized(clip.after(timeMs - clip.atMs))
        commit(new, new.first { it.id == clip.id }.atMs)
    }

    fun cutAfter() {
        val clip = current ?: return
        if (timeMs >= clip.endAtMs || timeMs - clip.atMs < MIN_CLIP_MS) {
            toast("Move the playhead further inside the clip")
            return
        }
        val new = clips.resized(clip.before(timeMs - clip.atMs))
        commit(new, new.first { it.id == clip.id }.endAtMs)
    }

    fun deleteClip() {
        val clip = current ?: return
        selectedClipId = null
        commit(clips.removed(clip.id), clip.atMs)
    }

    fun duplicateClip() {
        val clip = current ?: return
        val id = System.nanoTime()
        val new = clips.duplicated(clip.id, id)
        commit(new, clip.endAtMs)
        selectedClipId = id
    }

    /** Holds the frame under the playhead as a picture, put into the clip at that point. */
    fun freezeFrame() {
        val clip = current ?: return
        val time = timeMs.coerceIn(clip.atMs, clip.endAtMs - 1)
        pause()
        preparing = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val bitmap = requireNotNull(decodeFrame(clip.path, clip.sourceAt(time), 3840, exact = true))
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
            // It sits and looks just like the video it was taken from.
            val still = clip.copy(
                id = System.nanoTime(), path = saved.path, name = "Freeze frame", sourceDurationMs = IMAGE_MAX_MS,
                startMs = 0L, endMs = IMAGE_DEFAULT_MS, speed = 1f, kind = ClipKind.Image,
                transition = TRANSITION_NONE, keyFromMs = 0L, keyToMs = 0L,
            )
            val list = decodeProject(json).clips
            val new = if (list.isAudioOnly) list else list.holding(clip.id, time, still, System.nanoTime() + 1)
            if (new != list) commit(new)
            selectedClipId = still.id
        }
    }

    fun extractSound() {
        val clip = current ?: return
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
            save(now.extractingSound(index, id))
            selectedClipId = id
            menu = Menu.Audio
        }
    }

    fun selectClip(id: Long) {
        selectedClipId = id
        menu = if (decodeProject(json).clips.firstOrNull { it.id == id }?.isSound == true) Menu.Audio else Menu.Edit
    }

    /** Opens a panel for a clip, with the playhead where it can be seen. */
    fun edit(clip: Clip, which: ItemEdit) {
        pause()
        editingWhich = which
        editing = clip
        if (!clip.entire && !clip.isShownAt(timeMs)) setTime(clip.atMs)
    }

    /** A new text in a row of its own at the playhead; it is kept when the panel is applied. */
    fun newText() {
        pause()
        val at = startFor(IMAGE_DEFAULT_MS)
        val clip = Clip(
            System.nanoTime(), "", "", IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS, kind = ClipKind.Text,
            atMs = at, row = clips.rowAbove(at, IMAGE_DEFAULT_MS), scale = TEXT_DEFAULT_SIZE,
        )
        selectedClipId = null
        editingWhich = ItemEdit.Words
        editing = clip
        if (!clip.isShownAt(timeMs)) setTime(at)
    }

    /** Gives every clip with sound the equaliser being tried. */
    fun equalizeAll() {
        val draft = editing ?: return
        editing = null
        val list = decodeProject(json).clips
        val new = list.map { if (it.isSound || it.kind == ClipKind.Video) it.copy(eq = draft.eq) else it }
        if (new != list) commit(new)
        selectClip(draft.id)
    }

    fun applyEdit() {
        val draft = editing ?: return
        editing = null
        val list = decodeProject(json).clips
        val new = list.replacingOrAdding(draft)
        if (new != list) save(decodeProject(json).copy(clips = new), timeMs.coerceAtLeast(draft.atMs))
        selectClip(draft.id)
    }

    /** Opens the painting screen for a new drawing, three seconds long at the playhead, or for one there already. */
    fun draw(existing: Clip? = null) {
        pause()
        if (existing != null) {
            if (!existing.entire && !existing.isShownAt(timeMs)) setTime(existing.atMs)
            drawing = existing
            return
        }
        val at = startFor(IMAGE_DEFAULT_MS)
        drawing = Clip(
            System.nanoTime(), "", "Drawing", IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS, kind = ClipKind.Image,
            atMs = at, row = clips.rowAbove(at, IMAGE_DEFAULT_MS),
        )
        selectedClipId = null
        if (at != timeMs) setTime(at)
    }

    /** The painting screen is done: [result] is the drawing, or null when nothing is left of it. */
    fun finishDrawing(original: Clip, result: Clip?) {
        drawing = null
        val list = decodeProject(json).clips
        val new = when {
            result != null -> list.replacingOrAdding(result)
            else -> list.removed(original.id)
        }
        if (new != list) commit(new, timeMs.coerceAtLeast(original.atMs))
        if (result != null) selectClip(result.id) else selectedClipId = null
    }

    /** The clips with the held one where it has been dragged to. */
    fun moved(list: List<Clip>, drag: Move, pxPerMs: Float, snapPx: Float): List<Clip> {
        val clip = list.firstOrNull { it.id == drag.id } ?: return list
        if (drag.px == 0f) return list
        val wanted = clip.atMs + (drag.px / pxPerMs).toLong()
        return list.movedTo(drag.id, list.snappedStart(drag.id, wanted, timeMs, (snapPx / pxPerMs).toLong()))
    }

    /** The project as it would be with the end being dragged let go here. */
    fun trimmed(now: Project, drag: Trim, pxPerMs: Float): Project {
        val delta = (drag.px / pxPerMs).toLong()
        val old = now.clips.firstOrNull { it.id == drag.id } ?: return now
        var new = old.trimmed(drag.atStart, delta)
        if (drag.atStart) {
            val shorter = old.timelineMs - new.timelineMs
            new = new.copy(
                atMs = old.atMs + shorter,
                keyFromMs = (old.keyFromMs - shorter).coerceAtLeast(0L),
                keyToMs = if (old.keyToMs > 0) (old.keyToMs - shorter).coerceAtLeast(1L) else 0L,
            )
        }
        return now.copy(clips = now.clips.resized(new).settled())
    }

    /** Dragging a clip's start keeps what follows still on screen, so the playhead moves over instead. */
    fun timeWhileTrimming(now: Project, after: Project, drag: Trim): Long {
        if (!drag.atStart) return timeMs
        val old = now.clips.firstOrNull { it.id == drag.id } ?: return timeMs
        val new = after.clips.firstOrNull { it.id == drag.id } ?: return timeMs
        return (timeMs + new.endAtMs - old.endAtMs).coerceAtLeast(0L)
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
        val clip = new.clips.firstOrNull { it.id == drag.id }
        if (clip != null) time = time.coerceIn(clip.atMs, maxOf(clip.atMs, clip.endAtMs - 1))
        save(new, time)
    }

    /** While a clip's end is dragged, the preview shows the frame it now starts or ends on. */
    fun showTrimmedEnd(pxPerMs: Float) {
        val drag = trim ?: return
        val now = decodeProject(json).clips
        val old = now.firstOrNull { it.id == drag.id } ?: return
        if (old.isStill) return
        val new = old.trimmed(drag.atStart, (drag.px / pxPerMs).toLong())
        val source = if (drag.atStart) new.startMs else new.endMs - 30
        rowPlayers.show(old, source)
    }

    fun reverseClip() {
        val clip = current ?: return
        if (clip.endMs - clip.startMs > REVERSE_MAX_MS) {
            toast("Only up to ${REVERSE_MAX_MS / 60_000} minutes can be reversed. Cut the clip shorter first.")
            return
        }
        pause()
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
        pause()
        panelClip = clip.id
        draft = clip.look
        panel = which
    }

    fun applyLook(toAll: Boolean) {
        val look = draft
        val id = panelClip
        panel = null
        val list = decodeProject(json).clips
        val new = list.map {
            if ((it.kind == ClipKind.Video || it.kind == ClipKind.Image) && (toAll || it.id == id)) it.copy(look = look) else it
        }
        if (new != list) commit(new)
    }

    fun undo() {
        val previous = undoStack.lastOrNull() ?: return
        pause()
        redoStack = redoStack + json
        undoStack = undoStack.dropLast(1)
        json = previous
    }

    fun redo() {
        val next = redoStack.lastOrNull() ?: return
        pause()
        undoStack = undoStack + json
        redoStack = redoStack.dropLast(1)
        json = next
    }

    fun togglePlay() {
        if (clips.isEmpty()) return
        if (going) {
            pause()
            return
        }
        if (timeMs >= clips.totalMs() - 50) setTime(0L)
        going = true
    }

    /** Runs the export into [output]; [done] is called on the main thread when the file is complete. */
    fun render(
        list: List<Clip>,
        size: FrameSize?,
        output: File,
        withSound: Set<Long> = emptySet(),
        black: File? = null,
        videoMime: String = MimeTypes.VIDEO_H264,
        done: () -> Unit,
    ) {
        val muted = decodeProject(json).silenced
        exportProgress = 0f
        val builder = Transformer.Builder(context)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    black?.delete()
                    done()
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    black?.delete()
                    runCatching { output.delete() }
                    toast("Export failed: ${exportException.message ?: exportException.errorCodeName}")
                }
            })
        if (size != null) builder.setVideoMimeType(videoMime)
        val built = builder.build()
        runCatching { built.start(buildComposition(list, size, muted, withSound, black), output.path) }
            .onSuccess {
                rendering = output
                transformer = built
            }
            .onFailure {
                black?.delete()
                toast("Export failed: ${it.message}")
            }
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
        pause()
        val gif = format == VIDEO_GIF
        // A GIF is a picture to the rest of the phone.
        val place = if (gif) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        val folder = File(Environment.getExternalStoragePublicDirectory(place), "Edited").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val output = freeFile(folder, cleanName(typed).ifEmpty { "edit_$stamp" }, VIDEO_FORMATS[format].extension)
        val convertedLater = format == VIDEO_WEBM
        val rendered = File(if (convertedLater || gif) context.cacheDir else folder, ".render_${System.nanoTime()}.mp4")
        val saved = "Saved ${output.name} in $place/Edited"
        preparing = true
        scope.launch {
            val now = decodeProject(json)
            val missing = withContext(Dispatchers.IO) { list.firstOrNull { it.kind != ClipKind.Text && !File(it.path).isFile } }
            val size = withContext(Dispatchers.IO) {
                val chosen = outputSize(list, now.ratio, if (gif) RESOLUTIONS.first() else now.resolution, now.canvas)
                if (chosen == null || !gif) {
                    chosen
                } else {
                    val scale = min(1f, GIF_SIDE.toFloat() / maxOf(chosen.width, chosen.height))
                    FrameSize(even((chosen.width * scale).roundToInt()), even((chosen.height * scale).roundToInt()))
                }
            }
            // Only a cover that was chosen goes into the file.
            val wanted = now.coverImage || now.coverAtMs >= 0
            val cover = if (wanted) withContext(Dispatchers.IO) { coverPicture(now, RESOLUTIONS[1]) } else null
            val withSound = withContext(Dispatchers.IO) {
                list.filter { it.kind == ClipKind.Video && hasSound(it.path) }.map { it.id }.toSet()
            }
            // The same test the export itself makes, or it would find the black picture missing.
            val plain = list.played().hasPlainBase { it.kind == ClipKind.Image && isAnimated(it.path) }
            val black = if (size == null || gif || plain) {
                null
            } else {
                withContext(Dispatchers.IO) { blackPicture(context.cacheDir, size) }
            }
            preparing = false
            if (missing != null || size == null) {
                black?.delete()
                toast("Couldn't export. Is ${missing?.name ?: "every file"} still there?")
                return@launch
            }
            val lost = wanted && cover == null

            fun convert(cancelled: () -> Boolean, progress: (Float) -> Unit): String? {
                val part = File(folder, ".edit_${System.nanoTime()}.${output.extension}")
                var failed = false
                try {
                    if (gif) {
                        writeGif(list, size, cover, part, cancelled, progress)
                    } else if (format == VIDEO_WEBM) {
                        toWebm(rendered.path, part, cover, cancelled, progress)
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
                return if (lost || failed) "without the cover" else null
            }

            if (gif) {
                // Drawn straight from the timeline, so see-through areas stay see-through.
                finishExport(rendered, output, saved, ::convert)
            } else {
                val mime = if (format == VIDEO_HEVC) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
                render(list, size, rendered, withSound, black, mime) { finishExport(rendered, output, saved, ::convert) }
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
        val single = list.all { it.path == source.path }
        val cut = if (lossless != null) list.simpleCut() else null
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
    val snapPx = with(density) { 8.dp.toPx() }
    val canExport = clips.isNotEmpty() && transformer == null && !saving && !preparing && reversing == null && converting == null
    // The shape of the finished picture, for the preview.
    val visual = clips.filter { (it.kind == ClipKind.Video || it.kind == ClipKind.Image) && !it.isDrawing && it.fill == 0 }
        .minWithOrNull(compareBy<Clip>({ it.background }, { it.row }, { it.atMs }))
    val shape by produceState<FrameSize?>(null, visual?.path, visual?.crop, visual?.turns, project.ratio, project.canvas, audioOnly) {
        value = withContext(Dispatchers.IO) { outputSize(clips, project.ratio, 720, project.canvas) }
    }

    fun pick(sounds: Boolean = false) {
        pickSounds = sounds
        picking = if (sounds || audioOnly) ClipKind.Audio else ClipKind.Video
    }

    /** Makes what is on screen now the cover. */
    fun setCover() {
        save(decodeProject(json).copy(coverPath = "", coverMs = 0L, coverImage = false, coverAtMs = timeMs))
        choosingCover = false
        toast("Cover set")
    }

    BackHandler(enabled = choosingCover) { choosingCover = false }

    BackHandler(enabled = !choosingCover) {
        when {
            editing != null -> editing = null
            panel != null -> panel = null
            fullscreen -> fullscreen = false
            menu != Menu.Root -> {
                menu = Menu.Root
                selectedClipId = null
            }
            transformer == null && !saving && !preparing && reversing == null -> onClose()
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (!fullscreen) {
            EditorTopBar(
                resolution = project.resolution.takeUnless { audioOnly || project.canvas != null },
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
                clips.isEmpty() && editing == null -> Button(onClick = { pick() }) { Text("Add media") }
                audioOnly -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(current?.name.orEmpty(), color = Color.White, style = MaterialTheme.typography.titleMedium)
                    current?.let {
                        WaveStrip(it.path, it.sourceDurationMs, it.startMs, it.endMs, Modifier.fillMaxWidth().height(96.dp).padding(top = 16.dp))
                    }
                }
                else -> {
                    val ratio = shape?.let { it.width.toFloat() / it.height } ?: if (clips.isEmpty()) 16f / 9f else null
                    // While a panel is open its clip shows what is being tried.
                    val open = editing
                    val shown = when {
                        open != null -> clips.replacingOrAdding(open)
                        panel != null -> clips.map { if (it.id == panelClip) it.copy(look = draft) else it }
                        else -> clips
                    }.played()
                    if (ratio != null) {
                        Stage(
                            clips = shown,
                            players = rowPlayers,
                            timeMs = shownTime(shown, timeMs),
                            playing = playing,
                            selectedId = open?.id ?: selectedClipId.takeUnless { fullscreen },
                            onSelect = { if (editing == null && panel == null) selectClip(it) },
                            onChange = { changed ->
                                // What is dragged may be one repeat of a background, so only its place is taken over.
                                fun placed(clip: Clip) = if (clip.background || clip.entire) {
                                    clip.copy(x = changed.x, y = changed.y, scale = changed.scale, rotation = changed.rotation)
                                } else {
                                    changed
                                }
                                val draftClip = editing
                                if (draftClip != null) {
                                    if (draftClip.id == changed.id) editing = placed(draftClip)
                                } else {
                                    updateClip(changed.id) { placed(it) }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                            ratio = ratio,
                            view = stageView,
                            full = fullscreen,
                            onDeselect = { if (editing == null && panel == null) selectedClipId = null },
                            pickId = open?.id?.takeIf { pickingColor },
                            onPick = { color ->
                                val draftClip = editing
                                if (draftClip != null) {
                                    editing = draftClip.copy(keys = (draftClip.keys + (color or (0xFF shl 24))).distinct().takeLast(8))
                                    pickingColor = false
                                }
                            },
                        )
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
            ItemPanel(editingWhich, open, { editing = it }, { editing = null }, { applyEdit() }, pickingColor, { pickingColor = it }, { equalizeAll() })
        } else if (!fullscreen && panel != null && panelTarget != null) {
            AdjustPanel(panelTarget, draft, { draft = it }, { panel = null }, { applyLook(true) }, { applyLook(false) })
        } else if (!fullscreen) {
            if (choosingCover) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Move to the moment you want", Modifier.weight(1f))
                    TextButton(onClick = { choosingCover = false }) { Text("Cancel") }
                    TextButton(onClick = { setCover() }) { Text("Set cover") }
                }
            }
            val drag = trim
            val held = moving
            val drawn = when {
                drag != null -> trimmed(project, drag, pxPerMs)
                held != null -> project.copy(clips = moved(clips, held, pxPerMs, snapPx))
                else -> project
            }
            Timeline(
                state = TimelineState(
                    project = drawn,
                    timeMs = if (drag == null) timeMs else timeWhileTrimming(project, drawn, drag),
                    pxPerMs = pxPerMs,
                    selectedClip = current?.id?.takeIf { menu == Menu.Edit || menu == Menu.Audio },
                    soundsOpen = menu == Menu.Audio || menu == Menu.Edit && current?.isSound == true,
                    cover = if (stillStamp > 0L) still.path to stillStamp else project.cover(),
                ),
                actions = TimelineActions(
                    scrubStart = {
                        pause()
                        dragging = true
                    },
                    scrub = { dx -> setTime(timeMs - (dx / pxPerMs).toLong()) },
                    scrubEnd = { dragging = false },
                    zoom = { zoom = (zoom * it).coerceIn(0.1f, 6f) },
                    clip = { id ->
                        selectClip(id)
                        val clip = clips.firstOrNull { it.id == id }
                        if (clip != null && !clip.entire && !clip.isShownAt(timeMs)) setTime(clip.atMs)
                    },
                    addClip = { pick(sounds = menu == Menu.Audio) },
                    addSound = { pick(sounds = true) },
                    addBackground = { askBackground = true },
                    sounds = {
                        selectedClipId = null
                        menu = if (menu == Menu.Audio) Menu.Root else Menu.Audio
                    },
                    mute = { save(decodeProject(json).copy(muted = !project.muted)) },
                    cover = { askCover = true },
                    transition = { id ->
                        pause()
                        fadeAfter = id
                    },
                    trimStart = { id, atStart ->
                        pause()
                        trim = Trim(id, atStart, 0f)
                    },
                    trimBy = { dx ->
                        trim?.let { trim = it.copy(px = it.px + dx) }
                        showTrimmedEnd(pxPerMs)
                    },
                    trimEnd = { endTrim(pxPerMs) },
                    moveStart = { id ->
                        pause()
                        selectClip(id)
                        moving = Move(id, 0f)
                    },
                    moveBy = { dx -> moving?.let { moving = it.copy(px = it.px + dx) } },
                    moveScroll = { px ->
                        moving?.let { held ->
                            val clip = clips.firstOrNull { it.id == held.id }
                            if (clip != null) {
                                // The end of the timeline moves along with a clip dragged past it.
                                val end = moved(clips, held.copy(px = held.px + px), pxPerMs, snapPx).totalMs()
                                val next = (timeMs + (px / pxPerMs).toLong()).coerceIn(0L, maxOf(timeMs, end))
                                val step = (next - timeMs) * pxPerMs
                                if (step != 0f) {
                                    timeMs = next
                                    // Never further back than the start, so it follows at once on the way out again.
                                    moving = held.copy(px = (held.px + step).coerceAtLeast(-clip.atMs * pxPerMs))
                                }
                            }
                        }
                    },
                    moveEnd = {
                        val held = moving
                        moving = null
                        if (held != null) {
                            val list = decodeProject(json).clips
                            val new = moved(list, held, pxPerMs, snapPx)
                            if (new != list) commit(new) else setTime(timeMs)
                        }
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))

            val hasClip = clips.isNotEmpty()
            /** What can be done with a sound; [clip] is null when there is none to do it with. */
            fun soundTools(clip: Clip?): List<Tool> {
                val has = clip != null
                return listOf(
                    Tool("Add audio", CoreR.drawable.ic_s_add) { pick(sounds = true) },
                    Tool("Move here", R.drawable.ic_ws_move_here, has && clip?.entire != true) {
                        clip?.let { commit(clips.movedTo(it.id, timeMs)) }
                        selectedClipId = clip?.id
                    },
                    Tool("Split", R.drawable.ic_ws_split, has && clip?.entire != true) { split() },
                    Tool("Cut before", R.drawable.ic_ws_cut_before, has && clip?.entire != true) { cutBefore() },
                    Tool("Cut after", R.drawable.ic_ws_cut_after, has && clip?.entire != true) { cutAfter() },
                    Tool("Length", R.drawable.ic_ws_length, has) { askLength = true },
                    Tool("Speed", R.drawable.ic_ws_speed, has) { askSpeed = true },
                    Tool("Volume", R.drawable.ic_ws_volume, has) { askVolume = true },
                    Tool("Fade", R.drawable.ic_ws_fade, has) { askFade = true },
                    Tool("Equaliser", R.drawable.ic_ws_equalizer, has) { clip?.let { edit(it, ItemEdit.Sound) } },
                    Tool("Duplicate", CoreR.drawable.ic_s_copy, has && clip?.entire != true) { duplicateClip() },
                    Tool("Replace", R.drawable.ic_ws_replace, has) { replacing = clip?.id },
                    Tool("Delete", CoreR.drawable.ic_s_delete, has) { deleteClip() },
                )
            }
            val tools = when {
                menu == Menu.Audio -> soundTools(current?.takeIf { it.isSound })
                menu == Menu.Edit && current?.isSound == true -> soundTools(current)
                menu == Menu.Edit -> {
                    val clip = current
                    val has = clip != null
                    val picture = has
                    val filmed = clip?.kind == ClipKind.Video || clip?.kind == ClipKind.Image
                    val video = clip?.kind == ClipKind.Video
                    // One that lasts the entire video has no place of its own on the timeline to cut or move.
                    val free = has && clip?.entire != true
                    listOfNotNull(
                        if (clip?.kind == ClipKind.Text) Tool("Edit text", CoreR.drawable.ic_s_edit) { edit(clip, ItemEdit.Words) } else null,
                        if (clip?.isDrawing == true) Tool("Draw", CoreR.drawable.ic_s_edit) { draw(clip) } else null,
                        if (clip != null && clip.fill != 0) Tool("Color", R.drawable.ic_ws_brush) { recolor = clip.id } else null,
                        Tool("Split", R.drawable.ic_ws_split, free) { split() },
                        Tool("Cut before", R.drawable.ic_ws_cut_before, free) { cutBefore() },
                        Tool("Cut after", R.drawable.ic_ws_cut_after, free) { cutAfter() },
                        Tool("Length", R.drawable.ic_ws_length, has) { askLength = true },
                        if (clip?.isStill == true) null else Tool("Speed", R.drawable.ic_ws_speed, has) { askSpeed = true },
                        Tool("Volume", R.drawable.ic_ws_volume, has && clip?.isStill != true) { askVolume = true },
                        if (video) Tool("Equaliser", R.drawable.ic_ws_equalizer) { clip?.let { edit(it, ItemEdit.Sound) } } else null,
                        Tool("Size", R.drawable.ic_ws_resize, picture) { clip?.let { edit(it, ItemEdit.Transform) } },
                        Tool("Row up", R.drawable.ic_ws_row_up, picture && clip != null && clips.canRaise(clip.id)) {
                            clip?.let { commit(clips.raised(it.id)) }
                            selectedClipId = clip?.id
                        },
                        Tool("Row down", R.drawable.ic_ws_row_down, picture && clip != null && clips.canLower(clip.id)) {
                            clip?.let { commit(clips.lowered(it.id)) }
                            selectedClipId = clip?.id
                        },
                        Tool("Move here", R.drawable.ic_ws_move_here, free) {
                            clip?.let { commit(clips.movedTo(it.id, timeMs)) }
                            selectedClipId = clip?.id
                        },
                        Tool("Green screen", R.drawable.ic_ws_overlay, filmed) { clip?.let { edit(it, ItemEdit.Green) } },
                        Tool("Adjust", R.drawable.ic_ws_adjust, filmed) { openPanel(Panel.Adjust) },
                        Tool("Crop", R.drawable.ic_ws_crop, filmed) {
                            pause()
                            cropping = true
                        },
                        Tool("Rotate", R.drawable.ic_ws_rotate_right, picture) { clip?.let { c -> updateClip(c.id) { it.rotated() } } },
                        Tool("Mirror", R.drawable.ic_ws_mirror, picture) { clip?.let { c -> updateClip(c.id) { it.mirrored() } } },
                        Tool("Duplicate", CoreR.drawable.ic_s_copy, free) { duplicateClip() },
                        Tool("Replace", R.drawable.ic_ws_replace, has && clip?.kind != ClipKind.Text && clip?.isDrawing != true) { replacing = clip?.id },
                        Tool("Freeze", R.drawable.ic_ws_freeze, video && free) { freezeFrame() },
                        Tool("Reverse", R.drawable.ic_ws_reverse, video) { reverseClip() },
                        Tool("Extract audio", R.drawable.ic_ws_music, video) { extractSound() },
                        Tool("Delete", CoreR.drawable.ic_s_delete, has) { deleteClip() },
                    )
                }
                menu == Menu.Ratio -> RATIOS.map { ratio ->
                    Tool(ratio.ifEmpty { "Original" }, R.drawable.ic_ws_ratio, selected = project.canvas == null && project.ratio == ratio) {
                        save(decodeProject(json).copy(ratio = ratio, canvasWidth = 0, canvasHeight = 0))
                    }
                } + Tool("Canvas", R.drawable.ic_ws_canvas, selected = project.canvas != null) { askCanvas = true }
                else -> listOfNotNull(
                    // With nothing but sound, Audio has all of it.
                    if (audioOnly) null else Tool("Edit", CoreR.drawable.ic_s_cut, hasClip) { menu = Menu.Edit },
                    Tool("Audio", R.drawable.ic_ws_music, hasClip) {
                        selectedClipId = null
                        menu = Menu.Audio
                    },
                    if (audioOnly) null else Tool("Text", R.drawable.ic_ws_text) { newText() },
                    if (audioOnly) null else Tool("Draw", CoreR.drawable.ic_s_edit) { draw() },
                    if (audioOnly) null else Tool("Overlay", R.drawable.ic_ws_overlay) { pickOverlay = true },
                    if (audioOnly) null else Tool("Background", R.drawable.ic_ws_background) { askBackground = true },
                    if (audioOnly) null else Tool("Aspect ratio", R.drawable.ic_ws_ratio, hasClip) { menu = Menu.Ratio },
                    if (audioOnly) {
                        null
                    } else {
                        Tool("Close gaps", R.drawable.ic_ws_cut_after, hasClip && clips.closingGaps() != clips) { commit(clips.closingGaps()) }
                    },
                    Tool("Clear", CoreR.drawable.ic_s_clear_all, clips.isNotEmpty()) {
                        askClear = true
                    },
                )
            }
            ToolBar(
                tools = tools,
                onBack = when {
                    menu != Menu.Root -> ({
                        menu = Menu.Root
                        selectedClipId = null
                    })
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
            soundsOnly = pickSounds,
            onKind = { picking = it },
            onPick = { picked ->
                add(picked)
                picking = null
            },
            onDismiss = { picking = null },
        )
    }

    if (pickOverlay) {
        MediaPickerDialog(
            kind = overlayKind,
            onKind = { overlayKind = it },
            onPick = { picked ->
                pickOverlay = false
                picked.firstOrNull()?.let { addOnTop(it) }
            },
            onDismiss = { pickOverlay = false },
            single = "Add on top",
            kinds = listOf(ClipKind.Video, ClipKind.Image),
        )
    }

    if (askBackground) {
        AlertDialog(
            onDismissRequest = { askBackground = false },
            title = { Text("Background") },
            text = {
                Column {
                    TextButton(onClick = { askBackground = false; newColor = true }) { Text("A color") }
                    TextButton(onClick = { askBackground = false; pickBackground = ClipKind.Video }) { Text("An image or video") }
                }
            },
            confirmButton = { TextButton(onClick = { askBackground = false }) { Text("Cancel") } },
        )
    }

    if (newColor) {
        ColorDialog(
            initial = 0xFFFFFFFF.toInt(),
            onPick = {
                newColor = false
                addColorBackground(it)
            },
            onDismiss = { newColor = false },
        )
    }

    pickBackground?.let { kind ->
        MediaPickerDialog(
            kind = kind,
            onKind = { pickBackground = it },
            onPick = { picked ->
                pickBackground = null
                picked.firstOrNull()?.let { addBackground(it) }
            },
            onDismiss = { pickBackground = null },
            single = "Add background",
            kinds = listOf(ClipKind.Video, ClipKind.Image),
        )
    }

    clips.firstOrNull { it.id == recolor }?.let { clip ->
        ColorDialog(
            initial = clip.fill,
            onPick = { picked ->
                recolor = null
                val solid = picked or (0xFF shl 24)
                scope.launch {
                    val file = withContext(Dispatchers.IO) { runCatching { colorPicture(solid) }.getOrNull() }
                    if (file == null) toast("Couldn't change the color") else updateClip(clip.id) { it.copy(path = file.path, fill = solid) }
                }
            },
            onDismiss = { recolor = null },
        )
    }

    if (cropping && current != null) {
        CropDialog(
            clip = current,
            timeMs = current.sourceAt(shownTime(clips, timeMs)),
            onDismiss = { cropping = false },
            onApply = { cropped ->
                cropping = false
                updateClip(cropped.id) { cropped }
            },
        )
    }

    replacing?.let { id ->
        val old = clips.firstOrNull { it.id == id }
        if (old != null && old.kind != ClipKind.Text) {
            var kind by remember(id) { mutableStateOf(old.kind) }
            MediaPickerDialog(
                kind = kind,
                // A sound is replaced by a sound: the picker then offers songs only.
                soundsOnly = old.isSound,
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

    drawing?.let { clip ->
        val now = decodeProject(json)
        DrawingDialog(
            clip = clip,
            others = now.clips.filter { it.id != clip.id },
            ratio = now.ratio,
            resolution = now.resolution,
            canvas = now.canvas,
            timeMs = shownTime(clips, timeMs).let { now ->
                if (clip.entire) now else now.coerceIn(clip.atMs, maxOf(clip.atMs, clip.endAtMs - 1))
            },
            newFile = newDrawingFile,
            onDismiss = { drawing = null },
            onDone = { finishDrawing(clip, it) },
        )
    }

    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text("Using the editor") },
            text = {
                Text(
                    "Drag the timeline to move through time and pinch it to zoom.\n\n" +
                        "Tap a clip to edit it at the white line; hold it and drag to move it. A higher row covers the rows " +
                        "below it. The bar at the bottom scrolls sideways.\n\n" +
                        "All sounds show as one strip. Tap it, or Audio, to open them; sounds that lie over each other are " +
                        "heard together.\n\n" +
                        "The white + adds to the end of the first row. Your work is saved as a draft as you go.",
                )
            },
            confirmButton = { TextButton(onClick = { help = false }) { Text("Close") } },
        )
    }

    if (askLength && current != null) {
        val total = clips.totalMs()
        val length = if (current.entire) total else current.timelineMs
        var seconds by remember(current.id) { mutableFloatStateOf(length / 1000f) }
        var entire by remember(current.id) { mutableStateOf(current.entire) }
        // The background row holds one clip at a time, so there only a lone one can cover everything.
        val alone = !current.background || clips.none { it.background && it.id != current.id }
        AlertDialog(
            onDismissRequest = { askLength = false },
            title = { Text(if (current.background) "Length of the background" else "Length") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Entire video")
                            Text(
                                when {
                                    !alone -> "Delete the other backgrounds first"
                                    current.isStill -> "Lasts as long as the video"
                                    else -> "Lasts as long as the video, starting over if it is shorter"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = entire, onCheckedChange = { entire = it }, enabled = alone)
                    }
                    if (!current.isStill && !entire) {
                        Text("Cut it shorter with the handles on the timeline.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (current.isStill && !entire) {
                        NumberField("Seconds", seconds, 0.5f..IMAGE_MAX_MS / 1000f, { seconds = it }, step = 0.5f, decimals = 1)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askLength = false
                    val typed = (seconds * 10).roundToInt() * 100L
                    // Not through updateClip: going to the entire video must not move the other clips about.
                    val changed = clips.map {
                        if (it.id != current.id) {
                            it
                        } else {
                            val sized = if (it.isStill && !entire) {
                                it.copy(startMs = 0L, endMs = typed.coerceIn(MIN_CLIP_MS, IMAGE_MAX_MS))
                            } else {
                                it
                            }
                            sized.copy(
                                entire = entire,
                                atMs = if (entire) 0L else sized.atMs,
                                transition = if (entire) TRANSITION_NONE else sized.transition,
                            )
                        }
                    }
                    if (changed != clips) commit(changed)
                    selectClip(current.id)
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
                                val clip = current
                                val list = decodeProject(json).clips
                                // Keep the playhead on the same frame of the clip.
                                val into = (timeMs - clip.atMs).coerceIn(0L, clip.timelineMs)
                                commit(list.resized(clip.copy(speed = speed)), clip.atMs + (into * clip.speed / speed).toLong())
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
                    updateClip(current.id) { it.copy(volume = new) }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askVolume = false }) { Text("Cancel") } },
        )
    }

    if (askFade && current?.isSound == true) {
        val selected = current
        // A fade can't be longer than the sound that is heard.
        // One for the entire video fades at the start and end of all its repeats together.
        val length = clips.played().heard().filter { it.clip.id == selected.id }.sumOf { it.lengthMs }
            .takeIf { it > 0 } ?: selected.timelineMs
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
                    updateClip(selected.id) {
                        it.copy(fadeInMs = (fadeIn * 10).roundToInt() * 100L, fadeOutMs = (fadeOut * 10).roundToInt() * 100L)
                    }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { askFade = false }) { Text("Cancel") } },
        )
    }

    if (askCanvas) {
        CanvasDialog(
            current = project.canvas ?: shape?.let { outputSize(clips, project.ratio, project.resolution) } ?: FrameSize(1080, 1920),
            custom = project.canvas != null,
            onDismiss = { askCanvas = false },
            onApply = { size ->
                askCanvas = false
                stageView.reset()
                save(decodeProject(json).copy(canvasWidth = size?.width ?: 0, canvasHeight = size?.height ?: 0))
            },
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
                    if (project.coverImage || project.coverAtMs >= 0) {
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
            text = { Text("All rows and sounds are removed from the timeline. Your files are not deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    askClear = false
                    save(decodeProject(json).copy(clips = emptyList()), 0L)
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
            val new = now.map {
                if (it.id == clip.id || all && now.following(it) != null) it.copy(transition = kind, transitionMs = length) else it
            }
            if (new != now) commit(new)
        }
        AlertDialog(
            onDismissRequest = { fadeAfter = null },
            title = { Text(if (clips.following(clip) == null) "Fade out at the end" else "Transition") },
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
                "Your original files are not changed. See-through areas stay see-through in a GIF and are black otherwise." +
                if (tooLong) " Too long for a GIF: cut it to 60 seconds." else "",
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
        val single = clips.all { it.path == source.path }
        val simple = clips.simpleCut() != null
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
