@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

private const val IMAGE_FRAME_RATE = 30

/** What the preview player and the export both play for this clip. */
internal fun Clip.toMediaItem(): MediaItem {
    val builder = MediaItem.Builder().setUri(Uri.fromFile(File(path)))
    if (kind == ClipKind.Image) {
        builder.setImageDurationMs(endMs - startMs)
    } else {
        builder.setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).setEndPositionMs(endMs).build(),
        )
    }
    return builder.build()
}

internal data class FrameSize(val width: Int, val height: Int)

/** Fits [width] x [height] within [longest], with the even sides video encoders need. */
private fun fit(width: Int, height: Int, longest: Int): FrameSize? {
    if (width <= 0 || height <= 0) return null
    val scale = minOf(1f, longest.toFloat() / max(width, height))
    fun even(side: Int) = ((side * scale).roundToInt() / 2 * 2).coerceAtLeast(2)
    return FrameSize(even(width), even(height))
}

/** The picture size of the finished video: that of the first clip, upright. Blocking: call off the main thread. */
internal fun outputSize(clips: List<Clip>): FrameSize? {
    val first = clips.firstOrNull { it.kind != ClipKind.Audio } ?: return null
    return runCatching {
        if (first.kind == ClipKind.Image) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(first.path, options)
            val turned = ExifInterface(first.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) in 5..8
            // Photos are far larger than video needs to be.
            if (turned) fit(options.outHeight, options.outWidth, 1920) else fit(options.outWidth, options.outHeight, 1920)
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(first.path)
                fun read(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
                val width = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val height = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val turned = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
                if (turned) fit(height, width, 3840) else fit(width, height, 3840)
            } finally {
                retriever.release()
            }
        }
    }.getOrNull()
}

private fun volumeProcessor(volume: Float): AudioProcessor = ChannelMixingAudioProcessor().apply {
    putChannelMixingMatrix(ChannelMixingMatrix.create(1, 1).scaleBy(volume))
    putChannelMixingMatrix(ChannelMixingMatrix.create(2, 2).scaleBy(volume))
}

/** A fade in and out over a sound that is [lengthMs] long. Positions are counted from the start of that sound. */
private class Fade(private val lengthMs: Long, private val fadeInMs: Long, private val fadeOutMs: Long) : GainProcessor.GainProvider {
    private fun samples(ms: Long, rate: Int) = ms * rate / 1000

    override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float =
        fadeGain(samplePosition, samples(lengthMs, sampleRate), samples(fadeInMs, sampleRate), samples(fadeOutMs, sampleRate))

    override fun isUnityUntil(samplePosition: Long, sampleRate: Int): Long = when {
        getGainFactorAtSamplePosition(samplePosition, sampleRate) != 1f -> C.TIME_UNSET
        fadeOutMs == 0L -> C.TIME_END_OF_SOURCE
        else -> samples(lengthMs, sampleRate) - samples(fadeOutMs, sampleRate)
    }
}

/** One extra track: silence up to each sound, then the sound with its volume and fades. */
private fun layerSequence(heard: List<Heard>): EditedMediaItemSequence {
    val sequence = EditedMediaItemSequence.Builder()
    var cursorMs = 0L
    heard.forEach { (layer, lengthMs) ->
        if (layer.atMs > cursorMs) sequence.addGap((layer.atMs - cursorMs) * 1000)
        val audio = mutableListOf<AudioProcessor>()
        if (layer.volume != 1f) audio += volumeProcessor(layer.volume)
        if (layer.fadeInMs > 0 || layer.fadeOutMs > 0) {
            audio += GainProcessor(Fade(lengthMs, layer.fadeInMs, layer.fadeOutMs))
        }
        val item = MediaItem.Builder()
            .setUri(Uri.fromFile(File(layer.path)))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(layer.startMs)
                    .setEndPositionMs(layer.startMs + lengthMs)
                    .build(),
            )
            .build()
        val builder = EditedMediaItem.Builder(item).setRemoveVideo(true)
        if (audio.isNotEmpty()) builder.setEffects(Effects(audio, emptyList()))
        sequence.addItem(builder.build())
        cursorMs = layer.atMs + lengthMs
    }
    // A track that starts with silence has to say that it carries sound.
    sequence.experimentalSetForceAudioTrack(true)
    return sequence.build()
}

/**
 * The timeline as a Media3 Composition: every clip trimmed, with its speed and volume, one after the other, and the
 * Music and Voice tracks mixed underneath.
 * [size] is the picture size every clip is fitted into (letterboxed when its shape differs); null for audio.
 */
internal fun buildComposition(clips: List<Clip>, layers: List<AudioLayer>, size: FrameSize?): Composition {
    val audioOnly = clips.isAudioOnly
    val items = clips.map { clip ->
        val audio = mutableListOf<AudioProcessor>()
        val video = mutableListOf<Effect>()
        if (clip.speed != 1f) {
            audio += SonicAudioProcessor().apply { setSpeed(clip.speed) }
            video += SpeedChangeEffect(clip.speed)
        }
        if (clip.volume != 1f) audio += volumeProcessor(clip.volume)
        if (size != null) video += Presentation.createForWidthAndHeight(size.width, size.height, Presentation.LAYOUT_SCALE_TO_FIT)

        val builder = EditedMediaItem.Builder(clip.toMediaItem())
        if (clip.kind == ClipKind.Image) builder.setFrameRate(IMAGE_FRAME_RATE)
        if (audioOnly) builder.setRemoveVideo(true)
        if (audio.isNotEmpty() || video.isNotEmpty()) builder.setEffects(Effects(audio, video))
        builder.build()
    }
    val sequence = EditedMediaItemSequence.Builder(items)
    // Pictures and silent videos get silence, so they can sit next to clips that have sound.
    if (!audioOnly) sequence.experimentalSetForceAudioTrack(true)
    val sequences = mutableListOf(sequence.build())
    val total = clips.totalMs()
    Lane.entries.forEach { lane ->
        val heard = layers.heard(lane, total)
        if (heard.isNotEmpty()) sequences += layerSequence(heard)
    }
    return Composition.Builder(sequences).build()
}
