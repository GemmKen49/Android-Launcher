package com.avesdrop.suite.feature.music

import com.avesdrop.suite.core.media.LYRICS_EXTENSIONS
import com.avesdrop.suite.core.media.findSidecars
import java.io.File

/** One lyric line. [timeMs] is -1 for lyrics without timestamps. */
internal class LyricLine(val timeMs: Long, val text: String)

internal class Lyrics(val lines: List<LyricLine>, val synced: Boolean)

private val TIME_TAG = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]""")
private val OFFSET_TAG = Regex("""\[offset:\s*([+-]?\d+)\s*\]""", RegexOption.IGNORE_CASE)

/**
 * Parses LRC text: "[01:23.45]line", several timestamps on one line, and the [offset:ms] tag. Text with no
 * timestamps at all is kept as plain, unsynced lines.
 */
internal fun parseLrc(text: String): Lyrics {
    var offset = 0L
    val synced = ArrayList<LyricLine>()
    val plain = ArrayList<LyricLine>()
    for (raw in text.lineSequence()) {
        val line = raw.trim().trimStart('\uFEFF')
        if (line.isEmpty()) continue
        val offsetMatch = OFFSET_TAG.find(line)
        if (offsetMatch != null) {
            offset = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
            continue
        }
        val tags = TIME_TAG.findAll(line).toList()
        if (tags.isEmpty()) {
            // Header tags such as [ar:Artist] or [ti:Title] are not lyrics.
            if (!(line.startsWith("[") && line.contains(":") && line.endsWith("]"))) plain.add(LyricLine(-1L, line))
            continue
        }
        val body = line.substring(tags.last().range.last + 1).trim()
        for (tag in tags) {
            val minutes = tag.groupValues[1].toLong()
            val seconds = tag.groupValues[2].toLong()
            val fraction = tag.groupValues[3]
            val millis = if (fraction.isEmpty()) 0L else fraction.padEnd(3, '0').take(3).toLong()
            synced.add(LyricLine((minutes * 60_000L + seconds * 1000L + millis - offset).coerceAtLeast(0L), body))
        }
    }
    return if (synced.isNotEmpty()) Lyrics(synced.sortedBy { it.timeMs }, true) else Lyrics(plain, false)
}

/** The lyrics that sit next to [song] (song-1.opus + song-1.lrc), or null. Blocking: call off the main thread. */
internal fun loadLyrics(song: File): Lyrics? {
    val file = findSidecars(song, LYRICS_EXTENSIONS).firstOrNull() ?: return null
    val text = runCatching { file.readText() }.getOrNull() ?: return null
    val lyrics = parseLrc(text)
    return if (lyrics.lines.isEmpty()) null else lyrics
}
