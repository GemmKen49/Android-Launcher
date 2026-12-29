package com.avesdrop.suite.feature.workspace

import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** The shortest piece a clip can be cut down to. */
internal const val MIN_CLIP_MS = 300L

/** How long a picture stays on screen when added, and the longest it can be set to. */
internal const val IMAGE_DEFAULT_MS = 3_000L
internal const val IMAGE_MAX_MS = 600_000L

internal enum class ClipKind { Video, Image, Audio, Text }


internal const val KEY_STRENGTH = 40
internal const val TEXT_DEFAULT_SIZE = 0.08f
internal val TEXT_SIZES = 0.02f..0.3f

/** The size of a picture or video, where 1 fills the frame as far as its shape allows. */
internal val PICTURE_SIZES = 0.05f..5f

/**
 * One item on the timeline: the part [startMs]..[endMs] of a file, played at [speed] and [volume]. A picture or a text
 * has no time of its own: its "part" is simply how long it is shown. The source file itself is never changed; only the
 * export writes a new file.
 *
 * Videos, pictures and texts are all placed the same way: from [atMs] on, in [row] (a higher row covers the ones below),
 * with their middle at [x], [y] of the frame. Sounds have rows of their own and are all heard together.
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
    val atMs: Long = 0L,
    val row: Int = 0,
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val scale: Float = 1f, // of the size that fits the frame; of a text, its letter height as a share of the frame width
    val byWidth: Boolean = false, // [scale] is a share of the frame width instead (from older projects)
    val rotation: Float = 0f, // degrees clockwise, on top of [turns]
    val text: String = "",
    val face: TextFace = TextFace(), // how a text is lettered
    val ink: List<InkStroke> = emptyList(), // a drawing: the strokes its picture is made of, as fractions of that picture
    val fadeInMs: Long = 0L, // of a sound
    val fadeOutMs: Long = 0L,
    val eq: List<Float> = emptyList(), // equaliser gains in decibels, one a band; empty when left alone
    val keys: List<Int> = emptyList(), // green screen: the colors made see-through
    val keyStrength: Int = KEY_STRENGTH,
    val keyFromMs: Long = 0L, // when the green screen starts, counted from the start of the clip
    val keyToMs: Long = 0L, // and when it stops; 0 is the end
    val background: Boolean = false, // in the row under everything, filling the frame
    val entire: Boolean = false, // a background that lasts as long as the video, whatever that comes to
    val fill: Int = 0, // the color of a background that is nothing but one, whose [path] is a picture of it; else 0
) {
    /** How long this clip lasts on the timeline (a faster clip is shorter). */
    val timelineMs: Long get() = ((endMs - startMs) / speed).toLong()
    val endAtMs: Long get() = atMs + timelineMs

    val isSound: Boolean get() = kind == ClipKind.Audio

    val isDrawing: Boolean get() = ink.isNotEmpty()

    /** A picture or text: it has no time of its own and can be shown as long as wanted. */
    val isStill: Boolean get() = kind == ClipKind.Image || kind == ClipKind.Text

    fun isShownAt(timeMs: Long): Boolean = timeMs >= atMs && timeMs < endAtMs

    fun isKeyedAt(timeMs: Long): Boolean {
        val into = timeMs - atMs
        return keys.isNotEmpty() && into >= keyFromMs && (keyToMs <= 0 || into < keyToMs)
    }

    /** The moment of the file shown at [timeMs] of the timeline. */
    fun sourceAt(timeMs: Long): Long =
        if (isStill) 0L else (startMs + ((timeMs - atMs) * speed).toLong()).coerceIn(startMs, maxOf(startMs, endMs - 1))
}

/** Where a point of the timeline falls: the clip, where that clip starts on the timeline, and how far into the clip (in video time). */
internal data class Located(val index: Int, val clipStartMs: Long, val offsetMs: Long)

/** A timeline of nothing but sound is saved as audio; anything with a picture is saved as a video. */
internal val List<Clip>.isAudioOnly: Boolean get() = isNotEmpty() && all { it.kind == ClipKind.Audio }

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
    if (!isAudioOnly || any { !isFlat(it.eq) || it.speed != 1f || it.volume != 1f || it.fadeInMs > 0 || it.fadeOutMs > 0 || it.path != first().path }) {
        return null
    }
    // The pieces must follow each other from the start, in one row.
    val pieces = sortedBy { it.atMs }
    var end = 0L
    pieces.forEach {
        if (it.row != 0 || abs(it.atMs - end) > 1) return null
        end = it.endAtMs
    }
    val first = pieces.first()
    if (size == 1) return SimpleCut(first.startMs, first.endMs, keepSelection = true)
    val last = pieces.last()
    val removedMiddle = size == 2 && first.startMs == 0L && last.endMs == last.sourceDurationMs && first.endMs < last.startMs
    return if (removedMiddle) SimpleCut(first.endMs, last.startMs, keepSelection = false) else null
}

/**
 * How long the timeline is: to the end of what is seen, or with nothing to see, to the end of the last sound. A
 * background for the entire video follows that length and doesn't count, unless there is nothing else.
 */
internal fun List<Clip>.totalMs(): Long =
    filter { !it.isSound && !it.entire }.maxOfOrNull { it.endAtMs }
        ?: filter { !it.entire }.maxOfOrNull { it.endAtMs }
        ?: maxOfOrNull { it.endAtMs }
        ?: 0L

/** A sound and how much of it is heard: what runs past the end of the timeline is not. */
internal data class Heard(val clip: Clip, val lengthMs: Long)

internal fun List<Clip>.heard(): List<Heard> {
    val total = totalMs()
    return filter { it.isSound }.mapNotNull { clip ->
        val length = minOf(clip.timelineMs, total - clip.atMs)
        if (length > 0) Heard(clip, length) else null
    }
}

/** Where the moment [sourceMs] of the file [path] now is on the timeline, or null when it was cut away. */
internal fun List<Clip>.timelineOf(path: String, sourceMs: Long): Long? {
    val clip = firstOrNull { it.path == path && (it.isStill || (sourceMs >= it.startMs && sourceMs < it.endMs)) } ?: return null
    return clip.atMs + if (clip.isStill) 0L else ((sourceMs - clip.startMs) / clip.speed).toLong()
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
                .put("fade", c.transition).put("fadeMs", c.transitionMs)
                .put("at", c.atMs).put("row", c.row).put("x", c.x.toDouble()).put("y", c.y.toDouble())
                .put("scale", c.scale.toDouble()).put("byWidth", c.byWidth).put("angle", c.rotation.toDouble())
                .put("text", c.text).put("face", faceJson(c.face)).put("ink", strokesJson(c.ink))
                .put("fadeIn", c.fadeInMs).put("fadeOut", c.fadeOutMs)
                .put("eq", JSONArray().also { array -> c.eq.forEach { array.put(it.toDouble()) } })
                .put("keys", JSONArray(c.keys)).put("keyStrength", c.keyStrength)
                .put("keyFrom", c.keyFromMs).put("keyTo", c.keyToMs)
                .put("background", c.background).put("entire", c.entire).put("fill", c.fill),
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
            atMs = o.optLong("at"), row = o.optInt("row"),
            x = o.optDouble("x", 0.5).toFloat(), y = o.optDouble("y", 0.5).toFloat(),
            scale = o.optDouble("scale", 1.0).toFloat(), byWidth = o.optBoolean("byWidth"),
            rotation = o.optDouble("angle", 0.0).toFloat(),
            text = o.optString("text"),
            face = o.optJSONObject("face")?.let { faceOf(it) } ?: oldFace(o.optInt("textColor", -1), o.optString("textLook")),
            ink = strokesOf(o.optJSONArray("ink")),
            fadeInMs = o.optLong("fadeIn"), fadeOutMs = o.optLong("fadeOut"),
            eq = o.optJSONArray("eq")?.let { array -> List(array.length()) { array.getDouble(it).toFloat() } }.orEmpty(),
            keys = o.optJSONArray("keys")?.let { keys -> List(keys.length()) { keys.getInt(it) } }.orEmpty(),
            keyStrength = o.optInt("keyStrength", KEY_STRENGTH),
            keyFromMs = o.optLong("keyFrom"), keyToMs = o.optLong("keyTo"),
            background = o.optBoolean("background"), entire = o.optBoolean("entire"), fill = o.optInt("fill"),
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

/** Texts saved before they could be styled in detail had one of three looks. */
internal fun oldFace(color: Int, look: String): TextFace {
    val brightness = (0.299f * (color shr 16 and 255) + 0.587f * (color shr 8 and 255) + 0.114f * (color and 255)) / 255f
    val behind = if (brightness > 0.45f) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    return TextFace(
        color = color,
        outline = look == "Outline" || look.isEmpty(),
        outlineColor = behind,
        outlineWidth = 0.14f,
        box = look == "Box",
        boxColor = behind,
        boxAlpha = 0.75f,
    )
}
