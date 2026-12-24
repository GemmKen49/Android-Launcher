package com.avesdrop.suite.feature.files

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import com.avesdrop.suite.core.design.SuiteTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipFile
import com.avesdrop.suite.core.design.rememberKeptListState

/** Browses a .zip like a folder tree and extracts all of it or the selected entries. Opens inside the Files task. */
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

internal fun isZipFile(file: File): Boolean = file.isFile && file.extension.equals("zip", ignoreCase = true)

internal fun Context.openArchive(file: File) {
    startActivity(Intent(this, ArchiveActivity::class.java).putExtra(ArchiveActivity.EXTRA_PATH, file.path))
}

/** One entry of the archive. [name] is the full path inside it; folders end with "/". */
private data class ArcEntry(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)

/** What is shown in the folder being browsed: a file, or a folder (possibly one the zip never listed on its own). */
private data class ArcRow(val path: String, val label: String, val isDirectory: Boolean, val size: Long)

private fun readEntries(file: File): List<ArcEntry>? {
    for (charset in listOf(Charsets.UTF_8, Charsets.ISO_8859_1)) {
        val result = runCatching {
            ZipFile(file, charset as Charset).use { zip ->
                zip.entries().asSequence()
                    .map { ArcEntry(it.name, it.isDirectory, it.size, it.time) }
                    .toList()
            }
        }
        result.getOrNull()?.let { return it }
    }
    return null
}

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
            if (folder.isNotEmpty()) folders.getOrPut(folder) { ArcRow(prefix + folder + "/", folder, true, 0L) }
        } else if (!entry.isDirectory) {
            files += ArcRow(entry.name, rest, false, entry.size)
        }
    }
    return folders.values.sortedBy { it.label.lowercase() } + files.sortedBy { it.label.lowercase() }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveScreen(file: File, onClose: () -> Unit) {
    val context = LocalContext.current
    val roots = remember { context.storageRoots() }
    var entries by remember { mutableStateOf<List<ArcEntry>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var folder by rememberSaveable { mutableStateOf("") }
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var asking by remember { mutableStateOf<List<String>?>(null) } // names to extract; empty = everything
    var choosing by remember { mutableStateOf<List<String>?>(null) }
    val progress by ArchiveExtractor.progress.collectAsState()

    LaunchedEffect(file) {
        val read = withContext(Dispatchers.IO) { readEntries(file) }
        entries = read
        failed = read == null
    }

    fun up() {
        folder = folder.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    }
    BackHandler(enabled = selection.isNotEmpty() || folder.isNotEmpty()) {
        if (selection.isNotEmpty()) selection = emptySet() else up()
    }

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
            )
        },
        bottomBar = {
            BottomAppBar {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { asking = emptyList() }, enabled = entries != null) { Text("Extract all") }
                    OutlinedButton(onClick = { asking = selection.toList() }, enabled = selection.isNotEmpty()) {
                        Text("Extract selected (${selection.size})")
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            val all = entries
            when {
                failed -> Text("Can't read this archive", Modifier.align(Alignment.Center))
                all == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                else -> {
                    val rows = remember(all, folder) { rowsIn(all, folder) }
                    if (rows.isEmpty()) {
                        Text("Empty folder", Modifier.align(Alignment.Center))
                    } else {
                        LazyColumn(Modifier.fillMaxSize(), state = rememberKeptListState("files:archive:${file.path}:$folder")) {
                            items(rows, key = { it.path }) { row ->
                                val selected = row.path in selection
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                                        .combinedClickable(
                                            onClick = {
                                                when {
                                                    selection.isNotEmpty() ->
                                                        selection = if (selected) selection - row.path else selection + row.path
                                                    row.isDirectory -> folder = row.path
                                                }
                                            },
                                            onLongClick = { selection = if (selected) selection - row.path else selection + row.path },
                                        )
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        painterResource(if (row.isDirectory) R.drawable.ic_folder else R.drawable.ic_file),
                                        contentDescription = null,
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
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    asking?.let { names ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(if (names.isEmpty()) "Extract all to" else "Extract ${names.size} selected to") },
            text = {
                Column {
                    TextButton(onClick = {
                        asking = null
                        ArchiveExtractor.extract(context, file, names, uniqueDir(File(file.parentFile, file.nameWithoutExtension)))
                        selection = emptySet()
                    }) { Text("Here, in a new folder named \"${file.nameWithoutExtension}\"") }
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
            start = file.parentFile ?: roots.first().dir,
            roots = roots,
            onPick = { dir ->
                choosing = null
                ArchiveExtractor.extract(context, file, names, dir)
                selection = emptySet()
            },
            onDismiss = { choosing = null },
        )
    }

    progress?.let { p ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Extracting") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(p.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    LinearProgressIndicator(
                        progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("${p.done} of ${p.total}", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { ArchiveExtractor.cancel() }) { Text("Cancel") } },
        )
    }
}

/** A folder that does not exist yet: [base], or "base (1)", "base (2)", … */
private fun uniqueDir(base: File): File {
    if (!base.exists()) return base
    var n = 1
    while (File(base.parentFile, "${base.name} ($n)").exists()) n++
    return File(base.parentFile, "${base.name} ($n)")
}

/** A file that does not exist yet next to [target]: "name.ext", then "name (1).ext", … Nothing is ever overwritten. */
private fun uniqueFile(target: File): File {
    if (!target.exists()) return target
    var n = 1
    while (true) {
        val name = if (target.extension.isEmpty()) "${target.name} ($n)" else "${target.nameWithoutExtension} ($n).${target.extension}"
        val candidate = File(target.parentFile, name)
        if (!candidate.exists()) return candidate
        n++
    }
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

/**
 * Extraction runs on an app-wide scope, so leaving the screen does not cut it short. Entry names are checked so a
 * crafted zip can't write outside the target folder, and existing files are never overwritten (a number is added).
 * Password-protected entries can't be read and are counted as failed.
 */
internal object ArchiveExtractor {
    data class Progress(val label: String, val done: Int, val total: Int)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val progress = MutableStateFlow<Progress?>(null)

    fun cancel() {
        job?.cancel()
    }

    /** [names] empty = everything; otherwise those entries, and everything below any folder in the list. */
    fun extract(context: Context, zipFile: File, names: List<String>, destination: File) {
        val app = context.applicationContext
        job = scope.launch {
            var done = 0
            var failures = 0
            val touched = mutableListOf<String>()
            try {
                val charset = listOf(Charsets.UTF_8, Charsets.ISO_8859_1).firstOrNull { runCatching { ZipFile(zipFile, it).close() }.isSuccess }
                    ?: error("unreadable")
                ZipFile(zipFile, charset).use { zip ->
                    val wanted = zip.entries().asSequence().filter { entry ->
                        names.isEmpty() || names.any { n -> entry.name == n || (n.endsWith("/") && entry.name.startsWith(n)) }
                    }.toList()
                    destination.mkdirs()
                    val base = destination.canonicalPath + File.separator
                    progress.value = Progress(zipFile.name, 0, wanted.size)
                    for (entry in wanted) {
                        ensureActive()
                        progress.value = Progress(entry.name, done, wanted.size)
                        val target = File(destination, entry.name)
                        val inside = runCatching { (target.canonicalPath + if (entry.isDirectory) File.separator else "").startsWith(base) }.getOrDefault(false)
                        if (!inside) {
                            failures++
                        } else if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            val result = runCatching {
                                target.parentFile?.mkdirs()
                                val out = uniqueFile(target)
                                zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
                                if (entry.time > 0) out.setLastModified(entry.time)
                                touched += out.path
                            }
                            if (result.isFailure) {
                                if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) throw result.exceptionOrNull()!!
                                failures++
                            }
                        }
                        done++
                    }
                }
                toast(app, if (failures == 0) "Extracted $done items" else "Extracted ${done - failures} items, $failures failed")
            } catch (e: kotlinx.coroutines.CancellationException) {
                toast(app, "Extraction cancelled")
            } catch (e: Exception) {
                toast(app, "Couldn't extract this archive")
            } finally {
                progress.value = null
                if (touched.isNotEmpty()) MediaScannerConnection.scanFile(app, touched.take(300).toTypedArray(), null, null)
                FileOps.changes.value++
            }
        }
    }

    private fun toast(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}
