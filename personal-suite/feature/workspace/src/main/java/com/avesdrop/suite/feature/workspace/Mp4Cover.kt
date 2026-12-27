package com.avesdrop.suite.feature.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

// Puts a cover picture into an MP4 file, where file managers and galleries look for a thumbnail.
// Plain Kotlin, without anything from Android.

private class Mp4Box(val type: String, val at: Long, val size: Long, val header: Int)

private fun boxAt(file: RandomAccessFile, at: Long, end: Long): Mp4Box {
    file.seek(at)
    var size = file.readInt().toLong() and 0xFFFFFFFFL
    val name = ByteArray(4).also { file.readFully(it) }
    var header = 8
    if (size == 1L) {
        size = file.readLong()
        header = 16
    } else if (size == 0L) {
        size = end - at
    }
    if (size < header || at + size > end) throw IOException("Not a readable MP4 file")
    return Mp4Box(String(name, Charsets.ISO_8859_1), at, size, header)
}

private fun box(type: String, vararg parts: ByteArray): ByteArray {
    val size = 8 + parts.sumOf { it.size }
    val out = ByteArrayOutputStream(size)
    out.write(ByteBuffer.allocate(4).putInt(size).array())
    out.write(type.toByteArray(Charsets.ISO_8859_1))
    parts.forEach { out.write(it) }
    return out.toByteArray()
}

private fun int(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()

/** The box of metadata that holds nothing but the cover, a JPEG. */
private fun coverMeta(jpeg: ByteArray): ByteArray {
    val handler = box("hdlr", int(0), int(0), "mdirappl".toByteArray(), ByteArray(9))
    val data = box("data", int(13), int(0), jpeg)
    return box("meta", int(0), handler, box("ilst", box("covr", data)))
}

/** The inner boxes of [data], which starts after a box header, as (type, start, size). */
private fun children(data: ByteArray): List<Triple<String, Int, Int>> {
    val result = ArrayList<Triple<String, Int, Int>>()
    var at = 0
    while (at + 8 <= data.size) {
        val size = ByteBuffer.wrap(data, at, 4).int
        if (size < 8 || at + size > data.size) break
        result.add(Triple(String(data, at + 4, 4, Charsets.ISO_8859_1), at, size))
        at += size
    }
    return result
}

/** The content of the moov box with the cover added to its user data, replacing metadata that was there. */
private fun withCover(moov: ByteArray, jpeg: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    var userData = ByteArray(0)
    children(moov).forEach { (type, at, size) ->
        if (type == "udta") {
            val inside = moov.copyOfRange(at + 8, at + size)
            val kept = ByteArrayOutputStream()
            children(inside).filter { it.first != "meta" }.forEach { (_, from, length) -> kept.write(inside, from, length) }
            userData = kept.toByteArray()
        } else {
            out.write(moov, at, size)
        }
    }
    out.write(box("udta", userData, coverMeta(jpeg)))
    return out.toByteArray()
}

/** Where the sample data is, is written as positions in the file; move those at or after [from] by [delta]. */
private fun shiftOffsets(data: ByteArray, start: Int, end: Int, from: Long, delta: Long) {
    var at = start
    while (at + 8 <= end) {
        val size = ByteBuffer.wrap(data, at, 4).int
        if (size < 8 || at + size > end) return
        val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
        if (type in listOf("trak", "mdia", "minf", "stbl")) {
            shiftOffsets(data, at + 8, at + size, from, delta)
        } else if (type == "stco" || type == "co64") {
            val wide = type == "co64"
            val count = ByteBuffer.wrap(data, at + 12, 4).int
            for (i in 0 until count) {
                val place = at + 16 + i * if (wide) 8 else 4
                val buffer = ByteBuffer.wrap(data, place, if (wide) 8 else 4)
                val value = if (wide) buffer.long else buffer.int.toLong() and 0xFFFFFFFFL
                if (value >= from) {
                    val moved = ByteBuffer.wrap(data, place, if (wide) 8 else 4)
                    if (wide) moved.putLong(value + delta) else moved.putInt((value + delta).toInt())
                }
            }
        }
        at += size
    }
}

/** Sets [jpeg] as the cover of the MP4 in [file]. The picture and sound are not touched. */
internal fun addCover(file: File, jpeg: ByteArray) {
    var temp: File? = null
    RandomAccessFile(file, "rw").use { source ->
        val end = source.length()
        val boxes = ArrayList<Mp4Box>()
        var at = 0L
        while (at + 8 <= end) {
            val next = boxAt(source, at, end)
            boxes.add(next)
            at += next.size
        }
        val moov = boxes.firstOrNull { it.type == "moov" } ?: throw IOException("Not a readable MP4 file")
        val content = ByteArray((moov.size - moov.header).toInt())
        source.seek(moov.at + moov.header)
        source.readFully(content)
        val changed = withCover(content, jpeg)
        val moovBox = box("moov", changed)
        if (moov.at + moov.size >= end) {
            // At the end, where nothing comes after it to be moved.
            source.setLength(moov.at)
            source.seek(moov.at)
            source.write(moovBox)
            return
        }
        // In front of the data: everything behind it moves, so the positions written inside must too.
        shiftOffsets(moovBox, 8, moovBox.size, moov.at + moov.size, moovBox.size - moov.size)
        val rewritten = File(file.parentFile, "${file.name}.cover")
        temp = rewritten
        rewritten.outputStream().use { out ->
            fun copy(from: Long, length: Long) {
                val buffer = ByteArray(1 shl 16)
                var left = length
                source.seek(from)
                while (left > 0) {
                    val n = source.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) throw IOException("The file ended early")
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
            copy(0, moov.at)
            out.write(moovBox)
            copy(moov.at + moov.size, end - moov.at - moov.size)
        }
    }
    temp?.let { if (!it.renameTo(file)) throw IOException("Couldn't write the cover") }
}
