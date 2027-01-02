package com.avesdrop.suite.feature.documents

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avesdrop.suite.core.design.SuiteTheme
import com.avesdrop.suite.core.registry.AppEntry
import com.avesdrop.suite.core.registry.EXTRA_OPEN_PATH
import com.avesdrop.suite.core.storage.canManageAllFiles
import com.avesdrop.suite.core.storage.requestAllFilesAccess

/** Registry entry; :app collects these. */
val DocumentsApp = AppEntry(
    id = "documents",
    labelRes = R.string.feature_documents_label,
    iconRes = R.drawable.ic_documents,
    activityClassName = DocumentsActivity::class.java.name,
)

/**
 * The Documents home: where you left off, and every PDF. Files open in [DocumentViewerActivity]. singleTop, so a
 * PDF opened from the File Manager reaches this window through onNewIntent and is passed on.
 */
class DocumentsActivity : ComponentActivity() {

    private var hasAccess by mutableStateOf(false)
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Started only to show a file: hand it to the viewer and leave nothing behind.
        val path = intent.getStringExtra(EXTRA_OPEN_PATH)
        if (savedInstanceState == null && path != null) {
            openInViewer(path)
            finishAndRemoveTask()
            return
        }
        enableEdgeToEdge()
        setContent {
            SuiteTheme {
                DocumentsScreen(
                    hasAccess = hasAccess,
                    onRequestAccess = { requestAllFilesAccess() },
                    resumeTick = resumeTick,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_PATH)?.let { openInViewer(it) }
    }

    // The user grants access in system settings, so re-check every time we come back.
    override fun onResume() {
        super.onResume()
        hasAccess = canManageAllFiles()
        resumeTick++
    }
}

/** The PDF viewer with tabs, in a window of its own. */
class DocumentViewerActivity : ComponentActivity() {

    private var hasAccess by mutableStateOf(false)
    private var openRequest by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only the first creation: a rotation must not re-open the same file.
        if (savedInstanceState == null) openRequest = intent.getStringExtra(EXTRA_OPEN_PATH)
        setContent {
            SuiteTheme {
                DocumentViewerScreen(
                    hasAccess = hasAccess,
                    onRequestAccess = { requestAllFilesAccess() },
                    // Closing the last tab closes the window and removes it from Recents.
                    onAllTabsClosed = { finishAndRemoveTask() },
                    openRequest = openRequest,
                    onOpenRequestHandled = { openRequest = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_PATH)?.let { openRequest = it }
    }

    override fun onResume() {
        super.onResume()
        hasAccess = canManageAllFiles()
    }

    // Passwords typed in this window are dropped with it.
    override fun onDestroy() {
        if (isFinishing) PdfPasswords.forget()
        super.onDestroy()
    }
}
