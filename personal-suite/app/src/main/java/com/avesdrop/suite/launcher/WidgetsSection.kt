package com.avesdrop.suite.launcher

import android.os.Bundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.avesdrop.suite.core.prefs.WidgetPlacement

/**
 * Widgets below the first home page, in the columns and sizes chosen in Settings > Launcher > Widgets.
 * Adding and removing widgets happens in Settings.
 */
@Composable
fun WidgetsSection(
    host: SuiteWidgetHost,
    placements: List<WidgetPlacement>,
    columns: Int,
    gapDp: Float,
    containerWidthDp: Float,
    onRemove: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val slots = remember(placements, columns, containerWidthDp, gapDp) {
        resolveSlots(context, placements, columns, containerWidthDp, gapDp)
    }

    // Provider app was uninstalled: drop the widget.
    LaunchedEffect(slots) {
        slots.filter { it.info == null && !it.builtin }.forEach { onRemove(it.placement.id) }
    }

    Box(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        WidgetGrid(
            slots = slots.filter { it.info != null || it.builtin },
            columns = columns,
            gap = gapDp.dp,
            containerWidth = containerWidthDp.dp,
        ) { slot, width ->
            key(slot.placement.id) {
                HostedWidget(host, slot, width)
            }
        }
    }
}

@Composable
internal fun HostedWidget(host: SuiteWidgetHost, slot: WidgetSlot, width: Dp) {
    if (slot.builtin) {
        RainRouteWidget(slot.height, Modifier.fillMaxWidth().height(slot.height))
        return
    }
    val info = slot.info ?: return
    val widthDp = width.value.toInt()
    val heightDp = slot.height.value.toInt()

    AndroidView(
        factory = { ctx -> host.createView(ctx, slot.placement.id, info) },
        update = { view ->
            view.updateAppWidgetSize(Bundle(), widthDp, heightDp, widthDp, heightDp)
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(slot.height)
            .clip(RoundedCornerShape(24.dp)),
    )
}
