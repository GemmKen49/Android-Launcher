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

internal enum class ItemEdit(val title: String) { Transform("Size and position"), Words("Text"), Green("Green screen"), Sound("Equaliser") }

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
    onApplyAll: () -> Unit, // the equaliser to every clip with sound
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Cancel") }
            Text(which.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = onApply, enabled = clip.kind != ClipKind.Text || clip.text.isNotBlank()) {
                Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Apply")
            }
        }
        val tall = if (which == ItemEdit.Sound) 320.dp else 240.dp
        Column(Modifier.heightIn(max = tall).verticalScroll(rememberScrollState())) {
            when (which) {
                ItemEdit.Transform -> TransformFields(clip, onChange)
                ItemEdit.Words -> TextFields(clip, onChange)
                ItemEdit.Green -> GreenScreen(clip, onChange, picking, onPicking)
                ItemEdit.Sound -> EqualizerFields(clip, onChange, onApplyAll)
            }
        }
    }
}

@Composable
private fun EqualizerFields(clip: Clip, onChange: (Clip) -> Unit, onApplyAll: () -> Unit) {
    val gains = List(EQ_BANDS.size) { clip.eq.getOrElse(it) { 0f } }
    fun set(band: Int, value: Float) {
        onChange(clip.copy(eq = gains.toMutableList().also { it[band] = (value * 2).roundToInt() / 2f }))
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        EQ_PRESETS.forEach { (name, preset) ->
            FilterChip(selected = gains == preset, onClick = { onChange(clip.copy(eq = preset)) }, label = { Text(name) })
        }
    }
    EQ_BANDS.forEachIndexed { band, hertz ->
        val label = if (hertz < 1000) "$hertz Hz" else "${(hertz / 1000f).toString().removeSuffix(".0")} kHz"
        NumberField(
            label, gains[band], -EQ_MAX_DB..EQ_MAX_DB, { set(band, it) },
            step = 0.5f, decimals = 1, unit = "dB", signed = true,
        )
        Slider(value = gains[band], onValueChange = { set(band, it) }, valueRange = -EQ_MAX_DB..EQ_MAX_DB)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onChange(clip.copy(eq = emptyList())) }) { Text("Reset") }
        TextButton(onClick = onApplyAll) { Text("Apply to all") }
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
    NumberField("Across", clip.x * 100, -100f..200f, { onChange(clip.copy(x = it / 100)) }, unit = "%", signed = true)
    NumberField("Down", clip.y * 100, -100f..200f, { onChange(clip.copy(y = it / 100)) }, unit = "%", signed = true)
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
    TextFaceFields(clip.face) { onChange(clip.copy(face = it)) }
    SizeField(clip, onChange)
    NumberField(
        "Rotation", (((clip.rotation % 360) + 360) % 360).roundToInt() % 360f, 0f..359f,
        { onChange(clip.copy(rotation = it)) }, unit = "°", wraps = true,
    )
    Text("Drag it on the picture to move it; pinch or use its handles to resize and turn it.", style = MaterialTheme.typography.bodySmall)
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
