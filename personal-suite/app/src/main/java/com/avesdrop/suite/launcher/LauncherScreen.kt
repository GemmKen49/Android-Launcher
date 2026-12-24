package com.avesdrop.suite.launcher

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.apps.AppCatalog
import com.avesdrop.suite.core.apps.LauncherItem
import com.avesdrop.suite.core.apps.openAppInfo
import com.avesdrop.suite.core.prefs.LocalAppearance
import com.avesdrop.suite.feature.music.MusicMiniControls
import com.avesdrop.suite.core.prefs.SuitePrefs
import com.avesdrop.suite.core.registry.AppRegistry
import com.avesdrop.suite.core.search.SearchCategory
import com.avesdrop.suite.core.search.SearchEngine
import com.avesdrop.suite.core.search.SearchRegistry
import com.avesdrop.suite.core.search.SearchResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal const val DOCK_SLOTS = 8

private data class PinnedState(val keys: List<String>?)

@Composable
fun LauncherScreen(
    homeTick: Int,
    isActive: Boolean,
    isDefaultHome: Boolean,
    onRequestDefault: () -> Unit,
    onOpenSettings: () -> Unit,
    onShowMoreUsage: () -> Unit,
    widgetHost: SuiteWidgetHost,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = remember { PagerController(scope) }
    val prefs = remember { SuitePrefs.get(context) }
    val catalog = remember { AppCatalog.get(context) }

    val items by catalog.items.collectAsState()
    val hidden by prefs.hiddenApps.collectAsState(initial = emptySet())
    val widgets by prefs.widgets.collectAsState(initial = emptyList())
    val appearance = LocalAppearance.current
    val pinnedState by remember { prefs.pinnedKeys.map { PinnedState(it) } }.collectAsState(initial = null)

    // Until the user customizes the dock, the built-in apps are pinned.
    val pinnedKeys: List<String>? = pinnedState?.let { state ->
        state.keys ?: AppRegistry.entries.map { "internal:${it.id}" }
    }
    val byKey = remember(items) { items.associateBy { it.key } }
    val dock = pinnedKeys.orEmpty().mapNotNull { byKey[it] }.take(DOCK_SLOTS)
    val drawerItems = remember(items, hidden) { items.filter { it.key !in hidden } }

    fun togglePin(item: LauncherItem) {
        val keys = pinnedKeys ?: return
        when {
            item.key in keys -> scope.launch { prefs.setPinned(keys - item.key) }
            keys.size >= DOCK_SLOTS -> Toast.makeText(context, "Dock is full", Toast.LENGTH_SHORT).show()
            else -> scope.launch { prefs.setPinned(keys + item.key) }
        }
    }

    fun actionsFor(item: LauncherItem, showHide: Boolean): List<CellAction> = buildList {
        val isPinned = item.key in pinnedKeys.orEmpty()
        add(CellAction(if (isPinned) "Unpin from dock" else "Pin to dock") { togglePin(item) })
        if (showHide) add(CellAction("Hide from drawer") { scope.launch { prefs.setHidden(item.key, true) } })
        if (item is LauncherItem.Installed) add(CellAction("App info") { context.openAppInfo(item) })
    }

    fun removeWidget(id: Int) {
        if (id > 0) widgetHost.deleteAppWidgetId(id)
        scope.launch { prefs.removeWidget(id) }
    }

    val drawerVisible by remember { derivedStateOf { pager.position > 0f } }
    val statsVisible by remember { derivedStateOf { pager.position < 0f } }

    // A launcher is the root of the back stack: back only returns to the home page.
    BackHandler { }
    BackHandler(enabled = drawerVisible || statsVisible) { pager.settle(0) }

    Box(Modifier.fillMaxSize()) {
        // Pages sit side by side: [screen time] [home] [drawer]. Home slides aside as a neighbour comes in.
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = -pager.position * size.width
                    alpha = (1f - abs(pager.position)).coerceIn(0f, 1f) // fades out as a neighbour comes in
                },
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val pageHeight = maxHeight
                val containerWidthDp = maxWidth.value - 32f
                val scrollState = rememberScrollState()
                val fling = ScrollableDefaults.flingBehavior()
                val density = LocalDensity.current

                // Two vertical states: home (clock, dock) and snapped (clock in a top bar, widgets below it).
                val snap = remember { HomeSnapController(scope) }
                val homeVisible by remember { derivedStateOf { snap.progress < 1f } }
                val barVisible by remember { derivedStateOf { snap.progress > 0f } }
                val snapped by remember { derivedStateOf { snap.progress >= 1f } }
                val atHome by remember { derivedStateOf { snap.progress <= 0f } }
                val barTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + appearance.snapBarHeight.dp

                // Pressing Home closes the drawer and returns to the home state.
                LaunchedEffect(homeTick) {
                    if (homeTick > 0) {
                        pager.settle(0)
                        snap.settle(0)
                    }
                }
                // The widgets start from their top again next time.
                LaunchedEffect(atHome) { if (atHome) scrollState.scrollTo(0) }
                BackHandler(enabled = snapped && !drawerVisible && !statsVisible) { snap.settle(0) }

                Box(
                    Modifier
                        .fillMaxSize()
                        .homeScroll(snap, scrollState, fling, scope),
                ) {
                    // Widgets slide up from below and stop under the top bar; they scroll (and are clipped) inside this box.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer { translationY = (1f - snap.progress) * size.height }
                            .padding(top = barTop)
                            .verticalScroll(scrollState, enabled = false),
                    ) {
                        WidgetsSection(
                            host = widgetHost,
                            placements = widgets,
                            columns = appearance.widgetColumns,
                            gapDp = appearance.widgetGap,
                            containerWidthDp = containerWidthDp,
                            onRemove = ::removeWidget,
                            modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars),
                        )
                    }

                    if (homeVisible) {
                        HomePage(
                            height = pageHeight,
                            heightPx = with(density) { pageHeight.toPx() },
                            snap = { snap.progress },
                            active = isActive,
                            isDefaultHome = isDefaultHome,
                            dock = dock,
                            actionsFor = { actionsFor(it, showHide = false) },
                            onRequestDefault = onRequestDefault,
                            pager = pager,
                        )
                    }

                    // The clock, morphed into a bar along the top.
                    if (barVisible) {
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .fillMaxWidth()
                                .pageSwipe(pager)
                                .windowInsetsPadding(WindowInsets.statusBars)
                                .graphicsLayer {
                                    alpha = ((snap.progress - 0.4f) / 0.6f).coerceIn(0f, 1f)
                                    translationY = (snap.progress - 1f) * 12.dp.toPx()
                                    compositingStrategy = CompositingStrategy.ModulateAlpha
                                },
                        ) {
                            SnappedClockBar(active = isActive)
                        }
                    }
                }
            }
        }

        if (drawerVisible) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = (1f - pager.position) * size.width
                        alpha = pager.position.coerceIn(0f, 1f)
                    },
            ) {
                Drawer(
                    pager = pager,
                    items = drawerItems,
                    actionsFor = { actionsFor(it, showHide = true) },
                    onOpenSettings = onOpenSettings,
                )
            }
        }

        if (statsVisible) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = (-1f - pager.position) * size.width
                        alpha = (-pager.position).coerceIn(0f, 1f)
                    },
            ) {
                StatsPage(displayed = isActive, pager = pager, onShowMore = onShowMoreUsage)
            }
        }
    }
}

/**
 * First screen: clock, date and dock. Swipe left brings in the drawer, right brings in screen time; both follow the finger.
 * [snap] (0 = home, 1 = snapped) fades the dock and music strip out and moves the clock up toward the top bar.
 */
@Composable
private fun HomePage(
    height: Dp,
    heightPx: Float,
    snap: () -> Float,
    active: Boolean,
    isDefaultHome: Boolean,
    dock: List<LauncherItem>,
    actionsFor: (LauncherItem) -> List<CellAction>,
    onRequestDefault: () -> Unit,
    pager: PagerController,
) {
    val appearance = LocalAppearance.current
    val density = LocalDensity.current

    // Where the big clock sits and where the top-bar clock will be, so the clock can travel between them.
    val topInset = WindowInsets.systemBars.getTop(density)
    val usable = heightPx - topInset - WindowInsets.systemBars.getBottom(density)
    val clockCenterY = topInset + usable * (1f + appearance.clockVerticalBias) / 2f
    val barCenterY = WindowInsets.statusBars.getTop(density) + with(density) { appearance.snapBarHeight.dp.toPx() } / 2f

    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .pageSwipe(pager)
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        if (!isDefaultHome) {
            Text(
                text = "Tap to set as default launcher",
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .clickable(onClick = onRequestDefault)
                    .padding(8.dp),
            )
        }

        StackedClock(
            active = active,
            modifier = Modifier
                .align(BiasAlignment(0f, appearance.clockVerticalBias))
                .graphicsLayer {
                    // ModulateAlpha: no offscreen layer, so the tall digits are not clipped while fading.
                    val s = snap()
                    val scale = 1f - 0.7f * s
                    scaleX = scale
                    scaleY = scale
                    translationY = (barCenterY - clockCenterY) * s
                    alpha = (1f - s * 1.6f).coerceIn(0f, 1f)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                },
        )

        // What is playing in Music (nothing is shown while the queue is empty), at the height chosen in Settings.
        MusicMiniControls(
            Modifier
                .align(Alignment.TopCenter)
                .offset(y = (height - 120.dp).coerceAtLeast(0.dp) * (appearance.musicStripY / 100f))
                .padding(horizontal = 24.dp)
                .graphicsLayer {
                    alpha = (1f - snap() * 2f).coerceIn(0f, 1f)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                },
        )

        if (dock.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 16.dp)
                    .graphicsLayer {
                        // The dock fades out and drops a little as the home screen snaps away.
                        alpha = (1f - snap() * 2f).coerceIn(0f, 1f)
                        translationY = snap() * 24.dp.toPx()
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                dock.forEach { item ->
                    AppCell(item = item, style = CellStyle.Dock, actions = actionsFor(item))
                }
            }
        }
    }
}

/**
 * All apps as translucent cards (column count from settings), with an A-Z scroller on the right
 * and search at the bottom. Search mode (bar focused, text typed or a filter chosen) replaces the
 * grid with results. Swipe right (or Back) closes the drawer; Back first leaves search mode.
 */
@Composable
private fun Drawer(
    pager: PagerController,
    items: List<LauncherItem>,
    actionsFor: (LauncherItem) -> List<CellAction>,
    onOpenSettings: () -> Unit,
) {
    val appearance = LocalAppearance.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var query by remember { mutableStateOf("") }
    var filters by remember { mutableStateOf(emptySet<SearchCategory>()) }
    var focused by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var activeLetter by remember { mutableStateOf<Char?>(null) }
    val gridState = rememberLazyGridState()
    val searching = focused || query.isNotEmpty() || filters.isNotEmpty()

    val results by produceState(emptyList<SearchResult>(), query, filters, searching) {
        if (!searching) {
            value = emptyList()
            return@produceState
        }
        if (query.isNotEmpty()) delay(120)
        value = SearchEngine.search(query, filters)
    }

    fun exitSearch() {
        query = ""
        filters = emptySet()
        focusManager.clearFocus()
    }

    BackHandler(enabled = searching) { exitSearch() }

    // Section letters for the A-Z scroller (the list is sorted by label).
    val sections = remember(items) { items.map { sectionLetter(it.label) } }
    val letters = remember(sections) { sections.distinct() }
    val firstIndex = remember(sections, letters) { letters.associateWith { sections.indexOf(it) } }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = appearance.drawerScrim))
            .pageSwipe(pager),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.ime)),
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (searching) {
                    if (query.isNotEmpty() && results.isEmpty()) {
                        Text(
                            text = "No results",
                            color = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(results, key = { it.key }) { result ->
                            SearchResultCard(
                                result = result,
                                actions = result.item?.let(actionsFor).orEmpty(),
                                onOpened = { pager.settle(0) },
                            )
                        }
                    }
                } else {
                    Row(Modifier.fillMaxSize()) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(appearance.drawerColumns.coerceAtLeast(1)),
                            contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 4.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            items(items, key = { it.key }) { item ->
                                // While dragging the A-Z scroller, apps outside the chosen letter fade back.
                                val dim by animateFloatAsState(
                                    targetValue = if (activeLetter == null || sectionLetter(item.label) == activeLetter) 1f else 0.25f,
                                    label = "dim",
                                )
                                AppCell(
                                    item = item,
                                    style = CellStyle.Card,
                                    actions = actionsFor(item),
                                    modifier = Modifier.alpha(dim),
                                    onLaunched = { pager.settle(0) },
                                )
                            }
                        }
                        AlphabetScroller(
                            letters = letters,
                            active = activeLetter,
                            onActiveChange = { letter ->
                                if (letter != activeLetter) {
                                    activeLetter = letter
                                    letter?.let { firstIndex[it] }?.let { index ->
                                        scope.launch { gridState.scrollToItem(index) }
                                    }
                                }
                            },
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
            }

            if (searching) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(SearchCategory.entries) { category ->
                        FilterChip(
                            selected = category in filters,
                            enabled = SearchRegistry.isAvailable(category),
                            onClick = {
                                filters = if (category in filters) filters - category else filters + category
                            },
                            label = { Text(category.label) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp)
                    .height(52.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(cardColor())
                    .padding(start = 20.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                    cursorBrush = SolidColor(Color.White),
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { focused = it.isFocused },
                    decorationBox = { innerTextField ->
                        Box {
                            if (query.isEmpty()) {
                                Text(
                                    text = "Search",
                                    color = Color.White.copy(alpha = 0.6f),
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                if (searching) {
                    Text(
                        text = "Clear",
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier
                            .clickable(onClick = ::exitSearch)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                // Settings live here, like Kvaesitso's search bar menu.
                Box {
                    Text(
                        text = "⋮",
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .clickable { menuOpen = true }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Settings") },
                            onClick = {
                                menuOpen = false
                                onOpenSettings()
                            },
                        )
                    }
                }
            }
        }
    }
}
