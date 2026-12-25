package com.avesdrop.suite.feature.files

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.avesdrop.suite.core.design.findActivity
import com.avesdrop.suite.core.storage.RecentOpened
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val PAGE = 10
private const val RECENT_LIMIT = 200

private enum class RecentKind(val label: String) { Added("Added"), Opened("Opened") }

/** The newest files and folders on internal storage, from Android's media index. Blocking. */
private fun recentlyAdded(context: Context): List<File> = runCatching {
    @Suppress("DEPRECATION")
    val root = Environment.getExternalStorageDirectory().path
    val found = ArrayList<File>()
    context.contentResolver.query(
        MediaStore.Files.getContentUri("external"),
        arrayOf(MediaStore.MediaColumns.DATA),
        null,
        null,
        "${MediaStore.MediaColumns.DATE_ADDED} DESC",
    )?.use { cursor ->
        while (found.size < RECENT_LIMIT && cursor.moveToNext()) {
            val path = cursor.getString(0) ?: continue
            if (!path.startsWith("$root/")) continue
            val relative = path.removePrefix("$root/")
            // Hidden things (the suite's trashcan among them) and apps' private folders are not news.
            if (relative.startsWith("Android/") || relative.split('/').any { it.startsWith(".") }) continue
            val file = File(path)
            if (file.exists()) found.add(file)
        }
    }
    found
}.getOrDefault(emptyList())

/** Android's own storage screen. */
private fun Context.openSystemStorage() {
    try {
        startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
    } catch (e: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_SETTINGS))
    }
}

@Composable
internal fun StoragePage(roots: List<StorageRoot>, onOpenPath: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val primary = roots.first().dir
    var kind by remember { mutableStateOf(RecentKind.Added) }
    var shown by remember { mutableIntStateOf(PAGE) }
    var tick by remember { mutableIntStateOf(0) }
    // Deliberately not remembered: this list starts from the top every time.
    val listState = remember { LazyListState() }

    val recent by produceState<Pair<RecentKind, List<File>>?>(null, kind, tick) {
        value = kind to withContext(Dispatchers.IO) {
            if (kind == RecentKind.Added) recentlyAdded(context) else RecentOpened.list(context)
        }
    }
    val files = recent?.takeIf { it.first == kind }?.second

    // Leaving Files starts the list over. Opening one of its own entries is not leaving.
    val openingEntry = remember { booleanArrayOf(false) }
    var leftCount by remember { mutableIntStateOf(0) }
    val activity = remember(context) { context.findActivity() as? ComponentActivity }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !openingEntry[0]) {
                shown = PAGE
                leftCount++
            }
            if (event == Lifecycle.Event.ON_RESUME) {
                openingEntry[0] = false
                tick++
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(leftCount) { if (leftCount > 0) listState.scrollToItem(0) }

    // Scrolling to the end brings in the next ten.
    LaunchedEffect(listState) {
        snapshotFlow {
            !listState.canScrollForward && (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0)
        }.collect { atEnd -> if (atEnd) shown += PAGE }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(roots, key = { it.dir.path }) { storage ->
            val stats = remember(storage, tick) {
                runCatching { StatFs(storage.dir.path).let { it.totalBytes to it.availableBytes } }.getOrNull()
            }
            val open = {
                if (storage.dir == primary) context.openSystemStorage() else onOpenPath(storage.dir.path)
            }
            Card(Modifier.fillMaxWidth().clickable(onClick = open)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(storage.label, style = MaterialTheme.typography.titleMedium)
                    if (stats != null) {
                        val (total, free) = stats
                        val used = total - free
                        LinearProgressIndicator(
                            progress = { if (total > 0) used.toFloat() / total else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "${Formatter.formatFileSize(context, used)} used of " +
                                "${Formatter.formatFileSize(context, total)} · ${Formatter.formatFileSize(context, free)} free",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        item(key = "recent-header") {
            Column(Modifier.padding(top = 8.dp)) {
                Text("Recents", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RecentKind.entries.forEach { entry ->
                        FilterChip(
                            selected = kind == entry,
                            onClick = {
                                kind = entry
                                shown = PAGE
                            },
                            label = { Text(entry.label) },
                        )
                    }
                }
            }
        }
        if (files != null && files.isEmpty()) {
            item(key = "recent-empty") { Text("Nothing here yet", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        items(files.orEmpty().take(shown), key = { "recent:" + it.path }) { file ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (file.isDirectory) {
                            RecentOpened.record(context, file.path)
                            onOpenPath(file.path)
                        } else {
                            openingEntry[0] = true
                            context.openForView(file)
                        }
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(if (file.isDirectory) R.drawable.ic_folder else R.drawable.ic_file),
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = file.parent?.removePrefix(primary.path)?.trimStart('/').orEmpty().ifEmpty { "0" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
