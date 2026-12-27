package com.avesdrop.suite.feature.workspace

import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

// Work on raw pixels: green screen and video color conversion. Plain Kotlin, without anything from Android.

internal const val KEY_OFF = 0
internal const val KEY_AUTO = 1 // take the color from the top left corner of the picture
internal val KEY_GREEN = 0xFF00FF00.toInt()
internal val KEY_BLUE = 0xFF0000FF.toInt()

/** Makes one color see-through, going by its hue, so that shadows and folds of a backdrop go too. */
internal class ChromaKey private constructor(
    private val keyU: Float,
    private val keyV: Float,
    private val cosFull: Float, // closer to the key's hue than this is removed entirely
    private val cosNone: Float, // and further than this is left alone
) {
    /** How solid a pixel stays, 0 to 255. */
    fun alpha(r: Int, g: Int, b: Int): Int {
        val u = -0.169f * r - 0.331f * g + 0.5f * b
        val v = 0.5f * r - 0.419f * g - 0.081f * b
        val strength = sqrt(u * u + v * v)
        if (strength < 8f) return 255 // grays have no hue to go by
        val cosine = (u * keyU + v * keyV) / strength
        if (cosine <= cosNone) return 255
        val hue = ((cosine - cosNone) / (cosFull - cosNone)).coerceIn(0f, 1f)
        // Full from a fairly dull color on: backdrops are often dim or unevenly lit.
        val colorful = ((strength - 8f) / 10f).coerceIn(0f, 1f)
        return (255f * (1f - hue * colorful)).roundToInt()
    }

    /** Applies the key to ARGB pixels in place. */
    fun apply(pixels: IntArray) {
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = minOf(p ushr 24, alpha(p shr 16 and 255, p shr 8 and 255, p and 255))
            pixels[i] = (p and 0x00FFFFFF) or (a shl 24)
        }
    }

    companion object {
        /** Null when [color] is gray, which has no hue to remove. [strength] is 1 to 100. */
        fun of(color: Int, strength: Int): ChromaKey? {
            val r = color shr 16 and 255
            val g = color shr 8 and 255
            val b = color and 255
            val u = -0.169f * r - 0.331f * g + 0.5f * b
            val v = 0.5f * r - 0.419f * g - 0.081f * b
            val length = sqrt(u * u + v * v)
            if (length < 12f) return null
            val degrees = strength.coerceIn(1, 100) * 0.9
            return ChromaKey(
                u / length, v / length,
                cos(Math.toRadians(degrees)).toFloat(), cos(Math.toRadians(degrees + 15)).toFloat(),
            )
        }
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

/** The key for a green screen setting, or null when there is none. The pixels are only looked at for [KEY_AUTO]. */
internal fun keyFor(color: Int, strength: Int, pixels: IntArray, width: Int, height: Int): ChromaKey? = when (color) {
    KEY_OFF -> null
    KEY_AUTO -> ChromaKey.of(pixels[(height / 50) * width + width / 50], strength)
    else -> ChromaKey.of(color, strength)
}
