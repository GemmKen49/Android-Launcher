package com.avesdrop.suite.feature.gallery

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

private fun <T> moved(list: List<T>, from: Int, to: Int): List<T> {
    if (from !in list.indices || to !in list.indices) return list
    val copy = list.toMutableList()
    val item = copy.removeAt(from)
    copy.add(to, item)
    return copy
}

/** Shows the photos about to be shared with Up and Down buttons, so the order they are sent in can be adjusted. */
@Composable
internal fun ShareOrderDialog(items: List<MediaItem>, onDismiss: () -> Unit, onShare: (List<MediaItem>) -> Unit) {
    var order by remember { mutableStateOf(items) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Share ${order.size} photos") },
        text = {
            Column {
                Text(
                    "They are sent in this order. Move a photo with the arrows.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    itemsIndexed(order, key = { _, item -> item.path }) { index, item ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${index + 1}", Modifier.width(28.dp), style = MaterialTheme.typography.bodySmall)
                            Thumbnail(item, Modifier.size(48.dp))
                            Text(
                                item.name,
                                Modifier.weight(1f).padding(horizontal = 8.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(onClick = { order = moved(order, index, index - 1) }, enabled = index > 0) { Text("↑") }
                            TextButton(onClick = { order = moved(order, index, index + 1) }, enabled = index < order.lastIndex) { Text("↓") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onShare(order) }) { Text("Share") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
