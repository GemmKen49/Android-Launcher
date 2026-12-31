package com.avesdrop.suite.core.media

import android.media.MediaExtractor
import android.content.Context
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** Whether the photo details inside [file] can be rewritten. PNG and WebP need Android 11. */
internal fun canWriteExif(file: File): Boolean = when (file.extension.lowercase()) {
    "jpg", "jpeg" -> true
    "png", "webp" -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    else -> false
}

/**
 * Saves [value] as the [field] of [file] and returns where the file is now. For [EditField.Cover] the picture is
 * [cover], null removing it; for [EditField.Extra] the field is the one called [name]. Blocking; throws when it can't.
 */
internal fun saveDetail(file: File, field: EditField, value: String, cover: ByteArray? = null, name: String = ""): File {
    val typed = value.trim()
    // Music and video files keep their details as tags; the fields of the same name in a photo are EXIF ones.
    val kind = tagKindOf(file.name)
    val problem = if (field == EditField.Extra) {
        extraProblem(name, typed, photo = kind == null)
    } else {
        valueProblem(field, typed, photo = kind == null)
    }
    require(problem == null)
    check(file.isFile) { "The file is gone" }
    return when (field) {
        EditField.Name -> renamed(file, typed)
        EditField.Modified -> {
            check(file.setLastModified(requireNotNull(parseDate(typed)))) { "This storage doesn't allow changing the date" }
            file
        }
        else -> {
            if (kind != null && (field in kind.fields || field == EditField.Extra)) {
                rewriteTags(file, field, typed, cover, name)
            } else {
                rewriteExif(file) { it.change(field, typed, name) }
            }
            file
        }
    }
}

private fun renamed(file: File, name: String): File {
    if (name == file.name) return file
    val target = File(file.parentFile, name)
    // Changing only the case of letters finds the file itself, which is fine.
    check(!target.exists() || name.equals(file.name, ignoreCase = true)) { "There is already a file with that name" }
    check(file.renameTo(target)) { "Couldn't rename the file" }
    return target
}

/** The fields a photo can have added: the name shown and the tag. */
internal val PHOTO_EXTRAS: Map<String, String> =
    mapOf("User comment" to ExifInterface.TAG_USER_COMMENT, "Software" to ExifInterface.TAG_SOFTWARE)

private fun ExifInterface.change(field: EditField, value: String, name: String) {
    val text = value.ifEmpty { null } // null removes the tag
    when (field) {
        EditField.Taken -> setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, text?.let { exifDate(it) })
        EditField.Description -> setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, text)
        EditField.Artist -> setAttribute(ExifInterface.TAG_ARTIST, text)
        EditField.Copyright -> setAttribute(ExifInterface.TAG_COPYRIGHT, text)
        EditField.Make -> setAttribute(ExifInterface.TAG_MAKE, text)
        EditField.Model -> setAttribute(ExifInterface.TAG_MODEL, text)
        EditField.Location -> {
            // Everything about the old place goes first, so no height or time of it stays with the new one.
            exifTagNames.filter { it.startsWith("GPS") }.forEach { setAttribute(it, null) }
            val place = text?.let { parseLocation(it) } ?: return
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, exifDegrees(place.first))
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (place.first < 0) "S" else "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, exifDegrees(place.second))
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (place.second < 0) "W" else "E")
        }
        EditField.Extra -> setAttribute(PHOTO_EXTRAS.getValue(name), text)
        else -> Unit // the file's own name and date, and the tags of music and videos
    }
}

/** Changes a copy and only then puts it in the place of the original, so a failure leaves the original as it was. */
private fun rewriteExif(file: File, change: (ExifInterface) -> Unit) {
    val modified = file.lastModified()
    val copy = File(file.parentFile, ".edit_${System.nanoTime()}.${file.extension}")
    try {
        file.copyTo(copy)
        val exif = ExifInterface(copy.absolutePath)
        change(exif)
        exif.saveAttributes()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(copy.absolutePath, bounds)
        check(bounds.outWidth > 0) { "The changed copy can't be read" }
        check(copy.renameTo(file)) { "Couldn't replace the original" }
        // A second later than before: it keeps its place among the others, and is still noticed as changed.
        file.setLastModified(modified + 1000)
    } finally {
        copy.delete()
    }
}

private const val SPARE_BYTES = 8L * 1024 * 1024

/** As [rewriteExif], for the tags of music and videos: the whole file is written again next to the original. */
private fun rewriteTags(file: File, field: EditField, value: String, cover: ByteArray?, name: String) {
    val modified = file.lastModified()
    val folder = requireNotNull(file.parentFile)
    check(folder.usableSpace > file.length() + (cover?.size ?: 0) + SPARE_BYTES) { "Not enough free space to make the changed copy" }
    // The same extension, because that is how the kind of file is told.
    val copy = File(folder, ".edit_${System.nanoTime()}.${file.extension}")
    try {
        writeTags(file, copy, field, value, cover, name)
        val written = readTags(copy)
        val kept = when (field) {
            EditField.Cover -> written.cover != null
            EditField.Extra -> written.extras.keys.any { it.equals(name, ignoreCase = true) }
            else -> field in written.values
        }
        val wanted = if (field == EditField.Cover) cover != null else value.isNotEmpty()
        check(kept == wanted) { "The changed copy doesn't have the new value" }
        val tracks = trackCount(file)
        check(tracks == 0 || trackCount(copy) == tracks) { "The changed copy can't be played" }
        check(copy.renameTo(file)) { "Couldn't replace the original" }
        file.setLastModified(modified + 1000)
    } finally {
        copy.delete()
    }
}

/** How many streams of sound and picture Android finds in [file]; 0 when it can't read it at all. */
private fun trackCount(file: File): Int {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.absolutePath)
        extractor.trackCount
    } catch (e: Exception) {
        0
    } finally {
        extractor.release()
    }
}

private const val SCAN_WAIT_MS = 3000L

/** Has the media library read these paths again, and waits for it a moment so lists are right when reloaded. */
internal suspend fun rescanFiles(context: Context, paths: List<String>) {
    withTimeoutOrNull(SCAN_WAIT_MS) {
        suspendCancellableCoroutine<Unit> { waiting ->
            val left = AtomicInteger(paths.size)
            MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null) { _, _ ->
                if (left.decrementAndGet() == 0 && waiting.isActive) waiting.resume(Unit)
            }
        }
    }
}
