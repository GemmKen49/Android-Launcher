package com.avesdrop.suite.feature.workspace

import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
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

/** The clip under the playhead as it will look: video from the player, a picture drawn directly. */
@Composable
internal fun ClipPreview(exo: ExoPlayer, clip: Clip, playing: Boolean, modifier: Modifier = Modifier) {
    var videoSize by remember { mutableStateOf(exo.videoSize) }
    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) videoSize = size
            }
        }
        exo.addListener(listener)
        onDispose { exo.removeListener(listener) }
    }
    val image = clip.kind == ClipKind.Image
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        // The video view stays in place behind a picture, so the player never loses its surface.
        val width = videoSize.width * videoSize.pixelWidthHeightRatio
        Shaped(
            width = if (width > 0f) width else 16f,
            height = if (videoSize.height > 0) videoSize.height.toFloat() else 9f,
            clip = if (image) clip.copy(crop = FULL_CROP, turns = 0, mirror = false) else clip,
            modifier = Modifier.fillMaxSize(),
        ) {
            AndroidView(
                factory = { context -> TextureView(context).also { exo.setVideoTextureView(it) } },
                update = { view ->
                    view.keepScreenOn = playing
                    view.setLayerPaint(
                        if (clip.look.isPlain) null else Paint().apply { colorFilter = ColorMatrixColorFilter(lookMatrix(clip.look)) },
                    )
                },
                onRelease = { exo.clearVideoTextureView(it) },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (image) {
            val picture = rememberPicture(clip.path, 0L, 1440)
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                if (picture != null) {
                    Shaped(picture.width.toFloat(), picture.height.toFloat(), clip, Modifier.fillMaxSize()) {
                        Image(
                            picture,
                            contentDescription = null,
                            contentScale = ContentScale.FillBounds,
                            colorFilter = colorFilterFor(clip.look),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}
