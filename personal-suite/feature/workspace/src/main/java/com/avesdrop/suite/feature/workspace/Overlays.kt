package com.avesdrop.suite.feature.workspace

// Text and pictures laid over the video. Plain data and rules, without anything from Android.

internal enum class OverlayKind { Text, Image }

/** How the letters stand out from the picture behind them. */
internal enum class TextLook { Plain, Outline, Box }

internal const val OVERLAY_DEFAULT_MS = 3_000L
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
) {
    val endAtMs: Long get() = atMs + durationMs

    fun isShownAt(timeMs: Long): Boolean = timeMs >= atMs && timeMs < endAtMs
}

/** Where an overlay added with the playhead at [timeMs] starts and how long it stays, on a timeline of [totalMs]. */
internal fun overlaySpan(timeMs: Long, totalMs: Long): Pair<Long, Long> {
    // At the very end there is nothing left to show it over, so it goes just before.
    val at = if (totalMs - timeMs < MIN_CLIP_MS) (totalMs - OVERLAY_DEFAULT_MS).coerceAtLeast(0L) else timeMs.coerceAtLeast(0L)
    return at to minOf(OVERLAY_DEFAULT_MS, totalMs - at).coerceAtLeast(MIN_CLIP_MS)
}

/** Starts the overlay at [timeMs] and keeps its end, or null when that leaves too little of it. */
internal fun Overlay.startingAt(timeMs: Long): Overlay? =
    if (timeMs < 0 || endAtMs - timeMs < MIN_CLIP_MS) null else copy(atMs = timeMs, durationMs = endAtMs - timeMs)

/** Ends the overlay at [timeMs] and keeps its start, or null when that leaves too little of it. */
internal fun Overlay.endingAt(timeMs: Long): Overlay? =
    if (timeMs - atMs < MIN_CLIP_MS) null else copy(durationMs = timeMs - atMs)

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
