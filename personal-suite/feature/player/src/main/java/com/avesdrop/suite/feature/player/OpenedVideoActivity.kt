package com.avesdrop.suite.feature.player

import androidx.compose.runtime.*
import com.avesdrop.suite.core.opened.OpenedActivity
import java.io.File

/** A video sent from another app: just the player, in a temporary window. */
class OpenedVideoActivity : OpenedActivity() {

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        var page by remember {
            val first = files.first().path
            // "file" queues the videos beside it; several sent together are the queue themselves.
            val src = if (files.size == 1) "file" else "list:" + files.joinToString("\n") { it.path }
            mutableStateOf(PlayingPage(src, first, first, 0L, true, LibraryPage()))
        }
        PlayingContent(
            page = page,
            focused = true,
            onUpdate = { page = it },
            onBack = close,
            onMinimize = { close() },
            standalone = true,
        )
    }
}
