package com.avesdrop.suite.feature.workspace

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** The shortest piece a clip can be cut down to. */
internal const val MIN_CLIP_MS = 300L

/**
 * One clip on the timeline: the part [startMs]..[endMs] of a video file, played at [speed] and [volume].
 * The video file itself is never changed; only the export writes a new file.
 */
internal data class Clip(
    val id: Long,
    val path: String,
    val name: String,
    val sourceDurationMs: Long,
    val startMs: Long,
    val endMs: Long,
    val speed: Float = 1f,
    val volume: Float = 1f,
) {
    /** How long this clip lasts on the timeline (a faster clip is shorter). */
    val timelineMs: Long get() = ((endMs - startMs) / speed).toLong()
}

/** Where a point of the timeline falls: the clip, where that clip starts on the timeline, and how far into the clip (in video time). */
internal data class Located(val index: Int, val clipStartMs: Long, val offsetMs: Long)

internal fun List<Clip>.totalMs(): Long = sumOf { it.timelineMs }

internal fun List<Clip>.startOf(index: Int): Long = take(index).sumOf { it.timelineMs }

internal fun List<Clip>.locate(timeMs: Long): Located? {
    if (isEmpty()) return null
    var start = 0L
    forEachIndexed { index, clip ->
        val length = clip.timelineMs
        if (timeMs < start + length) {
            return Located(index, start, ((timeMs - start).coerceAtLeast(0) * clip.speed).toLong())
        }
        start += length
    }
    val last = last()
    return Located(lastIndex, start - last.timelineMs, last.endMs - last.startMs)
}

internal fun List<Clip>.encode(): String {
    val array = JSONArray()
    forEach { c ->
        array.put(
            JSONObject()
                .put("id", c.id).put("path", c.path).put("name", c.name)
                .put("src", c.sourceDurationMs).put("start", c.startMs).put("end", c.endMs)
                .put("speed", c.speed.toDouble()).put("volume", c.volume.toDouble()),
        )
    }
    return array.toString()
}

internal fun decodeClips(json: String): List<Clip> = try {
    val array = JSONArray(json)
    (0 until array.length()).map { i ->
        val o = array.getJSONObject(i)
        Clip(
            id = o.getLong("id"), path = o.getString("path"), name = o.getString("name"),
            sourceDurationMs = o.getLong("src"), startMs = o.getLong("start"), endMs = o.getLong("end"),
            speed = o.optDouble("speed", 1.0).toFloat(), volume = o.optDouble("volume", 1.0).toFloat(),
        )
    }
} catch (e: Exception) {
    emptyList()
}

/** "1:02.3" */
internal fun editorClock(ms: Long): String {
    val total = ms.coerceAtLeast(0)
    return String.format(Locale.US, "%d:%04.1f", total / 60_000, (total % 60_000) / 1000.0)
}
