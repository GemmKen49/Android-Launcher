package com.avesdrop.suite.feature.documents

import com.avesdrop.suite.core.R as CoreR
import androidx.compose.foundation.shape.CircleShape
import com.avesdrop.suite.core.design.IconAction
import kotlinx.coroutines.CancellationException
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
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
internal fun PdfViewer(
    file: File,
    startPage: Int,
    onPageChanged: (Int) -> Unit,
    fullScreen: Boolean,
    onFullScreen: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember(file.path) { mutableStateOf(false) }
    var locked by remember(file.path) { mutableStateOf<PdfOpening.Locked?>(null) }
    var password by remember(file.path) { mutableStateOf(PdfPasswords[file.path]) }
    var attempt by remember(file.path) { mutableIntStateOf(0) } // the same wrong password typed again still retries
    val engine by produceState<PdfEngine?>(null, file.path, attempt) {
        when (val opened = PdfEngine.open(context, file, password)) {
            is PdfOpening.Ready -> {
                password?.let { PdfPasswords[file.path] = it }
                locked = null
                value = opened.engine
            }
            is PdfOpening.Locked -> locked = opened
            PdfOpening.Failed -> failed = true
        }
    }
    DisposableEffect(engine) {
        val current = engine
        onDispose { current?.close() }
    }

    val pdf = engine
    if (pdf == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val asking = locked
            if (asking != null) {
                LockedPdf(wrong = asking.wrong, onSubmit = {
                    password = it
                    locked = null
                    attempt++
                })
            } else if (failed) {
                Text(
                    text = if (file.exists()) "Can't open this PDF (it may be damaged)" else "File not found",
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
    var selecting by remember { mutableStateOf(false) } // a finger is on the text or on a selection handle
    val place = remember { SelectionPlace() }

    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<Hit>>(emptyList()) }
    var hitIndex by remember { mutableIntStateOf(0) }
    var searchRunning by remember { mutableStateOf(false) }
    var searchProgress by remember { mutableIntStateOf(0) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var askPage by remember { mutableStateOf(false) }
    var askCopy by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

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

    BackHandler(enabled = fullScreen) { onFullScreen(false) }
    BackHandler(enabled = selection != null) { selection = null }
    // The selected words, once read; the menu waits until the finger is lifted.
    val picked by produceState<Pair<Selection, String>?>(null, selection) {
        val current = selection
        value = if (current == null) null else current to pdf.substring(current.page, current.start, current.length)
    }
    picked?.takeIf { it.first == selection && !selecting && it.second.isNotBlank() }?.let { (chosen, text) ->
        SelectionMenu(
            text = text,
            place = place,
            moved = { listOf(place.version, zoom, offsetX, offsetY, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) },
            onCopy = {
                copyText(context, text)
                selection = null
            },
            onShare = {
                shareText(context, text)
                selection = null
            },
            onSelectAll = {
                scope.launch {
                    val length = pdf.pageText(chosen.page).length
                    if (length > 0) selection = Selection(chosen.page, 0, length - 1)
                }
            },
            onFind = {
                query = text.trim()
                selection = null
                searching = true
                runSearch(query)
            },
            onDismiss = { selection = null },
        )
    }

    Column(modifier.fillMaxSize()) {
        // Toolbar: search, or the plain page bar. Full screen keeps only the search one.
        if (!fullScreen || searching) Surface(tonalElevation = 2.dp) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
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
                        if (saving) {
                            CircularProgressIndicator(Modifier.padding(horizontal = 12.dp).size(24.dp))
                        } else {
                            IconAction(
                                if (password != null) CoreR.drawable.ic_s_lock_open else CoreR.drawable.ic_s_lock,
                                if (password != null) "Save an unlocked copy" else "Protect with a password",
                            ) { askCopy = true }
                        }
                        IconAction(CoreR.drawable.ic_s_fullscreen, "Full screen") { onFullScreen(true) }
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
                    isZoomed = { zoom > 1.01f && !selecting }, // dragging over text selects, it does not pan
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
                        place = place,
                        hasSelection = { selection != null },
                        isSelecting = { selecting },
                        onSelecting = { selecting = it },
                        onSelect = { selection = it },
                        onClear = { selection = null },
                        onDoubleTap = { zoomAboutCentre(if (zoom > 1.05f) 1f else 2.5f) },
                    )
                }
            }
            if (fullScreen) {
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    IconAction(CoreR.drawable.ic_s_fullscreen_exit, "Leave full screen") { onFullScreen(false) }
                }
            }
        }
    }

    if (askCopy) {
        PdfCopyDialog(
            locked = password != null,
            onSave = { newPassword ->
                askCopy = false
                saving = true
                val current = password.orEmpty()
                scope.launch {
                    val message = try {
                        val saved = if (newPassword == null) {
                            PdfSecurity.unlockedCopy(context, file, current)
                        } else {
                            PdfSecurity.protectedCopy(context, file, current, newPassword)
                        }
                        "Saved ${saved.name}. The original is kept."
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "Couldn't save the copy: ${e.message}"
                    } catch (e: OutOfMemoryError) {
                        "Not enough memory for this document"
                    }
                    saving = false
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            },
            onDismiss = { askCopy = false },
        )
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
    place: SelectionPlace,
    hasSelection: () -> Boolean,
    isSelecting: () -> Boolean,
    onSelecting: (Boolean) -> Unit,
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
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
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
            .onGloballyPositioned { coordinates = it }
            .pointerInput(index) {
                detectTapGestures(
                    onTap = { if (hasSelection()) onClear() },
                    onDoubleTap = { onDoubleTap() },
                )
            }
            .pointerInput(index) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { offset ->
                        if (isSelecting()) return@detectDragGesturesAfterLongPress // a handle is being held
                        onSelecting(true)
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
                    onDragEnd = { onSelecting(false) },
                    onDragCancel = { onSelecting(false) },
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

        if (selection != null && selectionRects.isNotEmpty() && boxSize.width > 0) {
            val scale = boxSize.width.toFloat() / rw
            val first = selectionRects.first()
            val last = selectionRects.last()
            SideEffect {
                place.update(
                    coordinates,
                    androidx.compose.ui.geometry.Rect(
                        selectionRects.minOf { it.left } * scale, first.top * scale,
                        selectionRects.maxOf { it.right } * scale, last.bottom * scale,
                    ),
                )
            }
            listOf(true, false).forEach { atStart ->
                val line = if (atStart) first else last
                SelectionHandle(
                    point = Offset((if (atStart) line.left else line.right) * scale, line.bottom * scale),
                    lineHeight = line.height() * scale,
                    zoom = renderZoom,
                    onHold = onSelecting,
                    // The other end stays where it was when the drag began.
                    anchor = { latestSelection?.let { if (atStart) it.end else it.start } ?: -1 },
                    onDragTo = { at, fixed ->
                        val char = charAtTouch(at)
                        if (char >= 0) onSelect(Selection(index, min(fixed, char), max(fixed, char)))
                    },
                )
            }
        }
    }
}

/** A drop under one end of the selection; dragging it moves that end. */
@Composable
private fun SelectionHandle(
    point: Offset,
    lineHeight: Float,
    zoom: Float,
    anchor: () -> Int,
    onHold: (Boolean) -> Unit,
    onDragTo: suspend (Offset, Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // The page is magnified when zoomed in; the handle stays the same size under the finger.
    val size = 32.dp / zoom.coerceAtLeast(1f)
    val half = with(LocalDensity.current) { size.toPx() / 2f }
    val latestPoint by rememberUpdatedState(point)
    val latestLine by rememberUpdatedState(lineHeight)
    val latestAnchor by rememberUpdatedState(anchor)
    val latestDrag by rememberUpdatedState(onDragTo)
    val latestHold by rememberUpdatedState(onHold)
    val color = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier
            .offset { IntOffset((point.x - half).roundToInt(), point.y.roundToInt()) }
            .size(size)
            .pointerInput(Unit) {
                var job: Job? = null
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val fixed = latestAnchor()
                    // The text the finger means is on the line above the handle, not under the finger.
                    var target = Offset(latestPoint.x, latestPoint.y - latestLine / 2f)
                    latestHold(true)
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            target += change.positionChange()
                            change.consume()
                            if (fixed >= 0) {
                                val at = target
                                job?.cancel()
                                job = scope.launch { latestDrag(at, fixed) }
                            }
                        }
                    } finally {
                        latestHold(false)
                    }
                }
            },
    ) {
        drawCircle(color, radius = this.size.minDimension / 4f, center = Offset(this.size.width / 2f, this.size.minDimension / 4f))
    }
}
