package com.avesdrop.suite.feature.workspace

// The row under everything: pictures, videos and colors that fill the frame behind the rest. Plain Kotlin.

/** Where background clips are kept: below the first row. */
internal const val BACKGROUND_ROW = -1

/** A repeat shorter than this is not worth a piece of its own. */
private const val MIN_REPEAT_MS = 40L
private const val MAX_REPEATS = 2000

/**
 * The clips as they are shown and exported: a background set to the entire video lasts exactly as long as it, a video
 * starting over as often as that takes. The repeats keep the id of their clip, only one of them being on at a time.
 */
internal fun List<Clip>.played(): List<Clip> {
    if (none { it.entire }) return this
    val total = totalMs()
    return flatMap { clip ->
        val length = clip.timelineMs
        when {
            !clip.entire -> listOf(clip)
            clip.isStill -> listOf(clip.copy(atMs = 0L, startMs = 0L, endMs = total))
            length <= 0L -> emptyList()
            else -> (0L until total step length).take(MAX_REPEATS).mapNotNull { at ->
                val rest = total - at
                when {
                    rest >= length -> clip.copy(atMs = at)
                    rest < MIN_REPEAT_MS && at > 0L -> null
                    else -> clip.copy(atMs = at, endMs = clip.startMs + (rest * clip.speed).toLong())
                }
            }
        }
    }
}

/** Background clips share one row, so each starts no earlier than the one before it ends. */
internal fun List<Clip>.inOneRow(): List<Clip> {
    var end = 0L
    val places = HashMap<Long, Long>()
    filter { it.background }.sortedBy { it.atMs }.forEach { clip ->
        val at = if (clip.entire) 0L else maxOf(clip.atMs, end)
        places[clip.id] = at
        if (!clip.entire) end = at + clip.timelineMs
    }
    return map { clip -> places[clip.id]?.let { clip.copy(atMs = it, row = BACKGROUND_ROW) } ?: clip }
}
