package com.avesdrop.suite.core.media

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

// The tags inside music and video files: reading them, and writing a changed copy of a file. Plain Kotlin.

private val AUDIO_FIELDS = listOf(
    EditField.Title, EditField.Artist, EditField.Album, EditField.AlbumArtist,
    EditField.Year, EditField.Genre, EditField.Track, EditField.Cover,
)
private val VIDEO_FIELDS = listOf(EditField.Title, EditField.Artist, EditField.Date, EditField.Description, EditField.Location)

/** A kind of file whose tags can be changed, and the [fields] it has. */
internal enum class TagKind(val fields: List<EditField>) {
    Mp3(AUDIO_FIELDS), Flac(AUDIO_FIELDS), M4a(AUDIO_FIELDS), Video(VIDEO_FIELDS)
}

internal fun tagKindOf(name: String): TagKind? = when (name.substringAfterLast('.', "").lowercase()) {
    "mp3" -> TagKind.Mp3
    "flac" -> TagKind.Flac
    "m4a" -> TagKind.M4a
    "mp4", "mov" -> TagKind.Video
    else -> null
}

/** What a file says about itself. A field it doesn't have is not in [values]. */
internal class Tags(val values: Map<EditField, String> = emptyMap(), val cover: ByteArray? = null)

/** The file is damaged or of a sort that isn't handled; the message says which, for the user. */
internal class TagException(message: String) : IOException(message)

internal fun tagCheck(ok: Boolean, message: () -> String) {
    if (!ok) throw TagException(message())
}

/** A piece of a file being written: new bytes, a stretch of the original, or nothing but zeros. */
internal sealed class Part {
    class Bytes(val data: ByteArray) : Part()
    class Copy(val from: Long, val length: Long) : Part()
    class Zeros(val length: Long) : Part()
}

internal fun RandomAccessFile.bytesAt(at: Long, length: Int): ByteArray {
    tagCheck(at >= 0 && length >= 0 && at + length <= length()) { "The file ends too early" }
    val data = ByteArray(length)
    seek(at)
    readFully(data)
    return data
}

private const val BLOCK = 1 shl 16

private fun RandomAccessFile.emit(parts: List<Part>, out: OutputStream) {
    val buffer = ByteArray(BLOCK)
    for (part in parts) {
        when (part) {
            is Part.Bytes -> out.write(part.data)
            is Part.Copy -> {
                seek(part.from)
                var left = part.length
                while (left > 0) {
                    val count = minOf(left, BLOCK.toLong()).toInt()
                    readFully(buffer, 0, count)
                    out.write(buffer, 0, count)
                    left -= count
                }
            }
            is Part.Zeros -> {
                buffer.fill(0)
                var left = part.length
                while (left > 0) {
                    val count = minOf(left, BLOCK.toLong()).toInt()
                    out.write(buffer, 0, count)
                    left -= count
                }
            }
        }
    }
}

/** The picture type of [data], or null when it is neither JPEG nor PNG. */
internal fun coverMime(data: ByteArray): String? = when {
    data.size > 3 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() -> "image/jpeg"
    data.size > 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() && data[2] == 'N'.code.toByte() -> "image/png"
    else -> null
}

/** Throws [TagException] when the file isn't what its name says, or can't be understood. */
internal fun readTags(file: File): Tags {
    val kind = tagKindOf(file.name) ?: throw TagException("This kind of file has no editable tags")
    return RandomAccessFile(file, "r").use {
        when (kind) {
            TagKind.Mp3 -> Id3.read(it)
            TagKind.Flac -> FlacTags.read(it)
            TagKind.M4a, TagKind.Video -> Mp4Tags.read(it, kind)
        }
    }
}

/**
 * Writes [source] to [target] with one [field] changed to [value], empty removing it. For [EditField.Cover] the
 * picture is [cover], null removing it. The sound and pictures themselves are copied untouched.
 */
internal fun writeTags(source: File, target: File, field: EditField, value: String, cover: ByteArray? = null) {
    val kind = tagKindOf(source.name) ?: throw TagException("This kind of file has no editable tags")
    tagCheck(field in kind.fields) { "This kind of file has no such field" }
    tagCheck(cover == null || coverMime(cover) != null) { "A cover has to be a JPEG or PNG picture" }
    RandomAccessFile(source, "r").use { input ->
        val parts = when (kind) {
            TagKind.Mp3 -> Id3.rewrite(input, field, value.trim(), cover)
            TagKind.Flac -> FlacTags.rewrite(input, field, value.trim(), cover)
            TagKind.M4a, TagKind.Video -> Mp4Tags.rewrite(input, kind, field, value.trim(), cover)
        }
        target.outputStream().buffered().use { input.emit(parts, it) }
    }
}
