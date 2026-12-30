package com.avesdrop.suite.feature.workspace

import com.avesdrop.suite.core.design.edgeScroll
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avesdrop.suite.core.media.WaveformCache
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private val TRACK_TOP = 30.dp
private val TRACK_HEIGHT = 56.dp // with one row
private val ROW_HEIGHT = 46.dp // with several
private val ROW_GAP = 4.dp
private const val ROWS_SEEN = 3 // more than this scroll up and down
private val SOUND_HEIGHT = 34.dp // the one strip that stands for all sounds
private val SOUND_STEP = 38.dp
private val SEEN_HEIGHT = 20.dp // the picture's rows while the sounds are open

/** Seconds between the labels of the time ruler; the first that leaves them far enough apart is used. */
private val TICKS_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000)

/** What the timeline shows. */
internal data class TimelineState(
    val project: Project,
    val timeMs: Long,
    val pxPerMs: Float,
    val selectedClip: Long?,
    val soundsOpen: Boolean, // the rows of sounds are open and the rows of what is seen are folded away
    val cover: Pair<String, Long>?,
)

internal class TimelineActions(
    val scrubStart: () -> Unit,
    val scrub: (dx: Float) -> Unit,
    val scrubEnd: () -> Unit,
    val zoom: (Float) -> Unit,
    val clip: (Long) -> Unit,
    val addClip: () -> Unit,
    val addSound: () -> Unit,
    val addBackground: () -> Unit,
    val sounds: () -> Unit, // opens or closes the rows of sounds
    val mute: () -> Unit,
    val cover: () -> Unit,
    val transition: (Long) -> Unit, // the fade after that clip
    val trimStart: (Long, Boolean) -> Unit, // true: its start is dragged, false: its end
    val trimBy: (Float) -> Unit, // pixels, to the right is positive
    val trimEnd: () -> Unit,
    val moveStart: (Long) -> Unit, // a clip is held and dragged to another time
    val moveBy: (Float) -> Unit,
    val moveScroll: (Float) -> Unit, // held near a side: time runs on under the finger, by that many pixels
    val moveEnd: () -> Unit,
)

/** Puts a child at [x] pixels and [top], at exactly the size it asks for, even past the edges of the timeline. */
private fun Modifier.at(x: Float, top: Dp): Modifier = this
    .wrapContentSize(Alignment.TopStart, unbounded = true)
    .offset { IntOffset(x.roundToInt(), top.roundToPx()) }

/**
 * The timeline: the playhead stays in the middle and everything moves under it. A higher row is higher on screen and
 * covers the ones below it in the picture. All sounds show as one strip underneath; opening it folds the picture's rows
 * away and gives the sounds rows of their own. A project with only sound shows those rows all the time. Drag to move
 * through time, pinch to zoom, hold a clip to drag it elsewhere. Only what is on screen is built, so long videos stay
 * light.
 */
@Composable
internal fun Timeline(state: TimelineState, actions: TimelineActions, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val project = state.project
    val clips = project.clips
    val total = clips.totalMs()
    val pxPerMs = state.pxPerMs
    // The gesture handler lives across recompositions, so it must call the newest functions.
    val latest by rememberUpdatedState(actions)
    val audioOnly = clips.isAudioOnly
    val open = state.soundsOpen || audioOnly // the rows shown are those of the sounds
    val folded = open && !audioOnly // with the picture's rows folded away above them
    val sounds = clips.filter { it.isSound }
    val backgrounds = clips.filter { it.background }
    val shown = if (open) sounds else clips.filter { !it.isSound && !it.background }
    val rows = clips.rowCount(sound = open).coerceAtLeast(1)
    val rowHeight = if (rows == 1) TRACK_HEIGHT else ROW_HEIGHT
    val rowStep = rowHeight + ROW_GAP
    val rowsHeight = rowStep * minOf(rows, ROWS_SEEN)
    val rowsTop = if (folded) TRACK_TOP + SEEN_HEIGHT + ROW_GAP else TRACK_TOP
    val bottomRow = rowsTop + rowsHeight - rowStep // the lowest place of a row on screen
    val backTop = rowsTop + rowsHeight + 4.dp // the background's one row, under the picture's
    val soundTop = if (open) backTop else backTop + SOUND_STEP
    val rowScroll = rememberScrollState()
    // The first row stays in view when rows come and go: it is the lowest of the picture's and the highest of the sounds'.
    // So does the row of the selected clip, which is followed when the clip is moved to another one.
    val screen = LocalDensity.current
    val rowPx = with(screen) { rowStep.roundToPx() }
    val viewPx = with(screen) { rowsHeight.roundToPx() }
    val chosenRow = shown.firstOrNull { it.id == state.selectedClip }?.row
    val rowTop = chosenRow?.let { rowPx * (if (open) it else rows - 1 - it) }
    var laidOut by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    LaunchedEffect(rows, open, state.selectedClip, rowTop) {
        withFrameNanos { } // the rows have their new height after this
        val changed = laidOut != (rows to open)
        laidOut = rows to open
        if (changed) rowScroll.scrollTo(if (open) 0 else Int.MAX_VALUE)
        if (rowTop != null) {
            if (rowTop < rowScroll.value) {
                rowScroll.animateScrollTo(rowTop)
            } else if (rowTop + rowPx > rowScroll.value + viewPx) {
                rowScroll.animateScrollTo(rowTop + rowPx - viewPx)
            }
        }
    }

    BoxWithConstraints(
        modifier
            .height(if (open) soundTop else soundTop + SOUND_STEP)
            .clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var moved = 0f
                    var active = false
                    do {
                        val event = awaitPointerEvent()
                        // A trim handle, a held clip or the rows have taken this touch.
                        if (!active && event.changes.any { it.isConsumed }) break
                        val fingers = event.changes.count { it.pressed }
                        val pan = event.calculatePan().x
                        moved += pan
                        if (!active && (fingers >= 2 || abs(moved) > viewConfiguration.touchSlop)) {
                            active = true
                            latest.scrubStart()
                        }
                        if (active) {
                            if (fingers >= 2) latest.zoom(event.calculateZoom()) else latest.scrub(pan)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (active) latest.scrubEnd()
                }
            },
    ) {
        val width = with(density) { maxWidth.toPx() }
        val tile = with(density) { rowHeight.toPx() }
        // Where the finger holding a clip is, across the timeline; null when none is held.
        var finger by remember { mutableStateOf<Float?>(null) }
        val wide by rememberUpdatedState(width)
        val holding = finger != null
        LaunchedEffect(holding) {
            if (!holding) return@LaunchedEffect
            val zone = with(density) { 56.dp.toPx() }
            val fastest = with(density) { 8.dp.toPx() }
            while (true) {
                withFrameNanos { }
                val at = finger ?: break
                val speed = edgeScroll(at, wide, zone, fastest)
                if (speed != 0f) latest.moveScroll(speed)
            }
        }
        val start = width / 2f - state.timeMs * pxPerMs // where time 0 is
        fun xOf(ms: Long) = start + ms * pxPerMs
        fun topOf(row: Int) = rowStep * if (open) row else rows - 1 - row // the highest row of the picture comes first

        Ruler(total, start, pxPerMs, width)

        // Left of the start: mute the clips' own sound, and choose the cover.
        val side = with(density) { 60.dp.toPx() }
        if (start > 0f && !audioOnly) {
            Column(
                Modifier.at(start - side * 2.1f, bottomRow).size(rowHeight).clickable { latest.mute() },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painterResource(if (project.muted) R.drawable.ic_ws_volume_off else R.drawable.ic_ws_volume),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Text(if (project.muted) "Unmute" else "Mute", style = MaterialTheme.typography.labelSmall)
            }
            Box(
                Modifier.at(start - side * 1.1f, bottomRow).size(rowHeight).clip(RoundedCornerShape(8.dp)).clickable { latest.cover() },
                contentAlignment = Alignment.Center,
            ) {
                state.cover?.let { (path, ms) -> Frame(path, ms, Modifier.matchParentSize()) }
                Text(
                    "Cover",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 4.dp),
                )
            }
        }

        // Handles on both ends of what is selected, to drag its start and end.
        @Composable
        fun handles(id: Long, fromMs: Long, untilMs: Long, top: Dp, height: Dp) {
            val wide = with(density) { 24.dp.toPx() }
            listOf(true, false).forEach { atStart ->
                val x = xOf(if (atStart) fromMs else untilMs)
                if (x > -wide && x < width + wide) {
                    key(id, atStart) {
                        TrimHandle(if (atStart) x - wide else x, top, height, { latest.trimStart(id, atStart) }, latest)
                    }
                }
            }
        }

        // The picture's rows folded into one thin strip; a tap brings them back.
        if (folded) {
            clips.filter { !it.isSound && !it.background }.forEach { clip ->
                val from = maxOf(xOf(clip.atMs), -tile)
                val until = minOf(xOf(if (clip.entire) total else clip.endAtMs) - 2f, width + tile)
                if (until > from) key("seen", clip.id) {
                    Box(
                        Modifier
                            .at(from, TRACK_TOP)
                            .width(with(density) { (until - from).toDp() })
                            .height(SEEN_HEIGHT)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { latest.sounds() },
                    )
                }
            }
        }

        Box(Modifier.at(0f, rowsTop).width(maxWidth).height(rowsHeight).verticalScroll(rowScroll)) {
            Box(Modifier.width(this@BoxWithConstraints.maxWidth).height(rowStep * rows)) {
                if (open && sounds.isEmpty() && total > 0) {
                    AddBar("+  Add audio", xOf(0), xOf(total), width, tile, 0.dp) { latest.addSound() }
                }
                shown.forEach { clip ->
                    val left = xOf(clip.atMs)
                    val right = xOf(if (clip.entire) total else clip.endAtMs)
                    val from = maxOf(left, -tile)
                    val until = minOf(right - 2f, width + tile)
                    if (until > from) key(clip.id) {
                        val boxLeft by rememberUpdatedState(from)
                        // One for the entire video has no place of its own to be dragged from.
                        val movable by rememberUpdatedState(!clip.entire)
                        Box(
                            Modifier
                                .at(from, topOf(clip.row))
                                .width(with(density) { (until - from).toDp() })
                                .height(rowHeight)
                                // A sound that starts after the picture has ended isn't heard.
                                .alpha(if (clip.isSound && !clip.entire && clip.atMs >= total) 0.4f else 1f)
                                .clip(RoundedCornerShape(4.dp))
                                .background(
                                    if (clip.isSound) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else if (clip.kind == ClipKind.Text) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                )
                                .clickable { latest.clip(clip.id) }
                                .pointerInput(clip.id, movable) {
                                    if (!movable) return@pointerInput
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { point ->
                                            finger = boxLeft + point.x
                                            latest.moveStart(clip.id)
                                        },
                                        onDragEnd = {
                                            finger = null
                                            latest.moveEnd()
                                        },
                                        onDragCancel = {
                                            finger = null
                                            latest.moveEnd()
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            finger = finger?.plus(amount.x)
                                            latest.moveBy(amount.x)
                                        },
                                    )
                                },
                        ) {
                            if (clip.kind == ClipKind.Audio) {
                                ClipWave(clip, left, from, until, pxPerMs, 6.dp)
                            } else if (clip.kind == ClipKind.Text) {
                                Text(
                                    clip.text.replace('\n', ' '),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Clip,
                                    modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 6.dp),
                                )
                            } else {
                                val first = floor((from - left) / tile).toInt()
                                val last = ceil((until - left) / tile).toInt()
                                for (i in first until last) {
                                    key(i) {
                                        val time = frameTime(clip, ((i + 0.5f) * tile / pxPerMs * clip.speed).toLong())
                                        Frame(clip.path, time, Modifier.at(left + i * tile - from, 0.dp).size(rowHeight))
                                    }
                                }
                            }
                            Text(
                                text = (if (clip.entire) "Entire video" else timelineClock(clip.timelineMs)) + (if (clip.speed != 1f) "  ${speedLabel(clip.speed)}" else "") +
                                    if (clip.isSound) "  ${clip.name}" else "",
                                fontSize = 10.sp,
                                color = Color.White,
                                maxLines = 1,
                                modifier = Modifier.padding(3.dp).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 3.dp),
                            )
                            if (clip.id == state.selectedClip) {
                                Box(Modifier.matchParentSize().border(2.dp, Color.White, RoundedCornerShape(4.dp)))
                            }
                        }
                    }
                }

                // Between two clips of a row, and at the end of the first: the fade there.
                if (!open) {
                    val last = shown.filter { it.row == 0 && !it.entire }.maxByOrNull { it.endAtMs }?.id
                    shown.filter { !it.entire }.forEach { clip ->
                        val next = clips.following(clip)
                        val x = xOf(clip.endAtMs)
                        val beside = state.selectedClip == clip.id || state.selectedClip == next?.id // the handles are there
                        if ((next != null || clip.id == last) && !beside && x > -tile && x < width + tile) {
                            key("fade", clip.id) {
                                val half = with(density) { 11.dp.toPx() }
                                Box(
                                    Modifier
                                        .at(x - half, topOf(clip.row) + (rowHeight - 22.dp) / 2)
                                        .size(22.dp)
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(
                                            if (clip.transition == TRANSITION_NONE) Color.White else MaterialTheme.colorScheme.primary,
                                        )
                                        .clickable { latest.transition(clip.id) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(Modifier.width(2.dp).height(12.dp).background(Color.Black))
                                }
                            }
                        }
                    }
                }

                shown.firstOrNull { it.id == state.selectedClip && !it.entire }?.let { clip ->
                    handles(clip.id, clip.atMs, clip.endAtMs, topOf(clip.row), rowHeight)
                }
            }
        }

        // The background: one row, so its clips are only ever moved along it.
        if (!open && total > 0) {
            if (backgrounds.isEmpty()) {
                AddBar("+  Add background", xOf(0), xOf(total), width, tile, backTop) { latest.addBackground() }
            } else {
                val side = with(density) { SOUND_HEIGHT.toPx() }
                backgrounds.forEach { clip ->
                    val left = xOf(if (clip.entire) 0L else clip.atMs)
                    val from = maxOf(left, -tile)
                    val until = minOf(xOf(if (clip.entire) total else clip.endAtMs) - 2f, width + tile)
                    if (until > from) key("back", clip.id) {
                        val boxLeft by rememberUpdatedState(from)
                        val movable by rememberUpdatedState(!clip.entire)
                        Box(
                            Modifier
                                .at(from, backTop)
                                .width(with(density) { (until - from).toDp() })
                                .height(SOUND_HEIGHT)
                                .clip(RoundedCornerShape(4.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable { latest.clip(clip.id) }
                                .pointerInput(clip.id, movable) {
                                    if (!movable) return@pointerInput
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { point ->
                                            finger = boxLeft + point.x
                                            latest.moveStart(clip.id)
                                        },
                                        onDragEnd = {
                                            finger = null
                                            latest.moveEnd()
                                        },
                                        onDragCancel = {
                                            finger = null
                                            latest.moveEnd()
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            finger = finger?.plus(amount.x)
                                            latest.moveBy(amount.x)
                                        },
                                    )
                                },
                        ) {
                            val first = floor((from - left) / side).toInt()
                            val last = ceil((until - left) / side).toInt()
                            for (i in first until last) {
                                key(i) {
                                    val time = frameTime(clip, ((i + 0.5f) * side / pxPerMs * clip.speed).toLong())
                                    Frame(clip.path, time, Modifier.at(left + i * side - from, 0.dp).size(SOUND_HEIGHT))
                                }
                            }
                            Text(
                                if (clip.entire) "Entire video" else timelineClock(clip.timelineMs),
                                fontSize = 10.sp,
                                color = Color.White,
                                maxLines = 1,
                                modifier = Modifier.padding(3.dp).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 3.dp),
                            )
                            if (clip.id == state.selectedClip) {
                                Box(Modifier.matchParentSize().border(2.dp, Color.White, RoundedCornerShape(4.dp)))
                            }
                        }
                    }
                }
                backgrounds.firstOrNull { it.id == state.selectedClip && !it.entire }?.let { clip ->
                    handles(clip.id, clip.atMs, clip.endAtMs, backTop, SOUND_HEIGHT)
                }
            }
        }

        // All sounds as one strip under the picture's rows; a tap opens them.
        if (!open && total > 0) {
            if (sounds.isEmpty()) {
                AddBar("+  Add audio", xOf(0), xOf(total), width, tile, soundTop) { latest.addSound() }
            } else {
                sounds.forEach { clip ->
                    val left = xOf(clip.atMs)
                    val from = maxOf(left, -tile)
                    val until = minOf(xOf(if (clip.entire) total else minOf(clip.endAtMs, total)), width + tile)
                    if (until > from) key("sound", clip.id) {
                        Box(
                            Modifier
                                .at(from, soundTop)
                                .width(with(density) { (until - from).toDp() })
                                .height(SOUND_HEIGHT)
                                .clip(RoundedCornerShape(4.dp))
                                // Sounds heard together show through each other.
                                .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f))
                                .clickable { latest.sounds() },
                        ) {
                            ClipWave(clip, left, from, until, pxPerMs, 4.dp)
                        }
                    }
                }
            }
        }

        // The playhead, and the button that adds to the end of the first row, which stays put.
        Box(Modifier.align(Alignment.TopCenter).padding(top = 22.dp).width(2.dp).fillMaxHeight().background(Color.White))
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = bottomRow + (rowHeight - 40.dp) / 2, end = 10.dp)
                .size(40.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White)
                .clickable { latest.addClip() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(com.avesdrop.suite.core.R.drawable.ic_s_add), contentDescription = "Add", tint = Color.Black)
        }
    }
}

/** Narrower than this, the repeats of a sound are not drawn one by one. */
private const val MIN_WAVE_REPEAT_PX = 24f

/** The moment of its file a clip shows [inside] milliseconds of the file into its box; a repeating one starts over. */
private fun frameTime(clip: Clip, inside: Long): Long = when {
    clip.isStill -> 0L
    clip.entire -> clip.startMs + inside.coerceAtLeast(0L) % (clip.endMs - clip.startMs).coerceAtLeast(1L)
    else -> (clip.startMs + inside).coerceAtMost(clip.endMs)
}

/**
 * The loudness of a sound's box, which starts at [left] and shows [from]..[until] of the screen. One for the entire
 * video shows its shape once for every time it plays.
 */
@Composable
private fun ClipWave(clip: Clip, left: Float, from: Float, until: Float, pxPerMs: Float, inset: Dp) {
    val perPx = clip.speed / pxPerMs
    val once = clip.timelineMs * pxPerMs
    if (!clip.entire || once < MIN_WAVE_REPEAT_PX) {
        WaveStrip(
            clip.path,
            clip.sourceDurationMs,
            clip.startMs + ((from - left) * perPx).toLong(),
            clip.startMs + ((until - left) * perPx).toLong(),
            Modifier.fillMaxSize().padding(vertical = inset),
        )
        return
    }
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize().padding(vertical = inset)) {
        for (i in floor((from - left) / once).toInt() until ceil((until - left) / once).toInt()) {
            val begins = left + i * once
            val shownFrom = maxOf(from, begins)
            val shownUntil = minOf(until, begins + once)
            if (shownUntil <= shownFrom) continue
            key(i) {
                WaveStrip(
                    clip.path,
                    clip.sourceDurationMs,
                    clip.startMs + ((shownFrom - begins) * perPx).toLong(),
                    clip.startMs + ((shownUntil - begins) * perPx).toLong(),
                    Modifier
                        .at(shownFrom - from, 0.dp)
                        .width(with(density) { (shownUntil - shownFrom).toDp() })
                        .fillMaxHeight(),
                )
            }
        }
    }
}

/** The bar from [left] to [right] pixels that offers to add a sound or a background. */
@Composable
private fun AddBar(label: String, left: Float, right: Float, width: Float, tile: Float, top: Dp, onClick: () -> Unit) {
    val from = maxOf(left, -tile)
    val until = minOf(right, width + tile)
    if (until <= from) return
    Row(
        Modifier
            .at(from, top)
            .width(with(LocalDensity.current) { (until - from).toDp() })
            .height(SOUND_HEIGHT)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** A grip at one end of the selected item. Its drag is its own: the timeline does not move with it. */
@Composable
private fun TrimHandle(x: Float, top: Dp, height: Dp, onStart: () -> Unit, actions: TimelineActions) {
    val start by rememberUpdatedState(onStart)
    val latest by rememberUpdatedState(actions)
    Box(
        Modifier
            .at(x, top)
            .width(24.dp)
            .height(height)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.White)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    start()
                    try {
                        do {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            latest.trimBy(change.positionChange().x)
                            change.consume()
                        } while (change.pressed)
                    } finally {
                        latest.trimEnd()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(3.dp).height(14.dp).background(Color.Black))
    }
}

@Composable
private fun Ruler(totalMs: Long, start: Float, pxPerMs: Float, width: Float) {
    val density = LocalDensity.current
    val gap = with(density) { 72.dp.toPx() }
    val step = TICKS_MS.firstOrNull { it * pxPerMs >= gap } ?: TICKS_MS.last()
    val label = with(density) { 48.dp.toPx() }
    val first = (floor((-start - label) / pxPerMs / step).toLong()).coerceAtLeast(0L)
    val last = (ceil((width - start + label) / pxPerMs / step).toLong()).coerceAtMost(totalMs / step + 2)
    for (i in first..last) {
        val x = start + i * step * pxPerMs
        Text(
            timelineClock(i * step),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.at(x - label / 2, 4.dp).width(48.dp),
        )
        val dot = x + step * pxPerMs / 2
        Box(Modifier.at(dot, 11.dp).size(3.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.onSurfaceVariant))
    }
}

/** The loudness shape of the part [fromMs]..[untilMs] of a file that is [durationMs] long. */
@Composable
internal fun WaveStrip(path: String, durationMs: Long, fromMs: Long, untilMs: Long, modifier: Modifier) {
    val context = LocalContext.current
    val peaks by produceState<FloatArray?>(null, path) { value = WaveformCache.peaks(context, path) }
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val bars = peaks ?: return@Canvas
        val length = durationMs.coerceAtLeast(1L).toFloat()
        val from = fromMs / length * bars.size
        val span = ((untilMs - fromMs) / length * bars.size).coerceAtLeast(0.001f)
        // One line every few pixels, each showing the loudness at that moment.
        val step = 6f
        var x = 0f
        while (x < size.width) {
            val bar = bars[(from + x / size.width * span).toInt().coerceIn(0, bars.lastIndex)]
            val height = (size.height * bar).coerceAtLeast(2f)
            drawRect(color.copy(alpha = 0.7f), Offset(x, (size.height - height) / 2), Size(3f, height))
            x += step
        }
    }
}
