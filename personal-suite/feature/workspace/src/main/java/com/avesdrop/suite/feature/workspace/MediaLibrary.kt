package com.avesdrop.suite.feature.workspace

import android.graphics.ImageDecoder
import com.avesdrop.suite.core.design.checkerboard
import com.avesdrop.suite.core.media.decodeSmall
import com.avesdrop.suite.core.media.mayBeSeeThrough
import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

// What the editors can pick from, read from MediaStore. All loaders block: call them off the main thread.

internal data class VideoItem(val path: String, val name: String, val durationMs: Long, val uri: Uri)

internal data class AudioItem(val path: String, val title: String, val artist: String, val durationMs: Long)

internal data class ImageItem(val path: String, val uri: Uri)

/** The File Manager's trashcan is left out. */
private const val NOT_TRASHED = "%/.SuiteTrash/%"

private fun <T> Context.query(
    collection: Uri,
    columns: Array<String>,
    order: String,
    row: (android.database.Cursor) -> T?,
): List<T> {
    val result = ArrayList<T>()
    contentResolver.query(
        collection, columns, "${MediaStore.MediaColumns.DATA} NOT LIKE ?", arrayOf(NOT_TRASHED), order,
    )?.use { cursor ->
        while (cursor.moveToNext()) row(cursor)?.let(result::add)
    }
    return result
}

internal fun loadVideos(context: Context): List<VideoItem> {
    val videos = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    return context.query(
        videos,
        arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
        ),
        "${MediaStore.Video.Media.DATE_MODIFIED} DESC",
    ) { cursor ->
        val path = cursor.getString(1)
        val duration = cursor.getLong(3)
        if (path.isNullOrEmpty() || duration <= 0) {
            null
        } else {
            VideoItem(path, cursor.getString(2) ?: File(path).name, duration, ContentUris.withAppendedId(videos, cursor.getLong(0)))
        }
    }
}

internal fun loadAudio(context: Context): List<AudioItem> =
    context.query(
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        arrayOf(
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
        ),
        "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE",
    ) { cursor ->
        val path = cursor.getString(0)
        if (path.isNullOrEmpty()) {
            null
        } else {
            val artist = cursor.getString(2)?.takeUnless { it == MediaStore.UNKNOWN_STRING } ?: "Unknown artist"
            AudioItem(path, cursor.getString(1) ?: File(path).nameWithoutExtension, artist, cursor.getLong(3))
        }
    }

internal fun loadImages(context: Context): List<ImageItem> {
    val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    return context.query(
        images,
        arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATA),
        "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
    ) { cursor ->
        cursor.getString(1)?.takeIf { it.isNotEmpty() }?.let {
            ImageItem(it, ContentUris.withAppendedId(images, cursor.getLong(0)))
        }
    }
}

private fun <T> readMetadata(path: String, read: (MediaMetadataRetriever, Long) -> T): T? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        if (duration <= 0) null else read(retriever, duration)
    } catch (e: Exception) {
        null
    } finally {
        retriever.release()
    }
}

/** A video handed over by another app, which MediaStore may not list. */
internal fun readVideo(path: String): VideoItem? =
    readMetadata(path) { _, duration -> VideoItem(path, File(path).name, duration, Uri.fromFile(File(path))) }

internal fun readAudio(path: String): AudioItem? = readMetadata(path) { retriever, duration ->
    AudioItem(
        path,
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: File(path).nameWithoutExtension,
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "Unknown artist",
        duration,
    )
}

/** "3:05" or "1:02:03". */
internal fun durationLabel(ms: Long): String {
    val total = ms.coerceAtLeast(0) / 1000
    val hours = total / 3600
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, total % 3600 / 60, total % 60)
    } else {
        String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}

private val thumbs = object : LruCache<String, ImageBitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

@Composable
private fun Thumb(uri: Uri, width: Int, height: Int, modifier: Modifier) {
    val context = LocalContext.current
    val key = uri.toString()
    val bitmap by produceState<ImageBitmap?>(thumbs.get(key), key) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = context.contentResolver
                    val exact = if (mayBeSeeThrough(resolver.getType(uri))) {
                        decodeSmall(ImageDecoder.createSource(resolver, uri), minOf(width, height))
                    } else {
                        null
                    }
                    (exact ?: resolver.loadThumbnail(uri, Size(width, height), null)).asImageBitmap()
                }.getOrNull()
            }?.also { thumbs.put(key, it) }
        }
    }
    Box(modifier.background(Color.DarkGray)) {
        bitmap?.let {
            Image(it, contentDescription = null, modifier = Modifier.matchParentSize().checkerboard(it), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun VideoThumb(video: VideoItem, modifier: Modifier = Modifier) = Thumb(video.uri, 320, 180, modifier)

@Composable
internal fun ImageThumb(image: ImageItem, modifier: Modifier = Modifier) = Thumb(image.uri, 320, 320, modifier)
