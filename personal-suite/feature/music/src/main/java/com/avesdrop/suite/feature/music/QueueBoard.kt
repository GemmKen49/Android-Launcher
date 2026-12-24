package com.avesdrop.suite.feature.music

/** One queued song, with enough to show it again without asking MediaStore. */
internal data class Track(val path: String, val title: String, val artist: String = "", val album: String = "")

/** One tab of the queue page: its songs and where it was left. */
internal data class SavedQueue(
    val id: Int,
    val name: String,
    val tracks: List<Track> = emptyList(),
    val index: Int = 0,
    val positionMs: Long = 0L,
)

/** All the queues and which one the player holds. There is always at least one. */
internal data class QueueBoard(
    val queues: List<SavedQueue> = listOf(SavedQueue(1, "Queue 1")),
    val activeId: Int = 1,
    val shuffle: Boolean = false,
    val repeat: Int = 0,
) {
    val active: SavedQueue get() = queues.firstOrNull { it.id == activeId } ?: queues.first()

    private fun editActive(change: (SavedQueue) -> SavedQueue): QueueBoard {
        val id = active.id
        return copy(queues = queues.map { if (it.id == id) change(it) else it })
    }

    fun withContents(tracks: List<Track>, index: Int, positionMs: Long): QueueBoard =
        editActive { it.copy(tracks = tracks, index = index, positionMs = positionMs) }

    fun select(id: Int): QueueBoard = if (queues.any { it.id == id }) copy(activeId = id) else this

    /** Adds an empty queue at the end and makes it the active one. */
    fun add(name: String? = null): QueueBoard {
        val id = queues.maxOf { it.id } + 1
        return copy(queues = queues + SavedQueue(id, freeName(name)), activeId = id)
    }

    fun renameActive(name: String): QueueBoard = editActive { it.copy(name = freeName(name, except = it.id)) }

    /** Removing the last queue leaves a fresh empty one; removing the active one selects its neighbour. */
    fun remove(id: Int): QueueBoard {
        val at = queues.indexOfFirst { it.id == id }
        if (at < 0) return this
        val rest = queues.filter { it.id != id }
        if (rest.isEmpty()) return QueueBoard(shuffle = shuffle, repeat = repeat)
        val next = if (active.id == id) rest[at.coerceAtMost(rest.lastIndex)].id else active.id
        return copy(queues = rest, activeId = next)
    }

    /** [wanted] made unique ("Mix", "Mix (2)"), or the first unused "Queue N" when no name is wanted. */
    private fun freeName(wanted: String?, except: Int? = null): String {
        val used = queues.filter { it.id != except }.map { it.name }.toSet()
        val base = wanted?.trim().orEmpty()
        if (base.isEmpty()) return generateSequence(1) { it + 1 }.map { "Queue $it" }.first { it !in used }
        if (base !in used) return base
        return generateSequence(2) { it + 1 }.map { "$base ($it)" }.first { it !in used }
    }
}
