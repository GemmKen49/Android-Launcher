package com.personal.suite.feature.player

import org.json.JSONObject

/**
 * What one tab shows. It is saved as the tab's data, so the whole session (including where each video was) survives
 * closing the window. A playing tab remembers the library page it came from, for the Back button.
 */
internal sealed interface PlayerPage {
    fun encode(): String
}

/**
 * The Videos library: [view] is "folders" or "playlists". [folder] (a MediaStore bucket id) or [playlist] (a playlist id)
 * is set while one of them is open. [view] "movies" is the Movies library; [movie] is the folder of the film that is open.
 * [label] is the tab title.
 */
internal data class LibraryPage(
    val view: String = "folders",
    val folder: String? = null,
    val playlist: String? = null,
    val label: String = "Videos",
    val movie: String? = null,
) : PlayerPage {
    override fun encode(): String = JSONObject()
        .put("t", "lib")
        .put("view", view)
        .put("folder", folder ?: JSONObject.NULL)
        .put("playlist", playlist ?: JSONObject.NULL)
        .put("label", label)
        .put("movie", movie ?: JSONObject.NULL)
        .toString()
}

/**
 * A video playing. [src] says where the queue comes from: "file" (just [start]), "folder:<id>" or "playlist:<id>".
 * [start] never changes while the tab plays, [cur] is the video playing now and [pos] its position, so reopening
 * the window resumes there. [play] is true only for a video the user just opened (a restored one starts paused).
 */
internal data class PlayingPage(
    val src: String,
    val start: String,
    val cur: String,
    val pos: Long,
    val play: Boolean,
    val back: LibraryPage,
) : PlayerPage {
    override fun encode(): String = JSONObject()
        .put("t", "play")
        .put("src", src)
        .put("start", start)
        .put("cur", cur)
        .put("pos", pos)
        .put("play", play)
        .put("back", JSONObject(back.encode()))
        .toString()
}

private fun JSONObject.stringOrNull(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

private fun decodeLibrary(json: JSONObject): LibraryPage = LibraryPage(
    view = json.optString("view", "folders"),
    folder = json.stringOrNull("folder"),
    playlist = json.stringOrNull("playlist"),
    label = json.optString("label", "Videos"),
    movie = json.stringOrNull("movie"),
)

internal fun decodePage(data: String): PlayerPage =
    runCatching {
        val json = JSONObject(data)
        if (json.optString("t") == "play") {
            PlayingPage(
                src = json.getString("src"),
                start = json.getString("start"),
                cur = json.getString("cur"),
                pos = json.optLong("pos", 0L),
                play = json.optBoolean("play", false),
                back = decodeLibrary(json.getJSONObject("back")),
            )
        } else {
            decodeLibrary(json)
        }
    }.getOrElse { LibraryPage() }

/** The tab's title: "Videos", the open folder or playlist, or the video's name. */
internal fun pageTitle(data: String): String =
    when (val page = decodePage(data)) {
        is LibraryPage -> page.label
        is PlayingPage -> java.io.File(page.cur).nameWithoutExtension
    }
