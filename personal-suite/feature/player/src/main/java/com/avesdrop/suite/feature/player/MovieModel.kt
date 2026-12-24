package com.avesdrop.suite.feature.player

import java.io.File
import java.util.Locale

// How the season folders of one title become one film. No Android code here.

/** One playable file of a film, with what its pill shows ("01", "Recap"). */
internal class MovieFile(val file: File, val label: String)

/**
 * A strip of pills. [title] is its kind ("Episodes", "Extras", "Extra 1", "Recaps") and with [folder] rebuilds the
 * queue of a playing tab; [heading] is what is shown above it ("Season 2").
 */
internal class MovieSection(val title: String, val files: List<MovieFile>, val folder: File, val heading: String = title)

/** One "Title [SEASON n]" folder as found on disk, with its extras folders. */
internal class ScannedMovie(
    val folder: File,
    val title: String,
    val season: Int?,
    val sections: List<MovieSection>,
    val extraFolders: List<File>,
)

/** Folders with the same title belong together; within one, no season first, then by season number. */
internal fun groupByTitle(scanned: List<ScannedMovie>): List<List<ScannedMovie>> =
    scanned.groupBy { it.title.lowercase() }.values.map { group -> group.sortedBy { it.season ?: -1 } }

private fun extraNumber(title: String): Int = title.substringAfter(' ', "").toIntOrNull() ?: 0

/**
 * The strips of one film: the episodes of each season on their own, then the extras and recaps of all seasons
 * together, their pills marked "S1", "S2" when there is more than one season to tell apart.
 */
internal fun showSections(group: List<ScannedMovie>): List<MovieSection> {
    val result = ArrayList<MovieSection>()
    for (season in group) {
        season.sections.filter { it.title == "Episodes" }.forEach { section ->
            val heading = season.season?.let { "Season $it" } ?: "Episodes"
            result.add(MovieSection("Episodes", section.files, season.folder, heading))
        }
    }
    val shared = group.flatMap { season -> season.sections.map { it.title } }
        .filter { it != "Episodes" }
        .distinct()
        .sortedWith(compareBy({ if (it == "Recaps") 1 else 0 }, { extraNumber(it) }))
    val mark = group.size > 1
    for (title in shared) {
        val files = group.flatMap { season ->
            season.sections.filter { it.title == title }.flatMap { it.files }.map { entry ->
                if (mark && season.season != null) MovieFile(entry.file, "S${season.season} · ${entry.label}") else entry
            }
        }.distinctBy { it.file.path } // two folders of one season must not list a file twice
        result.add(MovieSection(title, files, group.first().folder))
    }
    return result
}

/** "Season 1, 12 episodes" for one season, "Seasons: 1, 2, 3 · 36 episodes" for more. */
internal fun countText(seasons: List<Int>, episodes: Int): String {
    val noun = if (episodes == 1) "1 episode" else "$episodes episodes"
    return when (seasons.size) {
        0 -> noun
        1 -> "Season ${seasons.first()}, $noun"
        else -> "Seasons: ${seasons.joinToString(", ")} · $noun"
    }
}

/** "2h 05m", "23m" or "45s". */
internal fun lengthText(ms: Long): String {
    val seconds = ms / 1000
    return when {
        seconds >= 3600 -> String.format(Locale.ROOT, "%dh %02dm", seconds / 3600, seconds % 3600 / 60)
        seconds >= 60 -> "${seconds / 60}m"
        else -> "${seconds}s"
    }
}
