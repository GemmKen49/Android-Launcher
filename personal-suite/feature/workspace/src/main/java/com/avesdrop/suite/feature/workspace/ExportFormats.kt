package com.avesdrop.suite.feature.workspace

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

// File names, formats and the number work of converting. Plain Kotlin, without anything from Android.

/** One entry of the format list of an export. */
internal data class FormatChoice(val label: String, val extension: String, val note: String = "")

internal val VIDEO_FORMATS = listOf(
    FormatChoice("MP4", "mp4", "H.264. Plays everywhere."),
    FormatChoice("MP4 (HEVC)", "mp4", "Smaller files. Uses H.264 instead if this phone can't make HEVC."),
    FormatChoice("WebM", "webm", "For the web. Takes longer, as the video is converted a second time."),
    FormatChoice("GIF", "gif", "No sound, small and short: up to 60 seconds, 480 pixels, 12 frames a second."),
)

internal const val VIDEO_MP4 = 0
internal const val VIDEO_HEVC = 1
internal const val VIDEO_WEBM = 2
internal const val VIDEO_GIF = 3

internal const val GIF_MAX_MS = 60_000L

internal val SOUND_FORMATS = listOf(
    FormatChoice("M4A", "m4a", "AAC. Small and plays almost everywhere."),
    FormatChoice("WAV", "wav", "Uncompressed, so large."),
    FormatChoice("OGG", "ogg", "Opus. Very small."),
)

internal val PHOTO_FORMATS = listOf(
    FormatChoice("JPEG", "jpg", "Small, for photos. No see-through areas."),
    FormatChoice("PNG", "png", "Nothing lost, larger."),
    FormatChoice("WebP", "webp", "Smaller than JPEG."),
    FormatChoice("PDF", "pdf", "A one-page document."),
)

/** What was typed as a file name, without what a file name can't hold; empty means "use the usual name". */
internal fun cleanName(typed: String): String =
    typed.filter { it >= ' ' && it !in "\\/:*?\"<>|" }.trim().trim('.').take(100).trim()

/** [name].[extension] in [folder], or "name (2)" and so on when that is taken. */
internal fun freeFile(folder: File, name: String, extension: String): File {
    var file = File(folder, "$name.$extension")
    var number = 2
    while (file.exists()) file = File(folder, "$name (${number++}).$extension")
    return file
}

/** An I420 picture turned clockwise by [degrees] (a multiple of 90). A quarter turn swaps width and height. */
internal fun rotateI420(data: ByteArray, width: Int, height: Int, degrees: Int): ByteArray {
    val turns = ((degrees / 90) % 4 + 4) % 4
    if (turns == 0) return data
    val out = ByteArray(data.size)
    var from = 0
    var to = 0
    for (plane in 0..2) {
        val w = if (plane == 0) width else width / 2
        val h = if (plane == 0) height else height / 2
        val outW = if (turns == 2) w else h
        val outH = if (turns == 2) h else w
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val source = when (turns) {
                    1 -> (h - 1 - x) * w + y
                    2 -> (h - 1 - y) * w + (w - 1 - x)
                    else -> x * w + (w - 1 - y)
                }
                out[to++] = data[from + source]
            }
        }
        from += w * h
    }
    return out
}

/** Turns 16-bit sound, [channels] values to a moment, back to front. */
internal fun reverseSound(data: ByteArray, channels: Int): ByteArray {
    val frame = 2 * channels
    val count = data.size / frame
    val out = ByteArray(count * frame)
    for (i in 0 until count) System.arraycopy(data, i * frame, out, (count - 1 - i) * frame, frame)
    return out
}

/** Remakes 16-bit sound at [from] samples a second at [to], piece by piece, by drawing straight lines between samples. */
internal class Resampler(private val channels: Int, private val from: Int, private val to: Int) {
    private var held = ShortArray(0) // input not used up yet
    private var skipped = 0L // input moments before [held]
    private var made = 0L

    fun feed(data: ByteArray): ByteArray {
        if (from == to) return data
        val input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val all = held.copyOf(held.size + input.remaining())
        input.get(all, held.size, input.remaining())
        val count = all.size / channels
        val out = ByteBuffer.allocate(((count.toLong() * to / from).toInt() + 2) * 2 * channels).order(ByteOrder.LITTLE_ENDIAN)
        while (true) {
            val at = made.toDouble() * from / to - skipped
            val first = at.toInt()
            if (first + 1 >= count) break
            val part = at - first
            for (c in 0 until channels) {
                val a = all[first * channels + c]
                val b = all[(first + 1) * channels + c]
                out.putShort((a + (b - a) * part).toInt().toShort())
            }
            made++
        }
        val used = (made.toDouble() * from / to - skipped).toInt().coerceIn(0, count)
        held = all.copyOfRange(used * channels, count * channels)
        skipped += used
        return out.array().copyOf(out.position())
    }
}

/** ARGB pixels as I420 in the limited range video uses; [hd] picks the newer of the two color standards. */
internal fun argbToI420(pixels: IntArray, width: Int, height: Int, hd: Boolean): ByteArray {
    val kr = if (hd) 0.2126f else 0.299f
    val kb = if (hd) 0.0722f else 0.114f
    val kg = 1f - kr - kb
    val data = ByteArray(width * height * 3 / 2)
    fun byte(value: Float) = (value + 0.5f).toInt().coerceIn(0, 255).toByte()
    for (i in 0 until width * height) {
        val p = pixels[i]
        val luma = kr * (p shr 16 and 255) + kg * (p shr 8 and 255) + kb * (p and 255)
        data[i] = byte(16 + luma * 219 / 255)
    }
    val quarter = width * height / 4
    for (y in 0 until height / 2) {
        for (x in 0 until width / 2) {
            var r = 0
            var g = 0
            var b = 0
            for (i in 0..3) {
                val p = pixels[(2 * y + i / 2) * width + 2 * x + i % 2]
                r += p shr 16 and 255
                g += p shr 8 and 255
                b += p and 255
            }
            val luma = (kr * r + kg * g + kb * b) / 4
            val at = width * height + y * (width / 2) + x
            data[at] = byte(128 + (b / 4f - luma) / (2 * (1 - kb)) * 224 / 255)
            data[at + quarter] = byte(128 + (r / 4f - luma) / (2 * (1 - kr)) * 224 / 255)
        }
    }
    return data
}

/** The 44 bytes in front of the samples of a 16-bit WAV file. */
internal fun wavHeader(dataLength: Int, rate: Int, channels: Int): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray()).putInt(36 + dataLength).put("WAVE".toByteArray())
    header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
    header.putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
    header.put("data".toByteArray()).putInt(dataLength)
    return header.array()
}
