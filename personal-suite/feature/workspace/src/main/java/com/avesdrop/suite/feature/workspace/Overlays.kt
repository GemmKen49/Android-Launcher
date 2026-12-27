package com.avesdrop.suite.feature.workspace

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// Text, pictures and videos laid over the video. Plain data and rules, without anything from Android.

internal enum class OverlayKind { Text, Image, Video }

/** How the letters stand out from the picture behind them. */
internal enum class TextLook { Plain, Outline, Box }

internal const val OVERLAY_DEFAULT_MS = 3_000L
internal const val KEY_STRENGTH = 40
internal const val TEXT_DEFAULT_SIZE = 0.08f
internal const val IMAGE_DEFAULT_SIZE = 0.4f
internal val TEXT_SIZES = 0.02f..0.3f
internal val IMAGE_SIZES = 0.05f..1.5f

/** The text colors on offer, as ARGB. */
internal val TEXT_COLORS = listOf(
    0xFFFFFFFF, 0xFF000000, 0xFFFFD600, 0xFFE53935, 0xFF1E88E5, 0xFF43A047, 0xFFEC407A, 0xFFFB8C00,
).map { it.toInt() }

/**
 * Shown from [atMs] for [durationMs] on the timeline. [x] and [y] are where its middle is, as fractions of the picture
 * from the top left. [size] is a fraction of the picture's width: the letter height of text, the width of an image.
 * [rotation] is clockwise, in degrees.
 */
internal data class Overlay(
    val id: Long,
    val kind: OverlayKind,
    val atMs: Long,
    val durationMs: Long,
    val size: Float,
    val text: String = "",
    val path: String = "",
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val rotation: Float = 0f,
    val color: Int = -1,
    val look: TextLook = TextLook.Outline,
    val startMs: Long = 0L, // video: where in the file it starts
    val sourceMs: Long = 0L, // video: how long the file is
    val volume: Float = 1f, // video: how loud its sound is
    val keys: List<Int> = emptyList(), // green screen: the colors made see-through
    val keyStrength: Int = KEY_STRENGTH,
    val keyFromMs: Long = 0L, // when the green screen starts, counted from the start of the overlay
    val keyToMs: Long = 0L, // and when it stops; 0 is the end
) {
    val endAtMs: Long get() = atMs + durationMs

    fun isShownAt(timeMs: Long): Boolean = timeMs >= atMs && timeMs < endAtMs

    /** Whether the green screen is at work at [timeMs] on the timeline. */
    fun isKeyedAt(timeMs: Long): Boolean {
        val into = timeMs - atMs
        return keys.isNotEmpty() && into >= keyFromMs && (keyToMs <= 0 || into < keyToMs)
    }
}

/** Where an overlay added with the playhead at [timeMs] starts and how long it stays, on a timeline of [totalMs]. */
internal fun overlaySpan(timeMs: Long, totalMs: Long, wantedMs: Long = OVERLAY_DEFAULT_MS): Pair<Long, Long> {
    // At the very end there is nothing left to show it over, so it goes just before.
    val at = if (totalMs - timeMs < MIN_CLIP_MS) (totalMs - wantedMs).coerceAtLeast(0L) else timeMs.coerceAtLeast(0L)
    return at to minOf(wantedMs, totalMs - at).coerceAtLeast(MIN_CLIP_MS)
}

/** How long it can be made: a video only as long as what is left of its file. */
internal val Overlay.longestMs: Long get() = if (kind == OverlayKind.Video) sourceMs - startMs else Long.MAX_VALUE

/**
 * Moves the start to [timeMs] and keeps the end, or null when that can't be done. A video skips the same part of its
 * file, and can't start earlier than the file does.
 */
internal fun Overlay.startingAt(timeMs: Long): Overlay? {
    val moved = timeMs - atMs
    if (timeMs < 0 || endAtMs - timeMs < MIN_CLIP_MS) return null
    if (kind == OverlayKind.Video && startMs + moved < 0) return null
    return copy(
        atMs = timeMs, durationMs = endAtMs - timeMs, startMs = if (kind == OverlayKind.Video) startMs + moved else 0L,
        // The green screen stays with the moments it was set on.
        keyFromMs = (keyFromMs - moved).coerceAtLeast(0L),
        keyToMs = if (keyToMs > 0) (keyToMs - moved).coerceAtLeast(1L) else 0L,
    )
}

/** Ends the overlay at [timeMs] and keeps its start, or null when that leaves too little of it or runs past its file. */
internal fun Overlay.endingAt(timeMs: Long): Overlay? =
    if (timeMs - atMs < MIN_CLIP_MS || timeMs - atMs > longestMs) null else copy(durationMs = timeMs - atMs)

/** [overlay] in place of the one with its id, or added on top. */
internal fun List<Overlay>.replacingOrAdding(overlay: Overlay): List<Overlay> =
    if (any { it.id == overlay.id }) map { if (it.id == overlay.id) overlay else it } else this + overlay

/**
 * The timeline row of each overlay, so that ones shown at the same time sit under each other. After [maxRows] rows the
 * rest share the last one.
 */
internal fun overlayRows(overlays: List<Overlay>, maxRows: Int = 3): Map<Long, Int> {
    val ends = mutableListOf<Long>()
    return overlays.sortedBy { it.atMs }.associate { overlay ->
        var row = ends.indexOfFirst { it <= overlay.atMs }
        if (row < 0) {
            if (ends.size < maxRows) ends.add(0L)
            row = ends.lastIndex
        }
        ends[row] = maxOf(ends[row], overlay.endAtMs)
        overlay.id to row
    }
}

// ---- places on the picture, in pixels, with angles in degrees clockwise ----

/** ([x], [y]) turned by [degrees] around the origin. */
internal fun turned(x: Float, y: Float, degrees: Float): Pair<Float, Float> {
    val a = Math.toRadians(degrees.toDouble())
    val c = cos(a).toFloat()
    val s = sin(a).toFloat()
    return (x * c - y * s) to (x * s + y * c)
}

/** Whether ([x], [y]), measured from the middle of a [halfWidth] x [halfHeight] box turned by [degrees], is inside. */
internal fun insideTurned(x: Float, y: Float, halfWidth: Float, halfHeight: Float, degrees: Float): Boolean {
    val (ux, uy) = turned(x, y, -degrees)
    return abs(ux) <= halfWidth && abs(uy) <= halfHeight
}

/** The angle from 0 up to 360, pulled to a quarter turn when it is within [within] degrees of one. */
internal fun snappedAngle(degrees: Float, within: Float = 4f): Float {
    val angle = ((degrees % 360f) + 360f) % 360f
    val quarter = (angle / 90f).roundToInt() * 90f
    return if (abs(angle - quarter) <= within) quarter % 360f else angle
}
