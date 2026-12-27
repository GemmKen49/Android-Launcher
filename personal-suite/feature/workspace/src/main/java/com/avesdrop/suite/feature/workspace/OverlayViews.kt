package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import com.avesdrop.suite.core.R as CoreR

/** The frame width overlays are drawn for in the preview, before being scaled to the screen. */
private const val REFERENCE_WIDTH = 1080

/** The overlays over the preview, which must have the shape of the finished picture. They can be dragged into place. */
@Composable
internal fun OverlayLayer(
    overlays: List<Overlay>,
    selectedId: Long?,
    onSelect: (Long) -> Unit,
    onMove: (Long, Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.clipToBounds()) {
        val frameW = constraints.maxWidth.toFloat()
        val frameH = constraints.maxHeight.toFloat()
        overlays.forEach { overlay ->
            key(overlay.id) {
                OverlayItem(overlay, frameW, frameH, overlay.id == selectedId, { onSelect(overlay.id) }) { x, y ->
                    onMove(overlay.id, x, y)
                }
            }
        }
    }
}

@Composable
private fun OverlayItem(
    overlay: Overlay,
    frameW: Float,
    frameH: Float,
    selected: Boolean,
    onSelect: () -> Unit,
    onMoved: (Float, Float) -> Unit,
) {
    // Only what changes the drawing itself makes it be drawn again; moving and turning do not.
    val drawing = overlay.copy(id = 0L, atMs = 0L, durationMs = 0L, x = 0f, y = 0f, rotation = 0f)
    val bitmap by produceState<android.graphics.Bitmap?>(null, drawing) {
        value = withContext(Dispatchers.IO) { renderOverlay(drawing, REFERENCE_WIDTH) }
    }
    val picture = bitmap ?: return
    val scale = frameW / REFERENCE_WIDTH
    val width = picture.width * scale
    val height = picture.height * scale
    var drag by remember(overlay.x, overlay.y) { mutableStateOf<Pair<Float, Float>?>(null) }
    val x = drag?.first ?: overlay.x
    val y = drag?.second ?: overlay.y
    val latest by rememberUpdatedState(overlay)
    val select by rememberUpdatedState(onSelect)
    val moved by rememberUpdatedState(onMoved)
    val size = with(LocalDensity.current) { Modifier.size(width.toDp(), height.toDp()) }
    Box(
        Modifier
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .offset { IntOffset((x * frameW - width / 2).roundToInt(), (y * frameH - height / 2).roundToInt()) }
            .then(size)
            .pointerInput(frameW, frameH) {
                detectDragGestures(
                    onDragStart = {
                        select()
                        drag = latest.x to latest.y
                    },
                    onDragEnd = { drag?.let { moved(it.first, it.second) } },
                    onDragCancel = { drag = null },
                ) { change, amount ->
                    change.consume()
                    val from = drag ?: (latest.x to latest.y)
                    drag = (from.first + amount.x / frameW).coerceIn(0f, 1f) to (from.second + amount.y / frameH).coerceIn(0f, 1f)
                }
            }
            .clickable { select() },
    ) {
        Image(
            picture.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { rotationZ = latest.rotation }
                .then(if (selected) Modifier.border(1.dp, Color.White) else Modifier),
        )
    }
}

/** The settings of one overlay, under the preview, which shows the changes as they are made. */
@Composable
internal fun OverlayPanel(overlay: Overlay, onChange: (Overlay) -> Unit, onCancel: () -> Unit, onApply: () -> Unit) {
    val isText = overlay.kind == OverlayKind.Text
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Cancel") }
            Text(
                if (isText) "Text" else "Picture",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onApply, enabled = !isText || overlay.text.isNotBlank()) {
                Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Apply")
            }
        }
        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            if (isText) {
                OutlinedTextField(
                    value = overlay.text,
                    onValueChange = { onChange(overlay.copy(text = it.take(500))) },
                    placeholder = { Text("Type here") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TEXT_COLORS.forEach { color ->
                        Box(
                            Modifier
                                .size(32.dp)
                                .background(Color(color), CircleShape)
                                .border(
                                    if (color == overlay.color) 3.dp else 1.dp,
                                    if (color == overlay.color) MaterialTheme.colorScheme.primary else Color.Gray,
                                    CircleShape,
                                )
                                .clickable { onChange(overlay.copy(color = color)) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextLook.entries.forEach { look ->
                        FilterChip(
                            selected = overlay.look == look,
                            onClick = { onChange(overlay.copy(look = look)) },
                            label = { Text(look.name) },
                        )
                    }
                }
            }
            Text("Size", style = MaterialTheme.typography.labelMedium)
            Slider(
                value = overlay.size,
                onValueChange = { onChange(overlay.copy(size = it)) },
                valueRange = if (isText) TEXT_SIZES else IMAGE_SIZES,
            )
            Text("Rotation: ${overlay.rotation.roundToInt()}°", style = MaterialTheme.typography.labelMedium)
            Slider(
                value = overlay.rotation,
                onValueChange = { onChange(overlay.copy(rotation = it.roundToInt().toFloat())) },
                valueRange = -180f..180f,
            )
            Text("Drag it on the picture to move it.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
