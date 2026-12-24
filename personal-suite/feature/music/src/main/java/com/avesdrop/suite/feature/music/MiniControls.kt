package com.avesdrop.suite.feature.music

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.avesdrop.suite.core.design.findActivity
import java.io.File
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction

/**
 * A small now-playing strip for the launcher: title, artist and Prev / Play-Pause / Next, controlling the same
 * session as the Music window. It shows nothing while the queue is empty, and only stays connected to the music
 * service while the hosting window is on screen. Tapping the strip opens Music on the current song.
 */
@Composable
fun MusicMiniControls(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() as? ComponentActivity }
    var started by remember { mutableStateOf(true) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) started = true
            if (event == Lifecycle.Event.ON_STOP) started = false
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    val controller = rememberMusicController(enabled = started)
    val snapshot = rememberSnapshot(controller)
    // Keep the last song around so the strip can fade out instead of vanishing.
    val current = snapshot.items.getOrNull(snapshot.index)
    var last by remember { mutableStateOf(current) }
    if (current != null) last = current
    val item = last ?: return

    AnimatedVisibility(visible = current != null, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
    Surface(
        color = Color.Black.copy(alpha = 0.45f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                context.startActivity(
                    Intent(context, MusicActivity::class.java)
                        .putExtra(EXTRA_NOW_PLAYING, true)
                        // SINGLE_TOP so an open Music window receives the request instead of just coming forward.
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            },
    ) {
        Row(Modifier.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            ArtThumb(item.mediaId, null, 44.dp)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(
                    text = item.mediaMetadata.title?.toString() ?: File(item.mediaId).nameWithoutExtension,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                item.mediaMetadata.artist?.let {
                    Text(
                        text = it.toString(),
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconAction(CoreR.drawable.ic_s_prev, "Previous", tint = Color.White) { controller?.seekToPrevious() }
            IconAction(
                if (snapshot.playing) CoreR.drawable.ic_s_pause else CoreR.drawable.ic_s_play,
                if (snapshot.playing) "Pause" else "Play",
                tint = Color.White,
            ) { togglePlay(controller, snapshot.playing) }
            IconAction(CoreR.drawable.ic_s_next, "Next", tint = Color.White) { controller?.seekToNext() }
        }
    }
    }
}
