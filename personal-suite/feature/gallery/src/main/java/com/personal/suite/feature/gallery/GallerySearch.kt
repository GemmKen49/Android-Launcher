package com.personal.suite.feature.gallery

import android.media.ExifInterface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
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
 * EXIF in the background the first time the Search page opens and kept until the app process ends.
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

/**
 * Gallery search: every word you type must match somewhere in the file name, the date, or the camera info.
 * Results use the same day-grouped grid as Photos.
 */
@Composable
internal fun GallerySearchPage(
    all: List<MediaItem>,
    columns: Int,
    onOpen: (List<MediaItem>, Int) -> Unit,
    selection: Set<String> = emptySet(),
    onSelect: (MediaItem) -> Unit = {},
    onSelectDay: (List<MediaItem>) -> Unit = {},
    onResults: (List<MediaItem>) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val base = remember(all) { all.map { it to (it.name + " " + dateText(it.dateMs)).lowercase() } }

    // Camera info arrives in the background; the results refresh as it does.
    var indexed by remember { mutableIntStateOf(0) }
    LaunchedEffect(all) {
        indexed = 0
        MetaIndex.index(all) { indexed = it }
    }

    val terms = remember(query) { query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() } }
    val results = remember(terms, base, indexed) {
        if (terms.isEmpty()) {
            emptyList()
        } else {
            base.filter { (item, text) ->
                val meta = MetaIndex.get(item).orEmpty()
                terms.all { term -> term in text || term in meta }
            }.map { it.first }
        }
    }

    LaunchedEffect(results) { onResults(results) }

    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("Search name, date or camera") },
            trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }) { Text("✕") } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        )
        if (indexed < all.size) {
            Text(
                text = "Reading camera info… $indexed / ${all.size}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                terms.isEmpty() -> Text(
                    "Type a file name, a date (2025, March) or a camera or lens",
                    Modifier.align(Alignment.Center).padding(24.dp),
                )
                results.isEmpty() -> Text("No matches", Modifier.align(Alignment.Center))
                else -> PhotosGrid(
                    items = results,
                    columns = columns,
                    dynamic = false,
                    onOpen = { onOpen(results, it) },
                    modifier = Modifier.fillMaxSize(),
                    selection = selection,
                    onSelect = onSelect,
                    onSelectDay = onSelectDay,
                )
            }
        }
    }
}
