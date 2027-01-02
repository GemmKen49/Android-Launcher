package com.avesdrop.suite.feature.documents

import androidx.compose.runtime.saveable.rememberSaveable
import com.avesdrop.suite.core.design.SystemBarsHidden
import com.avesdrop.suite.core.storage.RecentOpened
import android.content.Context
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import com.avesdrop.suite.core.tabs.Tab
import com.avesdrop.suite.core.tabs.TabStrip
import com.avesdrop.suite.core.tabs.TabbedContent
import com.avesdrop.suite.core.tabs.TabsController
import com.avesdrop.suite.core.tabs.rememberTabsController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import com.avesdrop.suite.core.design.rememberKeptListState

/** What a tab remembers: the PDF it shows (null = the "open a PDF" page) and the page it was on. */
internal data class DocTab(val path: String?, val page: Int) {
    fun encode(): String = if (path == null) "" else JSONObject().put("path", path).put("page", page).toString()

    companion object {
        fun parse(data: String): DocTab {
            if (data.isBlank()) return DocTab(null, 0)
            return try {
                val json = JSONObject(data)
                DocTab(json.optString("path").ifBlank { null }, json.optInt("page", 0))
            } catch (e: Exception) {
                DocTab(null, 0)
            }
        }
    }
}

/** The window PDFs open in: its tabs, apart from the Documents home. */
@Composable
internal fun DocumentViewerScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    onAllTabsClosed: () -> Unit,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
) {
    if (hasAccess) {
        DocumentsShell(onAllTabsClosed, openRequest, onOpenRequestHandled)
    } else {
        AllFilesAccessScreen("Documents", onRequestAccess)
    }
}

/** Tabs on top (saved and restored, with split view like the File Manager), and the PDF of the active tab below. */
@Composable
private fun DocumentsShell(onAllTabsClosed: () -> Unit, openRequest: String?, onOpenRequestHandled: () -> Unit) {
    val controller = rememberTabsController(
        key = SESSION,
        newTabData = { "" },
        onAllClosed = onAllTabsClosed,
    )

    // A PDF another part of the suite asked us to show: switch to its tab, reuse an empty tab, or open a new one.
    LaunchedEffect(openRequest, controller) {
        val path = openRequest ?: return@LaunchedEffect
        val tabs = controller ?: return@LaunchedEffect
        val existing = tabs.session.tabs.firstOrNull { DocTab.parse(it.data).path == path }
        val active = tabs.session.tabs.firstOrNull { it.id == tabs.activeId }
        when {
            existing != null -> tabs.select(existing.id)
            active != null && DocTab.parse(active.data).path == null -> tabs.update(active.id, DocTab(path, 0).encode())
            else -> tabs.openNewTab(DocTab(path, 0).encode())
        }
        onOpenRequestHandled()
    }

    var fullScreen by rememberSaveable { mutableStateOf(false) }
    SystemBarsHidden(fullScreen)
    // Nothing to fill the screen with on an empty tab, so the tabs come back.
    val activePath = controller?.session?.tabs?.firstOrNull { it.id == controller.activeId }?.let { DocTab.parse(it.data).path }
    LaunchedEffect(controller, activePath) { if (controller != null && activePath == null) fullScreen = false }

    // The Surface gives every Text the theme's text colour (without it they draw black on the dark window).
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            if (controller == null) {
                Spacer(Modifier.weight(1f))
            } else {
                if (!fullScreen) TabStrip(controller = controller, title = { tabTitle(it) }, modifier = Modifier.fillMaxWidth())
                TabbedContent(controller, Modifier.weight(1f)) { tab, _ ->
                    DocumentPane(tab, controller, fullScreen, onFullScreen = { fullScreen = it })
                }
            }
        }
    }
}

private fun tabTitle(tab: Tab): String =
    DocTab.parse(tab.data).path?.let { File(it).name } ?: "New tab"

@Composable
private fun DocumentPane(tab: Tab, controller: TabsController, fullScreen: Boolean, onFullScreen: (Boolean) -> Unit) {
    val path = DocTab.parse(tab.data).path
    if (path == null) {
        val context = LocalContext.current
        PdfPicker { picked ->
            RecentOpened.record(context, picked)
            controller.update(tab.id, DocTab(picked, 0).encode())
        }
    } else {
        // Keyed by the file: turning pages updates the tab's data but must not reopen the document.
        key(tab.id, path) {
            val startPage = remember { DocTab.parse(tab.data).page }
            PdfViewer(
                file = File(path),
                startPage = startPage,
                onPageChanged = { page -> controller.update(tab.id, DocTab(path, page).encode()) },
                fullScreen = fullScreen,
                onFullScreen = onFullScreen,
            )
        }
    }
}

/** The saved tabs of the viewer window; the home shows them under "Continue". */
internal const val SESSION = "documents"

internal data class PdfEntry(val path: String, val name: String, val size: Long)

internal fun findPdfs(context: Context): List<PdfEntry> {
    val result = mutableListOf<PdfEntry>()
    val projection = arrayOf(
        MediaStore.Files.FileColumns.DATA,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,
    )
    context.contentResolver.query(
        MediaStore.Files.getContentUri("external"),
        projection,
        "${MediaStore.Files.FileColumns.MIME_TYPE}=?",
        arrayOf("application/pdf"),
        "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC",
    )?.use { cursor ->
        while (cursor.moveToNext()) {
            val path = cursor.getString(0) ?: continue
            result += PdfEntry(path, cursor.getString(1) ?: File(path).name, cursor.getLong(2))
        }
    }
    return result
}

/** The page of a new tab: PDFs on the device, newest first. */
@Composable
private fun PdfPicker(onPick: (String) -> Unit) {
    val context = LocalContext.current
    val pdfs by produceState<List<PdfEntry>?>(null) { value = withContext(Dispatchers.IO) { findPdfs(context) } }
    PdfList(pdfs, "documents:picker", onPick)
}
