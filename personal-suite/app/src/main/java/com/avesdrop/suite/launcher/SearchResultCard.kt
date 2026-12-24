package com.avesdrop.suite.launcher

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.avesdrop.suite.core.prefs.LocalAppearance
import com.avesdrop.suite.core.apps.LauncherItem
import com.avesdrop.suite.core.search.SearchResult

/** One row in the search results. Tap runs the result's own navigation, long-press shows [actions] if any. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SearchResultCard(
    result: SearchResult,
    actions: List<CellAction>,
    onOpened: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appearance = LocalAppearance.current
    var menuOpen by remember { mutableStateOf(false) }

    Box(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(appearance.cardCornerRadius.dp))
                .background(cardColor())
                .combinedClickable(
                    onClick = {
                        result.open(context)
                        onOpened()
                    },
                    onLongClick = { if (actions.isNotEmpty()) menuOpen = true },
                )
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            result.item?.let {
                AppIcon(it, size = appearance.drawerIconSize.dp)
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = result.title,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                result.subtitle?.let {
                    Text(
                        text = it,
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = result.typeLabel,
                color = Color.White.copy(alpha = 0.6f),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
        ActionMenu(
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            actions = actions,
            header = (result.item as? LauncherItem.Installed)?.component?.packageName,
        )
    }
}
