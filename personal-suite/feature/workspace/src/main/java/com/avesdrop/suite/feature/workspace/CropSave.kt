package com.avesdrop.suite.feature.workspace

import kotlin.math.max
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.min
import kotlin.math.roundToInt

/** The crop rectangle as fractions (0..1) of the upright image, so it is independent of any decode size. */
internal data class CropFractions(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal data class CropOutput(val file: File, val overwritten: Boolean)

/** Rotates by [quarterTurns] x 90 degrees clockwise, then optionally mirrors left-right. This is the order the editor shows. */
internal fun orient(bitmap: Bitmap, quarterTurns: Int, flipH: Boolean): Bitmap {
    val turns = ((quarterTurns % 4) + 4) % 4
    if (turns == 0 && !flipH) return bitmap
    val matrix = Matrix()
    if (turns != 0) matrix.postRotate(90f * turns)
    if (flipH) matrix.postScale(-1f, 1f)
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

/** Maps a rectangle drawn on the rotated/flipped image back onto the untouched source image. */
private fun toSourceSpace(c: CropFractions, quarterTurns: Int, flipH: Boolean): CropFractions {
    var left = c.left
    var right = c.right
    if (flipH) {
        left = 1f - c.right
        right = 1f - c.left
    }
    val top = c.top
    val bottom = c.bottom
    return when (((quarterTurns % 4) + 4) % 4) {
        1 -> CropFractions(top, 1f - right, bottom, 1f - left)
        2 -> CropFractions(1f - right, 1f - bottom, 1f - left, 1f - top)
        3 -> CropFractions(1f - bottom, left, 1f - top, right)
        else -> CropFractions(left, top, right, bottom)
    }
}

/** The longer side of a PDF page, in points. */
private const val PDF_SIDE = 2000f

/** Formats that can be re-encoded in place. Anything else (HEIC, GIF, ...) is only ever saved as a new JPEG copy. */
private val OVERWRITABLE = setOf("jpg", "jpeg", "png", "webp")

/** Tags carried over to a cropped JPEG so the date, place and camera info survive (the timeline sorts by date taken). */
private val EXIF_TAGS = listOf(
    "DateTime", "DateTimeOriginal", "DateTimeDigitized",
    "SubSecTime", "SubSecTimeOriginal", "SubSecTimeDigitized",
    "OffsetTime", "OffsetTimeOriginal", "OffsetTimeDigitized",
    "Make", "Model", "LensMake", "LensModel",
    "ExposureTime", "FNumber", "ExposureProgram", "PhotographicSensitivity", "ExposureBiasValue",
    "MeteringMode", "Flash", "FocalLength", "FocalLengthIn35mmFilm", "WhiteBalance",
    "GPSLatitude", "GPSLatitudeRef", "GPSLongitude", "GPSLongitudeRef",
    "GPSAltitude", "GPSAltitudeRef", "GPSTimeStamp", "GPSDateStamp",
)

/** Whether saving as [extension] leaves [path] the same kind of file, so that it can replace it. */
internal fun keepsType(path: String, extension: String): Boolean {
    val source = File(path).extension.lowercase()
    return source in OVERWRITABLE && (if (source == "jpeg") "jpg" else source) == extension
}

/**
 * Applies [recipe] (crop, rotate/flip, colors, drawing and text) to [item] and writes the result: as
 * a file of type [extension] next to the original, called [name] or "<original>_crop" when that is blank, or over the
 * original when [overwrite]. [fullWidth] x [fullHeight] is the
 * size of the upright photo. The file is written to a temporary name first, so a failure never damages the original.
 * [onScanned] runs on the main thread once MediaStore knows about the new file. Blocking: call off the main thread.
 */
internal fun saveEdit(
    context: Context,
    path: String,
    recipe: EditRecipe,
    fullWidth: Int,
    fullHeight: Int,
    overwrite: Boolean,
    name: String,
    extension: String,
    onScanned: () -> Unit,
): Result<CropOutput> = runCatching {
    val crop = recipe.crop
    val quarterTurns = recipe.turns
    val flipH = recipe.flip
    val source = File(path)
    val folder = requireNotNull(source.parentFile) { "The image has no folder" }
    require(!overwrite || keepsType(path, extension)) { "Only a file of the same type can replace the original" }

    val pdf = extension == "pdf"
    val format = when (extension) {
        "png" -> Bitmap.CompressFormat.PNG
        "webp" -> webpFormat()
        else -> Bitmap.CompressFormat.JPEG
    }
    val mime = when {
        pdf -> "application/pdf"
        format == Bitmap.CompressFormat.PNG -> "image/png"
        format == Bitmap.CompressFormat.JPEG -> "image/jpeg"
        else -> "image/webp"
    }
    val isJpeg = !pdf && format == Bitmap.CompressFormat.JPEG
    val exif = if (isJpeg) readExif(source) else emptyMap()

    // Cut the region out of the source first (small), then work on only that piece: colors, rotate/flip, ink and text.
    val piece = decodeCropped(source, toSourceSpace(crop, quarterTurns, flipH))
    val adjusted = adjustColors(piece, recipe)
    if (adjusted !== piece) piece.recycle()
    val rotated = orient(adjusted, quarterTurns, flipH)
    if (rotated !== adjusted) adjusted.recycle()
    val cropped = annotate(rotated, recipe, fullWidth, fullHeight) { picture, width ->
        // Sharp at the size it is drawn, but not larger than anything it is likely to be shown on.
        decodePicture(picture, width.coerceIn(64, 4096))
    }
    if (cropped !== rotated) rotated.recycle()
    try {
        val named = cleanName(name)
        val target = when {
            overwrite -> source
            named.isNotEmpty() -> freeFile(folder, named, extension)
            else -> uniqueCopy(source, extension)
        }
        val temp = File(folder, ".${target.name}.crop.tmp")
        try {
            temp.outputStream().use { out ->
                if (pdf) {
                    writePdf(cropped, out)
                } else {
                    // JPEG has no see-through, so those areas are saved as a checkerboard.
                    val flat = if (isJpeg && cropped.hasAlpha()) onChecks(cropped) else cropped
                    check(flat.compress(format, 95, out)) { "The image could not be encoded" }
                    if (flat !== cropped) flat.recycle()
                }
            }
            if (isJpeg) writeExif(temp, exif, cropped.width, cropped.height)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete() // gone already after a successful move
        }
        if (!overwrite) target.setLastModified(source.lastModified())

        MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.path), arrayOf(mime)) { _, _ ->
            Handler(Looper.getMainLooper()).post { onScanned() }
        }
        CropOutput(target, overwrite)
    } finally {
        cropped.recycle()
    }
}

private const val STILL_SIDE = 480

/** A small picture of a photo project as it would be saved (cropped, turned, drawn on) into [file]. Blocking. */
internal fun savePhotoStill(recipe: EditRecipe, file: File): Boolean = runCatching {
    val source = File(recipe.path)
    // The full size, upright; only the header of the file is needed for it.
    var fullWidth = 0
    var fullHeight = 0
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
        fullWidth = info.size.width
        fullHeight = info.size.height
        decoder.setTargetSize(1, 1)
    }.recycle()
    val small = if (recipe.hasCanvas) {
        val factor = min(1f, STILL_SIDE.toFloat() / max(recipe.canvasWidth, recipe.canvasHeight))
        recipe.copy(
            canvasWidth = (recipe.canvasWidth * factor).roundToInt().coerceAtLeast(1),
            canvasHeight = (recipe.canvasHeight * factor).roundToInt().coerceAtLeast(1),
        )
    } else {
        recipe
    }
    val piece = decodeCropped(source, toSourceSpace(recipe.crop, recipe.turns, recipe.flip), STILL_SIDE)
    val picture = annotate(orient(adjustColors(piece, recipe), recipe.turns, recipe.flip), small, fullWidth, fullHeight) { layer, width ->
        decodePicture(layer, width.coerceIn(64, STILL_SIDE))
    }
    file.parentFile?.mkdirs()
    val part = File(file.path + ".tmp")
    // PNG whatever the name says: it keeps what is see-through.
    part.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    if (!part.renameTo(file)) part.copyTo(file, overwrite = true)
    part.delete()
}.isSuccess

private fun onChecks(picture: Bitmap): Bitmap {
    val out = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
    Canvas(out).apply {
        drawColor(Color.WHITE)
        val side = maxOf(8, min(picture.width, picture.height) / 64)
        val gray = Paint().apply { color = 0xFFCCCCCC.toInt() }
        for (row in 0..picture.height / side) {
            for (column in row % 2..picture.width / side step 2) {
                val x = (column * side).toFloat()
                val y = (row * side).toFloat()
                drawRect(x, y, x + side, y + side, gray)
            }
        }
        drawBitmap(picture, 0f, 0f, null)
    }
    return out
}

/** A document of one page the shape of the picture, which keeps all its pixels. */
private fun writePdf(picture: Bitmap, out: OutputStream) {
    val scale = min(1f, PDF_SIDE / maxOf(picture.width, picture.height).toFloat())
    val document = PdfDocument()
    try {
        val info = PdfDocument.PageInfo.Builder(
            (picture.width * scale).roundToInt().coerceAtLeast(1),
            (picture.height * scale).roundToInt().coerceAtLeast(1),
            1,
        ).create()
        val page = document.startPage(info)
        page.canvas.scale(scale, scale)
        page.canvas.drawBitmap(picture, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        document.finishPage(page)
        document.writeTo(out)
    } finally {
        document.close()
    }
}

/** Brightness, contrast and saturation applied to a copy; the same bitmap comes back when nothing is adjusted. */
private fun adjustColors(source: Bitmap, recipe: EditRecipe): Bitmap {
    if (!recipe.hasAdjustments) return source
    val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    val paint = Paint().apply {
        colorFilter = ColorMatrixColorFilter(lookMatrix(recipe.look))
    }
    Canvas(out).drawBitmap(source, 0f, 0f, paint)
    return out
}

/**
 * Erases and draws the layers on the finished, cropped picture, at the same size they had in the preview. With a canvas
 * the picture is first put on it. [pictures] loads an image layer for drawing about that many pixels wide.
 */
private fun annotate(
    bitmap: Bitmap,
    recipe: EditRecipe,
    fullWidth: Int,
    fullHeight: Int,
    pictures: (Picture, Int) -> Bitmap?,
): Bitmap {
    if (!recipe.hasAnnotations && !recipe.hasCanvas) return bitmap
    val odd = ((recipe.turns % 4) + 4) % 4 % 2 != 0
    val displayWidth = if (odd) fullHeight else fullWidth
    val displayHeight = if (odd) fullWidth else fullHeight
    val region = recipe.canvasRegion(displayWidth.toFloat(), displayHeight.toFloat())
    val regionWidth = region.width.coerceAtLeast(0.0001f)
    val regionHeight = region.height.coerceAtLeast(0.0001f)
    val behind = recipe.layers.any { it.background }
    val target = when {
        recipe.hasCanvas -> Bitmap.createBitmap(recipe.canvasWidth, recipe.canvasHeight, Bitmap.Config.ARGB_8888)
        // The photo goes on top of its background, so it can't be what is drawn on.
        behind -> Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        bitmap.isMutable -> bitmap
        else -> requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, true))
    }
    // Output pixels per pixel of the full photo (below 1 when the decode had to be made smaller).
    val scale = target.width / (regionWidth * displayWidth)
    val canvas = Canvas(target)
    val toPx = { u: Float, v: Float -> PointF((u - region.left) / regionWidth * target.width, (v - region.top) / regionHeight * target.height) }
    val unit = min(displayWidth, displayHeight) * scale
    val area = RectF(0f, 0f, target.width.toFloat(), target.height.toFloat())
    val loaded = HashMap<Picture, Bitmap?>()
    val load = { picture: Picture ->
        loaded.getOrPut(picture) {
            requireNotNull(pictures(picture, (picture.size * unit / (picture.crop.right - picture.crop.left)).roundToInt())) {
                "An image on the photo can't be read: ${File(picture.path).name}"
            }
        }
    }
    drawBackground(canvas, recipe, toPx, unit, area, load)
    // The photo on a sheet of its own, so that what was erased from it shows the background.
    val sheet = if (behind) canvas.saveLayer(area, null) else -1
    if (recipe.hasCanvas || behind) {
        val from = toPx(recipe.crop.left, recipe.crop.top)
        val to = toPx(recipe.crop.right, recipe.crop.bottom)
        canvas.drawBitmap(bitmap, null, RectF(from.x, from.y, to.x, to.y), Paint(Paint.FILTER_BITMAP_FLAG))
    }
    // Or a PNG would lose what is see-through.
    if (recipe.erased.any { it.erase } || recipe.hasCanvas) target.setHasAlpha(true)
    if (recipe.erased.isNotEmpty()) {
        // What was drawn on the photo stops at its edges, also when the canvas is larger.
        val saved = canvas.save()
        val from = toPx(recipe.crop.left, recipe.crop.top)
        val to = toPx(recipe.crop.right, recipe.crop.bottom)
        canvas.clipRect(from.x, from.y, to.x, to.y)
        erasePhoto(canvas, recipe, toPx, unit)
        canvas.restoreToCount(saved)
    }
    if (behind) canvas.restoreToCount(sheet)
    drawLayers(canvas, recipe, toPx, unit, area, load)
    loaded.values.forEach { it?.recycle() }
    return target
}

@Suppress("DEPRECATION")
private fun webpFormat(): Bitmap.CompressFormat =
    if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

/** Decodes the image upright (EXIF rotation applied, like the viewer) and cuts out [crop]. Retries smaller if memory runs out. */
private fun decodeCropped(file: File, crop: CropFractions, wanted: Int = 0): Bitmap {
    var failure: Throwable? = null
    for (scale in floatArrayOf(1f, 0.5f, 0.25f)) {
        try {
            val full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                // With [wanted] set, only so large that the part cut out is about that long.
                val part = max((crop.right - crop.left) * info.size.width, (crop.bottom - crop.top) * info.size.height)
                val factor = if (wanted > 0) min(scale, wanted / part.coerceAtLeast(1f)) else scale
                if (factor < 1f) {
                    decoder.setTargetSize(
                        (info.size.width * factor).roundToInt().coerceAtLeast(1),
                        (info.size.height * factor).roundToInt().coerceAtLeast(1),
                    )
                }
            }
            val x = (crop.left * full.width).roundToInt().coerceIn(0, full.width - 1)
            val y = (crop.top * full.height).roundToInt().coerceIn(0, full.height - 1)
            val w = ((crop.right - crop.left) * full.width).roundToInt().coerceIn(1, full.width - x)
            val h = ((crop.bottom - crop.top) * full.height).roundToInt().coerceIn(1, full.height - y)
            val result = Bitmap.createBitmap(full, x, y, w, h)
            if (result !== full) full.recycle()
            return result
        } catch (e: OutOfMemoryError) {
            failure = e
        }
    }
    throw IllegalStateException("Not enough memory to crop this image", failure)
}

private fun uniqueCopy(source: File, ext: String): File {
    val folder = requireNotNull(source.parentFile)
    val base = source.nameWithoutExtension
    var candidate = File(folder, "${base}_crop.$ext")
    var number = 2
    while (candidate.exists()) {
        candidate = File(folder, "${base}_crop$number.$ext")
        number++
    }
    return candidate
}

private fun readExif(file: File): Map<String, String> =
    runCatching {
        val exif = ExifInterface(file.path)
        EXIF_TAGS.mapNotNull { tag -> exif.getAttribute(tag)?.let { tag to it } }.toMap()
    }.getOrDefault(emptyMap())

/** Best effort: a failure here leaves a valid JPEG without metadata. The pixels are already upright, so the rotation tag is reset. */
private fun writeExif(file: File, tags: Map<String, String>, width: Int, height: Int) {
    runCatching {
        val exif = ExifInterface(file.path)
        tags.forEach { (tag, value) -> exif.setAttribute(tag, value) }
        exif.setAttribute("Orientation", "1")
        exif.setAttribute("PixelXDimension", width.toString())
        exif.setAttribute("PixelYDimension", height.toString())
        exif.saveAttributes()
    }
}
