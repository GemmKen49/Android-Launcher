package com.avesdrop.suite.feature.workspace

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The color wheel's sums: a ring of hues around a triangle of that hue, white and black. Plain Kotlin.

/** The full-strength color of a [hue] in degrees, as ARGB. */
internal fun hueColor(hue: Float): Int {
    val h = ((hue % 360f) + 360f) % 360f / 60f
    val rising = ((h - floor(h)) * 255).roundToInt()
    val falling = 255 - rising
    val (r, g, b) = when (h.toInt()) {
        0 -> Triple(255, rising, 0)
        1 -> Triple(falling, 255, 0)
        2 -> Triple(0, 255, rising)
        3 -> Triple(0, falling, 255)
        4 -> Triple(rising, 0, 255)
        else -> Triple(255, 0, falling)
    }
    return rgb(r, g, b)
}

private fun rgb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

/** How much of the pure hue, of white and of black make a color. The three add up to 1. */
internal data class Mix(val hue: Float, val white: Float, val black: Float)

/** The hue (degrees) and mix of [color]; a gray keeps [fallbackHue]. */
internal fun mixOf(color: Int, fallbackHue: Float = 0f): Pair<Float, Mix> {
    val r = (color shr 16 and 255) / 255f
    val g = (color shr 8 and 255) / 255f
    val b = (color and 255) / 255f
    val high = max(r, max(g, b))
    val low = min(r, min(g, b))
    val spread = high - low
    val hue = when {
        spread < 0.001f -> fallbackHue
        high == r -> 60f * (((g - b) / spread + 6f) % 6f)
        high == g -> 60f * ((b - r) / spread + 2f)
        else -> 60f * ((r - g) / spread + 4f)
    }
    return Pair(hue, Mix(spread, low, 1f - high))
}

internal fun colorOf(hue: Float, mix: Mix): Int {
    val pure = hueColor(hue)
    fun channel(shift: Int) = ((pure shr shift and 255) * mix.hue + 255f * mix.white).roundToInt().coerceIn(0, 255)
    return rgb(channel(16), channel(8), channel(0))
}

/**
 * The mix at (x, y) of a triangle whose corners are the hue (ax, ay), white (bx, by) and black (cx, cy). A point
 * outside gives the nearest mix on the edge.
 */
internal fun mixAt(x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float): Mix {
    val area = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
    val a = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) / area
    val b = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) / area
    val c = 1f - a - b
    if (a >= 0f && b >= 0f && c >= 0f) return Mix(a, b, c)
    // The nearest point on each side; the closest of the three wins.
    fun along(px: Float, py: Float, qx: Float, qy: Float): Triple<Float, Float, Float> {
        val dx = qx - px
        val dy = qy - py
        val t = (((x - px) * dx + (y - py) * dy) / (dx * dx + dy * dy)).coerceIn(0f, 1f)
        val nx = px + t * dx - x
        val ny = py + t * dy - y
        return Triple(t, nx * nx + ny * ny, 0f)
    }
    val ab = along(ax, ay, bx, by)
    val bc = along(bx, by, cx, cy)
    val ca = along(cx, cy, ax, ay)
    return when (minOf(ab.second, bc.second, ca.second)) {
        ab.second -> Mix(1f - ab.first, ab.first, 0f)
        bc.second -> Mix(0f, 1f - bc.first, bc.first)
        else -> Mix(ca.first, 0f, 1f - ca.first)
    }
}
