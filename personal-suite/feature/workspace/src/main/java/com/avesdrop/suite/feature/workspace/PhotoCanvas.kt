package com.avesdrop.suite.feature.workspace

/** A rectangle in fractions of the photo as shown (turned and flipped); it may reach past the photo. */
internal data class Region(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** The sides a photo's canvas may have, in pixels. */
internal val PHOTO_SIDES = 64..6000

internal val PHOTO_CANVAS_PRESETS = listOf(
    1080 to 1080, 1080 to 1350, 1080 to 1920, 1920 to 1080, 2048 to 2048, 3840 to 2160,
)

internal val EditRecipe.hasCanvas: Boolean get() = canvasWidth > 0 && canvasHeight > 0

/**
 * What is exported, on a photo that is [width] x [height] pixels as shown. Without a canvas that is the crop. A canvas
 * holds the crop, made as large as fits and then by photoScale, its middle photoX, photoY of the canvas away from the
 * canvas's middle. Layers are attached to the photo, so this is all a canvas changes for them.
 */
internal fun EditRecipe.canvasRegion(width: Float, height: Float): Region {
    if (!hasCanvas) return Region(crop.left, crop.top, crop.right, crop.bottom)
    val cropWidth = ((crop.right - crop.left) * width).coerceAtLeast(1f)
    val cropHeight = ((crop.bottom - crop.top) * height).coerceAtLeast(1f)
    val fit = minOf(canvasWidth / cropWidth, canvasHeight / cropHeight) * photoScale
    val regionWidth = canvasWidth / fit
    val regionHeight = canvasHeight / fit
    val middleX = (crop.left + crop.right) / 2f * width - photoX * regionWidth
    val middleY = (crop.top + crop.bottom) / 2f * height - photoY * regionHeight
    return Region(
        (middleX - regionWidth / 2f) / width,
        (middleY - regionHeight / 2f) / height,
        (middleX + regionWidth / 2f) / width,
        (middleY + regionHeight / 2f) / height,
    )
}

/**
 * A background belongs to what is exported, not to the photo. When that part changes (a crop, a turn, another canvas,
 * the photo moved on it) from [before], the background keeps its place and size in it. The photo is [fullWidth] x
 * [fullHeight] pixels, upright.
 */
internal fun EditRecipe.keepingBackground(before: EditRecipe, fullWidth: Int, fullHeight: Int): EditRecipe {
    val layer = layers.firstOrNull { it.background } ?: return this
    val picture = layer.picture ?: return this
    // One that was just added or changed is where it was put.
    if (before.layers.firstOrNull { it.background }?.picture != picture) return this
    fun shown(recipe: EditRecipe): Pair<Float, Float> =
        if (recipe.turns % 2 != 0) fullHeight.toFloat() to fullWidth.toFloat() else fullWidth.toFloat() to fullHeight.toFloat()
    val (oldWidth, oldHeight) = shown(before)
    val (width, height) = shown(this)
    val old = before.canvasRegion(oldWidth, oldHeight)
    val new = canvasRegion(width, height)
    if (old == new && turns == before.turns && flip == before.flip) return this
    // The width that would just cover a region, in photo pixels.
    fun cover(region: Region, w: Float, h: Float) = maxOf(region.width * w, region.height * h * picture.shownRatio)
    val (u, v) = mapToDisplay(picture.x, picture.y, before.turns, before.flip)
    val across = (u - old.left) / old.width
    val down = (v - old.top) / old.height
    val part = picture.size * minOf(oldWidth, oldHeight) / cover(old, oldWidth, oldHeight)
    val (x, y) = mapToSource(new.left + across * new.width, new.top + down * new.height, turns, flip)
    val moved = picture.copy(x = x, y = y, size = part * cover(new, width, height) / minOf(width, height))
    return copy(layers = layers.updated(layer.id) { it.copy(picture = moved) })
}
