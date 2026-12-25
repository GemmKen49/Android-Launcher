package com.avesdrop.suite.feature.workspace

import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import java.io.File

private enum class WorkspacePage(val label: String, @DrawableRes val icon: Int) {
    Video("Video", R.drawable.ic_ws_video),
    Audio("Audio", R.drawable.ic_ws_audio),
    Photo("Photo", R.drawable.ic_ws_photo),
}

private fun pageFor(path: String): WorkspacePage? {
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase()).orEmpty()
    return when {
        mime.startsWith("video/") -> WorkspacePage.Video
        mime.startsWith("audio/") -> WorkspacePage.Audio
        mime.startsWith("image/") -> WorkspacePage.Photo
        else -> null
    }
}

@Composable
internal fun WorkspaceScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
) {
    if (hasAccess) {
        WorkspaceShell(openRequest, onOpenRequestHandled)
    } else {
        AllFilesAccessScreen("Workspace", onRequestAccess)
    }
}

/** The three editors with the navigation along the bottom. Each keeps its state while another is shown. */
@Composable
private fun WorkspaceShell(openRequest: String?, onOpenRequestHandled: () -> Unit) {
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf(WorkspacePage.Video) }
    val pages = rememberSaveableStateHolder()
    // An export or a save in progress; leaving its page would cut it off.
    var busy by remember { mutableStateOf(false) }
    var incoming by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(openRequest, busy) {
        val path = openRequest ?: return@LaunchedEffect
        if (busy) return@LaunchedEffect
        val target = pageFor(path)
        if (target == null || !File(path).isFile) {
            Toast.makeText(context, "Workspace can't edit this file", Toast.LENGTH_SHORT).show()
        } else {
            page = target
            incoming = path
        }
        onOpenRequestHandled()
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                WorkspacePage.entries.forEach { entry ->
                    NavigationBarItem(
                        selected = page == entry,
                        onClick = { page = entry },
                        enabled = !busy,
                        icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                        label = { Text(entry.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            pages.SaveableStateProvider(page.name) {
                // Only the page the file was meant for gets it.
                val path = incoming?.takeIf { pageFor(it) == page }
                val handled = { incoming = null }
                when (page) {
                    WorkspacePage.Video -> VideoEditorPage(path, handled, onBusy = { busy = it })
                    WorkspacePage.Audio -> AudioEditorPage(path, handled, onBusy = { busy = it })
                    WorkspacePage.Photo -> PhotoEditorPage(path, handled, onBusy = { busy = it })
                }
            }
        }
    }
}
