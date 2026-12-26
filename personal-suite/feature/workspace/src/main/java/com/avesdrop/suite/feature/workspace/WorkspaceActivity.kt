package com.avesdrop.suite.feature.workspace

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avesdrop.suite.core.design.SuiteTheme
import com.avesdrop.suite.core.registry.AppEntry
import com.avesdrop.suite.core.registry.EXTRA_OPEN_PATH
import com.avesdrop.suite.core.storage.canManageAllFiles
import com.avesdrop.suite.core.storage.requestAllFilesAccess

/** Registry entry; :app collects these. */
val WorkspaceApp = AppEntry(
    id = "workspace",
    labelRes = R.string.feature_workspace_label,
    iconRes = R.drawable.ic_workspace,
    activityClassName = WorkspaceActivity::class.java.name,
)

/** The editors: one for video, pictures and audio on a timeline, one for single photos. */
class WorkspaceActivity : ComponentActivity() {

    private var hasAccess by mutableStateOf(false)
    private var openRequest by mutableStateOf<String?>(null)
    private var openId by mutableStateOf<String?>(null) // the project being edited; null shows the project list
    private var busy = false // an export or a save is running

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openRequest = intent.getStringExtra(EXTRA_OPEN_PATH)
        openId = savedInstanceState?.getString(KEY_OPEN_ID)
        setContent {
            SuiteTheme {
                WorkspaceScreen(
                    hasAccess = hasAccess,
                    onRequestAccess = { requestAllFilesAccess() },
                    openRequest = openRequest,
                    onOpenRequestHandled = { openRequest = null },
                    openId = openId,
                    onOpen = { openId = it },
                    onBusy = { busy = it },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val path = intent.getStringExtra(EXTRA_OPEN_PATH)
        if (path != null) {
            openRequest = path
        } else if (!busy) {
            openId = null // opened afresh from the home screen: start at the projects
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_OPEN_ID, openId)
    }

    override fun onResume() {
        super.onResume()
        hasAccess = canManageAllFiles()
    }

    private companion object {
        const val KEY_OPEN_ID = "open_project"
    }
}
