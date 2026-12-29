package com.avesdrop.suite.feature.gallery

import android.media.ExifInterface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Searchable camera text (make, model, lens, software, ISO, aperture, focal length) per image, read from the files'
 * EXIF in the background once something is typed in the search field and kept until the app process ends.
 */
internal object MetaIndex {
    private val text = ConcurrentHashMap<String, String>()

    private fun keyOf(item: MediaItem) = "${item.id}:${item.size}:${item.dateMs}"

    fun get(item: MediaItem): String? = text[keyOf(item)]

    /** Reads every image that isn't indexed yet. [onProgress] gets the number of images handled so far. */
    suspend fun index(items: List<MediaItem>, onProgress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        var handled = 0
        for (item in items) {
            ensureActive()
            val key = keyOf(item)
            if (!text.containsKey(key)) text[key] = readMetadata(item.path)
            handled++
            if (handled % 40 == 0) onProgress(handled)
        }
        onProgress(handled)
    }

    private fun readMetadata(path: String): String = runCatching {
        val exif = ExifInterface(path)
        val parts = ArrayList<String>()
        for (tag in listOf("Make", "Model", "LensMake", "LensModel", "Software")) {
            exif.getAttribute(tag)?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        }
        exif.getAttribute("PhotographicSensitivity")?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "iso $it" }
        exif.getAttributeDouble("FNumber", 0.0).takeIf { it > 0 }?.let { parts += "f/" + String.format(Locale.ROOT, "%.1f", it) }
        exif.getAttributeDouble("FocalLength", 0.0).takeIf { it > 0 }?.let { parts += String.format(Locale.ROOT, "%.0f", it) + "mm" }
        parts.joinToString(" ").lowercase()
    }.getOrDefault("")
}

/** Year, ISO date and month names (device language and English), so "2025", "march" and "2025-03" all find a photo. */
private fun dateText(ms: Long): String {
    val day = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
    val locales = listOf(Locale.getDefault(), Locale.ENGLISH).distinct()
    return buildString {
        append(day.year).append(' ').append(day.toString())
        for (locale in locales) {
            append(' ').append(day.month.getDisplayName(TextStyle.FULL, locale))
            append(' ').append(day.month.getDisplayName(TextStyle.SHORT, locale))
        }
    }.lowercase()
}

/** What the search field leaves over, and how far the reading of camera info has come. */
internal class PhotoSearch(val active: Boolean, val results: List<MediaItem>, val indexed: Int)

/**
 * Every word typed must match somewhere in the file name, the date, or the camera info. Camera info is read in the
 * background once something is typed, and the results fill up as it arrives.
 */
@Composable
internal fun rememberPhotoSearch(all: List<MediaItem>, query: String): PhotoSearch {
    val terms = remember(query) { query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() } }
    val active = terms.isNotEmpty()
    val base = remember(all) { lazy { all.map { it to (it.name + " " + dateText(it.dateMs)).lowercase() } } }

    var indexed by remember { mutableIntStateOf(0) }
    LaunchedEffect(all, active) {
        if (active) MetaIndex.index(all) { indexed = it }
    }

    val results = remember(terms, base, indexed) {
        if (!active) {
            emptyList()
        } else {
            base.value.filter { (item, text) ->
                val meta = MetaIndex.get(item).orEmpty()
                terms.all { term -> term in text || term in meta }
            }.map { it.first }
        }
    }
    return PhotoSearch(active, results, indexed)
}
