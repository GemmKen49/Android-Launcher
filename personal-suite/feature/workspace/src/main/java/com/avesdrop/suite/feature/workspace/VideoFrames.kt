package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.Closeable
import java.io.IOException
import kotlin.math.roundToInt

private const val WAIT_US = 10_000L

/** Decodes the video track of a file frame by frame. Use it from one thread at a time. */
internal class VideoDecoder private constructor(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    val width: Int,
    val height: Int,
    val rotation: Int, // degrees clockwise to turn a frame upright
    val durationUs: Long,
    val frameRate: Int,
) : Closeable {
    var outputFormat: MediaFormat? = null
        private set
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false

    /** Goes to the last key frame at or before [timeUs]; [next] carries on from there. */
    fun seekTo(timeUs: Long) {
        extractor.seekTo(timeUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        inputDone = false
        outputDone = false
    }

    /**
     * Decodes one more frame and returns its time, or null at the end. [use] gets the picture only when [wanted] says
     * so for that time, as turning a frame into pixels costs more than decoding it.
     */
    fun next(wanted: (Long) -> Boolean, use: (Image, Long) -> Unit): Long? {
        var waited = 0
        while (!outputDone) {
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(WAIT_US)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(info, WAIT_US)
            if (output >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                val time = info.presentationTimeUs
                val frame = info.size > 0
                try {
                    if (frame && wanted(time)) {
                        val image = codec.getOutputImage(output) ?: throw IOException("This video can't be read")
                        try {
                            use(image, time)
                        } finally {
                            image.close()
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(output, false)
                }
                if (frame) return time
            } else if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = codec.outputFormat
            } else if (++waited > 500) {
                throw IOException("The video decoder stopped responding")
            }
        }
        return null
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        extractor.release()
    }

    companion object {
        /** Throws when the file has no video this phone can decode. */
        fun open(path: String): VideoDecoder {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(path)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
                } ?: throw IOException("There is no video in this file")
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val retriever = MediaMetadataRetriever()
                val rotation: Int
                val durationMs: Long
                try {
                    retriever.setDataSource(path)
                    rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally {
                    retriever.release()
                }
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
                // The frames are turned upright by us, so the decoder must not do it too.
                format.setInteger(MediaFormat.KEY_ROTATION, 0)
                val frameRate = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30)
                codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec.configure(format, null, null, 0)
                codec.start()
                return VideoDecoder(
                    extractor, codec, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT),
                    rotation, durationMs * 1000, frameRate.coerceIn(1, 120),
                )
            } catch (e: Exception) {
                codec?.release()
                extractor.release()
                throw e
            }
        }
    }
}

/** The picture scaled to [outWidth] x [outHeight] (both even) as I420: all Y values, then U and V at half size. */
internal fun Image.toI420(outWidth: Int, outHeight: Int): ByteArray {
    val area = cropRect
    val data = ByteArray(outWidth * outHeight * 3 / 2)
    var at = 0
    // 10-bit video keeps the part we want in the second byte of each value.
    val high = if (format == ImageFormat.YCBCR_P010) 1 else 0
    planes.forEachIndexed { index, plane ->
        val half = if (index == 0) 1 else 2
        val width = outWidth / half
        val height = outHeight / half
        val buffer = plane.buffer
        val columns = IntArray(width) { (area.left / half + it * (area.width() / half) / width) * plane.pixelStride + high }
        for (row in 0 until height) {
            val line = (area.top / half + row * (area.height() / half) / height) * plane.rowStride
            for (column in 0 until width) data[at++] = buffer.get(line + columns[column])
        }
    }
    return data
}

internal fun even(value: Int): Int = (value / 2 * 2).coerceAtLeast(2)

/**
 * The frames of a video as upright pictures, with the green screen colors removed. Asking for later times in turn is
 * fast; going back starts again from a key frame. Use it from one thread at a time.
 */
internal class FrameReader(path: String, colors: List<Int>, strength: Int) : Closeable {
    private val keys = colors.map { ChromaKey.of(it, strength) }
    private val decoder = VideoDecoder.open(path)
    private var held: Bitmap? = null
    private var heldWidth = 0
    private var heldUs = -1L
    private var positionUs = 0L
    private var askedUs = -1L
    private var heldKeyed = false

    /**
     * The frame showing at [timeUs], [shownWidth] pixels wide, with the colors removed if [keyed]. Null when nothing
     * could be read.
     */
    /** The size of the picture once it is upright. */
    val width: Int get() = if (decoder.rotation % 180 != 0) decoder.height else decoder.width
    val height: Int get() = if (decoder.rotation % 180 != 0) decoder.width else decoder.height

    fun frameAt(timeUs: Long, shownWidth: Int, keyed: Boolean = true): Bitmap? {
        // The frame has to be read again when the green screen starts or stops on it.
        val back = timeUs < askedUs || (held != null && keyed != heldKeyed)
        askedUs = timeUs
        if (!back && held != null && heldWidth == shownWidth && heldUs >= timeUs - 20_000) return held
        // Jumping far ahead is quicker from a key frame near the target than frame by frame.
        if (back || timeUs > positionUs + 2_000_000) decoder.seekTo(timeUs)
        while (true) {
            val time = decoder.next(
                wanted = { it >= timeUs - 20_000 || it >= decoder.durationUs - 150_000 },
            ) { image, time ->
                held = picture(image, shownWidth, keyed)
                heldKeyed = keyed
                heldWidth = shownWidth
                heldUs = time
            } ?: break
            positionUs = time
            if (time >= timeUs - 20_000) break
        }
        return held
    }

    private fun picture(image: Image, shownWidth: Int, keyed: Boolean): Bitmap {
        val turned = decoder.rotation % 180 != 0
        val across = if (turned) decoder.height else decoder.width
        val down = if (turned) decoder.width else decoder.height
        val shownHeight = (shownWidth.toFloat() * down / across).roundToInt()
        val width = even(if (turned) shownHeight else shownWidth)
        val height = even(if (turned) shownWidth else shownHeight)
        val format = decoder.outputFormat
        val fullRange = format != null && format.containsKey(MediaFormat.KEY_COLOR_RANGE) &&
            format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
        val pixels = i420ToArgb(image.toI420(width, height), width, height, decoder.height >= 720, fullRange)
        if (keyed) removeColors(pixels, keys)
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        if (decoder.rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(decoder.rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true)
    }

    override fun close() = decoder.close()
}
