package com.avesdrop.suite.feature.workspace

import com.avesdrop.suite.core.design.checkerboard
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.min
import kotlin.math.roundToInt
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.FullScreenDialog

private const val SAMPLE_SIDE = 720

/** The [crop] part of [source], mirrored and turned as it is shown, small enough to draw many times over. */
internal fun filterSample(source: Bitmap, crop: CropFractions, turns: Int = 0, mirror: Boolean = false): ImageBitmap {
    val x = (crop.left * source.width).roundToInt().coerceIn(0, source.width - 1)
    val y = (crop.top * source.height).roundToInt().coerceIn(0, source.height - 1)
    val width = ((crop.right - crop.left) * source.width).roundToInt().coerceIn(1, source.width - x)
    val height = ((crop.bottom - crop.top) * source.height).roundToInt().coerceIn(1, source.height - y)
    val scale = min(1f, SAMPLE_SIDE.toFloat() / maxOf(width, height))
    val matrix = Matrix().apply {
        postScale(if (mirror) -scale else scale, scale)
        postRotate(90f * turns)
    }
    return Bitmap.createBitmap(source, x, y, width, height, matrix, true).asImageBitmap()
}

/**
 * Every filter shown on [sample]. Tapping one puts it on top of those already chosen, and tapping it again takes it
 * off; the large picture shows the result. Nothing changes until Apply.
 */
@Composable
internal fun FilterDialog(sample: ImageBitmap?, look: Look, onApply: (Look) -> Unit, onDismiss: () -> Unit) {
    var chosen by remember { mutableStateOf(look) }
    FullScreenDialog(
        title = "Filters",
        onDismiss = onDismiss,
        actions = { TextButton(onClick = { onApply(chosen) }) { Text("Apply") } },
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                if (sample != null) {
                    Image(
                        sample,
                        contentDescription = null,
                        colorFilter = colorFilterFor(chosen),
                        modifier = Modifier.fillMaxSize().checkerboard(sample, fitted = true),
                    )
                }
            }
            val order = chosen.filters
            Text(
                if (order.isEmpty()) "No filter" else order.joinToString(" → ") { it.label },
                Modifier.padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
            )
            LazyVerticalGrid(
                columns = GridCells.Adaptive(88.dp),
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(Filter.entries, key = { it.name }) { filter ->
                    val place = order.indexOf(filter)
                    val on = if (filter == Filter.None) order.isEmpty() else place >= 0
                    // As it would look: on top of the others, or as it already is.
                    val preview = if (on || filter == Filter.None) {
                        if (filter == Filter.None) chosen.toggled(Filter.None) else chosen
                    } else {
                        chosen.toggled(filter)
                    }
                    Column(Modifier.clickable { chosen = chosen.toggled(filter) }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .border(2.dp, if (on) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(8.dp)),
                        ) {
                            if (sample != null) {
                                Image(
                                    sample,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    colorFilter = colorFilterFor(preview),
                                    modifier = Modifier.fillMaxSize().checkerboard(sample),
                                )
                            }
                        }
                        Text(
                            if (place >= 0) "${place + 1}. ${filter.label}" else filter.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
