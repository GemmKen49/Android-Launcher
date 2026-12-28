package com.avesdrop.suite.feature.workspace

/**
 * The colors of a clip or photo: ready-made filters on top of the four adjustments. [filter] holds their ids in the
 * order they are applied, with commas between.
 */
internal data class Look(
    val filter: String = "",
    val brightness: Float = 0f, // -1..1
    val contrast: Float = 1f, // 0.5..1.5
    val saturation: Float = 1f, // 0..2
    val warmth: Float = 0f, // -1 (cool) .. 1 (warm)
) {
    val isPlain: Boolean get() = this == Look()

    val filters: List<Filter> get() = filter.split(',').mapNotNull { id -> Filter.entries.firstOrNull { it.id == id && it != Filter.None } }

    /** With [added] put on last, or taken off when it is already on. None takes them all off. */
    fun toggled(added: Filter): Look {
        val now = filters
        val next = when (added) {
            Filter.None -> emptyList()
            in now -> now - added
            else -> now + added
        }
        return copy(filter = next.joinToString(",") { it.id })
    }
}

// Color matrices are 4 rows of 5, as Android uses them: what goes into red, green, blue and alpha, then an offset (0..255).

private const val LR = 0.213f
private const val LG = 0.715f
private const val LB = 0.072f

private fun matrix(
    r: FloatArray,
    g: FloatArray,
    b: FloatArray,
): FloatArray = floatArrayOf(
    r[0], r[1], r[2], 0f, r[3],
    g[0], g[1], g[2], 0f, g[3],
    b[0], b[1], b[2], 0f, b[3],
    0f, 0f, 0f, 1f, 0f,
)

/** Gray, stretched by [contrast] around [middle] (0..1), which ends up at [middleBecomes]. */
private fun gray(contrast: Float = 1f, middle: Float = 0.5f, middleBecomes: Float = middle): FloatArray {
    val row = floatArrayOf(LR * contrast, LG * contrast, LB * contrast, (middleBecomes - contrast * middle) * 255f)
    return matrix(row, row, row)
}

/** A 4x5 color matrix for brightness, contrast (around mid-gray) and saturation. */
internal fun adjustMatrix(brightness: Float, contrast: Float, saturation: Float): FloatArray {
    val s = saturation
    val c = contrast
    val shift = ((0.5f - 0.5f * c) + brightness) * 255f
    return matrix(
        floatArrayOf(c * (LR * (1 - s) + s), c * (LG * (1 - s)), c * (LB * (1 - s)), shift),
        floatArrayOf(c * (LR * (1 - s)), c * (LG * (1 - s) + s), c * (LB * (1 - s)), shift),
        floatArrayOf(c * (LR * (1 - s)), c * (LG * (1 - s)), c * (LB * (1 - s) + s), shift),
    )
}

private fun tint(red: Float, green: Float, blue: Float): FloatArray =
    matrix(floatArrayOf(1f, 0f, 0f, red), floatArrayOf(0f, 1f, 0f, green), floatArrayOf(0f, 0f, 1f, blue))

/** The ready-made filters. [id] is what is saved. */
internal enum class Filter(val id: String, val label: String, val matrix: FloatArray?) {
    None("", "None", null),

    /** For pages and signs: paper goes white and ink goes black. Brightness moves the line between the two. */
    Text("text", "B&W text", gray(contrast = 2.8f, middle = 0.55f, middleBecomes = 0.62f)),
    Mono("mono", "Mono", gray()),
    Noir("noir", "Noir", gray(contrast = 1.45f, middleBecomes = 0.46f)),
    Sepia(
        "sepia", "Sepia",
        matrix(
            floatArrayOf(0.393f, 0.769f, 0.189f, 0f),
            floatArrayOf(0.349f, 0.686f, 0.168f, 0f),
            floatArrayOf(0.272f, 0.534f, 0.131f, 0f),
        ),
    ),
    Vivid("vivid", "Vivid", adjustMatrix(0f, 1.12f, 1.4f)),
    Warm("warm", "Warm", tint(18f, 4f, -20f)),
    Cool("cool", "Cool", tint(-18f, 0f, 20f)),
    Faded("fade", "Fade", adjustMatrix(0.05f, 0.8f, 0.85f)),
    Invert(
        "invert", "Invert",
        matrix(floatArrayOf(-1f, 0f, 0f, 255f), floatArrayOf(0f, -1f, 0f, 255f), floatArrayOf(0f, 0f, -1f, 255f)),
    ),
}

/** The single matrix that does [first] and then [then]. */
internal fun concat(first: FloatArray, then: FloatArray): FloatArray = FloatArray(20) { i ->
    val row = i / 5
    val col = i % 5
    var value = if (col == 4) then[row * 5 + 4] else 0f
    for (k in 0 until 4) value += then[row * 5 + k] * first[k * 5 + col]
    value
}

/** Everything [look] does to a color, as one Android color matrix: the adjustments first, then the filter. */
internal fun lookMatrix(look: Look): FloatArray {
    var result = adjustMatrix(look.brightness, look.contrast, look.saturation)
    if (look.warmth != 0f) result = concat(result, tint(look.warmth * 30f, 0f, -look.warmth * 30f))
    look.filters.forEach { filter -> filter.matrix?.let { result = concat(result, it) } }
    return result
}

/** The same matrix as OpenGL wants it for the export: 4x4, column by column, with colors running 0..1. */
internal fun glColorMatrix(android: FloatArray): FloatArray {
    val gl = FloatArray(16)
    for (row in 0 until 3) {
        for (col in 0 until 3) gl[col * 4 + row] = android[row * 5 + col]
        gl[12 + row] = android[row * 5 + 4] / 255f
    }
    gl[15] = 1f
    return gl
}
