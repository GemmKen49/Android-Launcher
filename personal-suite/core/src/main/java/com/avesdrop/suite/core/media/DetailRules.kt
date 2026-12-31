package com.avesdrop.suite.core.media

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

// What may be typed for an editable detail, and how it is written down. Plain Kotlin.

/** A detail that can be changed from the details screen. */
enum class EditField {
    Name, Modified, Taken, Description, Artist, Copyright, Make, Model, Location,
    Title, Album, AlbumArtist, Year, Genre, Track, Cover, Date,

    /** A field known by its name: one that can be added to a file. */
    Extra,
}

internal const val DATE_PATTERN = "yyyy-MM-dd HH:mm:ss"
private val DATE_SHAPE = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}(:\d{2})?""")

/** The moment [text] names in local time, written as [DATE_PATTERN] with or without the seconds; else null. */
internal fun parseDate(text: String): Long? {
    val typed = text.trim()
    if (!DATE_SHAPE.matches(typed)) return null
    val full = if (typed.length == 16) "$typed:00" else typed
    val format = SimpleDateFormat(DATE_PATTERN, Locale.US).apply { isLenient = false }
    val position = ParsePosition(0)
    val date = format.parse(full, position) ?: return null
    return date.time.takeIf { position.index == full.length && it >= 0 }
}

/** EXIF writes a date as "2026:12:30 17:05:00". */
internal fun exifDate(text: String): String {
    val typed = text.trim()
    val full = if (typed.length == 16) "$typed:00" else typed
    return full.substring(0, 10).replace('-', ':') + full.substring(10)
}

/** The other way round; anything that isn't an EXIF date is left as it is. */
internal fun typedDate(exif: String): String =
    if (exif.length >= 19 && exif[4] == ':' && exif[7] == ':') exif.substring(0, 10).replace(':', '-') + exif.substring(10, 19) else exif

/** Latitude and longitude from "3.139, 101.6869", or null when that isn't what [text] is. */
internal fun parseLocation(text: String): Pair<Double, Double>? {
    val parts = text.split(',').map { it.trim().toDoubleOrNull() }
    if (parts.size != 2) return null
    val latitude = parts[0] ?: return null
    val longitude = parts[1] ?: return null
    return if (abs(latitude) <= 90.0 && abs(longitude) <= 180.0) latitude to longitude else null
}

/** Degrees, minutes and seconds as the three fractions EXIF wants; the sign goes in a tag of its own. */
internal fun exifDegrees(value: Double): String {
    // In ten-thousandths of a second, so that rounding can't leave 60 seconds or minutes.
    val total = (abs(value) * 3600 * 10_000).roundToLong()
    val degrees = total / 36_000_000
    val minutes = total % 36_000_000 / 600_000
    val seconds = total % 600_000
    return "$degrees/1,$minutes/1,$seconds/10000"
}

private const val MAX_FIELD_NAME = 64

/** What is wrong with [name] as the name of a new field, or null. [taken] are the fields the file already lists. */
internal fun fieldNameProblem(name: String, taken: List<String>): String? {
    val typed = name.trim()
    return when {
        typed.isEmpty() -> "Name the field"
        typed.length > MAX_FIELD_NAME -> "That name is too long"
        // What every one of the formats can use as the name of a field.
        typed.any { it !in ' '..'}' || it == '=' } -> "Use English letters, digits and punctuation, without ="
        typed.uppercase() in setOf("METADATA_BLOCK_PICTURE", "COVERART") -> "That name is reserved"
        taken.any { it.equals(typed, ignoreCase = true) } -> "That field is already listed"
        else -> null
    }
}

/** As [valueProblem], for the added fields that only take numbers. */
internal fun extraProblem(name: String, value: String, photo: Boolean = false): String? {
    val typed = value.trim()
    return when {
        typed.isNotEmpty() && name == "Disc number" && !TRACK_SHAPE.matches(typed) -> "Write a number, such as 1 or 1/2"
        typed.isNotEmpty() && name == "BPM" && !(typed.length <= 4 && typed.all { it in '0'..'9' }) -> "Write a whole number"
        else -> valueProblem(EditField.Extra, typed, photo)
    }
}

private const val MAX_NAME_BYTES = 255

private val TRACK_SHAPE = Regex("""\d{1,4}(/\d{1,4})?""")

/** What is wrong with [value] for [field], or null when it can be saved. [photo] for the fields inside a picture. */
internal fun valueProblem(field: EditField, value: String, photo: Boolean = false): String? {
    val typed = value.trim()
    return when (field) {
        EditField.Name -> when {
            typed.isEmpty() || typed == "." || typed == ".." -> "Type a name"
            typed.any { it in "/\\:*?\"<>|" || it < ' ' } -> "A name can't contain / \\ : * ? \" < > |"
            typed.toByteArray().size > MAX_NAME_BYTES -> "That name is too long"
            else -> null
        }
        EditField.Modified -> if (parseDate(typed) == null) "Write it as $DATE_PATTERN" else null
        EditField.Taken -> if (typed.isNotEmpty() && parseDate(typed) == null) "Write it as $DATE_PATTERN" else null
        EditField.Location ->
            if (typed.isNotEmpty() && parseLocation(typed) == null) "Write it as latitude, longitude, such as 3.1390, 101.6869" else null
        EditField.Year -> if (typed.isNotEmpty() && !(typed.length == 4 && typed.all { it in '0'..'9' })) "Write a year like 2026" else null
        EditField.Track -> if (typed.isNotEmpty() && !TRACK_SHAPE.matches(typed)) "Write a number, such as 3 or 3/12" else null
        EditField.Date -> if (typed.isNotEmpty() && parseDate(typed) == null) "Write it as $DATE_PATTERN" else null
        EditField.Cover -> null
        EditField.Description, EditField.Artist, EditField.Copyright, EditField.Make, EditField.Model,
        EditField.Title, EditField.Album, EditField.AlbumArtist, EditField.Genre,
        EditField.Extra,
        -> when {
            typed.any { it < ' ' && it != '\n' } -> "That has characters that can't be saved"
            // EXIF text is ASCII: anything else would be saved as question marks.
            photo && typed.any { it != '\n' && it !in ' '..'~' } -> "Only English letters, digits and punctuation can be saved here"
            else -> null
        }
    }
}
