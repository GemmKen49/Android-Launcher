package com.avesdrop.suite.feature.music

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import com.avesdrop.suite.core.media.PlaylistStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Goes up when a song's file was changed from inside the app, so that lists and covers are read again. */
internal val libraryVersion = mutableIntStateOf(0)

// Not the screen's own scope: what follows a change must happen even if the screen is closed right away.
private val changes = MainScope()

/** Playlists, queues, covers and the song list follow a file that was edited or renamed in its properties. */
internal fun musicFileChanged(context: Context, old: File, now: File) {
    val app = context.applicationContext
    changes.launch {
        if (old.path != now.path) PlaylistStore.get(app, "music").replacePath(old.path, now.path)
        val song = withContext(Dispatchers.IO) { loadSongs(app).firstOrNull { it.path == now.path } }
        forgetArtwork(old.path)
        forgetArtwork(now.path)
        QueueManager.fileChanged(old.path, now.path, song)
        libraryVersion.intValue++
    }
}
