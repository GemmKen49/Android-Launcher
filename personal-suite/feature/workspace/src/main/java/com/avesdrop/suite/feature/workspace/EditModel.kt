package com.avesdrop.suite.feature.workspace

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A freehand line. Points are in the upright photo (0..1 each way); [width] is a fraction of the photo's shorter side. */
internal data class InkStroke(val color: Int, val width: Float, val points: List<Pair<Float, Float>>)

/** A piece of text centered at (x, y) of the upright photo; [size] is a fraction of the photo's shorter side. */
internal data class TextNote(val text: String, val x: Float, val y: Float, val color: Int, val size: Float)

/**
 * Everything the Editor does to one photo, as settings rather than pixels, so an edit can be saved while you do
 * something else and picked up again. Order of work: rotate and flip, color, ink and text, then crop.
 * [crop] is in the rotated/flipped picture.
 */
internal data class EditRecipe(
    val path: String,
    val turns: Int = 0,
    val flip: Boolean = false,
    val crop: CropFractions = CropFractions(0f, 0f, 1f, 1f),
    val brightness: Float = 0f, // -1..1
    val contrast: Float = 1f, // 0.5..1.5
    val saturation: Float = 1f, // 0..2
    val strokes: List<InkStroke> = emptyList(),
    val texts: List<TextNote> = emptyList(),
) {
    val hasAdjustments: Boolean get() = brightness != 0f || contrast != 1f || saturation != 1f
    val hasAnnotations: Boolean get() = strokes.isNotEmpty() || texts.isNotEmpty()

    /** True once something was changed, so replacing this edit by another one should ask first. */
    val isChanged: Boolean
        get() = turns != 0 || flip || crop != CropFractions(0f, 0f, 1f, 1f) || hasAdjustments || hasAnnotations
}

// ---------------------------------------------------------------------------------------------------------------
// Saving the work in progress
// ---------------------------------------------------------------------------------------------------------------

private fun floats(vararg values: Float): JSONArray {
    val array = JSONArray()
    for (value in values) array.put(value.toDouble())
    return array
}

private fun EditRecipe.toJson(): String {
    val strokeArray = JSONArray()
    for (stroke in strokes) {
        val flat = JSONArray()
        for ((x, y) in stroke.points) {
            flat.put(x.toDouble())
            flat.put(y.toDouble())
        }
        strokeArray.put(JSONObject().put("c", stroke.color).put("w", stroke.width.toDouble()).put("p", flat))
    }
    val textArray = JSONArray()
    for (note in texts) {
        textArray.put(
            JSONObject().put("t", note.text).put("x", note.x.toDouble()).put("y", note.y.toDouble())
                .put("c", note.color).put("s", note.size.toDouble()),
        )
    }
    return JSONObject()
        .put("path", path)
        .put("turns", turns)
        .put("flip", flip)
        .put("crop", floats(crop.left, crop.top, crop.right, crop.bottom))
        .put("brightness", brightness.toDouble())
        .put("contrast", contrast.toDouble())
        .put("saturation", saturation.toDouble())
        .put("strokes", strokeArray)
        .put("texts", textArray)
        .toString()
}

private fun decodeRecipe(json: String): EditRecipe {
    val o = JSONObject(json)
    val crop = o.getJSONArray("crop")
    val strokes = ArrayList<InkStroke>()
    val strokeArray = o.getJSONArray("strokes")
    for (i in 0 until strokeArray.length()) {
        val s = strokeArray.getJSONObject(i)
        val flat = s.getJSONArray("p")
        val points = ArrayList<Pair<Float, Float>>()
        var k = 0
        while (k + 1 < flat.length()) {
            points.add(Pair(flat.getDouble(k).toFloat(), flat.getDouble(k + 1).toFloat()))
            k += 2
        }
        strokes.add(InkStroke(s.getInt("c"), s.getDouble("w").toFloat(), points))
    }
    val texts = ArrayList<TextNote>()
    val textArray = o.getJSONArray("texts")
    for (i in 0 until textArray.length()) {
        val t = textArray.getJSONObject(i)
        texts.add(TextNote(t.getString("t"), t.getDouble("x").toFloat(), t.getDouble("y").toFloat(), t.getInt("c"), t.getDouble("s").toFloat()))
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
        strokes = strokes,
        texts = texts,
    )
}

/** The one edit in progress, kept in the app's storage. */
internal object EditStore {
    private fun file(context: Context) = File(context.applicationContext.filesDir, "gallery_editor.json")

    fun load(context: Context): EditRecipe? =
        runCatching { decodeRecipe(file(context).readText()) }.getOrNull()?.takeIf { File(it.path).isFile }

    /** Saves [recipe], or forgets the edit when it is null. */
    fun save(context: Context, recipe: EditRecipe?) {
        val target = file(context)
        if (recipe == null) {
            target.delete()
        } else {
            runCatching { target.writeText(recipe.toJson()) }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Geometry and drawing shared by the preview and the export
// ---------------------------------------------------------------------------------------------------------------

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

/** A 4x5 color matrix for brightness, contrast (around mid-gray) and saturation. */
internal fun adjustMatrix(brightness: Float, contrast: Float, saturation: Float): FloatArray {
    val s = saturation
    val lr = 0.213f
    val lg = 0.715f
    val lb = 0.072f
    val c = contrast
    val shift = ((0.5f - 0.5f * c) + brightness) * 255f
    return floatArrayOf(
        c * (lr * (1 - s) + s), c * (lg * (1 - s)), c * (lb * (1 - s)), 0f, shift,
        c * (lr * (1 - s)), c * (lg * (1 - s) + s), c * (lb * (1 - s)), 0f, shift,
        c * (lr * (1 - s)), c * (lg * (1 - s)), c * (lb * (1 - s) + s), 0f, shift,
        0f, 0f, 0f, 1f, 0f,
    )
}

/**
 * Draws the ink and the text of [recipe]. [toPx] turns a point of the shown picture (0..1 each way) into canvas
 * pixels, and [unit] is the length in pixels of the picture's shorter side, which sizes lines and text.
 */
internal fun drawAnnotations(canvas: Canvas, recipe: EditRecipe, toPx: (Float, Float) -> PointF, unit: Float) {
    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    for (stroke in recipe.strokes) {
        if (stroke.points.isEmpty()) continue
        line.color = stroke.color
        line.strokeWidth = (stroke.width * unit).coerceAtLeast(1f)
        val points = stroke.points.map { (x, y) ->
            val (u, v) = mapToDisplay(x, y, recipe.turns, recipe.flip)
            toPx(u, v)
        }
        if (points.size == 1) {
            canvas.drawPoint(points[0].x, points[0].y, line)
        } else {
            val path = Path()
            path.moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)
            canvas.drawPath(path, line)
        }
    }

    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        color = 0xAA000000.toInt()
    }
    for (note in recipe.texts) {
        val size = note.size * unit
        fill.textSize = size
        outline.textSize = size
        outline.strokeWidth = size * 0.12f
        val (u, v) = mapToDisplay(note.x, note.y, recipe.turns, recipe.flip)
        val at = toPx(u, v)
        val baseline = at.y + size * 0.35f
        canvas.drawText(note.text, at.x, baseline, outline)
        fill.color = note.color
        canvas.drawText(note.text, at.x, baseline, fill)
    }
}
