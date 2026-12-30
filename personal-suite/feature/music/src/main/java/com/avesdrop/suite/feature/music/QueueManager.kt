@file:OptIn(UnstableApi::class)

package com.avesdrop.suite.feature.music

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

private const val SAVE_EVERY_MS = 5_000L

/**
 * The queue tabs. The active one lives in the service's player and is copied back here as it changes; the others
 * wait in storage. The service and the screens share one process, so switching happens directly on the player,
 * with nothing in between that could mix two queues up. Main thread only.
 */
internal object QueueManager {

    private val state = MutableStateFlow(QueueBoard())
    val board: StateFlow<QueueBoard> = state.asStateFlow()

    private var player: ExoPlayer? = null
    private var keeper: QueueKeeper? = null
    private var storage: QueueStorage? = null
    private val handler = Handler(Looper.getMainLooper())

    private val saver = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = capture()
    }

    // The position moves without any event, so it is noted every few seconds while playing.
    private val tick = object : Runnable {
        override fun run() {
            if (player?.isPlaying == true) capture()
            handler.postDelayed(this, SAVE_EVERY_MS)
        }
    }

    /** Called by the service once its player exists: brings back the queue that was playing, paused. */
    fun attach(context: Context, newPlayer: ExoPlayer, newKeeper: QueueKeeper) {
        val store = QueueStorage(context)
        storage = store
        player = newPlayer
        keeper = newKeeper
        state.value = store.load()
        newPlayer.shuffleModeEnabled = state.value.shuffle
        newPlayer.repeatMode = state.value.repeat
        load(state.value.active, play = false)
        newPlayer.addListener(saver)
        handler.postDelayed(tick, SAVE_EVERY_MS)
    }

    /** Called by the service before it releases the player. */
    fun detach() {
        capture()
        handler.removeCallbacks(tick)
        player?.removeListener(saver)
        player = null
        keeper = null
    }

    fun switchTo(id: Int) {
        val current = player ?: return
        if (id == state.value.activeId) return
        val wasPlaying = current.playWhenReady && current.playbackState != Player.STATE_ENDED
        capture()
        state.value = state.value.select(id)
        load(state.value.active, play = wasPlaying)
        save()
    }

    fun newQueue() {
        if (player == null) return
        capture()
        state.value = state.value.add()
        load(state.value.active, play = false)
        save()
    }

    fun delete(id: Int) {
        if (player == null) return
        capture()
        val wasActive = id == state.value.active.id
        state.value = state.value.remove(id)
        if (wasActive) load(state.value.active, play = false)
        save()
    }

    /** Plays a whole playlist or album, either over the current queue or in a new tab, named after it. */
    fun playAll(name: String, items: List<MediaItem>, startIndex: Int, inNewQueue: Boolean) {
        val current = player ?: return
        if (items.isEmpty()) return
        capture()
        state.value = if (inNewQueue) state.value.add(name) else state.value.renameActive(name)
        keeper?.reset()
        current.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0L)
        current.prepare()
        current.play()
        save()
    }

    /** Puts [item] after the current song, in the shuffled order too. */
    fun playNext(item: MediaItem) {
        val current = player ?: return
        current.playNext(item)
        keeper?.placeNext(item.mediaId)
    }

    /**
     * The file at [oldPath] was changed or renamed to [newPath]: every queue follows, with [song]'s names when the
     * library knows it, and the player reads it again if it is in the queue that is loaded.
     */
    fun fileChanged(oldPath: String, newPath: String, song: Song?) {
        val current = player ?: return
        capture()
        val board = state.value
        if (board.queues.none { queue -> queue.tracks.any { it.path == oldPath } }) return
        val wasPlaying = current.playWhenReady && current.playbackState != Player.STATE_ENDED
        fun changed(track: Track): Track = when {
            track.path != oldPath -> track
            song == null -> track.copy(path = newPath)
            else -> Track(newPath, song.title, song.artist, song.album)
        }
        val inLoaded = board.active.tracks.any { it.path == oldPath }
        state.value = board.copy(queues = board.queues.map { queue -> queue.copy(tracks = queue.tracks.map(::changed)) })
        if (inLoaded) load(state.value.active, play = wasPlaying)
        save()
    }

    private fun load(queue: SavedQueue, play: Boolean) {
        val current = player ?: return
        keeper?.reset()
        if (queue.tracks.isEmpty()) {
            current.clearMediaItems()
            current.playWhenReady = false
            return
        }
        current.setMediaItems(queue.tracks.map(::itemFor), queue.index.coerceIn(0, queue.tracks.lastIndex), queue.positionMs)
        current.playWhenReady = play
        current.prepare()
    }

    private fun capture() {
        val current = player ?: return
        val tracks = List(current.mediaItemCount) { trackOf(current.getMediaItemAt(it)) }
        val next = state.value
            .withContents(tracks, current.currentMediaItemIndex, current.currentPosition.coerceAtLeast(0L))
            .copy(shuffle = current.shuffleModeEnabled, repeat = current.repeatMode)
        if (next == state.value) return
        state.value = next
        save()
    }

    private fun save() {
        storage?.save(state.value)
    }

    private fun trackOf(item: MediaItem): Track {
        val data = item.mediaMetadata
        return Track(
            path = item.mediaId,
            title = data.title?.toString() ?: File(item.mediaId).nameWithoutExtension,
            artist = data.artist?.toString().orEmpty(),
            album = data.albumTitle?.toString().orEmpty(),
        )
    }

    private fun itemFor(track: Track): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.path)
            .setUri(Uri.fromFile(File(track.path)))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist.ifEmpty { null })
                    .setAlbumTitle(track.album.ifEmpty { null })
                    .build(),
            )
            .build()
}
