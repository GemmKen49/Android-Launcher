package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// How a moment of the timeline looks. The export, the GIF and the cover are all drawn here, with the same placing as
// the preview.

private const val MAX_SIDE = 4096

/** A transparent picture with a clip's words, sized for a frame [frameWidth] pixels wide. */
internal fun renderText(clip: Clip, frameWidth: Int): Bitmap? {
    if (clip.text.isBlank()) return null
    val face = clip.face
    val textSize = (clip.scale * frameWidth).coerceAtLeast(4f)
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        this.textSize = textSize
        typeface = Typeface.DEFAULT_BOLD
        color = face.color
    }
    val wanted = clip.text.split('\n').maxOf { ceil(Layout.getDesiredWidth(it, paint)).toInt() }
    val width = wanted.coerceIn(1, (frameWidth * 0.95f).toInt().coerceAtLeast(1))
    val layout = StaticLayout.Builder.obtain(clip.text, 0, clip.text.length, paint, width)
        .setAlignment(Layout.Alignment.ALIGN_CENTER)
        .build()
    // Room around the words for half the outline, and for the box's margin when there is one.
    val margin = maxOf(0.25f, if (face.outline) face.outlineWidth / 2 else 0f, if (face.box) face.boxPad else 0f)
    val pad = ceil(textSize * margin).toInt()
    val bitmap = Bitmap.createBitmap(
        (width + 2 * pad).coerceAtMost(MAX_SIDE),
        (layout.height + 2 * pad).coerceAtMost(MAX_SIDE),
        Bitmap.Config.ARGB_8888,
    )
    val canvas = Canvas(bitmap)
    if (face.box) {
        val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = face.boxColor
            alpha = (face.boxAlpha * 255).roundToInt().coerceIn(0, 255)
        }
        val out = pad - textSize * face.boxPad
        val corner = textSize * face.boxPad
        canvas.drawRoundRect(RectF(out, out, bitmap.width - out, bitmap.height - out), corner, corner, box)
    }
    canvas.translate(pad.toFloat(), pad.toFloat())
    if (face.outline && face.outlineWidth > 0f) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = textSize * face.outlineWidth
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = face.outlineColor
        layout.draw(canvas)
        paint.style = Paint.Style.FILL
        paint.color = face.color
    }
    layout.draw(canvas)
    return bitmap
}

/** A picture with the clip's green screen colors made see-through. */
internal fun keyedCopy(picture: Bitmap, clip: Clip): Bitmap {
    val width = picture.width
    val height = picture.height
    val pixels = IntArray(width * height)
    picture.getPixels(pixels, 0, width, 0, 0, width, height)
    removeColors(pixels, clip.keys.map { ChromaKey.of(it, clip.keyStrength) })
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

/** A picture file at up to [side] pixels on its longer side. */
internal fun loadPicture(path: String, side: Int): Bitmap? = decodeFrame(path, 0L, side.coerceIn(1, MAX_SIDE), exact = true)

/**
 * Draws the clips of a timeline into frames of [frameWidth] x [frameHeight]. It keeps what it has read for the next
 * frame, so it is meant for moving forwards in time, from one thread at a time.
 */
internal class Scene(private val frameWidth: Int, private val frameHeight: Int) : Closeable {
    private class Still(val plain: Bitmap, var keyed: Bitmap? = null)

    private class Video(val reader: FrameReader, val colors: List<Int>, val strength: Int)

    private val stills = HashMap<Long, Still>()
    private val videos = HashMap<Long, Video>()
    private val moving = HashMap<String, MovingPicture?>()
    private val source = Rect()
    private val target = RectF()

    private fun still(clip: Clip): Still = stills.getOrPut(clip.id) {
        val bitmap = if (clip.kind == ClipKind.Text) {
            renderText(clip, frameWidth)
        } else {
            loadPicture(clip.path, (max(frameWidth, frameHeight) * max(1f, clip.scale)).roundToInt())
        }
        Still(bitmap ?: throw IOException("Couldn't draw ${clip.name}. Is its file still there?"))
    }

    private fun video(clip: Clip): Video {
        videos[clip.id]?.let { if (it.colors == clip.keys && it.strength == clip.keyStrength) return it }
        videos.remove(clip.id)?.reader?.close()
        return Video(FrameReader(clip.path, clip.keys, clip.keyStrength), clip.keys, clip.keyStrength).also { videos[clip.id] = it }
    }

    private fun draw(canvas: Canvas, clip: Clip, timeMs: Long) {
        val keyed = clip.isKeyedAt(timeMs)
        val picture: Bitmap
        val place: Placed
        if (clip.kind == ClipKind.Video) {
            val reader = video(clip).reader
            place = placed(clip, reader.width.toFloat(), reader.height.toFloat(), frameWidth.toFloat(), frameHeight.toFloat())
            // No sharper than the file, and no sharper than it is shown.
            val crop = clip.crop
            val wanted = even(min(reader.width.toFloat(), place.width / (crop.right - crop.left)).roundToInt())
            picture = reader.frameAt(clip.sourceAt(timeMs) * 1000, wanted, keyed) ?: return
        } else {
            val animation = if (clip.kind != ClipKind.Image) {
                null
            } else {
                moving.getOrElse(clip.path) { loadMoving(clip.path).also { moving[clip.path] = it } }
            }
            picture = if (animation != null) {
                val frame = animation.frameAt(timeMs - clip.atMs)
                if (keyed) keyedCopy(frame, clip) else frame
            } else {
                val still = still(clip)
                if (keyed) still.keyed ?: keyedCopy(still.plain, clip).also { still.keyed = it } else still.plain
            }
            place = placed(clip, picture.width.toFloat(), picture.height.toFloat(), frameWidth.toFloat(), frameHeight.toFloat())
        }
        val crop = clip.crop
        source.set(
            (crop.left * picture.width).roundToInt(), (crop.top * picture.height).roundToInt(),
            (crop.right * picture.width).roundToInt(), (crop.bottom * picture.height).roundToInt(),
        )
        target.set(-place.width / 2, -place.height / 2, place.width / 2, place.height / 2)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        if (!clip.look.isPlain) paint.colorFilter = ColorMatrixColorFilter(lookMatrix(clip.look))
        canvas.save()
        canvas.translate(clip.x * frameWidth, clip.y * frameHeight)
        canvas.rotate(clip.rotation + 90f * clip.turns)
        if (clip.mirror) canvas.scale(-1f, 1f)
        canvas.drawBitmap(picture, source, target, paint)
        canvas.restore()
    }

    /** Draws what [clips] show at [timeMs], the rows from [fromRow] up, and the fades over them. */
    fun render(canvas: Canvas, clips: List<Clip>, timeMs: Long, fadings: List<Fading>, fromRow: Int = 0) {
        // What is over is let go, as video decoders are few.
        videos.keys.toList().forEach { id ->
            val clip = clips.firstOrNull { it.id == id }
            if (clip == null || !clip.isShownAt(timeMs)) videos.remove(id)?.reader?.close()
        }
        clips.shownAt(timeMs).filter { it.row >= fromRow }.forEach { draw(canvas, it, timeMs) }
        fadings.forEach { fading ->
            val amount = fading.amountAt(timeMs)
            if (amount > 0f) canvas.drawColor(fading.color and 0xFFFFFF or ((amount * 255).roundToInt() shl 24))
        }
    }

    override fun close() {
        videos.values.forEach { it.reader.close() }
        videos.clear()
        stills.clear()
        moving.clear()
    }
}

/** The finished picture at [timeMs], on black, with every row, text, color change and fade. */
internal fun renderStill(clips: List<Clip>, size: FrameSize, timeMs: Long): Bitmap? = runCatching {
    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(android.graphics.Color.BLACK)
    val list = clips.played()
    val last = (list.totalMs() - 40).coerceAtLeast(0L)
    Scene(size.width, size.height).use { it.render(canvas, list, timeMs.coerceIn(0L, last), list.fadings()) }
    bitmap
}.getOrNull()

/** The picture that stands for the project: the chosen image in the video's shape, or the chosen moment. */
internal fun coverPicture(project: Project, resolution: Int): Bitmap? = runCatching {
    // A large canvas is drawn smaller when only a small picture is wanted.
    val canvas = project.canvas?.let {
        if (min(it.width, it.height) > resolution) frameSize(it.width, it.height, resolution) else it
    }
    val size = outputSize(project.clips, project.ratio, resolution, canvas) ?: return null
    if (project.coverImage && project.coverPath.isNotEmpty()) {
        val picture = loadPicture(project.coverPath, max(size.width, size.height)) ?: return null
        val scale = min(picture.width.toFloat() / size.width, picture.height.toFloat() / size.height)
        val w = (size.width * scale).roundToInt().coerceIn(1, picture.width)
        val h = (size.height * scale).roundToInt().coerceIn(1, picture.height)
        Bitmap.createBitmap(picture, (picture.width - w) / 2, (picture.height - h) / 2, w, h)
    } else {
        renderStill(project.clips, size, project.coverAtMs.coerceAtLeast(0L))
    }
}.getOrNull()

private val stillLock = Any()

/** Draws the project's thumbnail into [file], or removes it when there is nothing to show. */
internal fun saveStill(project: Project, file: File) = synchronized(stillLock) {
    runCatching {
        val picture = if (project.clips.isAudioOnly) null else coverPicture(project, 480)
        if (picture == null) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            val part = File(file.path + ".tmp")
            part.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (!part.renameTo(file)) part.copyTo(file, overwrite = true)
            part.delete()
        }
    }
    Unit
}

/** A black picture of the output's size, for Media3 to draw on. */
internal fun blackPicture(folder: File, size: FrameSize): File {
    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(android.graphics.Color.BLACK)
    val file = File(folder, ".black_${System.nanoTime()}.png")
    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return file
}

private const val GIF_FRAME_MS = 80L

/** Draws the timeline straight into a GIF, so that what nothing covers stays see-through. */
internal fun writeGif(
    clips: List<Clip>,
    size: FrameSize,
    cover: Bitmap?,
    target: File,
    cancelled: () -> Boolean,
    progress: (Float) -> Unit,
) {
    val list = clips.played()
    val total = list.totalMs()
    val fadings = list.fadings()
    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val pixels = IntArray(size.width * size.height)
    val delay = (GIF_FRAME_MS / 10).toInt()
    GifWriter(BufferedOutputStream(target.outputStream()), size.width, size.height, seeThrough = true).use { gif ->
        if (cover != null) {
            val scaled = Bitmap.createScaledBitmap(cover, size.width, size.height, true)
            scaled.getPixels(pixels, 0, size.width, 0, 0, size.width, size.height)
            gif.add(pixels, delay)
        }
        Scene(size.width, size.height).use { scene ->
            var time = 0L
            while (time < total) {
                if (cancelled()) throw Cancelled()
                bitmap.eraseColor(0)
                scene.render(canvas, list, time, fadings)
                bitmap.getPixels(pixels, 0, size.width, 0, 0, size.width, size.height)
                gif.add(pixels, delay)
                time += GIF_FRAME_MS
                progress(time.toFloat() / total)
            }
        }
    }
}
