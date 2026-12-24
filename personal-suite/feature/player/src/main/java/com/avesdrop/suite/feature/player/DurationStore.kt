package com.avesdrop.suite.feature.player

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * The length of every film file, read once and kept until the file changes. The entries are Compose state, so totals
 * appear as soon as all of their files have been read.
 */
internal object DurationStore {
    private class Entry(val size: Long, val modified: Long, val durationMs: Long)

    private val entries = mutableStateMapOf<String, Entry>()
    private val lock = Mutex()
    private var loaded = false

    private fun store(context: Context) = File(context.applicationContext.filesDir, "video_durations.json")

    /** The summed length of [files], or null while one of them has not been read yet. */
    fun total(files: List<MovieFile>): Long? {
        var sum = 0L
        for (file in files) sum += entries[file.file.path]?.durationMs ?: return null
        return sum
    }

    suspend fun measure(context: Context, files: List<File>) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!loaded) {
                loaded = true
                runCatching {
                    val json = JSONObject(store(context).readText())
                    for (path in json.keys()) {
                        val v = json.getJSONArray(path)
                        entries[path] = Entry(v.getLong(0), v.getLong(1), v.getLong(2))
                    }
                }
            }
            var unsaved = 0
            fun save() {
                val json = JSONObject()
                for ((path, e) in entries.toMap()) json.put(path, JSONArray().put(e.size).put(e.modified).put(e.durationMs))
                runCatching { store(context).writeText(json.toString()) }
                unsaved = 0
            }
            for (file in files) {
                coroutineContext.ensureActive()
                val known = entries[file.path]
                if (known != null && known.size == file.length() && known.modified == file.lastModified()) continue
                // A file that can't be read counts as zero, so one bad file doesn't hide the whole total.
                entries[file.path] = Entry(file.length(), file.lastModified(), read(file))
                if (++unsaved >= 20) save()
            }
            if (unsaved > 0) save()
        }
    }

    private fun read(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            retriever.release()
        }
    }
}
