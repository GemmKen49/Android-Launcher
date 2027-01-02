package com.avesdrop.suite.feature.documents

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as Area
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlin.math.roundToInt

/** Where the selected text is on screen: the page that holds it and the part of the page it covers. */
internal class SelectionPlace {
    private var page: LayoutCoordinates? = null
    private var area: Area = Area.Zero

    /** Goes up when the selection has moved on its page, so the menu follows. */
    var version by mutableIntStateOf(0)
        private set

    fun update(coordinates: LayoutCoordinates?, covering: Area) {
        if (coordinates === page && covering == area) return
        page = coordinates
        area = covering
        version++
    }

    fun copyTo(out: Rect) {
        val coordinates = page?.takeIf { it.isAttached } ?: return
        // Includes the zoom and the pan, which are part of the page's transform.
        val from = coordinates.localToRoot(Offset(area.left, area.top))
        val to = coordinates.localToRoot(Offset(area.right, area.bottom))
        out.set(from.x.roundToInt(), from.y.roundToInt(), to.x.roundToInt(), to.y.roundToInt())
    }
}

private const val COPY = 1
private const val SHARE = 2
private const val SELECT_ALL = 3
private const val FIND = 4
private const val FIRST_APP = 100
private const val MAX_SENT = 100_000 // characters; an intent can't carry a whole book

/** An installed app's action on selected text, such as "Ask Claude" or "Translate". */
private class TextAction(val label: CharSequence, val packageName: String, val className: String)

@Suppress("DEPRECATION")
private fun textActions(context: Context): List<TextAction> {
    val manager = context.packageManager
    return manager.queryIntentActivities(Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"), 0)
        .filter { it.activityInfo.exported }
        .map { TextAction(it.loadLabel(manager), it.activityInfo.packageName, it.activityInfo.name) }
        .sortedBy { it.label.toString().lowercase() }
}

/**
 * Android's floating text menu for [text]: Copy, Share, Select all, Find in document, and whatever other apps
 * offer for selected text. It follows the selection while [moved] changes, and goes when this leaves the screen.
 */
@Composable
internal fun SelectionMenu(
    text: String,
    place: SelectionPlace,
    moved: () -> Any,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onSelectAll: () -> Unit,
    onFind: () -> Unit,
    onDismiss: () -> Unit,
) {
    val view: View = LocalView.current
    val context = LocalContext.current
    val copy by rememberUpdatedState(onCopy)
    val share by rememberUpdatedState(onShare)
    val selectAll by rememberUpdatedState(onSelectAll)
    val find by rememberUpdatedState(onFind)
    val dismiss by rememberUpdatedState(onDismiss)
    var shown by remember { mutableStateOf<ActionMode?>(null) }

    DisposableEffect(view, text) {
        var closing = false // by us, as opposed to the system or Back
        val actions = textActions(context)
        val callback = object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, COPY, 1, android.R.string.copy)
                menu.add(Menu.NONE, SHARE, 2, "Share")
                menu.add(Menu.NONE, SELECT_ALL, 3, android.R.string.selectAll)
                menu.add(Menu.NONE, FIND, 4, "Find in document")
                actions.forEachIndexed { index, action -> menu.add(Menu.NONE, FIRST_APP + index, 10 + index, action.label) }
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    COPY -> copy()
                    SHARE -> share()
                    SELECT_ALL -> selectAll()
                    FIND -> find()
                    else -> actions.getOrNull(item.itemId - FIRST_APP)?.let { action ->
                        val send = Intent(Intent.ACTION_PROCESS_TEXT)
                            .setType("text/plain")
                            .setClassName(action.packageName, action.className)
                            .putExtra(Intent.EXTRA_PROCESS_TEXT, text.take(MAX_SENT))
                            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                        runCatching { context.startActivity(send) }
                    }
                }
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (!closing) dismiss()
            }

            override fun onGetContentRect(mode: ActionMode, from: View, outRect: Rect) = place.copyTo(outRect)
        }
        shown = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
        onDispose {
            closing = true
            shown?.finish()
            shown = null
        }
    }
    LaunchedEffect(shown) {
        snapshotFlow { moved() }.collect { shown?.invalidateContentRect() }
    }
}

/** The app chooser for sending [text] elsewhere. */
internal fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.take(MAX_SENT))
    runCatching { context.startActivity(Intent.createChooser(send, "Share")) }
}
