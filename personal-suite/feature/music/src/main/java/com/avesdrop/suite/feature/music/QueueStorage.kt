package com.avesdrop.suite.feature.music

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Keeps the [QueueBoard] in a JSON file in the app's storage. */
internal class QueueStorage(context: Context) {

    private val file = AtomicFile(File(context.applicationContext.filesDir, "queues_music.json"))

    fun load(): QueueBoard = runCatching {
        val root = JSONObject(String(file.readFully(), Charsets.UTF_8))
        val array = root.getJSONArray("queues")
        val queues = (0 until array.length()).map { i ->
            val queue = array.getJSONObject(i)
            val tracks = queue.getJSONArray("tracks")
            SavedQueue(
                id = queue.getInt("id"),
                name = queue.getString("name"),
                tracks = (0 until tracks.length()).map { t ->
                    val track = tracks.getJSONObject(t)
                    Track(track.getString("p"), track.getString("t"), track.optString("a"), track.optString("l"))
                },
                index = queue.optInt("index"),
                positionMs = queue.optLong("position"),
            )
        }
        if (queues.isEmpty()) QueueBoard()
        else QueueBoard(queues, root.optInt("active", queues.first().id), root.optBoolean("shuffle"), root.optInt("repeat"))
    }.getOrDefault(QueueBoard())

    /** Writes in the background, in the order asked; a write cut short leaves the previous file intact. */
    fun save(board: QueueBoard) {
        writer.execute {
            val queues = JSONArray()
            for (queue in board.queues) {
                val tracks = JSONArray()
                for (track in queue.tracks) {
                    tracks.put(JSONObject().put("p", track.path).put("t", track.title).put("a", track.artist).put("l", track.album))
                }
                queues.put(
                    JSONObject().put("id", queue.id).put("name", queue.name).put("tracks", tracks)
                        .put("index", queue.index).put("position", queue.positionMs),
                )
            }
            val root = JSONObject().put("active", board.activeId).put("shuffle", board.shuffle)
                .put("repeat", board.repeat).put("queues", queues)
            runCatching {
                val stream = file.startWrite()
                try {
                    stream.write(root.toString().toByteArray(Charsets.UTF_8))
                    file.finishWrite(stream)
                } catch (e: Exception) {
                    file.failWrite(stream)
                }
            }
        }
    }

    private companion object {
        val writer = Executors.newSingleThreadExecutor()
    }
}
