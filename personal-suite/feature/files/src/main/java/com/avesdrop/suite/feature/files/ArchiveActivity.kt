package com.avesdrop.suite.feature.files

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.design.SuiteTheme
import com.avesdrop.suite.core.design.rememberKeptListState
import com.avesdrop.suite.core.prefs.FilesPrefs
import com.avesdrop.suite.core.prefs.SuitePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import com.avesdrop.suite.core.R as CoreR

/**
 * Browses an archive (ZIP, 7z, RAR, TAR and the compressed kinds) like a folder tree. Files in an unencrypted one open
 * straight from here; all of it or the selected entries can be extracted. Opens inside the Files task.
 */
class ArchiveActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path == null) {
            finish()
            return
        }
        setContent {
            SuiteTheme { ArchiveScreen(file = File(path), onClose = { finish() }) }
        }
    }

    companion object {
        const val EXTRA_PATH = "path"
    }
}

internal fun isArchive(file: File): Boolean = file.isFile && ArchiveType.of(file.name) != null

internal fun Context.openArchive(file: File) {
    startActivity(Intent(this, ArchiveActivity::class.java).putExtra(ArchiveActivity.EXTRA_PATH, file.path))
}

/** What is shown in the folder being browsed: a file, or a folder (possibly one the archive never listed on its own). */
private data class ArcRow(val path: String, val label: String, val isDirectory: Boolean, val size: Long, val modified: Long)

/** The rows of the folder [prefix] ("" = top, otherwise ending with "/"): folders first, then files, each by name. */
private fun rowsIn(entries: List<ArcEntry>, prefix: String): List<ArcRow> {
    val folders = linkedMapOf<String, ArcRow>()
    val files = mutableListOf<ArcRow>()
    for (entry in entries) {
        if (!entry.name.startsWith(prefix) || entry.name == prefix) continue
        val rest = entry.name.removePrefix(prefix)
        val slash = rest.indexOf('/')
        if (slash >= 0) {
            val folder = rest.substring(0, slash)
            if (folder.isNotEmpty()) folders.getOrPut(folder) { ArcRow(prefix + folder + "/", folder, true, -1L, 0L) }
        } else if (!entry.isDirectory) {
            files += ArcRow(entry.name, rest, false, entry.size, entry.modified)
        }
    }
    return folders.values.sortedBy { it.label.lowercase() } + files.distinctBy { it.path }.sortedBy { it.label.lowercase() }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ArchiveScreen(file: File, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val roots = remember { context.storageRoots() }
    val prefs = remember { SuitePrefs.get(context) }
    val filesPrefs by prefs.filesPrefs.collectAsState(initial = FilesPrefs())
    // An archive opened from inside another one is a temporary copy: nothing is written beside it.
    val temporary = remember { file.path.startsWith(context.cacheDir.path) }

    var listing by remember { mutableStateOf<ArcListing?>(null) }
    var password by remember { mutableStateOf<CharArray?>(null) } // never saved
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var askPassword by remember { mutableStateOf(false) }
    var wrongPassword by remember { mutableStateOf(false) }
    var folder by rememberSaveable { mutableStateOf("") }
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var asking by remember { mutableStateOf<List<String>?>(null) } // names to extract; empty = everything
    var choosing by remember { mutableStateOf<List<String>?>(null) }
    var properties by remember { mutableStateOf<ArcRow?>(null) }
    var encrypting by remember { mutableStateOf(false) }
    val lastTap = remember { object { var path = ""; var time = 0L; var before = emptySet<String>() } }
    val opened by ArchiveJobs.opened.collectAsState()

    // A password counts too: with encrypted names, the listing alone may not say so.
    val encrypted = listing?.encrypted == true || password != null
    val locked = listing == null || (listing?.encrypted == true && password == null)

    suspend fun load(key: CharArray?) {
        loading = true
        try {
            val read = withContext(Dispatchers.IO) { ArchiveEngine.list(file, key, ticker = { ensureActive() }) }
            listing = read
            password = key
            askPassword = read.encrypted && key == null
            wrongPassword = false
        } catch (e: PasswordException) {
            askPassword = true
            wrongPassword = e.wrong
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = listing == null
        } catch (e: OutOfMemoryError) {
            failed = listing == null
        }
        loading = false
    }

    LaunchedEffect(file) { load(null) }

    LaunchedEffect(opened) {
        val ready = opened ?: return@LaunchedEffect
        ArchiveJobs.opened.value = null
        Toast.makeText(context, "Opening a read-only copy", Toast.LENGTH_SHORT).show()
        context.openForView(ready)
    }

    fun go(target: String) {
        selection = emptySet()
        folder = target
    }
    fun up() = go(folder.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" })
    fun toggle(path: String) {
        selection = if (path in selection) selection - path else selection + path
    }
    fun extractAsk(names: List<String>) {
        if (locked) askPassword = true else asking = names
    }
    fun tapFile(row: ArcRow) {
        val now = SystemClock.uptimeMillis()
        if (lastTap.path == row.path && now - lastTap.time <= filesPrefs.doubleTapMs) {
            selection = lastTap.before // the first tap's selecting is taken back
            lastTap.path = ""
            if (encrypted) {
                Toast.makeText(context, "Extract it, or remove the password, to open it", Toast.LENGTH_SHORT).show()
            } else {
                ArchiveJobs.view(context, file, row.path)
            }
        } else {
            lastTap.path = row.path
            lastTap.time = now
            lastTap.before = selection
            toggle(row.path)
        }
    }
    BackHandler(enabled = selection.isNotEmpty() || folder.isNotEmpty()) {
        if (selection.isNotEmpty()) selection = emptySet() else up()
    }

    val rows = remember(listing, folder) { listing?.let { rowsIn(it.entries, folder) }.orEmpty() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "/$folder",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    TextButton(onClick = { if (folder.isNotEmpty()) up() else onClose() }) { Text(if (folder.isNotEmpty()) "‹ Up" else "‹ Close") }
                },
                actions = {
                    if (!temporary && !failed) {
                        IconAction(
                            if (encrypted || listing == null) CoreR.drawable.ic_s_lock_open else CoreR.drawable.ic_s_lock,
                            if (encrypted || listing == null) "Remove password" else "Add password",
                            enabled = !loading,
                        ) { encrypting = true }
                    }
                },
            )
        },
        bottomBar = {
            BottomAppBar {
                if (selection.isNotEmpty()) {
                    Text("${selection.size}", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
                    IconAction(CoreR.drawable.ic_s_select_all, "Select all") { selection = rows.map { it.path }.toSet() }
                }
                Spacer(Modifier.weight(1f))
                IconAction(
                    CoreR.drawable.ic_s_extract,
                    if (selection.isEmpty()) "Extract all" else "Extract selected",
                    enabled = !loading && !failed,
                ) { extractAsk(selection.toList()) }
                if (selection.isNotEmpty()) {
                    IconAction(CoreR.drawable.ic_s_close, "Clear selection") { selection = emptySet() }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                failed -> Text("Can't read this archive", Modifier.align(Alignment.Center))
                loading && listing == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                listing == null -> TextButton(onClick = { askPassword = true }, Modifier.align(Alignment.Center)) { Text("Enter password") }
                rows.isEmpty() -> Text("Empty folder", Modifier.align(Alignment.Center))
                else -> LazyColumn(Modifier.fillMaxSize(), state = rememberKeptListState("files:archive:${file.path}:$folder")) {
                    items(rows, key = { it.path }) { row ->
                        val selected = row.path in selection
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                                .combinedClickable(
                                    onClick = { if (row.isDirectory) go(row.path) else tapFile(row) },
                                    onLongClick = { properties = row },
                                )
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painterResource(if (row.isDirectory) R.drawable.ic_folder else R.drawable.ic_file),
                                contentDescription = if (row.isDirectory) "Select folder" else null,
                                modifier = if (row.isDirectory) Modifier.clickable { toggle(row.path) } else Modifier,
                            )
                            Spacer(Modifier.width(16.dp))
                            Text(row.label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (!row.isDirectory && row.size >= 0) {
                                Text(
                                    text = Formatter.formatShortFileSize(context, row.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (selected) Text("✓", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }

    asking?.let { names ->
        val base = ArchiveType.baseName(file.name)
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(if (names.isEmpty()) "Extract all to" else "Extract ${names.size} selected to") },
            text = {
                Column {
                    if (!temporary) {
                        TextButton(onClick = {
                            asking = null
                            ArchiveJobs.extract(context, file, password, names, uniqueDir(File(file.parentFile, base)))
                            selection = emptySet()
                        }) { Text("Here, in a new folder named \"$base\"") }
                    }
                    TextButton(onClick = {
                        asking = null
                        choosing = names
                    }) { Text("Choose a folder…") }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
        )
    }

    choosing?.let { names ->
        FolderPickerDialog(
            start = file.parentFile?.takeUnless { temporary } ?: roots.first().dir,
            roots = roots,
            onPick = { dir ->
                choosing = null
                ArchiveJobs.extract(context, file, password, names, dir)
                selection = emptySet()
            },
            onDismiss = { choosing = null },
        )
    }

    if (askPassword) {
        PasswordDialog(
            wrong = wrongPassword,
            onSubmit = { key ->
                askPassword = false
                scope.launch { load(key) }
            },
            onDismiss = { askPassword = false },
        )
    }

    properties?.let { row ->
        AlertDialog(
            onDismissRequest = { properties = null },
            title = { Text(row.label, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Inside ${file.name}: /${row.path}", style = MaterialTheme.typography.bodySmall)
                    if (row.isDirectory) {
                        val inside = listing?.entries.orEmpty().filter { !it.isDirectory && it.name.startsWith(row.path) }
                        Text("${inside.size} files")
                        Text("Size: ${Formatter.formatShortFileSize(context, inside.sumOf { it.size.coerceAtLeast(0L) })}")
                    } else {
                        Text("Size: " + if (row.size >= 0) Formatter.formatShortFileSize(context, row.size) else "unknown")
                        if (row.modified > 0) Text("Modified: " + DateFormat.getDateTimeInstance().format(Date(row.modified)))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { properties = null }) { Text("Close") } },
        )
    }

    if (encrypting) {
        EncryptArchiveDialog(file, onDone = { encrypting = false }, onDismiss = { encrypting = false })
    }

    ArchiveProgressDialog()
}

/** A folder that does not exist yet: [base], or "base (1)", "base (2)", … */
private fun uniqueDir(base: File): File {
    if (!base.exists()) return base
    var n = 1
    while (File(base.parentFile, "${base.name} ($n)").exists()) n++
    return File(base.parentFile, "${base.name} ($n)")
}

/** Walks the folders of the storage volumes; "Use this folder" returns the one being shown. */
@Composable
private fun FolderPickerDialog(start: File, roots: List<StorageRoot>, onPick: (File) -> Unit, onDismiss: () -> Unit) {
    var current by remember { mutableStateOf(start) }
    val root = roots.rootOf(current)
    val children by produceState(emptyList<File>(), current) {
        value = withContext(Dispatchers.IO) {
            current.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name.lowercase() }.orEmpty()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose a folder") },
        text = {
            Column {
                Text(current.path, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                LazyColumn(Modifier.height(300.dp)) {
                    if (root != null && current.path != root.dir.path) {
                        item {
                            Text(
                                "‹ ..",
                                Modifier.fillMaxWidth().clickable { current.parentFile?.let { current = it } }.padding(vertical = 12.dp),
                            )
                        }
                    }
                    items(children, key = { it.path }) { dir ->
                        Text(dir.name, Modifier.fillMaxWidth().clickable { current = dir }.padding(vertical = 12.dp), maxLines = 1)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(current) }) { Text("Use this folder") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
