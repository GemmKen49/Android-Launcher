package com.avesdrop.suite.feature.music

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** A song's cover picture and the average color of it. */
internal class Artwork(val image: ImageBitmap, val color: Color)

private val artCache = LruCache<String, Artwork>(120)
private val withoutArt = ConcurrentHashMap<String, Boolean>() // songs with no picture, so they are not asked again

// Songs changed in the app: MediaStore may still hold the old thumbnail, so the file itself is asked.
private val changedHere = ConcurrentHashMap<String, Boolean>()

internal fun forgetArtwork(path: String) {
    changedHere[path] = true
    artCache.snapshot().keys.filter { it.substringBeforeLast('#') == path }.forEach { artCache.remove(it) }
    withoutArt.keys.removeAll { it.substringBeforeLast('#') == path }
}

private fun decodeSampled(bytes: ByteArray, size: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

/** MediaStore's thumbnail first, then the picture embedded in the file. Blocking. */
private fun readArtwork(context: Context, path: String, uri: Uri?, size: Int): Bitmap? {
    if (uri != null && changedHere[path] != true) {
        try {
            return context.contentResolver.loadThumbnail(uri, Size(size, size), null)
        } catch (e: Exception) {
            // no thumbnail: try the file itself
        }
    }
    return try {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            retriever.embeddedPicture?.let { decodeSampled(it, size) }
        } finally {
            retriever.release()
        }
    } catch (e: Exception) {
        null
    }
}

private fun averageColor(bitmap: Bitmap): Color {
    val soft = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
    if (soft == null) return Color(0xFF3A3F8F)
    val one = Bitmap.createScaledBitmap(soft, 1, 1, true)
    return Color(one.getPixel(0, 0))
}

/** The MediaStore address of the song at [path], needed to ask for its thumbnail. Blocking. */
private fun lookupSongUri(context: Context, path: String): Uri? =
    runCatching {
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID),
            MediaStore.Audio.Media.DATA + "=?",
            arrayOf(path),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0)) else null
        }
    }.getOrNull()

/** The cover of the song at [path] (null while loading, and for songs without one). */
@Composable
internal fun rememberArtwork(path: String?, uri: Uri?, size: Int): Artwork? {
    val context = LocalContext.current
    val key = path?.let { "$it#$size" }
    val state = produceState<Artwork?>(key?.let { artCache.get(it) }, key, libraryVersion.intValue) {
        // The state lives on when the song changes, so the previous song's picture must be cleared first.
        value = key?.let { artCache.get(it) }
        if (key != null && path != null && value == null && withoutArt[key] != true) {
            val loaded = withContext(Dispatchers.IO) {
                readArtwork(context, path, uri ?: lookupSongUri(context, path), size)?.let { Artwork(it.asImageBitmap(), averageColor(it)) }
            }
            if (loaded != null) {
                artCache.put(key, loaded)
                value = loaded
            } else {
                withoutArt[key] = true
            }
        }
    }
    return state.value
}

/** A rounded square with the song's cover, or a music note when the song has none. */
@Composable
internal fun ArtThumb(path: String, uri: Uri?, size: Dp, modifier: Modifier = Modifier) {
    val art = rememberArtwork(path, uri, 256)
    Box(
        modifier.size(size).clip(RoundedCornerShape(12.dp)).background(Color(0xFF1B1B22)),
        contentAlignment = Alignment.Center,
    ) {
        if (art != null) {
            Image(art.image, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(painterResource(R.drawable.ic_nav_songs), contentDescription = null, modifier = Modifier.size(size * 0.5f), tint = Color(0xFFB8B8C8))
        }
    }
}
