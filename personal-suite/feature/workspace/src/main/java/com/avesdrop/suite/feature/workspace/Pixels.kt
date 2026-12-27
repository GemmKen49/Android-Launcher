package com.avesdrop.suite.feature.workspace

import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

// Work on raw pixels: green screen and video color conversion. Plain Kotlin, without anything from Android.

/**
 * Makes one color see-through. A colorful one is matched by its hue, so that shadows and folds of a backdrop go too;
 * white, gray and black have no hue and are matched by how near a pixel is to them.
 */
internal class ChromaKey private constructor(
    private val keyY: Float,
    private val keyU: Float, // for a colorful key, the direction of its hue
    private val keyV: Float,
    private val colorful: Boolean,
    private val full: Float, // colorful: cosine of the hue angle removed entirely; else: the distance
    private val none: Float, // and where nothing is removed any more
    private val floor: Float, // colorful: pixels with less color than this are left alone
) {
    /** How solid a pixel stays, 0 to 255. */
    fun alpha(r: Int, g: Int, b: Int): Int {
        val u = -0.169f * r - 0.331f * g + 0.5f * b
        val v = 0.5f * r - 0.419f * g - 0.081f * b
        if (!colorful) {
            val dy = 0.299f * r + 0.587f * g + 0.114f * b - keyY
            val du = u - keyU
            val dv = v - keyV
            val distance = sqrt(dy * dy + du * du + dv * dv)
            if (distance >= none) return 255
            return (255f * ((distance - full) / (none - full)).coerceIn(0f, 1f)).roundToInt()
        }
        val strength = sqrt(u * u + v * v)
        if (strength < floor) return 255
        val cosine = (u * keyU + v * keyV) / strength
        if (cosine <= none) return 255
        val hue = ((cosine - none) / (full - none)).coerceIn(0f, 1f)
        // Full from a fairly dull color on: backdrops are often dim or unevenly lit.
        val amount = ((strength - floor) / 10f).coerceIn(0f, 1f)
        return (255f * (1f - hue * amount)).roundToInt()
    }

    companion object {
        /** A key for [color]; [strength], 1 to 100, is how far from it still counts. */
        fun of(color: Int, strength: Int): ChromaKey {
            val r = color shr 16 and 255
            val g = color shr 8 and 255
            val b = color and 255
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            val u = -0.169f * r - 0.331f * g + 0.5f * b
            val v = 0.5f * r - 0.419f * g - 0.081f * b
            val length = sqrt(u * u + v * v)
            val wanted = strength.coerceIn(1, 100)
            if (length < 8f) {
                val distance = wanted * 0.8f
                return ChromaKey(y, u, v, false, distance, distance + 12f, 0f)
            }
            val degrees = wanted * 0.9
            return ChromaKey(
                y, u / length, v / length, true,
                cos(Math.toRadians(degrees)).toFloat(), cos(Math.toRadians(degrees + 15)).toFloat(),
                maxOf(4f, minOf(8f, 0.4f * length)),
            )
        }
    }
}

/** Makes every one of the [keys] colors see-through in ARGB [pixels], in place. */
internal fun removeColors(pixels: IntArray, keys: List<ChromaKey>) {
    if (keys.isEmpty()) return
    for (i in pixels.indices) {
        val p = pixels[i]
        val r = p shr 16 and 255
        val g = p shr 8 and 255
        val b = p and 255
        var alpha = p ushr 24
        for (key in keys) alpha = minOf(alpha, key.alpha(r, g, b))
        pixels[i] = (p and 0x00FFFFFF) or (alpha shl 24)
    }
}

/**
 * ARGB pixels of an I420 picture ([width] x [height], both even: all the Y values, then U and V at half size).
 * [bt709] is the color standard of HD video; [fullRange] says the values use all of 0..255.
 */
internal fun i420ToArgb(data: ByteArray, width: Int, height: Int, bt709: Boolean, fullRange: Boolean): IntArray {
    val pixels = IntArray(width * height)
    val scale = if (fullRange) 1f else 255f / 219f
    val chroma = if (fullRange) 1f else 255f / 224f
    // Fixed-point factors, so that the loop is integer only.
    val yk = (scale * 1024).roundToInt()
    val rv = ((if (bt709) 1.5748f else 1.402f) * chroma * 1024).roundToInt()
    val gu = ((if (bt709) 0.1873f else 0.3441f) * chroma * 1024).roundToInt()
    val gv = ((if (bt709) 0.4681f else 0.7141f) * chroma * 1024).roundToInt()
    val bu = ((if (bt709) 1.8556f else 1.772f) * chroma * 1024).roundToInt()
    val black = if (fullRange) 0 else 16
    val uAt = width * height
    val vAt = uAt + width / 2 * (height / 2)
    var i = 0
    for (row in 0 until height) {
        val line = (row / 2) * (width / 2)
        for (column in 0 until width) {
            val y = ((data[i].toInt() and 255) - black) * yk + 512 // rounds the shifts below
            val u = (data[uAt + line + column / 2].toInt() and 255) - 128
            val v = (data[vAt + line + column / 2].toInt() and 255) - 128
            val r = ((y + rv * v) shr 10).coerceIn(0, 255)
            val g = ((y - gu * u - gv * v) shr 10).coerceIn(0, 255)
            val b = ((y + bu * u) shr 10).coerceIn(0, 255)
            pixels[i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            i++
        }
    }
    return pixels
}
