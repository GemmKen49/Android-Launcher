package com.avesdrop.suite.core.media

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale
import com.avesdrop.suite.core.R
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.Modifier as ReflectModifier
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/** One line of details. With [edit] it can be changed, [typed] being what the field for that starts with. */
data class DetailRow(
    val label: String,
    val value: String,
    val edit: EditField? = null,
    val typed: String = "",
    val picture: ByteArray? = null, // the cover art as it is now
)

data class DetailSection(val title: String, val rows: List<DetailRow>)

/** Everything shown on the details screen. [allTags] is every EXIF tag found in the file. */
data class MediaDetails(
    val sections: List<DetailSection>,
    val latLong: DoubleArray?,
    val allTags: List<DetailRow>,
    val addable: List<String> = emptyList(), // fields the file could have and doesn't
    val custom: Boolean = false, // whether it can also have fields of the user's own
    val taken: List<String> = emptyList(), // names a new field can't have
)

internal val exifTagNames: List<String> by lazy {
    ExifInterface::class.java.fields
        .filter { ReflectModifier.isStatic(it.modifiers) && it.name.startsWith("TAG_") && it.type == String::class.java }
        .mapNotNull { it.get(null) as? String }
        .filter { it != "MakerNote" }
        .distinct()
        .sorted()
}

private fun MutableList<DetailRow>.add(label: String, value: String?) {
    if (!value.isNullOrBlank()) add(DetailRow(label, value.trim()))
}

/** A row for [value], which with [editable] is there even when empty, so that it can be filled in. */
private fun MutableList<DetailRow>.field(label: String, value: String?, field: EditField, editable: Boolean, typed: String? = null) {
    if (!editable) return add(label, value)
    val text = value?.trim().orEmpty()
    add(DetailRow(label, text.ifEmpty { "Not set" }, field, typed ?: text))
}

private fun tagLabel(field: EditField): String = when (field) {
    EditField.AlbumArtist -> "Album artist"
    EditField.Track -> "Track number"
    EditField.Cover -> "Cover art"
    EditField.Location -> "Position" // "Location" is the folder the file is in
    else -> field.name
}

/** The tags inside a music or video file, or null when it has none that can be read. */
private fun tagSection(context: Context, file: File, editable: Boolean): DetailSection? {
    val kind = tagKindOf(file.name) ?: return null
    if (!file.isFile) return null
    val tags = runCatching { readTags(file) }.getOrNull() ?: return null
    val rows = mutableListOf<DetailRow>()
    for (field in kind.fields) {
        if (field != EditField.Cover) {
            rows.field(tagLabel(field), tags.values[field], field, editable)
            continue
        }
        val cover = tags.cover
        val size = cover?.let { Formatter.formatShortFileSize(context, it.size.toLong()) }
        if (editable) {
            rows.add(DetailRow(tagLabel(field), size ?: "Not set", field, picture = cover))
        } else {
            rows.add(tagLabel(field), size)
        }
    }
    for ((name, value) in tags.extras) {
        if (editable) rows.add(DetailRow(name, value.trim(), EditField.Extra, value)) else rows.add(name, value)
    }
    return if (rows.isEmpty()) null else DetailSection("Tags", rows)
}

private fun orientationName(value: Int): String? = when (value) {
    ExifInterface.ORIENTATION_NORMAL -> "Normal"
    ExifInterface.ORIENTATION_ROTATE_90 -> "Rotated 90°"
    ExifInterface.ORIENTATION_ROTATE_180 -> "Rotated 180°"
    ExifInterface.ORIENTATION_ROTATE_270 -> "Rotated 270°"
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> "Mirrored"
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> "Flipped"
    ExifInterface.ORIENTATION_TRANSPOSE -> "Transposed"
    ExifInterface.ORIENTATION_TRANSVERSE -> "Transversed"
    else -> null
}

private fun speedUnit(reference: String?): String = when (reference) {
    "K" -> "km/h"
    "M" -> "mph"
    "N" -> "knots"
    else -> ""
}

private fun exposureText(seconds: Double): String =
    if (seconds <= 0.0) "" else if (seconds < 1.0) "1/${(1.0 / seconds).roundToInt()} s" else "${"%.1f".format(seconds)} s"

/**
 * Blocking: call off the main thread. Works for any file; image files add image, camera and location sections. With
 * [editable], the rows that can be changed are marked.
 */
fun loadDetails(context: Context, file: File, editable: Boolean = false): MediaDetails {
    val sections = mutableListOf<DetailSection>()
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
    val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)

    val ownFields = editable && file.isFile
    val photoFields = ownFields && canWriteExif(file)

    val fileRows = mutableListOf<DetailRow>()
    fileRows.field("Name", file.name, EditField.Name, ownFields)
    fileRows.add("Location", file.parent)
    fileRows.add("Type", mime ?: if (file.isDirectory) "Folder" else null)
    fileRows.add("Size", "${Formatter.formatFileSize(context, file.length())} (${"%,d".format(file.length())} bytes)")
    val modified = Date(file.lastModified())
    val typedModified = SimpleDateFormat(DATE_PATTERN, Locale.US).format(modified)
    fileRows.field("Modified", dateFormat.format(modified), EditField.Modified, ownFields, typedModified)
    sections += DetailSection("File", fileRows)
    val tagged = tagSection(context, file, ownFields)
    tagged?.let { sections += it }

    if (mime?.startsWith("image/") != true) {
        val kind = tagKindOf(file.name)
        if (!ownFields || kind == null || tagged == null) return MediaDetails(sections, null, emptyList())
        val taken = tagged.rows.map { it.label } + kind.fields.map { tagLabel(it) } + "Description".takeIf { kind == TagKind.Video }.orEmpty()
        val addable = kind.extras.map { it.name }.filter { name -> taken.none { it.equals(name, ignoreCase = true) } }
        return MediaDetails(sections, null, emptyList(), addable, custom = true, taken = taken)
    }

    val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
    var width = bounds.outWidth
    var height = bounds.outHeight
    if ((width <= 0 || height <= 0) && exif != null) {
        width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
        height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
    }
    // The fields a photo can have added that this one doesn't have.
    val addable = if (photoFields && exif != null) {
        PHOTO_EXTRAS.keys.filter { exif.getAttribute(PHOTO_EXTRAS.getValue(it)).isNullOrBlank() }
    } else {
        emptyList()
    }

    val imageRows = mutableListOf<DetailRow>()
    if (width > 0 && height > 0) {
        imageRows.add("Dimensions", "$width × $height")
        imageRows.add("Megapixels", "${"%.1f".format(width * height / 1_000_000.0)} MP")
    }
    exif?.let {
        val taken = it.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
        imageRows.field("Taken", taken, EditField.Taken, photoFields, taken?.let(::typedDate).orEmpty())
        imageRows.add("Digitized", it.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
        imageRows.add("Orientation", orientationName(it.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)))
        imageRows.field("Description", it.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION), EditField.Description, photoFields)
        imageRows.field("Artist", it.getAttribute(ExifInterface.TAG_ARTIST), EditField.Artist, photoFields)
        imageRows.field("Copyright", it.getAttribute(ExifInterface.TAG_COPYRIGHT), EditField.Copyright, photoFields)
        val comment = it.getAttribute(ExifInterface.TAG_USER_COMMENT)
        imageRows.field("User comment", comment, EditField.Extra, photoFields && !comment.isNullOrBlank())
        if (it.hasThumbnail()) {
            val thumbnail = it.thumbnailBytes
            if (thumbnail != null) {
                val thumbBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(thumbnail, 0, thumbnail.size, thumbBounds)
                val thumbSize = Formatter.formatShortFileSize(context, thumbnail.size.toLong())
                imageRows.add("Embedded thumbnail", "${thumbBounds.outWidth} × ${thumbBounds.outHeight} ($thumbSize)")
            }
        }
    }
    if (imageRows.isNotEmpty()) sections += DetailSection("Image", imageRows)

    var latLong: DoubleArray? = null
    if (exif != null) {
        val camera = mutableListOf<DetailRow>()
        camera.field("Make", exif.getAttribute(ExifInterface.TAG_MAKE), EditField.Make, photoFields)
        camera.field("Model", exif.getAttribute(ExifInterface.TAG_MODEL), EditField.Model, photoFields)
        camera.add("Lens", exif.getAttribute("LensModel"))
        exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0 }?.let { camera.add("Aperture", "f/${"%.1f".format(it)}") }
        exposureText(exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)).takeIf { it.isNotEmpty() }?.let { camera.add("Exposure", it) }
        camera.add("ISO", exif.getAttribute("PhotographicSensitivity") ?: exif.getAttribute("ISOSpeedRatings"))
        exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0 }?.let { camera.add("Focal length", "${"%.1f".format(it)} mm") }
        camera.add("Focal length (35mm)", exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM))
        val flash = exif.getAttributeInt(ExifInterface.TAG_FLASH, -1)
        if (flash >= 0) camera.add("Flash", if (flash and 1 == 1) "Fired" else "Did not fire")
        camera.add("White balance", exif.getAttribute(ExifInterface.TAG_WHITE_BALANCE))
        camera.add("Exposure program", exif.getAttribute(ExifInterface.TAG_EXPOSURE_PROGRAM))
        camera.add("Metering mode", exif.getAttribute(ExifInterface.TAG_METERING_MODE))
        val software = exif.getAttribute(ExifInterface.TAG_SOFTWARE)
        camera.field("Software", software, EditField.Extra, photoFields && !software.isNullOrBlank())
        camera.add("Lens make", exif.getAttribute("LensMake"))
        exif.getAttributeDouble("ExposureBiasValue", Double.NaN).takeIf { !it.isNaN() }?.let { camera.add("Exposure bias", "${"%+.1f".format(it)} EV") }
        camera.add("Owner", exif.getAttribute("CameraOwnerName"))
        if (camera.isNotEmpty()) sections += DetailSection("Camera", camera)

        // The framework ExifInterface reports coordinates through an output array.
        val coordinates = FloatArray(2)
        if (exif.getLatLong(coordinates)) {
            latLong = doubleArrayOf(coordinates[0].toDouble(), coordinates[1].toDouble())
        }
        latLong?.let { position ->
            val altitude = exif.getAltitude(Double.NaN)
            val location = mutableListOf<DetailRow>()
            val typedPlace = String.format(Locale.US, "%.6f, %.6f", position[0], position[1])
            location.field("Latitude", "%.6f".format(position[0]), EditField.Location, photoFields, typedPlace)
            location.field("Longitude", "%.6f".format(position[1]), EditField.Location, photoFields, typedPlace)
            if (!altitude.isNaN()) location.add("Altitude", "${altitude.roundToInt()} m")
            exif.getAttributeDouble("GPSImgDirection", Double.NaN).takeIf { !it.isNaN() }?.let { location.add("Direction", "${it.roundToInt()}°") }
            exif.getAttributeDouble("GPSSpeed", Double.NaN).takeIf { !it.isNaN() }?.let {
                location.add("Speed", "${"%.1f".format(it)} ${speedUnit(exif.getAttribute("GPSSpeedRef"))}")
            }
            location.add("Datum", exif.getAttribute("GPSMapDatum"))
            location.add("GPS date", exif.getAttribute("GPSDateStamp"))
            sections += DetailSection("Location", location)
        }
        if (latLong == null && photoFields) {
            sections += DetailSection("Location", listOf(DetailRow("Position", "Not set", EditField.Location)))
        }
    }

    // JPEG structure, IPTC, XMP and the colour profile.
    sections += readExtraSections(file, mime)

    val allTags = exif?.let {
        exifTagNames.mapNotNull { tag ->
            it.getAttribute(tag)?.takeIf { value -> value.isNotBlank() }?.let { value -> DetailRow(tag, value.take(300)) }
        }
    }.orEmpty()

    return MediaDetails(sections, latLong, allTags, addable)
}

/**
 * Loads and shows the details of [file]. The same screen is used by the Gallery viewer and the File Manager. With
 * [onChanged], tapping a row that can be changed edits it; that is called with where the file is afterwards.
 */
@Composable
fun MediaDetailsScreen(file: File, modifier: Modifier = Modifier, onChanged: ((File) -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) } // goes up after a change, to read the file again
    val editable = onChanged != null
    val details by produceState<MediaDetails?>(null, file.path, version) {
        value = withContext(Dispatchers.IO) { loadDetails(context, file, editable) }
    }
    var editing by remember(file.path) { mutableStateOf<DetailRow?>(null) }
    var saving by remember { mutableStateOf(false) }
    var adding by remember(file.path) { mutableStateOf(false) }
    val loaded = details
    if (loaded == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Loading…") }
    } else {
        MediaDetailsContent(
            loaded,
            modifier,
            hashFile = file.takeIf { it.isFile },
            onEdit = if (editable) { { row: DetailRow -> if (!saving) editing = row } } else null,
            version = version,
            onAdd = if (editable && (loaded.custom || loaded.addable.isNotEmpty())) { { if (!saving) adding = true } } else null,
        )
    }

    if (adding && loaded != null) {
        AddFieldDialog(
            names = loaded.addable,
            custom = loaded.custom,
            taken = loaded.taken,
            onDismiss = { adding = false },
            onPick = { name ->
                adding = false
                editing = DetailRow(name, "", EditField.Extra)
            },
        )
    }

    if (saving) {
        // A big video takes a while; it stays up so the screen isn't closed halfway.
        AlertDialog(onDismissRequest = {}, title = { Text("Saving…") }, confirmButton = {})
    }

    val row = editing ?: return
    val field = row.edit ?: return
    fun save(value: String, cover: ByteArray?) {
        editing = null
        saving = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { saveDetail(file, field, value, cover, row.label) } }
            val now = saved.getOrNull()
            if (now == null) {
                val why = saved.exceptionOrNull()?.message ?: "unknown error"
                Toast.makeText(context, "Couldn't save: $why", Toast.LENGTH_LONG).show()
            } else {
                rescanFiles(context, listOf(file.path, now.path).distinct())
                version++
                onChanged?.invoke(now)
            }
            saving = false
        }
    }
    if (field == EditField.Cover) {
        CoverDialog(row, file.name, onDismiss = { editing = null }, onSave = { save("", it) })
    } else {
        EditDetailDialog(
            row = row,
            field = field,
            fileName = file.name,
            onDismiss = { editing = null },
            onSave = { save(it, null) },
        )
    }
}

/** Asks for the new value, and then once more before the original file is changed. */
@Composable
private fun EditDetailDialog(
    row: DetailRow,
    field: EditField,
    fileName: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var value by remember(row) { mutableStateOf(row.typed) }
    var sure by remember(row) { mutableStateOf(false) }
    if (sure) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Change the original file?") },
            text = { Text("$fileName\n${row.label}: ${value.trim().ifEmpty { "removed" }}") },
            confirmButton = { TextButton(onClick = { onSave(value) }) { Text("Change") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
        return
    }
    // A photo's own fields are more limited than the tags of the same name in music and videos.
    val photo = tagKindOf(fileName) == null
    val problem = if (field == EditField.Extra) extraProblem(row.label, value, photo) else valueProblem(field, value, photo)
    val hint = when (field) {
        EditField.Modified, EditField.Taken, EditField.Date -> DATE_PATTERN
        EditField.Year -> "Such as 2026; empty removes it"
        EditField.Track -> "Such as 3 or 3/12; empty removes it"
        EditField.Location -> "latitude, longitude; empty removes it"
        EditField.Name -> "Include the extension"
        else -> "Empty removes it"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (field == EditField.Location) "Location" else row.label) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                isError = problem != null && value != row.typed,
                supportingText = { Text(if (problem != null && value != row.typed) problem else hint) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { sure = true }, enabled = problem == null && value.trim() != row.typed.trim()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun MediaDetailsContent(
    details: MediaDetails,
    modifier: Modifier = Modifier,
    hashFile: File? = null,
    onEdit: ((DetailRow) -> Unit)? = null,
    version: Int = 0, // of the file: a new one needs its hash worked out again
    onAdd: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var showAll by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        details.sections.forEach { section ->
            item(key = "section:${section.title}") {
                Text(
                    text = section.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            items(section.rows, key = { "${section.title}:${it.label}" }) { DetailLine(it, onEdit) }
        }

        if (onAdd != null) item(key = "add-field") { OutlinedButton(onClick = onAdd) { Text("Add field") } }

        // SHA-256 is calculated on request: hashing a big file takes a while.
        if (hashFile != null) item(key = "sha256:${hashFile.path}:$version") { ShaRow(hashFile) }

        details.latLong?.let { position ->
            item(key = "map") {
                OutlinedButton(onClick = { context.openInMaps(position[0], position[1]) }) { Text("Open in maps") }
            }
        }

        if (details.allTags.isNotEmpty()) {
            item(key = "all-toggle") {
                TextButton(onClick = { showAll = !showAll }) {
                    Text(if (showAll) "Hide all EXIF tags" else "All EXIF tags (${details.allTags.size})")
                }
            }
            if (showAll) items(details.allTags, key = { "tag:${it.label}" }) { DetailLine(it) }
        }
    }
}

/** Which field to add: one of [names], or with [custom] one the user names. */
@Composable
private fun AddFieldDialog(
    names: List<String>,
    custom: Boolean,
    taken: List<String>,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    var own by remember { mutableStateOf("") }
    val problem = fieldNameProblem(own, taken)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add field") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                names.forEach { name -> TextButton(onClick = { onPick(name) }) { Text(name) } }
                if (custom) {
                    OutlinedTextField(
                        value = own,
                        onValueChange = { own = it },
                        label = { Text("Your own field") },
                        singleLine = true,
                        isError = own.isNotBlank() && problem != null,
                        supportingText = { if (own.isNotBlank() && problem != null) Text(problem) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            if (custom) {
                TextButton(
                    // A known name typed by hand is that field, not a second one beside it.
                    onClick = { onPick(names.firstOrNull { it.equals(own.trim(), ignoreCase = true) } ?: own.trim()) },
                    enabled = problem == null,
                ) { Text("Next") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DetailLine(row: DetailRow, onEdit: ((DetailRow) -> Unit)? = null) {
    val edit = if (row.edit != null && onEdit != null) Modifier.clickable { onEdit(row) }.padding(vertical = 4.dp) else Modifier
    Row(Modifier.fillMaxWidth().then(edit), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = row.label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(128.dp),
        )
        Text(row.value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        if (row.edit != null && onEdit != null) {
            Icon(painterResource(R.drawable.ic_s_edit), contentDescription = "Edit ${row.label}", modifier = Modifier.size(16.dp))
        }
    }
}

private fun Context.openInMaps(latitude: Double, longitude: Double) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$latitude,$longitude?q=$latitude,$longitude")))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(this, "No maps app installed", Toast.LENGTH_SHORT).show()
    }
}
