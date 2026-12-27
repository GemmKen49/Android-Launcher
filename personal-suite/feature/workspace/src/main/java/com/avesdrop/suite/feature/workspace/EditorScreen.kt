package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.PointF
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.media.NamePromptDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.painterResource
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A downscaled upright copy for display, plus the full pixel size of the image. */
private class CropPreview(val source: Bitmap, val fullWidth: Int, val fullHeight: Int)

private fun decodePreview(path: String, maxSide: Int): CropPreview? =
    try {
        var fullWidth = 0
        var fullHeight = 0
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            fullWidth = info.size.width
            fullHeight = info.size.height
            val longest = max(fullWidth, fullHeight)
            if (longest > maxSide) {
                val factor = maxSide.toFloat() / longest
                decoder.setTargetSize(
                    (fullWidth * factor).roundToInt().coerceAtLeast(1),
                    (fullHeight * factor).roundToInt().coerceAtLeast(1),
                )
            }
        }
        CropPreview(bitmap, fullWidth, fullHeight)
    } catch (e: Exception) {
        null
    }

/** Which part of the crop frame a drag grabbed. */
private enum class Handle(
    val left: Boolean = false,
    val right: Boolean = false,
    val top: Boolean = false,
    val bottom: Boolean = false,
) {
    None, Move,
    TopLeft(left = true, top = true), Top(top = true), TopRight(right = true, top = true),
    Left(left = true), Right(right = true),
    BottomLeft(left = true, bottom = true), Bottom(bottom = true), BottomRight(right = true, bottom = true),
}

private fun clamp(value: Float, low: Float, high: Float): Float = max(low, min(value, high))

/**
 * The crop frame. It is kept as fractions of the image; the image is shown centered and fitted in a view of
 * [viewW] x [viewH], so view pixels and image pixels differ by one uniform scale and ratios carry over unchanged.
 * Gesture lambdas read this object (not captured copies), so they always see the latest values.
 */
private class CropState(width: Int, height: Int) {
    /** Size of the image as shown (after rotation), in image pixels. */
    var imgW by mutableIntStateOf(width)
    var imgH by mutableIntStateOf(height)
    var viewW by mutableFloatStateOf(0f)
    var viewH by mutableFloatStateOf(0f)
    var l by mutableFloatStateOf(0f)
    var t by mutableFloatStateOf(0f)
    var r by mutableFloatStateOf(1f)
    var b by mutableFloatStateOf(1f)

    /** Locked width / height, or null for a free frame. */
    var aspect by mutableStateOf<Float?>(null)
    var minSide = 0f

    /** View zoom (1 = whole image fitted) and the offset of the image center from the view center. */
    var zoom by mutableFloatStateOf(1f)
    var panX by mutableFloatStateOf(0f)
    var panY by mutableFloatStateOf(0f)

    private val fitScale: Float
        get() = if (viewW <= 0f || viewH <= 0f) 0f else min(viewW / imgW, viewH / imgH)

    /** Where the image sits in the view, including zoom and pan. */
    val bounds: Rect
        get() {
            val s = fitScale * zoom
            val w = imgW * s
            val h = imgH * s
            val x = (viewW - w) / 2f + panX
            val y = (viewH - h) / 2f + panY
            return Rect(x, y, x + w, y + h)
        }

    /** Starts over on an image of the given shown size: full frame, free shape, no zoom. */
    fun reset(width: Int, height: Int) {
        imgW = width
        imgH = height
        l = 0f
        t = 0f
        r = 1f
        b = 1f
        aspect = null
        zoom = 1f
        panX = 0f
        panY = 0f
    }

    private fun clampPan() {
        val s = fitScale * zoom
        val maxX = max(0f, (imgW * s - viewW) / 2f)
        val maxY = max(0f, (imgH * s - viewH) / 2f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }

    fun panBy(delta: Offset) {
        panX += delta.x
        panY += delta.y
        clampPan()
    }

    /** Pinch: zoom by [change] around [centroid] and move by [pan]. The frame stays on the same part of the image. */
    fun zoomBy(change: Float, pan: Offset, centroid: Offset) {
        val old = zoom
        val next = (old * change).coerceIn(1f, 8f)
        val ratio = next / old
        val cx = viewW / 2f
        val cy = viewH / 2f
        panX = centroid.x + (cx + panX - centroid.x) * ratio + pan.x - cx
        panY = centroid.y + (cy + panY - centroid.y) * ratio + pan.y - cy
        zoom = next
        clampPan()
    }

    /** The crop frame in view pixels. */
    val frame: Rect
        get() {
            val bnd = bounds
            return Rect(
                bnd.left + l * bnd.width, bnd.top + t * bnd.height,
                bnd.left + r * bnd.width, bnd.top + b * bnd.height,
            )
        }

    private fun setFrame(rect: Rect) {
        val bnd = bounds
        if (bnd.width <= 0f || bnd.height <= 0f) return
        l = ((rect.left - bnd.left) / bnd.width).coerceIn(0f, 1f)
        t = ((rect.top - bnd.top) / bnd.height).coerceIn(0f, 1f)
        r = ((rect.right - bnd.left) / bnd.width).coerceIn(0f, 1f)
        b = ((rect.bottom - bnd.top) / bnd.height).coerceIn(0f, 1f)
    }

    fun fractions() = CropFractions(l, t, r, b)

    fun outputWidth() = ((r - l) * imgW).roundToInt().coerceAtLeast(1)
    fun outputHeight() = ((b - t) * imgH).roundToInt().coerceAtLeast(1)

    fun hit(point: Offset, slop: Float): Handle {
        val f = frame
        val nearLeft = abs(point.x - f.left) <= slop
        val nearRight = abs(point.x - f.right) <= slop
        val nearTop = abs(point.y - f.top) <= slop
        val nearBottom = abs(point.y - f.bottom) <= slop
        val withinX = point.x in (f.left - slop)..(f.right + slop)
        val withinY = point.y in (f.top - slop)..(f.bottom + slop)
        return when {
            nearLeft && nearTop -> Handle.TopLeft
            nearRight && nearTop -> Handle.TopRight
            nearLeft && nearBottom -> Handle.BottomLeft
            nearRight && nearBottom -> Handle.BottomRight
            nearTop && withinX -> Handle.Top
            nearBottom && withinX -> Handle.Bottom
            nearLeft && withinY -> Handle.Left
            nearRight && withinY -> Handle.Right
            f.contains(point) -> Handle.Move
            else -> Handle.None
        }
    }

    fun drag(handle: Handle, delta: Offset) {
        val bnd = bounds
        val f = frame
        if (handle == Handle.None) return
        if (handle == Handle.Move) {
            val x = clamp(f.left + delta.x, bnd.left, bnd.right - f.width)
            val y = clamp(f.top + delta.y, bnd.top, bnd.bottom - f.height)
            setFrame(Rect(x, y, x + f.width, y + f.height))
            return
        }

        var left = f.left
        var right = f.right
        var top = f.top
        var bottom = f.bottom
        if (handle.left) left = clamp(left + delta.x, bnd.left, right - minSide)
        if (handle.right) right = clamp(right + delta.x, left + minSide, bnd.right)
        if (handle.top) top = clamp(top + delta.y, bnd.top, bottom - minSide)
        if (handle.bottom) bottom = clamp(bottom + delta.y, top + minSide, bnd.bottom)

        val ratio = aspect
        if (ratio != null) {
            var w = right - left
            var h = bottom - top
            val corner = (handle.left || handle.right) && (handle.top || handle.bottom)
            val centerX = (f.left + f.right) / 2f
            val centerY = (f.top + f.bottom) / 2f
            when {
                // Corner: the opposite corner stays put and the frame shrinks to the locked shape.
                corner -> {
                    if (w > h * ratio) w = h * ratio else h = w / ratio
                }
                // Side edge: the width leads, the height follows around the old center.
                handle.left || handle.right -> {
                    h = w / ratio
                    val maxH = 2f * min(centerY - bnd.top, bnd.bottom - centerY)
                    if (h > maxH) {
                        h = maxH
                        w = h * ratio
                    }
                }
                // Top or bottom edge: the height leads.
                else -> {
                    w = h * ratio
                    val maxW = 2f * min(centerX - bnd.left, bnd.right - centerX)
                    if (w > maxW) {
                        w = maxW
                        h = w / ratio
                    }
                }
            }
            if (handle.left) left = right - w else if (handle.right) right = left + w
            if (handle.top) top = bottom - h else if (handle.bottom) bottom = top + h
            if (!(handle.top || handle.bottom)) {
                top = centerY - h / 2f
                bottom = centerY + h / 2f
            }
            if (!(handle.left || handle.right)) {
                left = centerX - w / 2f
                right = centerX + w / 2f
            }
        }
        setFrame(Rect(left, top, right, bottom))
    }

    /** Locks the shape (null = free) and fits the largest frame of that shape inside the current one. */
    fun applyAspect(value: Float?) {
        aspect = value
        val ratio = value ?: return
        val f = frame
        if (f.width <= 0f || f.height <= 0f) return
        var w = f.width
        var h = w / ratio
        if (h > f.height) {
            h = f.height
            w = h * ratio
        }
        setFrame(Rect(f.center.x - w / 2f, f.center.y - h / 2f, f.center.x + w / 2f, f.center.y + h / 2f))
    }
}

private class AspectPreset(val label: String, val ratio: Float?, val original: Boolean = false)

private val PRESETS = listOf(
    AspectPreset("Free", null),
    AspectPreset("Original", null, original = true),
    AspectPreset("1:1", 1f),
    AspectPreset("4:3", 4f / 3f),
    AspectPreset("3:4", 3f / 4f),
    AspectPreset("3:2", 3f / 2f),
    AspectPreset("2:3", 2f / 3f),
    AspectPreset("16:9", 16f / 9f),
    AspectPreset("9:16", 9f / 16f),
)


internal enum class EditTool(val label: String) {
    Crop("Crop"),
    Adjust("Adjust"),
    Draw("Draw"),
    Words("Text"),
}

private val PALETTE = listOf(0xFFFF3B30, 0xFFFFCC00, 0xFF34C759, 0xFF0A84FF, 0xFFFFFFFF, 0xFF000000).map { it.toInt() }

/**
 * The Editor for one photo. Everything you do lives in [recipe] (settings, not pixels), which the caller keeps, so
 * the edit survives switching away. Save asks for a copy or an overwrite; Discard throws the edit away.
 */
@Composable
internal fun EditorScreen(
    path: String,
    recipe: EditRecipe,
    onRecipe: (EditRecipe) -> Unit,
    onSaved: (CropOutput) -> Unit,
    onDiscard: () -> Unit,
    onClose: () -> Unit,
    onLibraryChanged: () -> Unit,
    onBusy: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var loadFailed by remember(path) { mutableStateOf(false) }
    val preview by produceState<CropPreview?>(null, path) {
        value = withContext(Dispatchers.IO) { decodePreview(path, 3072) }
        if (value == null) loadFailed = true
    }
    Box(modifier.fillMaxSize()) {
        val loaded = preview
        when {
            loaded != null -> EditorBody(path, loaded, recipe, onRecipe, onSaved, onDiscard, onClose, onLibraryChanged, onBusy)
            loadFailed -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This photo can't be opened for editing.")
                TextButton(onClick = onDiscard) { Text("Close") }
            }
            else -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun EditorBody(
    path: String,
    preview: CropPreview,
    recipe: EditRecipe,
    onRecipe: (EditRecipe) -> Unit,
    onSaved: (CropOutput) -> Unit,
    onDiscard: () -> Unit,
    onClose: () -> Unit,
    onLibraryChanged: () -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Gesture code outlives recompositions, so it reads the recipe and callback through State.
    val latest by rememberUpdatedState(recipe)
    val latestOnRecipe by rememberUpdatedState(onRecipe)

    val state = remember(preview) {
        val odd = recipe.turns % 2 != 0
        CropState(if (odd) preview.fullHeight else preview.fullWidth, if (odd) preview.fullWidth else preview.fullHeight).also {
            it.l = recipe.crop.left
            it.t = recipe.crop.top
            it.r = recipe.crop.right
            it.b = recipe.crop.bottom
        }
    }
    // The crop frame is edited in `state`; this mirrors it into the recipe so it is saved with everything else.
    LaunchedEffect(state) {
        snapshotFlow { state.fractions() }.collect { fractions ->
            if (fractions != latest.crop) latestOnRecipe(latest.copy(crop = fractions))
        }
    }

    var tool by rememberSaveable { mutableStateOf(EditTool.Crop) }
    var selectedPreset by remember { mutableStateOf("Free") }
    var brushColor by remember { mutableIntStateOf(PALETTE[0]) }
    var brushSize by remember { mutableFloatStateOf(0.012f) }
    var textSize by remember { mutableFloatStateOf(0.06f) }
    var selectedText by remember { mutableIntStateOf(-1) }
    var currentStroke by remember { mutableStateOf<List<Pair<Float, Float>>>(emptyList()) }
    var askText by remember { mutableStateOf(false) }
    var askHowToSave by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val savingNow by rememberUpdatedState(saving)
    DisposableEffect(saving) {
        onBusy(saving)
        onDispose { onBusy(false) } // also when the editor closes itself right after saving
    }
    val white = ButtonDefaults.textButtonColors(contentColor = Color.White)

    val shown = remember(preview, recipe.turns, recipe.flip) { orient(preview.source, recipe.turns, recipe.flip).asImageBitmap() }
    val colorFilter = remember(recipe.look) { colorFilterFor(recipe.look) }

    fun applyOrientation(newTurns: Int, newFlip: Boolean) {
        val turns = ((newTurns % 4) + 4) % 4
        val odd = turns % 2 != 0
        state.reset(if (odd) preview.fullHeight else preview.fullWidth, if (odd) preview.fullWidth else preview.fullHeight)
        selectedPreset = "Free"
        latestOnRecipe(latest.copy(turns = turns, flip = newFlip, crop = CropFractions(0f, 0f, 1f, 1f)))
    }

    /** A point of the view as a point of the upright photo. */
    fun pointInSource(point: Offset): Pair<Float, Float> {
        val b = state.bounds
        val u = if (b.width > 0f) ((point.x - b.left) / b.width).coerceIn(0f, 1f) else 0f
        val v = if (b.height > 0f) ((point.y - b.top) / b.height).coerceIn(0f, 1f) else 0f
        return mapToSource(u, v, latest.turns, latest.flip)
    }

    fun noteAt(point: Offset, radius: Float): Int {
        val b = state.bounds
        var best = -1
        var bestDistance = radius
        latest.texts.forEachIndexed { index, note ->
            val (u, v) = mapToDisplay(note.x, note.y, latest.turns, latest.flip)
            val dx = b.left + u * b.width - point.x
            val dy = b.top + v * b.height - point.y
            val distance = sqrt(dx * dx + dy * dy)
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }

    fun moveNote(index: Int, delta: Offset) {
        val b = state.bounds
        if (b.width <= 0f || b.height <= 0f || index !in latest.texts.indices) return
        val note = latest.texts[index]
        val (u, v) = mapToDisplay(note.x, note.y, latest.turns, latest.flip)
        val (nx, ny) = mapToSource(
            (u + delta.x / b.width).coerceIn(0f, 1f),
            (v + delta.y / b.height).coerceIn(0f, 1f),
            latest.turns,
            latest.flip,
        )
        latestOnRecipe(latest.copy(texts = latest.texts.mapIndexed { i, n -> if (i == index) n.copy(x = nx, y = ny) else n }))
    }

    fun updateSelectedNote(change: (TextNote) -> TextNote) {
        val index = selectedText
        if (index in latest.texts.indices) {
            latestOnRecipe(latest.copy(texts = latest.texts.mapIndexed { i, n -> if (i == index) change(n) else n }))
        }
    }

    fun commitStroke() {
        val points = currentStroke
        currentStroke = emptyList()
        if (points.isNotEmpty()) {
            latestOnRecipe(latest.copy(strokes = latest.strokes + InkStroke(brushColor, brushSize, points)))
        }
    }

    fun save(overwrite: Boolean, name: String, extension: String) {
        askHowToSave = false
        saving = true
        val snapshot = latest
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                saveEdit(context, path, snapshot, preview.fullWidth, preview.fullHeight, overwrite, name, extension, onLibraryChanged)
            }
            saving = false
            result
                .onSuccess { onSaved(it) }
                .onFailure { Toast.makeText(context, "Couldn't save: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, enabled = !saving) {
                Icon(painterResource(com.avesdrop.suite.core.R.drawable.ic_s_close), contentDescription = "Close")
            }
            TextButton(onClick = { confirmDiscard = true }, enabled = !saving) { Text("Discard") }
            Text(
                text = File(path).name,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleSmall,
            )
            TextButton(onClick = { askHowToSave = true }, enabled = !saving) { Text("Save") }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black)
                .clipToBounds()
                .onSizeChanged {
                    state.viewW = it.width.toFloat()
                    state.viewH = it.height.toFloat()
                }
                .pointerInput(state, tool) {
                    when (tool) {
                        EditTool.Crop -> {
                            var handle = Handle.None
                            detectDragGestures(
                                onDragStart = { start ->
                                    state.minSide = 56.dp.toPx()
                                    handle = state.hit(start, 28.dp.toPx())
                                },
                                onDragEnd = { handle = Handle.None },
                                onDragCancel = { handle = Handle.None },
                                onDrag = { change, amount ->
                                    if (!savingNow) {
                                        change.consume()
                                        // A drag that starts away from the frame moves the zoomed picture.
                                        if (handle == Handle.None) state.panBy(amount) else state.drag(handle, amount)
                                    }
                                },
                            )
                        }
                        EditTool.Draw -> detectDragGestures(
                            onDragStart = { start -> currentStroke = listOf(pointInSource(start)) },
                            onDrag = { change, _ ->
                                change.consume()
                                currentStroke = currentStroke + pointInSource(change.position)
                            },
                            onDragEnd = { commitStroke() },
                            onDragCancel = { currentStroke = emptyList() }, // a second finger landed: that was a zoom
                        )
                        EditTool.Words -> detectDragGestures(
                            onDragStart = { start -> selectedText = noteAt(start, 48.dp.toPx()) },
                            onDrag = { change, amount ->
                                change.consume()
                                if (selectedText >= 0) moveNote(selectedText, amount) else state.panBy(amount)
                            },
                        )
                        EditTool.Adjust -> detectDragGestures(
                            onDrag = { change, amount ->
                                change.consume()
                                state.panBy(amount)
                            },
                        )
                    }
                }
                .pointerInput(state, tool) {
                    detectTapGestures { offset ->
                        if (tool == EditTool.Words) selectedText = noteAt(offset, 48.dp.toPx())
                    }
                }
                // Two fingers zoom and move the picture in every tool. This is the inner handler, so it sees (and
                // consumes) the touches first and a one-finger gesture above gives up once a second finger lands.
                .pointerInput(state) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) {
                                state.zoomBy(event.calculateZoom(), event.calculatePan(), event.calculateCentroid(useCurrent = true))
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                },
        ) {
            Image(
                bitmap = shown,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                colorFilter = colorFilter,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = state.zoom
                    scaleY = state.zoom
                    translationX = state.panX
                    translationY = state.panY
                },
            )
            Canvas(Modifier.fillMaxSize()) {
                val bnd = state.bounds
                val withInk = if (currentStroke.isEmpty()) {
                    recipe
                } else {
                    recipe.copy(strokes = recipe.strokes + InkStroke(brushColor, brushSize, currentStroke))
                }
                drawIntoCanvas { canvas ->
                    drawAnnotations(
                        canvas.nativeCanvas,
                        withInk,
                        { u, v -> PointF(bnd.left + u * bnd.width, bnd.top + v * bnd.height) },
                        min(bnd.width, bnd.height),
                    )
                }
                if (tool == EditTool.Words && selectedText in recipe.texts.indices) {
                    val note = recipe.texts[selectedText]
                    val (u, v) = mapToDisplay(note.x, note.y, recipe.turns, recipe.flip)
                    drawCircle(
                        Color.White,
                        radius = 18.dp.toPx(),
                        center = Offset(bnd.left + u * bnd.width, bnd.top + v * bnd.height),
                        style = Stroke(2.dp.toPx()),
                    )
                }
                if (tool == EditTool.Crop) {
                    val f = state.frame
                    val dim = Color.Black.copy(alpha = 0.6f)
                    drawRect(dim, Offset(bnd.left, bnd.top), Size(bnd.width, (f.top - bnd.top).coerceAtLeast(0f)))
                    drawRect(dim, Offset(bnd.left, f.bottom), Size(bnd.width, (bnd.bottom - f.bottom).coerceAtLeast(0f)))
                    drawRect(dim, Offset(bnd.left, f.top), Size((f.left - bnd.left).coerceAtLeast(0f), f.height))
                    drawRect(dim, Offset(f.right, f.top), Size((bnd.right - f.right).coerceAtLeast(0f), f.height))
                    val thin = 1.dp.toPx()
                    val guide = Color.White.copy(alpha = 0.4f)
                    for (i in 1..2) {
                        val x = f.left + f.width * i / 3f
                        val y = f.top + f.height * i / 3f
                        drawLine(guide, Offset(x, f.top), Offset(x, f.bottom), thin)
                        drawLine(guide, Offset(f.left, y), Offset(f.right, y), thin)
                    }
                    drawRect(Color.White, f.topLeft, f.size, style = Stroke(1.5.dp.toPx()))
                    val len = 22.dp.toPx()
                    val thick = 3.dp.toPx()
                    fun bracket(corner: Offset, dx: Float, dy: Float) {
                        drawLine(Color.White, corner, Offset(corner.x + dx * len, corner.y), thick)
                        drawLine(Color.White, corner, Offset(corner.x, corner.y + dy * len), thick)
                    }
                    bracket(Offset(f.left, f.top), 1f, 1f)
                    bracket(Offset(f.right, f.top), -1f, 1f)
                    bracket(Offset(f.left, f.bottom), 1f, -1f)
                    bracket(Offset(f.right, f.bottom), -1f, -1f)
                }
            }
        }

        // ---- the options of the chosen tool ----
        when (tool) {
            EditTool.Crop -> {
                Text(
                    "${state.outputWidth()} × ${state.outputHeight()} px",
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    // On a mirrored picture a clockwise turn is a step back in the stored count (a mirror reverses turning).
                    TextButton(onClick = { applyOrientation(if (recipe.flip) recipe.turns + 1 else recipe.turns - 1, recipe.flip) }) { Text("Rotate left") }
                    TextButton(onClick = { applyOrientation(if (recipe.flip) recipe.turns - 1 else recipe.turns + 1, recipe.flip) }) { Text("Rotate right") }
                    TextButton(onClick = { applyOrientation(recipe.turns, !recipe.flip) }) { Text("Flip") }
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PRESETS.forEach { preset ->
                        FilterChip(
                            selected = selectedPreset == preset.label,
                            onClick = {
                                selectedPreset = preset.label
                                state.applyAspect(if (preset.original) state.imgW.toFloat() / state.imgH else preset.ratio)
                            },
                            label = { Text(preset.label) },
                        )
                    }
                }
            }
            EditTool.Adjust -> Column(Modifier.padding(horizontal = 16.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Filter.entries.forEach { filter ->
                        FilterChip(
                            selected = recipe.filter == filter.id,
                            onClick = { latestOnRecipe(latest.copy(filter = filter.id)) },
                            label = { Text(filter.label) },
                        )
                    }
                }
                LabeledSlider("Brightness", recipe.brightness, -1f..1f) { latestOnRecipe(latest.copy(brightness = it)) }
                LabeledSlider("Contrast", recipe.contrast, 0.5f..1.5f) { latestOnRecipe(latest.copy(contrast = it)) }
                LabeledSlider("Saturation", recipe.saturation, 0f..2f) { latestOnRecipe(latest.copy(saturation = it)) }
                TextButton(
                    onClick = { latestOnRecipe(latest.copy(brightness = 0f, contrast = 1f, saturation = 1f, filter = "")) },
                    enabled = recipe.hasAdjustments,
                ) { Text("Reset colors") }
            }
            EditTool.Draw -> Column {
                ColorRow(brushColor) { brushColor = it }
                Column(Modifier.padding(horizontal = 16.dp)) {
                    NumberField("Brush", brushSize * 1000, 3f..40f, { brushSize = it / 1000 })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(
                        onClick = { latestOnRecipe(latest.copy(strokes = latest.strokes.dropLast(1))) },
                        enabled = recipe.strokes.isNotEmpty(),
                    ) { Text("Undo") }
                    TextButton(
                        onClick = { latestOnRecipe(latest.copy(strokes = emptyList())) },
                        enabled = recipe.strokes.isNotEmpty(),
                    ) { Text("Clear drawing") }
                }
            }
            EditTool.Words -> Column {
                val selected = recipe.texts.getOrNull(selectedText)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(onClick = { askText = true }) { Text("Add text") }
                    TextButton(
                        onClick = {
                            val index = selectedText
                            if (index in latest.texts.indices) {
                                latestOnRecipe(latest.copy(texts = latest.texts.filterIndexed { i, _ -> i != index }))
                            }
                            selectedText = -1
                        },
                        enabled = selected != null,
                    ) { Text("Delete") }
                }
                Text(
                    text = if (selected != null) "Drag the text to move it" else "Tap a text to select it, or add a new one",
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ColorRow(selected?.color ?: brushColor) { picked ->
                    brushColor = picked
                    updateSelectedNote { it.copy(color = picked) }
                }
                Column(Modifier.padding(horizontal = 16.dp)) {
                    NumberField("Size", (selected?.size ?: textSize) * 100, 2f..20f, { percent ->
                        val value = percent / 100
                        textSize = value
                        updateSelectedNote { it.copy(size = value) }
                    }, unit = "%")
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            EditTool.entries.forEach { entry ->
                FilterChip(selected = tool == entry, onClick = { tool = entry }, label = { Text(entry.label) })
            }
        }
    }

    if (askText) {
        NamePromptDialog(
            title = "Add text",
            initial = "",
            confirmLabel = "Add",
            onConfirm = { text ->
                askText = false
                val b = state.bounds
                // The middle of what is on screen, kept inside the photo.
                val centerX = ((state.viewW / 2f - b.left) / b.width.coerceAtLeast(1f)).coerceIn(0.1f, 0.9f)
                val centerY = ((state.viewH / 2f - b.top) / b.height.coerceAtLeast(1f)).coerceIn(0.1f, 0.9f)
                val (sx, sy) = mapToSource(centerX, centerY, latest.turns, latest.flip)
                latestOnRecipe(latest.copy(texts = latest.texts + TextNote(text.trim(), sx, sy, brushColor, textSize)))
                selectedText = latest.texts.size
            },
            onDismiss = { askText = false },
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard this edit?") },
            text = { Text("The photo itself isn't changed. This project and its edits are deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onDiscard()
                }) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
    if (askHowToSave) {
        // Starts on the photo's own type where that is one of the choices.
        var format by remember {
            val own = File(path).extension.lowercase().let { if (it == "jpeg") "jpg" else it }
            mutableIntStateOf(PHOTO_FORMATS.indexOfFirst { it.extension == own }.coerceAtLeast(0))
        }
        var name by remember { mutableStateOf("") }
        val extension = PHOTO_FORMATS[format].extension
        val overwritable = keepsType(path, extension)
        ExportDialog(
            title = "Save edit",
            info = "Saved next to the original." + if (overwritable) " Overwriting can't be undone." else "",
            name = name,
            onName = { name = it },
            formats = PHOTO_FORMATS,
            selected = format,
            onSelect = { format = it },
            onDismiss = { askHowToSave = false },
            confirmButton = {
                Row {
                    if (overwritable) {
                        TextButton(
                            onClick = { save(overwrite = true, name, extension) },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("Overwrite") }
                    }
                    TextButton(onClick = { save(overwrite = false, name, extension) }) { Text(if (overwritable) "Save copy" else "Save") }
                }
            },
            dismissButton = { TextButton(onClick = { askHowToSave = false }) { Text("Cancel") } },
        )
    }
    if (saving) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)).pointerInput(Unit) { detectTapGestures { } },
            contentAlignment = Alignment.Center,
        ) { CircularProgressIndicator() }
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(88.dp), style = MaterialTheme.typography.bodySmall)
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ColorRow(selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PALETTE.forEach { color ->
            val isSelected = color == selected
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color(color))
                    .border(if (isSelected) 3.dp else 1.dp, if (isSelected) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                    .clickable { onPick(color) },
            )
        }
    }
}
