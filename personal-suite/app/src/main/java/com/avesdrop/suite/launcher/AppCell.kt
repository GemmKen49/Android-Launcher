package com.avesdrop.suite.launcher

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.apps.AppIcon
import com.avesdrop.suite.core.apps.LauncherItem
import com.avesdrop.suite.core.apps.launchItem
import com.avesdrop.suite.core.prefs.LocalAppearance

data class CellAction(val label: String, val onClick: () -> Unit)

enum class CellStyle {
    /** Icon only, used in the home dock. */
    Dock,

    /** Translucent rounded card with icon and label, used in the drawer. */
    Card,
}

/** Card background, following the user's opacity setting. */
@Composable
internal fun cardColor(): Color = Color(0xFF202020).copy(alpha = LocalAppearance.current.cardOpacity)

/** Tap launches (then calls [onLaunched]), long-press shows [actions]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppCell(
    item: LauncherItem,
    style: CellStyle,
    actions: List<CellAction>,
    modifier: Modifier = Modifier,
    onLaunched: () -> Unit = {},
) {
    val context = LocalContext.current
    val appearance = LocalAppearance.current
    var menuOpen by remember { mutableStateOf(false) }
    val click = Modifier.combinedClickable(
        onClick = {
            context.launchItem(item)
            onLaunched()
        },
        onLongClick = { menuOpen = true },
    )

    Box(modifier) {
        when (style) {
            CellStyle.Dock -> Box(click.padding(6.dp)) {
                AppIcon(item, size = appearance.dockIconSize.dp)
            }
            CellStyle.Card -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(appearance.cardCornerRadius.dp))
                    .background(cardColor())
                    .then(click)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(item, size = appearance.drawerIconSize.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    text = item.label,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        ActionMenu(
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            actions = actions,
            header = (item as? LauncherItem.Installed)?.component?.packageName,
        )
    }
}

@Composable
fun ActionMenu(expanded: Boolean, onDismiss: () -> Unit, actions: List<CellAction>, header: String? = null) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (header != null) {
            Text(
                text = header,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        actions.forEach { action ->
            DropdownMenuItem(
                text = { Text(action.label) },
                onClick = {
                    onDismiss()
                    action.onClick()
                },
            )
        }
    }
}
