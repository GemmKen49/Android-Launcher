package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

internal fun colorFilterFor(look: Look): ColorFilter? =
    if (look.isPlain) null else ColorFilter.colorMatrix(ColorMatrix(lookMatrix(look)))

/** A larger picture than the timeline's, for the preview and the crop screen. */
@Composable
internal fun rememberPicture(path: String, timeMs: Long, side: Int): ImageBitmap? {
    val picture by produceState<ImageBitmap?>(null, path, timeMs, side) {
        value = withContext(Dispatchers.IO) { decodeFrame(path, timeMs, side, exact = true)?.asImageBitmap() }
    }
    return picture
}

/**
 * Shows [content], a picture of [width] x [height], cropped, mirrored and turned the way [clip] says, as large as the
 * space allows. The export does the same things in the same order.
 */
@Composable
internal fun Shaped(width: Float, height: Float, clip: Clip, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val (shownW, shownH) = shownSize(width.coerceAtLeast(1f), height.coerceAtLeast(1f), clip)
        val scale = min(constraints.maxWidth / shownW, constraints.maxHeight / shownH)
        val outW = (shownW * scale).roundToInt().coerceAtLeast(1)
        val outH = (shownH * scale).roundToInt().coerceAtLeast(1)
        // The cropped frame before it is turned.
        val frameW = if (clip.turns % 2 != 0) outH else outW
        val frameH = if (clip.turns % 2 != 0) outW else outH
        val crop = clip.crop
        val fullW = (frameW / (crop.right - crop.left)).roundToInt()
        val fullH = (frameH / (crop.bottom - crop.top)).roundToInt()

        Layout(
            modifier = Modifier.clipToBounds(),
            content = {
                Layout(content = { Box { content() } }, modifier = Modifier.clipToBounds()) { measurables, _ ->
                    val placeable = measurables.single().measure(Constraints.fixed(fullW, fullH))
                    layout(frameW, frameH) { placeable.place((-crop.left * fullW).roundToInt(), (-crop.top * fullH).roundToInt()) }
                }
            },
        ) { measurables, _ ->
            val placeable = measurables.single().measure(Constraints.fixed(frameW, frameH))
            layout(outW, outH) {
                placeable.placeWithLayer((outW - frameW) / 2, (outH - frameH) / 2) {
                    scaleX = if (clip.mirror) -1f else 1f
                    rotationZ = 90f * clip.turns
                }
            }
        }
    }
}
