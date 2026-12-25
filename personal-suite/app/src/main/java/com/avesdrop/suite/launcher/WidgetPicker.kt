package com.avesdrop.suite.launcher

import com.avesdrop.suite.core.apps.appIconShape
import com.avesdrop.suite.core.apps.shapedBitmap
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min

private data class WidgetEntry(val info: AppWidgetProviderInfo, val label: String)

private class WidgetGroup(val packageName: String, val app: String, val widgets: List<WidgetEntry>)

/** A [Drawable] drawn into a bitmap of exactly [width] x [height], scaled to fit and centered. */
private fun Drawable.renderFitted(width: Int, height: Int): ImageBitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val naturalWidth = intrinsicWidth.takeIf { it > 0 } ?: width
    val naturalHeight = intrinsicHeight.takeIf { it > 0 } ?: height
    val scale = min(width.toFloat() / naturalWidth, height.toFloat() / naturalHeight)
    val drawWidth = (naturalWidth * scale).toInt().coerceAtLeast(1)
    val drawHeight = (naturalHeight * scale).toInt().coerceAtLeast(1)
    val left = (width - drawWidth) / 2
    val top = (height - drawHeight) / 2
    setBounds(left, top, left + drawWidth, top + drawHeight)
    draw(canvas)
    return bitmap.asImageBitmap()
}

/**
 * Every home-screen widget on the device, grouped by the app that provides it: groups in alphabetical order, each
 * collapsed at first, with the app's icon, and its widgets in a horizontal strip with small fixed-size previews.
 */
@Composable
internal fun WidgetPickerDialog(
    onPick: (AppWidgetProviderInfo) -> Unit,
    onPickRainRoute: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val groups = remember {
        val pm = context.packageManager
        AppWidgetManager.getInstance(context).installedProviders
            .filter { (it.widgetCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0 }
            .groupBy { it.provider.packageName }
            .map { (packageName, providers) ->
                WidgetGroup(
                    packageName = packageName,
                    app = appLabel(pm, packageName),
                    widgets = providers
                        .map { WidgetEntry(it, it.loadLabel(pm).toString()) }
                        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label }),
                )
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.app })
    }
    var expanded by remember { mutableStateOf(setOf<String>()) } // every group starts closed

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add widget") },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp)) {
                // The launcher's own widgets, drawn in the launcher itself rather than hosted from another app.
                item(key = "builtin") {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onPickRainRoute).padding(vertical = 10.dp)) {
                        Text("RainRoute weather", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Built in. Shows RainRoute's forecast with graphs; needs the RainRoute app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(groups, key = { it.packageName }) { group ->
                    val open = group.packageName in expanded
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { expanded = if (open) expanded - group.packageName else expanded + group.packageName }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AppIcon(group.packageName)
                            Column(Modifier.weight(1f)) {
                                Text(group.app, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (group.widgets.size == 1) "1 widget" else "${group.widgets.size} widgets",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(if (open) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                        }
                        if (open) {
                            LazyRow(
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(group.widgets, key = { it.info.provider.flattenToString() }) { entry ->
                                    WidgetCard(entry) { onPick(entry.info) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AppIcon(packageName: String) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching { shapedBitmap(context.packageManager.getApplicationIcon(packageName), 96) }.getOrNull()
        }
    }
    Box(Modifier.size(36.dp)) {
        icon?.let { Image(it, contentDescription = null, modifier = Modifier.size(36.dp).clip(appIconShape())) }
    }
}

/** One widget: a preview in a fixed box (whatever size the widget itself has) and its name. */
@Composable
private fun WidgetCard(entry: WidgetEntry, onClick: () -> Unit) {
    val context = LocalContext.current
    val preview by produceState<ImageBitmap?>(null, entry.info.provider) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val drawable = entry.info.loadPreviewImage(context, 0) ?: entry.info.loadIcon(context, 0)
                drawable?.renderFitted(360, 240)
            }.getOrNull()
        }
    }
    Column(
        Modifier
            .width(132.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(width = 124.dp, height = 84.dp) // the same for every widget
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            preview?.let {
                Image(it, contentDescription = null, modifier = Modifier.size(width = 124.dp, height = 84.dp), contentScale = ContentScale.Fit)
            }
        }
        Text(
            entry.label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private fun appLabel(pm: PackageManager, packageName: String): String =
    try {
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        packageName
    }
