package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.FullScreenDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/** Paints strokes, given as fractions of a [width] x [height] area, onto [canvas]. */
private fun paintStrokes(canvas: Canvas, strokes: List<InkStroke>, width: Float, height: Float, paint: Paint) {
    for (stroke in strokes) {
        val points = stroke.points.map { (x, y) -> PointF(x * width, y * height) }
        drawStroke(canvas, stroke, points, (stroke.width * width).coerceAtLeast(1f), paint)
    }
}

/** The picture of the strokes cut to [box], or null when the eraser left nothing of them. */
private fun drawingPicture(strokes: List<InkStroke>, box: DrawingBox, frame: FrameSize): Bitmap? {
    val width = (box.width * frame.width).roundToInt().coerceIn(1, 4096)
    val height = (box.height * frame.height).roundToInt().coerceIn(1, 4096)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    paintStrokes(Canvas(bitmap), strokes.intoBox(box), width.toFloat(), height.toFloat(), linePaint())
    val row = IntArray(width)
    for (y in 0 until height) {
        bitmap.getPixels(row, 0, width, 0, y, width, 1)
        if (row.any { it ushr 24 != 0 }) return bitmap
    }
    return null
}

/**
 * Painting on the video, over what [others] show at [timeMs]. [clip] is the drawing: a new one without strokes, or one
 * to paint on further. [onDone] gets the finished clip, or null when nothing of the drawing is left.
 */
@Composable
internal fun DrawingDialog(
    clip: Clip,
    others: List<Clip>,
    ratio: String,
    resolution: Int,
    canvas: FrameSize?,
    timeMs: Long,
    newFile: () -> File,
    onDismiss: () -> Unit,
    onDone: (Clip?) -> Unit,
) {
    // The size of the frame, what is behind the drawing, and the strokes already there as the frame sees them.
    class Ready(val frame: FrameSize, val behind: Bitmap?, val strokes: List<InkStroke>)

    val ready by produceState<Ready?>(null, clip.id) {
        value = withContext(Dispatchers.IO) {
            val frame = outputSize(others + clip, ratio, resolution, canvas) ?: return@withContext null
            val behind = runCatching { renderStill(others, frame, timeMs) }.getOrNull()
            val strokes = if (clip.ink.isEmpty()) {
                emptyList()
            } else {
                val size = pictureSize(clip) ?: return@withContext null
                inFrame(clip, size.width.toFloat(), size.height.toFloat(), frame.width.toFloat(), frame.height.toFloat())
            }
            Ready(frame, behind, strokes)
        }
    }
    var strokes by remember { mutableStateOf<List<InkStroke>?>(null) } // null until something is changed
    var past by remember { mutableStateOf(emptyList<List<InkStroke>>()) }
    var future by remember { mutableStateOf(emptyList<List<InkStroke>>()) }
    var current by remember { mutableStateOf(emptyList<Pair<Float, Float>>()) }
    var erasing by remember { mutableStateOf(false) }
    var color by remember { mutableIntStateOf(0xFFE53935.toInt()) }
    var brushWidth by remember { mutableFloatStateOf(0.015f) } // of the frame's width, as is the eraser's
    var eraserWidth by remember { mutableFloatStateOf(0.05f) }
    val preview = remember { BrushPreview() }
    var finger by remember { mutableStateOf<Offset?>(null) }
    var opacity by remember { mutableFloatStateOf(1f) }
    var saving by remember { mutableStateOf(false) }
    var viewWidth by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val shown = strokes ?: ready?.strokes.orEmpty()
    val latest by rememberUpdatedState(shown)

    fun inkColor() = (color and 0xFFFFFF) or ((opacity * 255).roundToInt().coerceIn(0, 255) shl 24)

    fun stroke(points: List<Pair<Float, Float>>) =
        InkStroke(inkColor(), if (erasing) eraserWidth else brushWidth, points, erasing)

    fun finish() {
        val now = ready ?: return
        val result = strokes
        // Looked at and left as it was: nothing to save.
        if (result == null) {
            onDismiss()
            return
        }
        saving = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val box = drawingBox(result, now.frame.width.toFloat(), now.frame.height.toFloat())
                    val picture = box?.let { drawingPicture(result, it, now.frame) }
                    if (box == null || picture == null) {
                        null
                    } else {
                        val file = newFile()
                        file.outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        clip.redrawn(file.path, result, box)
                    }
                }
            }
            saving = false
            // A failure keeps the screen open, so the drawing isn't lost.
            saved.onSuccess { onDone(it) }
                .onFailure { Toast.makeText(context, "Couldn't save the drawing: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    FullScreenDialog(
        title = "Draw",
        onDismiss = onDismiss,
        actions = {
            IconButton(
                onClick = {
                    future = future + listOf(shown)
                    strokes = past.last()
                    past = past.dropLast(1)
                },
                enabled = past.isNotEmpty(),
            ) { Icon(painterResource(R.drawable.ic_ws_undo), contentDescription = "Undo") }
            IconButton(
                onClick = {
                    past = past + listOf(shown)
                    strokes = future.last()
                    future = future.dropLast(1)
                },
                enabled = future.isNotEmpty(),
            ) { Icon(painterResource(R.drawable.ic_ws_redo), contentDescription = "Redo") }
            TextButton(onClick = { finish() }, enabled = ready != null && !saving) { Text("Done") }
        },
    ) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black), contentAlignment = Alignment.Center) {
            val now = ready
            if (now == null) {
                CircularProgressIndicator()
            } else {
                Box(
                    Modifier.aspectRatio(now.frame.width.toFloat() / now.frame.height).clipToBounds().trackFinger { finger = it },
                ) {
                    now.behind?.let { Image(it.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize()) }
                    Canvas(
                        Modifier.fillMaxSize().pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                fun at(x: Float, y: Float) = Pair(x / size.width, y / size.height)
                                var points = listOf(at(down.position.x, down.position.y))
                                current = points
                                do {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    change.consume()
                                    points = points + at(change.position.x, change.position.y)
                                    current = points
                                } while (change.pressed)
                                past = (past + listOf(latest)).takeLast(50)
                                future = emptyList()
                                strokes = latest + stroke(points)
                                current = emptyList()
                            }
                        },
                    ) {
                        viewWidth = size.width
                        val all = if (current.isEmpty()) shown else shown + stroke(current)
                        drawIntoCanvas { canvas ->
                            val native = canvas.nativeCanvas
                            // On a sheet of its own, so that the eraser takes nothing from what is behind.
                            val saved = native.saveLayer(0f, 0f, size.width, size.height, null)
                            paintStrokes(native, all, size.width, size.height, linePaint())
                            native.restoreToCount(saved)
                        }
                    }
                    BrushOverlay(
                        preview, finger, (if (erasing) eraserWidth else brushWidth) * viewWidth,
                        if (erasing) null else Color(inkColor()),
                    )
                }
            }
        }
        Column(Modifier.fillMaxWidth().height(230.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !erasing, onClick = { erasing = false }, label = { Text("Brush") })
                FilterChip(selected = erasing, onClick = { erasing = true }, label = { Text("Eraser") })
            }
            if (erasing) {
                SliderField(
                    "Size", eraserWidth, 0.002f..0.2f, { eraserWidth = it; preview.changed() },
                    shownAs = 1000f, onHeld = { preview.held = it },
                )
            } else {
                SliderField(
                    "Size", brushWidth, 0.002f..0.12f, { brushWidth = it; preview.changed() },
                    shownAs = 1000f, onHeld = { preview.held = it },
                )
                ColorButton("Brush color", color) { color = it; preview.changed() }
                SliderField("Opacity", opacity, 0.05f..1f, { opacity = it; preview.changed() }, onHeld = { preview.held = it })
            }
        }
    }
}
