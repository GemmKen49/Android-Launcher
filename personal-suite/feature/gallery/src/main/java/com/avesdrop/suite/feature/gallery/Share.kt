package com.avesdrop.suite.feature.gallery

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.zIndex
import com.avesdrop.suite.core.design.FullScreenDialog
import com.avesdrop.suite.core.design.edgeScroll
import com.avesdrop.suite.core.R as CoreR
import kotlin.math.abs
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File

/** Sends [items] to another app, in this order. One photo goes as a plain send, several as a multiple send. */
internal fun shareFiles(context: Context, items: List<MediaItem>) {
    if (items.isEmpty()) return
    val uris = ArrayList<Uri>(
        items.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(it.path)) },
    )
    val mimes = items.map { it.mime.ifEmpty { "image/*" } }.distinct()
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    send.setType(if (mimes.size == 1) mimes[0] else "image/*")
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // A clip with every uri makes the read permission cover all of them.
    val clip = ClipData.newRawUri(null, uris[0])
    for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
    send.clipData = clip
    context.startActivity(Intent.createChooser(send, null))
}

/**
 * The photos about to be shared, on a screen of their own. They are sent from the top down; drag one by its handle
 * to move it. It stays under the finger, and near the top or bottom the list scrolls along.
 */
@Composable
internal fun ShareOrderDialog(items: List<MediaItem>, onDismiss: () -> Unit, onShare: (List<MediaItem>) -> Unit) {
    var order by remember { mutableStateOf(items) }
    val list = rememberLazyListState()
    val density = LocalDensity.current
    var held by remember { mutableStateOf<String?>(null) } // the path of the row being dragged
    var shift by remember { mutableFloatStateOf(0f) } // how far it is from its place
    var fingerY by remember { mutableFloatStateOf(0f) } // in the window
    var listTop by remember { mutableFloatStateOf(0f) }
    var listSize by remember { mutableFloatStateOf(0f) }

    /** Takes the held row [by] pixels further, changing places with its neighbour once it is more than half way. */
    fun carry(by: Float) {
        val path = held ?: return
        val from = order.indexOfFirst { it.path == path }
        if (from < 0) return
        var next = shift + by
        val to = if (next < 0) from - 1 else from + 1
        if (to in order.indices) {
            val rows = list.layoutInfo.visibleItemsInfo
            val size = (rows.firstOrNull { it.key == order[to].path } ?: rows.firstOrNull { it.key == path })?.size ?: 0
            if (size > 0 && abs(next) > size / 2f) {
                // The list holds on to its first visible row, which would make it jump when that one changes places.
                if (from == list.firstVisibleItemIndex || to == list.firstVisibleItemIndex) {
                    list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
                }
                order = order.toMutableList().also { it.add(to, it.removeAt(from)) }
                next += if (to < from) size.toFloat() else -size.toFloat()
            }
        } else {
            val slack = with(density) { 24.dp.toPx() } // at either end there is nowhere further to go
            next = next.coerceIn(-slack, slack)
        }
        shift = next
    }

    LaunchedEffect(held) {
        if (held == null) return@LaunchedEffect
        val zone = with(density) { 72.dp.toPx() }
        val fastest = with(density) { 9.dp.toPx() }
        while (true) {
            withFrameNanos { }
            val speed = edgeScroll(fingerY - listTop, listSize, zone, fastest)
            if (speed != 0f) carry(list.scrollBy(speed))
        }
    }

    FullScreenDialog(
        title = "Share ${order.size} photos",
        onDismiss = onDismiss,
        actions = { TextButton(onClick = { onShare(order) }) { Text("Share") } },
    ) {
        Text(
            "They are sent in this order. Drag a handle to move a photo.",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(
            state = list,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onGloballyPositioned {
                    listTop = it.positionInWindow().y
                    listSize = it.size.height.toFloat()
                },
        ) {
            itemsIndexed(order, key = { _, item -> item.path }) { index, item ->
                val lifted = held == item.path
                var handleY by remember { mutableFloatStateOf(0f) }
                Surface(
                    modifier = Modifier
                        .zIndex(if (lifted) 1f else 0f)
                        .graphicsLayer { translationY = if (lifted) shift else 0f },
                    color = if (lifted) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.background,
                    shadowElevation = if (lifted) 8.dp else 0.dp,
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${index + 1}", Modifier.width(32.dp), style = MaterialTheme.typography.bodySmall)
                        Thumbnail(item, Modifier.size(56.dp))
                        Text(
                            item.name,
                            Modifier.weight(1f).padding(horizontal = 12.dp),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Box(
                            Modifier
                                .size(56.dp)
                                .onGloballyPositioned { handleY = it.positionInWindow().y }
                                .pointerInput(item.path) {
                                    detectVerticalDragGestures(
                                        onDragStart = { point ->
                                            shift = 0f
                                            fingerY = handleY + point.y
                                            held = item.path
                                        },
                                        onDragEnd = { held = null },
                                        onDragCancel = { held = null },
                                    ) { change, amount ->
                                        change.consume()
                                        fingerY += amount
                                        carry(amount)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) { Icon(painterResource(CoreR.drawable.ic_s_drag), contentDescription = "Move") }
                    }
                }
            }
        }
    }
}
