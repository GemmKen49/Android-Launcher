package com.avesdrop.suite.feature.workspace

import java.io.Closeable
import java.io.OutputStream

// Writes an animated GIF. Plain Kotlin, without anything from Android.

/** The color table entry kept for see-through pixels. */
private const val CLEAR_INDEX = 255

/**
 * Writes pictures of [width] x [height] into [out] one after another, each with 256 colors of its own. With
 * [seeThrough], pixels that are less than half solid stay see-through.
 */
internal class GifWriter(
    private val out: OutputStream,
    private val width: Int,
    private val height: Int,
    private val seeThrough: Boolean = false,
) : Closeable {
    init {
        out.write("GIF89a".toByteArray())
        word(width)
        word(height)
        out.write(byteArrayOf(0, 0, 0)) // no shared color table
        // Play over and over.
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 11))
        out.write("NETSCAPE2.0".toByteArray())
        out.write(byteArrayOf(3, 1, 0, 0, 0))
    }

    private fun word(value: Int) {
        out.write(value and 255)
        out.write(value shr 8 and 255)
    }

    /** Adds ARGB [pixels], shown for [delay] hundredths of a second. */
    fun add(pixels: IntArray, delay: Int) {
        val palette = IntArray(256)
        val indexes = reduce(pixels, palette)
        // See-through pictures are cleared away before the next one, or the old one would show through.
        out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, (if (seeThrough) 0x09 else 0).toByte()))
        word(delay)
        out.write(byteArrayOf((if (seeThrough) CLEAR_INDEX else 0).toByte(), 0))
        out.write(0x2C)
        word(0)
        word(0)
        word(width)
        word(height)
        out.write(0x87) // a color table of 256 follows
        palette.forEach {
            out.write(it shr 16 and 255)
            out.write(it shr 8 and 255)
            out.write(it and 255)
        }
        compress(indexes)
    }

    /** Fills [palette] with the colors that serve this picture best and says which one each pixel gets. */
    private fun reduce(pixels: IntArray, palette: IntArray): ByteArray {
        // Colors are counted with five bits a channel.
        fun shrink(p: Int) = (p shr 9 and 0x7C00) or (p shr 6 and 0x3E0) or (p shr 3 and 0x1F)
        val counts = IntArray(32768)
        fun clear(p: Int) = seeThrough && (p ushr 24) < 128
        val colors = if (seeThrough) CLEAR_INDEX else 256
        pixels.forEach { if (!clear(it)) counts[shrink(it)]++ }
        val used = (0 until 32768).filter { counts[it] > 0 }.toIntArray()
        fun channel(color: Int, c: Int) = color shr (10 - 5 * c) and 31

        class Group(val from: Int, val to: Int) {
            var widest = 0
            var spread = 0
            var total = 0L

            init {
                for (c in 0..2) {
                    var low = 31
                    var high = 0
                    for (i in from until to) {
                        val v = channel(used[i], c)
                        if (v < low) low = v
                        if (v > high) high = v
                    }
                    if (high - low > spread) {
                        spread = high - low
                        widest = c
                    }
                }
                for (i in from until to) total += counts[used[i]]
            }
        }

        // Halve the group that matters most until there are 256 (the median cut).
        val groups = mutableListOf(Group(0, used.size))
        while (groups.size < colors) {
            val group = groups.filter { it.to - it.from > 1 }.maxByOrNull { it.total * (it.spread + 1) } ?: break
            val sorted = used.copyOfRange(group.from, group.to).sortedBy { channel(it, group.widest) }
            sorted.forEachIndexed { i, color -> used[group.from + i] = color }
            var seen = 0L
            var cut = group.from
            while (cut < group.to - 1 && seen < group.total / 2) seen += counts[used[cut++]]
            cut = cut.coerceIn(group.from + 1, group.to - 1)
            groups.remove(group)
            groups.add(Group(group.from, cut))
            groups.add(Group(cut, group.to))
        }
        val lookup = IntArray(32768)
        groups.forEachIndexed { index, group ->
            val sums = LongArray(3)
            for (i in group.from until group.to) {
                lookup[used[i]] = index
                for (c in 0..2) sums[c] += channel(used[i], c).toLong() * counts[used[i]]
            }
            val total = group.total.coerceAtLeast(1)
            // Back to eight bits: 31 becomes 255.
            val mean = sums.map { ((it * 255 + total * 31 / 2) / (total * 31)).toInt() }
            palette[index] = (mean[0] shl 16) or (mean[1] shl 8) or mean[2]
        }
        return ByteArray(pixels.size) {
            val p = pixels[it]
            (if (clear(p)) CLEAR_INDEX else lookup[shrink(p)]).toByte()
        }
    }

    /** The LZW packing GIF uses. */
    private fun compress(indexes: ByteArray) {
        out.write(8)
        val block = ByteArray(255)
        var filled = 0
        var bits = 0
        var bitCount = 0
        var codeSize = 9

        fun put(code: Int) {
            bits = bits or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                block[filled++] = bits.toByte()
                bits = bits ushr 8
                bitCount -= 8
                if (filled == 255) {
                    out.write(255)
                    out.write(block)
                    filled = 0
                }
            }
        }

        val table = HashMap<Int, Int>(8192) // (code, next pixel) -> longer code
        val clear = 256
        var next = 258
        put(clear)
        var current = indexes[0].toInt() and 255
        for (i in 1 until indexes.size) {
            val pixel = indexes[i].toInt() and 255
            val key = (current shl 8) or pixel
            val known = table[key]
            if (known != null) {
                current = known
                continue
            }
            put(current)
            if (next < 4096) {
                table[key] = next
                // The reader is one entry behind, so the width grows one code later than the table does.
                if (next == (1 shl codeSize) && codeSize < 12) codeSize++
                next++
            } else {
                put(clear)
                table.clear()
                next = 258
                codeSize = 9
            }
            current = pixel
        }
        put(current)
        put(257) // the end
        if (bitCount > 0) block[filled++] = bits.toByte()
        if (filled > 0) {
            out.write(filled)
            out.write(block, 0, filled)
        }
        out.write(0)
    }

    override fun close() {
        out.write(0x3B)
        out.close()
    }
}
