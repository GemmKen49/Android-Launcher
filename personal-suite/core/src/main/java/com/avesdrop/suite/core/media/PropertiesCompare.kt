package com.avesdrop.suite.core.media

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-screen properties of one or two files. One file: the normal details screen (with SHA-256).
 * Two files: stacked top and bottom, and every row whose value is word-for-word the same in both is highlighted.
 */
@Composable
fun PropertiesScreen(files: List<File>, onClose: () -> Unit, onChanged: ((File, File) -> Unit)? = null) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.systemBars)) {
                when (files.size) {
                    1 -> {
                        // Where the file is now, when it was renamed here.
                        var file by remember(files[0].path) { mutableStateOf(files[0]) }
                        PropertiesHeader(file.name, onClose)
                        HorizontalDivider()
                        MediaDetailsScreen(
                            file,
                            Modifier.weight(1f),
                            onChanged = if (onChanged == null) {
                                null
                            } else {
                                { now ->
                                    onChanged(file, now)
                                    file = now
                                }
                            },
                        )
                    }
                    2 -> CompareBody(files[0], files[1], onClose, Modifier.weight(1f))
                    else -> {
                        PropertiesHeader("Properties", onClose)
                        Text("Select one or two items.", Modifier.padding(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun PropertiesHeader(title: String, onClose: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onClose) { Text("Close") }
    }
}

/** One aligned line of the comparison: the same label in both files. [same] = both present and identical. */
private class CompareRow(val section: String, val label: String, val a: String?, val b: String?, val same: Boolean)

private fun alignedRows(sectionsA: List<DetailSection>, sectionsB: List<DetailSection>): List<CompareRow> {
    val rows = ArrayList<CompareRow>()
    val titles = (sectionsA.map { it.title } + sectionsB.map { it.title }).distinct()
    for (title in titles) {
        val rowsA = sectionsA.firstOrNull { it.title == title }?.rows.orEmpty()
        val rowsB = sectionsB.firstOrNull { it.title == title }?.rows.orEmpty()
        val labels = (rowsA.map { it.label } + rowsB.map { it.label }).distinct()
        for (label in labels) {
            val a = rowsA.firstOrNull { it.label == label }?.value
            val b = rowsB.firstOrNull { it.label == label }?.value
            rows += CompareRow(title, label, a, b, a != null && a == b)
        }
    }
    return rows
}

private fun buildRows(
    a: MediaDetails,
    b: MediaDetails,
    showAllTags: Boolean,
    hashesDone: Boolean,
    hashA: String?,
    hashB: String?,
): List<CompareRow> {
    val rows = alignedRows(a.sections, b.sections).toMutableList()
    if (showAllTags) {
        rows += alignedRows(listOf(DetailSection("All EXIF tags", a.allTags)), listOf(DetailSection("All EXIF tags", b.allTags)))
    }
    if (hashesDone) {
        rows += CompareRow("Checksum", "SHA-256", hashA ?: "Unreadable", hashB ?: "Unreadable", hashA != null && hashA == hashB)
    } else {
        rows += CompareRow("Checksum", "SHA-256", "Not calculated", "Not calculated", false)
    }
    return rows
}

@Composable
private fun CompareBody(a: File, b: File, onClose: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loaded by produceState<Pair<MediaDetails, MediaDetails>?>(null, a.path, b.path) {
        value = withContext(Dispatchers.IO) { loadDetails(context, a) to loadDetails(context, b) }
    }
    var showAllTags by remember { mutableStateOf(false) }
    var hashing by remember { mutableStateOf(false) }
    var hashesDone by remember(a.path, b.path) { mutableStateOf(false) }
    var hashA by remember(a.path, b.path) { mutableStateOf<String?>(null) }
    var hashB by remember(a.path, b.path) { mutableStateOf<String?>(null) }

    Column(modifier) {
        PropertiesHeader("Compare properties", onClose)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = {
                    scope.launch {
                        hashing = true
                        hashA = runCatching { sha256Hex(a) }.getOrNull()
                        hashB = runCatching { sha256Hex(b) }.getOrNull()
                        hashesDone = true
                        hashing = false
                    }
                },
                enabled = !hashing && !hashesDone,
            ) { Text(if (hashing) "Calculating SHA-256…" else "Calculate SHA-256") }
            TextButton(onClick = { showAllTags = !showAllTags }) {
                Text(if (showAllTags) "Hide all EXIF tags" else "Show all EXIF tags")
            }
        }
        Text(
            text = "Highlighted rows have exactly the same value in both files.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )

        val pair = loaded
        if (pair == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Loading…") }
        } else {
            val rows = remember(pair, showAllTags, hashesDone, hashA, hashB) {
                buildRows(pair.first, pair.second, showAllTags, hashesDone, hashA, hashB)
            }
            ComparePanel(1, a, rows, first = true, modifier = Modifier.weight(1f))
            HorizontalDivider(thickness = 2.dp)
            ComparePanel(2, b, rows, first = false, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun ComparePanel(number: Int, file: File, rows: List<CompareRow>, first: Boolean, modifier: Modifier) {
    Column(modifier.fillMaxWidth()) {
        Text(
            text = "$number · ${file.name}",
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 4.dp)) {
            itemsIndexed(rows, key = { index, row -> "$index:${row.section}:${row.label}" }) { index, row ->
                Column {
                    if (index == 0 || rows[index - 1].section != row.section) {
                        Text(
                            text = row.section,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
                        )
                    }
                    CompareLine(row.label, if (first) row.a else row.b, row.same)
                }
            }
        }
    }
}

@Composable
private fun CompareLine(label: String, value: String?, same: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (same) MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f) else Color.Transparent)
            .padding(horizontal = 16.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(112.dp),
        )
        Text(value ?: "—", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
