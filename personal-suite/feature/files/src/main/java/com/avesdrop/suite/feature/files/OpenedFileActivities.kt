package com.avesdrop.suite.feature.files

import androidx.compose.runtime.*
import com.avesdrop.suite.core.opened.OpenedActivity
import java.io.File

/** A text file sent from another app: the editor, in a temporary window. */
class OpenedTextActivity : OpenedActivity() {

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        TextEditorScreen(file = files.first(), onClose = close)
    }
}

/** An archive sent from another app: the archive browser, in a temporary window. */
class OpenedArchiveActivity : OpenedActivity() {

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        ArchiveScreen(file = files.first(), onClose = close)
    }
}
