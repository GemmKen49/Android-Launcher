package com.avesdrop.suite.feature.gallery

import android.graphics.ImageDecoder
import com.avesdrop.suite.core.design.checkerboard
import com.avesdrop.suite.core.media.decodeSmall
import com.avesdrop.suite.core.media.mayBeSeeThrough
import com.avesdrop.suite.core.media.animationKind
import android.util.LruCache
import android.util.Size
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object ThumbCache {
    const val SQUARE_SIZE = 320
    const val DYNAMIC_SIZE = 480

    val cache = LruCache<Long, ImageBitmap>(400)

    /** Cache key: the plain id for the default size (the viewer reads it as its placeholder), a distinct key per other size. */
    fun key(id: Long, sizePx: Int): Long = if (sizePx == SQUARE_SIZE) id else id + sizePx * 1_000_000_000_000L

    /** Forget every cached size of [id], e.g. after the image file was rewritten. */
    fun invalidate(id: Long) {
        cache.remove(key(id, SQUARE_SIZE))
        cache.remove(key(id, DYNAMIC_SIZE))
    }
}

/** Looked up once per file; an empty text means a still picture. */
private val animationKinds = ConcurrentHashMap<String, String>()

@Composable
private fun rememberAnimationKind(item: MediaItem): String? {
    val possible = item.mime == "image/gif" || item.mime == "image/png" || item.mime == "image/webp" || item.mime == "image/apng"
    val key = "${item.path}:${item.size}"
    val kind by produceState(animationKinds[key], key) {
        value = if (!possible) {
            ""
        } else {
            animationKinds[key] ?: withContext(Dispatchers.IO) { animationKind(File(item.path)).orEmpty() }
                .also { animationKinds[key] = it }
        }
    }
    return kind?.ifEmpty { null }
}

/**
 * Thumbnail from MediaStore, loaded off the main thread and cached. It fills its box with a centered crop,
 * so a box with the photo's own ratio shows it whole and a square box shows a square crop.
 */
@Composable
internal fun Thumbnail(item: MediaItem, modifier: Modifier = Modifier, sizePx: Int = ThumbCache.SQUARE_SIZE) {
    val context = LocalContext.current
    val cacheKey = ThumbCache.key(item.id, sizePx)
    val bitmap by produceState<ImageBitmap?>(ThumbCache.cache.get(cacheKey), item.id, sizePx, item.size) {
        // item.size changes when the file was rewritten (a saved crop), which reloads the thumbnail.
        if (item.id >= 0 && ThumbCache.cache.get(cacheKey) == null) {
            value = withContext(Dispatchers.IO) {
                val exact = if (mayBeSeeThrough(item.mime)) decodeSmall(ImageDecoder.createSource(File(item.path)), sizePx) else null
                exact?.asImageBitmap() ?: runCatching {
                    context.contentResolver.loadThumbnail(item.uri, Size(sizePx, sizePx), null).asImageBitmap()
                }.getOrNull()
            }?.also { ThumbCache.cache.put(cacheKey, it) }
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().checkerboard(it),
            )
        }
        val kind = rememberAnimationKind(item)
        if (kind != null) AnimationLabel(kind, Modifier.align(Alignment.BottomStart).padding(4.dp))
    }
}
