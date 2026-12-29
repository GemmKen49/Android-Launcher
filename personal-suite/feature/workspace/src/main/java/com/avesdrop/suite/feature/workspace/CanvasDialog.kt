package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * The size of the canvas, what is exported, in pixels. [current] is the size in use now; [onApply] gets null to go back
 * to following the aspect ratio. The video editor and the photo editor differ in [sides], [presets] and [follow].
 */
@Composable
internal fun CanvasDialog(
    current: FrameSize,
    custom: Boolean,
    onDismiss: () -> Unit,
    onApply: (FrameSize?) -> Unit,
    sides: IntRange = CANVAS_SIDES,
    presets: List<Pair<Int, Int>> = CANVAS_PRESETS,
    follow: String = "Follow the aspect ratio instead",
) {
    fun even(pixels: Int) = pixels.coerceIn(sides.first, sides.last) / 2 * 2
    var width by remember { mutableIntStateOf(current.width) }
    var height by remember { mutableIntStateOf(current.height) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Canvas") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val range = sides.first.toFloat()..sides.last.toFloat()
                NumberField("Width", width.toFloat(), range, { width = it.roundToInt() }, step = 2f, unit = "px")
                NumberField("Height", height.toFloat(), range, { height = it.roundToInt() }, step = 2f, unit = "px")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.forEach { (w, h) ->
                        FilterChip(
                            selected = width == w && height == h,
                            onClick = {
                                width = w
                                height = h
                            },
                            label = { Text("$w×$h") },
                        )
                    }
                }
                Text("This is what gets exported.", style = MaterialTheme.typography.bodySmall)
                if (custom) TextButton(onClick = { onApply(null) }) { Text(follow) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(FrameSize(even(width), even(height))) }) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
