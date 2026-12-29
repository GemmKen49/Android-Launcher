@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * The equaliser as the preview's players and the export use it. [gains] can be changed while it runs; with none set the
 * sound passes through untouched.
 */
internal class EqualizerProcessor(@Volatile var gains: List<Float> = emptyList()) : BaseAudioProcessor() {
    private var filter: EqFilter? = null
    private var applied: List<Float>? = null

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val output = replaceOutputBuffer(size)
        val wanted = gains
        if (isFlat(wanted)) {
            output.put(inputBuffer)
            applied = null
        } else {
            val channels = inputAudioFormat.channelCount
            val eq = filter ?: EqFilter(inputAudioFormat.sampleRate, channels).also { filter = it }
            if (applied != wanted) {
                if (applied == null) eq.clear()
                eq.set(wanted)
                applied = wanted
            }
            var channel = 0
            if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
                while (inputBuffer.remaining() >= 4) {
                    output.putFloat(eq.process(inputBuffer.float, channel).coerceIn(-1f, 1f))
                    channel = (channel + 1) % channels
                }
            } else {
                while (inputBuffer.remaining() >= 2) {
                    val value = eq.process(inputBuffer.short.toFloat(), channel).roundToInt()
                    output.putShort(value.coerceIn(-32768, 32767).toShort())
                    channel = (channel + 1) % channels
                }
            }
        }
        output.flip()
    }

    // The format may be different afterwards, so the filter is made anew.
    private fun forget() {
        filter = null
        applied = null
    }

    override fun onFlush() = forget()

    override fun onReset() = forget()
}
