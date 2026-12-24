package com.avesdrop.suite.feature.music

import kotlin.random.Random

// Edits to a shuffled play order: a list of queue indices, in the order they are played.

/** [item] first, the others keeping their order. */
internal fun moveToFront(order: IntArray, item: Int): IntArray {
    if (item !in order) return order
    return (listOf(item) + order.filter { it != item }).toIntArray()
}

/** [item] right after [anchor], the others keeping their order. */
internal fun moveAfter(order: IntArray, item: Int, anchor: Int): IntArray {
    if (item == anchor || item !in order || anchor !in order) return order
    val result = order.filter { it != item }.toMutableList()
    result.add(result.indexOf(anchor) + 1, item)
    return result.toIntArray()
}

/** Any of [fresh] that landed before [current] goes to a random place after it, so it still gets played. */
internal fun moveAhead(order: IntArray, current: Int, fresh: Set<Int>, random: Random): IntArray {
    val at = order.indexOf(current)
    if (at < 0) return order
    val behind = order.take(at).filter { it in fresh }
    if (behind.isEmpty()) return order
    val result = order.filter { it !in behind }.toMutableList()
    for (item in behind) result.add(random.nextInt(result.indexOf(current) + 1, result.size + 1), item)
    return result.toIntArray()
}
