package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import kotlin.math.abs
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

@Composable
internal fun FilterPanel(clip: Clip, look: Look, onChange: (Look) -> Unit, onCancel: () -> Unit, onAll: () -> Unit, onDone: () -> Unit) {
    val sample = rememberPicture(clip.path, if (clip.kind == ClipKind.Image) 0L else clip.startMs, 240)
    Column(Modifier.fillMaxWidth()) {
        PanelHeader("Filters", onCancel, onAll, onDone)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Filter.entries.forEach { filter ->
                val chosen = look.filter == filter.id
                Column(
                    Modifier.width(68.dp).clickable { onChange(look.copy(filter = filter.id)) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(2.dp, if (chosen) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(8.dp)),
                    ) {
                        if (sample != null) {
                            Image(
                                sample,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                colorFilter = colorFilterFor(look.copy(filter = filter.id)),
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    Text(
                        filter.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun AdjustPanel(look: Look, onChange: (Look) -> Unit, onCancel: () -> Unit, onAll: () -> Unit, onDone: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        PanelHeader("Adjust", onCancel, onAll, onDone)
        Column(Modifier.padding(horizontal = 16.dp)) {
            AdjustSlider("Brightness", look.brightness, -0.6f..0.6f) { onChange(look.copy(brightness = it)) }
            AdjustSlider("Contrast", look.contrast, 0.5f..1.5f) { onChange(look.copy(contrast = it)) }
            AdjustSlider("Saturation", look.saturation, 0f..2f) { onChange(look.copy(saturation = it)) }
            AdjustSlider("Warmth", look.warmth, -1f..1f) { onChange(look.copy(warmth = it)) }
            TextButton(onClick = { onChange(Look(filter = look.filter)) }) { Text("Reset") }
        }
    }
}

@Composable
private fun AdjustSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(Modifier.height(40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(88.dp), style = MaterialTheme.typography.bodySmall)
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
    }
}

private val CROP_SHAPES = listOf("1:1" to 1f, "9:16" to 9f / 16f, "16:9" to 16f / 9f, "4:3" to 4f / 3f, "3:4" to 3f / 4f)

/** Crops one clip. The picture is shown as turned and mirrored; drag a corner, or the frame itself. */
@Composable
internal fun CropDialog(clip: Clip, timeMs: Long, onDismiss: () -> Unit, onApply: (Clip) -> Unit) {
    val picture = rememberPicture(clip.path, timeMs, 1080)
    var crop by remember(clip.id) { mutableStateOf(clip.shownCrop()) }
    var ratio by remember(clip.id) { mutableStateOf<Float?>(null) } // the locked shape, width / height
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Crop") },
        text = {
            Column {
                Box(Modifier.fillMaxWidth().height(360.dp), contentAlignment = Alignment.Center) {
                    if (picture == null) {
                        CircularProgressIndicator()
                    } else {
                        val whole = clip.copy(crop = FULL_CROP)
                        val (w, h) = shownSize(picture.width.toFloat(), picture.height.toFloat(), whole)
                        Box(Modifier.aspectRatio(w / h)) {
                            Shaped(picture.width.toFloat(), picture.height.toFloat(), whole, Modifier.fillMaxSize()) {
                                Image(picture, contentDescription = null, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
                            }
                            CropFrame(crop, ratio?.let { it / (w / h) }, { crop = it }, Modifier.matchParentSize())
                        }
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
        },
        confirmButton = { TextButton(onClick = { onApply(clip.withShownCrop(crop)) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The frame over the picture. [shape] is its locked width / height in fractions of the picture, or null. */
@Composable
private fun CropFrame(crop: CropFractions, shape: Float?, onChange: (CropFractions) -> Unit, modifier: Modifier) {
    // The gesture handler lives across recompositions, so it reads these through State.
    val latest by rememberUpdatedState(crop)
    val latestShape by rememberUpdatedState(shape)
    val change by rememberUpdatedState(onChange)
    Canvas(
        modifier.pointerInput(Unit) {
            var corner: Pair<Boolean, Boolean>? = null // left?, top?
            detectDragGestures(
                onDragStart = { at ->
                    val reach = 36.dp.toPx()
                    val c = latest
                    val nearLeft = abs(at.x - c.left * size.width) < reach
                    val nearRight = abs(at.x - c.right * size.width) < reach
                    val nearTop = abs(at.y - c.top * size.height) < reach
                    val nearBottom = abs(at.y - c.bottom * size.height) < reach
                    corner = if ((nearLeft || nearRight) && (nearTop || nearBottom)) nearLeft to nearTop else null
                },
            ) { event, amount ->
                event.consume()
                val dx = amount.x / size.width
                val dy = amount.y / size.height
                val grabbed = corner
                change(if (grabbed == null) moveCrop(latest, dx, dy) else dragCorner(latest, grabbed.first, grabbed.second, dx, dy, latestShape))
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
        for (x in listOf(left, left + width)) {
            for (y in listOf(top, top + height)) drawCircle(Color.White, 7.dp.toPx(), Offset(x, y))
        }
    }
}
