package com.avesdrop.suite.feature.workspace

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** What a song can be cut into without re-encoding: AAC goes to .m4a, Opus goes to .opus. */
internal class CutTarget(val extension: String, val muxerFormat: Int)

internal class UnsupportedAudio(message: String) : Exception(message)

/**
 * Trim / cut by copying the compressed audio frames, so the sound is not re-encoded (no quality loss, very fast).
 * The cut lands on a frame boundary (about 20 ms). Only formats the platform muxer can write are supported.
 * Tags and cover art are not copied into the new file.
 */
internal object AudioCutter {

    /** The output type for [input], or null when its format can't be cut without re-encoding. */
    fun targetFor(input: File): CutTarget? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(input.path)
            val mime = (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
                .firstOrNull { it.startsWith("audio/") }
            when (mime) {
                MediaFormat.MIMETYPE_AUDIO_AAC -> CutTarget("m4a", MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                MediaFormat.MIMETYPE_AUDIO_OPUS -> CutTarget("opus", MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                else -> null
            }
        } catch (e: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    /**
     * Writes [output]: the part between [startMs] and [endMs] when [keepSelection] is true (trim), or the song with
     * that part removed when it is false (cut). Blocking: call off the main thread. Deletes [output] if it fails.
     */
    fun write(input: File, output: File, target: CutTarget, startMs: Long, endMs: Long, keepSelection: Boolean) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(input.path)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)

            muxer = MediaMuxer(output.path, target.muxerFormat)
            val out = muxer.addTrack(format)
            muxer.start()
            started = true

            val startUs = startMs * 1000
            val endUs = endMs * 1000
            val ranges = if (keepSelection) listOf(startUs to endUs) else listOf(0L to startUs, endUs to Long.MAX_VALUE)

            val buffer = ByteBuffer.allocate(1 shl 20)
            val info = MediaCodec.BufferInfo()
            var base = 0L // where the next range starts in the new file
            var frameUs = 20_000L

            for ((from, to) in ranges) {
                if (to <= from) continue
                extractor.seekTo(from, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var first = -1L
                var last = -1L
                while (true) {
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    val time = extractor.sampleTime
                    if (size < 0 || time < 0 || time >= to) break
                    if (time >= from) {
                        if (first < 0) first = time
                        val pts = base + (time - first)
                        info.set(0, size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                        muxer.writeSampleData(out, buffer, info)
                        if (last >= 0 && time > last) frameUs = time - last
                        last = time
                    }
                    if (!extractor.advance()) break
                }
                if (first >= 0) base += (last - first) + frameUs
            }
        } catch (e: Exception) {
            runCatching { output.delete() }
            throw e
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            extractor.release()
        }
    }
}
