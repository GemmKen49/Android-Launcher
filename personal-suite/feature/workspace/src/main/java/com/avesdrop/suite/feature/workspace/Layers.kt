package com.avesdrop.suite.feature.workspace

import org.json.JSONArray
import org.json.JSONObject

/** The longest a fade can be set to. */
internal const val MAX_FADE_MS = 10_000L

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

/** The picture shapes a project can be set to; "" keeps the shape of the first clip. */
internal val RATIOS = listOf("", "9:16", "16:9", "1:1", "4:5", "4:3", "3:4")

/** The export sizes, as the length of the picture's shorter side. */
/** The sides a canvas can have, in pixels; video encoders take only even ones. */
internal val CANVAS_SIDES = 64..3840

internal val CANVAS_PRESETS = listOf(
    1080 to 1920, 1920 to 1080, 1080 to 1080, 1080 to 1350, 720 to 1280, 1280 to 720, 2160 to 3840, 3840 to 2160,
)

internal fun canvasSide(pixels: Int): Int = pixels.coerceIn(CANVAS_SIDES.first, CANVAS_SIDES.last) / 2 * 2

internal val Project.canvas: FrameSize?
    get() = if (canvasWidth > 0 && canvasHeight > 0) FrameSize(canvasSide(canvasWidth), canvasSide(canvasHeight)) else null

internal val RESOLUTIONS = listOf(480, 720, 1080, 2160)

/** The whole video or audio project: what is on the timeline and how it is shown and exported. */
internal data class Project(
    val clips: List<Clip> = emptyList(),
    val muted: Boolean = false, // the videos' own sound is off
    val ratio: String = "",
    val resolution: Int = 1080,
    val canvasWidth: Int = 0, // pixels of a canvas set by hand, in place of the ratio and resolution; 0 when there is none
    val canvasHeight: Int = 0,
    val coverPath: String = "", // the picture chosen for the project list; "" uses the first clip
    val coverMs: Long = 0L,
    val coverImage: Boolean = false, // [coverPath] is a picture chosen for the cover, not a moment of the video
    val coverAtMs: Long = -1L, // the moment on the timeline chosen as cover, -1 when none was
) {
    /** Muting is for the sound of videos; a sound-only project has nothing else to hear. */
    val silenced: Boolean get() = muted && !clips.isAudioOnly
}

/** The picture (file and time in it) that stands for the project, or null when there is nothing to show. */
/** The picture standing for the project before its own has been drawn: the chosen one, or the first clip's. */
internal fun Project.cover(): Pair<String, Long>? {
    if (coverImage && coverPath.isNotEmpty()) return coverPath to 0L
    val first = clips.filter { (it.kind == ClipKind.Video || it.kind == ClipKind.Image) && !it.isDrawing && it.fill == 0 }
        .minWithOrNull(compareBy<Clip>({ it.background }, { it.atMs })) ?: return null
    return first.path to if (first.isStill) 0L else first.startMs
}

/**
 * With [picked] added: videos and pictures to the end of the first row. Sounds go to the end too while there is nothing
 * to see, and otherwise start at [playheadMs], heard along with whatever else is playing there. Such a sound is cut so
 * that it ends with the picture, and one for which no time is left after those before it is not added.
 */
internal fun Project.adding(picked: List<Clip>, playheadMs: Long): Project {
    val visuals = picked.filter { !it.isSound }
    val sounds = picked.filter { it.isSound }
    var result = clips + visuals.appendedTo(clips)
    result = if (result.all { it.isSound }) {
        result + sounds.appendedTo(result)
    } else {
        val total = result.totalMs()
        var at = if (total - playheadMs < MIN_CLIP_MS) 0L else playheadMs
        result + sounds.mapNotNull { sound ->
            val room = total - at
            if (room < MIN_CLIP_MS) return@mapNotNull null
            val end = minOf(sound.endMs, sound.startMs + (room * sound.speed).toLong())
            val fitted = sound.copy(endMs = end, atMs = at)
            at += fitted.timelineMs
            fitted.copy(row = result.rowAbove(fitted.atMs, fitted.timelineMs, sound = true))
        }
    }
    return copy(clips = result.settled())
}

internal fun Project.encode(): String = JSONObject()
    .put("clips", clips.encode()).put("rows", 1)
    .put("muted", muted).put("ratio", ratio).put("resolution", resolution)
    .put("canvasW", canvasWidth).put("canvasH", canvasHeight)
    .put("cover", coverPath).put("coverMs", coverMs)
    .put("coverImage", coverImage).put("coverAt", coverAtMs)
    .toString()

internal fun decodeProject(json: String): Project = try {
    val root = JSONObject(json)
    var project = Project(
        clips = decodeClips(root.getString("clips")),
        muted = root.optBoolean("muted"),
        ratio = root.optString("ratio"),
        resolution = root.optInt("resolution", 1080),
        canvasWidth = root.optInt("canvasW"),
        canvasHeight = root.optInt("canvasH"),
        coverPath = root.optString("cover"),
        coverMs = root.optLong("coverMs"),
        coverImage = root.optBoolean("coverImage"),
        coverAtMs = root.optLong("coverAt", -1L),
    )
    if (!root.has("rows")) project = project.upgraded(root.optJSONArray("overlays") ?: JSONArray())
    project.withOldTracks(root.optJSONArray("layers"))
} catch (e: Exception) {
    Project()
}

/**
 * A project saved when sounds under the picture had a Music and a Voice track of their own. They become sounds like any
 * other, each as long as it was heard: until the next one on its track, or the end of the picture.
 */
private fun Project.withOldTracks(array: JSONArray?): Project {
    if (array == null || array.length() == 0) return this
    val old = List(array.length()) { array.getJSONObject(it) }
    val total = clips.totalMs()
    val sounds = old.mapNotNull { o ->
        val at = o.getLong("at")
        val start = o.getLong("start")
        val next = old.filter { it.optString("lane") == o.optString("lane") && it.getLong("at") > at }
            .minOfOrNull { it.getLong("at") } ?: Long.MAX_VALUE
        val length = minOf(o.getLong("end") - start, next - at, if (total > 0) total - at else Long.MAX_VALUE)
        if (length <= 0) {
            null
        } else {
            Clip(
                id = o.getLong("id"), path = o.getString("path"), name = o.getString("name"),
                sourceDurationMs = o.getLong("src"), startMs = start, endMs = start + length,
                volume = o.optDouble("volume", 1.0).toFloat(), kind = ClipKind.Audio,
                atMs = at, row = if (o.optString("lane") == "Voice") 1 else 0,
                fadeInMs = o.optLong("fadeIn"), fadeOutMs = o.optLong("fadeOut"),
            )
        }
    }
    return copy(clips = (clips + sounds).settled())
}

/**
 * A project saved before there were rows: its clips followed each other, and text, pictures and videos on top were kept
 * apart. They all become items on the timeline, the ones on top in rows above.
 */
private fun Project.upgraded(tops: JSONArray): Project {
    var at = 0L
    val main = clips.map { clip -> clip.copy(atMs = at).also { at += clip.timelineMs } }
    val above = (0 until tops.length()).map { i ->
        val o = tops.getJSONObject(i)
        val kind = when (o.optString("kind")) {
            "Video" -> ClipKind.Video
            "Image" -> ClipKind.Image
            else -> ClipKind.Text
        }
        val start = if (kind == ClipKind.Video) o.optLong("start") else 0L
        val path = o.optString("path")
        Clip(
            id = o.getLong("id"), path = path,
            name = if (kind == ClipKind.Text) o.optString("text") else path.substringAfterLast('/'),
            sourceDurationMs = if (kind == ClipKind.Video) o.optLong("src") else IMAGE_MAX_MS,
            startMs = start, endMs = start + o.getLong("length"),
            volume = o.optDouble("volume", 1.0).toFloat(), kind = kind,
            atMs = o.getLong("at"), row = 1 + i,
            x = o.optDouble("x", 0.5).toFloat(), y = o.optDouble("y", 0.5).toFloat(),
            scale = o.getDouble("size").toFloat(), byWidth = kind != ClipKind.Text,
            rotation = o.optDouble("rotation", 0.0).toFloat(),
            text = o.optString("text"), face = oldFace(o.optInt("color", -1), o.optString("look")),
            keys = o.optJSONArray("keys")?.let { keys -> List(keys.length()) { keys.getInt(it) } }.orEmpty(),
            keyStrength = o.optInt("keyStrength", KEY_STRENGTH),
            keyFromMs = o.optLong("keyFrom"), keyToMs = o.optLong("keyTo"),
        )
    }
    val all = (main + above).settled()
    // A cover chosen as a moment of a file is kept as the moment on the timeline.
    val moment = if (!coverImage && coverAtMs < 0 && coverPath.isNotEmpty()) main.timelineOf(coverPath, coverMs) ?: -1L else coverAtMs
    return copy(clips = all, coverAtMs = moment)
}
