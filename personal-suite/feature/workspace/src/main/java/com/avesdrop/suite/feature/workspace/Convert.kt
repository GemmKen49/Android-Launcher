package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt

// Turns a finished export into the formats Transformer can't write. All of it is blocking and slow: call off the main
// thread. [cancelled] is asked often; on failure the caller deletes the target.

private const val GIF_STEP_US = 80_000L
private const val GIF_SIDE = 480
private const val OPUS_RATE = 48_000

private fun durationUs(path: String): Long {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
    } catch (e: Exception) {
        0L
    } finally {
        retriever.release()
    }.coerceAtLeast(1L)
}

internal fun toWav(source: String, target: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
    val total = durationUs(source)
    RandomAccessFile(target, "rw").use { file ->
        file.setLength(0)
        file.write(ByteArray(44))
        var length = 0L
        var rate = 0
        var channels = 0
        forEachSound(source, 0, Long.MAX_VALUE, cancelled) { piece, pieceRate, pieceChannels, time ->
            rate = pieceRate
            channels = pieceChannels
            file.write(piece)
            length += piece.size
            if (length > Int.MAX_VALUE - 1000) throw IOException("Too long for a WAV file")
            progress(time.toFloat() / total)
        }
        if (length == 0L) throw IOException("There is no sound to save")
        file.seek(0)
        file.write(wavHeader(length.toInt(), rate, channels))
    }
}

internal fun toOgg(source: String, target: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
    val total = durationUs(source)
    val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
    var encoder: SoundEncoder? = null
    var resampler: Resampler? = null
    var track = -1
    try {
        val info = android.media.MediaCodec.BufferInfo()
        forEachSound(source, 0, Long.MAX_VALUE, cancelled) { piece, rate, channels, time ->
            val out = encoder ?: SoundEncoder(
                MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_RATE, channels, cancelled,
                format = {
                    track = muxer.addTrack(it)
                    muxer.start()
                },
                sink = {
                    info.set(0, it.data.size, it.timeUs, it.flags)
                    muxer.writeSampleData(track, ByteBuffer.wrap(it.data), info)
                },
            ).also {
                encoder = it
                resampler = Resampler(channels, rate, OPUS_RATE)
            }
            out.feed(resampler!!.feed(piece))
            progress(time.toFloat() / total)
        }
        (encoder ?: throw IOException("There is no sound to save")).finish()
        muxer.stop()
    } finally {
        encoder?.close()
        runCatching { muxer.release() }
    }
}

/** The sound of [source] as Opus, or null when it has none. */
private fun opusSound(source: String, cancelled: () -> Boolean): Sound? {
    var encoder: SoundEncoder? = null
    var resampler: Resampler? = null
    var format: MediaFormat? = null
    val samples = ArrayList<Sample>()
    try {
        forEachSound(source, 0, Long.MAX_VALUE, cancelled) { piece, rate, channels, _ ->
            val out = encoder ?: SoundEncoder(
                MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_RATE, channels, cancelled, { format = it }, { samples.add(it) },
            ).also {
                encoder = it
                resampler = Resampler(channels, rate, OPUS_RATE)
            }
            out.feed(resampler!!.feed(piece))
        }
        encoder?.finish()
    } finally {
        encoder?.close()
    }
    return format?.let { Sound(it, samples) }
}

/** [picture] stretched to [width] x [height], as ARGB pixels. */
private fun pixelsOf(picture: Bitmap, width: Int, height: Int): IntArray {
    val scaled = Bitmap.createScaledBitmap(picture, width, height, true)
    val pixels = IntArray(width * height)
    scaled.getPixels(pixels, 0, width, 0, 0, width, height)
    if (scaled !== picture) scaled.recycle()
    return pixels
}

/** WebM with VP9 (or VP8) pictures and Opus sound. [cover] becomes the first picture, where thumbnails are taken. */
internal fun toWebm(source: String, target: File, cover: Bitmap?, cancelled: () -> Boolean, progress: (Float) -> Unit) {
    val total = durationUs(source)
    val sound = opusSound(source, cancelled)
    val video = VideoDecoder.open(source)
    var writer: VideoWriter? = null
    try {
        // WebM has no way to say "turn this", so the pictures are turned themselves.
        val turned = video.rotation % 180 != 0
        val width = even(video.width)
        val height = even(video.height)
        val outWidth = if (turned) height else width
        val outHeight = if (turned) width else height
        val output = VideoWriter(
            target, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
            listOf(MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_VIDEO_VP8),
            outWidth, outHeight, video.frameRate, 0, { video.outputFormat }, sound, cancelled,
        ).also { writer = it }
        var last = -1L
        while (true) {
            if (cancelled()) throw Cancelled()
            video.next(wanted = { it > last }) { image, time ->
                val frame = if (last < 0 && cover != null) {
                    argbToI420(pixelsOf(cover, outWidth, outHeight), outWidth, outHeight, outHeight >= 720)
                } else {
                    rotateI420(image.toI420(width, height), width, height, video.rotation)
                }
                output.encode(frame, time)
                last = time
                progress(time.toFloat() / total)
            } ?: break
        }
        output.finish(last + 1_000_000 / video.frameRate)
    } finally {
        video.close()
        writer?.close()
    }
}

/** An animated GIF of about 12 pictures a second. [cover] is put in front. */
internal fun toGif(source: String, target: File, cover: Bitmap?, cancelled: () -> Boolean, progress: (Float) -> Unit) {
    val total = durationUs(source)
    val video = VideoDecoder.open(source)
    var gif: GifWriter? = null
    try {
        val turned = video.rotation % 180 != 0
        val scale = min(1f, GIF_SIDE.toFloat() / maxOf(video.width, video.height))
        val width = even((video.width * scale).roundToInt())
        val height = even((video.height * scale).roundToInt())
        val outWidth = if (turned) height else width
        val outHeight = if (turned) width else height
        val output = GifWriter(BufferedOutputStream(target.outputStream()), outWidth, outHeight).also { gif = it }
        val delay = (GIF_STEP_US / 10_000).toInt()
        if (cover != null) output.add(pixelsOf(cover, outWidth, outHeight), delay)
        var held: IntArray? = null
        var next = 0L // the moment the next picture of the GIF stands for
        while (true) {
            if (cancelled()) throw Cancelled()
            video.next(wanted = { it >= next }) { image, time ->
                val hd = video.height >= 720
                val turnedFrame = rotateI420(image.toI420(width, height), width, height, video.rotation)
                val pixels = i420ToArgb(turnedFrame, outWidth, outHeight, hd, false)
                // Moments between the last picture and this one still show the last.
                while (next + GIF_STEP_US <= time) {
                    output.add(held ?: pixels, delay)
                    next += GIF_STEP_US
                }
                output.add(pixels, delay)
                next += GIF_STEP_US
                held = pixels
                progress(time.toFloat() / total)
            } ?: break
        }
        if (held == null) throw IOException("No pictures were found")
    } finally {
        video.close()
        gif?.close()
    }
}
