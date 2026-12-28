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

/** The picture shapes a project can be set to; "" keeps the shape of the first clip. */
internal val RATIOS = listOf("", "9:16", "16:9", "1:1", "4:5", "4:3", "3:4")

/** The export sizes, as the length of the picture's shorter side. */
internal val RESOLUTIONS = listOf(480, 720, 1080, 2160)

/** The whole video or audio project: the main track, the sounds under it, and how it is shown and exported. */
internal data class Project(
    val clips: List<Clip> = emptyList(),
    val layers: List<AudioLayer> = emptyList(),
    val muted: Boolean = false, // the main clips' own sound is off
    val ratio: String = "",
    val resolution: Int = 1080,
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
    val first = clips.filter { it.kind == ClipKind.Video || it.kind == ClipKind.Image }.minByOrNull { it.atMs } ?: return null
    return first.path to if (first.isStill) 0L else first.startMs
}

internal fun Project.adding(picked: List<Clip>, playheadMs: Long): Pair<Project, Int> {
    val visuals = picked.filter { it.kind != ClipKind.Audio }
    val sounds = picked.filter { it.kind == ClipKind.Audio }
    var result = this
    if (visuals.isNotEmpty()) {
        result = if (result.clips.isAudioOnly) {
            result.copy(clips = visuals.appendedTo(emptyList()), layers = emptyList())
        } else {
            result.copy(clips = result.clips + visuals.appendedTo(result.clips))
        }
    }
    if (visuals.isEmpty() && result.clips.accepts(ClipKind.Audio)) {
        return result.copy(clips = (result.clips + sounds).settled()) to 0
    }
    return result.addingLayers(sounds, Lane.Music, playheadMs)
}

/** Puts [sounds] one after the other on [lane], from [fromMs]. */
internal fun Project.addingLayers(sounds: List<Clip>, lane: Lane, fromMs: Long): Pair<Project, Int> {
    val total = clips.totalMs()
    var layers = layers
    var from = fromMs
    var dropped = 0
    sounds.forEach { clip ->
        val at = layers.freeSpot(lane, from, total)
        if (at == null) {
            dropped++
        } else {
            layers = layers + AudioLayer(clip.id, clip.path, clip.name, clip.sourceDurationMs, clip.startMs, clip.endMs, at, lane)
            from = at + (clip.endMs - clip.startMs)
        }
    }
    return copy(layers = layers) to dropped
}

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
    return JSONObject()
        .put("clips", clips.encode()).put("layers", array).put("rows", 1)
        .put("muted", muted).put("ratio", ratio).put("resolution", resolution)
        .put("cover", coverPath).put("coverMs", coverMs)
        .put("coverImage", coverImage).put("coverAt", coverAtMs)
        .toString()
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
    val project = Project(
        clips = decodeClips(root.getString("clips")),
        layers = layers,
        muted = root.optBoolean("muted"),
        ratio = root.optString("ratio"),
        resolution = root.optInt("resolution", 1080),
        coverPath = root.optString("cover"),
        coverMs = root.optLong("coverMs"),
        coverImage = root.optBoolean("coverImage"),
        coverAtMs = root.optLong("coverAt", -1L),
    )
    if (root.has("rows")) project else project.upgraded(root.optJSONArray("overlays") ?: JSONArray())
} catch (e: Exception) {
    Project()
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
            text = o.optString("text"), textColor = o.optInt("color", -1),
            textLook = TextLook.entries.firstOrNull { it.name == o.optString("look") } ?: TextLook.Outline,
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
