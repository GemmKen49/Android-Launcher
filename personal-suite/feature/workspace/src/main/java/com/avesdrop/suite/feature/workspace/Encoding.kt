package com.avesdrop.suite.feature.workspace

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

// The work with the phone's encoders that reversing and converting share.

internal const val CODEC_WAIT_US = 10_000L

/** One encoded piece of sound. */
internal class Sample(val data: ByteArray, val timeUs: Long, val flags: Int)

internal class Sound(val format: MediaFormat, val samples: List<Sample>)

internal class Cancelled : IOException("Cancelled")

/**
 * Decodes the sound of [fromUs]..[untilUs] of [source] and hands it over piece by piece as 16-bit values of at most two
 * channels, with its sample rate, channel count and time. False when the file has no sound.
 */
internal fun forEachSound(
    source: String,
    fromUs: Long,
    untilUs: Long,
    cancelled: () -> Boolean,
    piece: (ByteArray, Int, Int, Long) -> Unit,
): Boolean {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    try {
        extractor.setDataSource(source)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
        } ?: return false
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { decoder = it }
        codec.configure(format, null, null, 0)
        codec.start()
        extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floats = false
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var waited = 0
        while (true) {
            if (cancelled()) throw Cancelled()
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(CODEC_WAIT_US)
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
            val index = codec.dequeueOutputBuffer(info, CODEC_WAIT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val out = codec.outputFormat
                rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                floats = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                waited = 0
            } else if (index >= 0) {
                waited = 0
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                    val width = (if (floats) 4 else 2) * channels
                    val kept = min(channels, 2)
                    val pcm = ByteArrayOutputStream()
                    var first = -1L
                    for (i in 0 until info.size / width) {
                        val time = info.presentationTimeUs + i * 1_000_000L / rate
                        if (time < fromUs || time >= untilUs) continue
                        if (first < 0) first = time
                        for (channel in 0 until kept) {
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
                    if (pcm.size() > 0) piece(pcm.toByteArray(), rate, kept, first)
                }
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(index, false)
                if (end) return true
            } else if (++waited > 1000) {
                throw IOException("The sound decoder stopped responding")
            }
        }
    } finally {
        decoder?.release()
        extractor.release()
    }
}

/** Encodes 16-bit sound fed to it piece by piece into AAC or Opus. [sink] gets the format once, then each piece. */
internal class SoundEncoder(
    mime: String,
    private val rate: Int,
    private val channels: Int,
    private val cancelled: () -> Boolean,
    private val format: (MediaFormat) -> Unit,
    private val sink: (Sample) -> Unit,
) : Closeable {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(mime)
    private val info = MediaCodec.BufferInfo()
    private var fed = 0L
    private var told = false
    private var ended = false

    init {
        try {
            val wanted = MediaFormat.createAudioFormat(mime, rate, channels)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) wanted.setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
            wanted.setInteger(MediaFormat.KEY_BIT_RATE, (if (mime == MediaFormat.MIMETYPE_AUDIO_OPUS) 64_000 else 96_000) * channels)
            wanted.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            codec.configure(wanted, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private fun drain(waitUs: Long) {
        while (!ended) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                if (!told) {
                    format(codec.getOutputFormat(index))
                    told = true
                }
                val bytes = ByteArray(info.size)
                val buffer = codec.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.get(bytes)
                sink(Sample(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()))
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
            codec.releaseOutputBuffer(index, false)
        }
    }

    private fun input(): Int {
        var waited = 0
        while (true) {
            if (cancelled()) throw Cancelled()
            val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
            if (index >= 0) return index
            drain(0)
            if (++waited > 500) throw IOException("The sound encoder stopped responding")
        }
    }

    fun feed(pcm: ByteArray) {
        val frame = 2 * channels
        var at = 0
        while (pcm.size - at >= frame) {
            val index = input()
            val buffer = codec.getInputBuffer(index)!!
            val size = min(pcm.size - at, min(buffer.capacity(), 8192)) / frame * frame
            buffer.put(pcm, at, size)
            codec.queueInputBuffer(index, 0, size, fed * 1_000_000L / rate, 0)
            fed += size / frame
            at += size
            drain(0)
        }
    }

    fun finish() {
        codec.queueInputBuffer(input(), 0, 0, fed * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var waited = 0
        while (!ended) {
            drain(CODEC_WAIT_US)
            if (cancelled()) throw Cancelled()
            if (++waited > 1000) throw IOException("The sound encoder stopped responding")
        }
    }

    override fun close() = codec.release()
}

/** All of [pcm] as encoded sound, held in memory. */
internal fun encodeSound(pcm: ByteArray, rate: Int, channels: Int, mime: String, cancelled: () -> Boolean): Sound {
    var format: MediaFormat? = null
    val samples = ArrayList<Sample>()
    SoundEncoder(mime, rate, channels, cancelled, { format = it }, { samples.add(it) }).use {
        it.feed(pcm)
        it.finish()
    }
    return Sound(format ?: throw IOException("The sound couldn't be encoded"), samples)
}

/**
 * Writes a video file from I420 pictures, with [sound] beside it. [mimes] are tried in order until the phone has an
 * encoder that takes this size. Call [finish] after the last picture, and [close] in any case.
 */
internal class VideoWriter(
    target: File,
    muxerFormat: Int,
    private val mimes: List<String>,
    private val width: Int,
    private val height: Int,
    private val frameRate: Int,
    orientation: Int,
    private val colors: () -> MediaFormat?,
    private val sound: Sound?,
    private val cancelled: () -> Boolean,
) : Closeable {
    private val output = MediaMuxer(target.path, muxerFormat)
    private var encoder: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private var videoTrack = -1
    private var soundTrack = -1
    private var soundWritten = 0
    private var ended = false

    init {
        if (orientation != 0) output.setOrientationHint(orientation)
    }

    /** Sound goes in beside the pictures of the same moment. */
    private fun writeSound(untilUs: Long) {
        val samples = sound?.samples ?: return
        val one = MediaCodec.BufferInfo()
        while (soundWritten < samples.size && samples[soundWritten].timeUs <= untilUs) {
            val sample = samples[soundWritten++]
            one.set(0, sample.data.size, sample.timeUs, sample.flags)
            output.writeSampleData(soundTrack, ByteBuffer.wrap(sample.data), one)
        }
    }

    /** Moves what the encoder has finished into the file. */
    private fun drain(waitUs: Long) {
        val codec = encoder ?: return
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrack = output.addTrack(codec.outputFormat)
                sound?.let { soundTrack = output.addTrack(it.format) }
                output.start()
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    writeSound(info.presentationTimeUs)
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

    private fun inputBuffer(codec: MediaCodec): Int {
        var waited = 0
        while (true) {
            val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
            if (index >= 0) return index
            drain(0)
            if (cancelled()) throw Cancelled()
            if (++waited > 500) throw IOException("The video encoder stopped responding")
        }
    }

    private fun startEncoder(): MediaCodec {
        var failure: Exception? = null
        for (mime in mimes) {
            val format = MediaFormat.createVideoFormat(mime, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
            format.setInteger(MediaFormat.KEY_BIT_RATE, (width * height * frameRate / 5).coerceIn(2_000_000, 16_000_000))
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Say the same about the colors as the original does.
            colors()?.let { from ->
                listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE).forEach {
                    if (from.containsKey(it)) format.setInteger(it, from.getInteger(it))
                }
            }
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(mime)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                encoder = codec
                return codec
            } catch (e: Exception) {
                codec?.release()
                failure = e
            }
        }
        throw IOException("This phone has no encoder for this size", failure)
    }

    fun encode(frame: ByteArray, timeUs: Long) {
        val codec = encoder ?: startEncoder()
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

    fun finish(endUs: Long) {
        val codec = encoder ?: throw IOException("No pictures were found")
        codec.queueInputBuffer(inputBuffer(codec), 0, 0, endUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var waited = 0
        while (!ended) {
            drain(CODEC_WAIT_US)
            if (cancelled()) throw Cancelled()
            if (++waited > 1000) throw IOException("The video encoder stopped responding")
        }
        writeSound(Long.MAX_VALUE)
        output.stop()
    }

    override fun close() {
        encoder?.release()
        runCatching { output.release() }
    }
}
