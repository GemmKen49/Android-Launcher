package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import com.avesdrop.suite.core.R as CoreR

/** The frame width text and pictures are drawn for in the preview, before being scaled to the screen. */
private const val REFERENCE_WIDTH = 1080

/** Video frames are drawn smaller, to keep up while playing. */
private const val VIDEO_REFERENCE_WIDTH = 540

/** A drawing of an overlay, the size setting it was made for, and the frame width it was made for. */
private class Drawing(val picture: Bitmap, val size: Float, val frameWidth: Int)

private enum class Grab { Move, Resize, Rotate }

/**
 * The overlays over the preview, which must have the shape of the finished picture. One finger moves an overlay, two
 * resize and turn it, and the selected one has a handle for each. [timeMs] is the playhead, for videos.
 */
@Composable
internal fun OverlayLayer(
    overlays: List<Overlay>,
    selectedId: Long?,
    timeMs: () -> Long,
    onSelect: (Long) -> Unit,
    onChange: (Overlay) -> Unit,
    modifier: Modifier = Modifier,
    pickId: Long? = null, // the overlay whose backdrop color is being tapped on
    onPick: (Int) -> Unit = {},
) {
    BoxWithConstraints(modifier.clipToBounds()) {
        val frameW = constraints.maxWidth.toFloat()
        val frameH = constraints.maxHeight.toFloat()
        // The overlay under the fingers, as it is being changed; it is only saved when they lift.
        var live by remember { mutableStateOf<Overlay?>(null) }
        // How large each one is drawn at its saved size.
        val sizes = remember { mutableStateMapOf<Long, Pair<Float, Float>>() }
        val all by rememberUpdatedState(overlays)
        val selected by rememberUpdatedState(selectedId)
        val select by rememberUpdatedState(onSelect)
        val change by rememberUpdatedState(onChange)
        val picking by rememberUpdatedState(pickId)
        val picked by rememberUpdatedState(onPick)
        val pictures = remember { mutableMapOf<Long, Bitmap>() }
        val density = LocalDensity.current
        val knob = with(density) { 14.dp.toPx() }

        fun halfSize(overlay: Overlay): Pair<Float, Float> {
            val drawn = sizes[overlay.id] ?: (0f to 0f)
            val saved = all.firstOrNull { it.id == overlay.id }?.size ?: overlay.size
            val factor = overlay.size / saved.coerceAtLeast(0.001f)
            return drawn.first * factor / 2 to drawn.second * factor / 2
        }

        /** Where a corner's handle sits: on the corner, but never outside the picture, so it can always be reached. */
        fun handle(overlay: Overlay, up: Boolean): Offset {
            val (halfW, halfH) = halfSize(overlay)
            val (x, y) = turned(halfW, if (up) -halfH else halfH, overlay.rotation)
            return Offset(
                (overlay.x * frameW + x).coerceIn(knob, maxOf(knob, frameW - knob)),
                (overlay.y * frameH + y).coerceIn(knob, maxOf(knob, frameH - knob)),
            )
        }

        Box(
            Modifier.matchParentSize().pointerInput(frameW, frameH) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val dropper = all.firstOrNull { it.id == picking }
                    if (dropper != null) {
                        down.consume()
                        // The tapped point in the picture's own directions, then as a place in its pixels.
                        val (x, y) = turned(
                            down.position.x - dropper.x * frameW, down.position.y - dropper.y * frameH, -dropper.rotation,
                        )
                        val (halfW, halfH) = halfSize(dropper)
                        val picture = pictures[dropper.id]
                        if (picture != null && halfW > 0f && halfH > 0f && abs(x) <= halfW && abs(y) <= halfH) {
                            picked(
                                picture.getPixel(
                                    ((x + halfW) / (2 * halfW) * (picture.width - 1)).roundToInt(),
                                    ((y + halfH) / (2 * halfH) * (picture.height - 1)).roundToInt(),
                                ),
                            )
                        }
                        return@awaitEachGesture
                    }
                    val reach = 24.dp.toPx()
                    val chosen = all.firstOrNull { it.id == selected }
                    var grab = Grab.Move
                    var target: Overlay? = null
                    if (chosen != null) {
                        val resize = handle(chosen, up = false)
                        val rotate = handle(chosen, up = true)
                        if ((down.position - resize).getDistance() < reach) {
                            grab = Grab.Resize
                            target = chosen
                        } else if ((down.position - rotate).getDistance() < reach) {
                            grab = Grab.Rotate
                            target = chosen
                        }
                    }
                    if (target == null) {
                        // The one on top that is under the finger; small ones are given room to be caught.
                        target = all.lastOrNull {
                            val (halfW, halfH) = halfSize(it)
                            insideTurned(
                                down.position.x - it.x * frameW, down.position.y - it.y * frameH,
                                maxOf(halfW, reach), maxOf(halfH, reach), it.rotation,
                            )
                        }
                    }
                    target?.let {
                        down.consume()
                        if (it.id != selected) select(it.id)
                    }
                    var subject = target ?: chosen ?: return@awaitEachGesture
                    val center = Offset(subject.x * frameW, subject.y * frameH)
                    val startDistance = hypot(down.position.x - center.x, down.position.y - center.y).coerceAtLeast(1f)
                    val startAngle = atan2(down.position.y - center.y, down.position.x - center.x)
                    val start = subject
                    var travelled = Offset.Zero
                    var pinched = false
                    var size = subject.size
                    var angle = subject.rotation
                    var x = subject.x
                    var y = subject.y
                    val range = if (subject.kind == OverlayKind.Text) TEXT_SIZES else IMAGE_SIZES
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        val main = event.changes.firstOrNull { it.id == down.id }
                        if (fingers >= 2) {
                            pinched = true
                            val pan = event.calculatePan()
                            size = (size * event.calculateZoom()).coerceIn(range.start, range.endInclusive)
                            angle += event.calculateRotation()
                            x = (x + pan.x / frameW).coerceIn(0f, 1f)
                            y = (y + pan.y / frameH).coerceIn(0f, 1f)
                            live = subject.copy(size = size, rotation = snappedAngle(angle), x = x, y = y)
                        } else if (!pinched && target != null && main != null && main.pressed) {
                            travelled = main.position - down.position
                            if (live != null || travelled.getDistance() > viewConfiguration.touchSlop) {
                                val from = main.position - center
                                live = when (grab) {
                                    Grab.Move -> start.copy(
                                        x = (start.x + travelled.x / frameW).coerceIn(0f, 1f),
                                        y = (start.y + travelled.y / frameH).coerceIn(0f, 1f),
                                    )
                                    Grab.Resize -> start.copy(
                                        size = (start.size * from.getDistance() / startDistance)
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

        overlays.forEach { overlay ->
            key(overlay.id) {
                val shown = live?.takeIf { it.id == overlay.id } ?: overlay
                // While its color is being picked, it is shown with nothing removed.
                val drawn = if (overlay.id == pickId) overlay.copy(keys = emptyList()) else overlay
                OverlayItem(drawn, shown, frameW, frameH, overlay.id == selectedId, timeMs) { size, picture ->
                    sizes[overlay.id] = size
                    pictures[overlay.id] = picture
                }
            }
        }

        val chosen = (live ?: overlays.firstOrNull { it.id == selectedId })?.takeIf { it.id == selectedId && sizes[it.id] != null }
        if (chosen != null) {
            Handle(handle(chosen, up = false), knob, R.drawable.ic_ws_resize)
            Handle(handle(chosen, up = true), knob, R.drawable.ic_ws_rotate)
        }
    }
}

@Composable
private fun Handle(at: Offset, radius: Float, icon: Int) {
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

/** [overlay] as saved, which is what gets drawn; [shown] is where and how large it is right now. */
@Composable
private fun OverlayItem(
    overlay: Overlay,
    shown: Overlay,
    frameW: Float,
    frameH: Float,
    selected: Boolean,
    timeMs: () -> Long,
    onDrawn: (Pair<Float, Float>, Bitmap) -> Unit,
) {
    val keyed by remember(overlay) { derivedStateOf { overlay.isKeyedAt(timeMs()) } }
    // Outside the green screen's own time the picture is shown as it is.
    val asNow = if (keyed || overlay.keys.isEmpty()) overlay else overlay.copy(keys = emptyList())
    val drawing = drawingOf(asNow, timeMs) ?: return
    val picture = drawing.picture
    val base = frameW / drawing.frameWidth * (overlay.size / drawing.size.coerceAtLeast(0.001f))
    SideEffect { onDrawn(picture.width * base to picture.height * base, picture) }
    val scale = frameW / drawing.frameWidth * (shown.size / drawing.size.coerceAtLeast(0.001f))
    val width = picture.width * scale
    val height = picture.height * scale
    val size = with(LocalDensity.current) { Modifier.requiredSize(width.toDp(), height.toDp()) }
    Box(
        Modifier
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .offset { IntOffset((shown.x * frameW - width / 2).roundToInt(), (shown.y * frameH - height / 2).roundToInt()) }
            .then(size)
            .graphicsLayer { rotationZ = shown.rotation }
            .then(if (selected) Modifier.border(1.dp, Color.White) else Modifier),
    ) {
        Image(picture.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun drawingOf(overlay: Overlay, timeMs: () -> Long): Drawing? {
    if (overlay.kind == OverlayKind.Video) return videoDrawing(overlay, timeMs)
    // Only what changes the drawing itself makes it be drawn again; moving and turning do not.
    val content = overlay.copy(id = 0L, atMs = 0L, durationMs = 0L, x = 0f, y = 0f, rotation = 0f, keyFromMs = 0L, keyToMs = 0L)
    val drawing by produceState<Drawing?>(null, content) {
        value = withContext(Dispatchers.IO) {
            renderOverlay(content, REFERENCE_WIDTH)?.let { Drawing(it, content.size, REFERENCE_WIDTH) }
        }
    }
    return drawing
}

/** The frame of a video overlay under the playhead, read in the background; frames are skipped if it can't keep up. */
@Composable
private fun videoDrawing(overlay: Overlay, timeMs: () -> Long): Drawing? {
    val latest by rememberUpdatedState(overlay)
    val time by rememberUpdatedState(timeMs)
    val drawing by produceState<Drawing?>(null, overlay.path, overlay.keys, overlay.keyStrength) {
        withContext(Dispatchers.IO) {
            val reader = runCatching { FrameReader(overlay.path, overlay.keys, overlay.keyStrength) }.getOrNull()
                ?: return@withContext
            try {
                snapshotFlow {
                    val o = latest
                    val into = (time() - o.atMs).coerceIn(0L, o.durationMs)
                    (o.startMs + into) to o.size
                }.conflate().collect { (sourceMs, size) ->
                    val width = even((size * VIDEO_REFERENCE_WIDTH).roundToInt())
                    runCatching { reader.frameAt(sourceMs * 1000, width) }.getOrNull()?.let {
                        value = Drawing(it, size, VIDEO_REFERENCE_WIDTH)
                    }
                }
            } finally {
                reader.close()
            }
        }
    }
    return drawing
}

/** The settings of one overlay, under the preview, which shows the changes as they are made. */
@Composable
internal fun OverlayPanel(
    overlay: Overlay,
    onChange: (Overlay) -> Unit,
    onCancel: () -> Unit,
    onApply: () -> Unit,
    picking: Boolean,
    onPicking: (Boolean) -> Unit,
) {
    val isText = overlay.kind == OverlayKind.Text
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Cancel") }
            Text(
                when (overlay.kind) {
                    OverlayKind.Text -> "Text"
                    OverlayKind.Image -> "Picture"
                    OverlayKind.Video -> "Video"
                },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onApply, enabled = !isText || overlay.text.isNotBlank()) {
                Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Apply")
            }
        }
        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            if (isText) {
                OutlinedTextField(
                    value = overlay.text,
                    onValueChange = { onChange(overlay.copy(text = it.take(500))) },
                    placeholder = { Text("Type here") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TEXT_COLORS.forEach { color ->
                        Box(
                            Modifier
                                .size(32.dp)
                                .background(Color(color), CircleShape)
                                .border(
                                    if (color == overlay.color) 3.dp else 1.dp,
                                    if (color == overlay.color) MaterialTheme.colorScheme.primary else Color.Gray,
                                    CircleShape,
                                )
                                .clickable { onChange(overlay.copy(color = color)) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextLook.entries.forEach { look ->
                        FilterChip(
                            selected = overlay.look == look,
                            onClick = { onChange(overlay.copy(look = look)) },
                            label = { Text(look.name) },
                        )
                    }
                }
            }
            val range = if (isText) TEXT_SIZES else IMAGE_SIZES
            NumberField(
                "Size", overlay.size * 100, range.start * 100..range.endInclusive * 100,
                { onChange(overlay.copy(size = it / 100)) }, unit = "%",
            )
            NumberField(
                "Rotation", (((overlay.rotation % 360) + 360) % 360).roundToInt() % 360f, 0f..359f,
                { onChange(overlay.copy(rotation = it)) }, unit = "°", wraps = true,
            )
            if (overlay.kind == OverlayKind.Video) {
                NumberField(
                    "Volume", overlay.volume * 100, 0f..200f,
                    { onChange(overlay.copy(volume = it / 100)) }, step = 5f, unit = "%",
                )
            }
            if (!isText) GreenScreen(overlay, onChange, picking, onPicking)
            Text(
                "Drag it on the picture to move it; pinch or use its handles to resize and turn it.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** The colors made see-through, how far from them counts, and during which part of the overlay. */
@Composable
private fun GreenScreen(overlay: Overlay, onChange: (Overlay) -> Unit, picking: Boolean, onPicking: (Boolean) -> Unit) {
    Text("Green screen", style = MaterialTheme.typography.labelMedium)
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(selected = picking, onClick = { onPicking(!picking) }, label = { Text("Pick from picture") })
        overlay.keys.forEach { color ->
            // Tap a color to stop removing it.
            Box(
                Modifier
                    .size(32.dp)
                    .background(Color(color), CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    .clickable(onClickLabel = "Remove this color") { onChange(overlay.copy(keys = overlay.keys - color)) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(CoreR.drawable.ic_s_close),
                    contentDescription = "Remove this color",
                    tint = if (Color(color).luminance() > 0.4f) Color.Black else Color.White,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
    if (picking) Text("Tap the color to remove on the picture.", style = MaterialTheme.typography.bodySmall)
    if (overlay.keys.isEmpty()) return
    NumberField(
        "Strength", overlay.keyStrength.toFloat(), 1f..100f,
        { onChange(overlay.copy(keyStrength = it.roundToInt())) },
    )
    val length = overlay.durationMs
    val from = overlay.keyFromMs.coerceIn(0L, length)
    val to = if (overlay.keyToMs <= 0) length else overlay.keyToMs.coerceAtMost(length)
    NumberField(
        "Starts", from / 1000f, 0f..length / 1000f,
        { onChange(overlay.copy(keyFromMs = (it * 1000).roundToInt().toLong().coerceIn(0L, maxOf(0L, to - 100)))) },
        step = 0.1f, decimals = 1, unit = "s",
    )
    NumberField(
        "Ends", to / 1000f, 0f..length / 1000f,
        {
            val end = (it * 1000).roundToInt().toLong().coerceAtLeast(from + 100)
            // At the very end it keeps following the overlay when that is made longer.
            onChange(overlay.copy(keyToMs = if (end >= length - 50) 0L else end))
        },
        step = 0.1f, decimals = 1, unit = "s",
    )
}
