package com.avesdrop.suite.feature.workspace

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.R as CoreR

/** The editors are always dark, so the picture stands out. */
internal val EditorColors = darkColorScheme(
    primary = Color(0xFF7C9CFF),
    onPrimary = Color(0xFF0B1020),
    primaryContainer = Color(0xFF2A3A6B),
    secondaryContainer = Color(0xFF23403A),
    background = Color(0xFF121212),
    surface = Color(0xFF121212),
    surfaceVariant = Color(0xFF2A2A2A),
    surfaceContainerHigh = Color(0xFF2A2A2A),
)

/** One button of the bar at the bottom: an icon over its name. */
internal class Tool(
    val label: String,
    @DrawableRes val icon: Int,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
internal fun ToolBar(tools: List<Tool>, onBack: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            Box(
                Modifier.padding(start = 8.dp).width(36.dp).height(48.dp).clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant).clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(CoreR.drawable.ic_s_back), contentDescription = "Back")
            }
        }
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
            tools.forEach { tool ->
                Column(
                    Modifier
                        .width(72.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = tool.enabled, onClick = tool.onClick)
                        .alpha(if (tool.enabled) 1f else 0.35f)
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val color = if (tool.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    Icon(painterResource(tool.icon), contentDescription = null, tint = color)
                    Text(tool.label, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** Close and help on the left; export size and Export on the right. */
@Composable
internal fun EditorTopBar(
    resolution: Int?,
    exportEnabled: Boolean,
    onClose: () -> Unit,
    onHelp: () -> Unit,
    onResolution: (Int) -> Unit,
    onExport: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) { Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Close") }
        IconButton(onClick = onHelp) { Icon(painterResource(R.drawable.ic_ws_help), contentDescription = "Help") }
        Spacer(Modifier.weight(1f))
        if (resolution != null) {
            var open by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { open = true }) { Text("${resolution}p  ▾") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    RESOLUTIONS.forEach { option ->
                        DropdownMenuItem(
                            text = { Text("${option}p") },
                            onClick = {
                                open = false
                                onResolution(option)
                            },
                        )
                    }
                }
            }
        }
        Button(onClick = onExport, enabled = exportEnabled, shape = RoundedCornerShape(10.dp)) { Text("Export") }
        Spacer(Modifier.width(8.dp))
    }
}

/** The time, play, undo, redo and full screen. */
@Composable
internal fun TransportBar(
    timeMs: Long,
    totalMs: Long,
    playing: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    fullscreen: Boolean,
    onPlay: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onFullscreen: () -> Unit,
) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Text(
            "${timelineClock(timeMs)} / ${timelineClock(totalMs)}",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 10.dp),
        )
        IconButton(onClick = onPlay, enabled = totalMs > 0, modifier = Modifier.align(Alignment.Center)) {
            Icon(
                painterResource(if (playing) CoreR.drawable.ic_s_pause else CoreR.drawable.ic_s_play),
                contentDescription = if (playing) "Pause" else "Play",
            )
        }
        Row(Modifier.align(Alignment.CenterEnd)) {
            IconButton(onClick = onUndo, enabled = canUndo) { Icon(painterResource(R.drawable.ic_ws_undo), contentDescription = "Undo") }
            IconButton(onClick = onRedo, enabled = canRedo) { Icon(painterResource(R.drawable.ic_ws_redo), contentDescription = "Redo") }
            IconButton(onClick = onFullscreen) {
                Icon(
                    painterResource(if (fullscreen) R.drawable.ic_ws_fullscreen_exit else R.drawable.ic_ws_fullscreen),
                    contentDescription = "Full screen",
                )
            }
        }
    }
}
