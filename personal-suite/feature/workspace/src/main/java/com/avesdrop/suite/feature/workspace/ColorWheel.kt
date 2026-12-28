package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val RING = 0.16f // the ring's width, as a part of the radius
private const val TRIANGLE_PIXELS = 220

private val HUES = (0..6).map { Color(hueColor(it * 60f)) }

/** The triangle's corners in a square of side [side]: the hue to the right, white at the top left, black below it. */
private fun corners(side: Float): List<Offset> {
    val radius = side / 2 * (1f - RING) - side * 0.02f
    return listOf(0.0, 240.0, 120.0).map {
        val angle = Math.toRadians(it)
        Offset(side / 2 + radius * cos(angle).toFloat(), side / 2 + radius * sin(angle).toFloat())
    }
}

private fun trianglePicture(hue: Float): Bitmap {
    val side = TRIANGLE_PIXELS
    val (a, b, c) = corners(side.toFloat())
    val pixels = IntArray(side * side)
    for (y in 0 until side) {
        for (x in 0 until side) {
            val px = x + 0.5f
            val py = y + 0.5f
            val mix = mixAt(px, py, a.x, a.y, b.x, b.y, c.x, c.y)
            val nx = mix.hue * a.x + mix.white * b.x + mix.black * c.x
            val ny = mix.hue * a.y + mix.white * b.y + mix.black * c.y
            // Outside, the nearest point of the triangle is elsewhere; a pixel of give smooths the edge.
            val away = hypot(px - nx, py - ny)
            if (away < 1f) {
                val alpha = ((1f - away) * 255).roundToInt()
                pixels[y * side + x] = (alpha shl 24) or (colorOf(hue, mix) and 0xFFFFFF)
            }
        }
    }
    return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
}

@Composable
private fun TriangleWheel(hue: Float, mix: Mix, onHue: (Float) -> Unit, onMix: (Mix) -> Unit) {
    val triangle = remember(hue.roundToInt()) { trianglePicture(hue).asImageBitmap() }
    Canvas(
        Modifier.size(240.dp).pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val side = size.width.toFloat()
                // Where the finger lands decides whether it turns the ring or moves in the triangle.
                val onRing = hypot(down.position.x - side / 2, down.position.y - side / 2) > side / 2 * (1f - RING) - side * 0.01f
                fun take(at: Offset) {
                    if (onRing) {
                        val degrees = Math.toDegrees(atan2(at.y - side / 2, at.x - side / 2).toDouble()).toFloat()
                        onHue((degrees + 360f) % 360f)
                    } else {
                        val (a, b, c) = corners(side)
                        onMix(mixAt(at.x, at.y, a.x, a.y, b.x, b.y, c.x, c.y))
                    }
                }
                take(down.position)
                down.consume()
                do {
                    val event = awaitPointerEvent()
                    event.changes.firstOrNull { it.id == down.id && it.pressed }?.let { take(it.position) }
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        },
    ) {
        val side = size.width
        val width = side / 2 * RING
        drawCircle(Brush.sweepGradient(HUES), radius = side / 2 - width / 2, style = Stroke(width))
        drawImage(triangle, dstOffset = IntOffset.Zero, dstSize = IntSize(side.roundToInt(), side.roundToInt()))

        fun marker(at: Offset) {
            drawCircle(Color.Black, radius = 8.dp.toPx(), center = at, style = Stroke(3.dp.toPx()))
            drawCircle(Color.White, radius = 8.dp.toPx(), center = at, style = Stroke(1.5.dp.toPx()))
        }
        val angle = Math.toRadians(hue.toDouble())
        val middle = side / 2 - width / 2
        marker(Offset(side / 2 + middle * cos(angle).toFloat(), side / 2 + middle * sin(angle).toFloat()))
        val (a, b, c) = corners(side)
        marker(
            Offset(
                mix.hue * a.x + mix.white * b.x + mix.black * c.x,
                mix.hue * a.y + mix.white * b.y + mix.black * c.y,
            ),
        )
    }
}

/** Picks a color; what comes back is always solid. */
@Composable
internal fun ColorDialog(initial: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val start = remember { mixOf(initial) }
    var hue by remember { mutableFloatStateOf(start.first) }
    var mix by remember { mutableStateOf(start.second) }
    val color = colorOf(hue, mix)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Color") },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                TriangleWheel(hue, mix, { hue = it }, { mix = it })
                Row(
                    Modifier.padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(32.dp).clip(CircleShape).background(Color(color)).border(1.dp, Color.Gray, CircleShape))
                    Text(String.format("#%06X", color and 0xFFFFFF))
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(color) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A named swatch that opens the wheel. The see-through part of [color] is left to whoever asked. */
@Composable
internal fun ColorButton(label: String, color: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box(
            Modifier.size(32.dp).clip(CircleShape)
                .background(Color(color or 0xFF000000.toInt()))
                .border(1.dp, Color.Gray, CircleShape),
        )
    }
    if (open) {
        ColorDialog(
            initial = color,
            onPick = {
                open = false
                onPick(it)
            },
            onDismiss = { open = false },
        )
    }
}
