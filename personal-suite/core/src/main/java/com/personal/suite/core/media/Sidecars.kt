package com.personal.suite.core.media

import java.io.File

/** Subtitle formats the Media Player understands, best first: SRT is tried before the others. */
val SUBTITLE_EXTENSIONS = listOf("srt", "vtt", "ass", "ssa")

/** Lyrics files that go with a song. */
val LYRICS_EXTENSIONS = listOf("lrc")

/**
 * The files next to [media] that belong to it: same name with one of [extensions] (video-1.webm + video-1.srt),
 * or the name followed by a language tag (video-1.en.srt). Exact names come first; the order of [extensions] decides
 * between formats. [siblings] is the folder's listing, so a whole folder can share one listing.
 */
fun findSidecars(media: File, extensions: List<String>, siblings: Array<File>? = media.parentFile?.listFiles()): List<File> {
    val files = siblings ?: return emptyList()
    val base = media.nameWithoutExtension
    val found = ArrayList<File>()
    for (extension in extensions) {
        files
            .filter { file ->
                file.isFile &&
                    file.extension.equals(extension, ignoreCase = true) &&
                    (file.nameWithoutExtension.equals(base, ignoreCase = true) ||
                        file.nameWithoutExtension.startsWith("$base.", ignoreCase = true))
            }
            .sortedBy { it.name.length }
            .forEach { found.add(it) }
    }
    return found
}

/** The language tag in "video-1.en.srt" ("en"), or null for "video-1.srt". */
fun sidecarLanguage(media: File, sidecar: File): String? {
    val tag = sidecar.nameWithoutExtension.removePrefix(media.nameWithoutExtension).removePrefix(".")
    return tag.takeIf { it.isNotEmpty() && it.length <= 8 && it.all { c -> c.isLetter() || c == '-' } }
}
