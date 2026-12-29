package com.avesdrop.suite.feature.workspace

/**
 * How far to scroll in one frame while something is held [at] pixels into a view [size] pixels long: nothing in the
 * middle, then faster the further it goes into the [zone] along either edge, up to [fastest]. Negative is towards the
 * start.
 */
internal fun edgeScroll(at: Float, size: Float, zone: Float, fastest: Float): Float {
    val reach = minOf(zone, size / 3f)
    if (reach <= 0f) return 0f
    val depth = when {
        at < reach -> -((reach - at) / reach)
        at > size - reach -> (at - (size - reach)) / reach
        else -> 0f
    }
    return depth.coerceIn(-1f, 1f) * fastest
}
