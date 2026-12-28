package com.avesdrop.suite.feature.gallery

import com.avesdrop.suite.core.media.Animation
import com.avesdrop.suite.core.media.animationKind
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import java.io.File
import com.avesdrop.suite.core.R as CoreR

/** Files larger than this are shown as a still picture rather than read into memory. */
private const val MAX_ANIMATION_BYTES = 64L * 1024 * 1024

/** Where one animation is in its playing. */
internal class AnimationPlayer(val animation: Animation) {
    var timeMs by mutableLongStateOf(0L)
    var playing by mutableStateOf(true)
}

private fun still(data: ByteArray): Pair<IntArray, Int>? {
    val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return (pixels to bitmap.width).also { bitmap.recycle() }
}

/** The player for [item], or null while loading and for still pictures. */
@Composable
internal fun rememberAnimationPlayer(item: MediaItem): AnimationPlayer? {
    val player by produceState<AnimationPlayer?>(null, item.path, item.size) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val file = File(item.path)
                if (file.length() > MAX_ANIMATION_BYTES || animationKind(file) == null) {
                    null
                } else {
                    Animation.read(file.readBytes(), ::still)?.let { AnimationPlayer(it) }
                }
            }.getOrNull()
        }
    }
    return player
}

/** The picture [player] is at, moving it along while [active]. */
@Composable
internal fun animationFrame(player: AnimationPlayer, active: Boolean): ImageBitmap? {
    LaunchedEffect(player, active, player.playing) {
        if (!active || !player.playing) return@LaunchedEffect
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            player.timeMs = (player.timeMs + now - last) % player.animation.durationMs
            last = now
        }
    }
    val frame by produceState<ImageBitmap?>(null, player) {
        val animation = player.animation
        // One collector, so frames are only ever put together by one thread at a time.
        snapshotFlow { animation.frameAt(player.timeMs) }.conflate().collect { index ->
            value = withContext(Dispatchers.Default) {
                Bitmap.createBitmap(animation.picture(index), animation.width, animation.height, Bitmap.Config.ARGB_8888)
                    .asImageBitmap()
            }
        }
    }
    return frame
}

/** Play or pause, how far along it is (drag to go elsewhere), and what kind of animation this is. */
@Composable
internal fun AnimationBar(player: AnimationPlayer, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(onClick = { player.playing = !player.playing }) {
            Icon(
                painterResource(if (player.playing) CoreR.drawable.ic_s_pause else CoreR.drawable.ic_s_play),
                contentDescription = if (player.playing) "Pause" else "Play",
                tint = Color.White,
            )
        }
        Slider(
            value = player.timeMs.toFloat() / player.animation.durationMs,
            onValueChange = {
                player.timeMs = (it * player.animation.durationMs).toLong().coerceIn(0L, player.animation.durationMs - 1)
            },
            modifier = Modifier.weight(1f),
        )
        AnimationLabel(player.animation.kind)
    }
}

@Composable
internal fun AnimationLabel(kind: String, modifier: Modifier = Modifier) {
    Text(
        kind,
        modifier.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
    )
}
