package com.avesdrop.suite.feature.documents

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.TruncatedText
import com.avesdrop.suite.core.design.rememberKeptListState
import com.avesdrop.suite.core.prefs.NameTruncation
import com.avesdrop.suite.core.prefs.SuitePrefs
import com.avesdrop.suite.core.registry.EXTRA_OPEN_PATH
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import com.avesdrop.suite.core.storage.RecentOpened
import com.avesdrop.suite.core.tabs.parseTabsSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Shows [path] in the viewer window, which has its own entry in Recents. */
internal fun Context.openInViewer(path: String) {
    RecentOpened.record(this, path)
    startActivity(
        Intent(this, DocumentViewerActivity::class.java)
            .putExtra(EXTRA_OPEN_PATH, path)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** First pages (and the pages left open), drawn one at a time to keep memory in hand. */
private object Thumbnails {
    val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    val turn = Mutex()
    private const val WIDTH = 360

    /** Null for a file that is missing, damaged or locked with a password. Blocking. */
    fun draw(file: File, page: Int): Bitmap? = runCatching {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { pdf ->
                pdf.openPage(page.coerceIn(0, pdf.pageCount - 1)).use { sheet ->
                    val height = (WIDTH.toFloat() * sheet.height / sheet.width).toInt().coerceIn(1, WIDTH * 2)
                    val bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    sheet.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            }
        }
    }.getOrNull()
}

@Composable
private fun PageThumbnail(path: String, page: Int, modifier: Modifier) {
    val key = "$path#$page#${remember(path) { File(path).lastModified() }}"
    val bitmap by produceState<Bitmap?>(Thumbnails.cache.get(key), key) {
        value = Thumbnails.cache.get(key) ?: Thumbnails.turn.withLock {
            withContext(Dispatchers.IO) { Thumbnails.draw(File(path), page) }
        }?.also { Thumbnails.cache.put(key, it) }
    }
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(Color.White), contentAlignment = Alignment.Center) {
        val drawn = bitmap
        if (drawn != null) {
            Image(
                drawn.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(painterResource(R.drawable.ic_documents), contentDescription = null, tint = Color.Gray, modifier = Modifier.size(40.dp))
        }
    }
}

/** A file name in up to three lines; a longer one loses its middle, so the extension always shows. */
@Composable
private fun FileName(name: String, modifier: Modifier = Modifier) {
    TruncatedText(name, NameTruncation.Middle, 3, modifier, MaterialTheme.typography.bodyMedium)
}

/** The PDFs on the phone as one list with large first pages, under a search field and [header]. */
@Composable
internal fun PdfList(
    pdfs: List<PdfEntry>?,
    scrollKey: String,
    onPick: (String) -> Unit,
    header: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf("") }
    val shown = remember(pdfs, filter) { pdfs.orEmpty().filter { it.name.contains(filter, ignoreCase = true) } }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = filter,
            onValueChange = { filter = it },
            singleLine = true,
            placeholder = { Text("Find a PDF") },
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        )
        when {
            pdfs == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> LazyColumn(Modifier.fillMaxSize(), state = rememberKeptListState(if (filter.isEmpty()) scrollKey else null)) {
                if (filter.isEmpty()) item { header() }
                if (shown.isEmpty()) {
                    item { Text("No PDFs found", Modifier.padding(24.dp)) }
                }
                items(shown, key = { it.path }) { pdf ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(pdf.path) }.padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        PageThumbnail(pdf.path, 0, Modifier.width(112.dp).height(150.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            FileName(pdf.name, Modifier.fillMaxWidth())
                            Text(
                                text = "${Formatter.formatShortFileSize(context, pdf.size)} · ${File(pdf.path).parent.orEmpty()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The tabs the viewer was left with, as cards that scroll sideways. */
@Composable
private fun ContinueStrip(tabs: List<DocTab>, onPick: (String) -> Unit) {
    Column {
        Text("Continue", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(tabs) { tab ->
                val path = tab.path ?: return@items
                Card(Modifier.width(148.dp).clickable { onPick(path) }) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        PageThumbnail(path, tab.page, Modifier.fillMaxWidth().height(170.dp))
                        FileName(File(path).name, Modifier.fillMaxWidth().height(64.dp))
                        Text(
                            "Page ${tab.page + 1}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Text("All documents", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp))
    }
}

@Composable
fun DocumentsScreen(hasAccess: Boolean, onRequestAccess: () -> Unit, resumeTick: Int) {
    if (!hasAccess) {
        AllFilesAccessScreen("Documents", onRequestAccess)
        return
    }
    val context = LocalContext.current
    val prefs = remember { SuitePrefs.get(context) }
    // Read again on coming back, for files that were added or removed meanwhile.
    val pdfs by produceState<List<PdfEntry>?>(null, resumeTick) { value = withContext(Dispatchers.IO) { findPdfs(context) } }
    val session by remember { prefs.tabsSession(SESSION) }.collectAsState(initial = null)
    val open = remember(session, resumeTick) {
        parseTabsSession(session)?.tabs.orEmpty()
            .map { DocTab.parse(it.data) }
            .filter { tab -> tab.path?.let { File(it).isFile } == true }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            PdfList(pdfs, "documents:list", onPick = { context.openInViewer(it) }) {
                if (open.isNotEmpty()) ContinueStrip(open) { context.openInViewer(it) }
            }
        }
    }
}
