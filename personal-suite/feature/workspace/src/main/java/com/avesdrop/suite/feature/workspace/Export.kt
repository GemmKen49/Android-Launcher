@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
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
internal fun pictureSize(clip: Clip): FrameSize? = runCatching {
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

/** The size of the finished picture: the [canvas], or else the chosen shape, or else that of the first video or picture. */
internal fun outputSize(clips: List<Clip>, ratio: String, resolution: Int, canvas: FrameSize? = null): FrameSize? {
    if (clips.none { !it.isSound }) return null
    if (canvas != null) return canvas
    val parts = ratio.split(':').mapNotNull { it.toIntOrNull() }
    if (parts.size == 2) return frameSize(parts[0], parts[1], resolution)
    // A background only sets the shape when there is no other picture; a plain color has none to give.
    val first = clips.filter { (it.kind == ClipKind.Video || it.kind == ClipKind.Image) && !it.isDrawing && it.fill == 0 }
        .minWithOrNull(compareBy<Clip>({ it.background }, { it.row }, { it.atMs }))
        ?: return frameSize(16, 9, resolution) // nothing but words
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

/** A piece of sound on the timeline: [lengthMs] of the timeline from [atMs], taken from [startMs] of a file. */
internal data class SoundPart(
    val path: String,
    val startMs: Long,
    val endMs: Long,
    val atMs: Long,
    val lengthMs: Long,
    val speed: Float = 1f,
    val volume: Float = 1f,
    val fadeInMs: Long = 0L,
    val fadeOutMs: Long = 0L,
    val eq: List<Float> = emptyList(),
)

private fun Heard.part() = SoundPart(
    clip.path, clip.startMs, clip.startMs + (lengthMs * clip.speed).toLong(), clip.atMs, lengthMs,
    speed = clip.speed, volume = clip.volume, fadeInMs = clip.fadeInMs, fadeOutMs = clip.fadeOutMs, eq = clip.eq,
)

private fun Clip.videoSound() = SoundPart(path, startMs, endMs, atMs, timelineMs, speed = speed, volume = volume, eq = eq)

/** The parts, which don't overlap, one after another with silence between. */
private fun soundSequence(parts: List<SoundPart>): EditedMediaItemSequence {
    val sequence = EditedMediaItemSequence.Builder()
    var cursorMs = 0L
    parts.sortedBy { it.atMs }.forEach { part ->
        if (part.atMs > cursorMs) sequence.addGap((part.atMs - cursorMs) * 1000)
        val audio = mutableListOf<AudioProcessor>()
        if (part.speed != 1f) audio += SonicAudioProcessor().apply { setSpeed(part.speed) }
        if (part.volume != 1f) audio += volumeProcessor(part.volume)
        if (!isFlat(part.eq)) audio += EqualizerProcessor(part.eq)
        if (part.fadeInMs > 0 || part.fadeOutMs > 0) {
            audio += GainProcessor(Fade(part.lengthMs, part.fadeInMs, part.fadeOutMs))
        }
        val item = MediaItem.Builder()
            .setUri(Uri.fromFile(File(part.path)))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(part.startMs)
                    .setEndPositionMs(part.endMs)
                    .build(),
            )
            .build()
        val builder = EditedMediaItem.Builder(item).setRemoveVideo(true)
        if (audio.isNotEmpty()) builder.setEffects(Effects(audio, emptyList()))
        sequence.addItem(builder.build())
        cursorMs = part.atMs + part.lengthMs
    }
    sequence.experimentalSetForceAudioTrack(true)
    return sequence.build()
}

/** One clip of the main sequence. [size] is null when only its sound is wanted. */
private fun mainItem(clip: Clip, size: FrameSize?, muted: Boolean): EditedMediaItem {
    val audio = mutableListOf<AudioProcessor>()
    val video = mutableListOf<Effect>()
    if (clip.speed != 1f) {
        audio += SonicAudioProcessor().apply { setSpeed(clip.speed) }
        video += SpeedChangeEffect(clip.speed)
    }
    val volume = if (muted) 0f else clip.volume
    if (volume != 1f) audio += volumeProcessor(volume)
    if (volume > 0f && clip.kind == ClipKind.Video && !isFlat(clip.eq)) audio += EqualizerProcessor(clip.eq)
    if (size != null) {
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
        video += Presentation.createForWidthAndHeight(size.width, size.height, Presentation.LAYOUT_SCALE_TO_FIT)
    }
    val builder = EditedMediaItem.Builder(clip.toMediaItem())
    if (clip.kind == ClipKind.Image) builder.setFrameRate(IMAGE_FRAME_RATE)
    if (size == null) builder.setRemoveVideo(true)
    if (audio.isNotEmpty() || video.isNotEmpty()) builder.setEffects(Effects(audio, video))
    return builder.build()
}

/**
 * The export as Media3 takes it. When the bottom row is plain video and pictures from start to end it goes through as
 * it is, and only the rows above and the fades are drawn over it. Otherwise everything is drawn onto [black], a black
 * picture of the output's size. [size] is null when only the sound is wanted.
 *
 * [withSound] holds the ids of the video clips that have any sound.
 */
internal fun buildComposition(
    clips: List<Clip>,
    size: FrameSize?,
    muted: Boolean = false,
    withSound: Set<Long> = emptySet(),
    black: File? = null,
): Composition {
    val all = clips.played()
    val total = all.totalMs()
    val seen = all.filter { !it.isSound }
    val plain = size != null && seen.hasPlainBase { it.kind == ClipKind.Image && isAnimated(it.path) }
    val sequences = mutableListOf<EditedMediaItemSequence>()
    if (size != null) {
        val items = if (plain) {
            seen.filter { it.row == 0 }.sortedBy { it.atMs }.map { mainItem(it, size, muted) }
        } else {
            val base = Clip(0L, requireNotNull(black).path, "", total, 0L, total, kind = ClipKind.Image)
            listOf(mainItem(base, size, muted = false))
        }
        sequences += EditedMediaItemSequence.Builder(items).experimentalSetForceAudioTrack(true).build()
    }
    // Clips of one row never overlap, so each row of sounds, and of videos, is one sequence; all are heard together.
    all.heard().groupBy { it.clip.row }.forEach { (_, row) -> sequences += soundSequence(row.map { it.part() }) }
    if (!muted) {
        seen.filter { it.id in withSound && it.volume > 0f && !(plain && it.row == 0) }
            .groupBy { it.row }
            .forEach { (_, row) -> sequences += soundSequence(row.map { it.videoSound() }) }
    }
    val composition = Composition.Builder(sequences)
    if (size != null) {
        val fromRow = if (plain) 1 else BACKGROUND_ROW
        if (!plain || seen.any { it.row >= fromRow } || seen.fadings().isNotEmpty()) {
            val overlay: List<TextureOverlay> = listOf(SceneOnTop(seen, size, fromRow))
            composition.setEffects(Effects(emptyList(), listOf<Effect>(OverlayEffect(overlay))))
        }
    }
    return composition.build()
}

/** Everything from [fromRow] up and the fades, drawn as one picture over the whole frame. */
private class SceneOnTop(private val clips: List<Clip>, private val size: FrameSize, private val fromRow: Int) : BitmapOverlay() {
    private val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val fadings = clips.fadings()
    private var scene: Scene? = null

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        try {
            val drawing = scene ?: Scene(size.width, size.height).also { scene = it }
            bitmap.eraseColor(0)
            drawing.render(canvas, clips, presentationTimeUs / 1000, fadings, fromRow)
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
        return bitmap
    }

    override fun release() {
        super.release()
        scene?.close()
        scene = null
    }
}
