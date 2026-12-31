package com.avesdrop.suite.feature.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.avesdrop.suite.core.R as CoreR

/** The minimized video: it waits, paused, until it is tapped or closed. */
@Composable
internal fun MiniVideoBar(page: PlayingPage, onExpand: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val video by produceState<VideoItem?>(null, page.cur) {
        value = withContext(Dispatchers.IO) { loadVideos(context).firstOrNull { it.path == page.cur } }
    }
    Surface(tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onExpand).padding(end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = onClose) {
                Icon(painterResource(CoreR.drawable.ic_s_close), contentDescription = "Close video")
            }
            val thumb = Modifier.width(80.dp).height(45.dp)
            val found = video
            if (found != null) VideoThumb(found, thumb) else Box(thumb.background(Color.DarkGray))
            Column(Modifier.weight(1f)) {
                Text(
                    File(page.cur).nameWithoutExtension,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "Paused at " + durationText(page.pos),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
