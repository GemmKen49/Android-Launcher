package com.avesdrop.suite.core.media

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile

/** The comments and pictures among the blocks at the start of a FLAC file. */
internal object FlacTags {
    private const val PADDING_BLOCK = 1
    private const val COMMENT_BLOCK = 4
    private const val PICTURE_BLOCK = 6
    private const val PADDING = 4096
    private const val MAX_BLOCK = 0xFFFFFF
    private const val PICTURE_COMMENT = "METADATA_BLOCK_PICTURE"

    private class Block(val type: Int, val data: ByteArray)

    /** [start] is where "fLaC" is (some files have an ID3 tag before it), [audio] where the sound begins. */
    private class Layout(val start: Long, val blocks: List<Block>, val audio: Long)

    private class Comments(val vendor: ByteArray, val entries: List<String>)

    private fun parse(file: RandomAccessFile): Layout {
        var start = 0L
        if (file.length() >= 10) {
            val head = file.bytesAt(0, 10)
            if (String(head, 0, 3, Charsets.ISO_8859_1) == "ID3") {
                start = 10L + (6..9).fold(0L) { total, i -> (total shl 7) or (head[i].toLong() and 0x7F) }
                if (head[5].toInt() and 0x10 != 0) start += 10
            }
        }
        tagCheck(String(file.bytesAt(start, 4), Charsets.ISO_8859_1) == "fLaC") { "This doesn't look like a FLAC file" }
        var at = start + 4
        val blocks = ArrayList<Block>()
        do {
            val head = file.bytesAt(at, 4)
            val length = (1..3).fold(0) { total, i -> (total shl 8) or (head[i].toInt() and 0xFF) }
            blocks += Block(head[0].toInt() and 0x7F, file.bytesAt(at + 4, length))
            at += 4 + length
            val last = head[0].toInt() and 0x80 != 0
        } while (!last)
        tagCheck(blocks.first().type == 0) { "This FLAC file is damaged" }
        return Layout(start, blocks, at)
    }

    private fun comments(block: Block?): Comments {
        if (block == null) return Comments("Suite".toByteArray(), emptyList())
        val data = block.data
        var at = 0
        fun number(): Int {
            tagCheck(at + 4 <= data.size) { "The comments of this file are damaged" }
            val value = (3 downTo 0).fold(0) { total, i -> (total shl 8) or (data[at + i].toInt() and 0xFF) }
            at += 4
            return value
        }
        fun bytes(): ByteArray {
            val length = number()
            tagCheck(length >= 0 && length <= data.size - at) { "The comments of this file are damaged" }
            return data.copyOfRange(at, at + length).also { at += length }
        }
        val vendor = bytes()
        val count = number()
        val entries = ArrayList<String>()
        repeat(count) { entries += String(bytes(), Charsets.UTF_8) }
        return Comments(vendor, entries)
    }

    private val KEYS = mapOf(
        EditField.Title to listOf("TITLE"),
        EditField.Artist to listOf("ARTIST"),
        EditField.Album to listOf("ALBUM"),
        EditField.AlbumArtist to listOf("ALBUMARTIST", "ALBUM ARTIST"),
        EditField.Year to listOf("DATE", "YEAR"),
        EditField.Genre to listOf("GENRE"),
        EditField.Track to listOf("TRACKNUMBER"),
    )

    private fun keyOf(entry: String) = entry.substringBefore('=').uppercase()

    private fun picture(block: Block): Pair<Int, ByteArray>? {
        val data = block.data
        var at = 0
        fun number(): Int {
            if (at + 4 > data.size) return -1
            val value = (0..3).fold(0) { total, i -> (total shl 8) or (data[at + i].toInt() and 0xFF) }
            at += 4
            return value
        }
        fun skip(length: Int): Boolean {
            if (length < 0 || length > data.size - at) return false
            at += length
            return true
        }
        val type = number()
        if (!skip(number()) || !skip(number()) || !skip(16)) return null
        val length = number()
        if (length <= 0 || length > data.size - at) return null
        return type to data.copyOfRange(at, at + length)
    }

    fun read(file: RandomAccessFile): Tags {
        val layout = parse(file)
        val entries = comments(layout.blocks.firstOrNull { it.type == COMMENT_BLOCK }).entries
        val values = HashMap<EditField, String>()
        KEYS.forEach { (field, keys) ->
            val found = keys.firstNotNullOfOrNull { key ->
                entries.filter { keyOf(it) == key }.map { it.substringAfter('=', "") }.filter { it.isNotBlank() }
                    .joinToString(" / ").ifEmpty { null }
            }
            if (found != null) values[field] = if (field == EditField.Year) found.take(4) else found
        }
        val pictures = layout.blocks.filter { it.type == PICTURE_BLOCK }.mapNotNull(::picture)
        val cover = (pictures.firstOrNull { it.first == 3 } ?: pictures.firstOrNull())?.second
        return Tags(values, cover, extras(entries))
    }

    private fun valuesOf(entries: List<String>, key: String): String? =
        entries.filter { keyOf(it) == key }.map { it.substringAfter('=', "") }.filter { it.isNotBlank() }
            .joinToString(" / ").ifEmpty { null }

    private fun extras(entries: List<String>): Map<String, String> {
        val extras = LinkedHashMap<String, String>()
        val used = (KEYS.values.flatten() + PICTURE_COMMENT + "COVERART").toMutableSet()
        for (known in TagKind.Flac.extras) {
            used += known.vorbis
            known.vorbis.firstNotNullOfOrNull { valuesOf(entries, it) }?.let { extras[known.name] = it }
        }
        entries.filter { '=' in it && keyOf(it) !in used }.distinctBy(::keyOf).forEach { entry ->
            valuesOf(entries, keyOf(entry))?.let { extras[entry.substringBefore('=')] = it }
        }
        return extras
    }

    private fun pictureBlock(picture: ByteArray): Block {
        val mime = requireNotNull(coverMime(picture)).toByteArray()
        val out = ByteArrayOutputStream()
        fun number(value: Int) = repeat(4) { out.write(value ushr (24 - 8 * it)) }
        number(3) // front cover
        number(mime.size)
        out.write(mime)
        number(0) // no description
        repeat(4) { number(0) } // width, height, depth and colours: not stated
        number(picture.size)
        out.write(picture)
        return Block(PICTURE_BLOCK, out.toByteArray())
    }

    private fun commentBlock(comments: Comments): Block {
        val out = ByteArrayOutputStream()
        fun text(data: ByteArray) {
            repeat(4) { out.write(data.size ushr (8 * it)) }
            out.write(data)
        }
        text(comments.vendor)
        repeat(4) { out.write(comments.entries.size ushr (8 * it)) }
        comments.entries.forEach { text(it.toByteArray(Charsets.UTF_8)) }
        return Block(COMMENT_BLOCK, out.toByteArray())
    }

    fun rewrite(file: RandomAccessFile, field: EditField, value: String, cover: ByteArray?, name: String): List<Part> {
        val layout = parse(file)
        val old = comments(layout.blocks.firstOrNull { it.type == COMMENT_BLOCK })
        var entries = old.entries
        val kept = layout.blocks.filter {
            it.type != PADDING_BLOCK && it.type != COMMENT_BLOCK && !(field == EditField.Cover && it.type == PICTURE_BLOCK)
        }
        val added = ArrayList<Block>()
        if (field == EditField.Cover) {
            entries = entries.filter { keyOf(it) != PICTURE_COMMENT && keyOf(it) != "COVERART" }
            if (cover != null) added += pictureBlock(cover)
        } else {
            val keys = if (field == EditField.Extra) {
                TagKind.Flac.extra(name)?.vorbis ?: listOf(name.uppercase())
            } else {
                requireNotNull(KEYS[field])
            }
            entries = entries.filter { keyOf(it) !in keys }
            // One of the user's own fields keeps the capitals it was typed with.
            val written = if (field == EditField.Extra && TagKind.Flac.extra(name) == null) name else keys.first()
            if (value.isNotEmpty()) entries = entries + "$written=$value"
        }
        val blocks = kept + commentBlock(Comments(old.vendor, entries)) + added + Block(PADDING_BLOCK, ByteArray(PADDING))
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray())
        blocks.forEachIndexed { index, block ->
            tagCheck(block.data.size <= MAX_BLOCK) { "That is too large for a FLAC file" }
            out.write(block.type or if (index == blocks.lastIndex) 0x80 else 0)
            repeat(3) { out.write(block.data.size ushr (16 - 8 * it)) }
            out.write(block.data)
        }
        return listOf(
            Part.Copy(0, layout.start),
            Part.Bytes(out.toByteArray()),
            Part.Copy(layout.audio, file.length() - layout.audio),
        )
    }
}
