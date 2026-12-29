package com.avesdrop.suite.core.media

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import kotlin.math.roundToInt

private val SEE_THROUGH_TYPES = setOf("image/png", "image/apng", "image/webp", "image/gif", "image/avif")

/**
 * Whether a picture of this type can have transparent parts. MediaStore's thumbnails lose them, so such a picture is
 * made small from the file itself, with [decodeSmall].
 */
fun mayBeSeeThrough(mime: String?): Boolean = mime in SEE_THROUGH_TYPES

/** The picture with its shorter side about [side] pixels, transparency kept. Null if it can't be read. Blocking. */
fun decodeSmall(source: ImageDecoder.Source, side: Int): Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val width = info.size.width
        val height = info.size.height
        // A very long, thin picture is held to four times that along its length.
        val factor = minOf(1f, side.toFloat() / minOf(width, height), 4f * side / maxOf(width, height))
        if (factor < 1f) {
            decoder.setTargetSize((width * factor).roundToInt().coerceAtLeast(1), (height * factor).roundToInt().coerceAtLeast(1))
        }
    }
}.getOrNull()
