package com.avesdrop.suite.feature.music

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avesdrop.suite.core.design.SuiteTheme
import com.avesdrop.suite.core.registry.AppEntry
import com.avesdrop.suite.core.registry.EXTRA_OPEN_PATH
import com.avesdrop.suite.core.storage.canManageAllFiles
import com.avesdrop.suite.core.storage.requestAllFilesAccess

/** Set by the launcher's player: open straight onto the current song. */
internal const val EXTRA_NOW_PLAYING = "com.avesdrop.suite.music.NOW_PLAYING"

/** Registry entry; :app collects these. */
val MusicApp = AppEntry(
    id = "music",
    labelRes = R.string.feature_music_label,
    iconRes = R.drawable.ic_music,
    activityClassName = MusicActivity::class.java.name,
)

/**
 * Music window: songs, queue, playlists and the full-screen player. The playing itself happens in [MusicService],
 * so music keeps going when this window is closed. singleTop: a song sent from Files arrives in onNewIntent.
 */
class MusicActivity : ComponentActivity() {

    private var hasAccess by mutableStateOf(false)
    private var resumeTick by mutableIntStateOf(0)
    private var openRequest by mutableStateOf<String?>(null)
    private var openPlayer by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            openRequest = intent.getStringExtra(EXTRA_OPEN_PATH)
            openPlayer = intent.getBooleanExtra(EXTRA_NOW_PLAYING, false)
        }
        setContent {
            SuiteTheme {
                MusicScreen(
                    hasAccess = hasAccess,
                    onRequestAccess = { requestAllFilesAccess() },
                    resumeTick = resumeTick,
                    openRequest = openRequest,
                    onOpenRequestHandled = { openRequest = null },
                    openPlayer = openPlayer,
                    onOpenPlayerHandled = { openPlayer = false },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_PATH)?.let { openRequest = it }
        if (intent.getBooleanExtra(EXTRA_NOW_PLAYING, false)) openPlayer = true
    }

    // The user grants access in system settings, and new songs may have appeared: refresh every time we come back.
    override fun onResume() {
        super.onResume()
        hasAccess = canManageAllFiles()
        resumeTick++
    }
}
