@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.common.Effect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import java.io.File

/** The timeline as a Media3 Composition: every clip trimmed, with its speed and volume, one after the other. */
internal fun buildComposition(clips: List<Clip>): Composition {
    val items = clips.map { clip ->
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(File(clip.path)))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(clip.startMs)
                    .setEndPositionMs(clip.endMs)
                    .build(),
            )
            .build()

        val audio = mutableListOf<AudioProcessor>()
        val video = mutableListOf<Effect>()
        if (clip.speed != 1f) {
            audio += SonicAudioProcessor().apply { setSpeed(clip.speed) }
            video += SpeedChangeEffect(clip.speed)
        }
        if (clip.volume != 1f) {
            audio += ChannelMixingAudioProcessor().apply {
                putChannelMixingMatrix(ChannelMixingMatrix.create(1, 1).scaleBy(clip.volume))
                putChannelMixingMatrix(ChannelMixingMatrix.create(2, 2).scaleBy(clip.volume))
            }
        }
        val builder = EditedMediaItem.Builder(mediaItem)
        if (audio.isNotEmpty() || video.isNotEmpty()) builder.setEffects(Effects(audio, video))
        builder.build()
    }
    return Composition.Builder(EditedMediaItemSequence.Builder(items).build()).build()
}
