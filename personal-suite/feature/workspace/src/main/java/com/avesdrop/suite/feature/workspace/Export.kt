@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import java.io.File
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

/** Width and height of a clip's picture, upright, or null when it can't be read. */
private fun pictureSize(clip: Clip): FrameSize? = runCatching {
    if (clip.kind == ClipKind.Image) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(clip.path, options)
        val turned = ExifInterface(clip.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) in 5..8
        if (turned) FrameSize(options.outHeight, options.outWidth) else FrameSize(options.outWidth, options.outHeight)
    } else {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(clip.path)
            fun read(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
            val width = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val turned = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
            if (turned) FrameSize(height, width) else FrameSize(width, height)
        } finally {
            retriever.release()
        }
    }
}.getOrNull()?.takeIf { it.width > 0 && it.height > 0 }

/**
 * The picture size of the finished video: the shape is [ratio] ("9:16"), or that of the first clip when it is "",
 * and the shorter side is [resolution]. Blocking: call off the main thread.
 */
internal fun outputSize(clips: List<Clip>, ratio: String, resolution: Int): FrameSize? {
    val first = clips.firstOrNull { it.kind != ClipKind.Audio } ?: return null
    val parts = ratio.split(':').mapNotNull { it.toIntOrNull() }
    if (parts.size == 2) return frameSize(parts[0], parts[1], resolution)
    // The first clip's shape as it is after its crop and turn.
    val source = pictureSize(first) ?: return null
    val (width, height) = shownSize(source.width.toFloat(), source.height.toFloat(), first)
    return frameSize(width.roundToInt().coerceAtLeast(2), height.roundToInt().coerceAtLeast(2), resolution)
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
 * [overlays] are drawn over the finished picture, text and pictures with their drawing made for that size; [sounds]
 * are those of the videos among them.
 */
internal fun buildComposition(
    clips: List<Clip>,
    layers: List<AudioLayer>,
    size: FrameSize?,
    overlays: List<Pair<Overlay, Bitmap?>> = emptyList(),
    sounds: List<Heard> = emptyList(),
): Composition {
    val audioOnly = clips.isAudioOnly
    val items = clips.map { clip ->
        val audio = mutableListOf<AudioProcessor>()
        val video = mutableListOf<Effect>()
        if (clip.speed != 1f) {
            audio += SonicAudioProcessor().apply { setSpeed(clip.speed) }
            video += SpeedChangeEffect(clip.speed)
        }
        if (clip.volume != 1f) audio += volumeProcessor(clip.volume)
        if (size != null) {
            // In the order the preview does them; all before the fitting, so black bars stay black.
            if (clip.crop != FULL_CROP) {
                val c = clip.crop
                video += Crop(2 * c.left - 1, 2 * c.right - 1, 1 - 2 * c.bottom, 1 - 2 * c.top)
            }
            if (clip.turns != 0 || clip.mirror) {
                video += ScaleAndRotateTransformation.Builder()
                    .setScale(if (clip.mirror) -1f else 1f, 1f)
                    .setRotationDegrees(-90f * clip.turns) // Media3 turns counterclockwise
                    .build()
            }
            if (!clip.look.isPlain) {
                val colors = glColorMatrix(lookMatrix(clip.look))
                video += RgbMatrix { _, _ -> colors }
            }
        }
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
    // Each sound of a video on top is a track of its own, as they may overlap.
    sounds.forEach { sequences += layerSequence(listOf(it)) }
    val composition = Composition.Builder(sequences)
    if (size != null) {
        // These come after each clip's own effects, so they see the whole picture and the time on the timeline.
        val tops: List<TextureOverlay> = overlays.mapNotNull { (overlay, picture) ->
            when {
                overlay.kind == OverlayKind.Video -> VideoOnTop(overlay, size.width)
                picture != null -> PictureOnTop(overlay, picture, size.width)
                else -> null
            }
        } + clips.fadings().map { FadeOnTop(it, size) } // the fades cover everything
        // One effect takes only so many, hence the groups.
        val effects: List<Effect> = tops.chunked(8).map { OverlayEffect(it) }
        if (effects.isNotEmpty()) composition.setEffects(Effects(emptyList(), effects))
    }
    return composition.build()
}

// Places are fractions from the top left here, but run from -1 to 1 and upwards there; turning is the other way too.
private fun placed(overlay: Overlay, alpha: Float): OverlaySettings = StaticOverlaySettings.Builder()
    .setAlphaScale(alpha)
    .setBackgroundFrameAnchor(overlay.x * 2 - 1, 1 - overlay.y * 2)
    .setOverlayFrameAnchor(0f, 0f)
    .setRotationDegrees(-overlay.rotation)
    .build()

/** A text or picture, visible only during its time. */
private class PictureOnTop(private val overlay: Overlay, private val picture: Bitmap, frameWidth: Int) : BitmapOverlay() {
    private val shown = placed(overlay, 1f)
    private val hidden = placed(overlay, 0f)

    /** The picture without the green screen, for the time before and after it. */
    private val plain: Bitmap by lazy { renderOverlay(overlay.copy(keys = emptyList()), frameWidth) ?: picture }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val timeMs = presentationTimeUs / 1000
        val partTime = overlay.keys.isNotEmpty() && overlay.isShownAt(timeMs) && !overlay.isKeyedAt(timeMs)
        return if (partTime) plain else picture
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
        if (overlay.isShownAt(presentationTimeUs / 1000)) shown else hidden
}

/** A video on top: the frame for each moment is decoded as the export reaches it. */
private class VideoOnTop(private val overlay: Overlay, frameWidth: Int) : BitmapOverlay() {
    private val width = even((overlay.size * frameWidth).roundToInt().coerceAtMost(4096))
    private val shown = placed(overlay, 1f)
    private val hidden = placed(overlay, 0f)
    private val nothing = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private var reader: FrameReader? = null

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val timeMs = presentationTimeUs / 1000
        if (!overlay.isShownAt(timeMs)) {
            // Its time is over, so its decoder is given back for others to use.
            if (timeMs >= overlay.endAtMs) close()
            return nothing
        }
        try {
            val open = reader ?: FrameReader(overlay.path, overlay.keys, overlay.keyStrength).also { reader = it }
            val sourceUs = (overlay.startMs + timeMs - overlay.atMs) * 1000
            return open.frameAt(sourceUs, width, overlay.isKeyedAt(timeMs)) ?: nothing
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
        if (overlay.isShownAt(presentationTimeUs / 1000)) shown else hidden

    private fun close() {
        reader?.close()
        reader = null
    }

    override fun release() {
        super.release()
        close()
    }
}

/** A plain color over the whole picture, coming and going. */
private class FadeOnTop(private val fading: Fading, private val frame: FrameSize) : BitmapOverlay() {
    private val color = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(fading.color) }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = color

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = StaticOverlaySettings.Builder()
        .setAlphaScale(fading.amountAt(presentationTimeUs / 1000))
        .setScale(frame.width / 2f, frame.height / 2f)
        .build()
}
