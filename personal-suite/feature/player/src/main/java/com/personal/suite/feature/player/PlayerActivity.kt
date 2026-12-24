package com.personal.suite.feature.player

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.personal.suite.core.design.SuiteTheme
import com.personal.suite.core.registry.AppEntry
import com.personal.suite.core.registry.EXTRA_OPEN_PATH
import com.personal.suite.core.storage.canManageAllFiles
import com.personal.suite.core.storage.requestAllFilesAccess

/** Registry entry; :app collects these. */
val PlayerApp = AppEntry(
    id = "player",
    labelRes = R.string.feature_player_label,
    iconRes = R.drawable.ic_player,
    activityClassName = PlayerActivity::class.java.name,
)

/**
 * Media Player window: tabs, a video library with playlists, and the player. singleTask, so a video sent from another
 * app (a double tap in Files) arrives in onNewIntent and opens in a new tab of the window that is already there.
 */
class PlayerActivity : ComponentActivity() {

    private var hasAccess by mutableStateOf(false)
    private var openRequest by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only the first creation: a rotation must not open the same video again.
        if (savedInstanceState == null) openRequest = intent.getStringExtra(EXTRA_OPEN_PATH)
        setContent {
            SuiteTheme {
                PlayerScreen(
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

    // The user grants access in system settings, so re-check every time we come back.
    override fun onResume() {
        super.onResume()
        hasAccess = canManageAllFiles()
    }
}
