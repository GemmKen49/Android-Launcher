package com.avesdrop.suite.feature.documents

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import com.avesdrop.suite.core.design.rememberKeptListState

private const val MAX_ZOOM = 5f
private const val MAX_BITMAP_SIDE = 4096
private const val MAX_BITMAP_PIXELS = 16_000_000

/** Selected text on one page: characters [start]..[end] (inclusive). */
private data class Selection(val page: Int, val start: Int, val end: Int) {
    val length: Int get() = end - start + 1
}

/**
 * Viewport gestures, watched before the pages see them (Initial pass):
 * - two fingers: pinch to zoom and move both fingers to pan, at the same time, in any direction;
 * - one finger, only while zoomed: a mostly-sideways drag pans sideways.
 * Everything else (one-finger scrolling, long-press selection, taps) is left to the pages and the list.
 */
private fun Modifier.viewportGestures(
    isZoomed: () -> Boolean,
    onTransform: (centroid: Offset, pan: Offset, zoom: Float) -> Unit,
    onPanSideways: (Float) -> Unit,
): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val slop = viewConfiguration.touchSlop
        var decided = false
        var sideways = false
        var totalX = 0f
        var totalY = 0f
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.count { it.pressed }
            if (pressed >= 2) {
                val factor = event.calculateZoom()
                val pan = event.calculatePan()
                if (factor != 1f || pan != Offset.Zero) {
                    onTransform(event.calculateCentroid(), pan, factor)
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            } else if (pressed == 1 && isZoomed()) {
                val change = event.changes.first { it.pressed }
                val delta = change.positionChange()
                if (!decided) {
                    totalX += delta.x
                    totalY += delta.y
                    if (abs(totalX) > slop || abs(totalY) > slop) {
                        decided = true
                        sideways = abs(totalX) > abs(totalY) * 1.5f
                    }
                }
                if (sideways) {
                    onPanSideways(delta.x)
                    change.consume()
                }
            }
        } while (event.changes.any { it.pressed })
    }
}

/**
 * Continuous-scroll PDF: pinch to zoom and pan with two fingers, long-press a word and drag to select text,
 * search with next/previous, and jump to a page. [onPageChanged] reports the page on screen so the tab can remember it.
 */
@OptIn(FlowPreview::class)
@Composable
internal fun PdfViewer(file: File, startPage: Int, onPageChanged: (Int) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember(file.path) { mutableStateOf(false) }
    val engine by produceState<PdfEngine?>(null, file.path) {
        val opened = PdfEngine.open(context, file)
        if (opened == null) failed = true
        value = opened
    }
    DisposableEffect(engine) {
        val current = engine
        onDispose { current?.close() }
    }

    val pdf = engine
    if (pdf == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (failed) {
                Text(
                    text = if (file.exists()) "Can't open this PDF (damaged or password-protected)" else "File not found",
                    modifier = Modifier.padding(24.dp),
                )
            } else {
                CircularProgressIndicator()
            }
        }
        return
    }

    val listState = rememberKeptListState("pdf:${file.path}", initialIndex = startPage.coerceIn(0, pdf.pageCount - 1).takeIf { it > 0 })
    var zoom by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) } // where the page area's top-left sits on screen (px, 0 or negative)
    var offsetY by remember { mutableFloatStateOf(0f) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var renderZoom by remember { mutableFloatStateOf(1f) }
    var selection by remember { mutableStateOf<Selection?>(null) }

    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<Hit>>(emptyList()) }
    var hitIndex by remember { mutableIntStateOf(0) }
    var searchRunning by remember { mutableStateOf(false) }
    var searchProgress by remember { mutableIntStateOf(0) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var askPage by remember { mutableStateOf(false) }

    // The page at the top of what is visible. When zoomed, that can be further down than the list's first item.
    val currentPage by remember {
        derivedStateOf {
            val visibleTop = -offsetY / zoom
            listState.layoutInfo.visibleItemsInfo.firstOrNull { it.offset + it.size > visibleTop }?.index
                ?: listState.firstVisibleItemIndex
        }
    }
    val latestOnPageChanged by rememberUpdatedState(onPageChanged)
    LaunchedEffect(listState) {
        snapshotFlow { currentPage }.debounce(500).collect { latestOnPageChanged(it) }
    }
    // Pages are re-rendered sharply once the pinch has settled; until then the old bitmap is just scaled.
    LaunchedEffect(Unit) {
        snapshotFlow { zoom }.debounce(250).collect { renderZoom = it }
    }

    // The pages are laid out at fit-width and scaled from their top-left corner: screen = content * zoom + offset.
    // Zooming keeps the content under the fingers' centre in place, and the fingers' movement pans.
    // Panning past the zoomed area's top or bottom edge scrolls the list instead.
    fun transform(centroid: Offset, pan: Offset, factor: Float) {
        val width = viewport.width.toFloat()
        val height = viewport.height.toFloat()
        val before = zoom
        val after = (before * factor).coerceIn(1f, MAX_ZOOM)
        val ratio = after / before
        val x = centroid.x - (centroid.x - offsetX) * ratio + pan.x
        var y = centroid.y - (centroid.y - offsetY) * ratio + pan.y
        val minY = height * (1f - after)
        if (y < minY) {
            listState.dispatchRawDelta((minY - y) / after)
            y = minY
        } else if (y > 0f) {
            listState.dispatchRawDelta(-y / after)
            y = 0f
        }
        zoom = after
        offsetX = x.coerceIn(width * (1f - after), 0f)
        offsetY = y
    }

    // While zoomed, the list reaches its first or last page before the screen reaches the edge of the magnified
    // content. Whatever a scroll or fling has left over then moves the zoomed view. The list's scroll values are
    // in unscaled pixels, the offset is in screen pixels.
    val zoomScroll = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (zoom <= 1f || available.y == 0f) return Offset.Zero
                val target = (offsetY + available.y * zoom).coerceIn(viewport.height * (1f - zoom), 0f)
                val used = (target - offsetY) / zoom
                offsetY = target
                return Offset(0f, used)
            }
        }
    }

    fun zoomAboutCentre(target: Float) {
        val centre = Offset(viewport.width / 2f, viewport.height / 2f)
        transform(centre, Offset.Zero, target / zoom)
    }

    fun runSearch(text: String) {
        searchJob?.cancel()
        selection = null
        if (text.isBlank()) {
            hits = emptyList()
            return
        }
        searchJob = scope.launch {
            searchRunning = true
            searchProgress = 0
            val found = pdf.search(text) { searchProgress = it }
            searchRunning = false
            hits = found
            hitIndex = 0
            found.firstOrNull()?.let { listState.scrollToItem(it.page) }
        }
    }

    fun goToHit(index: Int) {
        if (hits.isEmpty()) return
        hitIndex = (index + hits.size) % hits.size
        scope.launch { listState.animateScrollToItem(hits[hitIndex].page) }
    }

    Column(modifier.fillMaxSize()) {
        // Toolbar: selection actions, search, or the plain page bar.
        val selected = selection
        Surface(tonalElevation = 2.dp) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    selected != null -> {
                        Text("Selected text", Modifier.weight(1f).padding(start = 8.dp))
                        TextButton(onClick = {
                            scope.launch {
                                val text = pdf.substring(selected.page, selected.start, selected.length)
                                copyText(context, text)
                                selection = null
                            }
                        }) { Text("Copy") }
                        TextButton(onClick = {
                            scope.launch {
                                query = pdf.substring(selected.page, selected.start, selected.length).trim()
                                selection = null
                                searching = true
                                runSearch(query)
                            }
                        }) { Text("Search") }
                        TextButton(onClick = { selection = null }) { Text("✕") }
                    }
                    searching -> {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            placeholder = { Text("Search in document") },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { runSearch(query) }),
                            modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                        )
                        Text(
                            text = when {
                                searchRunning -> "${searchProgress + 1}/${pdf.pageCount}"
                                hits.isEmpty() -> if (query.isBlank()) "" else "0"
                                else -> "${hitIndex + 1}/${hits.size}"
                            },
                            Modifier.padding(horizontal = 6.dp),
                        )
                        TextButton(onClick = { goToHit(hitIndex - 1) }, enabled = hits.isNotEmpty()) { Text("‹") }
                        TextButton(onClick = { goToHit(hitIndex + 1) }, enabled = hits.isNotEmpty()) { Text("›") }
                        TextButton(onClick = {
                            searchJob?.cancel()
                            searchRunning = false
                            searching = false
                            hits = emptyList()
                        }) { Text("✕") }
                    }
                    else -> {
                        TextButton(onClick = { askPage = true }) { Text("Page ${currentPage + 1} / ${pdf.pageCount}") }
                        Spacer(Modifier.weight(1f))
                        if (zoom > 1.01f) TextButton(onClick = { zoomAboutCentre(1f) }) { Text("Fit width") }
                        TextButton(onClick = { searching = true }) { Text("Search") }
                    }
                }
            }
        }

        BoxWithConstraints(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF6B6B6B))
                .clipToBounds()
                .onSizeChanged { viewport = it }
                .viewportGestures(
                    isZoomed = { zoom > 1.01f },
                    onTransform = { centroid, pan, factor -> transform(centroid, pan, factor) },
                    onPanSideways = { dx -> transform(Offset.Zero, Offset(dx, 0f), 1f) },
                ),
        ) {
            val density = LocalDensity.current
            val containerPx = with(density) { maxWidth.toPx() }
            val hitsByPage = remember(hits) { hits.groupBy { it.page } }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(zoomScroll)
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = zoom
                        scaleY = zoom
                        translationX = offsetX
                        translationY = offsetY
                    },
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                items(count = pdf.pageCount, key = { it }) { index ->
                    PdfPageView(
                        engine = pdf,
                        index = index,
                        containerPx = containerPx,
                        renderZoom = renderZoom,
                        selection = selection?.takeIf { it.page == index },
                        hits = hitsByPage[index].orEmpty(),
                        currentHit = hits.getOrNull(hitIndex)?.takeIf { it.page == index },
                        onSelect = { selection = it },
                        onClear = { selection = null },
                        onDoubleTap = { zoomAboutCentre(if (zoom > 1.05f) 1f else 2.5f) },
                    )
                }
            }
        }
    }

    if (askPage) {
        var text by remember { mutableStateOf("") }
        val go = {
            text.toIntOrNull()?.let { n -> scope.launch { listState.scrollToItem((n - 1).coerceIn(0, pdf.pageCount - 1)) } }
            askPage = false
        }
        AlertDialog(
            onDismissRequest = { askPage = false },
            title = { Text("Go to page (1–${pdf.pageCount})") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { go() }),
                )
            },
            confirmButton = { TextButton(onClick = { go() }) { Text("Go") } },
            dismissButton = { TextButton(onClick = { askPage = false }) { Text("Cancel") } },
        )
    }
}

private fun copyText(context: Context, text: String) {
    if (text.isBlank()) return
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("PDF text", text))
    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
}

/** One page: the rendered bitmap, search highlights and the selection on top, and the long-press-and-drag selection gesture. */
@Composable
private fun PdfPageView(
    engine: PdfEngine,
    index: Int,
    containerPx: Float,
    renderZoom: Float,
    selection: Selection?,
    hits: List<Hit>,
    currentHit: Hit?,
    onSelect: (Selection) -> Unit,
    onClear: () -> Unit,
    onDoubleTap: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val size = engine.sizes[index]

    // Render size: sharp for the current zoom, within sane memory limits.
    var renderW = min(containerPx * renderZoom, MAX_BITMAP_SIDE.toFloat())
    var renderH = renderW * size.height / size.width
    if (renderH > MAX_BITMAP_SIDE) {
        renderH = MAX_BITMAP_SIDE.toFloat()
        renderW = renderH * size.width / size.height
    }
    val pixels = renderW * renderH
    if (pixels > MAX_BITMAP_PIXELS) {
        val shrink = sqrt(MAX_BITMAP_PIXELS / pixels)
        renderW *= shrink
        renderH *= shrink
    }
    val rw = max(1, renderW.toInt())
    val rh = max(1, renderH.toInt())

    var shown by remember(index) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(index, rw, rh) {
        val key = "${engine.id}:$index:$rw"
        val bitmap = PageBitmaps.get(key) ?: engine.render(index, rw, rh)?.also { PageBitmaps.put(key, it) }
        if (bitmap != null) shown = bitmap
    }

    // Highlights are computed in render-pixel coordinates and drawn scaled to the page's current size.
    var selectionRects by remember(index) { mutableStateOf<List<RectF>>(emptyList()) }
    var hitRects by remember(index) { mutableStateOf<List<Pair<RectF, Boolean>>>(emptyList()) }
    LaunchedEffect(selection, rw, rh) {
        selectionRects = if (selection == null) emptyList() else engine.rects(index, selection.start, selection.length, rw, rh)
    }
    LaunchedEffect(hits, currentHit, rw, rh) {
        hitRects = hits.flatMap { hit ->
            engine.rects(index, hit.start, hit.length, rw, rh).map { it to (hit == currentHit) }
        }
    }

    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val latestRw by rememberUpdatedState(rw)
    val latestRh by rememberUpdatedState(rh)
    val latestSelection by rememberUpdatedState(selection)
    var anchorStart by remember { mutableIntStateOf(-1) }
    var anchorEnd by remember { mutableIntStateOf(-1) }

    suspend fun charAtTouch(offset: Offset): Int {
        if (boxSize.width == 0 || boxSize.height == 0) return -1
        val x = (offset.x * latestRw / boxSize.width).toInt()
        val y = (offset.y * latestRh / boxSize.height).toInt()
        return engine.charAt(index, x, y, latestRw, latestRh)
    }

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(size.width / size.height)
            .background(Color.White)
            .onSizeChanged { boxSize = it }
            .pointerInput(index) {
                detectTapGestures(
                    onTap = { if (latestSelection != null) onClear() },
                    onDoubleTap = { onDoubleTap() },
                )
            }
            .pointerInput(index) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { offset ->
                        scope.launch {
                            val char = charAtTouch(offset)
                            if (char >= 0) {
                                val (start, end) = engine.wordAround(index, char)
                                anchorStart = start
                                anchorEnd = end
                                onSelect(Selection(index, start, end))
                            } else {
                                anchorStart = -1
                            }
                        }
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val offset = change.position
                        scope.launch {
                            if (anchorStart < 0) return@launch
                            val char = charAtTouch(offset)
                            if (char >= 0) {
                                onSelect(Selection(index, min(anchorStart, char), max(anchorEnd, char)))
                            }
                        }
                    },
                )
            },
    ) {
        shown?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (selectionRects.isNotEmpty() || hitRects.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                val scale = this.size.width / rw
                hitRects.forEach { (rect, current) ->
                    drawRect(
                        color = if (current) Color(0x99FF9800) else Color(0x66FFEB3B),
                        topLeft = Offset(rect.left * scale, rect.top * scale),
                        size = Size(rect.width() * scale, rect.height() * scale),
                    )
                }
                selectionRects.forEach { rect ->
                    drawRect(
                        color = Color(0x663F7BFF),
                        topLeft = Offset(rect.left * scale, rect.top * scale),
                        size = Size(rect.width() * scale, rect.height() * scale),
                    )
                }
            }
        }
    }
}
