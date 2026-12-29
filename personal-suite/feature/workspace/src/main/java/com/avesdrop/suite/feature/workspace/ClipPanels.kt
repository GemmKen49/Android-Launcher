package com.avesdrop.suite.feature.workspace

import com.avesdrop.suite.core.design.checkerboard
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import com.avesdrop.suite.core.design.FullScreenDialog
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.R as CoreR

/** The name of a panel with cancel, "apply to all" and done. */
@Composable
private fun PanelHeader(title: String, onCancel: () -> Unit, onAll: () -> Unit, onDone: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onCancel) { Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Cancel") }
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onAll) { Text("Apply to all") }
        IconButton(onClick = onDone) { Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Done") }
    }
}

/** The color changes of a clip: its filters, picked from previews, and the adjustments. */
@Composable
internal fun AdjustPanel(clip: Clip, look: Look, onChange: (Look) -> Unit, onCancel: () -> Unit, onAll: () -> Unit, onDone: () -> Unit) {
    val sample = rememberPicture(clip.path, if (clip.kind == ClipKind.Image) 0L else clip.startMs, 720)
    var picking by remember { mutableStateOf(false) }
    // The filters are tried on what the clip shows, not on the whole file.
    val shownPart = remember(sample, clip.crop, clip.turns, clip.mirror) {
        sample?.let { filterSample(it.asAndroidBitmap(), clip.crop, clip.turns, clip.mirror) }
    }
    Column(Modifier.fillMaxWidth()) {
        PanelHeader("Adjust", onCancel, onAll, onDone)
        Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            val names = look.filters.joinToString(" → ") { it.label }.ifEmpty { "None" }
            TextButton(onClick = { picking = true }) { Text("Filters: $names") }
            SliderField("Brightness", look.brightness, -0.6f..0.6f, { onChange(look.copy(brightness = it)) })
            SliderField("Contrast", look.contrast, 0.5f..1.5f, { onChange(look.copy(contrast = it)) })
            SliderField("Saturation", look.saturation, 0f..2f, { onChange(look.copy(saturation = it)) })
            SliderField("Warmth", look.warmth, -1f..1f, { onChange(look.copy(warmth = it)) })
            TextButton(onClick = { onChange(Look(filter = look.filter)) }) { Text("Reset") }
        }
    }
    if (picking) {
        FilterDialog(
            shownPart,
            look,
            onApply = {
                picking = false
                onChange(it)
            },
            onDismiss = { picking = false },
        )
    }
}

internal val CROP_SHAPES = listOf("1:1" to 1f, "9:16" to 9f / 16f, "16:9" to 16f / 9f, "4:3" to 4f / 3f, "3:4" to 3f / 4f)

/** Crops one clip. The picture is shown as turned and mirrored; drag a corner, or the frame itself. */
@Composable
internal fun CropDialog(clip: Clip, timeMs: Long, onDismiss: () -> Unit, onApply: (Clip) -> Unit) {
    val picture = rememberPicture(clip.path, timeMs, 1080)
    var crop by remember(clip.id) { mutableStateOf(clip.shownCrop()) }
    var ratio by remember(clip.id) { mutableStateOf<Float?>(null) } // the locked shape, width / height
    FullScreenDialog(
        title = "Crop",
        onDismiss = onDismiss,
        actions = { TextButton(onClick = { onApply(clip.withShownCrop(crop)) }) { Text("Apply") } },
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(32.dp), contentAlignment = Alignment.Center) {
            if (picture == null) {
                CircularProgressIndicator()
            } else {
                val whole = clip.copy(crop = FULL_CROP)
                val (w, h) = shownSize(picture.width.toFloat(), picture.height.toFloat(), whole)
                // As large as fits, whichever side of the space runs out first.
                val tall = w / h < constraints.maxWidth.toFloat() / constraints.maxHeight
                Box(Modifier.aspectRatio(w / h, matchHeightConstraintsFirst = tall)) {
                    Shaped(picture.width.toFloat(), picture.height.toFloat(), whole, Modifier.fillMaxSize()) {
                        Image(
                            picture,
                            contentDescription = null,
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize().checkerboard(picture),
                        )
                    }
                    CropFrame(crop, ratio?.let { it / (w / h) }, { crop = it }, Modifier.matchParentSize())
                }
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = ratio == null,
                onClick = {
                    ratio = null
                    crop = FULL_CROP
                },
                label = { Text("Free") },
            )
            CROP_SHAPES.forEach { (label, value) ->
                FilterChip(
                    selected = ratio == value,
                    enabled = picture != null,
                    onClick = {
                        if (picture != null) {
                            val (w, h) = shownSize(picture.width.toFloat(), picture.height.toFloat(), clip.copy(crop = FULL_CROP))
                            ratio = value
                            crop = centeredCrop(value, w / h)
                        }
                    },
                    label = { Text(label) },
                )
            }
        }
    }
}

/** The frame over the picture. [shape] is its locked width / height in fractions of the picture, or null. */
@Composable
internal fun CropFrame(crop: CropFractions, shape: Float?, onChange: (CropFractions) -> Unit, modifier: Modifier) {
    // The gesture handler lives across recompositions, so it reads these through State.
    val latest by rememberUpdatedState(crop)
    val latestShape by rememberUpdatedState(shape)
    val change by rememberUpdatedState(onChange)
    Canvas(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                // Taken from where the finger first landed, not where the drag was noticed.
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val c = latest
                val edges = grabbedEdges(
                    down.position.x, down.position.y,
                    c.left * size.width, c.top * size.height, c.right * size.width, c.bottom * size.height,
                    reach = 44.dp.toPx(),
                )
                do {
                    val event = awaitPointerEvent()
                    val finger = event.changes.firstOrNull { it.id == down.id } ?: break
                    val amount = finger.positionChange()
                    finger.consume()
                    if (amount != Offset.Zero) {
                        change(dragEdges(latest, edges, amount.x / size.width, amount.y / size.height, latestShape))
                    }
                } while (finger.pressed)
            }
        },
    ) {
        val left = crop.left * size.width
        val top = crop.top * size.height
        val width = (crop.right - crop.left) * size.width
        val height = (crop.bottom - crop.top) * size.height
        val dim = Color.Black.copy(alpha = 0.6f)
        drawRect(dim, Offset.Zero, Size(size.width, top))
        drawRect(dim, Offset(0f, top + height), Size(size.width, (size.height - top - height).coerceAtLeast(0f)))
        drawRect(dim, Offset(0f, top), Size(left, height))
        drawRect(dim, Offset(left + width, top), Size((size.width - left - width).coerceAtLeast(0f), height))
        drawRect(Color.White, Offset(left, top), Size(width, height), style = Stroke(2.dp.toPx()))
        // Thick corners and side bars show where to take hold.
        val thick = 6.dp.toPx()
        val arm = minOf(24.dp.toPx(), width / 3, height / 3)
        fun bar(from: Offset, to: Offset) = drawLine(Color.White, from, to, thick, StrokeCap.Round)
        for ((x, inwardX) in listOf(left to arm, left + width to -arm)) {
            for ((y, inwardY) in listOf(top to arm, top + height to -arm)) {
                bar(Offset(x, y), Offset(x + inwardX, y))
                bar(Offset(x, y), Offset(x, y + inwardY))
            }
        }
        val middleX = left + width / 2
        val middleY = top + height / 2
        bar(Offset(middleX - arm / 2, top), Offset(middleX + arm / 2, top))
        bar(Offset(middleX - arm / 2, top + height), Offset(middleX + arm / 2, top + height))
        bar(Offset(left, middleY - arm / 2), Offset(left, middleY + arm / 2))
        bar(Offset(left + width, middleY - arm / 2), Offset(left + width, middleY + arm / 2))
    }
}
