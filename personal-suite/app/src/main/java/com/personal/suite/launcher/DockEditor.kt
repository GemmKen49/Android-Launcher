package com.personal.suite.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.personal.suite.core.apps.AppCatalog
import com.personal.suite.core.apps.AppIcon
import com.personal.suite.core.prefs.SuitePrefs
import com.personal.suite.core.registry.AppRegistry
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private data class StoredDock(val keys: List<String>?)

private val ROW_HEIGHT = 56.dp

/**
 * Settings > Dock: the apps in the dock, in order. Drag the handle to reorder, ✕ removes, "Add app" pins another.
 * Changes are saved as they happen and show on the home screen straight away.
 */
@Composable
internal fun DockEditor() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { SuitePrefs.get(context) }
    val catalog = remember { AppCatalog.get(context) }
    val apps by catalog.items.collectAsState()
    val byKey = remember(apps) { apps.associateBy { it.key } }
    val stored by remember { prefs.pinnedKeys.map { StoredDock(it) } }.collectAsState(initial = null)

    // Only apps that still exist; the same default as the home screen until the dock is first edited.
    val order = remember { mutableStateListOf<String>() }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var picking by remember { mutableStateOf(false) }

    LaunchedEffect(stored, byKey) {
        val current = stored ?: return@LaunchedEffect
        if (draggingKey != null) return@LaunchedEffect
        val shown = (current.keys ?: AppRegistry.entries.map { "internal:${it.id}" }).filter { it in byKey }
        if (shown != order.toList()) {
            order.clear()
            order.addAll(shown)
        }
    }

    fun save() {
        val keys = order.toList()
        scope.launch { prefs.setPinned(keys) }
    }

    val rowPx = with(LocalDensity.current) { ROW_HEIGHT.toPx() }
    val rowPxState = rememberUpdatedState(rowPx)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "${order.size} of $DOCK_SLOTS apps. Drag ≡ to reorder.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        order.toList().forEach { appKey ->
            val item = byKey[appKey] ?: return@forEach
            key(appKey) {
                val dragging = draggingKey == appKey
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ROW_HEIGHT)
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer { translationY = if (dragging) dragOffset else 0f }
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (dragging) MaterialTheme.colorScheme.surfaceContainerHighest
                            else MaterialTheme.colorScheme.surfaceContainer
                        )
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(item, size = 36.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(item.label, modifier = Modifier.weight(1f), maxLines = 1)
                    Text(
                        text = "✕",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier
                            .clickable {
                                order.remove(appKey)
                                save()
                            }
                            .padding(12.dp),
                    )
                    Text(
                        text = "≡",
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier
                            .pointerInput(appKey) {
                                detectDragGestures(
                                    onDragStart = {
                                        draggingKey = appKey
                                        dragOffset = 0f
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                        val index = order.indexOf(appKey)
                                        val row = rowPxState.value
                                        if (dragOffset > row / 2 && index in 0 until order.lastIndex) {
                                            order.add(index + 1, order.removeAt(index))
                                            dragOffset -= row
                                        } else if (dragOffset < -row / 2 && index > 0) {
                                            order.add(index - 1, order.removeAt(index))
                                            dragOffset += row
                                        }
                                    },
                                    onDragEnd = {
                                        draggingKey = null
                                        dragOffset = 0f
                                        save()
                                    },
                                    onDragCancel = {
                                        draggingKey = null
                                        dragOffset = 0f
                                        save()
                                    },
                                )
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
        Button(onClick = { picking = true }, enabled = order.size < DOCK_SLOTS) { Text("Add app") }
    }

    if (picking) {
        val candidates = apps.filter { it.key !in order }
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Add to dock") },
            text = {
                LazyColumn(Modifier.height(360.dp)) {
                    items(candidates, key = { it.key }) { app ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (order.size < DOCK_SLOTS) {
                                        order.add(app.key)
                                        save()
                                    }
                                    picking = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIcon(app, size = 32.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(app.label, maxLines = 1)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        )
    }
}
