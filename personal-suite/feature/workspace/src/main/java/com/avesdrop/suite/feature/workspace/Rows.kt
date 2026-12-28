package com.avesdrop.suite.feature.workspace

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// Where things are on the timeline and in the frame. Nothing here touches Android, so it can be tested on its own.

internal fun Clip.overlaps(other: Clip): Boolean = atMs < other.endAtMs && other.atMs < endAtMs

internal fun List<Clip>.rowCount(): Int = (maxOfOrNull { it.row } ?: -1) + 1

/** What is on screen at [timeMs], the lowest row first. */
internal fun List<Clip>.shownAt(timeMs: Long): List<Clip> = filter { it.kind != ClipKind.Audio && it.isShownAt(timeMs) }.sortedBy { it.row }

/** The clip in the same row that starts where [clip] ends. */
internal fun List<Clip>.following(clip: Clip): Clip? =
    firstOrNull { it.id != clip.id && it.row == clip.row && abs(it.atMs - clip.endAtMs) <= 1 }

/**
 * Puts everything where it belongs after a change. Sound alone follows on without gaps. Otherwise each clip drops to the
 * lowest row in which it covers nothing it was above, so rows without a clash merge and no row stays empty.
 * [order] places some clips between rows for this once, which is how one is moved above or below another.
 */
internal fun List<Clip>.settled(order: Map<Long, Float> = emptyMap()): List<Clip> {
    if (isAudioOnly) {
        var at = 0L
        return map { clip -> clip.copy(atMs = at, row = 0).also { at += clip.timelineMs } }
    }
    val placed = ArrayList<Clip>(size)
    sortedWith(compareBy<Clip> { order[it.id] ?: it.row.toFloat() }.thenBy { it.atMs }).forEach { clip ->
        val row = (placed.filter { it.overlaps(clip) }.maxOfOrNull { it.row } ?: -1) + 1
        placed.add(clip.copy(row = row))
    }
    val rows = placed.associate { it.id to it.row }
    return map { it.copy(row = rows.getValue(it.id)) }
}

/** These clips one after another at the end of the bottom row of [existing]. */
internal fun List<Clip>.appendedTo(existing: List<Clip>): List<Clip> {
    var at = existing.filter { it.row == 0 }.maxOfOrNull { it.endAtMs } ?: 0L
    return map { clip -> clip.copy(atMs = at, row = 0).also { at += clip.timelineMs } }
}

/** A row above everything that is shown between [atMs] and [atMs] + [lengthMs]. */
internal fun List<Clip>.rowAbove(atMs: Long, lengthMs: Long): Int =
    (filter { it.atMs < atMs + lengthMs && atMs < it.endAtMs }.maxOfOrNull { it.row } ?: -1) + 1

/** Moves what comes later up into [fromMs]..[untilMs], unless something is still shown there. */
internal fun List<Clip>.closedGap(fromMs: Long, untilMs: Long): List<Clip> {
    if (untilMs <= fromMs || any { it.atMs < untilMs && it.endAtMs > fromMs }) return this
    return map { if (it.atMs >= untilMs) it.copy(atMs = it.atMs - (untilMs - fromMs)) else it }
}

/**
 * Puts [new] in the place of the clip with its id, after its length or start changed. When it grows into the next clip of
 * its row, what comes later makes room; when it shrinks and leaves nothing on screen, what comes later closes up.
 */
internal fun List<Clip>.resized(new: Clip): List<Clip> {
    val old = firstOrNull { it.id == new.id } ?: return this
    val others = filter { it.id != new.id }
    // Its start can't move back past the clip before it, or past the beginning.
    val floor = others.filter { it.row == old.row && it.endAtMs <= old.atMs }.maxOfOrNull { it.endAtMs } ?: 0L
    val placed = new.copy(atMs = if (new.atMs < old.atMs) maxOf(new.atMs, floor) else new.atMs, row = old.row)
    val collision = others.filter { it.row == old.row && it.atMs >= old.endAtMs && it.atMs < placed.endAtMs }.minOfOrNull { it.atMs }
    val push = if (collision != null) placed.endAtMs - collision else 0L
    var result = map {
        when {
            it.id == placed.id -> placed
            push > 0 && it.atMs >= old.endAtMs -> it.copy(atMs = it.atMs + push)
            else -> it
        }
    }
    result = result.closedGap(placed.endAtMs, old.endAtMs)
    return result.closedGap(old.atMs, placed.atMs)
}

internal fun List<Clip>.removed(id: Long): List<Clip> {
    val old = firstOrNull { it.id == id } ?: return this
    return filter { it.id != id }.closedGap(old.atMs, old.endAtMs)
}

/** This clip from [offsetMs] of the timeline into it onwards. */
internal fun Clip.after(offsetMs: Long): Clip {
    val green = if (keys.isNotEmpty() && keyToMs > 0 && keyToMs <= offsetMs) emptyList() else keys
    val moved = copy(
        atMs = atMs + offsetMs, keys = green,
        keyFromMs = (keyFromMs - offsetMs).coerceAtLeast(0L),
        keyToMs = if (keyToMs > offsetMs) keyToMs - offsetMs else 0L,
    )
    return if (isStill) {
        moved.copy(startMs = 0L, endMs = endMs - startMs - offsetMs)
    } else {
        moved.copy(startMs = startMs + (offsetMs * speed).toLong())
    }
}

/** This clip up to [offsetMs] of the timeline into it. */
internal fun Clip.before(offsetMs: Long): Clip =
    if (isStill) copy(startMs = 0L, endMs = offsetMs) else copy(endMs = startMs + (offsetMs * speed).toLong())

/** Whether [timeMs] is far enough inside this clip to cut there. */
internal fun Clip.canCutAt(timeMs: Long): Boolean = timeMs - atMs >= MIN_CLIP_MS && endAtMs - timeMs >= MIN_CLIP_MS

/** Cuts the clip in two at [timeMs]. */
internal fun List<Clip>.splitAt(id: Long, timeMs: Long, newId: Long): List<Clip> = flatMap { clip ->
    if (clip.id != id || !clip.canCutAt(timeMs)) {
        listOf(clip)
    } else {
        val offset = timeMs - clip.atMs
        listOf(clip.before(offset).copy(transition = TRANSITION_NONE), clip.after(offset).copy(id = newId))
    }
}

/** Puts [clip] in at its place; when its row is taken there, everything from that moment on makes room. */
internal fun List<Clip>.inserting(clip: Clip): List<Clip> {
    val taken = any { it.row == clip.row && it.overlaps(clip) }
    val moved = if (taken) map { if (it.atMs >= clip.atMs) it.copy(atMs = it.atMs + clip.timelineMs) else it } else this
    return moved + clip
}

internal fun List<Clip>.duplicated(id: Long, newId: Long): List<Clip> {
    val clip = firstOrNull { it.id == id } ?: return this
    return inserting(clip.copy(id = newId, atMs = clip.endAtMs, transition = clip.transition))
}

/** Puts [still] in at [timeMs], cutting the clip there in two. */
internal fun List<Clip>.holding(id: Long, timeMs: Long, still: Clip, newId: Long): List<Clip> {
    val clip = firstOrNull { it.id == id } ?: return this
    val at = when {
        timeMs - clip.atMs < MIN_CLIP_MS -> clip.atMs
        clip.endAtMs - timeMs < MIN_CLIP_MS -> clip.endAtMs
        else -> timeMs
    }
    val cut = splitAt(id, at, newId)
    return cut.inserting(still.copy(atMs = at, row = clip.row))
}

/** Moves a clip in time. Where it lands on others it is put above them. */
internal fun List<Clip>.movedTo(id: Long, atMs: Long): List<Clip> {
    val clip = firstOrNull { it.id == id } ?: return this
    return map { if (it.id == id) it.copy(atMs = atMs.coerceAtLeast(0L)) else it }.settled(mapOf(id to clip.row + 0.5f))
}

internal fun List<Clip>.canRaise(id: Long): Boolean {
    val clip = firstOrNull { it.id == id } ?: return false
    return any { it.row > clip.row && it.overlaps(clip) }
}

internal fun List<Clip>.canLower(id: Long): Boolean {
    val clip = firstOrNull { it.id == id } ?: return false
    return any { it.row < clip.row && it.overlaps(clip) }
}

/** Moves a clip above the next one covering it. */
internal fun List<Clip>.raised(id: Long): List<Clip> {
    val clip = firstOrNull { it.id == id } ?: return this
    val next = filter { it.row > clip.row && it.overlaps(clip) }.minOfOrNull { it.row } ?: return this
    return settled(mapOf(id to next + 0.5f))
}

/** Moves a clip below the next one it covers. */
internal fun List<Clip>.lowered(id: Long): List<Clip> {
    val clip = firstOrNull { it.id == id } ?: return this
    val next = filter { it.row < clip.row && it.overlaps(clip) }.maxOfOrNull { it.row } ?: return this
    return settled(mapOf(id to next - 0.5f))
}

/** Removes every stretch of the timeline with nothing on screen. */
internal fun List<Clip>.closingGaps(): List<Clip> {
    var end = 0L
    var taken = 0L // how much has been removed before the current clip
    val shift = HashMap<Long, Long>()
    sortedBy { it.atMs }.forEach { clip ->
        if (clip.atMs > end) taken += clip.atMs - end
        end = maxOf(end, clip.endAtMs)
        shift[clip.id] = taken
    }
    return map { it.copy(atMs = it.atMs - shift.getValue(it.id)) }
}

/**
 * Where a clip being dragged to [atMs] lands: its start or end clicks onto the beginning, the playhead or an edge of
 * another clip when within [withinMs].
 */
internal fun List<Clip>.snappedStart(id: Long, atMs: Long, playheadMs: Long, withinMs: Long): Long {
    val clip = firstOrNull { it.id == id } ?: return atMs
    val length = clip.timelineMs
    val marks = listOf(0L, playheadMs) + filter { it.id != id }.flatMap { listOf(it.atMs, it.endAtMs) }
    val best = marks.flatMap { listOf(it - atMs, it - length - atMs) }.minByOrNull { abs(it) }
    return (if (best != null && abs(best) <= withinMs) atMs + best else atMs).coerceAtLeast(0L)
}

// ---- in the frame ----

/**
 * The size of a clip in a frame: the cropped part is drawn [width] x [height] and then mirrored and turned; after its
 * quarter turns it takes up [boxWidth] x [boxHeight], around which the free rotation turns it.
 */
internal data class Placed(val width: Float, val height: Float, val boxWidth: Float, val boxHeight: Float)

internal fun placed(clip: Clip, sourceWidth: Float, sourceHeight: Float, frameWidth: Float, frameHeight: Float): Placed {
    val crop = clip.crop
    val width = (sourceWidth * (crop.right - crop.left)).coerceAtLeast(1f)
    val height = (sourceHeight * (crop.bottom - crop.top)).coerceAtLeast(1f)
    val turned = clip.turns % 2 != 0
    val across = if (turned) height else width
    val down = if (turned) width else height
    val factor = when {
        clip.kind == ClipKind.Text -> 1f // drawn at its size already
        clip.byWidth -> clip.scale * frameWidth / across
        else -> clip.scale * min(frameWidth / across, frameHeight / down)
    }
    return Placed(width * factor, height * factor, across * factor, down * factor)
}

/** Sits in the middle at its normal size. */
internal val Clip.isUnmoved: Boolean get() = x == 0.5f && y == 0.5f && scale == 1f && !byWidth && rotation == 0f

/**
 * The point [px], [py] of the frame as fractions of the clip's whole upright picture, or null when the clip isn't there.
 */
internal fun sourcePoint(
    clip: Clip,
    place: Placed,
    px: Float,
    py: Float,
    frameWidth: Float,
    frameHeight: Float,
): Pair<Float, Float>? {
    var (x, y) = turned(px - clip.x * frameWidth, py - clip.y * frameHeight, -clip.rotation - 90f * clip.turns)
    if (clip.mirror) x = -x
    val u = x / place.width + 0.5f
    val v = y / place.height + 0.5f
    if (u < 0f || u > 1f || v < 0f || v > 1f) return null
    val crop = clip.crop
    return (crop.left + u * (crop.right - crop.left)) to (crop.top + v * (crop.bottom - crop.top))
}

/**
 * Whether the bottom row can be exported as one plain sequence: videos and pictures back to back for the whole length,
 * each where it normally sits and solid all over. Anything else is drawn frame by frame onto black.
 */
internal fun List<Clip>.hasPlainBase(moves: (Clip) -> Boolean = { false }): Boolean {
    var end = 0L
    filter { it.row == 0 }.sortedBy { it.atMs }.forEach {
        if (it.kind != ClipKind.Video && it.kind != ClipKind.Image) return false
        if (abs(it.atMs - end) > 1 || !it.isUnmoved || it.keys.isNotEmpty() || moves(it)) return false
        end = it.endAtMs
    }
    return end > 0 && end >= totalMs()
}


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
