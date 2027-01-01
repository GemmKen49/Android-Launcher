package com.avesdrop.suite.feature.music

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.opened.OpenedActivity
import kotlinx.coroutines.delay
import java.io.File
import com.avesdrop.suite.core.R as CoreR

/**
 * A song sent from another app, in a temporary window with a player of its own, so that the music queues stay as
 * they were. Taking audio focus pauses whatever Music is playing.
 */
class OpenedAudioActivity : OpenedActivity() {

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        val context = LocalContext.current
        val player = remember {
            ExoPlayer.Builder(context.applicationContext)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build()
                .apply {
                    setMediaItems(files.map { MediaItem.fromUri(Uri.fromFile(it)) })
                    prepare()
                    play()
                }
        }
        DisposableEffect(player) { onDispose { player.release() } }

        var index by remember { mutableIntStateOf(0) }
        var playing by remember { mutableStateOf(true) }
        var position by remember { mutableLongStateOf(0L) }
        var duration by remember { mutableLongStateOf(0L) }
        var dragged by remember { mutableStateOf<Float?>(null) }
        var title by remember { mutableStateOf<String?>(null) }
        var artist by remember { mutableStateOf<String?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(player) {
            while (true) {
                index = player.currentMediaItemIndex
                playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
                position = player.currentPosition.coerceAtLeast(0L)
                duration = player.duration.coerceAtLeast(0L)
                title = player.mediaMetadata.title?.toString()
                artist = player.mediaMetadata.artist?.toString()
                failed = player.playerError != null
                delay(200)
            }
        }

        val file = files.getOrElse(index) { files.first() }
        val art = rememberArtwork(file.path, null, 800)
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth()) { IconAction(CoreR.drawable.ic_s_close, "Close", onClick = close) }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (art != null) {
                    Image(
                        art.image,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)),
                    )
                } else {
                    Icon(painterResource(R.drawable.ic_nav_songs), contentDescription = null, modifier = Modifier.size(120.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                title ?: file.nameWithoutExtension,
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            artist?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (failed) Text("Can't play this file", color = MaterialTheme.colorScheme.error)
            Slider(
                value = dragged ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                onValueChange = { dragged = it },
                onValueChangeFinished = {
                    dragged?.let {
                        position = (it * duration).toLong()
                        player.seekTo(position)
                    }
                    dragged = null
                },
                enabled = duration > 0,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clock(dragged?.let { (it * duration).toLong() } ?: position), style = MaterialTheme.typography.labelMedium)
                Text(clock(duration), style = MaterialTheme.typography.labelMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                if (files.size > 1) {
                    IconAction(CoreR.drawable.ic_s_prev, "Previous", enabled = index > 0) { player.seekToPreviousMediaItem() }
                }
                IconAction(if (playing) CoreR.drawable.ic_s_pause else CoreR.drawable.ic_s_play, if (playing) "Pause" else "Play") {
                    if (playing) {
                        player.pause()
                    } else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0, 0L)
                        if (player.playbackState == Player.STATE_IDLE) player.prepare()
                        player.play()
                    }
                    playing = !playing
                }
                if (files.size > 1) {
                    IconAction(CoreR.drawable.ic_s_next, "Next", enabled = index < files.lastIndex) { player.seekToNextMediaItem() }
                }
            }
        }
    }

    private fun clock(ms: Long): String {
        val seconds = ms / 1000
        val rest = (seconds % 60).toString().padStart(2, '0')
        return if (seconds >= 3600) {
            "${seconds / 3600}:${(seconds / 60 % 60).toString().padStart(2, '0')}:$rest"
        } else {
            "${seconds / 60}:$rest"
        }
    }
}
