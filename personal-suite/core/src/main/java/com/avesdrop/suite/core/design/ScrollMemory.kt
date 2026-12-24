package com.avesdrop.suite.core.design

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

// Scroll positions that are still there after leaving a screen, closing the app or restarting the phone.
// [key] names the screen and what it shows (a folder, an album). A null key means "don't remember this one".

private const val LOAD_WAIT_MS = 3_000L
private const val SETTLE_MS = 250L

private fun Context.scrollPrefs(): SharedPreferences = getSharedPreferences("scroll_memory", Context.MODE_PRIVATE)

/** "index,offset" as a pair; the top when nothing was saved. */
private fun SharedPreferences.position(key: String?): Pair<Int, Int> {
    val parts = key?.let { getString(it, null) }?.split(',') ?: return 0 to 0
    return (parts.getOrNull(0)?.toIntOrNull() ?: 0) to (parts.getOrNull(1)?.toIntOrNull() ?: 0)
}

/**
 * [initialIndex] is for screens that keep their own place (a PDF tab's page): the remembered offset is only used when
 * it belongs to that same item.
 */
@Composable
fun rememberKeptListState(key: String?, initialIndex: Int? = null): LazyListState {
    val context = LocalContext.current
    val prefs = remember(context) { context.scrollPrefs() }
    val start = remember(key) {
        val saved = prefs.position(key)
        if (initialIndex != null && saved.first != initialIndex) initialIndex to 0 else saved
    }
    val state = remember(key) { LazyListState(start.first, start.second) }
    KeepPosition(
        prefs, key, state, start,
        loaded = { state.layoutInfo.totalItemsCount > start.first },
        restore = { if (!state.isScrollInProgress) state.scrollToItem(start.first, start.second) },
        current = {
            if (state.layoutInfo.totalItemsCount == 0) null
            else "${state.firstVisibleItemIndex},${state.firstVisibleItemScrollOffset}"
        },
    )
    return state
}

@Composable
fun rememberKeptGridState(key: String?): LazyGridState {
    val context = LocalContext.current
    val prefs = remember(context) { context.scrollPrefs() }
    val start = remember(key) { prefs.position(key) }
    val state = remember(key) { LazyGridState(start.first, start.second) }
    KeepPosition(
        prefs, key, state, start,
        loaded = { state.layoutInfo.totalItemsCount > start.first },
        restore = { if (!state.isScrollInProgress) state.scrollToItem(start.first, start.second) },
        current = {
            if (state.layoutInfo.totalItemsCount == 0) null
            else "${state.firstVisibleItemIndex},${state.firstVisibleItemScrollOffset}"
        },
    )
    return state
}

/** For plain scrolling columns; the position is in pixels. */
@Composable
fun rememberKeptScrollState(key: String?): ScrollState {
    val context = LocalContext.current
    val prefs = remember(context) { context.scrollPrefs() }
    val start = remember(key) { prefs.position(key) }
    val state = remember(key) { ScrollState(start.first) }
    // maxValue is Int.MAX_VALUE until the content has been measured.
    fun measured() = state.maxValue != Int.MAX_VALUE
    KeepPosition(
        prefs, key, state, start,
        loaded = { measured() && state.maxValue >= start.first },
        restore = { if (!state.isScrollInProgress) state.scrollTo(start.first) },
        current = { if (!measured() || state.maxValue == 0) null else "${state.value},0" },
    )
    return state
}

@Composable
private fun KeepPosition(
    prefs: SharedPreferences,
    key: String?,
    state: Any,
    start: Pair<Int, Int>,
    loaded: () -> Boolean,
    restore: suspend () -> Unit,
    current: () -> String?,
) {
    val latest = remember(key, state) { arrayOfNulls<String>(1) }
    fun write() {
        val value = latest[0]
        if (key != null && value != null) prefs.edit().putString(key, value).apply()
    }
    LaunchedEffect(key, state) {
        if (key == null) return@LaunchedEffect
        // Content often arrives after the screen does: wait for it, then go back to the saved place.
        if (start.first != 0 || start.second != 0) {
            withTimeoutOrNull(LOAD_WAIT_MS) { snapshotFlow(loaded).first { it } }
            restore()
        }
        snapshotFlow(current).filterNotNull().collectLatest { value ->
            latest[0] = value
            delay(SETTLE_MS)
            write()
        }
    }
    DisposableEffect(key, state) { onDispose { write() } }
}
