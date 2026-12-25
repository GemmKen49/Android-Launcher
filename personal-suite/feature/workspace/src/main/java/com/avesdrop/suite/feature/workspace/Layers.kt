package com.avesdrop.suite.feature.workspace

import org.json.JSONArray
import org.json.JSONObject

/** The extra sound tracks under the main timeline. */
internal enum class Lane { Music, Voice }

/** The longest a fade can be set to. */
internal const val MAX_FADE_MS = 10_000L

/**
 * A sound on one of the extra tracks: the part [startMs]..[endMs] of a file, starting at [atMs] on the timeline.
 * It stays at that time when the main clips are edited.
 */
internal data class AudioLayer(
    val id: Long,
    val path: String,
    val name: String,
    val sourceDurationMs: Long,
    val startMs: Long,
    val endMs: Long,
    val atMs: Long,
    val lane: Lane,
    val volume: Float = 1f,
    val fadeInMs: Long = 0L,
    val fadeOutMs: Long = 0L,
) {
    val lengthMs: Long get() = endMs - startMs
}

/** A layer and how much of it is actually heard. */
internal data class Heard(val layer: AudioLayer, val lengthMs: Long) {
    val endAtMs: Long get() = layer.atMs + lengthMs
}

/**
 * What one track plays on a timeline of [totalMs]: each sound runs until it is used up, the next one on the same track
 * starts, or the main timeline ends, whichever comes first. Sounds left with nothing to play are dropped.
 */
internal fun List<AudioLayer>.heard(lane: Lane, totalMs: Long): List<Heard> {
    val sorted = filter { it.lane == lane }.sortedBy { it.atMs }
    return sorted.mapIndexedNotNull { i, layer ->
        val next = sorted.getOrNull(i + 1)?.atMs ?: Long.MAX_VALUE
        val end = minOf(layer.atMs + layer.lengthMs, next, totalMs)
        if (end > layer.atMs) Heard(layer, end - layer.atMs) else null
    }
}

/**
 * Where a sound dropped at [fromMs] on [lane] would start: there, or right after the sound already playing there.
 * Null when that leaves no room before the end of the timeline. [ignore] is the sound being moved.
 */
internal fun List<AudioLayer>.freeSpot(lane: Lane, fromMs: Long, totalMs: Long, ignore: Long? = null): Long? {
    var at = fromMs.coerceAtLeast(0L)
    filter { it.id != ignore }.heard(lane, totalMs).forEach {
        if (at >= it.layer.atMs && at < it.endAtMs) at = it.endAtMs
    }
    return at.takeIf { totalMs - it >= MIN_CLIP_MS }
}

/**
 * Loudness from 0 to 1 at position [at] of a sound [length] long, fading in over [fadeIn] and out over [fadeOut].
 * All four use the same unit (samples in the export, milliseconds in the preview). It is exactly 1 only for
 * fadeIn <= at < length - fadeOut.
 */
internal fun fadeGain(at: Long, length: Long, fadeIn: Long, fadeOut: Long): Float {
    var gain = 1f
    if (at < fadeIn) gain = at.toFloat() / fadeIn
    if (fadeOut > 0 && at >= length - fadeOut) gain = minOf(gain, (length - at - 1).toFloat() / fadeOut)
    return gain.coerceIn(0f, 1f)
}

/** The whole timeline: the main track and the sounds under it. */
internal data class Project(val clips: List<Clip> = emptyList(), val layers: List<AudioLayer> = emptyList())

internal fun Project.encode(): String {
    val array = JSONArray()
    layers.forEach { l ->
        array.put(
            JSONObject()
                .put("id", l.id).put("path", l.path).put("name", l.name)
                .put("src", l.sourceDurationMs).put("start", l.startMs).put("end", l.endMs).put("at", l.atMs)
                .put("lane", l.lane.name).put("volume", l.volume.toDouble())
                .put("fadeIn", l.fadeInMs).put("fadeOut", l.fadeOutMs),
        )
    }
    return JSONObject().put("clips", clips.encode()).put("layers", array).toString()
}

internal fun decodeProject(json: String): Project = try {
    val root = JSONObject(json)
    val array = root.getJSONArray("layers")
    val layers = (0 until array.length()).map { i ->
        val o = array.getJSONObject(i)
        AudioLayer(
            id = o.getLong("id"), path = o.getString("path"), name = o.getString("name"),
            sourceDurationMs = o.getLong("src"), startMs = o.getLong("start"), endMs = o.getLong("end"),
            atMs = o.getLong("at"),
            lane = Lane.entries.firstOrNull { it.name == o.optString("lane") } ?: Lane.Music,
            volume = o.optDouble("volume", 1.0).toFloat(),
            fadeInMs = o.optLong("fadeIn"), fadeOutMs = o.optLong("fadeOut"),
        )
    }
    Project(decodeClips(root.getString("clips")), layers)
} catch (e: Exception) {
    Project()
}
