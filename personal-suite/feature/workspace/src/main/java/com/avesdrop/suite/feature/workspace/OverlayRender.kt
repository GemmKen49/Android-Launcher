package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

/** The largest side of an overlay's picture; more would not fit in a graphics texture. */
private const val MAX_SIDE = 4096

/**
 * The overlay as a picture for a frame [frameWidth] pixels wide, not yet turned. The preview and the export both draw
 * this, so they look the same. Null when there is nothing to draw. Blocking for pictures: call off the main thread.
 */
internal fun renderOverlay(overlay: Overlay, frameWidth: Int): Bitmap? = runCatching {
    when (overlay.kind) {
        OverlayKind.Text -> renderText(overlay, frameWidth)
        OverlayKind.Image -> keyed(renderImage(overlay, frameWidth), overlay)
        OverlayKind.Video -> null // its frames come from a FrameReader
    }
}.getOrNull()

/** [picture] with the green screen color removed. */
private fun keyed(picture: Bitmap, overlay: Overlay): Bitmap {
    if (overlay.keyColor == KEY_OFF) return picture
    val width = picture.width
    val height = picture.height
    val pixels = IntArray(width * height)
    picture.getPixels(pixels, 0, width, 0, 0, width, height)
    keyFor(overlay.keyColor, overlay.keyStrength, pixels, width, height)?.apply(pixels)
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

private fun renderText(overlay: Overlay, frameWidth: Int): Bitmap? {
    if (overlay.text.isBlank()) return null
    val textSize = (overlay.size * frameWidth).coerceAtLeast(4f)
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        this.textSize = textSize
        typeface = Typeface.DEFAULT_BOLD
        color = overlay.color
    }
    // As wide as the longest line, and wrapped when that is wider than the picture.
    val wanted = overlay.text.split('\n').maxOf { ceil(Layout.getDesiredWidth(it, paint)).toInt() }
    val width = wanted.coerceIn(1, (frameWidth * 0.95f).toInt().coerceAtLeast(1))
    val layout = StaticLayout.Builder.obtain(overlay.text, 0, overlay.text.length, paint, width)
        .setAlignment(Layout.Alignment.ALIGN_CENTER)
        .build()
    val pad = ceil(textSize * 0.25f).toInt()
    val bitmap = Bitmap.createBitmap(
        (width + 2 * pad).coerceAtMost(MAX_SIDE),
        (layout.height + 2 * pad).coerceAtMost(MAX_SIDE),
        Bitmap.Config.ARGB_8888,
    )
    val canvas = Canvas(bitmap)
    // Dark behind light letters, and light behind dark ones.
    val c = overlay.color
    val brightness = (0.299f * (c shr 16 and 255) + 0.587f * (c shr 8 and 255) + 0.114f * (c and 255)) / 255f
    val behind = if (brightness > 0.45f) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    if (overlay.look == TextLook.Box) {
        val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = behind
            alpha = 190
        }
        canvas.drawRoundRect(RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), pad.toFloat(), pad.toFloat(), box)
    }
    canvas.translate(pad.toFloat(), pad.toFloat())
    if (overlay.look == TextLook.Outline) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = textSize * 0.14f
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = behind
        layout.draw(canvas)
        paint.style = Paint.Style.FILL
        paint.color = overlay.color
    }
    layout.draw(canvas)
    return bitmap
}

private fun renderImage(overlay: Overlay, frameWidth: Int): Bitmap {
    val wanted = (overlay.size * frameWidth).roundToInt().coerceIn(1, MAX_SIDE)
    // ImageDecoder turns the picture upright itself.
    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(overlay.path))) { decoder, info, _ ->
        var width = wanted
        var height = (wanted.toLong() * info.size.height / info.size.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        if (height > MAX_SIDE) {
            width = (width.toLong() * MAX_SIDE / height).toInt().coerceAtLeast(1)
            height = MAX_SIDE
        }
        decoder.setTargetSize(width, height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}
