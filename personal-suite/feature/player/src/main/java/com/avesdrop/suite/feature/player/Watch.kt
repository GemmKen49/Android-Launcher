package com.avesdrop.suite.feature.player

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import org.json.JSONObject
import java.io.File

/** How far a video was watched. */
internal class WatchEntry(val positionMs: Long, val durationMs: Long) {
    val fraction: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /** Past 90% counts as watched. */
    val watched: Boolean get() = fraction >= 0.9f
}

/**
 * Where every video was left, kept in a small file so playback continues there next time. The entries are Compose
 * state, so anything showing a video's progress updates as it is watched.
 */
internal object WatchStore {
    private val entries = mutableStateMapOf<String, WatchEntry>()
    private var loaded = false

    private fun file(context: Context) = File(context.applicationContext.filesDir, "watch_progress.json")

    fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val json = JSONObject(file(context).readText())
            for (key in json.keys()) {
                val entry = json.getJSONObject(key)
                entries[key] = WatchEntry(entry.getLong("p"), entry.getLong("d"))
            }
        }
    }

    private fun save(context: Context) {
        val json = JSONObject()
        for ((path, entry) in entries) json.put(path, JSONObject().put("p", entry.positionMs).put("d", entry.durationMs))
        runCatching { file(context).writeText(json.toString()) }
    }

    fun get(path: String): WatchEntry? = entries[path]

    /** Where to start [path]: its saved position, unless it was watched to the end or only just started. */
    fun resumeFrom(path: String): Long = entries[path]?.takeIf { !it.watched && it.positionMs > 5000 }?.positionMs ?: 0L

    fun record(context: Context, path: String, positionMs: Long, durationMs: Long) {
        if (durationMs <= 0) return
        ensureLoaded(context)
        entries[path] = WatchEntry(positionMs.coerceIn(0L, durationMs), durationMs)
        save(context)
    }

    fun markWatched(context: Context, path: String) {
        ensureLoaded(context)
        val duration = entries[path]?.durationMs?.takeIf { it > 0 } ?: 1L
        entries[path] = WatchEntry(duration, duration)
        save(context)
    }

    /** Marks [paths] as watched, or forgets that they were, along with how far they got. */
    fun setWatched(context: Context, paths: List<String>, watched: Boolean) {
        ensureLoaded(context)
        for (path in paths) {
            if (watched) {
                val duration = entries[path]?.durationMs?.takeIf { it > 0 } ?: 1L
                entries[path] = WatchEntry(duration, duration)
            } else {
                entries.remove(path)
            }
        }
        save(context)
    }

    /** After one video was renamed: its progress follows it. */
    fun replacePath(context: Context, oldPath: String, newPath: String) {
        ensureLoaded(context)
        val entry = entries.remove(oldPath) ?: return
        entries[newPath] = entry
        save(context)
    }

    /** After a folder was renamed: the progress of the videos in it follows them. */
    fun replacePrefix(context: Context, oldPrefix: String, newPrefix: String) {
        ensureLoaded(context)
        val moved = entries.filterKeys { it.startsWith(oldPrefix) }
        if (moved.isEmpty()) return
        for ((path, entry) in moved) {
            entries.remove(path)
            entries[newPrefix + path.removePrefix(oldPrefix)] = entry
        }
        save(context)
    }
}
