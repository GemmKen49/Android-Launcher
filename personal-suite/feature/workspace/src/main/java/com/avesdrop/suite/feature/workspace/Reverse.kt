package com.avesdrop.suite.feature.workspace

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.min

/** The longest part that can be reversed: all of its sound is held in memory, and it takes a while. */
internal const val REVERSE_MAX_MS = 180_000L

/** Frames are held in memory this much at a time. */
private const val PIECE_US = 500_000L

private const val LONG_SIDE = 1280

private class Sample(val data: ByteArray, val timeUs: Long, val flags: Int)

private class Sound(val format: MediaFormat, val samples: List<Sample>)

private class Cancelled : IOException("Cancelled")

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
    var encoder: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var finished = false
    try {
        val sound = reversedSound(source, fromMs * 1000, untilMs * 1000, cancelled)
        val video = VideoDecoder.open(source).also { decoder = it }
        val scale = min(1f, LONG_SIDE.toFloat() / maxOf(video.width, video.height))
        val width = even((video.width * scale).toInt())
        val height = even((video.height * scale).toInt())
        val output = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
        output.setOrientationHint(video.rotation)

        val info = MediaCodec.BufferInfo()
        var videoTrack = -1
        var ended = false

        /** Moves what the encoder has finished into the file. */
        fun drain(waitUs: Long) {
            val codec = encoder ?: return
            while (true) {
                val index = codec.dequeueOutputBuffer(info, waitUs)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    videoTrack = output.addTrack(codec.outputFormat)
                    val soundTrack = sound?.let { output.addTrack(it.format) }
                    output.start()
                    if (sound != null && soundTrack != null) {
                        val one = MediaCodec.BufferInfo()
                        sound.samples.forEach {
                            one.set(0, it.data.size, it.timeUs, it.flags)
                            output.writeSampleData(soundTrack, ByteBuffer.wrap(it.data), one)
                        }
                    }
                } else if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        output.writeSampleData(videoTrack, codec.getOutputBuffer(index)!!, info)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                    codec.releaseOutputBuffer(index, false)
                    if (ended) return
                } else {
                    return
                }
            }
        }

        fun inputBuffer(codec: MediaCodec): Int {
            var waited = 0
            while (true) {
                val index = codec.dequeueInputBuffer(WAIT_US)
                if (index >= 0) return index
                drain(0)
                if (cancelled()) throw Cancelled()
                if (++waited > 500) throw IOException("The video encoder stopped responding")
            }
        }

        fun startEncoder() {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
            format.setInteger(MediaFormat.KEY_BIT_RATE, (width * height * video.frameRate / 5).coerceIn(2_000_000, 16_000_000))
            format.setInteger(MediaFormat.KEY_FRAME_RATE, video.frameRate)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Say the same about the colors as the original does.
            video.outputFormat?.let { from ->
                listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE).forEach {
                    if (from.containsKey(it)) format.setInteger(it, from.getInteger(it))
                }
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        }

        fun encode(frame: ByteArray, timeUs: Long) {
            if (encoder == null) startEncoder()
            val codec = encoder!!
            val index = inputBuffer(codec)
            val image = codec.getInputImage(index) ?: throw IOException("This phone's encoder can't be used for this")
            var at = 0
            image.planes.forEachIndexed { plane, data ->
                val half = if (plane == 0) 1 else 2
                val buffer = data.buffer
                for (row in 0 until height / half) {
                    for (column in 0 until width / half) {
                        buffer.put(row * data.rowStride + column * data.pixelStride, frame[at++])
                    }
                }
            }
            codec.queueInputBuffer(index, 0, frame.size, timeUs, 0)
            drain(0)
        }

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
                    encode(frame, at)
                    written = at
                }
            }
            end = begin
            progress((untilMs * 1000 - end).toFloat() / (untilMs * 1000 - start))
        }
        val codec = encoder ?: throw IOException("No pictures were found in this part")
        codec.queueInputBuffer(inputBuffer(codec), 0, 0, written + 1_000_000 / video.frameRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var waited = 0
        while (!ended) {
            drain(WAIT_US)
            if (cancelled()) throw Cancelled()
            if (++waited > 1000) throw IOException("The video encoder stopped responding")
        }
        output.stop()
        finished = true
    } finally {
        decoder?.close()
        encoder?.release()
        runCatching { muxer?.release() }
        if (!finished) target.delete()
    }
}

private const val WAIT_US = 10_000L

/** The sound of [fromUs]..[untilUs] backwards, as AAC, or null when the file has none. */
private fun reversedSound(source: String, fromUs: Long, untilUs: Long, cancelled: () -> Boolean): Sound? {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    try {
        extractor.setDataSource(source)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
        } ?: return null
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { decoder = it }
        codec.configure(format, null, null, 0)
        codec.start()
        extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floats = false
        val pcm = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var waited = 0
        while (true) {
            if (cancelled()) throw Cancelled()
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(WAIT_US)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    if (size < 0 || extractor.sampleTime > untilUs) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val out = codec.outputFormat
                rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                floats = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    out.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
            } else if (index >= 0) {
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)!!.order(java.nio.ByteOrder.nativeOrder())
                    val width = (if (floats) 4 else 2) * channels
                    for (i in 0 until info.size / width) {
                        val time = info.presentationTimeUs + i * 1_000_000L / rate
                        if (time < fromUs || time >= untilUs) continue
                        // At most two channels are kept, as 16-bit values.
                        for (channel in 0 until min(channels, 2)) {
                            val at = info.offset + i * width + channel * (width / channels)
                            val value = if (floats) {
                                (buffer.getFloat(at).coerceIn(-1f, 1f) * 32767).toInt()
                            } else {
                                buffer.getShort(at).toInt()
                            }
                            pcm.write(value and 255)
                            pcm.write(value shr 8 and 255)
                        }
                    }
                }
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(index, false)
                if (end) break
            } else if (++waited > 1000) {
                throw IOException("The sound decoder stopped responding")
            }
        }
        val data = pcm.toByteArray()
        val kept = min(channels, 2)
        val frame = 2 * kept
        if (data.size < frame) return null
        // Swap whole moments from both ends, keeping the bytes of each in order.
        var low = 0
        var high = data.size - data.size % frame - frame
        while (low < high) {
            for (i in 0 until frame) {
                val byte = data[low + i]
                data[low + i] = data[high + i]
                data[high + i] = byte
            }
            low += frame
            high -= frame
        }
        return encodeSound(data, rate, kept, cancelled)
    } finally {
        decoder?.release()
        extractor.release()
    }
}

private fun encodeSound(pcm: ByteArray, rate: Int, channels: Int, cancelled: () -> Boolean): Sound {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
    format.setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
    format.setInteger(MediaFormat.KEY_BIT_RATE, 96_000 * channels)
    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
    val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    try {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val samples = ArrayList<Sample>()
        var outputFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        val frame = 2 * channels
        var at = 0
        var inputDone = false
        var waited = 0
        while (true) {
            if (cancelled()) throw Cancelled()
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(WAIT_US)
                if (input >= 0) {
                    val buffer = codec.getInputBuffer(input)!!
                    val size = min(pcm.size - at, min(buffer.capacity(), 8192) / frame * frame).coerceAtLeast(0) / frame * frame
                    val time = at / frame * 1_000_000L / rate
                    if (size > 0) buffer.put(pcm, at, size)
                    at += size
                    inputDone = size == 0
                    codec.queueInputBuffer(input, 0, size, time, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                }
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = codec.outputFormat
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val bytes = ByteArray(info.size)
                    val buffer = codec.getOutputBuffer(index)!!
                    buffer.position(info.offset)
                    buffer.get(bytes)
                    samples.add(Sample(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()))
                }
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(index, false)
                if (end) break
            } else if (++waited > 1000) {
                throw IOException("The sound encoder stopped responding")
            }
        }
        return Sound(outputFormat ?: throw IOException("The sound couldn't be encoded"), samples)
    } finally {
        codec.release()
    }
}
