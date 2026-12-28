package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.avesdrop.suite.core.R as CoreR

private val TEXT_COLORS = listOf(
    0xFFFFFFFF, 0xFF000000, 0xFFFFD600, 0xFFE53935, 0xFF1E88E5, 0xFF43A047, 0xFFEC407A, 0xFFFB8C00,
).map { it.toInt() }

internal enum class ItemEdit(val title: String) { Transform("Size and position"), Words("Text"), Green("Green screen") }

/** The panel under the picture that changes one clip. Nothing is kept until it is applied. */
@Composable
internal fun ItemPanel(
    which: ItemEdit,
    clip: Clip,
    onChange: (Clip) -> Unit,
    onCancel: () -> Unit,
    onApply: () -> Unit,
    picking: Boolean, // the next tap on the picture picks a green screen color
    onPicking: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Cancel") }
            Text(which.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = onApply, enabled = clip.kind != ClipKind.Text || clip.text.isNotBlank()) {
                Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Apply")
            }
        }
        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            when (which) {
                ItemEdit.Transform -> TransformFields(clip, onChange)
                ItemEdit.Words -> TextFields(clip, onChange)
                ItemEdit.Green -> GreenScreen(clip, onChange, picking, onPicking)
            }
        }
    }
}

@Composable
private fun SizeField(clip: Clip, onChange: (Clip) -> Unit) {
    val range = if (clip.kind == ClipKind.Text) TEXT_SIZES else PICTURE_SIZES
    NumberField(
        "Size", clip.scale * 100, range.start * 100..range.endInclusive * 100,
        { onChange(clip.copy(scale = it / 100)) }, unit = "%",
    )
}

@Composable
private fun TransformFields(clip: Clip, onChange: (Clip) -> Unit) {
    SizeField(clip, onChange)
    NumberField(
        "Rotation", (((clip.rotation % 360) + 360) % 360).roundToInt() % 360f, 0f..359f,
        { onChange(clip.copy(rotation = it)) }, unit = "°", wraps = true,
    )
    NumberField("Across", clip.x * 100, 0f..100f, { onChange(clip.copy(x = it / 100)) }, unit = "%")
    NumberField("Down", clip.y * 100, 0f..100f, { onChange(clip.copy(y = it / 100)) }, unit = "%")
    TextButton(
        onClick = {
            val normal = if (clip.kind == ClipKind.Text) clip.copy(scale = TEXT_DEFAULT_SIZE) else clip.copy(scale = 1f, byWidth = false)
            onChange(normal.copy(x = 0.5f, y = 0.5f, rotation = 0f))
        },
    ) { Text("Reset") }
    Text("Drag it on the picture to move it; pinch or use its handles to resize and turn it.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun TextFields(clip: Clip, onChange: (Clip) -> Unit) {
    OutlinedTextField(
        value = clip.text,
        onValueChange = { onChange(clip.copy(text = it.take(500), name = it.take(500))) },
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
                        if (color == clip.textColor) 3.dp else 1.dp,
                        if (color == clip.textColor) MaterialTheme.colorScheme.primary else Color.Gray,
                        CircleShape,
                    )
                    .clickable { onChange(clip.copy(textColor = color)) },
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextLook.entries.forEach { look ->
            FilterChip(selected = clip.textLook == look, onClick = { onChange(clip.copy(textLook = look)) }, label = { Text(look.name) })
        }
    }
    SizeField(clip, onChange)
}

@Composable
private fun GreenScreen(clip: Clip, onChange: (Clip) -> Unit, picking: Boolean, onPicking: (Boolean) -> Unit) {
    Text("Green screen", style = MaterialTheme.typography.labelMedium)
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(selected = picking, onClick = { onPicking(!picking) }, label = { Text("Pick from picture") })
        clip.keys.forEach { color ->
            // Tap a color to stop removing it.
            Box(
                Modifier
                    .size(32.dp)
                    .background(Color(color), CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    .clickable(onClickLabel = "Remove this color") { onChange(clip.copy(keys = clip.keys - color)) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(CoreR.drawable.ic_s_close),
                    contentDescription = "Remove this color",
                    tint = if (Color(color).luminance() > 0.4f) Color.Black else Color.White,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
    if (picking) Text("Tap the color to remove on the picture.", style = MaterialTheme.typography.bodySmall)
    if (clip.keys.isEmpty()) return
    NumberField(
        "Strength", clip.keyStrength.toFloat(), 1f..100f,
        { onChange(clip.copy(keyStrength = it.roundToInt())) },
    )
    val length = clip.timelineMs
    val from = clip.keyFromMs.coerceIn(0L, length)
    val to = if (clip.keyToMs <= 0) length else clip.keyToMs.coerceAtMost(length)
    NumberField(
        "Starts", from / 1000f, 0f..length / 1000f,
        { onChange(clip.copy(keyFromMs = (it * 1000).roundToInt().toLong().coerceIn(0L, maxOf(0L, to - 100)))) },
        step = 0.1f, decimals = 1, unit = "s",
    )
    NumberField(
        "Ends", to / 1000f, 0f..length / 1000f,
        {
            val end = (it * 1000).roundToInt().toLong().coerceAtLeast(from + 100)
            // At the very end it keeps following the clip when that is made longer.
            onChange(clip.copy(keyToMs = if (end >= length - 50) 0L else end))
        },
        step = 0.1f, decimals = 1, unit = "s",
    )
}
