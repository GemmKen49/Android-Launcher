package com.avesdrop.suite.feature.workspace

import kotlin.math.cos
import kotlin.math.sin

// The layers of a photo and what can be done to them. Plain Kotlin, without anything from Android.

/**
 * A freehand line, or with [erase] an eraser's path. On the photo and on drawing layers the points are in the upright
 * photo (0..1 each way) and [width] is a fraction of its shorter side. What is erased from a text is kept relative to
 * the text instead, in units of its size, so that it moves, turns and grows with it.
 */
internal data class InkStroke(val color: Int, val width: Float, val points: List<Pair<Float, Float>>, val erase: Boolean = false)

/** How a text is lettered. Widths, the box's margin and its corners are fractions of the text size. */
internal data class TextFace(
    val color: Int = -1,
    val outline: Boolean = true,
    val outlineColor: Int = 0xAA000000.toInt(),
    val outlineWidth: Float = 0.12f,
    val box: Boolean = false,
    val boxColor: Int = 0xFF000000.toInt(),
    val boxPad: Float = 0.25f,
    val boxAlpha: Float = 0.6f,
)

/**
 * A text centered at (x, y) of the upright photo; [size] is a fraction of the photo's shorter side. [rotation] is in
 * degrees as seen on screen, so the text stays readable when the photo is turned or mirrored.
 */
internal data class TextNote(
    val text: String,
    val x: Float,
    val y: Float,
    val size: Float,
    val rotation: Float = 0f,
    val face: TextFace = TextFace(),
)

/**
 * An image laid over the photo, centered at (x, y) of the upright photo, which may be outside it. [size] is the width
 * of the part shown, as a fraction of the photo's shorter side, and [ratio] the width / height of the whole image.
 * Like a text it stays upright when the photo is turned. [frame] picks the still of an animated image, -1 otherwise.
 */
internal data class Picture(
    val path: String,
    val x: Float,
    val y: Float,
    val size: Float,
    val ratio: Float,
    val rotation: Float = 0f,
    val crop: CropFractions = CropFractions(0f, 0f, 1f, 1f),
    val frame: Int = -1,
    val look: Look = Look(),
) {
    /** Width / height of the part that is shown. */
    val shownRatio: Float
        get() = ratio * (crop.right - crop.left).coerceAtLeast(0.001f) / (crop.bottom - crop.top).coerceAtLeast(0.001f)

    /** Cut to [next], with what remains staying the same size on screen. */
    fun cropped(next: CropFractions): Picture {
        val grown = (next.right - next.left) / (crop.right - crop.left).coerceAtLeast(0.001f)
        return copy(crop = next, size = size * grown)
    }

    /**
     * An eraser stroke as it is kept: in fractions of the whole image (width of its width), so that cropping again
     * leaves the holes where they were. [stroke] is measured from the center of what is shown, in units of its width.
     */
    fun kept(stroke: InkStroke): InkStroke {
        val w = crop.right - crop.left
        val h = crop.bottom - crop.top
        return stroke.copy(
            width = stroke.width * w,
            points = stroke.points.map { (x, y) -> Pair(crop.left + (x + 0.5f) * w, crop.top + (y * shownRatio + 0.5f) * h) },
        )
    }

    /** The reverse of [kept]. */
    fun local(stroke: InkStroke): InkStroke {
        val w = (crop.right - crop.left).coerceAtLeast(0.001f)
        val h = (crop.bottom - crop.top).coerceAtLeast(0.001f)
        return stroke.copy(
            width = stroke.width / w,
            points = stroke.points.map { (x, y) -> Pair((x - crop.left) / w - 0.5f, ((y - crop.top) / h - 0.5f) / shownRatio) },
        )
    }
}

/** The list with [layer] as the background, in place of any there was. */
internal fun List<Layer>.withBackground(layer: Layer): List<Layer> = listOf(layer.copy(background = true)) + filter { !it.background }

/**
 * One row above (or, the background, below) the photo: a drawing, a text when [note] is set, or an image when [picture] is. The [strokes] of a
 * text or an image are what was drawn on it and erased from it.
 */
internal data class Layer(
    val id: Long,
    val strokes: List<InkStroke> = emptyList(),
    val note: TextNote? = null,
    val picture: Picture? = null,
    val background: Boolean = false, // an image or a color under the photo; there is one at most, first in the list
    val fill: Int = 0, // the color of a background that is nothing but one, whose picture is a file of it
) {
    val isDrawing: Boolean get() = note == null && picture == null
}

/** The photo itself, in the list of layers: always at the bottom. */
internal const val PHOTO_LAYER = 0L

internal enum class EraseMode(val label: String) { Layer("This layer"), All("All") }

internal fun List<Layer>.nextId(): Long = (maxOfOrNull { it.id } ?: 0L) + 1

internal fun List<Layer>.updated(id: Long, change: (Layer) -> Layer): List<Layer> = map { if (it.id == id) change(it) else it }

/** The list with [layer] moved [places] up (towards the top, which is the end) or, when negative, down. */
internal fun List<Layer>.moved(id: Long, places: Int): List<Layer> {
    val from = indexOfFirst { it.id == id }
    if (from < 0) return this
    val to = (from + places).coerceIn(0, lastIndex)
    if (to == from) return this
    return toMutableList().also { it.add(to, it.removeAt(from)) }
}

/**
 * A point of the screen picture, seen from a text or an image: relative to its center, turned back by its [rotation]
 * and counted in units of its [size]. [width] and [height] are the shown picture's sides divided by its shorter side.
 */
internal fun toLayerSpace(
    u: Float,
    v: Float,
    centerU: Float,
    centerV: Float,
    rotation: Float,
    size: Float,
    width: Float,
    height: Float,
): Pair<Float, Float> {
    val dx = (u - centerU) * width
    val dy = (v - centerV) * height
    val angle = Math.toRadians(-rotation.toDouble())
    val x = dx * cos(angle) - dy * sin(angle)
    val y = dx * sin(angle) + dy * cos(angle)
    return Pair((x / size).toFloat(), (y / size).toFloat())
}

/** Undo and redo over whole states. [record] takes each state that is worth coming back to. */
internal class History<T>(initial: T, private val limit: Int = 60) {
    private val back = ArrayList<T>()
    private val forward = ArrayList<T>()
    var current: T = initial
        private set

    val canUndo: Boolean get() = back.isNotEmpty()
    val canRedo: Boolean get() = forward.isNotEmpty()

    fun record(state: T) {
        if (state == current) return
        back.add(current)
        if (back.size > limit) back.removeAt(0)
        forward.clear()
        current = state
    }

    fun undo(): T {
        if (back.isNotEmpty()) {
            forward.add(current)
            current = back.removeAt(back.lastIndex)
        }
        return current
    }

    fun redo(): T {
        if (forward.isNotEmpty()) {
            back.add(current)
            current = forward.removeAt(forward.lastIndex)
        }
        return current
    }
}
