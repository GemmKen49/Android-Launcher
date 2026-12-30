package com.avesdrop.suite.feature.music

import com.avesdrop.suite.core.storage.RecentOpened
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import com.avesdrop.suite.core.media.AddToPlaylistDialog
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.naturalCompare
import java.io.File
import java.util.Locale
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.media.PropertiesScreen
import com.avesdrop.suite.core.design.rememberKeptListState
import com.avesdrop.suite.core.design.EmptyMessage

/** One song from MediaStore. */
internal data class Song(
    val id: Long,
    val path: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val size: Long,
    val albumArtist: String = "",
    val albumFolder: String = "", // the folder directly under Music; empty for a song lying in Music itself
) {
    val uri: Uri get() = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
}

/** Every song under the Music folder. Blocking: call off the main thread. */
internal fun loadSongs(context: Context): List<Song> {
    val projection = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.ALBUM,
        MediaStore.Audio.Media.DURATION,
        MediaStore.Audio.Media.DATA,
        MediaStore.Audio.Media.SIZE,
    )
    @Suppress("DEPRECATION")
    val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).path
    val result = ArrayList<Song>()
    context.contentResolver.query(
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        projection,
        MediaStore.Audio.Media.IS_MUSIC + " != 0",
        null,
        null,
    )?.use { cursor ->
        while (cursor.moveToNext()) {
            val path = cursor.getString(5) ?: continue
            val folder = folderAlbum(path, root) ?: continue
            fun clean(value: String?) = value?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
            result.add(
                Song(
                    id = cursor.getLong(0),
                    path = path,
                    title = clean(cursor.getString(1)).ifEmpty { File(path).nameWithoutExtension },
                    artist = clean(cursor.getString(2)).ifEmpty { folder.artist },
                    album = folder.album,
                    durationMs = cursor.getLong(4),
                    size = cursor.getLong(6),
                    albumArtist = folder.artist,
                    albumFolder = folder.folder,
                ),
            )
        }
    }
    return result.sortedWith { a, b -> naturalCompare(a.title, b.title) }
}

internal fun mediaItemFor(song: Song): MediaItem =
    MediaItem.Builder()
        .setMediaId(song.path)
        .setUri(Uri.fromFile(File(song.path)))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist.ifEmpty { null })
                .setAlbumTitle(song.album.ifEmpty { null })
                .setAlbumArtist(song.albumArtist.ifEmpty { null })
                .build(),
        )
        .build()

/** A file MediaStore doesn't know (opened from Files): the name is the title until the player reads the tags. */
internal fun mediaItemForFile(file: File): MediaItem =
    MediaItem.Builder()
        .setMediaId(file.path)
        .setUri(Uri.fromFile(file))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(file.nameWithoutExtension).build())
        .build()

/** The queue for [paths], with the songs MediaStore knows carrying their tags. */
internal fun mediaItemsForPaths(paths: List<String>, byPath: Map<String, Song>): List<MediaItem> =
    paths.map { path -> byPath[path]?.let(::mediaItemFor) ?: mediaItemForFile(File(path)) }

internal fun durationLabel(ms: Long): String {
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

/** Songs, grouped by album or by artist; the chips switch the view and a group opens as a song list. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SongsPage(
    songs: List<Song>?,
    store: PlaylistStore,
    controller: MediaController?,
    currentPath: String?,
    active: Boolean,
    modifier: Modifier = Modifier,
    onPlayAll: (name: String, items: List<MediaItem>) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var view by rememberSaveable { mutableStateOf("songs") } // "songs", "albums" or "artists"
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var addTo by remember { mutableStateOf<List<String>?>(null) }
    var properties by remember { mutableStateOf<List<File>?>(null) }
    val context = LocalContext.current
    // Selected song paths, kept in the order they were picked.
    var selected by rememberSaveable { mutableStateOf(ArrayList<String>()) }
    val selecting = selected.isNotEmpty()

    fun toggle(path: String) {
        selected = ArrayList(if (path in selected) selected - path else selected + path)
    }

    fun clearSelection() {
        selected = ArrayList()
    }

    BackHandler(enabled = active && group != null) { group = null }
    BackHandler(enabled = active && selecting) { clearSelection() } // registered last, so it goes first

    // Albums are grouped by their folder, so two artists' albums with the same name stay apart.
    fun groupKey(song: Song) =
        if (view == "albums") song.albumFolder else song.albumArtist.ifEmpty { song.artist }.ifEmpty { "Unknown artist" }
    fun groupLabel(song: Song) = if (view == "albums") song.album.ifEmpty { "No album" } else groupKey(song)

    val groups = remember(songs, view) {
        if (view == "songs") {
            emptyList()
        } else {
            songs.orEmpty().groupBy { groupKey(it) }.toList()
                .sortedWith { a, b -> naturalCompare(groupLabel(a.second.first()), groupLabel(b.second.first())) }
        }
    }
    val source = remember(songs, view, group) {
        val all = songs.orEmpty()
        if (view != "songs" && group != null) all.filter { groupKey(it) == group } else all
    }
    val terms = remember(query) { query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() } }
    val shown = remember(source, terms) {
        if (terms.isEmpty()) {
            source
        } else {
            source.filter { song ->
                val text = (song.title + " " + song.artist + " " + song.album + " " + File(song.path).name).lowercase()
                terms.all { it in text }
            }
        }
    }
    val showingGroups = view != "songs" && group == null

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("songs" to "Songs", "albums" to "Albums", "artists" to "Artists").forEach { (key, label) ->
                FilterChip(
                    selected = view == key,
                    onClick = {
                        view = key
                        group = null
                    },
                    label = { Text(label) },
                )
            }
            Spacer(Modifier.weight(1f))
            // Adds what this screen lists: everything, the open album or artist, or the search matches.
            val listed = if (showingGroups) songs.orEmpty() else shown
            IconButton(
                onClick = {
                    val added = controller?.addToQueue(listed.map(::mediaItemFor)) ?: return@IconButton
                    Toast.makeText(context, if (added == 1) "Added 1 song" else "Added $added songs", Toast.LENGTH_SHORT).show()
                },
                enabled = controller != null && listed.isNotEmpty(),
            ) {
                Icon(painterResource(CoreR.drawable.ic_s_queue_add), contentDescription = "Add all to queue")
            }
        }
        if (!showingGroups) {
            if (view != "songs" && group != null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconAction(CoreR.drawable.ic_s_back, "Back") { group = null }
                    Text(source.firstOrNull()?.let { groupLabel(it) }.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f))
                    IconAction(CoreR.drawable.ic_s_play, "Play all", enabled = source.isNotEmpty()) {
                        onPlayAll(source.firstOrNull()?.let { groupLabel(it) }.orEmpty(), source.map(::mediaItemFor))
                    }
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Search songs") },
                trailingIcon = { if (query.isNotEmpty()) IconAction(CoreR.drawable.ic_s_close, "Clear search") { query = "" } },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        when {
            songs == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Loading…") }
            songs.isEmpty() -> EmptyMessage("No music found", Modifier.weight(1f))
            showingGroups -> LazyColumn(Modifier.weight(1f), state = rememberKeptListState("music:groups:$view")) {
                itemsIndexed(groups, key = { _, entry -> entry.first }) { _, entry ->
                    Column(Modifier.fillMaxWidth().clickable { group = entry.first }.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        val first = entry.second.first()
                        Text(groupLabel(first), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val by = if (view == "albums" && first.albumArtist.isNotEmpty()) "${first.albumArtist} · " else ""
                        Text(
                            by + "${entry.second.size} songs",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            shown.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("No matches") }
            else -> LazyColumn(
                Modifier.weight(1f),
                state = rememberKeptListState(if (terms.isEmpty()) "music:songs:$view:${group.orEmpty()}" else null),
            ) {
                itemsIndexed(shown, key = { _, song -> song.id }) { _, song ->
                    var menu by remember { mutableStateOf(false) }
                    SongLine(
                        song = song,
                        playing = song.path == currentPath,
                        selected = song.path in selected,
                        modifier = Modifier.combinedClickable(
                            onClick = {
                                if (selecting) {
                                    toggle(song.path)
                                } else {
                                    RecentOpened.record(context, song.path)
                                    controller?.playNow(mediaItemFor(song))
                                }
                            },
                            onLongClick = { toggle(song.path) },
                        ),
                        trailing = {
                            // The menu is anchored to its own button, so it opens under it at the right side.
                            if (!selecting) {
                                Box {
                                    IconAction(CoreR.drawable.ic_s_more_vert, "More", tint = Color(0xFFB8B8C8)) { menu = true }
                                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                        DropdownMenuItem(
                                            text = { Text("Play next") },
                                            onClick = {
                                                menu = false
                                                QueueManager.playNext(mediaItemFor(song))
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Add to queue") },
                                            onClick = {
                                                menu = false
                                                controller?.addToQueue(listOf(mediaItemFor(song)))
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Add to playlist") },
                                            onClick = {
                                                menu = false
                                                addTo = listOf(song.path)
                                            },
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
        if (selecting) {
            // The selection toolbox. Everything here works in the order the songs were picked.
            val byPath = remember(songs) { songs.orEmpty().associateBy { it.path } }
            val picked = selected.mapNotNull { byPath[it] }
            Surface(tonalElevation = 6.dp, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconAction(CoreR.drawable.ic_s_close, "Cancel selection") { clearSelection() }
                    Text("${picked.size} selected", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    IconAction(CoreR.drawable.ic_s_queue_add, "Add to queue", enabled = controller != null) {
                        val added = controller?.addToQueue(picked.map(::mediaItemFor)) ?: return@IconAction
                        Toast.makeText(context, if (added == 1) "Added 1 song" else "Added $added songs", Toast.LENGTH_SHORT).show()
                        clearSelection()
                    }
                    IconAction(CoreR.drawable.ic_s_playlist_add, "Add to playlist") { addTo = picked.map { it.path } }
                    if (picked.size in 1..2) {
                        IconAction(CoreR.drawable.ic_s_info, "Properties") { properties = picked.map { File(it.path) } }
                    }
                }
            }
        }
    }

    addTo?.let { paths -> AddToPlaylistDialog(store, paths, onAdded = { clearSelection() }) { addTo = null } }
    properties?.let { files ->
        PropertiesScreen(files, onChanged = { old, now -> musicFileChanged(context, old, now) }) { properties = null }
    }
}

/**
 * One song of the library: cover (or a music note), title, artist, length and size, and whatever goes in [trailing].
 * The playing song's row is tinted with the color of its cover; a selected one is marked with a tick.
 */
@Composable
internal fun SongLine(
    song: Song,
    playing: Boolean,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    trailing: @Composable () -> Unit = {},
) {
    val art = rememberArtwork(song.path, song.uri, 256)
    val tint = art?.color ?: Color(0xFF3A3F8F)
    val rowBrush = if (selected) {
        Brush.horizontalGradient(listOf(Color(0xFF51518F), Color(0xFF51518F)))
    } else if (playing) {
        Brush.horizontalGradient(listOf(tint.copy(alpha = 0.55f), Color(0xFF25252E)))
    } else {
        Brush.horizontalGradient(listOf(Color(0xFF25252E), Color(0xFF25252E)))
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(bottom = 2.dp).background(rowBrush).padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(contentAlignment = Alignment.Center) {
            ArtThumb(song.path, song.uri, 56.dp)
            if (selected) {
                Box(Modifier.size(56.dp).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    Icon(painterResource(CoreR.drawable.ic_s_check), contentDescription = "Selected", tint = Color.White)
                }
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                text = song.title,
                color = Color(0xFFD4D4E0),
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = song.artist.ifEmpty { song.album },
                color = Color(0xFF9A9AAD),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(clockLabel(song.durationMs), color = Color(0xFFB8B8C8), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(sizeLabel(song.size), color = Color(0xFFB8B8C8), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        trailing()
    }
}

private fun clockLabel(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60)
}

private fun sizeLabel(bytes: Long): String = String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))

/** A playlist item: the song's tags when MediaStore knows it, otherwise the file name. */
@Composable
internal fun PlaylistSongRow(path: String, byPath: Map<String, Song>, currentPath: String?) {
    val song = byPath[path]
    if (song != null) {
        SongLine(song, playing = path == currentPath)
    } else {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(File(path).name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Not found", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}
