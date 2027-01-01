package com.avesdrop.suite.feature.gallery

import android.media.MediaScannerConnection
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.avesdrop.suite.core.opened.OpenedActivity
import com.avesdrop.suite.core.registry.launchAppWithPath
import com.avesdrop.suite.core.storage.SuiteTrash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Pictures sent from another app: just the viewer, in a temporary window. */
class OpenedImageActivity : OpenedActivity() {

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var items by remember { mutableStateOf(files.map { adHocItem(it) }) }
        var start by remember { mutableIntStateOf(0) }
        var version by remember { mutableIntStateOf(0) } // a new viewer after the list changed

        key(version) {
            Viewer(
                items = items,
                startIndex = start,
                onClose = close,
                onEdit = { item ->
                    // A project keeps pointing at its picture, which a temporary copy would not survive.
                    if (temporary) {
                        Toast.makeText(context, "Save it to Downloads first, then edit that copy", Toast.LENGTH_LONG).show()
                    } else {
                        context.launchAppWithPath("workspace", item.path)
                    }
                },
                onTrash = { item ->
                    scope.launch {
                        val app = context.applicationContext
                        val moved = withContext(Dispatchers.IO) { SuiteTrash.trash(app, File(item.path)) }
                        if (!moved) {
                            Toast.makeText(app, "Couldn't move it to the trash", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        MediaScannerConnection.scanFile(app, arrayOf(item.path), null, null)
                        val at = items.indexOf(item)
                        val left = items - item
                        if (left.isEmpty()) {
                            close()
                        } else {
                            items = left
                            start = at.coerceIn(0, left.lastIndex)
                            version++
                        }
                    }
                },
                onChanged = { old, now ->
                    val at = items.indexOfFirst { it.path == old.path }
                    if (at >= 0) {
                        items = items.toMutableList().also { it[at] = adHocItem(now) }
                        start = at
                        version++
                    }
                },
            )
        }
    }
}
