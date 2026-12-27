package com.avesdrop.suite.feature.gallery

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

// Animated GIF, APNG and WebP, frame by frame. Plain Kotlin, without anything from Android.

/** The pixels of a still PNG or WebP picture given as a whole file, as ARGB with its width; null when it can't be read. */
internal typealias StillDecoder = (ByteArray) -> Pair<IntArray, Int>?

/** What a frame leaves behind for the next one. */
private const val KEEP = 0
private const val CLEAR = 1
private const val RESTORE = 2

private class Frame(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val delayMs: Int,
    val after: Int,
    val replace: Boolean, // see-through pixels overwrite what is below instead of letting it show
    val pixels: () -> IntArray?,
)

/** Very short delays are written by programs that expect them to be slowed down; browsers do the same. */
private fun delay(ms: Int): Int = if (ms < 20) 100 else ms

internal class Animation private constructor(
    val kind: String,
    val width: Int,
    val height: Int,
    private val frames: List<Frame>,
) {
    val count: Int get() = frames.size

    /** When each frame starts, in milliseconds. */
    val starts: LongArray = LongArray(frames.size).also { starts ->
        for (i in 1 until frames.size) starts[i] = starts[i - 1] + frames[i - 1].delayMs
    }
    val durationMs: Long = starts.last() + frames.last().delayMs

    private val canvas = IntArray(width * height)
    private var shown = -1
    private var before: IntArray? = null

    fun frameAt(timeMs: Long): Int {
        val found = starts.binarySearch(timeMs.coerceIn(0, durationMs - 1))
        return if (found >= 0) found else -found - 2
    }

    /**
     * The whole picture as it looks at frame [index], as ARGB. Frames build on one another, so going back starts over.
     * The array is reused by the next call. Use from one thread at a time.
     */
    fun picture(index: Int): IntArray {
        if (index < shown) {
            shown = -1
            canvas.fill(0)
            before = null
        }
        while (shown < index) {
            if (shown >= 0) leave(frames[shown])
            draw(frames[++shown])
        }
        return canvas
    }

    private inline fun each(frame: Frame, action: (at: Int, from: Int) -> Unit) {
        for (row in 0 until frame.height) {
            val y = frame.y + row
            if (y >= height) break
            for (column in 0 until frame.width) {
                val x = frame.x + column
                if (x >= width) break
                action(y * width + x, row * frame.width + column)
            }
        }
    }

    private fun leave(frame: Frame) {
        if (frame.after == CLEAR) {
            each(frame) { at, _ -> canvas[at] = 0 }
        } else if (frame.after == RESTORE) {
            val saved = before
            if (saved == null) each(frame) { at, _ -> canvas[at] = 0 } else saved.copyInto(canvas)
        }
    }

    private fun draw(frame: Frame) {
        before = if (frame.after == RESTORE && shown > 0) canvas.copyOf() else null
        val pixels = frame.pixels() ?: return
        if (pixels.size < frame.width * frame.height) return
        each(frame) { at, from ->
            val over = pixels[from]
            val alpha = over ushr 24
            if (frame.replace || alpha == 255) {
                canvas[at] = over
            } else if (alpha > 0) {
                canvas[at] = blend(over, canvas[at])
            }
        }
    }

    private fun blend(over: Int, under: Int): Int {
        val a = over ushr 24
        val b = (under ushr 24) * (255 - a) / 255
        val out = a + b
        if (out == 0) return 0
        fun channel(shift: Int) = ((over shr shift and 255) * a + (under shr shift and 255) * b) / out
        return (out shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    companion object {
        /** The animation in [data], or null when it is not one (a single picture is not) or can't be read. */
        fun read(data: ByteArray, still: StillDecoder): Animation? = runCatching {
            when {
                data.startsWith("GIF8") -> gif(data)
                data.size > 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() -> apng(data, still)
                data.startsWith("RIFF") -> webp(data, still)
                else -> null
            }
        }.getOrNull()

        private fun ByteArray.startsWith(text: String): Boolean =
            size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }

        private fun of(kind: String, width: Int, height: Int, frames: List<Frame>): Animation? {
            // Past this the pictures would not fit in memory.
            if (frames.size < 2 || width <= 0 || height <= 0 || width.toLong() * height > 16_000_000) return null
            return Animation(kind, width, height, frames)
        }

        private fun ByteArray.u8(at: Int): Int = this[at].toInt() and 255
        private fun ByteArray.le16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
        private fun ByteArray.le24(at: Int): Int = le16(at) or (u8(at + 2) shl 16)
        private fun ByteArray.le32(at: Int): Int = le16(at) or (le16(at + 2) shl 16)
        private fun ByteArray.be16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
        private fun ByteArray.be32(at: Int): Int = (be16(at) shl 16) or be16(at + 2)

        // GIF

        private fun gif(data: ByteArray): Animation? {
            val width = data.le16(6)
            val height = data.le16(8)
            var at = 13
            fun table(packed: Int): IntArray? {
                if (packed and 0x80 == 0) return null
                val size = 2 shl (packed and 7)
                val colors = IntArray(size) {
                    (0xFF shl 24) or (data.u8(at + 3 * it) shl 16) or (data.u8(at + 3 * it + 1) shl 8) or data.u8(at + 3 * it + 2)
                }
                at += 3 * size
                return colors
            }
            fun skip() {
                while (at < data.size && data.u8(at) != 0) at += data.u8(at) + 1
                at++
            }
            val global = table(data.u8(10))
            val frames = ArrayList<Frame>()
            var delayMs = 0
            var after = KEEP
            var clear = -1
            while (at < data.size) {
                val block = data.u8(at++)
                if (block == 0x21) {
                    val label = data.u8(at++)
                    if (label == 0xF9 && data.u8(at) >= 4) {
                        val packed = data.u8(at + 1)
                        delayMs = data.le16(at + 2) * 10
                        clear = if (packed and 1 != 0) data.u8(at + 4) else -1
                        after = when (packed shr 2 and 7) {
                            2 -> CLEAR
                            3 -> RESTORE
                            else -> KEEP
                        }
                    }
                    skip()
                } else if (block == 0x2C) {
                    val x = data.le16(at)
                    val y = data.le16(at + 2)
                    val w = data.le16(at + 4)
                    val h = data.le16(at + 6)
                    val packed = data.u8(at + 8)
                    at += 9
                    val colors = table(packed) ?: global ?: return null
                    val start = at
                    at++ // the smallest code size
                    skip()
                    val interlaced = packed and 0x40 != 0
                    val transparent = clear
                    frames.add(
                        Frame(x, y, w, h, delay(delayMs), after, false) {
                            gifPixels(data, start, w, h, colors, transparent, interlaced)
                        },
                    )
                    delayMs = 0
                    after = KEEP
                    clear = -1
                } else {
                    break
                }
            }
            return of("GIF", width, height, frames)
        }

        /** Unpacks the LZW data at [start]. */
        private fun gifPixels(
            data: ByteArray,
            start: Int,
            width: Int,
            height: Int,
            colors: IntArray,
            transparent: Int,
            interlaced: Boolean,
        ): IntArray {
            val indexes = ByteArray(width * height)
            val minimum = data.u8(start)
            val end = 1 shl minimum
            var at = start + 1
            var blockLeft = 0
            var bits = 0
            var bitCount = 0
            val prefix = IntArray(4096)
            val suffix = ByteArray(4096)
            val stack = ByteArray(4097)
            var size = minimum + 1
            var next = end + 2
            var previous = -1
            var first = 0
            var written = 0
            while (written < indexes.size) {
                while (bitCount < size) {
                    if (blockLeft == 0) {
                        if (at >= data.size) return colored(indexes, width, height, colors, transparent, interlaced)
                        blockLeft = data.u8(at++)
                        if (blockLeft == 0) return colored(indexes, width, height, colors, transparent, interlaced)
                    }
                    if (at >= data.size) return colored(indexes, width, height, colors, transparent, interlaced)
                    bits = bits or (data.u8(at++) shl bitCount)
                    bitCount += 8
                    blockLeft--
                }
                var code = bits and ((1 shl size) - 1)
                bits = bits ushr size
                bitCount -= size
                if (code == end) {
                    size = minimum + 1
                    next = end + 2
                    previous = -1
                    continue
                }
                if (code == end + 1 || code > next || (previous < 0 && code >= end)) break
                val incoming = code
                var depth = 0
                if (code == next) { // the code being defined right now
                    stack[depth++] = first.toByte()
                    code = previous
                }
                while (code >= end) {
                    stack[depth++] = suffix[code]
                    code = prefix[code]
                }
                first = code
                stack[depth++] = code.toByte()
                while (depth > 0 && written < indexes.size) indexes[written++] = stack[--depth]
                if (previous >= 0 && next < 4096) {
                    prefix[next] = previous
                    suffix[next] = first.toByte()
                    next++
                    if (next == (1 shl size) && size < 12) size++
                }
                previous = incoming
            }
            return colored(indexes, width, height, colors, transparent, interlaced)
        }

        private fun colored(
            indexes: ByteArray,
            width: Int,
            height: Int,
            colors: IntArray,
            transparent: Int,
            interlaced: Boolean,
        ): IntArray {
            val out = IntArray(width * height)
            // An interlaced picture stores every 8th row first, then fills the gaps.
            val rows = if (!interlaced) {
                IntArray(height) { it }
            } else {
                listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)
                    .flatMap { (from, step) -> (from until height step step).toList() }
                    .toIntArray()
            }
            for (stored in 0 until height) {
                val row = rows[stored]
                for (column in 0 until width) {
                    val index = indexes[stored * width + column].toInt() and 255
                    out[row * width + column] = if (index == transparent || index >= colors.size) 0 else colors[index]
                }
            }
            return out
        }

        // APNG

        private class Part(val x: Int, val y: Int, val w: Int, val h: Int, val ms: Int, val after: Int, val replace: Boolean) {
            val data = ByteArrayOutputStream()
        }

        private fun chunk(out: ByteArrayOutputStream, type: String, body: ByteArray) {
            fun int(v: Int) = out.write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
            val name = type.toByteArray(Charsets.ISO_8859_1)
            int(body.size)
            out.write(name)
            out.write(body)
            val crc = CRC32()
            crc.update(name)
            crc.update(body)
            int(crc.value.toInt())
        }

        private fun apng(data: ByteArray, still: StillDecoder): Animation? {
            var at = 8
            var header = ByteArray(0)
            var animated = false
            val shared = ByteArrayOutputStream() // palette and the like, which every frame needs
            val parts = ArrayList<Part>()
            var part: Part? = null
            while (at + 8 <= data.size) {
                val length = data.be32(at)
                if (length < 0 || at + 12 + length > data.size) break
                val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
                val from = at + 8
                when (type) {
                    "IHDR" -> header = data.copyOfRange(from, from + length)
                    "acTL" -> animated = true
                    "PLTE", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP" ->
                        chunk(shared, type, data.copyOfRange(from, from + length))
                    "fcTL" -> {
                        val den = data.be16(from + 22).let { if (it == 0) 100 else it }
                        part = Part(
                            x = data.be32(from + 12), y = data.be32(from + 16),
                            w = data.be32(from + 4), h = data.be32(from + 8),
                            ms = data.be16(from + 20) * 1000 / den,
                            after = data.u8(from + 24).coerceIn(KEEP, RESTORE),
                            replace = data.u8(from + 25) == 0,
                        ).also { parts.add(it) }
                    }
                    // A picture before the first fcTL is only for programs that can't animate.
                    "IDAT" -> part?.data?.write(data, from, length)
                    "fdAT" -> part?.data?.write(data, from + 4, length - 4)
                    "IEND" -> break
                }
                at += 12 + length
            }
            if (!animated || header.size < 13) return null
            val frames = parts.filter { it.data.size() > 0 }.map { p ->
                Frame(p.x, p.y, p.w, p.h, delay(p.ms), p.after, p.replace) {
                    val own = header.copyOf()
                    for (i in 0..3) {
                        own[i] = (p.w ushr (24 - 8 * i)).toByte()
                        own[4 + i] = (p.h ushr (24 - 8 * i)).toByte()
                    }
                    val png = ByteArrayOutputStream()
                    png.write(data, 0, 8)
                    chunk(png, "IHDR", own)
                    png.write(shared.toByteArray())
                    chunk(png, "IDAT", p.data.toByteArray())
                    chunk(png, "IEND", ByteArray(0))
                    still(png.toByteArray())?.first
                }
            }
            return of("APNG", header.be32(0), header.be32(4), frames)
        }

        // WebP

        private fun riffChunk(out: ByteArrayOutputStream, type: String, body: ByteArray, from: Int, length: Int) {
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            for (i in 0..3) out.write(length shr (8 * i))
            out.write(body, from, length)
            if (length % 2 != 0) out.write(0)
        }

        /** The frame between [from] and [end] as a WebP file of its own. */
        private fun webpStill(data: ByteArray, from: Int, end: Int, width: Int, height: Int): ByteArray {
            val body = ByteArrayOutputStream()
            var at = from
            var alpha = false
            val chunks = ArrayList<Triple<String, Int, Int>>()
            while (at + 8 <= end) {
                val type = String(data, at, 4, Charsets.ISO_8859_1)
                val length = data.le32(at + 4)
                if (length < 0 || at + 8 + length > end) break
                if (type == "ALPH") alpha = true
                chunks.add(Triple(type, at + 8, length))
                at += 8 + length + length % 2
            }
            if (alpha) {
                val info = ByteArray(10)
                info[0] = 0x10
                for (i in 0..2) {
                    info[4 + i] = ((width - 1) shr (8 * i)).toByte()
                    info[7 + i] = ((height - 1) shr (8 * i)).toByte()
                }
                riffChunk(body, "VP8X", info, 0, info.size)
            }
            chunks.forEach { (type, start, length) -> riffChunk(body, type, data, start, length) }
            val inside = body.toByteArray()
            val file = ByteArrayOutputStream()
            file.write("RIFF".toByteArray())
            for (i in 0..3) file.write((inside.size + 4) shr (8 * i))
            file.write("WEBP".toByteArray())
            file.write(inside)
            return file.toByteArray()
        }

        private fun webp(data: ByteArray, still: StillDecoder): Animation? {
            var at = 12
            var width = 0
            var height = 0
            val frames = ArrayList<Frame>()
            while (at + 8 <= data.size) {
                val type = String(data, at, 4, Charsets.ISO_8859_1)
                val length = data.le32(at + 4)
                if (length < 0 || at + 8 + length > data.size) break
                val from = at + 8
                if (type == "VP8X") {
                    width = data.le24(from + 4) + 1
                    height = data.le24(from + 7) + 1
                } else if (type == "ANMF" && length > 16) {
                    val w = data.le24(from + 6) + 1
                    val h = data.le24(from + 9) + 1
                    val flags = data.u8(from + 15)
                    val end = from + length
                    frames.add(
                        Frame(
                            data.le24(from) * 2, data.le24(from + 3) * 2, w, h, delay(data.le24(from + 12)),
                            if (flags and 1 != 0) CLEAR else KEEP, flags and 2 != 0,
                        ) { still(webpStill(data, from + 16, end, w, h))?.first },
                    )
                }
                at += 8 + length + length % 2
            }
            return of("WEBP", width, height, frames)
        }
    }
}

/**
 * What kind of animation [file] holds ("GIF", "APNG" or "WEBP"), or null for a still picture. Reads only as far as it
 * needs to, for the labels in the grid. Blocking.
 */
internal fun animationKind(file: File): String? = runCatching {
    RandomAccessFile(file, "r").use { input ->
        val head = ByteArray(21)
        val read = input.read(head)
        if (read < 13) return@use null
        val start = String(head, 0, 4, Charsets.ISO_8859_1)
        if (start == "RIFF") {
            if (read == 21 && String(head, 12, 4, Charsets.ISO_8859_1) == "VP8X" && head[20].toInt() and 2 != 0) "WEBP" else null
        } else if (start == "GIF8") {
            if (hasSecondFrame(file)) "GIF" else null
        } else if (head[0] == 0x89.toByte()) {
            var at = 8L
            var found: String? = null
            while (found == null && at + 8 <= input.length()) {
                input.seek(at)
                val length = input.readInt()
                val type = ByteArray(4).also { input.readFully(it) }
                val name = String(type, Charsets.ISO_8859_1)
                if (name == "acTL") found = "APNG"
                if (name == "IDAT" || length < 0) break
                at += 12L + length
            }
            found
        } else {
            null
        }
    }
}.getOrNull()

private fun hasSecondFrame(file: File): Boolean = DataInputStream(file.inputStream().buffered()).use { input ->
    fun byte() = input.readUnsignedByte()
    fun skip(count: Int) {
        var left = count
        while (left > 0) {
            val done = input.skipBytes(left)
            if (done <= 0) input.readByte()
            left -= if (done <= 0) 1 else done
        }
    }
    fun table(packed: Int) {
        if (packed and 0x80 != 0) skip(3 * (2 shl (packed and 7)))
    }
    fun blocks() {
        while (true) {
            val length = byte()
            if (length == 0) return
            skip(length)
        }
    }
    skip(10)
    val packed = byte()
    skip(2)
    table(packed)
    var frames = 0
    while (frames < 2) {
        when (byte()) {
            0x21 -> {
                skip(1)
                blocks()
            }
            0x2C -> {
                skip(8)
                table(byte())
                skip(1)
                frames++
                if (frames < 2) blocks()
            }
            else -> break
        }
    }
    frames >= 2
}
