package com.avesdrop.suite.feature.music

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The shape of a song's loudness as [BARS] values between 0 and 1, read by decoding the audio once and then kept
 * in a small cache file, so the next time it is instant.
 */
internal object WaveformCache {
    const val BARS = 96

    private val memory = LruCache<String, FloatArray>(40)

    suspend fun peaks(context: Context, path: String): FloatArray? = withContext(Dispatchers.IO) {
        val file = File(path)
        val key = "${path.hashCode()}_${file.length()}_${file.lastModified()}"
        memory.get(key)?.let { return@withContext it }

        val folder = File(context.cacheDir, "waveforms").also { it.mkdirs() }
        val cacheFile = File(folder, "$key.wf")
        val saved = runCatching { cacheFile.readBytes() }.getOrNull()
        if (saved != null && saved.size == BARS) {
            val peaks = FloatArray(BARS) { (saved[it].toInt() and 0xFF) / 255f }
            memory.put(key, peaks)
            return@withContext peaks
        }

        val computed = decodePeaks(path) ?: return@withContext null
        memory.put(key, computed)
        runCatching {
            cacheFile.writeBytes(ByteArray(BARS) { (computed[it] * 255f).roundToInt().coerceIn(0, 255).toByte() })
        }
        computed
    }

    /** Decodes the whole song and keeps the loudest sample of every small block. Null when it can't be decoded. */
    private suspend fun decodePeaks(path: String): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(path)
            var trackIndex = -1
            for (i in 0 until extractor.trackCount) {
                if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    break
                }
            }
            if (trackIndex < 0) return null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            val blocks = ArrayList<Float>()
            var inputDone = false
            var outputDone = false
            var guard = 0
            while (!outputDone && guard < 3_000_000) {
                guard++
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)
                        val size = if (buffer == null) -1 else extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                if (outIndex >= 0) {
                    val out = decoder.getOutputBuffer(outIndex)
                    if (out != null && info.size > 0) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        val samples = out.order(ByteOrder.nativeOrder()).asShortBuffer()
                        var peak = 0
                        var count = 0
                        while (samples.hasRemaining()) {
                            val value = abs(samples.get().toInt())
                            if (value > peak) peak = value
                            count++
                            if (count == 2048) {
                                blocks.add(peak / 32768f)
                                peak = 0
                                count = 0
                            }
                        }
                        if (count > 0) blocks.add(peak / 32768f)
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }
            return if (blocks.isEmpty()) null else reduce(blocks)
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    /** Squeezes the blocks into [BARS] bars (the loudest block of each bar), scaled so the loudest bar is 1. */
    private fun reduce(blocks: List<Float>): FloatArray {
        val bars = FloatArray(BARS)
        for (i in bars.indices) {
            val from = (i * blocks.size.toLong() / BARS).toInt()
            val to = maxOf(from + 1, ((i + 1) * blocks.size.toLong() / BARS).toInt()).coerceAtMost(blocks.size)
            var peak = 0f
            for (k in from until to) {
                if (blocks[k] > peak) peak = blocks[k]
            }
            bars[i] = peak
        }
        val loudest = bars.max()
        if (loudest > 0f) {
            for (i in bars.indices) bars[i] = sqrt((bars[i] / loudest).toDouble()).toFloat() // sqrt: quiet parts stay visible
        }
        return bars
    }
}
