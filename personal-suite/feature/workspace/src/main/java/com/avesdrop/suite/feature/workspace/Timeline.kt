package com.avesdrop.suite.feature.workspace

import java.io.File
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
private val TRACK_HEIGHT = 56.dp
private val TILE = 56.dp
private val SOUND_TOP = 94.dp
private val SOUND_HEIGHT = 34.dp
private val SOUND_STEP = 38.dp
private val OVERLAY_HEIGHT = 26.dp
private val OVERLAY_STEP = 30.dp

/** Seconds between the labels of the time ruler; the first that leaves them far enough apart is used. */
private val TICKS_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000)

/** What the timeline shows. */
internal data class TimelineState(
    val project: Project,
    val timeMs: Long,
    val pxPerMs: Float,
    val selectedClip: Int?,
    val selectedLayer: Long?,
    val selectedOverlay: Long?,
)

internal class TimelineActions(
    val scrubStart: () -> Unit,
    val scrub: (dx: Float) -> Unit,
    val scrubEnd: () -> Unit,
    val zoom: (Float) -> Unit,
    val clip: (Int) -> Unit,
    val layer: (Long) -> Unit,
    val overlay: (Long) -> Unit,
    val addClip: () -> Unit,
    val addSound: () -> Unit,
    val mute: () -> Unit,
    val cover: () -> Unit,
    val transition: (Int) -> Unit, // the fade after that clip
    val trimStart: (TrimKind, Long, Boolean) -> Unit, // true: its start is dragged, false: its end
    val trimBy: (Float) -> Unit, // pixels, to the right is positive
    val trimEnd: () -> Unit,
)

internal enum class TrimKind { Clip, Sound, Top }

/** Puts a child at [x] pixels and [top], at exactly the size it asks for, even past the edges of the timeline. */
private fun Modifier.at(x: Float, top: Dp): Modifier = this
    .wrapContentSize(Alignment.TopStart, unbounded = true)
    .offset { IntOffset(x.roundToInt(), top.roundToPx()) }

/**
 * The timeline: the playhead stays in the middle and everything moves under it. Drag to move through time, pinch to
 * zoom. Only what is on screen is built, so long videos stay light.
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
    // Text and pictures have rows of their own under the sounds.
    val rows = if (clips.isAudioOnly) emptyMap() else overlayRows(project.overlays)
    val soundsHeight = if (project.layers.isEmpty()) 138.dp else 172.dp

    BoxWithConstraints(
        modifier
            .height(soundsHeight + OVERLAY_STEP * (rows.values.maxOfOrNull { it + 1 } ?: 0))
            .clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var moved = 0f
                    var active = false
                    do {
                        val event = awaitPointerEvent()
                        // A trim handle has taken this touch.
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
        val tile = with(density) { TILE.toPx() }
        val start = width / 2f - state.timeMs * pxPerMs // where time 0 is
        fun xOf(ms: Long) = start + ms * pxPerMs

        Ruler(total, start, pxPerMs, width)

        // Left of the start: mute the clips' own sound, and choose the cover.
        val side = with(density) { 60.dp.toPx() }
        if (start > 0f && !clips.isAudioOnly) {
            Column(
                Modifier.at(start - side * 2.1f, TRACK_TOP).size(56.dp).clickable { latest.mute() },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painterResource(if (project.muted) R.drawable.ic_ws_volume_off else R.drawable.ic_ws_volume),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
                Text(if (project.muted) "Unmute" else "Mute", style = MaterialTheme.typography.labelSmall)
            }
            Box(
                Modifier.at(start - side * 1.1f, TRACK_TOP).size(56.dp).clip(RoundedCornerShape(8.dp)).clickable { latest.cover() },
                contentAlignment = Alignment.Center,
            ) {
                project.cover()?.let { (path, ms) -> Frame(path, ms, Modifier.matchParentSize()) }
                Text(
                    "Cover",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 4.dp),
                )
            }
        }

        var clipStart = 0L
        clips.forEachIndexed { index, clip ->
            val left = xOf(clipStart)
            val right = xOf(clipStart + clip.timelineMs)
            clipStart += clip.timelineMs
            val from = maxOf(left, -tile)
            val until = minOf(right - 2f, width + tile)
            if (until > from) key(clip.id) {
                Box(
                    Modifier
                        .at(from, TRACK_TOP)
                        .width(with(density) { (until - from).toDp() })
                        .height(TRACK_HEIGHT)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { latest.clip(index) },
                ) {
                    if (clip.kind == ClipKind.Audio) {
                        val perPx = clip.speed / pxPerMs
                        WaveStrip(
                            clip.path,
                            clip.sourceDurationMs,
                            clip.startMs + ((from - left) * perPx).toLong(),
                            clip.startMs + ((until - left) * perPx).toLong(),
                            Modifier.fillMaxSize().padding(vertical = 6.dp),
                        )
                    } else {
                        val first = floor((from - left) / tile).toInt()
                        val last = ceil((until - left) / tile).toInt()
                        for (i in first until last) {
                            key(i) {
                                val inside = ((i + 0.5f) * tile / pxPerMs * clip.speed).toLong()
                                val time = if (clip.kind == ClipKind.Image) 0L else (clip.startMs + inside).coerceAtMost(clip.endMs)
                                Frame(clip.path, time, Modifier.at(left + i * tile - from, 0.dp).size(TILE))
                            }
                        }
                    }
                    Text(
                        text = timelineClock(clip.timelineMs) + if (clip.speed != 1f) "  ${speedLabel(clip.speed)}" else "",
                        fontSize = 10.sp,
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier.padding(3.dp).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 3.dp),
                    )
                    if (index == state.selectedClip) {
                        Box(Modifier.matchParentSize().border(2.dp, Color.White, RoundedCornerShape(4.dp)))
                    }
                }
            }
        }

        // The sound tracks under the clips.
        if (project.layers.isEmpty()) {
            if (total > 0) {
                val from = maxOf(xOf(0), -tile)
                val until = minOf(xOf(total), width + tile)
                if (until > from) {
                    Row(
                        Modifier
                            .at(from, SOUND_TOP)
                            .width(with(density) { (until - from).toDp() })
                            .height(SOUND_HEIGHT)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable { latest.addSound() }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("+  Add audio", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    }
                }
            }
        } else {
            Lane.entries.forEachIndexed { row, lane ->
                val heard = project.layers.heard(lane, total).associate { it.layer.id to it.lengthMs }
                project.layers.filter { it.lane == lane }.forEach { layer ->
                    // A sound with nothing left to play (past the end) is drawn faded.
                    val length = heard[layer.id] ?: layer.lengthMs
                    val left = xOf(layer.atMs)
                    val from = maxOf(left, -tile)
                    val until = minOf(xOf(layer.atMs + length), width + tile)
                    if (until > from) {
                        key(layer.id) {
                            Box(
                                Modifier
                                    .at(from, SOUND_TOP + SOUND_STEP * row)
                                    .width(with(density) { (until - from).toDp() })
                                    .height(SOUND_HEIGHT)
                                    .alpha(if (layer.id in heard) 1f else 0.4f)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(MaterialTheme.colorScheme.secondaryContainer)
                                    .clickable { latest.layer(layer.id) },
                            ) {
                                WaveStrip(
                                    layer.path,
                                    layer.sourceDurationMs,
                                    layer.startMs + ((from - left) / pxPerMs).toLong(),
                                    layer.startMs + ((until - left) / pxPerMs).toLong(),
                                    Modifier.fillMaxSize().padding(vertical = 4.dp),
                                )
                                Text(
                                    "${lane.name} · ${layer.name}",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Clip,
                                    modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 6.dp),
                                )
                                if (layer.id == state.selectedLayer) {
                                    Box(Modifier.matchParentSize().border(2.dp, Color.White, RoundedCornerShape(4.dp)))
                                }
                            }
                        }
                    }
                }
            }
        }

        project.overlays.forEach { overlay ->
            val row = rows[overlay.id] ?: return@forEach
            val left = xOf(overlay.atMs)
            val from = maxOf(left, -tile)
            val until = minOf(xOf(overlay.endAtMs), width + tile)
            if (until > from) {
                key(overlay.id) {
                    Box(
                        Modifier
                            .at(from, soundsHeight + OVERLAY_STEP * row)
                            .width(with(density) { (until - from).toDp() })
                            .height(OVERLAY_HEIGHT)
                            .alpha(if (overlay.atMs < total) 1f else 0.4f)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer)
                            .clickable { latest.overlay(overlay.id) },
                    ) {
                        Text(
                            if (overlay.kind == OverlayKind.Text) overlay.text.replace('\n', ' ') else File(overlay.path).name,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 6.dp),
                        )
                        if (overlay.id == state.selectedOverlay) {
                            Box(Modifier.matchParentSize().border(2.dp, Color.White, RoundedCornerShape(4.dp)))
                        }
                    }
                }
            }
        }

        // Between the clips: the fade from one to the next.
        if (!clips.isAudioOnly) {
            var end = 0L
            clips.forEachIndexed { index, clip ->
                end += clip.timelineMs
                val x = xOf(end)
                val beside = state.selectedClip == index || state.selectedClip == index + 1 // the handles are there
                if (!beside && x > -tile && x < width + tile) {
                    key("fade", clip.id) {
                        val half = with(density) { 11.dp.toPx() }
                        Box(
                            Modifier
                                .at(x - half, TRACK_TOP + 17.dp)
                                .size(22.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (clip.transition == TRANSITION_NONE) Color.White else MaterialTheme.colorScheme.primary)
                                .clickable { latest.transition(index) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.width(2.dp).height(12.dp).background(Color.Black))
                        }
                    }
                }
            }
        }

        // Handles on both ends of what is selected, to drag its start and end.
        @Composable
        fun handles(kind: TrimKind, id: Long, fromMs: Long, untilMs: Long, top: Dp, height: Dp) {
            val wide = with(density) { 24.dp.toPx() }
            listOf(true, false).forEach { atStart ->
                val x = xOf(if (atStart) fromMs else untilMs)
                if (x > -wide && x < width + wide) {
                    key(kind, id, atStart) {
                        TrimHandle(if (atStart) x - wide else x, top, height, { latest.trimStart(kind, id, atStart) }, latest)
                    }
                }
            }
        }
        state.selectedClip?.let { index ->
            clips.getOrNull(index)?.let { clip ->
                val from = clips.startOf(index)
                handles(TrimKind.Clip, clip.id, from, from + clip.timelineMs, TRACK_TOP, TRACK_HEIGHT)
            }
        }
        project.layers.firstOrNull { it.id == state.selectedLayer }?.let { layer ->
            val length = project.layers.heard(layer.lane, total).firstOrNull { it.layer.id == layer.id }?.lengthMs
                ?: layer.lengthMs
            handles(
                TrimKind.Sound, layer.id, layer.atMs, layer.atMs + length,
                SOUND_TOP + SOUND_STEP * Lane.entries.indexOf(layer.lane), SOUND_HEIGHT,
            )
        }
        project.overlays.firstOrNull { it.id == state.selectedOverlay }?.let { overlay ->
            rows[overlay.id]?.let { row ->
                handles(TrimKind.Top, overlay.id, overlay.atMs, overlay.endAtMs, soundsHeight + OVERLAY_STEP * row, OVERLAY_HEIGHT)
            }
        }

        // The playhead, and the button that adds to the end, which stays put.
        Box(Modifier.align(Alignment.TopCenter).padding(top = 22.dp).width(2.dp).fillMaxHeight().background(Color.White))
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = TRACK_TOP + 6.dp, end = 10.dp)
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White)
                .clickable { latest.addClip() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(com.avesdrop.suite.core.R.drawable.ic_s_add), contentDescription = "Add", tint = Color.Black)
        }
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
