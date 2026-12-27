package com.avesdrop.suite.feature.workspace

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The whole picture, uncropped. */
internal val FULL_CROP = CropFractions(0f, 0f, 1f, 1f)

private const val MIN_CROP = 0.1f

/** The size a [width] x [height] picture has after [clip] crops and turns it. */
internal fun shownSize(width: Float, height: Float, clip: Clip): Pair<Float, Float> {
    val w = width * (clip.crop.right - clip.crop.left)
    val h = height * (clip.crop.bottom - clip.crop.top)
    return if (clip.turns % 2 != 0) h to w else w to h
}

/** A quarter turn clockwise. */
internal fun Clip.rotated(): Clip = copy(turns = (turns + 1) % 4)

/** Mirrors the picture as it is seen, left to right. It is stored as "mirror first, then turn". */
internal fun Clip.mirrored(): Clip = copy(mirror = !mirror, turns = (4 - turns) % 4)

/** The turn count for [mapToDisplay], which turns first and mirrors afterwards. */
private fun Clip.turnsBeforeMirror(): Int = if (mirror) (4 - turns) % 4 else turns

private fun box(a: Pair<Float, Float>, b: Pair<Float, Float>) =
    CropFractions(min(a.first, b.first), min(a.second, b.second), max(a.first, b.first), max(a.second, b.second))

/** The clip's crop as it looks on the turned and mirrored picture. */
internal fun Clip.shownCrop(): CropFractions = box(
    mapToDisplay(crop.left, crop.top, turnsBeforeMirror(), mirror),
    mapToDisplay(crop.right, crop.bottom, turnsBeforeMirror(), mirror),
)

/** The clip with a crop that was drawn on the turned and mirrored picture. */
internal fun Clip.withShownCrop(shown: CropFractions): Clip = copy(
    crop = box(
        mapToSource(shown.left, shown.top, turnsBeforeMirror(), mirror),
        mapToSource(shown.right, shown.bottom, turnsBeforeMirror(), mirror),
    ),
)

/**
 * The largest centered crop that is [ratio] (width / height) in pixels, on a picture whose own shape is [picture].
 */
internal fun centeredCrop(ratio: Float, picture: Float): CropFractions {
    val width = min(1f, ratio / picture)
    val height = min(1f, picture / ratio)
    return CropFractions((1 - width) / 2, (1 - height) / 2, (1 + width) / 2, (1 + height) / 2)
}

/**
 * [crop] with the corner nearest to what was grabbed moved by ([dx], [dy]). [left] and [top] say which corner.
 * With [shape] set (width / height in fractions) the frame keeps it.
 */
internal fun dragCorner(crop: CropFractions, left: Boolean, top: Boolean, dx: Float, dy: Float, shape: Float?): CropFractions {
    // The opposite corner stays where it is.
    val fixedX = if (left) crop.right else crop.left
    val fixedY = if (top) crop.bottom else crop.top
    val roomX = if (left) fixedX else 1f - fixedX
    val roomY = if (top) fixedY else 1f - fixedY
    var width = (crop.right - crop.left) + if (left) -dx else dx
    var height = (crop.bottom - crop.top) + if (top) -dy else dy
    width = width.coerceIn(min(MIN_CROP, roomX), roomX)
    height = height.coerceIn(min(MIN_CROP, roomY), roomY)
    if (shape != null) {
        width = min(width, roomY * shape)
        height = width / shape
    }
    val x = if (left) fixedX - width else fixedX + width
    val y = if (top) fixedY - height else fixedY + height
    return box(x to y, fixedX to fixedY)
}

/**
 * Which edges of the crop frame a touch at ([x], [y]) takes hold of: first true for the left edge and false for the
 * right, second true for the top and false for the bottom, null for neither. Both make a corner; none moves the frame.
 */
internal fun grabbedEdges(
    x: Float, y: Float,
    left: Float, top: Float, right: Float, bottom: Float,
    reach: Float,
): Pair<Boolean?, Boolean?> {
    // Only near the frame's own sides, not on their continuation across the picture.
    val besideX = x > left - reach && x < right + reach
    val besideY = y > top - reach && y < bottom + reach
    fun pick(at: Float, first: Float, second: Float): Boolean? {
        val a = abs(at - first)
        val b = abs(at - second)
        return if (minOf(a, b) > reach) null else a <= b
    }
    return (if (besideY) pick(x, left, right) else null) to (if (besideX) pick(y, top, bottom) else null)
}

/** [crop] after dragging what [grabbedEdges] found by ([dx], [dy]), keeping [shape] when it is set. */
internal fun dragEdges(
    crop: CropFractions,
    edges: Pair<Boolean?, Boolean?>,
    dx: Float,
    dy: Float,
    shape: Float?,
): CropFractions {
    val (left, top) = edges
    if (left == null && top == null) return moveCrop(crop, dx, dy)
    if (shape == null) {
        // Free: a side moves only itself.
        return dragCorner(crop, left ?: false, top ?: false, if (left == null) 0f else dx, if (top == null) 0f else dy, null)
    }
    // A locked shape can't move one side alone, so a side drags a corner, the other direction following.
    return when {
        left != null && top != null -> dragCorner(crop, left, top, dx, dy, shape)
        left != null -> dragCorner(crop, left, false, dx, (if (left) -dx else dx) / shape, shape)
        else -> dragCorner(crop, false, top!!, (if (top) -dy else dy) * shape, dy, shape)
    }
}

/** [crop] moved as a whole, staying inside the picture. */
internal fun moveCrop(crop: CropFractions, dx: Float, dy: Float): CropFractions {
    val x = dx.coerceIn(-crop.left, 1f - crop.right)
    val y = dy.coerceIn(-crop.top, 1f - crop.bottom)
    return CropFractions(crop.left + x, crop.top + y, crop.right + x, crop.bottom + y)
}

// ---- changes to the list of clips ----

/** The clips with [extra] put in at [sourcePointMs] of clip [index], splitting it unless that is right at an end. */
internal fun List<Clip>.insertingAt(index: Int, sourcePointMs: Long, extra: Clip): List<Clip> {
    val clip = this[index]
    val result = toMutableList()
    when {
        sourcePointMs - clip.startMs < MIN_CLIP_MS -> result.add(index, extra)
        clip.endMs - sourcePointMs < MIN_CLIP_MS -> {
            // The fade now follows what was added.
            result[index] = clip.copy(transition = TRANSITION_NONE)
            result.add(index + 1, extra.copy(transition = clip.transition, transitionMs = clip.transitionMs))
        }
        else -> {
            result[index] = clip.copy(endMs = sourcePointMs, transition = TRANSITION_NONE)
            result.add(index + 1, extra)
            result.add(index + 2, clip.copy(id = extra.id + 1, startMs = sourcePointMs))
        }
    }
    return result
}

/** [new] in the place of [old]: as long on the timeline where the new file allows, with the same edits. */
internal fun replacement(old: Clip, new: Clip): Clip {
    val kept = new.copy(
        turns = old.turns, mirror = old.mirror, look = old.look,
        transition = old.transition, transitionMs = old.transitionMs,
    )
    return if (new.kind == ClipKind.Image) {
        kept.copy(startMs = 0L, endMs = old.timelineMs.coerceIn(MIN_CLIP_MS, IMAGE_MAX_MS))
    } else {
        val length = (old.timelineMs * old.speed).toLong().coerceAtLeast(MIN_CLIP_MS)
        kept.copy(startMs = 0L, endMs = min(length, new.sourceDurationMs), speed = old.speed, volume = old.volume)
    }
}

/**
 * The sound of clip [index] moved to an extra track, where it can be edited on its own; the clip itself goes silent.
 * Null when neither track is free for that stretch.
 */
internal fun Project.extractingSound(index: Int, id: Long): Project? {
    val clip = clips[index]
    val at = clips.startOf(index)
    val until = at + clip.timelineMs
    val total = clips.totalMs()
    val lane = Lane.entries.firstOrNull { lane -> layers.heard(lane, total).none { it.layer.atMs < until && it.endAtMs > at } }
        ?: return null
    val layer = AudioLayer(id, clip.path, clip.name, clip.sourceDurationMs, clip.startMs, clip.endMs, at, lane, volume = clip.volume)
    return copy(clips = clips.toMutableList().also { it[index] = clip.copy(volume = 0f) }, layers = layers + layer)
}
