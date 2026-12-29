package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.ColorMatrixColorFilter
import kotlin.math.roundToInt
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything the Editor does to one photo, as settings rather than pixels, so an edit can be saved while you do
 * something else and picked up again. Order of work: color, erasing and the layers, then rotate and flip, then crop.
 * [crop] is in the rotated/flipped picture. [erased] is what was rubbed out of the photo itself and [layers] lie over
 * it, the first at the bottom. A canvas of [canvasWidth] x [canvasHeight] pixels (0 = none) replaces the crop as what
 * is exported, with the photo placed on it (see [canvasRegion]).
 */
internal data class EditRecipe(
    val path: String,
    val turns: Int = 0,
    val flip: Boolean = false,
    val crop: CropFractions = CropFractions(0f, 0f, 1f, 1f),
    val brightness: Float = 0f, // -1..1
    val contrast: Float = 1f, // 0.5..1.5
    val saturation: Float = 1f, // 0..2
    val filter: String = "", // see Look
    val erased: List<InkStroke> = emptyList(),
    val layers: List<Layer> = emptyList(),
    val canvasWidth: Int = 0,
    val canvasHeight: Int = 0,
    val photoScale: Float = 1f,
    val photoX: Float = 0f,
    val photoY: Float = 0f,
) {
    val look: Look get() = Look(filter, brightness, contrast, saturation)
    val hasAdjustments: Boolean get() = !look.isPlain
    val hasAnnotations: Boolean get() = erased.isNotEmpty() || layers.isNotEmpty()

    /** True once something was changed, so replacing this edit by another one should ask first. */
    val isChanged: Boolean
        get() = turns != 0 || flip || crop != CropFractions(0f, 0f, 1f, 1f) || hasAdjustments || hasAnnotations || canvasWidth > 0
}

// ---------------------------------------------------------------------------------------------------------------
// The work in progress, as text (kept in the project by ProjectStore)
// ---------------------------------------------------------------------------------------------------------------

private fun floats(vararg values: Float): JSONArray {
    val array = JSONArray()
    for (value in values) array.put(value.toDouble())
    return array
}

internal fun strokesJson(strokes: List<InkStroke>): JSONArray {
    val array = JSONArray()
    for (stroke in strokes) {
        val flat = JSONArray()
        for ((x, y) in stroke.points) {
            flat.put(x.toDouble())
            flat.put(y.toDouble())
        }
        array.put(JSONObject().put("c", stroke.color).put("w", stroke.width.toDouble()).put("e", stroke.erase).put("p", flat))
    }
    return array
}

internal fun strokesOf(array: JSONArray?): List<InkStroke> = List(array?.length() ?: 0) { i ->
    val s = requireNotNull(array).getJSONObject(i)
    val flat = s.getJSONArray("p")
    val points = List(flat.length() / 2) { k -> Pair(flat.getDouble(2 * k).toFloat(), flat.getDouble(2 * k + 1).toFloat()) }
    InkStroke(s.getInt("c"), s.getDouble("w").toFloat(), points, s.optBoolean("e"))
}

internal fun faceJson(face: TextFace): JSONObject = JSONObject()
    .put("c", face.color)
    .put("o", face.outline).put("oc", face.outlineColor).put("ow", face.outlineWidth.toDouble())
    .put("b", face.box).put("bc", face.boxColor).put("bp", face.boxPad.toDouble()).put("ba", face.boxAlpha.toDouble())

internal fun faceOf(o: JSONObject): TextFace {
    val d = TextFace()
    return TextFace(
        color = o.optInt("c", d.color),
        outline = o.optBoolean("o", d.outline),
        outlineColor = o.optInt("oc", d.outlineColor),
        outlineWidth = o.optDouble("ow", d.outlineWidth.toDouble()).toFloat(),
        box = o.optBoolean("b", d.box),
        boxColor = o.optInt("bc", d.boxColor),
        boxPad = o.optDouble("bp", d.boxPad.toDouble()).toFloat(),
        boxAlpha = o.optDouble("ba", d.boxAlpha.toDouble()).toFloat(),
    )
}

// A photo's text keeps its lettering beside the rest, in one object.
private fun noteJson(note: TextNote): JSONObject = faceJson(note.face)
    .put("t", note.text).put("x", note.x.toDouble()).put("y", note.y.toDouble()).put("s", note.size.toDouble())
    .put("r", note.rotation.toDouble())

private fun noteOf(o: JSONObject): TextNote = TextNote(
    text = o.getString("t"),
    x = o.getDouble("x").toFloat(),
    y = o.getDouble("y").toFloat(),
    size = o.getDouble("s").toFloat(),
    rotation = o.optDouble("r", 0.0).toFloat(),
    face = faceOf(o),
)

private fun pictureJson(picture: Picture): JSONObject = JSONObject()
    .put("path", picture.path).put("x", picture.x.toDouble()).put("y", picture.y.toDouble())
    .put("s", picture.size.toDouble()).put("a", picture.ratio.toDouble()).put("r", picture.rotation.toDouble())
    .put("crop", floats(picture.crop.left, picture.crop.top, picture.crop.right, picture.crop.bottom))
    .put("f", picture.frame)
    .put("brightness", picture.look.brightness.toDouble()).put("contrast", picture.look.contrast.toDouble())
    .put("saturation", picture.look.saturation.toDouble()).put("filter", picture.look.filter)

private fun cropOf(array: JSONArray): CropFractions = CropFractions(
    array.getDouble(0).toFloat(), array.getDouble(1).toFloat(), array.getDouble(2).toFloat(), array.getDouble(3).toFloat(),
)

private fun pictureOf(o: JSONObject): Picture = Picture(
    path = o.getString("path"),
    x = o.getDouble("x").toFloat(),
    y = o.getDouble("y").toFloat(),
    size = o.getDouble("s").toFloat(),
    ratio = o.getDouble("a").toFloat(),
    rotation = o.optDouble("r", 0.0).toFloat(),
    crop = cropOf(o.getJSONArray("crop")),
    frame = o.optInt("f", -1),
    look = Look(
        o.optString("filter"),
        o.optDouble("brightness", 0.0).toFloat(),
        o.optDouble("contrast", 1.0).toFloat(),
        o.optDouble("saturation", 1.0).toFloat(),
    ),
)

internal fun EditRecipe.toJson(): String {
    val layerArray = JSONArray()
    for (layer in layers) {
        val o = JSONObject().put("id", layer.id).put("strokes", strokesJson(layer.strokes))
        layer.note?.let { o.put("note", noteJson(it)) }
        layer.picture?.let { o.put("picture", pictureJson(it)) }
        if (layer.background) o.put("background", true).put("fill", layer.fill)
        layerArray.put(o)
    }
    return JSONObject()
        .put("path", path)
        .put("turns", turns)
        .put("flip", flip)
        .put("crop", floats(crop.left, crop.top, crop.right, crop.bottom))
        .put("brightness", brightness.toDouble())
        .put("contrast", contrast.toDouble())
        .put("saturation", saturation.toDouble())
        .put("filter", filter)
        .put("erased", strokesJson(erased))
        .put("layers", layerArray)
        .put("canvasW", canvasWidth)
        .put("canvasH", canvasHeight)
        .put("photoScale", photoScale.toDouble())
        .put("photoX", photoX.toDouble())
        .put("photoY", photoY.toDouble())
        .toString()
}

/** Edits saved before there were layers: the lines become one drawing, and each text a layer of its own. */
private fun oldLayers(o: JSONObject): List<Layer> {
    val layers = ArrayList<Layer>()
    val strokes = strokesOf(o.optJSONArray("strokes"))
    if (strokes.isNotEmpty()) layers.add(Layer(1L, strokes))
    val texts = o.optJSONArray("texts")
    for (i in 0 until (texts?.length() ?: 0)) {
        layers.add(Layer(layers.nextId(), note = noteOf(requireNotNull(texts).getJSONObject(i))))
    }
    return layers
}

internal fun decodeRecipe(json: String): EditRecipe {
    val o = JSONObject(json)
    val crop = o.getJSONArray("crop")
    val array = o.optJSONArray("layers")
    val layers = if (array == null) {
        oldLayers(o)
    } else {
        List(array.length()) { i ->
            val layer = array.getJSONObject(i)
            Layer(
                layer.getLong("id"),
                strokesOf(layer.optJSONArray("strokes")),
                layer.optJSONObject("note")?.let { noteOf(it) },
                layer.optJSONObject("picture")?.let { pictureOf(it) },
                background = layer.optBoolean("background"),
                fill = layer.optInt("fill"),
            )
        }
    }
    return EditRecipe(
        path = o.getString("path"),
        turns = o.getInt("turns"),
        flip = o.getBoolean("flip"),
        crop = CropFractions(
            crop.getDouble(0).toFloat(), crop.getDouble(1).toFloat(), crop.getDouble(2).toFloat(), crop.getDouble(3).toFloat(),
        ),
        brightness = o.getDouble("brightness").toFloat(),
        contrast = o.getDouble("contrast").toFloat(),
        saturation = o.getDouble("saturation").toFloat(),
        filter = o.optString("filter"),
        erased = strokesOf(o.optJSONArray("erased")),
        layers = layers,
        canvasWidth = o.optInt("canvasW"),
        canvasHeight = o.optInt("canvasH"),
        photoScale = o.optDouble("photoScale", 1.0).toFloat(),
        photoX = o.optDouble("photoX", 0.0).toFloat(),
        photoY = o.optDouble("photoY", 0.0).toFloat(),
    )
}

// ---------------------------------------------------------------------------------------------------------------
// Geometry and drawing shared by the preview and the export
// ---------------------------------------------------------------------------------------------------------------

/** The same part of the picture after what is shown is turned a quarter, [clockwise] or not. */
internal fun CropFractions.turned(clockwise: Boolean): CropFractions =
    if (clockwise) CropFractions(1f - bottom, left, 1f - top, right) else CropFractions(top, 1f - right, bottom, 1f - left)

/** The same part of the picture after what is shown is flipped left to right. */
internal fun CropFractions.mirrored(): CropFractions = CropFractions(1f - right, top, 1f - left, bottom)

/** Where a point of the upright photo ends up after [turns] clockwise quarter turns and an optional left-right flip. */
internal fun mapToDisplay(x: Float, y: Float, turns: Int, flip: Boolean): Pair<Float, Float> {
    var u: Float
    val v: Float
    when (((turns % 4) + 4) % 4) {
        1 -> {
            u = 1f - y
            v = x
        }
        2 -> {
            u = 1f - x
            v = 1f - y
        }
        3 -> {
            u = y
            v = 1f - x
        }
        else -> {
            u = x
            v = y
        }
    }
    if (flip) u = 1f - u
    return Pair(u, v)
}

/** The reverse of [mapToDisplay]: where a point of the shown picture sits in the upright photo. */
internal fun mapToSource(u: Float, v: Float, turns: Int, flip: Boolean): Pair<Float, Float> {
    val unflipped = if (flip) 1f - u else u
    return when (((turns % 4) + 4) % 4) {
        1 -> Pair(v, 1f - unflipped)
        2 -> Pair(1f - unflipped, 1f - v)
        3 -> Pair(1f - v, unflipped)
        else -> Pair(unflipped, v)
    }
}

// Text is measured at a fixed size and scaled, so that it keeps its shape at any size on screen or in the file.
private const val MEASURE = 100f
private const val LINE = 1.2f

/** Width and height of the box around a text, with its margin, in units of its size. */
internal fun textExtent(note: TextNote): Pair<Float, Float> {
    val paint = textPaint().apply { textSize = MEASURE }
    val lines = note.text.split('\n')
    val pad = if (note.face.box) note.face.boxPad else 0.1f
    val width = lines.maxOf { paint.measureText(it) } / MEASURE
    return Pair(width + 2 * pad, lines.size * LINE + 2 * pad)
}

private fun textPaint() = Paint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
    textAlign = Paint.Align.CENTER
}

internal fun linePaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
}

/** Draws one path, or takes it out of what is already there. */
internal fun drawStroke(canvas: Canvas, stroke: InkStroke, points: List<PointF>, width: Float, paint: Paint) {
    if (points.isEmpty()) return
    paint.xfermode = if (stroke.erase) PorterDuffXfermode(PorterDuff.Mode.DST_OUT) else null
    paint.color = if (stroke.erase) 0xFF000000.toInt() else stroke.color
    paint.strokeWidth = width
    val path = Path()
    path.moveTo(points[0].x, points[0].y)
    // A single touch is a dot.
    if (points.size == 1) path.lineTo(points[0].x + 0.01f, points[0].y)
    for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)
    canvas.drawPath(path, paint)
}

/** Draws strokes kept in photo points. */
private fun drawStrokes(canvas: Canvas, strokes: List<InkStroke>, recipe: EditRecipe, toPx: (Float, Float) -> PointF, unit: Float) {
    val paint = linePaint()
    for (stroke in strokes) {
        val points = stroke.points.map { (x, y) ->
            val (u, v) = mapToDisplay(x, y, recipe.turns, recipe.flip)
            toPx(u, v)
        }
        drawStroke(canvas, stroke, points, (stroke.width * unit).coerceAtLeast(1f), paint)
    }
}

private fun drawNote(canvas: Canvas, note: TextNote, erased: List<InkStroke>) {
    // The canvas is at the text's center, turned with it; one unit is the text size.
    val face = note.face
    val lines = note.text.split('\n')
    if (face.box) {
        val (w, h) = textExtent(note)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = face.boxColor
            alpha = (face.boxAlpha * 255).toInt().coerceIn(0, 255)
        }
        canvas.drawRoundRect(RectF(-w / 2, -h / 2, w / 2, h / 2), face.boxPad, face.boxPad, paint)
    }
    canvas.save()
    canvas.scale(1f / MEASURE, 1f / MEASURE)
    val fill = textPaint().apply {
        textSize = MEASURE
        color = face.color
    }
    val outline = textPaint().apply {
        textSize = MEASURE
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = face.outlineWidth * MEASURE
        color = face.outlineColor
    }
    lines.forEachIndexed { index, line ->
        val baseline = (index - (lines.size - 1) / 2f) * LINE * MEASURE + 0.35f * MEASURE
        if (face.outline && face.outlineWidth > 0f) canvas.drawText(line, 0f, baseline, outline)
        canvas.drawText(line, 0f, baseline, fill)
    }
    canvas.restore()
    val paint = linePaint()
    for (stroke in erased) drawStroke(canvas, stroke, stroke.points.map { PointF(it.first, it.second) }, stroke.width, paint)
}

/** The image of a picture layer: its part that is shown, [Picture.size] units wide around the origin. */
private fun drawPicture(canvas: Canvas, picture: Picture, bitmap: Bitmap?, erased: List<InkStroke>) {
    // The canvas is at the picture's center, turned with it; one unit is its width.
    val half = 0.5f / picture.shownRatio
    if (bitmap != null) {
        val crop = picture.crop
        val source = Rect(
            (crop.left * bitmap.width).roundToInt(),
            (crop.top * bitmap.height).roundToInt(),
            (crop.right * bitmap.width).roundToInt(),
            (crop.bottom * bitmap.height).roundToInt(),
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (!picture.look.isPlain) paint.colorFilter = ColorMatrixColorFilter(lookMatrix(picture.look))
        canvas.drawBitmap(bitmap, source, RectF(-0.5f, -half, 0.5f, half), paint)
    }
    val paint = linePaint()
    canvas.clipRect(-0.5f, -half, 0.5f, half) // drawing on an image stops at its edges
    for (stroke in erased) {
        val local = picture.local(stroke)
        drawStroke(canvas, local, local.points.map { PointF(it.first, it.second) }, local.width, paint)
    }
}

/**
 * Draws the layers of [recipe], bottom first. [toPx] turns a point of the shown picture (0..1 each way) into canvas
 * pixels, [unit] is the length in pixels of the picture's shorter side, which sizes lines and text, [area] is all of
 * what can be drawn on, and [pictures] gives the image of a picture layer (null while it is not there).
 */
internal fun drawLayers(
    canvas: Canvas,
    recipe: EditRecipe,
    toPx: (Float, Float) -> PointF,
    unit: Float,
    area: RectF,
    pictures: (Picture) -> Bitmap?,
) {
    recipe.layers.filter { !it.background }.forEach { drawLayer(canvas, it, recipe, toPx, unit, area, pictures) }
}

/** Draws the background of [recipe], which lies under the photo; the arguments are those of [drawLayers]. */
internal fun drawBackground(
    canvas: Canvas,
    recipe: EditRecipe,
    toPx: (Float, Float) -> PointF,
    unit: Float,
    area: RectF,
    pictures: (Picture) -> Bitmap?,
) {
    recipe.layers.filter { it.background }.forEach { drawLayer(canvas, it, recipe, toPx, unit, area, pictures) }
}

private fun drawLayer(
    canvas: Canvas,
    layer: Layer,
    recipe: EditRecipe,
    toPx: (Float, Float) -> PointF,
    unit: Float,
    area: RectF,
    pictures: (Picture) -> Bitmap?,
) {
    // Each layer on a sheet of its own, so that its eraser takes nothing from what lies below.
    val saved = canvas.saveLayer(area, null)
    val note = layer.note
    val picture = layer.picture
    if (picture != null) {
        val (u, v) = mapToDisplay(picture.x, picture.y, recipe.turns, recipe.flip)
        val at = toPx(u, v)
        canvas.translate(at.x, at.y)
        canvas.rotate(picture.rotation)
        canvas.scale(picture.size * unit, picture.size * unit)
        drawPicture(canvas, picture, pictures(picture), layer.strokes)
    } else if (note == null) {
        drawStrokes(canvas, layer.strokes, recipe, toPx, unit)
    } else {
        val (u, v) = mapToDisplay(note.x, note.y, recipe.turns, recipe.flip)
        val at = toPx(u, v)
        canvas.translate(at.x, at.y)
        canvas.rotate(note.rotation)
        canvas.scale(note.size * unit, note.size * unit)
        drawNote(canvas, note, layer.strokes)
    }
    canvas.restoreToCount(saved)
}

/** Puts what was drawn on the photo itself on it and takes what was erased out. The canvas must be a sheet that can be see-through. */
internal fun erasePhoto(canvas: Canvas, recipe: EditRecipe, toPx: (Float, Float) -> PointF, unit: Float) {
    drawStrokes(canvas, recipe.erased, recipe, toPx, unit)
}
