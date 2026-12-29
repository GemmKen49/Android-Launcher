package com.avesdrop.suite.feature.workspace

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private const val LINGER_MS = 1_000L
private const val FADE_MS = 180

/** When the brush's size should be shown in the middle of the picture. */
internal class BrushPreview {
    var held by mutableStateOf(false) // its size bar is being dragged
    var changes by mutableIntStateOf(0)
        private set

    /** The size or color was changed. */
    fun changed() {
        changes++
    }
}

/** Tells where the one finger on this is, or null when there is none or more than one. It takes nothing from others. */
internal fun Modifier.trackFinger(onFinger: (Offset?) -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        onFinger(down.position)
        var several = false
        try {
            do {
                val event = awaitPointerEvent()
                val pressed = event.changes.filter { it.pressed }
                if (pressed.size > 1) several = true
                onFinger(pressed.singleOrNull()?.position?.takeUnless { several })
            } while (event.changes.any { it.pressed })
        } finally {
            onFinger(null)
        }
    }
}

/** A circle readable on light and dark pictures alike. */
private fun DrawScope.ring(center: Offset, radius: Float, alpha: Float) {
    drawCircle(Color.Black.copy(alpha = 0.6f * alpha), radius, center, style = Stroke(3.dp.toPx()))
    drawCircle(Color.White.copy(alpha = alpha), radius, center, style = Stroke(1.5.dp.toPx()))
}

/**
 * Lies over a picture being painted on. It shows the brush, [diameter] pixels across, around the [finger], and in the
 * middle over a darkened picture while its size or color is being chosen. [color] is null for the eraser.
 */
@Composable
internal fun BrushOverlay(preview: BrushPreview, finger: Offset?, diameter: Float, color: Color?, modifier: Modifier = Modifier) {
    var showing by remember { mutableStateOf(false) }
    LaunchedEffect(preview.changes, preview.held) {
        if (preview.changes == 0 && !preview.held) return@LaunchedEffect
        showing = true
        if (!preview.held) {
            delay(LINGER_MS)
            showing = false
        }
    }
    var last by remember { mutableStateOf(Offset.Zero) }
    if (finger != null) last = finger
    val middle by animateFloatAsState(if (showing && finger == null) 1f else 0f, tween(FADE_MS), label = "size")
    val touch by animateFloatAsState(if (finger != null) 1f else 0f, tween(if (finger != null) 0 else FADE_MS), label = "touch")
    Canvas(modifier.fillMaxSize().clipToBounds()) {
        val radius = (diameter / 2).coerceAtLeast(1f)
        if (middle > 0f) {
            drawRect(Color.Black.copy(alpha = 0.6f * middle))
            val center = Offset(size.width / 2, size.height / 2)
            if (color != null) drawCircle(color.copy(alpha = color.alpha * middle), radius, center)
            ring(center, radius, middle)
        }
        if (touch > 0f) ring(last, radius, touch)
    }
}
