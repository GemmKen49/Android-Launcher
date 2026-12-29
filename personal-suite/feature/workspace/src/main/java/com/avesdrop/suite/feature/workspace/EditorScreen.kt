package com.avesdrop.suite.feature.workspace

import androidx.activity.compose.BackHandler
import com.avesdrop.suite.core.design.edgeScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.mutableFloatStateOf
import android.graphics.Bitmap
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.widget.Toast
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.avesdrop.suite.core.R as CoreR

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

private val WHOLE = Region(0f, 0f, 1f, 1f)
private const val FIT = 0.92f // a little room around what is fitted, to take hold of its edges

/**
 * The view and the crop frame. The frame is kept as fractions of the image. The part of the image (or around it) that
 * [focus] names is fitted in a view of [viewW] x [viewH] and can be zoomed and moved from there; view pixels and image
 * pixels differ by one uniform scale, so ratios carry over unchanged.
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

    /** What is kept fitted in the middle of the view, in fractions of the image. */
    var focus: () -> Region = { WHOLE }

    private fun fitScale(region: Region): Float =
        if (viewW <= 0f || viewH <= 0f) 0f else FIT * min(viewW / (region.width * imgW), viewH / (region.height * imgH))

    /** Where the image sits in the view, including zoom and pan. */
    val bounds: Rect
        get() {
            val region = focus()
            val s = fitScale(region) * zoom
            val w = imgW * s
            val h = imgH * s
            val x = viewW / 2f + panX - (region.left + region.width / 2f) * w
            val y = viewH / 2f + panY - (region.top + region.height / 2f) * h
            return Rect(x, y, x + w, y + h)
        }

    /** Where a part of the image (in fractions) sits in the view. */
    fun onView(region: Region): Rect {
        val b = bounds
        return Rect(
            b.left + region.left * b.width, b.top + region.top * b.height,
            b.left + region.right * b.width, b.top + region.bottom * b.height,
        )
    }

    val moved: Boolean get() = zoom != 1f || panX != 0f || panY != 0f

    fun resetView() {
        zoom = 1f
        panX = 0f
        panY = 0f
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
        // Free to move, but never so far that all of it is out of sight.
        val region = focus()
        val s = fitScale(region) * zoom
        val maxX = (region.width * imgW * s + viewW) / 2f * 0.85f
        val maxY = (region.height * imgH * s + viewH) / 2f * 0.85f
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
        val next = (old * change).coerceIn(0.2f, 8f)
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


internal enum class EditTool(val label: String, val icon: Int) {
    Layers("Layers", R.drawable.ic_ws_layers),
    Crop("Crop", R.drawable.ic_ws_crop),
    Adjust("Adjust", R.drawable.ic_ws_adjust),
    Draw("Draw", R.drawable.ic_ws_brush),
    Erase("Eraser", R.drawable.ic_ws_eraser),
    Text("Text", R.drawable.ic_ws_text),
}

/** What Edit offers for the selected layer; null is the photo. */
private fun toolsFor(layer: Layer?): List<EditTool> = when {
    layer == null || layer.picture != null -> listOf(EditTool.Crop, EditTool.Adjust, EditTool.Draw, EditTool.Erase)
    layer.isDrawing -> listOf(EditTool.Draw, EditTool.Erase)
    else -> listOf(EditTool.Text, EditTool.Erase)
}

private val TEXT_SHARE = 0.02f..0.4f // a text's size as a part of the photo's shorter side
private val PICTURE_SHARE = 0.03f..6f // an image's width, likewise
private val PHOTO_SCALE = 0.05f..10f // the photo's size on a canvas

/** Where something that can be taken hold of sits in the view. */
private class ViewBox(val center: Offset, val half: Size, val rotation: Float)

private fun pictureKey(picture: Picture): String = "${picture.frame}:${picture.path}"

/**
 * The Editor for one photo. Everything you do lives in [recipe] (settings, not pixels), which the caller keeps, so
 * the edit survives switching away. Save asks for a copy or an overwrite.
 */
@Composable
internal fun EditorScreen(
    path: String,
    recipe: EditRecipe,
    onRecipe: (EditRecipe) -> Unit,
    onSaved: (CropOutput) -> Unit,
    onClose: () -> Unit,
    onLibraryChanged: () -> Unit,
    onBusy: (Boolean) -> Unit,
    newPictureFile: () -> File,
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
            loaded != null -> EditorBody(path, loaded, recipe, onRecipe, onSaved, onClose, onLibraryChanged, onBusy, newPictureFile)
            loadFailed -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This photo can't be opened for editing.")
                TextButton(onClick = onClose) { Text("Close") }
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
    onClose: () -> Unit,
    onLibraryChanged: () -> Unit,
    onBusy: (Boolean) -> Unit,
    newPictureFile: () -> File,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Gesture code outlives recompositions, so it reads the recipe and callback through State.
    val latest by rememberUpdatedState(recipe)
    val send by rememberUpdatedState(onRecipe)
    fun latestOnRecipe(next: EditRecipe) = send(next.keepingBackground(latest, preview.fullWidth, preview.fullHeight))

    fun shownWidth(turns: Int) = if (turns % 2 != 0) preview.fullHeight else preview.fullWidth
    fun shownHeight(turns: Int) = if (turns % 2 != 0) preview.fullWidth else preview.fullHeight

    val state = remember(preview) {
        CropState(shownWidth(recipe.turns), shownHeight(recipe.turns)).also {
            it.l = recipe.crop.left
            it.t = recipe.crop.top
            it.r = recipe.crop.right
            it.b = recipe.crop.bottom
        }
    }
    // The frame follows the recipe when undo or redo changes it; a drag of the frame is written back when it ends.
    LaunchedEffect(recipe.turns, recipe.flip, recipe.crop) {
        if (state.imgW != shownWidth(recipe.turns) || state.imgH != shownHeight(recipe.turns)) {
            state.reset(shownWidth(recipe.turns), shownHeight(recipe.turns))
        }
        if (state.fractions() != recipe.crop) {
            state.l = recipe.crop.left
            state.t = recipe.crop.top
            state.r = recipe.crop.right
            state.b = recipe.crop.bottom
        }
    }
    fun commitCrop() {
        if (state.fractions() != latest.crop) latestOnRecipe(latest.copy(crop = state.fractions()))
    }

    var tool by rememberSaveable { mutableStateOf(EditTool.Layers) }
    var selectedPreset by remember { mutableStateOf("Free") }
    var brushColor by remember { mutableIntStateOf(0xFFFF3B30.toInt()) }
    var brushOpacity by remember { mutableFloatStateOf(1f) }
    var brushSize by remember { mutableFloatStateOf(0.012f) }
    var eraseMode by remember { mutableStateOf(EraseMode.Layer) }
    var eraserSize by remember { mutableFloatStateOf(0.04f) }
    var selected by remember { mutableStateOf(PHOTO_LAYER) }
    var askBackground by remember { mutableStateOf(false) }
    var pickingBackground by remember { mutableStateOf(false) } // an image for it is being chosen
    var coloring by remember { mutableStateOf<Int?>(null) } // the color picker for it is open, starting at this color
    var currentStroke by remember { mutableStateOf<List<Pair<Float, Float>>>(emptyList()) }
    val brushPreview = remember { BrushPreview() }
    var finger by remember { mutableStateOf<Offset?>(null) }
    var adding by remember { mutableStateOf(false) } // the dialog for a new text
    var rewording by remember { mutableStateOf<Long?>(null) }
    var pickingFilter by remember { mutableStateOf(false) }
    var comparing by remember { mutableStateOf(false) }
    var gesturing by remember { mutableStateOf(false) }
    var askHowToSave by remember { mutableStateOf(false) }
    var addingPicture by remember { mutableStateOf(false) }
    var framing by remember { mutableStateOf<String?>(null) } // an animated image whose frame is being chosen
    var croppingPicture by remember { mutableStateOf<Long?>(null) }
    var askCanvas by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val savingNow by rememberUpdatedState(saving)
    DisposableEffect(saving) {
        onBusy(saving)
        onDispose { onBusy(false) } // also when the editor closes itself right after saving
    }

    // ---- undo and redo ----
    val history = remember(path) { History(recipe) }
    var steps by remember { mutableIntStateOf(0) } // the history isn't watched, so this says when it moved
    LaunchedEffect(recipe, gesturing) {
        if (!gesturing) {
            delay(350)
            history.record(recipe)
            steps++
        }
    }
    val canUndo = steps >= 0 && (history.canUndo || recipe != history.current)
    val canRedo = steps >= 0 && history.canRedo && recipe == history.current
    fun undo() {
        history.record(latest)
        send(history.undo())
        steps++
    }
    fun redo() {
        send(history.redo())
        steps++
    }

    val shown = remember(preview, recipe.turns, recipe.flip) { orient(preview.source, recipe.turns, recipe.flip) }

    // A layer that was deleted or undone away leaves the photo selected.
    if (selected != PHOTO_LAYER && recipe.layers.none { it.id == selected }) selected = PHOTO_LAYER
    val chosen = recipe.layers.firstOrNull { it.id == selected }
    // The tool in use, which has to be one the selected layer has. An image's crop is a screen of its own.
    val mode = when {
        tool == EditTool.Layers -> tool
        tool in toolsFor(chosen) && !(tool == EditTool.Crop && chosen != null) -> tool
        chosen?.picture != null -> EditTool.Adjust
        else -> toolsFor(chosen).first()
    }
    val cropping = mode == EditTool.Crop
    state.focus = {
        if (cropping) WHOLE else latest.canvasRegion(state.imgW.toFloat(), state.imgH.toFloat())
    }
    BackHandler(enabled = mode != EditTool.Layers && !saving) { tool = EditTool.Layers }

    val pictures = remember { mutableStateMapOf<String, Bitmap>() }
    val wanted = recipe.layers.mapNotNull { it.picture }
    LaunchedEffect(wanted.map { pictureKey(it) }.toSet()) {
        for (picture in wanted) {
            val name = pictureKey(picture)
            if (name in pictures) continue
            withContext(Dispatchers.IO) { decodePicture(picture, 2048) }?.let { pictures[name] = it }
        }
    }

    /** Turns or flips the picture; [crop] is the part that was kept, as it lies afterwards. */
    fun applyOrientation(newTurns: Int, newFlip: Boolean, crop: CropFractions) {
        val turns = ((newTurns % 4) + 4) % 4
        state.reset(shownWidth(turns), shownHeight(turns))
        state.l = crop.left
        state.t = crop.top
        state.r = crop.right
        state.b = crop.bottom
        selectedPreset = "Free"
        latestOnRecipe(latest.copy(turns = turns, flip = newFlip, crop = crop))
    }

    /** A point of the view as a point of the shown picture, 0..1 each way. */
    fun onScreen(point: Offset): Pair<Float, Float> {
        val b = state.bounds
        // Not held inside the photo: a canvas reaches past it.
        val u = if (b.width > 0f) (point.x - b.left) / b.width else 0f
        val v = if (b.height > 0f) (point.y - b.top) / b.height else 0f
        return Pair(u, v)
    }

    /** A point of the view as a point of the upright photo. */
    fun pointInSource(point: Offset): Pair<Float, Float> {
        val (u, v) = onScreen(point)
        return mapToSource(u, v, latest.turns, latest.flip)
    }

    /** Where a text or an image sits in the view: its center, the half sides of its box and how far it is turned. */
    fun boxOf(r: EditRecipe, layer: Layer): ViewBox? {
        val b = state.bounds
        val unit = min(b.width, b.height)
        layer.note?.let { note ->
            val (u, v) = mapToDisplay(note.x, note.y, r.turns, r.flip)
            val (w, h) = textExtent(note)
            val side = note.size * unit
            return ViewBox(Offset(b.left + u * b.width, b.top + v * b.height), Size(w * side / 2, h * side / 2), note.rotation)
        }
        layer.picture?.let { picture ->
            val (u, v) = mapToDisplay(picture.x, picture.y, r.turns, r.flip)
            val side = picture.size * unit
            return ViewBox(
                Offset(b.left + u * b.width, b.top + v * b.height),
                Size(side / 2, side / 2 / picture.shownRatio),
                picture.rotation,
            )
        }
        return null
    }

    /** The photo's box; it can be taken hold of only on a canvas. */
    fun photoBox(r: EditRecipe): ViewBox {
        val at = state.onView(Region(r.crop.left, r.crop.top, r.crop.right, r.crop.bottom))
        return ViewBox(at.center, Size(at.width / 2, at.height / 2), 0f)
    }

    fun selectedBox(r: EditRecipe): ViewBox? {
        val layer = r.layers.firstOrNull { it.id == selected }
        return if (layer != null) boxOf(r, layer) else if (selected == PHOTO_LAYER && r.hasCanvas) photoBox(r) else null
    }

    fun contains(box: ViewBox, point: Offset, reach: Float): Boolean = insideTurned(
        point.x - box.center.x, point.y - box.center.y,
        max(box.half.width, reach), max(box.half.height, reach), box.rotation,
    )

    /** The top layer under [point]: a text or an image, or the photo, or nothing. */
    fun layerAt(point: Offset, reach: Float): Long? {
        fun under(layer: Layer) = boxOf(latest, layer)?.let { contains(it, point, reach) } == true
        return latest.layers.lastOrNull { !it.background && under(it) }?.id
            ?: PHOTO_LAYER.takeIf { contains(photoBox(latest), point, 0f) }
            ?: latest.layers.firstOrNull { it.background && under(it) }?.id
    }

    fun knobAt(box: ViewBox, up: Boolean): Offset {
        val (x, y) = turned(box.half.width, if (up) -box.half.height else box.half.height, box.rotation)
        return Offset(box.center.x + x, box.center.y + y)
    }

    fun updateNote(id: Long, change: (TextNote) -> TextNote) {
        latestOnRecipe(latest.copy(layers = latest.layers.updated(id) { it.copy(note = it.note?.let(change)) }))
    }

    fun updatePicture(id: Long, change: (Picture) -> Picture) {
        latestOnRecipe(latest.copy(layers = latest.layers.updated(id) { it.copy(picture = it.picture?.let(change)) }))
    }

    /** A stroke of the brush or eraser as [layer] keeps it: on a text or an image it is relative to it. */
    fun erasedFrom(r: EditRecipe, layer: Layer, stroke: InkStroke): Layer {
        val note = layer.note
        val picture = layer.picture
        if (note == null && picture == null) return layer.copy(strokes = layer.strokes + stroke)
        val width = shownWidth(r.turns).toFloat()
        val height = shownHeight(r.turns).toFloat()
        val short = min(width, height)
        val x = note?.x ?: picture!!.x
        val y = note?.y ?: picture!!.y
        val rotation = note?.rotation ?: picture!!.rotation
        val size = note?.size ?: picture!!.size
        val (cu, cv) = mapToDisplay(x, y, r.turns, r.flip)
        val local = stroke.points.map { (px, py) ->
            val (u, v) = mapToDisplay(px, py, r.turns, r.flip)
            toLayerSpace(u, v, cu, cv, rotation, size, width / short, height / short)
        }
        val near = stroke.copy(width = stroke.width / size, points = local)
        return layer.copy(strokes = layer.strokes + (picture?.kept(near) ?: near))
    }

    /** [r] with the brush or eraser having gone over [points], and the layer that is selected afterwards. */
    fun stroked(r: EditRecipe, points: List<Pair<Float, Float>>): Pair<EditRecipe, Long> {
        if (mode == EditTool.Erase) {
            val stroke = InkStroke(0, eraserSize, points, erase = true)
            val result = when {
                eraseMode == EraseMode.All ->
                    r.copy(erased = r.erased + stroke, layers = r.layers.map { erasedFrom(r, it, stroke) })
                selected == PHOTO_LAYER -> r.copy(erased = r.erased + stroke)
                else -> r.copy(layers = r.layers.updated(selected) { erasedFrom(r, it, stroke) })
            }
            return Pair(result, selected)
        }
        val color = (brushColor and 0xFFFFFF) or ((brushOpacity * 255).roundToInt().coerceIn(1, 255) shl 24)
        val stroke = InkStroke(color, brushSize, points)
        // The lines go on what is selected: the photo, or the layer, which they then move and turn with.
        val result = if (selected == PHOTO_LAYER) {
            r.copy(erased = r.erased + stroke)
        } else {
            r.copy(layers = r.layers.updated(selected) { erasedFrom(r, it, stroke) })
        }
        return Pair(result, selected)
    }

    /** Puts an image in the middle of what gets exported, half as wide as that or as high, whichever is less. */
    fun addPicture(file: String, frame: Int) {
        scope.launch {
            val probe = Picture(file, 0f, 0f, 1f, 1f, frame = frame)
            val bitmap = withContext(Dispatchers.IO) { decodePicture(probe, 2048) }
            if (bitmap == null) {
                Toast.makeText(context, "That image can't be opened", Toast.LENGTH_SHORT).show()
                return@launch
            }
            pictures[pictureKey(probe)] = bitmap
            val r = latest
            val width = shownWidth(r.turns).toFloat()
            val height = shownHeight(r.turns).toFloat()
            val region = r.canvasRegion(width, height)
            val ratio = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
            val wide = 0.5f * min(region.width * width, region.height * height * ratio)
            val (x, y) = mapToSource(region.left + region.width / 2f, region.top + region.height / 2f, r.turns, r.flip)
            val id = r.layers.nextId()
            val size = (wide / min(width, height)).coerceIn(PICTURE_SHARE)
            latestOnRecipe(r.copy(layers = r.layers + Layer(id, picture = Picture(file, x, y, size, ratio, frame = frame))))
            selected = id
            tool = EditTool.Layers
        }
    }

    /** Puts [file] under the photo, just covering what gets exported. [fill] is its color when it is only that. */
    fun setBackground(file: String, fill: Int) {
        scope.launch {
            val probe = Picture(file, 0f, 0f, 1f, 1f)
            val bitmap = withContext(Dispatchers.IO) { decodePicture(probe, 2048) }
            if (bitmap == null) {
                Toast.makeText(context, "That image can't be opened", Toast.LENGTH_SHORT).show()
                return@launch
            }
            pictures[pictureKey(probe)] = bitmap
            val r = latest
            val width = shownWidth(r.turns).toFloat()
            val height = shownHeight(r.turns).toFloat()
            val region = r.canvasRegion(width, height)
            val ratio = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
            val wide = max(region.width * width, region.height * height * ratio)
            val (x, y) = mapToSource(region.left + region.width / 2f, region.top + region.height / 2f, r.turns, r.flip)
            val id = r.layers.firstOrNull { it.background }?.id ?: r.layers.nextId()
            val picture = Picture(file, x, y, wide / min(width, height), ratio)
            latestOnRecipe(r.copy(layers = r.layers.withBackground(Layer(id, picture = picture, fill = fill))))
            selected = id
            tool = EditTool.Layers
        }
    }

    fun setBackgroundColor(color: Int) {
        val solid = color or (0xFF shl 24)
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(solid)
                    newPictureFile().also { made -> made.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                }.getOrNull()
            }
            if (file == null) {
                Toast.makeText(context, "Couldn't make that background", Toast.LENGTH_SHORT).show()
            } else {
                setBackground(file.path, solid)
            }
        }
    }

    fun commitStroke() {
        val points = currentStroke
        currentStroke = emptyList()
        if (points.isEmpty()) return
        val (result, id) = stroked(latest, points)
        selected = id
        latestOnRecipe(result)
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

    // The tools keep one height, so that the picture above them never changes size.
    val panelHeight = min(300, (LocalConfiguration.current.screenHeightDp * 0.38f).roundToInt()).dp

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, enabled = !saving) {
                Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Close")
            }
            Text(
                text = File(path).name,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall,
            )
            IconButton(onClick = { undo() }, enabled = canUndo && !saving) {
                Icon(painterResource(R.drawable.ic_ws_undo), contentDescription = "Undo")
            }
            IconButton(onClick = { redo() }, enabled = canRedo && !saving) {
                Icon(painterResource(R.drawable.ic_ws_redo), contentDescription = "Redo")
            }
            Box(
                Modifier.size(48.dp).clip(CircleShape).pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            comparing = true
                            tryAwaitRelease()
                            comparing = false
                        },
                    )
                },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_ws_compare),
                    contentDescription = "Hold to see the unedited photo",
                    tint = if (comparing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }
            TextButton(onClick = { askHowToSave = true }, enabled = !saving) { Text("Save") }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clipToBounds()
                    .trackFinger { finger = it }
                    .onSizeChanged {
                        state.viewW = it.width.toFloat()
                        state.viewH = it.height.toFloat()
                    }
                    .pointerInput(state, mode) {
                        when (mode) {
                            EditTool.Crop -> {
                                var handle = Handle.None
                                fun end() {
                                    handle = Handle.None
                                    gesturing = false
                                    commitCrop()
                                }
                                detectDragGestures(
                                    onDragStart = { start ->
                                        state.minSide = 56.dp.toPx()
                                        handle = state.hit(start, 28.dp.toPx())
                                        gesturing = true
                                    },
                                    onDragEnd = { end() },
                                    onDragCancel = { end() },
                                    onDrag = { change, amount ->
                                        if (!savingNow) {
                                            change.consume()
                                            // A drag that starts away from the frame moves the zoomed picture.
                                            if (handle == Handle.None) state.panBy(amount) else state.drag(handle, amount)
                                        }
                                    },
                                )
                            }
                            EditTool.Draw, EditTool.Erase -> detectDragGestures(
                                onDragStart = { start -> currentStroke = listOf(pointInSource(start)) },
                                onDrag = { change, _ ->
                                    change.consume()
                                    currentStroke = currentStroke + pointInSource(change.position)
                                },
                                onDragEnd = { commitStroke() },
                                onDragCancel = { currentStroke = emptyList() }, // a second finger landed: that was a zoom
                            )
                            EditTool.Layers, EditTool.Text -> {
                                // 0 moves it, 1 resizes it, 2 turns it.
                                var grab = 0
                                var target: Long? = null
                                var from = latest // as it was when the drag began
                                var start = Offset.Zero
                                var at = Offset.Zero
                                detectDragGestures(
                                    onDragStart = { point ->
                                        val reach = 24.dp.toPx()
                                        from = latest
                                        start = point
                                        at = point
                                        grab = 0
                                        target = null
                                        selectedBox(latest)?.let { box ->
                                            if ((point - knobAt(box, false)).getDistance() < reach) {
                                                grab = 1
                                                target = selected
                                            } else if (selected != PHOTO_LAYER && (point - knobAt(box, true)).getDistance() < reach) {
                                                grab = 2
                                                target = selected
                                            }
                                        }
                                        if (target == null) {
                                            target = layerAt(point, reach)
                                            // Without a canvas the photo stays put, and dragging it moves the view.
                                            if (target == PHOTO_LAYER && (!latest.hasCanvas || mode == EditTool.Text)) target = null
                                            // The background is moved only once it is selected, or it would get in the way of the view.
                                            if (target != selected && latest.layers.any { it.background && it.id == target }) target = null
                                        }
                                        target?.let { selected = it }
                                        gesturing = true
                                    },
                                    onDragEnd = { gesturing = false },
                                    onDragCancel = { gesturing = false },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        at += amount
                                        val id = target
                                        val b = state.bounds
                                        if (id == null || b.width <= 0f || b.height <= 0f) {
                                            state.panBy(amount)
                                        } else if (id == PHOTO_LAYER) {
                                            // The canvas stays where it is on screen while the photo moves on it.
                                            val canvas = state.onView(
                                                latest.canvasRegion(state.imgW.toFloat(), state.imgH.toFloat()),
                                            )
                                            if (grab == 1) {
                                                val middle = canvas.center +
                                                    Offset(from.photoX * canvas.width, from.photoY * canvas.height)
                                                val before = (start - middle).getDistance().coerceAtLeast(1f)
                                                val scale = from.photoScale * (at - middle).getDistance() / before
                                                latestOnRecipe(latest.copy(photoScale = scale.coerceIn(PHOTO_SCALE)))
                                            } else {
                                                latestOnRecipe(
                                                    latest.copy(
                                                        photoX = (from.photoX + (at.x - start.x) / canvas.width).coerceIn(-1f, 1f),
                                                        photoY = (from.photoY + (at.y - start.y) / canvas.height).coerceIn(-1f, 1f),
                                                    ),
                                                )
                                            }
                                        } else {
                                            // Everything is measured from where the drag began.
                                            val layer = from.layers.firstOrNull { it.id == id } ?: return@detectDragGestures
                                            val box = boxOf(from, layer) ?: return@detectDragGestures
                                            val grown = (at - box.center).getDistance() /
                                                (start - box.center).getDistance().coerceAtLeast(1f)
                                            val turn = Math.toDegrees(
                                                (atan2(at.y - box.center.y, at.x - box.center.x) -
                                                    atan2(start.y - box.center.y, start.x - box.center.x)).toDouble(),
                                            ).toFloat()
                                            val x = layer.note?.x ?: layer.picture?.x ?: 0f
                                            val y = layer.note?.y ?: layer.picture?.y ?: 0f
                                            val (u, v) = mapToDisplay(x, y, from.turns, from.flip)
                                            val (nx, ny) = mapToSource(
                                                (u + (at.x - start.x) / b.width).coerceIn(-1f, 2f),
                                                (v + (at.y - start.y) / b.height).coerceIn(-1f, 2f),
                                                from.turns,
                                                from.flip,
                                            )
                                            layer.note?.let { note ->
                                                updateNote(id) {
                                                    when (grab) {
                                                        1 -> it.copy(size = (note.size * grown).coerceIn(TEXT_SHARE))
                                                        2 -> it.copy(rotation = snappedAngle(note.rotation + turn))
                                                        else -> it.copy(x = nx, y = ny)
                                                    }
                                                }
                                            }
                                            layer.picture?.let { picture ->
                                                updatePicture(id) {
                                                    when (grab) {
                                                        1 -> it.copy(size = (picture.size * grown).coerceIn(PICTURE_SHARE))
                                                        2 -> it.copy(rotation = snappedAngle(picture.rotation + turn))
                                                        else -> it.copy(x = nx, y = ny)
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                            EditTool.Adjust -> detectDragGestures(
                                onDrag = { change, amount ->
                                    change.consume()
                                    state.panBy(amount)
                                },
                            )
                        }
                    }
                    .pointerInput(state, mode) {
                        detectTapGestures { offset ->
                            when (mode) {
                                EditTool.Layers, EditTool.Text, EditTool.Adjust ->
                                    // While a text is being styled, a tap beside it doesn't jump to the photo.
                                    layerAt(offset, 24.dp.toPx())
                                        ?.takeIf { mode != EditTool.Text || it != PHOTO_LAYER }
                                        ?.let { selected = it }
                                EditTool.Draw, EditTool.Erase -> {
                                    currentStroke = listOf(pointInSource(offset))
                                    commitStroke()
                                }
                                else -> {}
                            }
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
                Canvas(Modifier.fillMaxSize()) {
                    val bnd = state.bounds
                    if (bnd.width <= 0f || bnd.height <= 0f) return@Canvas
                    if (comparing) {
                        // The photo as it is in the file.
                        val scale = min(size.width / preview.source.width, size.height / preview.source.height) * state.zoom
                        val w = preview.source.width * scale
                        val h = preview.source.height * scale
                        val x = (size.width - w) / 2 + state.panX
                        val y = (size.height - h) / 2 + state.panY
                        drawIntoCanvas {
                            it.nativeCanvas.drawBitmap(preview.source, null, RectF(x, y, x + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG))
                        }
                        return@Canvas
                    }
                    val drawn = if (currentStroke.isEmpty()) recipe else stroked(recipe, currentStroke).first
                    val toPx = { u: Float, v: Float -> PointF(bnd.left + u * bnd.width, bnd.top + v * bnd.height) }
                    val unit = min(bnd.width, bnd.height)
                    // What gets exported, and the part of it the photo covers.
                    val out = if (cropping) bnd else state.onView(drawn.canvasRegion(state.imgW.toFloat(), state.imgH.toFloat()))
                    val kept = if (cropping) bnd else state.onView(Region(drawn.crop.left, drawn.crop.top, drawn.crop.right, drawn.crop.bottom))
                    checkerboard(out)
                    drawIntoCanvas { canvas ->
                        val native = canvas.nativeCanvas
                        val all = RectF(0f, 0f, size.width, size.height)
                        val area = RectF(bnd.left, bnd.top, bnd.right, bnd.bottom)
                        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                        if (drawn.hasAdjustments) paint.colorFilter = ColorMatrixColorFilter(lookMatrix(drawn.look))
                        if (!cropping) {
                            // The background reaches no further than what gets exported.
                            val behind = native.save()
                            native.clipRect(out.left, out.top, out.right, out.bottom)
                            drawBackground(native, drawn, toPx, unit, all) { pictures[pictureKey(it)] }
                            native.restoreToCount(behind)
                        }
                        val saved = native.saveLayer(all, null)
                        val clipped = native.save()
                        native.clipRect(kept.left, kept.top, kept.right, kept.bottom)
                        native.drawBitmap(shown, null, area, paint)
                        erasePhoto(native, drawn, toPx, unit)
                        native.restoreToCount(clipped)
                        native.restoreToCount(saved)
                        drawLayers(native, drawn, toPx, unit, all) { pictures[pictureKey(it)] }
                    }
                    if (cropping) {
                        cropFrame(bnd, state.frame)
                    } else {
                        // Outside the canvas is dimmed: it can be worked in, but isn't saved.
                        val dim = Color.Black.copy(alpha = 0.65f)
                        drawRect(dim, Offset.Zero, Size(size.width, out.top.coerceIn(0f, size.height)))
                        drawRect(dim, Offset(0f, out.bottom), Size(size.width, (size.height - out.bottom).coerceAtLeast(0f)))
                        drawRect(dim, Offset(0f, out.top), Size(out.left.coerceAtLeast(0f), out.height))
                        drawRect(dim, Offset(out.right, out.top), Size((size.width - out.right).coerceAtLeast(0f), out.height))
                        drawRect(Color.White.copy(alpha = 0.7f), out.topLeft, out.size, style = Stroke(1.dp.toPx()))
                    }
                    val box = if (mode == EditTool.Layers || mode == EditTool.Text) selectedBox(drawn) else null
                    if (box != null) {
                        val corners = listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f).map { (sx, sy) ->
                            val (x, y) = turned(box.half.width * sx, box.half.height * sy, box.rotation)
                            Offset(box.center.x + x, box.center.y + y)
                        }
                        for (i in corners.indices) drawLine(Color.White, corners[i], corners[(i + 1) % 4], 1.dp.toPx())
                    }
                }
                if ((mode == EditTool.Draw || mode == EditTool.Erase) && !comparing) {
                    val side = min(state.bounds.width, state.bounds.height)
                    BrushOverlay(
                        brushPreview, finger, (if (mode == EditTool.Draw) brushSize else eraserSize) * side,
                        if (mode == EditTool.Draw) Color(brushColor).copy(alpha = brushOpacity) else null,
                    )
                }
                val box = if ((mode == EditTool.Layers || mode == EditTool.Text) && !comparing) selectedBox(recipe) else null
                if (box != null && state.viewW > 0f) {
                    val radius = with(LocalDensity.current) { 14.dp.toPx() }
                    Knob(knobAt(box, false), radius, R.drawable.ic_ws_resize)
                    if (selected != PHOTO_LAYER) Knob(knobAt(box, true), radius, R.drawable.ic_ws_rotate)
                }
                if (state.moved) {
                    FilterChip(
                        selected = false,
                        onClick = { state.resetView() },
                        label = { Text("${(state.zoom * 100).roundToInt()}%  Fit") },
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                        colors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surface),
                    )
                }
            }
        }

        // ---- the options of the chosen tool ----
        key(mode) {
            val panelScroll = rememberScrollState()
            var panelTop by remember { mutableFloatStateOf(0f) } // where the panel is in the window
            var panelSize by remember { mutableFloatStateOf(0f) }
            Column(
                Modifier
                    .fillMaxWidth()
                    .height(panelHeight)
                    .onGloballyPositioned {
                        panelTop = it.positionInWindow().y
                        panelSize = it.size.height.toFloat()
                    }
                    .verticalScroll(panelScroll)
                    .padding(horizontal = 16.dp),
            ) {
                @Composable
                fun layerList() {
                    LayerRows(
                        layers = recipe.layers.filter { !it.background },
                        background = recipe.layers.firstOrNull { it.background },
                        onAddBackground = { askBackground = true },
                        onChangeBackground = { layer -> if (layer.fill != 0) coloring = layer.fill else pickingBackground = true },
                        selected = selected,
                        onSelect = { selected = it },
                        onReword = {
                            selected = it
                            rewording = it
                        },
                        onMove = { id, places -> latestOnRecipe(latest.copy(layers = latest.layers.moved(id, places))) },
                        onDelete = { id -> latestOnRecipe(latest.copy(layers = latest.layers.filter { it.id != id })) },
                        onDragging = { gesturing = it },
                        scroll = panelScroll,
                        viewport = { panelTop to panelSize },
                    )
                }
                when (mode) {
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
                            IconButton(
                                onClick = {
                                    val turns = if (recipe.flip) recipe.turns + 1 else recipe.turns - 1
                                    applyOrientation(turns, recipe.flip, recipe.crop.turned(clockwise = false))
                                },
                            ) {
                                Icon(painterResource(R.drawable.ic_ws_rotate_left), contentDescription = "Rotate left")
                            }
                            IconButton(
                                onClick = {
                                    val turns = if (recipe.flip) recipe.turns - 1 else recipe.turns + 1
                                    applyOrientation(turns, recipe.flip, recipe.crop.turned(clockwise = true))
                                },
                            ) {
                                Icon(painterResource(R.drawable.ic_ws_rotate_right), contentDescription = "Rotate right")
                            }
                            IconButton(onClick = { applyOrientation(recipe.turns, !recipe.flip, recipe.crop.mirrored()) }) {
                                Icon(painterResource(R.drawable.ic_ws_mirror), contentDescription = "Flip")
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PRESETS.forEach { preset ->
                                FilterChip(
                                    selected = selectedPreset == preset.label,
                                    onClick = {
                                        selectedPreset = preset.label
                                        state.applyAspect(if (preset.original) state.imgW.toFloat() / state.imgH else preset.ratio)
                                        commitCrop()
                                    },
                                    label = { Text(preset.label) },
                                )
                            }
                        }
                    }
                    EditTool.Adjust -> {
                        // The photo's colors, or those of the selected image.
                        val picture = chosen?.picture
                        val look = picture?.look ?: recipe.look
                        fun setLook(next: Look) {
                            if (picture != null) {
                                updatePicture(selected) { it.copy(look = next) }
                            } else {
                                latestOnRecipe(
                                    latest.copy(
                                        brightness = next.brightness,
                                        contrast = next.contrast,
                                        saturation = next.saturation,
                                        filter = next.filter,
                                    ),
                                )
                            }
                        }
                        val names = look.filters.joinToString(" → ") { it.label }.ifEmpty { "None" }
                        TextButton(onClick = { pickingFilter = true }) { Text("Filters: $names") }
                        SliderField("Brightness", look.brightness, -1f..1f, { setLook(look.copy(brightness = it)) })
                        SliderField("Contrast", look.contrast, 0.5f..1.5f, { setLook(look.copy(contrast = it)) })
                        SliderField("Saturation", look.saturation, 0f..2f, { setLook(look.copy(saturation = it)) })
                        TextButton(onClick = { setLook(Look()) }, enabled = !look.isPlain) { Text("Reset colors") }
                    }
                    EditTool.Draw -> {
                        ColorButton("Color", brushColor) { brushColor = it; brushPreview.changed() }
                        SliderField(
                            "Size", brushSize, 0.003f..0.08f, { brushSize = it; brushPreview.changed() },
                            shownAs = 1000f, onHeld = { brushPreview.held = it },
                        )
                        SliderField(
                            "Opacity", brushOpacity, 0.01f..1f, { brushOpacity = it; brushPreview.changed() },
                            onHeld = { brushPreview.held = it },
                        )
                        layerList()
                    }
                    EditTool.Erase -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EraseMode.entries.forEach { mode ->
                                FilterChip(selected = eraseMode == mode, onClick = { eraseMode = mode }, label = { Text(mode.label) })
                            }
                        }
                        SliderField(
                            "Size", eraserSize, 0.005f..0.2f, { eraserSize = it; brushPreview.changed() },
                            shownAs = 1000f, onHeld = { brushPreview.held = it },
                        )
                        layerList()
                    }
                    EditTool.Layers -> layerList()
                    EditTool.Text -> {
                        val note = chosen?.note
                        if (note != null) {
                            fun change(edit: (TextNote) -> TextNote) = updateNote(selected, edit)
                            TextButton(onClick = { rewording = selected }) { Text("Edit the words") }
                            SliderField("Size", note.size, TEXT_SHARE, { value -> change { it.copy(size = value) } })
                            SliderField("Rotation", note.rotation, -180f..180f, { value -> change { it.copy(rotation = value) } }, shownAs = 1f)
                            TextFaceFields(note.face) { value -> change { it.copy(face = value) } }
                        }
                    }
                }
            }
        }
        fun use(next: EditTool) {
            currentStroke = emptyList()
            tool = next
        }
        if (mode == EditTool.Layers) {
            ToolBar(
                listOf(
                    Tool("Layers", R.drawable.ic_ws_layers, selected = true) {},
                    Tool("Edit", CoreR.drawable.ic_s_edit) {
                        val tools = toolsFor(chosen)
                        use(if (chosen?.picture != null) EditTool.Adjust else tools.first())
                    },
                    Tool("Draw", R.drawable.ic_ws_brush) {
                        // A new drawing on top, unless the one there is still empty.
                        val top = latest.layers.lastOrNull()
                        val id = if (top != null && top.isDrawing && top.strokes.isEmpty()) top.id else latest.layers.nextId()
                        if (id != top?.id) latestOnRecipe(latest.copy(layers = latest.layers + Layer(id)))
                        selected = id
                        use(EditTool.Draw)
                    },
                    Tool("Add text", R.drawable.ic_ws_text) { adding = true },
                    Tool("Add overlay", R.drawable.ic_ws_overlay) { addingPicture = true },
                    Tool("Canvas", R.drawable.ic_ws_canvas) { askCanvas = true },
                ),
                onBack = null,
            )
        } else {
            ToolBar(
                toolsFor(chosen).map { entry ->
                    Tool(entry.label, entry.icon, selected = mode == entry) {
                        if (entry == EditTool.Crop && chosen?.picture != null) croppingPicture = selected else use(entry)
                    }
                },
                onBack = { use(EditTool.Layers) },
            )
        }
    }

    if (adding) {
        WordsDialog(
            title = "Add text",
            initial = "",
            onConfirm = { text ->
                adding = false
                // The middle of what gets exported.
                val region = latest.canvasRegion(state.imgW.toFloat(), state.imgH.toFloat())
                val (x, y) = mapToSource(region.left + region.width / 2f, region.top + region.height / 2f, latest.turns, latest.flip)
                val id = latest.layers.nextId()
                latestOnRecipe(latest.copy(layers = latest.layers + Layer(id, note = TextNote(text, x, y, 0.07f))))
                selected = id
                tool = EditTool.Layers
            },
            onDismiss = { adding = false },
        )
    }
    rewording?.let { id ->
        WordsDialog(
            title = "Edit text",
            initial = recipe.layers.firstOrNull { it.id == id }?.note?.text.orEmpty(),
            onConfirm = { text ->
                rewording = null
                updateNote(id) { it.copy(text = text) }
            },
            onDismiss = { rewording = null },
        )
    }
    if (pickingFilter) {
        val picture = chosen?.picture
        val source = if (picture != null) pictures[pictureKey(picture)] else shown
        // The filters are tried on the part that is kept.
        val part = picture?.crop ?: recipe.crop
        val sample = remember(source, part) { source?.let { filterSample(it, part) } }
        FilterDialog(
            sample,
            picture?.look ?: recipe.look,
            onApply = { look ->
                pickingFilter = false
                if (picture != null) {
                    updatePicture(selected) { it.copy(look = it.look.copy(filter = look.filter)) }
                } else {
                    latestOnRecipe(latest.copy(filter = look.filter))
                }
            },
            onDismiss = { pickingFilter = false },
        )
    }
    if (askBackground) {
        AlertDialog(
            onDismissRequest = { askBackground = false },
            title = { Text("Background") },
            text = {
                Column {
                    TextButton(onClick = { askBackground = false; coloring = 0xFFFFFFFF.toInt() }) { Text("A color") }
                    TextButton(onClick = { askBackground = false; pickingBackground = true }) { Text("An image") }
                }
            },
            confirmButton = { TextButton(onClick = { askBackground = false }) { Text("Cancel") } },
        )
    }
    coloring?.let { start ->
        ColorDialog(
            initial = start,
            onPick = {
                coloring = null
                setBackgroundColor(it)
            },
            onDismiss = { coloring = null },
        )
    }
    if (pickingBackground) {
        PhotoPickerDialog(
            title = "Add background",
            onPick = { file ->
                pickingBackground = false
                setBackground(file, 0)
            },
            onDismiss = { pickingBackground = false },
        )
    }
    if (addingPicture) {
        PhotoPickerDialog(
            title = "Add overlay",
            onPick = { file ->
                addingPicture = false
                scope.launch {
                    if (withContext(Dispatchers.IO) { isAnimated(file) }) framing = file else addPicture(file, -1)
                }
            },
            onDismiss = { addingPicture = false },
        )
    }
    framing?.let { file ->
        FramePickerDialog(
            file,
            onPick = { frame ->
                framing = null
                addPicture(file, frame)
            },
            onDismiss = { framing = null },
        )
    }
    croppingPicture?.let { id ->
        val picture = recipe.layers.firstOrNull { it.id == id }?.picture
        val bitmap = picture?.let { pictures[pictureKey(it)] }
        if (picture != null && bitmap != null) {
            PictureCropDialog(
                bitmap,
                picture.crop,
                onApply = { crop ->
                    croppingPicture = null
                    updatePicture(id) { it.cropped(crop) }
                },
                onDismiss = { croppingPicture = null },
            )
        }
    }
    if (askCanvas) {
        val region = recipe.canvasRegion(state.imgW.toFloat(), state.imgH.toFloat())
        CanvasDialog(
            current = FrameSize(
                (region.width * state.imgW).roundToInt().coerceIn(PHOTO_SIDES.first, PHOTO_SIDES.last),
                (region.height * state.imgH).roundToInt().coerceIn(PHOTO_SIDES.first, PHOTO_SIDES.last),
            ),
            custom = recipe.hasCanvas,
            onDismiss = { askCanvas = false },
            onApply = { size ->
                askCanvas = false
                state.resetView()
                latestOnRecipe(
                    if (size == null) {
                        latest.copy(canvasWidth = 0, canvasHeight = 0, photoScale = 1f, photoX = 0f, photoY = 0f)
                    } else {
                        latest.copy(canvasWidth = size.width, canvasHeight = size.height)
                    },
                )
            },
            sides = PHOTO_SIDES,
            presets = PHOTO_CANVAS_PRESETS,
            follow = "Follow the crop instead",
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

/** The crop rectangle over the picture: what is outside is dimmed, with guides and corner brackets. */
private fun DrawScope.cropFrame(bnd: Rect, f: Rect) {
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

/** What shows through where the photo was erased. */
private fun DrawScope.checkerboard(area: Rect) {
    val side = 12.dp.toPx()
    drawRect(Color(0xFF2B2B2B), area.topLeft, area.size)
    val left = max(area.left, 0f)
    val top = max(area.top, 0f)
    var row = 0
    var y = top
    while (y < min(area.bottom, size.height)) {
        var x = left + if (row % 2 == 0) 0f else side
        while (x < min(area.right, size.width)) {
            drawRect(Color(0xFF3D3D3D), Offset(x, y), Size(min(side, area.right - x), min(side, area.bottom - y)))
            x += 2 * side
        }
        y += side
        row++
    }
}

@Composable
internal fun SwitchRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = on, onCheckedChange = onChange)
    }
}

@Composable
private fun WordsDialog(title: String, initial: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it.take(300) }, maxLines = 5) },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim()) }, enabled = text.isNotBlank()) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The layers, the top one first, over the photo at the bottom. The button that adds a drawing stays above them all. Drag a
 * row by its handle to move it up or down: it stays under the finger, and near the top or bottom of the panel
 * ([viewport]: its top in the window and its height) the list scrolls along. Tap the words of a text to change them.
 */
@Composable
private fun LayerRows(
    layers: List<Layer>,
    background: Layer?,
    onAddBackground: () -> Unit,
    onChangeBackground: (Layer) -> Unit,
    selected: Long,
    onSelect: (Long) -> Unit,
    onReword: (Long) -> Unit,
    onMove: (Long, Int) -> Unit,
    onDelete: (Long) -> Unit,
    onDragging: (Boolean) -> Unit,
    scroll: ScrollState,
    viewport: () -> Pair<Float, Float>,
) {
    val density = LocalDensity.current
    val step = with(density) { 52.dp.toPx() } // one row and the gap under it
    var held by remember { mutableStateOf<Long?>(null) }
    var shift by remember { mutableFloatStateOf(0f) } // how far the held row is from its place
    var fingerY by remember { mutableFloatStateOf(0f) } // in the window
    val current by rememberUpdatedState(layers)
    val move by rememberUpdatedState(onMove)
    val dragging by rememberUpdatedState(onDragging)
    val view by rememberUpdatedState(viewport)

    /** Takes the held row [by] pixels further, changing places with its neighbour once it is more than half way. */
    fun carry(by: Float) {
        val id = held ?: return
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return
        // Up on screen is towards the top of the stack, which is the end of the list.
        val above = current.lastIndex - index
        var next = (shift + by).coerceIn(-above * step - step / 3f, index * step + step / 3f)
        val places = (-next / step).roundToInt().coerceIn(-index, above)
        if (places != 0) {
            move(id, places)
            next += places * step
        }
        shift = next
    }

    LaunchedEffect(held) {
        if (held == null) return@LaunchedEffect
        val zone = with(density) { 48.dp.toPx() }
        val fastest = with(density) { 7.dp.toPx() }
        while (true) {
            withFrameNanos { }
            val (top, height) = view()
            val speed = edgeScroll(fingerY - top, height, zone, fastest)
            if (speed != 0f) carry(scroll.scrollBy(speed))
        }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        layers.asReversed().forEach { layer ->
            key(layer.id) {
                val lifted = held == layer.id
                var handleY by remember { mutableFloatStateOf(0f) }
                val shape = RoundedCornerShape(8.dp)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .zIndex(if (lifted) 1f else 0f)
                        .graphicsLayer {
                            translationY = if (lifted) shift else 0f
                            shadowElevation = if (lifted) 8.dp.toPx() else 0f
                        }
                        .clip(shape)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .border(2.dp, if (layer.id == selected) MaterialTheme.colorScheme.primary else Color.Transparent, shape)
                        .clickable { onSelect(layer.id) }
                        .padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val kind = when {
                        layer.note != null -> R.drawable.ic_ws_text
                        layer.picture != null -> R.drawable.ic_ws_overlay
                        else -> R.drawable.ic_ws_brush
                    }
                    Icon(painterResource(kind), contentDescription = null)
                    Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        val note = layer.note
                        Text(
                            note?.text?.replace('\n', ' ')
                                ?: layer.picture?.let { File(it.path).name }
                                ?: "Drawing ${layer.id}",
                            if (note != null) Modifier.clickable { onReword(layer.id) } else Modifier,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { onDelete(layer.id) }) {
                        Icon(painterResource(CoreR.drawable.ic_s_delete), contentDescription = "Delete layer")
                    }
                    Box(
                        Modifier
                            .size(48.dp)
                            .onGloballyPositioned { handleY = it.positionInWindow().y }
                            .pointerInput(layer.id) {
                                detectVerticalDragGestures(
                                    onDragStart = { point ->
                                        shift = 0f
                                        fingerY = handleY + point.y
                                        held = layer.id
                                        dragging(true)
                                    },
                                    onDragEnd = {
                                        held = null
                                        dragging(false)
                                    },
                                    onDragCancel = {
                                        held = null
                                        dragging(false)
                                    },
                                ) { change, amount ->
                                    change.consume()
                                    fingerY += amount
                                    carry(amount)
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_ws_drag), contentDescription = "Drag to move")
                    }
                }
            }
        }
        val base = RoundedCornerShape(8.dp)
        Row(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(base)
                .border(2.dp, if (selected == PHOTO_LAYER) MaterialTheme.colorScheme.primary else Color.Transparent, base)
                .clickable { onSelect(PHOTO_LAYER) }
                .padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_ws_photo), contentDescription = null)
            Text("Photo", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall)
        }
        if (background == null) {
            TextButton(onClick = onAddBackground) { Text("+ Add background") }
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(base)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(2.dp, if (selected == background.id) MaterialTheme.colorScheme.primary else Color.Transparent, base)
                    .clickable { onSelect(background.id) }
                    .padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_ws_background), contentDescription = null)
                Text(
                    if (background.fill != 0) "Background color" else "Background image",
                    Modifier.weight(1f).padding(horizontal = 12.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = { onChangeBackground(background) }) {
                    Icon(painterResource(R.drawable.ic_ws_replace), contentDescription = "Change the background")
                }
                IconButton(onClick = { onDelete(background.id) }) {
                    Icon(painterResource(CoreR.drawable.ic_s_delete), contentDescription = "Delete the background")
                }
            }
        }
    }
}
