package com.avesdrop.suite.feature.workspace

import kotlin.math.max
import kotlin.math.min

// Drawings on the video: the strokes are kept, and the picture of them is cut to what was drawn. Plain Kotlin.

/** The narrowest a drawing is cut to, as a part of the frame's width, so that it can still be taken hold of. */
private const val SMALLEST = 0.05f

/** Where the picture of a drawing sits in a frame, all as fractions of the frame: its middle and its sides. */
internal data class DrawingBox(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * The box around what was painted. [strokes] are in fractions of the frame, their widths fractions of the frame's
 * width. Null when nothing was painted.
 */
internal fun drawingBox(strokes: List<InkStroke>, frameWidth: Float, frameHeight: Float): DrawingBox? {
    var left = Float.MAX_VALUE
    var top = Float.MAX_VALUE
    var right = -Float.MAX_VALUE
    var bottom = -Float.MAX_VALUE
    for (stroke in strokes) {
        if (stroke.erase) continue
        val half = stroke.width * frameWidth / 2
        for ((x, y) in stroke.points) {
            left = min(left, x * frameWidth - half)
            top = min(top, y * frameHeight - half)
            right = max(right, x * frameWidth + half)
            bottom = max(bottom, y * frameHeight + half)
        }
    }
    if (right < left) return null
    val width = max(right - left, frameWidth * SMALLEST)
    val height = max(bottom - top, frameWidth * SMALLEST)
    return DrawingBox((left + right) / 2 / frameWidth, (top + bottom) / 2 / frameHeight, width / frameWidth, height / frameHeight)
}

/** Strokes in fractions of the frame, rewritten as fractions of [box]. */
internal fun List<InkStroke>.intoBox(box: DrawingBox): List<InkStroke> = map { stroke ->
    stroke.copy(
        width = stroke.width / box.width,
        points = stroke.points.map { (x, y) ->
            Pair((x - box.x) / box.width + 0.5f, (y - box.y) / box.height + 0.5f)
        },
    )
}

/**
 * The strokes of a drawing as fractions of the frame, where they are seen now: wherever the clip has been moved, sized,
 * turned or mirrored to. [sourceWidth] x [sourceHeight] is the size of its picture.
 */
internal fun inFrame(clip: Clip, sourceWidth: Float, sourceHeight: Float, frameWidth: Float, frameHeight: Float): List<InkStroke> {
    val place = placed(clip, sourceWidth, sourceHeight, frameWidth, frameHeight)
    val crop = clip.crop
    val across = crop.right - crop.left
    val down = crop.bottom - crop.top
    return clip.ink.map { stroke ->
        stroke.copy(
            // A stroke's width follows the picture's width, however that is shown.
            width = stroke.width * (place.width / across) / frameWidth,
            points = stroke.points.map { (u, v) ->
                var px = ((u - crop.left) / across - 0.5f) * place.width
                val py = ((v - crop.top) / down - 0.5f) * place.height
                if (clip.mirror) px = -px
                val (x, y) = turned(px, py, clip.rotation + 90f * clip.turns)
                Pair(clip.x + x / frameWidth, clip.y + y / frameHeight)
            },
        )
    }
}

/** [clip] showing the drawing of [strokes], which are in fractions of the frame, cut to [box]. */
internal fun Clip.redrawn(path: String, strokes: List<InkStroke>, box: DrawingBox): Clip = copy(
    path = path, ink = strokes.intoBox(box), x = box.x, y = box.y, scale = box.width, byWidth = true,
    rotation = 0f, turns = 0, mirror = false, crop = CropFractions(0f, 0f, 1f, 1f),
)
