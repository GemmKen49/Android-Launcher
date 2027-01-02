package com.avesdrop.suite.feature.workspace

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.avesdrop.suite.core.opened.OpenedActivity
import com.avesdrop.suite.core.storage.canManageAllFiles
import com.avesdrop.suite.core.storage.requestAllFilesAccess
import java.io.File

/** Videos, pictures and songs sent from another app to be edited: a new project in a window of its own. */
class OpenedWorkspaceActivity : OpenedActivity() {

    private var hasAccess by mutableStateOf(false)
    private var busy = false

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        var request by rememberSaveable { mutableStateOf<String?>(files.joinToString("\n") { it.path }) }
        var openId by rememberSaveable { mutableStateOf<String?>(null) }
        WorkspaceScreen(
            hasAccess = hasAccess,
            onRequestAccess = { requestAllFilesAccess() },
            openRequest = request,
            onOpenRequestHandled = { request = null },
            openId = openId,
            onOpen = { openId = it },
            onBusy = { busy = it },
            onLeave = close,
        )
    }

    override fun onResume() {
        super.onResume()
        hasAccess = canManageAllFiles()
    }
}
