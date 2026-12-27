package com.avesdrop.suite.feature.workspace

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** The shortest piece a clip can be cut down to. */
internal const val MIN_CLIP_MS = 300L

/** How long a picture stays on screen when added, and the longest it can be set to. */
internal const val IMAGE_DEFAULT_MS = 3_000L
internal const val IMAGE_MAX_MS = 60_000L

internal enum class ClipKind { Video, Image, Audio }

/**
 * One clip on the timeline: the part [startMs]..[endMs] of a file, played at [speed] and [volume].
 * A picture has no time of its own: its "part" is simply how long it is shown.
 * The source file itself is never changed; only the export writes a new file.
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
    val kind: ClipKind = ClipKind.Video,
    val turns: Int = 0, // quarter turns clockwise, after mirroring
    val mirror: Boolean = false,
    val crop: CropFractions = CropFractions(0f, 0f, 1f, 1f), // of the upright picture, before mirroring and turning
    val look: Look = Look(),
    val transition: Int = TRANSITION_NONE, // the fade after this clip
    val transitionMs: Long = TRANSITION_DEFAULT_MS,
) {
    /** How long this clip lasts on the timeline (a faster clip is shorter). */
    val timelineMs: Long get() = ((endMs - startMs) / speed).toLong()
}

/** Where a point of the timeline falls: the clip, where that clip starts on the timeline, and how far into the clip (in video time). */
internal data class Located(val index: Int, val clipStartMs: Long, val offsetMs: Long)

/** A timeline of nothing but sound is saved as audio; anything with a picture is saved as a video. */
internal val List<Clip>.isAudioOnly: Boolean get() = isNotEmpty() && all { it.kind == ClipKind.Audio }

/** The main track holds either sound or pictures; sound under pictures goes on the Music or Voice track. */
internal fun List<Clip>.accepts(kind: ClipKind): Boolean = isEmpty() || (kind == ClipKind.Audio) == isAudioOnly

internal data class FrameSize(val width: Int, val height: Int)

/** A picture of the shape [width]:[height] whose shorter side is [shortSide], with the even sides encoders need. */
internal fun frameSize(width: Int, height: Int, shortSide: Int): FrameSize {
    val long = maxOf(width, height).toFloat()
    val short = minOf(width, height).toFloat()
    // Very wide shapes are scaled down so the long side stays within what encoders accept.
    val scale = minOf(shortSide / short, 3840f / long)
    fun even(side: Int) = ((side * scale).toInt() / 2 * 2).coerceAtLeast(2)
    return FrameSize(even(width), even(height))
}

/** A trim or cut of one audio file, which can be saved without re-encoding the sound. */
internal data class SimpleCut(val startMs: Long, val endMs: Long, val keepSelection: Boolean)

internal fun List<Clip>.simpleCut(): SimpleCut? {
    if (!isAudioOnly || any { it.speed != 1f || it.volume != 1f || it.path != first().path }) return null
    val first = first()
    if (size == 1) return SimpleCut(first.startMs, first.endMs, keepSelection = true)
    val last = last()
    val removedMiddle = size == 2 && first.startMs == 0L && last.endMs == last.sourceDurationMs && first.endMs < last.startMs
    return if (removedMiddle) SimpleCut(first.endMs, last.startMs, keepSelection = false) else null
}

internal fun List<Clip>.totalMs(): Long = sumOf { it.timelineMs }

internal fun List<Clip>.startOf(index: Int): Long = take(index).sumOf { it.timelineMs }

/** Where the moment [sourceMs] of the file [path] now is on the timeline, or null when it was cut away. */
internal fun List<Clip>.timelineOf(path: String, sourceMs: Long): Long? {
    val index = indexOfFirst { it.path == path && (it.kind == ClipKind.Image || (sourceMs >= it.startMs && sourceMs < it.endMs)) }
    if (index < 0) return null
    val clip = this[index]
    val into = if (clip.kind == ClipKind.Image) 0L else ((sourceMs - clip.startMs) / clip.speed).toLong()
    return startOf(index) + into
}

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
                .put("speed", c.speed.toDouble()).put("volume", c.volume.toDouble())
                .put("kind", c.kind.name)
                .put("turns", c.turns).put("mirror", c.mirror)
                .put("l", c.crop.left.toDouble()).put("t", c.crop.top.toDouble())
                .put("r", c.crop.right.toDouble()).put("b", c.crop.bottom.toDouble())
                .put("filter", c.look.filter).put("bright", c.look.brightness.toDouble())
                .put("contrast", c.look.contrast.toDouble()).put("saturation", c.look.saturation.toDouble())
                .put("warmth", c.look.warmth.toDouble())
                .put("fade", c.transition).put("fadeMs", c.transitionMs),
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
            kind = ClipKind.entries.firstOrNull { it.name == o.optString("kind") } ?: ClipKind.Video,
            turns = o.optInt("turns"), mirror = o.optBoolean("mirror"),
            crop = CropFractions(
                o.optDouble("l", 0.0).toFloat(), o.optDouble("t", 0.0).toFloat(),
                o.optDouble("r", 1.0).toFloat(), o.optDouble("b", 1.0).toFloat(),
            ),
            look = Look(
                o.optString("filter"), o.optDouble("bright", 0.0).toFloat(), o.optDouble("contrast", 1.0).toFloat(),
                o.optDouble("saturation", 1.0).toFloat(), o.optDouble("warmth", 0.0).toFloat(),
            ),
            transition = o.optInt("fade"), transitionMs = o.optLong("fadeMs", TRANSITION_DEFAULT_MS),
        )
    }
} catch (e: Exception) {
    emptyList()
}

/** "00:07", or "1:02:03" from an hour up. */
internal fun timelineClock(ms: Long): String {
    val total = ms.coerceAtLeast(0) / 1000
    return if (total >= 3600) {
        String.format(Locale.US, "%d:%02d:%02d", total / 3600, total % 3600 / 60, total % 60)
    } else {
        String.format(Locale.US, "%02d:%02d", total / 60, total % 60)
    }
}

/** "1:02.3" */
internal fun editorClock(ms: Long): String {
    val total = ms.coerceAtLeast(0)
    return String.format(Locale.US, "%d:%04.1f", total / 60_000, (total % 60_000) / 1000.0)
}
