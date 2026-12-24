package com.personal.suite.feature.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Environment
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size as GeoSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.personal.suite.core.media.PlaylistStore
import com.personal.suite.core.media.naturalCompare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------------------------------------------
// The films: one folder per film inside Movies/Shows, episodes named "title - 01.webm".
// The image and the description of a film are kept inside the app; the folders are only renamed.
// ---------------------------------------------------------------------------------------------------------------

private class MovieMeta(val description: String, val poster: String?)

private object MovieStore {
    private fun file(context: Context) = File(context.applicationContext.filesDir, "movies_meta.json")

    fun posterFile(context: Context, name: String) = File(File(context.applicationContext.filesDir, "movie_posters"), name)

    /** Description and image name of every film, by folder path. */
    fun load(context: Context): Map<String, MovieMeta> =
        runCatching {
            val json = JSONObject(file(context).readText())
            val result = LinkedHashMap<String, MovieMeta>()
            for (key in json.keys()) {
                val entry = json.getJSONObject(key)
                result[key] = MovieMeta(entry.optString("d"), entry.optString("p").ifEmpty { null })
            }
            result
        }.getOrDefault(emptyMap())

    fun save(context: Context, meta: Map<String, MovieMeta>) {
        val json = JSONObject()
        for ((key, value) in meta) json.put(key, JSONObject().put("d", value.description).put("p", value.poster ?: ""))
        runCatching { file(context).writeText(json.toString()) }
    }
}

/** One playable file of a film, with what its pill shows ("01", "Recap"). */
internal class MovieFile(val file: File, val label: String)

/** A strip of pills: "Episodes", "Extras", "Extra 1", "Recaps". */
internal class MovieSection(val title: String, val files: List<MovieFile>)

internal class Movie(
    val folder: File,
    val baseTitle: String,
    val season: Int?,
    val description: String,
    val poster: File?,
    val sections: List<MovieSection>,
    val extraFolders: List<File>,
) {
    val title: String get() = baseTitle
    val allFiles: List<MovieFile> get() = sections.flatMap { it.files }

    /** The episodes (or, for a folder that only holds extras, everything) counted for the "12 episodes" line. */
    val episodeCount: Int get() = sections.firstOrNull { it.title == "Episodes" }?.files?.size ?: allFiles.size
}

private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "3gp", "flv", "wmv")
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
private val POSTER_NAMES = setOf("poster", "cover", "folder", "thumb")

private val TAG = Regex("""\[([^\]]*)]""")
private val SEASON_TAG = Regex("""SEASON\s*(\d+)""")
private val EXTRAS_TAG = Regex("""EXTRAS?\s*(\d*)""")

/** What a folder name says: "Title [SEASON 1]", "Title [SEASON 1] [EXTRAS 2]", "Title [EXTRAS]". */
private class FolderTags(val base: String, val season: Int?, val extras: Boolean, val extrasNumber: Int?)

private fun parseFolder(name: String): FolderTags {
    val base = name.substringBefore('[').trim().ifEmpty { name.trim() }
    var season: Int? = null
    var extras = false
    var extrasNumber: Int? = null
    for (match in TAG.findAll(name)) {
        val tag = match.groupValues[1].trim().uppercase()
        SEASON_TAG.matchEntire(tag)?.let { season = it.groupValues[1].toIntOrNull() }
        EXTRAS_TAG.matchEntire(tag)?.let {
            extras = true
            extrasNumber = it.groupValues[1].toIntOrNull()
        }
    }
    return FolderTags(base, season, extras, extrasNumber)
}

private enum class Kind { Episode, Extra, Recap }

private class ParsedFile(val kind: Kind, val number: Int?)

// "Title - 01.webm" (episode), "Title - #01.webm" (extra), "Title - R01.webm" or "Title - RECAP.webm" (recap)
private val FILE_PATTERN = Regex("""^(.*?)\s*-\s*(#?)(R?)(\d+|RECAP)\.[^.]+$""", RegexOption.IGNORE_CASE)

private fun parseFile(file: File): ParsedFile? {
    val match = FILE_PATTERN.find(file.name) ?: return null
    val hash = match.groupValues[2].isNotEmpty()
    val recapPrefix = match.groupValues[3].isNotEmpty()
    val value = match.groupValues[4]
    return when {
        value.equals("RECAP", ignoreCase = true) -> ParsedFile(Kind.Recap, null)
        recapPrefix -> ParsedFile(Kind.Recap, value.toIntOrNull())
        hash -> ParsedFile(Kind.Extra, value.toIntOrNull())
        else -> ParsedFile(Kind.Episode, value.toIntOrNull())
    }
}

private fun videosIn(folder: File): List<File> =
    (folder.listFiles { f -> f.isFile && f.extension.lowercase() in VIDEO_EXTENSIONS } ?: emptyArray())
        .sortedWith { a, b -> naturalCompare(a.name, b.name) }

private fun pillLabel(file: File, parsed: ParsedFile?): String =
    parsed?.number?.let { it.toString().padStart(2, '0') }
        ?: if (parsed?.kind == Kind.Recap) "Recap" else file.nameWithoutExtension

private fun byNumber(files: List<Pair<ParsedFile?, MovieFile>>): List<MovieFile> =
    files.sortedWith(compareBy<Pair<ParsedFile?, MovieFile>> { it.first?.number ?: -1 }.thenComparator { a, b -> naturalCompare(a.second.file.name, b.second.file.name) })
        .map { it.second }

/** A film folder as found on disk, before the saved descriptions and pictures are added. */
private class ScannedMovie(val folder: File, val tags: FolderTags, val sections: List<MovieSection>, val extraFolders: List<File>)

/**
 * Reads Movies/Shows. A folder "Title [SEASON 1]" holds the episodes; "Title [SEASON 1] [EXTRAS]" and
 * "Title [SEASON 1] [EXTRAS 2]" hold extras of that same film; recaps are told apart by their names.
 * Sections come out as Episodes, Extras, Extra N, Recaps.
 */
private fun scanMovies(): List<ScannedMovie> {
    val folders = moviesRoot().listFiles { f -> f.isDirectory && !f.name.startsWith(".") } ?: return emptyList()
    val tagged = folders.map { it to parseFolder(it.name) }
    val extraFolders = tagged.filter { it.second.extras }
    val mains = tagged.filter { !it.second.extras }
    val attached = HashSet<String>()

    fun build(folder: File, tags: FolderTags, attachedExtras: List<Pair<File, FolderTags>>): ScannedMovie {
        val episodes = ArrayList<Pair<ParsedFile?, MovieFile>>()
        val extras = ArrayList<Pair<ParsedFile?, MovieFile>>()
        val recaps = ArrayList<Pair<ParsedFile?, MovieFile>>()
        val numbered = sortedMapOf<Int, ArrayList<Pair<ParsedFile?, MovieFile>>>()

        fun sort(file: File, defaultKind: Kind, numberedExtras: Int?) {
            val parsed = parseFile(file)
            val entry = Pair(parsed, MovieFile(file, pillLabel(file, parsed)))
            when (parsed?.kind ?: defaultKind) {
                Kind.Recap -> recaps.add(entry)
                Kind.Episode, Kind.Extra -> {
                    val inExtras = defaultKind == Kind.Extra || parsed?.kind == Kind.Extra
                    when {
                        !inExtras -> episodes.add(entry)
                        numberedExtras != null -> numbered.getOrPut(numberedExtras) { ArrayList() }.add(entry)
                        else -> extras.add(entry)
                    }
                }
            }
        }

        // A folder that is itself only extras (no main folder found) shows them as Extras.
        val ownDefault = if (tags.extras) Kind.Extra else Kind.Episode
        videosIn(folder).forEach { sort(it, ownDefault, if (tags.extras) tags.extrasNumber else null) }
        attachedExtras.forEach { (extraFolder, extraTags) ->
            videosIn(extraFolder).forEach { sort(it, Kind.Extra, extraTags.extrasNumber) }
        }

        val sections = ArrayList<MovieSection>()
        if (episodes.isNotEmpty()) sections.add(MovieSection("Episodes", byNumber(episodes)))
        if (extras.isNotEmpty()) sections.add(MovieSection("Extras", byNumber(extras)))
        for ((number, list) in numbered) sections.add(MovieSection("Extra $number", byNumber(list)))
        if (recaps.isNotEmpty()) sections.add(MovieSection("Recaps", byNumber(recaps)))
        return ScannedMovie(folder, tags, sections, attachedExtras.map { it.first })
    }

    val result = ArrayList<ScannedMovie>()
    for ((folder, tags) in mains) {
        val mine = extraFolders.filter { (_, t) -> t.base.equals(tags.base, ignoreCase = true) && t.season == tags.season }
        mine.forEach { attached.add(it.first.path) }
        result.add(build(folder, tags, mine))
    }
    // An extras folder whose film folder isn't there is shown on its own rather than hidden.
    for ((folder, tags) in extraFolders) {
        if (folder.path !in attached) result.add(build(folder, tags, emptyList()))
    }
    return result
}

/** The files of one section of a film, in order. Used to rebuild the queue of a playing tab. */
internal fun movieSectionPaths(folder: File, section: String): List<String> =
    scanMovies().firstOrNull { it.folder.path == folder.path }
        ?.sections?.firstOrNull { it.title == section }
        ?.files?.map { it.file.path }
        .orEmpty()

@Suppress("DEPRECATION")
private fun moviesRoot(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Shows")

/** Blocking: call off the main thread. */
private fun loadMovies(context: Context): List<Movie> {
    val meta = MovieStore.load(context)
    return scanMovies().map { scanned ->
        val info = meta[scanned.folder.path]
        val own = info?.poster?.let { MovieStore.posterFile(context, it) }?.takeIf { it.isFile }
        val inFolder = own ?: scanned.folder.listFiles()?.firstOrNull { f ->
            f.isFile && f.extension.lowercase() in IMAGE_EXTENSIONS && f.nameWithoutExtension.lowercase() in POSTER_NAMES
        }
        Movie(
            folder = scanned.folder,
            baseTitle = scanned.tags.base,
            season = scanned.tags.season,
            description = info?.description.orEmpty(),
            poster = inFolder,
            sections = scanned.sections,
            extraFolders = scanned.extraFolders,
        )
    }.sortedWith { a, b ->
        val byTitle = naturalCompare(a.title, b.title)
        if (byTitle != 0) byTitle else (a.season ?: 0).compareTo(b.season ?: 0)
    }
}

/** "12 episodes", or "Season 1, 12 episodes" for a film with a season. */
private fun countLine(movie: Movie): String {
    val noun = if (movie.episodeCount == 1) "1 episode" else "${movie.episodeCount} episodes"
    return movie.season?.let { "Season $it, $noun" } ?: noun
}

// ---------------------------------------------------------------------------------------------------------------
// Pictures
// ---------------------------------------------------------------------------------------------------------------

private val posterCache = LruCache<String, ImageBitmap>(40)

private fun decodeFile(file: File, maxSide: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxSide && bounds.outHeight / (sample * 2) >= maxSide) sample *= 2
    return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
}

/** The film's image, or a frame of its first episode when it has none. */
private fun loadPoster(movie: Movie): ImageBitmap? {
    val image = movie.poster
    if (image != null) return decodeFile(image, 1000)?.asImageBitmap()
    val episode = movie.allFiles.firstOrNull()?.file ?: return null
    return runCatching { ThumbnailUtils.createVideoThumbnail(episode, Size(640, 640), null).asImageBitmap() }.getOrNull()
}

@Composable
private fun PosterImage(movie: Movie, modifier: Modifier = Modifier) {
    val key = movie.poster?.let { it.path + it.lastModified() } ?: (movie.allFiles.firstOrNull()?.file?.path ?: movie.folder.path)
    val bitmap by produceState<ImageBitmap?>(posterCache.get(key), key) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { loadPoster(movie) }?.also { posterCache.put(key, it) }
        }
    }
    Box(modifier.background(Color(0xFF2A2A33))) {
        bitmap?.let { Image(it, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
    }
}

/** The film's image blurred behind [content], clear at the top and fading into the normal background toward the bottom. */
@Composable
private fun Backdrop(movie: Movie, modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val background = MaterialTheme.colorScheme.background
    Box(modifier.clipToBounds()) {
        PosterImage(movie, Modifier.matchParentSize().blur(24.dp, BlurredEdgeTreatment.Unbounded).alpha(0.9f))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.25f), background))))
        content()
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The Movies tab
// ---------------------------------------------------------------------------------------------------------------

/** The films, and (when [LibraryPage.movie] is set) one film with its episodes. */
@Composable
internal fun MoviesContent(
    page: LibraryPage,
    focused: Boolean,
    onChange: (LibraryPage) -> Unit,
    onPlay: (src: String, path: String) -> Unit,
) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val movies by produceState<List<Movie>?>(null, refresh) { value = withContext(Dispatchers.IO) { loadMovies(context) } }
    var editing by remember { mutableStateOf<Movie?>(null) }

    BackHandler(enabled = focused && page.movie != null) { onChange(page.copy(movie = null, label = "Movies")) }

    val list = movies
    val open = page.movie?.let { path -> list?.firstOrNull { it.folder.path == path } }
    Box(Modifier.fillMaxSize()) {
        when {
            list == null -> Text("Loading…", Modifier.align(Alignment.Center))
            open != null -> MoviePage(
                movie = open,
                onBack = { onChange(page.copy(movie = null, label = "Movies")) },
                onEdit = { editing = open },
                onPlay = { section, file -> onPlay("movie:" + open.folder.path + "|" + section.title, file.file.path) },
            )
            page.movie != null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This film isn't in Movies/Shows any more.")
                TextButton(onClick = { onChange(page.copy(movie = null, label = "Movies")) }) { Text("Back to the films") }
            }
            list.isEmpty() -> Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("No films yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Put one folder per film in Movies/Shows, with its episodes named like \"Title - 01.webm\".",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = {
                    moviesRoot().mkdirs()
                    refresh++
                }) { Text("Create the Shows folder") }
            }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(list, key = { it.folder.path }) { movie ->
                    MovieCard(movie) { onChange(page.copy(movie = movie.folder.path, label = movie.title + (movie.season?.let { " S$it" } ?: ""))) }
                }
            }
        }
    }

    editing?.let { movie ->
        MovieEditDialog(movie, onDismiss = { editing = null }) { newFolder ->
            editing = null
            refresh++
            onChange(page.copy(movie = newFolder.path, label = newFolder.name.substringBefore('[').trim()))
        }
    }
}

@Composable
private fun MovieCard(movie: Movie, onClick: () -> Unit) {
    Backdrop(movie, Modifier.fillMaxWidth().height(168.dp).clickable(onClick = onClick)) {
        Row(Modifier.fillMaxSize().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PosterImage(movie, Modifier.width(96.dp).fillMaxHeight().clip(RoundedCornerShape(12.dp)))
            Column(Modifier.weight(1f)) {
                Text(
                    text = movie.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (movie.description.isNotBlank()) {
                    Text(
                        text = movie.description,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(countLine(movie), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun MoviePage(movie: Movie, onBack: () -> Unit, onEdit: () -> Unit, onPlay: (MovieSection, MovieFile) -> Unit) {
    val context = LocalContext.current
    remember { WatchStore.ensureLoaded(context) }
    Column(Modifier.fillMaxSize()) {
        Backdrop(movie, Modifier.fillMaxWidth()) {
            Column(Modifier.padding(bottom = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onBack) { Text("‹ Movies") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onEdit) { Text("Edit") } // top right
                }
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    PosterImage(movie, Modifier.width(120.dp).height(176.dp).clip(RoundedCornerShape(14.dp)))
                    Column(Modifier.weight(1f)) {
                        Text(movie.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        if (movie.description.isNotBlank()) {
                            Text(
                                text = movie.description,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 8,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        Text(countLine(movie), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(movie.sections, key = { it.title }) { section ->
                Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Text(
                        text = section.title,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    // The numbers of the section as pills in one horizontal strip.
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(section.files, key = { it.file.path }) { entry ->
                            NumberPill(entry) { onPlay(section, entry) }
                        }
                    }
                }
            }
        }
    }
}

/** One episode, extra or recap as a pill. Watched ones are dimmed with a tick, started ones show how far. */
@Composable
private fun NumberPill(entry: MovieFile, onClick: () -> Unit) {
    val watch = WatchStore.get(entry.file.path)
    val watched = watch?.watched == true
    val progress = if (watch != null && !watched) watch.fraction else 0f
    val accent = MaterialTheme.colorScheme.primary
    Box(
        Modifier
            .alpha(if (watched) 0.5f else 1f)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .drawBehind {
                if (progress > 0f) drawRect(accent.copy(alpha = 0.35f), size = GeoSize(size.width * progress, size.height))
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(if (watched) entry.label + " ✓" else entry.label, style = MaterialTheme.typography.labelLarge)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Editing a film
// ---------------------------------------------------------------------------------------------------------------

private fun savePoster(context: Context, uri: Uri, target: File) {
    target.parentFile?.mkdirs()
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = max(info.size.width, info.size.height)
        if (longest > 1600) {
            val factor = 1600f / longest
            decoder.setTargetSize(
                (info.size.width * factor).roundToInt().coerceAtLeast(1),
                (info.size.height * factor).roundToInt().coerceAtLeast(1),
            )
        }
    }
    target.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) { "The image could not be saved" } }
}

/**
 * Renames the film's folders when the title changed (the tags stay: "Title [SEASON 1]" becomes "New [SEASON 1]", and
 * its extras folders follow), then stores the description and the new image. Returns the film's folder.
 */
private fun applyMovieEdit(context: Context, movie: Movie, newTitle: String, newDescription: String, posterUri: Uri?): File {
    val clean = newTitle.trim()
    require(clean.isNotEmpty()) { "The title can't be empty" }
    require('/' !in clean && '\\' !in clean && clean != "." && clean != "..") { "The title can't contain a slash" }

    var folder = movie.folder
    if (clean != movie.baseTitle) {
        val renames = (listOf(movie.folder) + movie.extraFolders).map { old ->
            old to File(old.parentFile, clean + old.name.substring(minOf(movie.baseTitle.length, old.name.length)))
        }
        for ((_, target) in renames) require(!target.exists()) { "A folder named \"${target.name}\" already exists" }
        for ((old, target) in renames) {
            check(old.renameTo(target)) { "The folder couldn't be renamed" }
            PlaylistStore.get(context, "video").replacePrefix(old.path + "/", target.path + "/")
            WatchStore.replacePrefix(context, old.path + "/", target.path + "/")
        }
        folder = renames.first().second
    }

    val meta = MovieStore.load(context).toMutableMap()
    val old = meta.remove(movie.folder.path)
    var posterName = old?.poster
    if (posterUri != null) {
        val name = UUID.randomUUID().toString() + ".jpg"
        savePoster(context, posterUri, MovieStore.posterFile(context, name))
        old?.poster?.let { MovieStore.posterFile(context, it).delete() }
        posterName = name
    }
    meta[folder.path] = MovieMeta(newDescription.trim(), posterName)
    MovieStore.save(context, meta)
    return folder
}

@Composable
private fun NewPosterPreview(uri: Uri, modifier: Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = max(info.size.width, info.size.height)
                    if (longest > 400) {
                        val factor = 400f / longest
                        decoder.setTargetSize(
                            (info.size.width * factor).roundToInt().coerceAtLeast(1),
                            (info.size.height * factor).roundToInt().coerceAtLeast(1),
                        )
                    }
                }.asImageBitmap()
            }.getOrNull()
        }
    }
    Box(modifier.background(Color(0xFF2A2A33))) {
        bitmap?.let { Image(it, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
    }
}

/** Change the image, the title (this renames the folder) and the description of a film. */
@Composable
private fun MovieEditDialog(movie: Movie, onDismiss: () -> Unit, onSaved: (File) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(movie.baseTitle) }
    var description by remember { mutableStateOf(movie.description) }
    var newPoster by remember { mutableStateOf<Uri?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) newPoster = uri }

    Dialog(onDismissRequest = { if (!saving) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.windowInsetsPadding(WindowInsets.systemBars).padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Edit film", style = MaterialTheme.typography.titleLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val chosen = newPoster
                    val frame = Modifier.width(120.dp).height(176.dp).clip(RoundedCornerShape(14.dp))
                    if (chosen != null) NewPosterPreview(chosen, frame) else PosterImage(movie, frame)
                    TextButton(onClick = { picker.launch(arrayOf("image/*")) }, enabled = !saving) { Text("Change image") }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title (renames the folder)") },
                    supportingText = { Text("Tags like [SEASON 1] in the folder name are kept.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") }
                    TextButton(
                        onClick = {
                            scope.launch {
                                saving = true
                                error = null
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { applyMovieEdit(context, movie, title, description, newPoster) }
                                }
                                saving = false
                                result.onSuccess { onSaved(it) }.onFailure { error = it.message ?: "Couldn't save" }
                            }
                        },
                        enabled = !saving,
                    ) { Text(if (saving) "Saving…" else "Save") }
                }
            }
        }
    }
}
