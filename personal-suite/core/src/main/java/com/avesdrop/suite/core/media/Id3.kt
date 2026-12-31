package com.avesdrop.suite.core.media

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile

/** The ID3 tags of MP3 files: versions 2.3 and 2.4, and the old 128 bytes at the end of the file. */
internal object Id3 {
    private const val PADDING = 1024
    private const val MAX_TAG = 32 * 1024 * 1024

    /** A frame as stored: its data is not looked into unless it is one being read or replaced. */
    private class Frame(val id: String, val status: Int, val format: Int, val data: ByteArray)

    private class Tag(val version: Int, val frames: List<Frame>, val end: Long)

    private fun int(data: ByteArray, at: Int): Int =
        (0..3).fold(0) { total, i -> (total shl 8) or (data[at + i].toInt() and 0xFF) }

    private fun syncsafe(data: ByteArray, at: Int): Int =
        (0..3).fold(0) { total, i -> (total shl 7) or (data[at + i].toInt() and 0x7F) }

    private fun syncsafeBytes(value: Int) = ByteArray(4) { (value ushr (21 - 7 * it) and 0x7F).toByte() }

    private fun intBytes(value: Int) = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

    /** Undoes "unsynchronisation": a zero put after every 0xFF. */
    private fun resync(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            out.write(data[i].toInt())
            if (data[i] == 0xFF.toByte() && i + 1 < data.size && data[i + 1] == 0.toByte()) i++
            i++
        }
        return out.toByteArray()
    }

    private fun isFrameId(data: ByteArray, at: Int): Boolean =
        (at until at + 4).all { val c = data[it].toInt().toChar(); c in 'A'..'Z' || c in '0'..'9' }

    /** Whether a frame could start at [at]: another frame, padding, or the end of the tag. */
    private fun plausible(body: ByteArray, at: Long): Boolean = when {
        at == body.size.toLong() -> true
        at < 0 || at > body.size -> false
        body[at.toInt()] == 0.toByte() -> true
        else -> at + 10 <= body.size && isFrameId(body, at.toInt())
    }

    private fun parse(file: RandomAccessFile): Tag? {
        if (file.length() < 10) return null
        val head = file.bytesAt(0, 10)
        if (String(head, 0, 3, Charsets.ISO_8859_1) != "ID3") return null
        val version = head[3].toInt()
        tagCheck(version == 3 || version == 4) { "This file uses an ID3v2.$version tag, which can't be edited" }
        val flags = head[5].toInt() and 0xFF
        val size = syncsafe(head, 6)
        tagCheck(size in 0..MAX_TAG) { "The tag of this file is too large" }
        var body = file.bytesAt(10, size)
        if (version == 3 && flags and 0x80 != 0) body = resync(body)
        var at = 0
        if (flags and 0x40 != 0 && body.size >= 4) { // an extended header, which is not kept
            at = if (version == 3) int(body, 0) + 4 else syncsafe(body, 0)
            tagCheck(at in 4..body.size) { "The tag of this file is damaged" }
        }
        val frames = ArrayList<Frame>()
        while (at + 10 <= body.size && body[at] != 0.toByte()) {
            tagCheck(isFrameId(body, at)) { "The tag of this file is damaged" }
            val id = String(body, at, 4, Charsets.ISO_8859_1)
            var length = if (version == 3) int(body, at + 4) else syncsafe(body, at + 4)
            // Some programs write plain sizes into 2.4 tags; take whichever leads to another frame.
            if (version == 4 && !plausible(body, at + 10L + length) && plausible(body, at + 10L + int(body, at + 4))) {
                length = int(body, at + 4)
            }
            tagCheck(length >= 0 && at + 10L + length <= body.size) { "The tag of this file is damaged" }
            var format = body[at + 9].toInt() and 0xFF
            // In 2.4 the flag for the whole tag says every frame is unsynchronised.
            if (version == 4 && flags and 0x80 != 0) format = format or 0x02
            frames += Frame(id, body[at + 8].toInt() and 0xFF, format, body.copyOfRange(at + 10, at + 10 + length))
            at += 10 + length
        }
        val footer = if (version == 4 && flags and 0x10 != 0) 10 else 0
        val end = 10L + size + footer
        tagCheck(end <= file.length()) { "The file ends too early" }
        return Tag(version, frames, end)
    }

    /** The content of a frame, or null when it is compressed or encrypted. */
    private fun content(version: Int, frame: Frame): ByteArray? {
        val format = frame.format
        if (version == 3) {
            if (format and 0xC0 != 0) return null
            return if (format and 0x20 != 0) frame.data.drop(1).toByteArray() else frame.data
        }
        if (format and 0x0C != 0) return null
        var data = if (format and 0x02 != 0) resync(frame.data) else frame.data
        if (format and 0x40 != 0 && data.isNotEmpty()) data = data.copyOfRange(1, data.size)
        if (format and 0x01 != 0 && data.size >= 4) data = data.copyOfRange(4, data.size)
        return data
    }

    private fun decode(data: ByteArray, from: Int, encoding: Int): String {
        val charset = when (encoding) {
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        return String(data, from, data.size - from, charset).trimEnd('\u0000')
            .split('\u0000').map { it.removePrefix("\uFEFF") }.filter { it.isNotEmpty() }.joinToString(" / ")
    }

    private fun textOf(version: Int, frames: List<Frame>, id: String): String? {
        val data = frames.firstOrNull { it.id == id }?.let { content(version, it) } ?: return null
        if (data.isEmpty()) return null
        return decode(data, 1, data[0].toInt()).ifEmpty { null }
    }

    /**
     * The two halves of a frame holding a name and a text: TXXX, or with [language] a comment or lyrics. The name is
     * the first half.
     */
    private fun pairOf(data: ByteArray, language: Boolean): Pair<String, String>? {
        val from = if (language) 4 else 1
        if (data.size < from) return null
        val encoding = data[0].toInt()
        val wide = encoding == 1 || encoding == 2
        var end = from
        if (wide) {
            while (end + 1 < data.size && (data[end] != 0.toByte() || data[end + 1] != 0.toByte())) end += 2
        } else {
            while (end < data.size && data[end] != 0.toByte()) end++
        }
        if (end >= data.size) return null
        val name = decode(data.copyOfRange(0, end), from, encoding)
        val text = minOf(data.size, end + if (wide) 2 else 1)
        return name to decode(data, text, encoding)
    }

    private fun commentOf(version: Int, frames: List<Frame>, id: String): String? =
        frames.filter { it.id == id }.mapNotNull { content(version, it) }.mapNotNull { pairOf(it, language = true) }
            // A comment with a name of its own belongs to some program; the nameless one is the user's.
            .firstOrNull { id == "USLT" || it.first.isEmpty() }?.second?.ifEmpty { null }

    private fun extrasOf(version: Int, frames: List<Frame>): Map<String, String> {
        val extras = LinkedHashMap<String, String>()
        for (known in TagKind.Mp3.extras) {
            val value = if (known.frame == "COMM" || known.frame == "USLT") {
                commentOf(version, frames, known.frame)
            } else {
                textOf(version, frames, known.frame)
            }
            if (value != null) extras[known.name] = value
        }
        frames.filter { it.id == "TXXX" }.mapNotNull { content(version, it) }.mapNotNull { pairOf(it, language = false) }
            .forEach { (name, value) -> if (name.isNotBlank() && value.isNotEmpty()) extras.putIfAbsent(name, value) }
        return extras
    }

    private fun pictureOf(version: Int, frames: List<Frame>): ByteArray? {
        val pictures = frames.filter { it.id == "APIC" }.mapNotNull { content(version, it) }.mapNotNull { data ->
            var at = 1
            while (at < data.size && data[at] != 0.toByte()) at++
            at++
            if (at >= data.size) return@mapNotNull null
            val type = data[at].toInt()
            at++
            if (data[0].toInt() == 1 || data[0].toInt() == 2) {
                while (at + 1 < data.size && (data[at] != 0.toByte() || data[at + 1] != 0.toByte())) at += 2
                at += 2
            } else {
                while (at < data.size && data[at] != 0.toByte()) at++
                at++
            }
            if (at >= data.size) null else type to data.copyOfRange(at, data.size)
        }
        return (pictures.firstOrNull { it.first == 3 } ?: pictures.firstOrNull())?.second
    }

    /** The 128 bytes some files end with, or null. */
    private fun oldTag(file: RandomAccessFile): ByteArray? {
        if (file.length() < 128) return null
        val data = file.bytesAt(file.length() - 128, 128)
        return data.takeIf { String(it, 0, 3, Charsets.ISO_8859_1) == "TAG" }
    }

    private fun oldValues(data: ByteArray): Map<String, String> {
        fun text(from: Int, length: Int) =
            String(data, from, length, Charsets.ISO_8859_1).substringBefore('\u0000').trim()
        val numbered = data[125] == 0.toByte() && data[126] != 0.toByte()
        return mapOf(
            "TIT2" to text(3, 30),
            "TPE1" to text(33, 30),
            "TALB" to text(63, 30),
            "TYER" to text(93, 4),
            "COMM" to text(97, if (numbered) 28 else 30),
            "TRCK" to if (numbered) (data[126].toInt() and 0xFF).toString() else "",
            "TCON" to (data[127].toInt() and 0xFF).let { if (it == 255) "" else "($it)" },
        ).filterValues { it.isNotEmpty() }
    }

    private val TEXT_IDS = mapOf(
        EditField.Title to "TIT2",
        EditField.Artist to "TPE1",
        EditField.Album to "TALB",
        EditField.AlbumArtist to "TPE2",
        EditField.Genre to "TCON",
        EditField.Track to "TRCK",
    )

    private fun checkAudio(file: RandomAccessFile, at: Long) {
        // Padding of zeros may come before the first frame of sound.
        val data = file.bytesAt(at, minOf(4096L, file.length() - at).toInt())
        val first = data.indexOfFirst { it != 0.toByte() }
        tagCheck(first >= 0 && first + 1 < data.size && data[first] == 0xFF.toByte() && data[first + 1].toInt() and 0xE0 == 0xE0) {
            "This doesn't look like an MP3 file"
        }
    }

    fun read(file: RandomAccessFile): Tags {
        val tag = parse(file)
        val values = HashMap<EditField, String>()
        if (tag == null) {
            checkAudio(file, 0)
            val old = oldTag(file)?.let(::oldValues).orEmpty()
            TEXT_IDS.forEach { (field, id) -> old[id]?.let { values[field] = it } }
            old["TYER"]?.let { values[EditField.Year] = it }
            return Tags(values)
        }
        TEXT_IDS.forEach { (field, id) -> textOf(tag.version, tag.frames, id)?.let { values[field] = it } }
        val year = textOf(tag.version, tag.frames, if (tag.version == 4) "TDRC" else "TYER")
            ?: textOf(tag.version, tag.frames, if (tag.version == 4) "TYER" else "TDRC")
        year?.let { values[EditField.Year] = it.take(4) }
        return Tags(values, pictureOf(tag.version, tag.frames), extrasOf(tag.version, tag.frames))
    }

    private fun textFrame(version: Int, id: String, value: String): Frame {
        // 2.4 knows UTF-8; 2.3 only UTF-16 with a byte order mark.
        val data = if (version == 4) {
            byteArrayOf(3) + value.toByteArray(Charsets.UTF_8)
        } else {
            byteArrayOf(1, 0xFF.toByte(), 0xFE.toByte()) + value.toByteArray(Charsets.UTF_16LE)
        }
        return Frame(id, 0, 0, data)
    }

    private fun commentFrame(version: Int, value: String, id: String = "COMM"): Frame {
        val data = if (version == 4) {
            byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(0) + value.toByteArray(Charsets.UTF_8)
        } else {
            val mark = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            byteArrayOf(1) + "eng".toByteArray() + mark + byteArrayOf(0, 0) + mark + value.toByteArray(Charsets.UTF_16LE)
        }
        return Frame(id, 0, 0, data)
    }

    private fun ownFrame(version: Int, name: String, value: String): Frame {
        val data = if (version == 4) {
            byteArrayOf(3) + name.toByteArray(Charsets.UTF_8) + byteArrayOf(0) + value.toByteArray(Charsets.UTF_8)
        } else {
            val mark = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            byteArrayOf(1) + mark + name.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0) + mark + value.toByteArray(Charsets.UTF_16LE)
        }
        return Frame("TXXX", 0, 0, data)
    }

    private fun changeExtra(version: Int, frames: MutableList<Frame>, name: String, value: String) {
        val known = TagKind.Mp3.extra(name)
        fun named(frame: Frame) = content(version, frame)?.let { pairOf(it, language = frame.id != "TXXX") }?.first
        when (known?.frame) {
            null -> frames.removeAll { it.id == "TXXX" && named(it).equals(name, ignoreCase = true) }
            "COMM" -> frames.removeAll { it.id == "COMM" && named(it).isNullOrEmpty() }
            else -> frames.removeAll { it.id == known.frame }
        }
        if (value.isEmpty()) return
        frames += when (known?.frame) {
            null -> ownFrame(version, name, value)
            "COMM", "USLT" -> commentFrame(version, value, known.frame)
            else -> textFrame(version, known.frame, value)
        }
    }

    private fun pictureFrame(picture: ByteArray): Frame {
        val mime = requireNotNull(coverMime(picture))
        // Latin-1 text, the mime type, "front cover", an empty description.
        val data = byteArrayOf(0) + mime.toByteArray() + byteArrayOf(0, 3, 0) + picture
        return Frame("APIC", 0, 0, data)
    }

    fun rewrite(file: RandomAccessFile, field: EditField, value: String, cover: ByteArray?, name: String): List<Part> {
        val tag = parse(file)
        val audioStart = tag?.end ?: 0L
        checkAudio(file, audioStart)
        val old = oldTag(file)
        val version = tag?.version ?: 3
        // With no newer tag, what the old one says moves into the new one before the old one is dropped.
        val frames = tag?.frames?.toMutableList() ?: old?.let(::oldValues).orEmpty().map { (id, text) ->
            if (id == "COMM") commentFrame(3, text) else textFrame(3, id, text)
        }.toMutableList()
        when (field) {
            EditField.Extra -> changeExtra(version, frames, name, value)
            EditField.Cover -> {
                frames.removeAll { it.id == "APIC" }
                if (cover != null) frames += pictureFrame(cover)
            }
            EditField.Year -> {
                frames.removeAll { it.id == "TYER" || it.id == "TDRC" }
                if (value.isNotEmpty()) frames += textFrame(version, if (version == 4) "TDRC" else "TYER", value)
            }
            else -> {
                val id = requireNotNull(TEXT_IDS[field])
                frames.removeAll { it.id == id }
                if (value.isNotEmpty()) frames += textFrame(version, id, value)
            }
        }
        val body = ByteArrayOutputStream()
        for (frame in frames) {
            body.write(frame.id.toByteArray(Charsets.ISO_8859_1))
            body.write(if (version == 4) syncsafeBytes(frame.data.size) else intBytes(frame.data.size))
            body.write(frame.status)
            body.write(frame.format)
            body.write(frame.data)
        }
        body.write(ByteArray(PADDING))
        tagCheck(body.size() <= MAX_TAG) { "The tag would be too large" }
        val header = "ID3".toByteArray() + byteArrayOf(version.toByte(), 0, 0) + syncsafeBytes(body.size())
        val audioEnd = file.length() - if (old != null) 128 else 0
        return listOf(Part.Bytes(header), Part.Bytes(body.toByteArray()), Part.Copy(audioStart, audioEnd - audioStart))
    }
}
