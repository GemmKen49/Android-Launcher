package com.avesdrop.suite.feature.workspace

import com.avesdrop.suite.core.design.checkerboard
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.FullScreenDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import android.graphics.Bitmap

/**
 * The whole image of a picture layer, about [side] pixels on its longer side; for an animated image the frame that was
 * chosen. Null when the file can't be read. Blocking.
 */
internal fun decodePicture(picture: Picture, side: Int): Bitmap? {
    if (picture.frame < 0) return decodeFrame(picture.path, 0L, side)
    return runCatching {
        val moving = loadMoving(picture.path) ?: return decodeFrame(picture.path, 0L, side)
        moving.frame(picture.frame)
    }.getOrNull()
}

/** Picks the one frame of an animated image that goes on the photo. */
@Composable
internal fun FramePickerDialog(path: String, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val moving by produceState<MovingPicture?>(null, path) { value = withContext(Dispatchers.IO) { loadMoving(path) } }
    var frame by remember(path) { mutableIntStateOf(0) }
    val image by produceState<ImageBitmap?>(null, moving, frame) {
        value = moving?.let { withContext(Dispatchers.IO) { it.frame(frame).asImageBitmap() } }
    }
    FullScreenDialog(
        title = "Choose a frame",
        onDismiss = onDismiss,
        actions = { TextButton(onClick = { onPick(frame) }, enabled = moving != null) { Text("Use") } },
    ) {
        Box(Modifier.fillMaxWidth().weight(1f).padding(16.dp), contentAlignment = Alignment.Center) {
            val shown = image
            if (shown == null) {
                CircularProgressIndicator()
            } else {
                Image(
                    shown,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().checkerboard(shown, fitted = true),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        val last = (moving?.count ?: 1) - 1
        Text("Frame ${frame + 1} of ${last + 1}", Modifier.align(Alignment.CenterHorizontally))
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { frame-- }, enabled = frame > 0) { Text("‹") }
            Slider(
                value = frame.toFloat(),
                onValueChange = { frame = it.roundToInt().coerceIn(0, last.coerceAtLeast(0)) },
                valueRange = 0f..last.coerceAtLeast(1).toFloat(),
                enabled = last > 0,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { frame++ }, enabled = frame < last) { Text("›") }
        }
    }
}

/** Crops an image that lies on the photo: drag a corner, a side, or the frame itself. */
@Composable
internal fun PictureCropDialog(bitmap: Bitmap, current: CropFractions, onApply: (CropFractions) -> Unit, onDismiss: () -> Unit) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    var crop by remember { mutableStateOf(current) }
    var shape by remember { mutableStateOf<Float?>(null) } // the locked shape, width / height
    val ratio = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
    FullScreenDialog(
        title = "Crop",
        onDismiss = onDismiss,
        actions = { TextButton(onClick = { onApply(crop) }) { Text("Apply") } },
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(32.dp), contentAlignment = Alignment.Center) {
            val tall = ratio < constraints.maxWidth.toFloat() / constraints.maxHeight
            Box(Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = tall)) {
                Image(
                    image,
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize().checkerboard(image),
                )
                CropFrame(crop, shape?.let { it / ratio }, { crop = it }, Modifier.matchParentSize())
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = shape == null,
                onClick = {
                    shape = null
                    crop = FULL_CROP
                },
                label = { Text("Free") },
            )
            CROP_SHAPES.forEach { (label, value) ->
                FilterChip(
                    selected = shape == value,
                    onClick = {
                        shape = value
                        crop = centeredCrop(value, ratio)
                    },
                    label = { Text(label) },
                )
            }
        }
    }
}
