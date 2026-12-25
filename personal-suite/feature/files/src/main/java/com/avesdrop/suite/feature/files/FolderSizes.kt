package com.avesdrop.suite.feature.files

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.coroutineContext

/** Everything inside a folder, subfolders included. */
internal data class FolderStat(val size: Long, val items: Int)

/**
 * Folder totals, counted once in the background and kept until files change. The entries are Compose state, so each
 * folder's row fills in as soon as that folder has been counted.
 */
internal object FolderSizes {
    private val known = mutableStateMapOf<String, FolderStat>()
    private var generation = -1

    operator fun get(path: String): FolderStat? = known[path]

    /** Counts [dir] and everything under it; [tick] is the file-change counter. */
    suspend fun measure(dir: File, tick: Int) = withContext(Dispatchers.IO) {
        synchronized(this@FolderSizes) {
            if (tick > generation) {
                generation = tick
                known.clear()
            }
        }
        if (known[dir.path] == null) walk(dir, tick)
    }

    private suspend fun walk(dir: File, tick: Int): FolderStat {
        coroutineContext.ensureActive()
        var size = 0L
        var items = 0
        for (child in dir.listFiles().orEmpty()) {
            items++
            if (child.isDirectory) {
                // A link to a folder is counted as an item but not followed.
                if (Files.isSymbolicLink(child.toPath())) continue
                val inner = known[child.path] ?: walk(child, tick)
                size += inner.size
                items += inner.items
            } else {
                size += child.length()
            }
        }
        val stat = FolderStat(size, items)
        // A walk that started before the last change must not put old figures back.
        synchronized(this) { if (tick == generation) known[dir.path] = stat }
        return stat
    }
}
