package com.avesdrop.suite.feature.workspace

import kotlin.math.abs
import kotlin.math.roundToLong

// Trimming by dragging an end, and the fades between clips. Plain Kotlin, without anything from Android.

/** The clip with one end dragged by [deltaMs] of timeline time (later is positive). */
internal fun Clip.trimmed(atStart: Boolean, deltaMs: Long): Clip {
    if (kind == ClipKind.Image) {
        // A picture has no time of its own, so either end just changes how long it stays.
        val length = (endMs - startMs + if (atStart) -deltaMs else deltaMs).coerceIn(MIN_CLIP_MS, IMAGE_MAX_MS)
        return copy(startMs = 0L, endMs = length)
    }
    val source = (deltaMs * speed).roundToLong()
    return if (atStart) {
        copy(startMs = (startMs + source).coerceIn(0L, maxOf(0L, endMs - MIN_CLIP_MS)))
    } else {
        copy(endMs = (endMs + source).coerceIn(minOf(sourceDurationMs, startMs + MIN_CLIP_MS), sourceDurationMs))
    }
}

/** The sound with one end dragged; dragging the start keeps the rest of it where it is. */
internal fun AudioLayer.trimmed(atStart: Boolean, deltaMs: Long): AudioLayer =
    if (atStart) {
        val earliest = maxOf(0L, startMs - atMs)
        val start = (startMs + deltaMs).coerceIn(earliest, maxOf(earliest, endMs - MIN_CLIP_MS))
        copy(startMs = start, atMs = atMs + start - startMs)
    } else {
        copy(endMs = (endMs + deltaMs).coerceIn(minOf(sourceDurationMs, startMs + MIN_CLIP_MS), sourceDurationMs))
    }

internal fun Overlay.trimmed(atStart: Boolean, deltaMs: Long): Overlay {
    if (!atStart) return copy(durationMs = (durationMs + deltaMs).coerceIn(MIN_CLIP_MS, maxOf(MIN_CLIP_MS, longestMs)))
    var earliest = 0L
    if (kind == OverlayKind.Video) earliest = maxOf(0L, atMs - startMs)
    val at = (atMs + deltaMs).coerceIn(earliest, maxOf(earliest, endAtMs - MIN_CLIP_MS))
    return startingAt(at) ?: this
}

// ---- fades between clips ----

internal const val TRANSITION_NONE = 0
internal const val TRANSITION_BLACK = 1
internal const val TRANSITION_WHITE = 2
internal const val TRANSITION_DEFAULT_MS = 600L

/** The picture fades to a color up to [atMs] and back from it, [halfMs] each way. */
internal data class Fading(val atMs: Long, val halfMs: Long, val color: Int) {
    /** How much of the color covers the picture at [timeMs], 0 to 1. */
    fun amountAt(timeMs: Long): Float =
        if (halfMs <= 0) 0f else (1f - abs(timeMs - atMs).toFloat() / halfMs).coerceIn(0f, 1f)
}

/** The fades set on the clips. Each follows its clip; on the last clip it is a fade out at the end. */
internal fun List<Clip>.fadings(): List<Fading> {
    var end = 0L
    return mapIndexedNotNull { i, clip ->
        end += clip.timelineMs
        if (clip.transition == TRANSITION_NONE) return@mapIndexedNotNull null
        // Never more than half of either clip, so two fades can't run into each other.
        val room = minOf(clip.timelineMs, getOrNull(i + 1)?.timelineMs ?: Long.MAX_VALUE)
        val half = minOf(clip.transitionMs, room) / 2
        Fading(end, half, if (clip.transition == TRANSITION_WHITE) -1 else 0xFF000000.toInt())
    }
}
