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
