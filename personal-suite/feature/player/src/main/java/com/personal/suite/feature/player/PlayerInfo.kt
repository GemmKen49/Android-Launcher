@file:OptIn(UnstableApi::class)

package com.personal.suite.feature.player

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.personal.suite.core.media.DetailRow
import com.personal.suite.core.media.DetailSection
import com.personal.suite.core.media.MediaDetails
import com.personal.suite.core.media.MediaDetailsContent
import com.personal.suite.core.media.loadDetails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** What is playing right now. [file] is set for a real file (details and SHA-256 need one). */
internal data class PlayRequest(val uri: Uri, val name: String, val file: File?)

// ---------------------------------------------------------------------------------------------------------------
// Info
// ---------------------------------------------------------------------------------------------------------------

@Composable
internal fun PlayerInfoDialog(request: PlayRequest, tracks: Tracks, onClose: () -> Unit) {
    val context = LocalContext.current
    val details by produceState<MediaDetails?>(null, request.uri) {
        value = withContext(Dispatchers.IO) { buildInfo(context, request, tracks) }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.systemBars)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = request.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onClose) { Text("Close") }
                }
                HorizontalDivider()
                val loaded = details
                if (loaded == null) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Loading…") }
                } else {
                    MediaDetailsContent(loaded, Modifier.weight(1f), hashFile = request.file)
                }
            }
        }
    }
}

/** Blocking: call off the main thread. Container info, the tracks ExoPlayer chose, and the file's own details. */
private fun buildInfo(context: Context, request: PlayRequest, tracks: Tracks): MediaDetails {
    val sections = ArrayList<DetailSection>()
    retrieverRows(context, request).takeIf { it.isNotEmpty() }?.let { sections += DetailSection("Media", it) }
    describeTracks(tracks).takeIf { it.isNotEmpty() }?.let { sections += DetailSection("Tracks", it) }
    request.file?.let { sections += loadDetails(context, it).sections }
    return MediaDetails(sections, null, emptyList())
}

private fun retrieverRows(context: Context, request: PlayRequest): List<DetailRow> {
    val retriever = MediaMetadataRetriever()
    return try {
        val file = request.file
        if (file != null) retriever.setDataSource(file.path) else retriever.setDataSource(context, request.uri)
        fun meta(key: Int): String? = retriever.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }

        val rows = ArrayList<DetailRow>()
        fun add(label: String, value: String?) {
            if (value != null) rows += DetailRow(label, value)
        }
        add("Title", meta(MediaMetadataRetriever.METADATA_KEY_TITLE))
        add("Artist", meta(MediaMetadataRetriever.METADATA_KEY_ARTIST))
        add("Album", meta(MediaMetadataRetriever.METADATA_KEY_ALBUM))
        add("Duration", meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let(::durationText))

        val width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
        val height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
        val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (width != null && height != null) {
            val turned = rotation == 90 || rotation == 270
            add("Resolution", if (turned) "$height × $width" else "$width × $height")
        }
        add("Frame rate", meta(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()?.let { "${trimmed(it)} fps" })
        add("Bitrate", meta(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.let(::bitrateText))
        add("Type", meta(MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
        add("Date", meta(MediaMetadataRetriever.METADATA_KEY_DATE))
        add("Location", meta(MediaMetadataRetriever.METADATA_KEY_LOCATION))
        rows
    } catch (e: Exception) {
        emptyList()
    } finally {
        retriever.release()
    }
}

private fun describeTracks(tracks: Tracks): List<DetailRow> {
    val rows = ArrayList<DetailRow>()
    var video = 0
    var audio = 0
    var text = 0
    for (group in tracks.groups) {
        for (index in 0 until group.length) {
            val format = group.getTrackFormat(index)
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    video++
                    rows += DetailRow(
                        "Video $video",
                        listOfNotNull(
                            codecText(format),
                            if (format.width > 0 && format.height > 0) "${format.width} × ${format.height}" else null,
                            if (format.frameRate > 0f) "${trimmed(format.frameRate)} fps" else null,
                            if (format.bitrate > 0) bitrateText(format.bitrate) else null,
                        ).joinToString(" · "),
                    )
                }
                C.TRACK_TYPE_AUDIO -> {
                    audio++
                    rows += DetailRow(
                        "Audio $audio",
                        listOfNotNull(
                            codecText(format),
                            format.language?.takeIf { it != "und" },
                            if (format.channelCount > 0) "${format.channelCount} ch" else null,
                            if (format.sampleRate > 0) "${format.sampleRate} Hz" else null,
                            if (format.bitrate > 0) bitrateText(format.bitrate) else null,
                        ).joinToString(" · "),
                    )
                }
                C.TRACK_TYPE_TEXT -> {
                    text++
                    rows += DetailRow("Subtitles $text", listOfNotNull(format.language, format.sampleMimeType).joinToString(" · "))
                }
            }
        }
    }
    return rows.filter { it.value.isNotBlank() }
}

private fun codecText(format: Format): String? {
    val mime = format.sampleMimeType?.substringAfter('/')
    val codecs = format.codecs
    return when {
        mime != null && codecs != null -> "$mime ($codecs)"
        else -> mime ?: codecs
    }
}

private fun trimmed(value: Float): String {
    val text = String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
    return text.ifEmpty { "0" }
}

private fun bitrateText(bitsPerSecond: Int): String =
    if (bitsPerSecond >= 1_000_000) "${trimmed(bitsPerSecond / 1_000_000f)} Mbps" else "${bitsPerSecond / 1000} kbps"

internal fun durationText(ms: Long): String {
    val total = ms / 1000
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }
}
