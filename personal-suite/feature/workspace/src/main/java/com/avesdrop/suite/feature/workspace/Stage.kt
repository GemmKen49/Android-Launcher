@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The preview of a timeline with pictures: every row drawn where the export will draw it.

private const val DRIFT_MS = 300L

/**
 * The players of the preview, one for each row that has videos or sounds, each holding that row's clips as one list so
 * that one follows the other smoothly. The editor's own clock leads; [sync] keeps the players with it.
 */
internal class RowPlayers(private val context: Context) {
    private class Row(val player: ExoPlayer, val equalizer: EqualizerProcessor) {
        var clips: List<Clip> = emptyList()
    }

    private val rows = mutableMapOf<Int, Row>()

    /** Equaliser gains being tried out for one clip, by its id, in place of those it has. */
    var tried: Pair<Long, List<Float>>? = null

    /** Players whose sound goes through [equalizer]. */
    private class Renderers(context: Context, private val equalizer: EqualizerProcessor) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf<AudioProcessor>(equalizer))
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .build()
    }

    // Rows of sounds count separately from rows of what is seen, so they are kept under numbers of their own.
    private fun keyOf(clip: Clip) = if (clip.isSound) -(clip.row + 1) else clip.row

    fun player(row: Int): ExoPlayer? = rows[row]?.player

    private fun content(clips: List<Clip>) = clips.map { listOf(it.path, it.startMs, it.endMs) }

    fun load(clips: List<Clip>) {
        val wanted = clips.filter { it.kind == ClipKind.Video || it.isSound }.groupBy { keyOf(it) }
        rows.keys.toList().filter { it !in wanted }.forEach { rows.remove(it)?.player?.release() }
        wanted.forEach { (index, list) ->
            val sorted = list.sortedBy { it.atMs }
            val row = rows.getOrPut(index) {
                val equalizer = EqualizerProcessor()
                val player = ExoPlayer.Builder(context, Renderers(context, equalizer)).build()
                if (index < 0) {
                    player.trackSelectionParameters =
                        player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                }
                Row(player, equalizer)
            }
            val changed = content(row.clips) != content(sorted)
            row.clips = sorted
            if (changed) {
                row.player.setMediaItems(sorted.map { it.toMediaItem() })
                row.player.prepare()
            }
        }
    }

    /** [muted] silences the videos; sounds of their own are still heard. */
    fun sync(timeMs: Long, playing: Boolean, muted: Boolean) {
        rows.values.forEach { row ->
            val player = row.player
            val index = row.clips.indexOfFirst { it.isShownAt(timeMs) }
            if (index < 0) {
                player.pause()
                // Ready at the start of the next one.
                val next = row.clips.indexOfFirst { it.atMs > timeMs }
                if (next >= 0 && (player.currentMediaItemIndex != next || player.currentPosition > 50)) player.seekTo(next, 0L)
                return@forEach
            }
            val clip = row.clips[index]
            row.equalizer.gains = tried?.takeIf { it.first == clip.id }?.second ?: clip.eq
            val offset = ((timeMs - clip.atMs) * clip.speed).toLong()
            if (player.playbackParameters.speed != clip.speed) player.playbackParameters = PlaybackParameters(clip.speed)
            val volume = if (clip.isSound) {
                clip.volume * fadeGain(timeMs - clip.atMs, clip.timelineMs, clip.fadeInMs, clip.fadeOutMs)
            } else {
                if (muted) 0f else clip.volume
            }
            // The preview can't go above 100%; the export can.
            player.volume = volume.coerceIn(0f, 1f)
            val current = player.currentMediaItemIndex
            if (current != index) {
                // Just before a cut the player may already be on the next one.
                val early = playing && current == index + 1 && clip.endAtMs - timeMs < DRIFT_MS
                if (!early) player.seekTo(index, offset)
            } else {
                val allowed = if (playing) (DRIFT_MS * clip.speed).toLong() else 30L
                val moving = player.playbackState == Player.STATE_READY || !playing
                if (moving && abs(player.currentPosition - offset) > allowed) player.seekTo(index, offset)
            }
            player.playWhenReady = playing
        }
    }

    /** True while a clip that should be seen or heard is still loading, so the clock waits for it. */
    fun isLoading(timeMs: Long): Boolean = rows.values.any { row ->
        row.player.playbackState == Player.STATE_BUFFERING && row.clips.any { it.isShownAt(timeMs) }
    }

    /** Shows the moment [sourceMs] of [clip]'s file, as far as the loaded part reaches. */
    fun show(clip: Clip, sourceMs: Long) {
        val row = rows[keyOf(clip)] ?: return
        val index = row.clips.indexOfFirst { it.id == clip.id }
        if (index < 0) return
        val loaded = row.clips[index]
        row.player.seekTo(index, (sourceMs - loaded.startMs).coerceIn(0L, loaded.endMs - loaded.startMs))
    }

    fun pause() = rows.values.forEach { it.player.pause() }

    fun release() {
        rows.values.forEach { it.player.release() }
        rows.clear()
    }
}

/** The pieces of a clip being shown, for picking colors and placing the handles. */
private class Shown(val picture: Bitmap?, val width: Float, val height: Float, val scale: Float)

private enum class Grab { Move, Resize, Rotate }

private fun sizeRange(clip: Clip) = if (clip.kind == ClipKind.Text) TEXT_SIZES else PICTURE_SIZES

/**
 * The frame with what is in it at [timeMs]: the clips of every row, the fades, and the gestures. What no clip covers is
 * drawn as a checkerboard.
 */
@Composable
internal fun Stage(
    clips: List<Clip>,
    players: RowPlayers,
    timeMs: Long,
    playing: Boolean,
    selectedId: Long?,
    onSelect: (Long) -> Unit,
    onChange: (Clip) -> Unit,
    modifier: Modifier = Modifier,
    pickId: Long? = null, // the clip whose backdrop color is being tapped on
    onPick: (Int) -> Unit = {},
) {
    BoxWithConstraints(modifier.clipToBounds()) {
        val frameW = constraints.maxWidth.toFloat()
        val frameH = constraints.maxHeight.toFloat()
        var live by remember { mutableStateOf<Clip?>(null) }
        val drawn = remember { mutableStateMapOf<Long, Shown>() }
        val visible = clips.shownAt(timeMs)
        val all by rememberUpdatedState(visible)
        val selected by rememberUpdatedState(selectedId)
        val select by rememberUpdatedState(onSelect)
        val change by rememberUpdatedState(onChange)
        val picking by rememberUpdatedState(pickId)
        val picked by rememberUpdatedState(onPick)
        val knob = with(LocalDensity.current) { 14.dp.toPx() }

        /** Where the clip is drawn, as measured for it, or null until it has been. */
        fun place(clip: Clip): Placed? {
            val shown = drawn[clip.id] ?: return null
            // A text is drawn at one size and stretched while it is being resized.
            val stretch = if (clip.kind == ClipKind.Text) clip.scale / shown.scale.coerceAtLeast(0.001f) else 1f
            return placed(clip, shown.width * stretch, shown.height * stretch, frameW, frameH)
        }

        fun handle(clip: Clip, place: Placed, up: Boolean): Offset {
            val halfH = place.boxHeight / 2
            val (x, y) = turned(place.boxWidth / 2, if (up) -halfH else halfH, clip.rotation)
            return Offset(
                (clip.x * frameW + x).coerceIn(knob, maxOf(knob, frameW - knob)),
                (clip.y * frameH + y).coerceIn(knob, maxOf(knob, frameH - knob)),
            )
        }

        Checkerboard(Modifier.fillMaxSize())
        visible.forEach { clip ->
            val shownClip = live?.takeIf { it.id == clip.id } ?: clip
            // One video view for each row stays put while its videos follow each other.
            val viaView = clip.kind == ClipKind.Video && clip.keys.isEmpty() && clip.id != pickId
            key(if (viaView) "row ${clip.row}" else clip.id) {
                ClipItem(
                    clip = if (clip.id == pickId) shownClip.copy(keys = emptyList()) else shownClip,
                    viaView = viaView,
                    player = players.player(clip.row),
                    timeMs = timeMs,
                    playing = playing,
                    frameW = frameW,
                    frameH = frameH,
                    selected = clip.id == selectedId,
                ) { drawn[clip.id] = it }
            }
        }
        clips.fadings().forEach { fading ->
            val amount = fading.amountAt(timeMs)
            if (amount > 0f) Box(Modifier.fillMaxSize().background(Color(fading.color).copy(alpha = amount)))
        }

        Box(
            Modifier.fillMaxSize().pointerInput(frameW, frameH) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val dropper = all.firstOrNull { it.id == picking }
                    if (dropper != null) {
                        down.consume()
                        val picture = drawn[dropper.id]?.picture
                        val at = place(dropper)?.let { sourcePoint(dropper, it, down.position.x, down.position.y, frameW, frameH) }
                        if (picture != null && at != null) {
                            picked(
                                picture.getPixel(
                                    (at.first * (picture.width - 1)).roundToInt().coerceIn(0, picture.width - 1),
                                    (at.second * (picture.height - 1)).roundToInt().coerceIn(0, picture.height - 1),
                                ),
                            )
                        }
                        return@awaitEachGesture
                    }
                    val reach = 24.dp.toPx()
                    val chosen = all.firstOrNull { it.id == selected }
                    var grab = Grab.Move
                    var target: Clip? = null
                    if (chosen != null) {
                        place(chosen)?.let { place ->
                            if ((down.position - handle(chosen, place, up = false)).getDistance() < reach) {
                                grab = Grab.Resize
                                target = chosen
                            } else if ((down.position - handle(chosen, place, up = true)).getDistance() < reach) {
                                grab = Grab.Rotate
                                target = chosen
                            }
                        }
                    }
                    var movable = true
                    if (target == null) {
                        target = all.lastOrNull {
                            val place = place(it) ?: return@lastOrNull false
                            insideTurned(
                                down.position.x - it.x * frameW, down.position.y - it.y * frameH,
                                maxOf(place.boxWidth / 2, reach), maxOf(place.boxHeight / 2, reach), it.rotation,
                            )
                        }
                        // A clip still filling its place is selected first, so a stray swipe doesn't move it.
                        movable = target?.let { it.id == selected || !it.isUnmoved } ?: false
                    }
                    val start = target ?: chosen ?: return@awaitEachGesture
                    if (target != null) {
                        down.consume()
                        if (start.id != selected) select(start.id)
                    }
                    val center = Offset(start.x * frameW, start.y * frameH)
                    val startDistance = hypot(down.position.x - center.x, down.position.y - center.y).coerceAtLeast(1f)
                    val startAngle = atan2(down.position.y - center.y, down.position.x - center.x)
                    val range = sizeRange(start)
                    var pinched = false
                    var scale = start.scale
                    var angle = start.rotation
                    var x = start.x
                    var y = start.y
                    fun snapped(value: Float) = if (abs(value - 0.5f) < 0.015f) 0.5f else value
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        val main = event.changes.firstOrNull { it.id == down.id }
                        if (fingers >= 2) {
                            pinched = true
                            val pan = event.calculatePan()
                            scale = (scale * event.calculateZoom()).coerceIn(range.start, range.endInclusive)
                            angle += event.calculateRotation()
                            x = (x + pan.x / frameW).coerceIn(0f, 1f)
                            y = (y + pan.y / frameH).coerceIn(0f, 1f)
                            live = start.copy(scale = scale, rotation = snappedAngle(angle), x = x, y = y)
                        } else if (!pinched && target != null && main != null && main.pressed) {
                            val travelled = main.position - down.position
                            if (live != null || travelled.getDistance() > viewConfiguration.touchSlop) {
                                val from = main.position - center
                                live = when (grab) {
                                    Grab.Move -> if (!movable) {
                                        null
                                    } else {
                                        start.copy(
                                            x = snapped((start.x + travelled.x / frameW).coerceIn(0f, 1f)),
                                            y = snapped((start.y + travelled.y / frameH).coerceIn(0f, 1f)),
                                        )
                                    }
                                    Grab.Resize -> start.copy(
                                        scale = (start.scale * from.getDistance() / startDistance)
                                            .coerceIn(range.start, range.endInclusive),
                                    )
                                    Grab.Rotate -> start.copy(
                                        rotation = snappedAngle(
                                            start.rotation + Math.toDegrees((atan2(from.y, from.x) - startAngle).toDouble()).toFloat(),
                                        ),
                                    )
                                }
                            }
                        }
                        if (live != null) event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                    live?.let { change(it) }
                    live = null
                }
            },
        )

        val chosen = (live?.takeIf { it.id == selectedId } ?: visible.firstOrNull { it.id == selectedId })
        val chosenPlace = chosen?.let { place(it) }
        if (chosen != null && chosenPlace != null) {
            Knob(handle(chosen, chosenPlace, up = false), knob, R.drawable.ic_ws_resize)
            Knob(handle(chosen, chosenPlace, up = true), knob, R.drawable.ic_ws_rotate)
        }
    }
}

@Composable
private fun Checkerboard(modifier: Modifier) {
    Canvas(modifier) {
        val side = 12.dp.toPx()
        drawRect(Color(0xFF2B2B2B))
        var row = 0
        var y = 0f
        while (y < size.height) {
            var x = if (row % 2 == 0) 0f else side
            while (x < size.width) {
                drawRect(Color(0xFF3D3D3D), Offset(x, y), Size(side, side))
                x += 2 * side
            }
            y += side
            row++
        }
    }
}

/** A round button for dragging, centered at [at] of the frame it is in. */
@Composable
internal fun Knob(at: Offset, radius: Float, icon: Int) {
    val size = with(LocalDensity.current) { (radius * 2).toDp() }
    Box(
        Modifier
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .offset { IntOffset((at.x - radius).roundToInt(), (at.y - radius).roundToInt()) }
            .size(size)
            .background(Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Color.Black, modifier = Modifier.fillMaxSize().padding(5.dp))
    }
}

/** One clip in the frame, placed the way [Scene] draws it. */
@Composable
private fun ClipItem(
    clip: Clip,
    viaView: Boolean,
    player: ExoPlayer?,
    timeMs: Long,
    playing: Boolean,
    frameW: Float,
    frameH: Float,
    selected: Boolean,
    onShown: (Shown) -> Unit,
) {
    var picture: Bitmap? = null
    val sourceW: Float
    val sourceH: Float
    var stretch = 1f
    var madeAt = clip.scale
    when {
        clip.kind == ClipKind.Text -> {
            val content = Clip(0L, "", "", 0L, 0L, 0L, kind = ClipKind.Text, scale = clip.scale, text = clip.text, face = clip.face)
            val text by produceState<Pair<Bitmap, Float>?>(null, content, frameW) {
                value = withContext(Dispatchers.IO) { renderText(content, frameW.roundToInt())?.let { it to content.scale } }
            }
            val made = text ?: return
            picture = made.first
            madeAt = made.second
            sourceW = made.first.width.toFloat()
            sourceH = made.first.height.toFloat()
            stretch = clip.scale / made.second.coerceAtLeast(0.001f)
        }
        clip.kind == ClipKind.Image -> {
            val side = (max(frameW, frameH) * max(1f, clip.scale)).roundToInt()
            val plain by produceState<Bitmap?>(null, clip.path, side) {
                value = withContext(Dispatchers.IO) { loadPicture(clip.path, side) }
            }
            val still = plain ?: return
            val animation by produceState<MovingPicture?>(null, clip.path) {
                value = withContext(Dispatchers.IO) { loadMoving(clip.path) }
            }
            val loaded = animation?.let { movingFrame(it, timeMs - clip.atMs) } ?: still
            picture = if (clip.isKeyedAt(timeMs)) {
                val keyed by produceState<Bitmap?>(null, loaded, clip.keys, clip.keyStrength) {
                    value = withContext(Dispatchers.Default) { keyedCopy(loaded, clip) }
                }
                keyed ?: loaded
            } else {
                loaded
            }
            sourceW = loaded.width.toFloat()
            sourceH = loaded.height.toFloat()
        }
        else -> {
            val size by produceState<FrameSize?>(null, clip.path) {
                value = withContext(Dispatchers.IO) { pictureSize(clip) }
            }
            val known = size ?: return
            sourceW = known.width.toFloat()
            sourceH = known.height.toFloat()
            if (!viaView) picture = videoFrame(clip, timeMs, frameW, frameH) ?: return
        }
    }
    val place = placed(clip, sourceW * stretch, sourceH * stretch, frameW, frameH)
    val shownPicture = picture
    SideEffect { onShown(Shown(shownPicture, sourceW, sourceH, madeAt)) }
    val crop = clip.crop
    val fullW = place.width / (crop.right - crop.left)
    val fullH = place.height / (crop.bottom - crop.top)
    val density = LocalDensity.current
    val outer = with(density) { Modifier.requiredSize(place.width.toDp(), place.height.toDp()) }
    val inner = with(density) { Modifier.requiredSize(fullW.toDp(), fullH.toDp()) }
    Box(
        Modifier
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .offset { IntOffset((clip.x * frameW - place.width / 2).roundToInt(), (clip.y * frameH - place.height / 2).roundToInt()) }
            .then(outer)
            .graphicsLayer {
                rotationZ = clip.rotation + 90f * clip.turns
                scaleX = if (clip.mirror) -1f else 1f
            }
            .then(if (selected) Modifier.border(1.dp, Color.White) else Modifier)
            .clipToBounds(),
    ) {
        Box(
            Modifier
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .offset { IntOffset((-crop.left * fullW).roundToInt(), (-crop.top * fullH).roundToInt()) }
                .then(inner),
        ) {
            if (shownPicture != null) {
                Image(
                    shownPicture.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    colorFilter = colorFilterFor(clip.look),
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (player != null) {
                key(player) {
                    AndroidView(
                        factory = { context ->
                            TextureView(context).also {
                                it.isOpaque = false
                                player.setVideoTextureView(it)
                            }
                        },
                        update = { view ->
                            view.keepScreenOn = playing
                            view.setLayerPaint(
                                if (clip.look.isPlain) null else Paint().apply { colorFilter = ColorMatrixColorFilter(lookMatrix(clip.look)) },
                            )
                        },
                        onRelease = { player.clearVideoTextureView(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/** The frame of an animated picture at [timeMs] into its clip, put together away from the screen's thread. */
@Composable
private fun movingFrame(animation: MovingPicture, timeMs: Long): Bitmap? {
    val time by rememberUpdatedState(timeMs)
    val frame by produceState<Bitmap?>(null, animation) {
        snapshotFlow { animation.indexAt(time) }.conflate().collect {
            value = withContext(Dispatchers.Default) { animation.frameAt(time) }
        }
    }
    return frame
}

/** The frame of a green screen video, read here as the export reads it, so the color is really taken out. */
@Composable
private fun videoFrame(clip: Clip, timeMs: Long, frameW: Float, frameH: Float): Bitmap? {
    val latest by rememberUpdatedState(clip)
    val time by rememberUpdatedState(timeMs)
    val across by rememberUpdatedState(frameW)
    val down by rememberUpdatedState(frameH)
    val frame by produceState<Bitmap?>(null, clip.path, clip.keys, clip.keyStrength) {
        withContext(Dispatchers.IO) {
            val reader = runCatching { FrameReader(clip.path, clip.keys, clip.keyStrength) }.getOrNull() ?: return@withContext
            try {
                snapshotFlow {
                    val c = latest
                    val place = placed(c, reader.width.toFloat(), reader.height.toFloat(), across, down)
                    // A smaller picture than the export's, to keep up while playing.
                    val width = even((place.width / (c.crop.right - c.crop.left)).roundToInt().coerceIn(2, 540))
                    Triple(c.sourceAt(time), width, c.isKeyedAt(time))
                }.conflate().collect { (sourceMs, width, keyed) ->
                    runCatching { reader.frameAt(sourceMs * 1000, width, keyed) }.getOrNull()?.let { value = it }
                }
            } finally {
                reader.close()
            }
        }
    }
    return frame
}
