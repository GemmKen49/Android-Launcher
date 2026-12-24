package com.personal.suite.feature.player

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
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
import androidx.compose.ui.platform.LocalContext
import com.personal.suite.core.media.naturalCompare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One video from MediaStore. */
internal data class VideoItem(
    val id: Long,
    val path: String,
    val name: String,
    val folderId: String,
    val folderName: String,
    val durationMs: Long,
    val size: Long,
) {
    val uri get() = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
}

/** A folder holding videos, with its videos in natural name order. */
internal class VideoFolder(val id: String, val name: String, val videos: List<VideoItem>)

/** Every video on the device. Blocking: call off the main thread. */
internal fun loadVideos(context: Context): List<VideoItem> {
    val projection = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.DATA,
        MediaStore.Video.Media.BUCKET_ID,
        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.SIZE,
    )
    val result = ArrayList<VideoItem>()
    context.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, null, null, null)?.use { cursor ->
        while (cursor.moveToNext()) {
            val path = cursor.getString(2) ?: continue
            if (path.contains("/Movies/Shows/")) continue // the films have their own tab
            result.add(
                VideoItem(
                    id = cursor.getLong(0),
                    path = path,
                    name = cursor.getString(1) ?: path.substringAfterLast('/'),
                    folderId = cursor.getString(3) ?: path.substringBeforeLast('/'),
                    folderName = cursor.getString(4) ?: path.substringBeforeLast('/').substringAfterLast('/'),
                    durationMs = cursor.getLong(5),
                    size = cursor.getLong(6),
                ),
            )
        }
    }
    return result
}

internal fun groupByFolder(videos: List<VideoItem>): List<VideoFolder> =
    videos.groupBy { it.folderId }
        .map { (id, list) -> VideoFolder(id, list.first().folderName, list.sortedWith { a, b -> naturalCompare(a.name, b.name) }) }
        .sortedWith { a, b -> naturalCompare(a.name, b.name) }

private val videoThumbs = LruCache<Long, ImageBitmap>(300)

/** A video's thumbnail from MediaStore, loaded off the main thread and cached. */
@Composable
internal fun VideoThumb(video: VideoItem, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(videoThumbs.get(video.id), video.id) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.loadThumbnail(video.uri, Size(320, 180), null).asImageBitmap() }.getOrNull()
            }?.also { videoThumbs.put(video.id, it) }
        }
    }
    Box(modifier.background(Color.DarkGray)) {
        bitmap?.let { Image(it, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
    }
}
