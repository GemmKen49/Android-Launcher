package com.avesdrop.suite.feature.workspace

import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.min

/** The longest part that can be reversed: all of its sound is held in memory, and it takes a while. */
internal const val REVERSE_MAX_MS = 180_000L

/** Frames are held in memory this much at a time. */
private const val PIECE_US = 500_000L

private const val LONG_SIDE = 1280

/**
 * Writes the part [fromMs]..[untilMs] of [source] backwards, sound included, into the MP4 file [target], at most
 * 1280 pixels on its longer side. Blocking and slow: call off the main thread. [cancelled] is asked often, and a
 * cancelled or failed run leaves no file.
 */
internal fun writeReversed(
    source: String,
    fromMs: Long,
    untilMs: Long,
    target: File,
    cancelled: () -> Boolean,
    progress: (Float) -> Unit,
) {
    var decoder: VideoDecoder? = null
    var writer: VideoWriter? = null
    var finished = false
    try {
        val sound = reversedSound(source, fromMs * 1000, untilMs * 1000, cancelled)
        val video = VideoDecoder.open(source).also { decoder = it }
        val scale = min(1f, LONG_SIDE.toFloat() / maxOf(video.width, video.height))
        val width = even((video.width * scale).toInt())
        val height = even((video.height * scale).toInt())
        val output = VideoWriter(
            target, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, listOf(MediaFormat.MIMETYPE_VIDEO_AVC),
            width, height, video.frameRate, video.rotation, { video.outputFormat }, sound, cancelled,
        ).also { writer = it }

        // From the last piece to the first, each decoded forwards and written backwards.
        val start = fromMs * 1000
        var end = untilMs * 1000
        var first = -1L // the time of the frame that now comes first
        var written = -1L
        while (end > start) {
            if (cancelled()) throw Cancelled()
            val begin = maxOf(start, end - PIECE_US)
            val frames = ArrayList<Pair<Long, ByteArray>>()
            video.seekTo(begin)
            while (true) {
                val time = video.next(wanted = { it >= begin && it < end }) { image, time ->
                    frames.add(time to image.toI420(width, height))
                } ?: break
                if (time >= end) break
                if (cancelled()) throw Cancelled()
            }
            for (i in frames.indices.reversed()) {
                val (time, frame) = frames[i]
                if (first < 0) first = time
                val at = first - time
                if (at > written) {
                    output.encode(frame, at)
                    written = at
                }
            }
            end = begin
            progress((untilMs * 1000 - end).toFloat() / (untilMs * 1000 - start))
        }
        if (written < 0) throw IOException("No pictures were found in this part")
        output.finish(written + 1_000_000 / video.frameRate)
        finished = true
    } finally {
        decoder?.close()
        writer?.close()
        if (!finished) target.delete()
    }
}

/** The sound of [fromUs]..[untilUs] backwards, as AAC, or null when the file has none. */
private fun reversedSound(source: String, fromUs: Long, untilUs: Long, cancelled: () -> Boolean): Sound? {
    val pcm = ByteArrayOutputStream()
    var rate = 0
    var channels = 0
    forEachSound(source, fromUs, untilUs, cancelled) { piece, pieceRate, pieceChannels, _ ->
        rate = pieceRate
        channels = pieceChannels
        pcm.write(piece)
    }
    if (pcm.size() == 0) return null
    return encodeSound(reverseSound(pcm.toByteArray(), channels), rate, channels, MediaFormat.MIMETYPE_AUDIO_AAC, cancelled)
}
