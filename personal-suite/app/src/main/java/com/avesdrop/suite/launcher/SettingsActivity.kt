package com.avesdrop.suite.launcher

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.apps.AppCatalog
import com.avesdrop.suite.core.apps.LauncherItem
import com.avesdrop.suite.core.design.SuiteTheme
import com.avesdrop.suite.core.prefs.Appearance
import com.avesdrop.suite.core.prefs.FilesPrefs
import com.avesdrop.suite.core.prefs.LocalAppearance
import com.avesdrop.suite.core.prefs.NameTruncation
import com.avesdrop.suite.core.prefs.RAINROUTE_WIDGET_ID
import com.avesdrop.suite.core.prefs.SortBy
import kotlinx.coroutines.flow.map
import com.avesdrop.suite.core.registry.AppRegistry
import com.avesdrop.suite.core.prefs.SuitePrefs
import com.avesdrop.suite.core.prefs.WorkspacePrefs
import com.avesdrop.suite.core.prefs.ThemeMode
import com.avesdrop.suite.core.prefs.WidgetPlacement
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class SettingsActivity : ComponentActivity() {

    private var isHomeApp by mutableStateOf(false)
    private val scope = MainScope()
    private lateinit var widgetHost: SuiteWidgetHost
    private var pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        isHomeApp = holdsHomeRole()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        widgetHost = SuiteWidgetHost(applicationContext)
        setContent {
            SuiteTheme {
                SettingsScreen(
                    isDefaultHome = isHomeApp,
                    onRequestDefault = { homeRoleIntent()?.let { roleLauncher.launch(it) } },
                    onOpenDefaultAppsSettings = { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) },
                    widgetHost = widgetHost,
                    onAddWidget = ::startAddWidget,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        widgetHost.startListening() // keeps the widget previews live
    }

    override fun onStop() {
        widgetHost.stopListening()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        isHomeApp = holdsHomeRole()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // --- Adding a widget: allocate id -> bind (user consent) -> configure (if needed) -> save ---

    private fun startAddWidget(info: AppWidgetProviderInfo) {
        val id = widgetHost.allocateAppWidgetId()
        pendingWidgetId = id
        if (AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(id, info.provider)) {
            onWidgetBound(id)
        } else {
            val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_BIND)
        }
    }

    private fun onWidgetBound(id: Int) {
        val info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id)
        if (info?.configure != null) {
            widgetHost.startAppWidgetConfigureActivityForResult(this, id, 0, REQUEST_CONFIGURE, null)
        } else {
            commitWidget(id)
        }
    }

    private fun commitWidget(id: Int) {
        pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
        scope.launch { SuitePrefs.get(applicationContext).addWidget(id) }
    }

    private fun cancelPendingWidget() {
        if (pendingWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            widgetHost.deleteAppWidgetId(pendingWidgetId)
            pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val id = pendingWidgetId
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
        when (requestCode) {
            REQUEST_BIND -> if (resultCode == RESULT_OK) onWidgetBound(id) else cancelPendingWidget()
            REQUEST_CONFIGURE -> if (resultCode == RESULT_OK) commitWidget(id) else cancelPendingWidget()
        }
    }

    private companion object {
        const val REQUEST_BIND = 1
        const val REQUEST_CONFIGURE = 2
    }
}

private enum class SettingsTab(val label: String, val summary: String) {
    General("General", "Default launcher, theme, reset"),
    Launcher("Launcher", "Wallpaper, clock, dock, app drawer, widgets, hidden apps"),
    File("Files", "Hidden files, sorting, names, double tap"),
    Gallery("Images", "Photo grid, viewing"),
    Videos("Videos", "Autoplay, rotation, subtitles, skip step"),
    Music("Music", "Home screen player, lyrics size"),
    Workspace("Workspace", "Video picker"),
    Document("Documents", "Nothing to set yet"),
    Terminal("Terminal", "Nothing to set yet"),
}

private enum class LauncherPage(val label: String, val summary: String) {
    Clock("Clock", "Font, size, digit width, spacing, position"),
    Dock("Dock", "Icon size, apps and their order"),
    Drawer("App drawer", "Columns, cards, dimming"),
    Widgets("Widgets", "Add, columns, sizes"),
    Hidden("Hidden apps", "Apps hidden from the drawer"),
}

/**
 * Edits an [Appearance] draft. [edit] changes the draft only (previews update live while dragging);
 * [commit] saves it; [set] does both.
 */
private class Editor(
    private val read: () -> Appearance,
    private val write: (Appearance) -> Unit,
    private val save: () -> Unit,
) {
    val draft: Appearance get() = read()
    fun edit(change: Appearance.() -> Appearance) = write(read().change())
    fun commit() = save()
    fun set(change: Appearance.() -> Appearance) {
        edit(change)
        save()
    }
}

@Composable
private fun SettingsScreen(
    isDefaultHome: Boolean,
    onRequestDefault: () -> Unit,
    onOpenDefaultAppsSettings: () -> Unit,
    widgetHost: SuiteWidgetHost,
    onAddWidget: (AppWidgetProviderInfo) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }

    val saved by prefs.appearance.collectAsState(initial = Appearance())
    var draft by remember { mutableStateOf(saved) }
    LaunchedEffect(saved) { draft = saved }
    val editor = remember {
        Editor(
            read = { draft },
            write = { draft = it },
            save = { scope.launch { prefs.setAppearance(draft) } },
        )
    }

    var tab by rememberSaveable { mutableStateOf<SettingsTab?>(null) } // null is the list of folders
    var page by rememberSaveable { mutableStateOf<LauncherPage?>(null) }

    BackHandler(enabled = tab != null) {
        if (page != null) page = null else tab = null
    }

    Scaffold { padding ->
        Column(Modifier.padding(padding)) {
            val open = tab
            // The pages inside Launcher have headers of their own.
            if (open == null) {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 4.dp),
                )
            } else if (open != SettingsTab.Launcher || page == null) {
                Box(Modifier.padding(start = 24.dp, top = 12.dp, bottom = 4.dp)) { DetailHeader(open.label) { tab = null } }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    SettingsTab.General -> GeneralPage(isDefaultHome, onRequestDefault, onOpenDefaultAppsSettings, editor)
                    SettingsTab.Launcher -> LauncherSettings(page, { page = it }, editor, widgetHost, onAddWidget)
                    SettingsTab.File -> FilePage()
                    SettingsTab.Gallery -> GalleryPage(editor)
                    SettingsTab.Videos -> VideosPage(editor)
                    SettingsTab.Music -> MusicPage(editor)
                    SettingsTab.Workspace -> WorkspacePage()
                    SettingsTab.Document, SettingsTab.Terminal -> PlaceholderPage(tab?.label.orEmpty())
                    null -> FolderList { tab = it }
                }
            }
        }
    }
}

@Composable
private fun FolderList(onOpen: (SettingsTab) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)) {
        items(SettingsTab.entries) { entry -> FolderRow(entry.label, entry.summary) { onOpen(entry) } }
    }
}

/** A line that opens something: its name, what is inside, and an arrow. */
@Composable
private fun FolderRow(label: String, summary: String, onClick: () -> Unit) {
    Column {
        Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text("›", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider()
    }
}

// ---------------- small building blocks ----------------

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun DetailHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "‹",
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier
                .clickable(onClick = onBack)
                .padding(end = 14.dp, top = 4.dp, bottom = 4.dp),
        )
        Text(title, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** [onChange] runs while dragging (live preview); [onCommit] when the finger lifts (save). */
@Composable
private fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    display: (Float) -> String,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
    steps: Int = 0,
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label)
            Text(display(value), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = value.coerceIn(range),
            onValueChange = onChange,
            onValueChangeFinished = onCommit,
            valueRange = range,
            steps = steps,
        )
    }
}

// ---------------- previews ----------------

@Composable
private fun PreviewBox(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF4A5A7A), Color(0xFF2B2F45)))),
        content = content,
    )
}

/** Shows [content] but swallows touches, so previews never launch apps. */
@Composable
private fun NonInteractive(content: @Composable () -> Unit) {
    Box {
        content()
        Box(Modifier.matchParentSize().pointerInput(Unit) {})
    }
}

@Composable
private fun rememberSampleItems(): List<LauncherItem> {
    val context = LocalContext.current
    val items by remember { AppCatalog.get(context).items }.collectAsState()
    return items.take(6)
}

private class SavedDock(val keys: List<String>?)

/** The apps really in the dock, in order, so the previews follow every change made to it. */
@Composable
private fun rememberDockItems(): List<LauncherItem> {
    val context = LocalContext.current
    val items by remember { AppCatalog.get(context).items }.collectAsState()
    val stored by remember { SuitePrefs.get(context).pinnedKeys.map { SavedDock(it) } }.collectAsState(initial = null)
    val current = stored ?: return emptyList()
    val byKey = remember(items) { items.associateBy { it.key } }
    return (current.keys ?: AppRegistry.entries.map { "internal:${it.id}" }).mapNotNull { byKey[it] }.take(DOCK_SLOTS)
}

/**
 * The home screen at the real screen ratio, scaled down inside a bordered frame, so the clock's vertical
 * position is visible. An example dock sits at the bottom and follows the dock icon size.
 */
@Composable
private fun HomePreview(a: Appearance) {
    val context = LocalContext.current
    val dock = rememberDockItems()
    val metrics = context.resources.displayMetrics
    val screenWidthDp = metrics.widthPixels / metrics.density
    val screenHeightDp = metrics.heightPixels / metrics.density
    val frameWidth = 200.dp
    val scale = frameWidth.value / screenWidthDp
    val frameHeight = (screenHeightDp * scale).dp
    val shape = RoundedCornerShape(20.dp)

    CompositionLocalProvider(LocalAppearance provides a) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(frameWidth, frameHeight)
                    .clip(shape)
                    .background(Brush.verticalGradient(listOf(Color(0xFF4A5A7A), Color(0xFF2B2F45))))
                    .border(2.dp, MaterialTheme.colorScheme.outline, shape),
            ) {
                NonInteractive {
                    // Lay the page out at full screen size, then shrink it into the frame.
                    Box(
                        Modifier
                            .layout { measurable, constraints ->
                                val placeable = measurable.measure(
                                    Constraints.fixed(screenWidthDp.dp.roundToPx(), screenHeightDp.dp.roundToPx())
                                )
                                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
                            }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                transformOrigin = TransformOrigin(0f, 0f)
                            },
                    ) {
                        // Roughly the real status bar and navigation bar, so the position matches the home screen.
                        Box(Modifier.fillMaxSize().padding(top = 32.dp, bottom = 32.dp)) {
                            StackedClock(
                                active = true,
                                modifier = Modifier.align(BiasAlignment(0f, a.clockVerticalBias)),
                            )
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(bottom = 16.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                dock.forEach { key(it.key) { AppCell(item = it, style = CellStyle.Dock) } }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockPreview(a: Appearance) {
    val dock = rememberDockItems()
    CompositionLocalProvider(LocalAppearance provides a) {
        PreviewBox {
            NonInteractive {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    dock.forEach { key(it.key) { AppCell(item = it, style = CellStyle.Dock) } }
                }
            }
        }
    }
}

/** The top bar of the snapped home screen, live: follows the seconds, date and height settings. */
@Composable
private fun SnappedBarPreview(a: Appearance) {
    CompositionLocalProvider(LocalAppearance provides a) {
        PreviewBox {
            NonInteractive { SnappedClockBar(active = true) }
        }
    }
}

@Composable
private fun DrawerPreview(a: Appearance) {
    val samples = rememberSampleItems()
    val columns = a.drawerColumns.coerceAtLeast(1)
    CompositionLocalProvider(LocalAppearance provides a) {
        PreviewBox {
            Box(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = a.drawerScrim))) {
                NonInteractive {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        samples.chunked(columns).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { item ->
                                    AppCell(
                                        item = item,
                                        style = CellStyle.Card,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Where the widgets will sit, using the same grid, spans and limits as the home screen. */
@Composable
private fun WidgetsPreview(slots: List<WidgetSlot>, a: Appearance, containerDp: Float, host: SuiteWidgetHost) {
    PreviewBox {
        NonInteractive {
            if (slots.isEmpty()) {
                Text(
                    text = "Added widgets appear here, live",
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.padding(24.dp),
                )
            } else {
                WidgetGrid(
                    slots = slots,
                    columns = a.widgetColumns,
                    gap = a.widgetGap.dp,
                    containerWidth = containerDp.dp,
                ) { slot, width ->
                    // The real widgets, as they will look on the home screen.
                    HostedWidget(host, slot, width)
                }
            }
        }
    }
}

// ---------------- General ----------------

@Composable
private fun GeneralPage(
    isDefaultHome: Boolean,
    onRequestDefault: () -> Unit,
    onOpenDefaultAppsSettings: () -> Unit,
    editor: Editor,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }
    val themeMode by prefs.themeMode.collectAsState(initial = ThemeMode.System)
    val a = editor.draft

    LazyColumn(
        contentPadding = PaddingValues(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SectionTitle("Default launcher") }
        item { Text(if (isDefaultHome) "This app is your home app." else "This app is not your home app yet.") }
        if (!isDefaultHome) {
            item { Button(onClick = onRequestDefault) { Text("Set as default launcher") } }
            item { TextButton(onClick = onOpenDefaultAppsSettings) { Text("Open default apps settings") } }
        }

        item { SectionTitle("Theme") }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = themeMode == mode,
                        onClick = { scope.launch { prefs.setThemeMode(mode) } },
                        label = { Text(mode.name) },
                    )
                }
            }
        }
        item {
            SwitchRow("Dynamic colors (from wallpaper)", a.dynamicColor) { editor.set { copy(dynamicColor = it) } }
        }

        item { SectionTitle("Reset") }
        item {
            OutlinedButton(onClick = { editor.set { Appearance() } }) { Text("Reset all appearance settings") }
        }
    }
}

// ---------------- Launcher ----------------

@Composable
private fun LauncherSettings(
    page: LauncherPage?,
    onPage: (LauncherPage?) -> Unit,
    editor: Editor,
    widgetHost: SuiteWidgetHost,
    onAddWidget: (AppWidgetProviderInfo) -> Unit,
) {
    when (page) {
        null -> {
            val context = LocalContext.current
            LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)) {
                item {
                    FolderRow("Wallpaper", "Change the home screen wallpaper") {
                        // Android's own picker, with whichever wallpaper apps are installed.
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), "Change wallpaper"))
                    }
                }
                items(LauncherPage.entries) { entry -> FolderRow(entry.label, entry.summary) { onPage(entry) } }
            }
        }
        LauncherPage.Clock -> ClockPage(editor) { onPage(null) }
        LauncherPage.Dock -> DockPage(editor) { onPage(null) }
        LauncherPage.Drawer -> DrawerPage(editor) { onPage(null) }
        LauncherPage.Widgets -> WidgetsPage(editor, widgetHost, onAddWidget) { onPage(null) }
        LauncherPage.Hidden -> HiddenPage { onPage(null) }
    }
}

@Composable
private fun ClockPage(editor: Editor, onBack: () -> Unit) {
    val a = editor.draft
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { DetailHeader("Clock", onBack) }
        item { HomePreview(a) }
        item {
            SwitchRow("Fixed digit positions (monospace)", a.clockMonospace) { editor.set { copy(clockMonospace = it) } }
        }
        if (a.clockMonospace) {
            item {
                SliderRow(
                    "Digit width", a.clockDigitWidth, 0.45f..0.9f, { "%.2f".format(it) },
                    { v -> editor.edit { copy(clockDigitWidth = v) } }, editor::commit,
                )
            }
        }
        item {
            SliderRow(
                "Size", a.clockSize, 40f..120f, { "${it.roundToInt()} sp" },
                { v -> editor.edit { copy(clockSize = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Gap between hours, minutes and seconds", a.clockLineGap, 0f..60f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(clockLineGap = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Seconds size", a.clockSecondsScale, 0.3f..1f, { "${(it * 100).roundToInt()}%" },
                { v -> editor.edit { copy(clockSecondsScale = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Vertical position", a.clockVerticalBias, -0.6f..0.9f, { "%.2f".format(it) },
                { v -> editor.edit { copy(clockVerticalBias = v) } }, editor::commit,
            )
        }
        item { SwitchRow("Show seconds", a.clockShowSeconds) { editor.set { copy(clockShowSeconds = it) } } }
        item { SwitchRow("Show date", a.clockShowDate) { editor.set { copy(clockShowDate = it) } } }
    }
}

@Composable
private fun DockPage(editor: Editor, onBack: () -> Unit) {
    val a = editor.draft
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { DetailHeader("Dock", onBack) }
        item { DockPreview(a) }
        item {
            SliderRow(
                "Icon size", a.dockIconSize, 32f..64f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(dockIconSize = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Corner rounding (all app icons)", a.iconCorner, 0f..50f,
                { if (it.roundToInt() >= 50) "Circle" else "${it.roundToInt()}%" },
                { v -> editor.edit { copy(iconCorner = v) } }, editor::commit,
            )
        }
        item { SectionTitle("Apps in the dock") }
        item { DockEditor() }
    }
}

@Composable
private fun DrawerPage(editor: Editor, onBack: () -> Unit) {
    val a = editor.draft
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { DetailHeader("App drawer", onBack) }
        item { DrawerPreview(a) }
        item {
            SliderRow(
                "Columns", a.drawerColumns.toFloat(), 1f..4f, { it.roundToInt().toString() },
                { v -> editor.edit { copy(drawerColumns = v.roundToInt()) } }, editor::commit, steps = 2,
            )
        }
        item {
            SliderRow(
                "Icon size", a.drawerIconSize, 28f..56f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(drawerIconSize = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Corner rounding (all app icons)", a.iconCorner, 0f..50f,
                { if (it.roundToInt() >= 50) "Circle" else "${it.roundToInt()}%" },
                { v -> editor.edit { copy(iconCorner = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Card opacity", a.cardOpacity, 0.2f..1f, { "${(it * 100).roundToInt()}%" },
                { v -> editor.edit { copy(cardOpacity = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Card corner radius", a.cardCornerRadius, 0f..28f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(cardCornerRadius = v) } }, editor::commit,
            )
        }
        item {
            SliderRow(
                "Background dimming", a.drawerScrim, 0f..0.9f, { "${(it * 100).roundToInt()}%" },
                { v -> editor.edit { copy(drawerScrim = v) } }, editor::commit,
            )
        }
    }
}

@Composable
private fun WidgetsPage(
    editor: Editor,
    widgetHost: SuiteWidgetHost,
    onAddWidget: (AppWidgetProviderInfo) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }
    val placements by prefs.widgets.collectAsState(initial = emptyList())
    val a = editor.draft
    // Same container width as the home screen (screen width minus 16dp padding each side).
    val containerDp = LocalConfiguration.current.screenWidthDp - 32f
    val slots = remember(placements, a.widgetColumns, a.widgetGap, containerDp) {
        resolveSlots(context, placements, a.widgetColumns, containerDp, a.widgetGap)
    }
    var showPicker by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { DetailHeader("Widgets", onBack) }
        item { SectionTitle("Clock when snapped (swipe up on home)") }
        item { SnappedBarPreview(a) }
        item { SwitchRow("Show seconds", a.snapShowSeconds) { editor.set { copy(snapShowSeconds = it) } } }
        item { SwitchRow("Show day and date", a.snapShowDate) { editor.set { copy(snapShowDate = it) } } }
        item {
            SliderRow(
                "Bar height", a.snapBarHeight, 40f..96f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(snapBarHeight = v) } }, editor::commit,
            )
        }
        item { SectionTitle("Widgets") }
        item { WidgetsPreview(slots, a, containerDp, widgetHost) }
        item { Button(onClick = { showPicker = true }) { Text("Add widgets") } }
        item {
            SliderRow(
                "Columns", a.widgetColumns.toFloat(), 1f..4f, { it.roundToInt().toString() },
                { v -> editor.edit { copy(widgetColumns = v.roundToInt()) } }, editor::commit, steps = 2,
            )
        }
        item {
            Text(
                text = "Several widgets share a row when they fit. Each widget's own limits decide how few columns it can use.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            SliderRow(
                "Gap", a.widgetGap, 0f..24f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(widgetGap = v) } }, editor::commit,
            )
        }

        item { SectionTitle("Placed widgets") }
        if (slots.isEmpty()) item { Text("No widgets yet.") }
        items(slots, key = { it.placement.id }) { slot ->
            WidgetSettingsRow(
                slot = slot,
                a = a,
                containerDp = containerDp,
                onUpdate = { placement -> scope.launch { prefs.updateWidget(placement) } },
                onRemove = {
                    if (!slot.builtin) widgetHost.deleteAppWidgetId(slot.placement.id)
                    scope.launch { prefs.removeWidget(slot.placement.id) }
                },
            )
        }
    }

    if (showPicker) {
        WidgetPickerDialog(
            onPick = { info ->
                showPicker = false
                onAddWidget(info)
            },
            onPickRainRoute = {
                showPicker = false
                scope.launch { prefs.addBuiltinWidget(RAINROUTE_WIDGET_ID) }
            },
            onDismiss = { showPicker = false },
        )
    }
}

/** Per-widget size settings, limited to what that widget supports at the current column count. */
@Composable
private fun WidgetSettingsRow(
    slot: WidgetSlot,
    a: Appearance,
    containerDp: Float,
    onUpdate: (WidgetPlacement) -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val info = slot.info
    val label = if (slot.builtin) "RainRoute weather" else info?.loadLabel(context.packageManager) ?: "Unavailable widget"

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onRemove) { Text("Remove") }
        }
        if (slot.builtin) {
            // The launcher draws this one, so it can take any size within the grid.
            if (a.widgetColumns > 1) {
                var span by remember(slot.span) { mutableFloatStateOf(slot.span.toFloat()) }
                SliderRow(
                    label = "Columns",
                    value = span,
                    range = 1f..a.widgetColumns.toFloat(),
                    display = { "${it.roundToInt()} of ${a.widgetColumns}" },
                    onChange = { span = it },
                    onCommit = { onUpdate(slot.placement.copy(span = span.roundToInt())) },
                    steps = a.widgetColumns - 2,
                )
            }
            var height by remember(slot.height) { mutableFloatStateOf(slot.height.value) }
            SliderRow(
                label = "Height",
                value = height,
                range = BUILTIN_HEIGHTS.first.toFloat()..BUILTIN_HEIGHTS.last.toFloat(),
                display = { "${it.roundToInt()} dp" },
                onChange = { height = it },
                onCommit = { onUpdate(slot.placement.copy(heightDp = height.roundToInt())) },
            )
            Text(
                text = "Taller shows more: details from 190 dp, the hourly strip at 330 dp, graphs at 440 dp.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (info != null) {
            val spans = spanLimits(context, info, a.widgetColumns, containerDp, a.widgetGap)
            val heights = heightLimits(context, info)

            if (spans.first < spans.last) {
                var span by remember(slot.span) { mutableFloatStateOf(slot.span.toFloat()) }
                SliderRow(
                    label = "Columns",
                    value = span,
                    range = spans.first.toFloat()..spans.last.toFloat(),
                    display = { "${it.roundToInt()} of ${a.widgetColumns}" },
                    onChange = { span = it },
                    onCommit = { onUpdate(slot.placement.copy(span = span.roundToInt())) },
                    steps = spans.last - spans.first - 1,
                )
            } else {
                Text(
                    text = "Columns: ${spans.first} (fixed by this widget)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (heights.first < heights.last) {
                var height by remember(slot.height) { mutableFloatStateOf(slot.height.value) }
                SliderRow(
                    label = "Height",
                    value = height,
                    range = heights.first.toFloat()..heights.last.toFloat(),
                    display = { "${it.roundToInt()} dp" },
                    onChange = { height = it },
                    onCommit = { onUpdate(slot.placement.copy(heightDp = height.roundToInt())) },
                )
            } else {
                Text(
                    text = "Height: ${heights.first} dp (fixed by this widget)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun HiddenPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }
    val hidden by prefs.hiddenApps.collectAsState(initial = emptySet())
    val catalog = remember { AppCatalog.get(context) }
    val all by catalog.items.collectAsState()
    val hiddenItems = all.filter { it.key in hidden }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { DetailHeader("Hidden apps", onBack) }
        if (hiddenItems.isEmpty()) {
            item { Text("None. Long-press an app in the drawer to hide it.") }
        }
        items(hiddenItems, key = { it.key }) { item ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(item.label)
                TextButton(onClick = { scope.launch { prefs.setHidden(item.key, false) } }) { Text("Unhide") }
            }
        }
    }
}

// ---------------- Gallery ----------------

@Composable
private fun GalleryPage(editor: Editor) {
    val a = editor.draft
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SectionTitle("Photo grid") }
        item { GalleryGridPreview(a.galleryColumns, a.galleryDynamic) }
        item { SwitchRow("Original aspect ratios (Photos)", a.galleryDynamic) { editor.set { copy(galleryDynamic = it) } } }
        item {
            SliderRow(
                if (a.galleryDynamic) "Photos per row" else "Columns", a.galleryColumns.toFloat(), 2f..7f, { it.roundToInt().toString() },
                { v -> editor.edit { copy(galleryColumns = v.roundToInt()) } }, editor::commit, steps = 4,
            )
        }
        item {
            SliderRow(
                "Space between photos", a.galleryGap.toFloat(), 0f..8f, { "${it.roundToInt()} dp" },
                { v -> editor.edit { copy(galleryGap = v.roundToInt()) } }, editor::commit, steps = 7,
            )
        }
        item { SectionTitle("Viewing") }
        item { SwitchRow("Full-screen: hide the status bar with the toolbars", a.viewerImmersive) { editor.set { copy(viewerImmersive = it) } } }
    }
}

@Composable
private fun VideosPage(editor: Editor) {
    val a = editor.draft
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SwitchRow("Play the next video when one ends", a.videoAutoplay) { editor.set { copy(videoAutoplay = it) } } }
        item { SwitchRow("Turn the screen to fit each video", a.videoAutoRotate) { editor.set { copy(videoAutoRotate = it) } } }
        item { SwitchRow("Full-screen: hide the status bar with the controls (shared with Images)", a.viewerImmersive) { editor.set { copy(viewerImmersive = it) } } }
        item { SwitchRow("Switch on subtitles found next to a video", a.subtitlesDefaultOn) { editor.set { copy(subtitlesDefaultOn = it) } } }
        item { Text("Rewind / fast-forward step", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(5, 10, 15, 30).forEach { seconds ->
                    FilterChip(
                        selected = a.seekSeconds == seconds,
                        onClick = { editor.set { copy(seekSeconds = seconds) } },
                        label = { Text("$seconds s") },
                    )
                }
            }
        }
    }
}

@Composable
private fun MusicPage(editor: Editor) {
    val a = editor.draft
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SliderRow(
                "Position on the home screen", a.musicStripY.toFloat(), 0f..100f, { "${it.roundToInt()}%" },
                { v -> editor.edit { copy(musicStripY = (v / 5f).roundToInt() * 5) } }, editor::commit, steps = 19,
            )
        }
        item {
            SliderRow(
                "Lyrics size", a.lyricsScale.toFloat(), 70f..200f, { "${it.roundToInt()}%" },
                { v -> editor.edit { copy(lyricsScale = (v / 10f).roundToInt() * 10) } }, editor::commit, steps = 12,
            )
        }
    }
}

@Composable
private fun WorkspacePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }
    val wp by prefs.workspacePrefs.collectAsState(initial = WorkspacePrefs())

    fun update(change: WorkspacePrefs.() -> WorkspacePrefs) {
        scope.launch { prefs.setWorkspacePrefs(wp.change()) }
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SectionTitle("Video picker") }
        item { Text("Cards across", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (1..4).forEach { n ->
                    FilterChip(selected = wp.videoColumns == n, onClick = { update { copy(videoColumns = n) } }, label = { Text("$n") })
                }
            }
        }
        item { Text("Lines a title may use", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (1..4).forEach { n ->
                    FilterChip(selected = wp.titleLines == n, onClick = { update { copy(titleLines = n) } }, label = { Text("$n") })
                }
            }
        }
        item { Text("Which part of a long title is cut off", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(NameTruncation.Start to "Front", NameTruncation.Middle to "Middle", NameTruncation.End to "End").forEach { (mode, label) ->
                    FilterChip(selected = wp.truncation == mode, onClick = { update { copy(truncation = mode) } }, label = { Text(label) })
                }
            }
        }
    }
}

@Composable
private fun GalleryGridPreview(columns: Int, dynamic: Boolean) {
    // Fixed example ratios (w/h) so the dynamic preview shows how rows get justified.
    val ratios = listOf(1.5f, 0.75f, 1f, 1.78f, 0.67f, 1.33f, 1f, 0.8f, 1.5f, 1.2f, 0.7f, 1.6f, 1f, 1.4f, 0.9f)
    PreviewBox {
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (dynamic) {
                val perRow = columns.coerceAtLeast(1)
                repeat(3) { row ->
                    val rowRatios = List(perRow) { ratios[(row * perRow + it) % ratios.size] }
                    Row(
                        Modifier.fillMaxWidth().aspectRatio(rowRatios.sum()),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        rowRatios.forEach { ratio ->
                            Box(Modifier.weight(ratio).fillMaxHeight().background(Color.White.copy(alpha = 0.22f)))
                        }
                    }
                }
            } else {
                repeat(3) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        repeat(columns.coerceAtLeast(1)) {
                            Box(Modifier.weight(1f).aspectRatio(1f).background(Color.White.copy(alpha = 0.22f)))
                        }
                    }
                }
            }
        }
    }
}

// ---------------- File / placeholders ----------------

@Composable
private fun FilePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }
    val fp by prefs.filesPrefs.collectAsState(initial = FilesPrefs())

    fun update(change: FilesPrefs.() -> FilesPrefs) {
        scope.launch { prefs.setFilesPrefs(fp.change()) }
    }

    LazyColumn(
        contentPadding = PaddingValues(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SectionTitle("File manager") }
        item { SwitchRow("Show hidden files", fp.showHidden) { update { copy(showHidden = it) } } }
        item { SectionTitle("Sort by") }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SortBy.entries.forEach { sort ->
                    FilterChip(
                        selected = fp.sortBy == sort,
                        onClick = { update { copy(sortBy = sort) } },
                        label = { Text(sort.name) },
                    )
                }
            }
        }
        item { SwitchRow("Descending", fp.descending) { update { copy(descending = it) } } }
        item { SwitchRow("Folders first", fp.foldersFirst) { update { copy(foldersFirst = it) } } }

        item { SectionTitle("File names") }
        item { Text("Which part of a long name is cut off", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(NameTruncation.Start to "Front", NameTruncation.Middle to "Middle", NameTruncation.End to "End").forEach { (mode, label) ->
                    FilterChip(
                        selected = fp.nameTruncation == mode,
                        onClick = { update { copy(nameTruncation = mode) } },
                        label = { Text(label) },
                    )
                }
            }
        }
        item { Text("Lines a name may use", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (1..4).forEach { lines ->
                    FilterChip(
                        selected = fp.nameLines == lines,
                        onClick = { update { copy(nameLines = lines) } },
                        label = { Text(lines.toString()) },
                    )
                }
            }
        }

        item { SectionTitle("Double tap") }
        item {
            var interval by remember(fp.doubleTapMs) { mutableFloatStateOf(fp.doubleTapMs.toFloat()) }
            SliderRow(
                label = "Interval between taps",
                value = interval,
                range = 100f..500f,
                display = { "${it.roundToInt()} ms" },
                onChange = { interval = it },
                onCommit = { update { copy(doubleTapMs = (interval / 10f).roundToInt() * 10) } },
                steps = 39,
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !fp.doubleTapOpenWith,
                    onClick = { update { copy(doubleTapOpenWith = false) } },
                    label = { Text("Open") },
                )
                FilterChip(
                    selected = fp.doubleTapOpenWith,
                    onClick = { update { copy(doubleTapOpenWith = true) } },
                    label = { Text("Open with…") },
                )
            }
        }
        item {
            Text(
                text = "A single tap highlights a file; a double tap opens it (images in Images, text in the editor) " +
                    "or asks which app to use. Folders open with a single tap.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PlaceholderPage(name: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(
            text = "$name settings will appear here once that app is built.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
