@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.music

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlin.random.Random

/**
 * Keeps the queue going and keeps shuffle from repeating itself:
 * - with Repeat: all, a queue that ends anyway starts over;
 * - a file that can't be played is skipped instead of stopping the music;
 * - with shuffle on, picking a song or adding songs does not send playback back through songs already heard.
 */
internal class QueueKeeper(private val player: ExoPlayer) : Player.Listener {

    private var known: Set<String> = emptySet()
    private var failures = 0

    /** The player is about to get a different queue: its order starts afresh from the current song. */
    fun reset() {
        known = emptySet()
    }

    /** "Play next" has to mean next in the shuffled order as well. */
    fun placeNext(mediaId: String) {
        if (!player.shuffleModeEnabled) return
        val index = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == mediaId } ?: return
        reorder { moveAfter(it, index, player.currentMediaItemIndex) }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) failures = 0
        if (playbackState == Player.STATE_ENDED && player.repeatMode == Player.REPEAT_MODE_ALL && player.mediaItemCount > 0) {
            player.seekToDefaultPosition(player.currentTimeline.getFirstWindowIndex(player.shuffleModeEnabled))
            player.play()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val next = player.nextMediaItemIndex
        failures++
        // Give up once every song has failed in a row.
        if (next == C.INDEX_UNSET || next == player.currentMediaItemIndex || failures >= player.mediaItemCount) return
        player.seekToDefaultPosition(next)
        player.prepare()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        val ids = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
        val now = ids.toSet()
        val added = now - known
        val replaced = known.isEmpty() || (added.isNotEmpty() && !now.containsAll(known))
        known = now
        if (!player.shuffleModeEnabled || ids.isEmpty()) return
        val current = player.currentMediaItemIndex
        if (replaced) {
            reorder { moveToFront(it, current) }
        } else if (added.isNotEmpty()) {
            val fresh = ids.indices.filter { ids[it] in added }.toSet()
            reorder { moveAhead(it, current, fresh, Random.Default) }
        }
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        if (shuffleModeEnabled && player.mediaItemCount > 0) reorder { moveToFront(it, player.currentMediaItemIndex) }
    }

    /** A song picked by hand is slotted in right after the one before it, so the rest of the order stays unheard. */
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK || !player.shuffleModeEnabled) return
        val from = oldPosition.mediaItemIndex
        val to = newPosition.mediaItemIndex
        val timeline = player.currentTimeline
        if (from == to || from >= timeline.windowCount || to >= timeline.windowCount) return
        val wrap = if (player.repeatMode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
        val isStep = to == timeline.getNextWindowIndex(from, wrap, true) || to == timeline.getPreviousWindowIndex(from, wrap, true)
        if (!isStep) reorder { moveAfter(it, to, from) }
    }

    /** The queue indices in the order shuffle plays them. */
    private fun shuffledIndices(): IntArray {
        val timeline = player.currentTimeline
        val result = ArrayList<Int>(timeline.windowCount)
        var index = timeline.getFirstWindowIndex(true)
        while (index != C.INDEX_UNSET && result.size < timeline.windowCount) {
            result.add(index)
            index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
        }
        return result.toIntArray()
    }

    private fun reorder(change: (IntArray) -> IntArray) {
        val order = shuffledIndices()
        if (order.size != player.mediaItemCount) return
        val changed = change(order)
        if (!changed.contentEquals(order)) {
            player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(changed, Random.nextLong()))
        }
    }
}
