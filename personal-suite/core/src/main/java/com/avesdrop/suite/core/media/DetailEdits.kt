package com.avesdrop.suite.core.media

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

/** Saves [value] as the [field] of [file] and returns where the file is now. Blocking; throws when it can't. */
internal fun saveDetail(file: File, field: EditField, value: String): File {
    val typed = value.trim()
    require(valueProblem(field, typed) == null)
    check(file.isFile) { "The file is gone" }
    return when (field) {
        EditField.Name -> renamed(file, typed)
        EditField.Modified -> {
            check(file.setLastModified(requireNotNull(parseDate(typed)))) { "This storage doesn't allow changing the date" }
            file
        }
        else -> {
            rewriteExif(file) { it.change(field, typed) }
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

private fun ExifInterface.change(field: EditField, value: String) {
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
        EditField.Name, EditField.Modified -> Unit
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
