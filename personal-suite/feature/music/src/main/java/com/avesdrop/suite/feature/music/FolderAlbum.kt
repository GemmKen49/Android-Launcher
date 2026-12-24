package com.avesdrop.suite.feature.music

/** What a song's place under the Music folder says about it. */
internal data class FolderAlbum(val folder: String, val artist: String, val album: String)

/**
 * Null when [path] is not under [root]. The folder directly under [root] is the album, however deep the song is;
 * a folder named "Artist - Album" also names the album artist. A song lying in [root] itself has no album.
 */
internal fun folderAlbum(path: String, root: String): FolderAlbum? {
    val prefix = root.trimEnd('/') + "/"
    if (!path.startsWith(prefix, ignoreCase = true)) return null
    val folder = path.substring(prefix.length).substringBeforeLast('/', "").substringBefore('/')
    val artist = folder.substringBefore(" - ", "").trim()
    val album = folder.substringAfter(" - ").trim()
    return if (artist.isEmpty() || album.isEmpty()) {
        FolderAlbum(folder, "", folder)
    } else {
        FolderAlbum(folder, artist, album)
    }
}
