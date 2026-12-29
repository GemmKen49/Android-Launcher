@file:OptIn(ExperimentalCoroutinesApi::class)

package com.avesdrop.suite.feature.workspace

import com.avesdrop.suite.core.design.checkerboard
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.webkit.MimeTypeMap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.File

private const val FRAME_SIDE = 160

private val frames = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

/** Two at a time, so scrolling the timeline doesn't start a decoder for every picture at once. */
private val decoding = Dispatchers.IO.limitedParallelism(2)

private fun isImagePath(path: String): Boolean =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase())?.startsWith("image/") == true

/**
 * A picture of [path], upright, its longer side about [side] pixels. [exact] gives the very frame at [timeMs] of a
 * video rather than the nearest one that is quick to reach. Blocking.
 */
internal fun decodeFrame(path: String, timeMs: Long, side: Int = FRAME_SIDE * 2, exact: Boolean = false): Bitmap? = runCatching {
    if (isImagePath(path)) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (longest > side) {
                decoder.setTargetSize(
                    (info.size.width * side / longest).coerceAtLeast(1),
                    (info.size.height * side / longest).coerceAtLeast(1),
                )
            }
        }
    } else {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            retriever.getScaledFrameAtTime(timeMs * 1000, option, side, side)
        } finally {
            retriever.release()
        }
    }
}.getOrNull()

/** The picture of [path] at [timeMs] (a photo ignores the time), filling its box or [whole] in it; gray until it is ready. */
@Composable
internal fun Frame(path: String, timeMs: Long, modifier: Modifier = Modifier, whole: Boolean = false) {
    // Rounded so that neighbouring places on the timeline share one decoded picture.
    val at = timeMs / 500 * 500
    val key = "$path@$at"
    val bitmap by produceState(frames.get(key), key) {
        value = frames.get(key) ?: withContext(decoding) { decodeFrame(path, at)?.asImageBitmap() }?.also { frames.put(key, it) }
    }
    Box(modifier.background(Color.DarkGray)) {
        bitmap?.let {
            Image(
                it,
                contentDescription = null,
                modifier = Modifier.matchParentSize().checkerboard(it, fitted = whole),
                contentScale = if (whole) ContentScale.Fit else ContentScale.Crop,
            )
        }
    }
}
