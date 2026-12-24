package com.avesdrop.suite.feature.music

import androidx.media3.common.MediaItem
import androidx.media3.common.Player

// Changes to the play queue. A song is never in the queue twice.

private fun Player.queueIndexOf(mediaId: String): Int =
    (0 until mediaItemCount).firstOrNull { getMediaItemAt(it).mediaId == mediaId } ?: -1

/** Plays [item] from the start: jumps to it if it is queued, otherwise adds it at the end first. */
internal fun Player.playNow(item: MediaItem) {
    var index = queueIndexOf(item.mediaId)
    if (index < 0) {
        addMediaItem(item)
        index = mediaItemCount - 1
    }
    seekToDefaultPosition(index)
    prepare()
    play()
}

/** Appends the songs that are not queued yet and returns how many that was. */
internal fun Player.addToQueue(items: List<MediaItem>): Int {
    val queued = HashSet<String>()
    for (index in 0 until mediaItemCount) queued.add(getMediaItemAt(index).mediaId)
    val fresh = items.filter { queued.add(it.mediaId) }
    if (fresh.isNotEmpty()) {
        addMediaItems(fresh)
        // Ready to play, without starting by itself.
        if (playbackState == Player.STATE_IDLE) prepare()
    }
    return fresh.size
}

/** Puts [item] right after the current song, moving it there if it is already queued. */
internal fun Player.playNext(item: MediaItem) {
    if (mediaItemCount == 0) {
        addToQueue(listOf(item))
        return
    }
    val current = currentMediaItemIndex
    val index = queueIndexOf(item.mediaId)
    when {
        index == current -> Unit
        index < 0 -> addMediaItem(current + 1, item)
        else -> moveMediaItem(index, if (index < current) current else current + 1)
    }
}
