package com.avesdrop.suite.feature.gallery

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.prefs.LocalAppearance
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import com.avesdrop.suite.core.design.rememberKeptListState
import com.avesdrop.suite.core.design.rememberKeptGridState

internal data class Album(val id: Long, val name: String, val items: List<MediaItem>) {
    val cover: MediaItem get() = items.first()
}

private fun dayTitle(ms: Long, today: LocalDate, formatter: DateTimeFormatter): String {
    val day = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
    return when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> day.format(formatter)
    }
}

/**
 * Timeline: photos grouped under a heading per day. [onOpen] gets the index into [items].
 * [dynamic] = every photo keeps its own aspect ratio (justified rows, [columns] = roughly photos per row);
 * otherwise a square grid with [columns] columns.
 *
 * Selection: long-press picks a photo, taps then toggle photos while [selection] (paths) is not empty, and a day
 * heading shows Select day / Deselect day ([onSelectDay] gets that day's photos). Without callbacks it is a plain grid.
 */
@Composable
internal fun PhotosGrid(
    items: List<MediaItem>,
    columns: Int,
    dynamic: Boolean,
    onOpen: (Int) -> Unit,
    modifier: Modifier = Modifier,
    selection: Set<String> = emptySet(),
    onSelect: (MediaItem) -> Unit = {},
    onSelectDay: (List<MediaItem>) -> Unit = {},
    scrollKey: String? = null,
) {
    val groups = remember(items) {
        val today = LocalDate.now()
        val formatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)
        items.withIndex().groupBy { dayTitle(it.value.dateMs, today, formatter) }
    }

    if (dynamic) {
        DynamicPhotosList(groups, columns, onOpen, selection, onSelect, onSelectDay, modifier, scrollKey)
        return
    }

    val gap = LocalAppearance.current.galleryGap.dp
    LazyVerticalGrid(
        state = rememberKeptGridState(scrollKey),
        columns = GridCells.Fixed(columns.coerceAtLeast(1)),
        modifier = modifier,
        contentPadding = PaddingValues(gap),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        groups.forEach { (title, entries) ->
            item(key = "header:$title", span = { GridItemSpan(maxLineSpan) }) {
                DayHeader(title, selection.isNotEmpty(), entries.all { it.value.path in selection }) {
                    onSelectDay(entries.map { it.value })
                }
            }
            items(entries, key = { it.value.path }) { (index, item) ->
                PhotoCell(item, index, selection, onOpen, onSelect, Modifier.aspectRatio(1f), ThumbCache.SQUARE_SIZE)
            }
        }
    }
}

@Composable
private fun DayHeader(title: String, selecting: Boolean, daySelected: Boolean, onToggleDay: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f).padding(vertical = 12.dp),
        )
        if (selecting) TextButton(onClick = onToggleDay) { Text(if (daySelected) "Deselect day" else "Select day") }
    }
}

/** One photo: tap opens it (or toggles it while selecting), long-press selects it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoCell(
    item: MediaItem,
    index: Int,
    selection: Set<String>,
    onOpen: (Int) -> Unit,
    onSelect: (MediaItem) -> Unit,
    modifier: Modifier,
    sizePx: Int,
) {
    val selecting = selection.isNotEmpty()
    val selected = item.path in selection
    Box(
        modifier.combinedClickable(
            onClick = { if (selecting) onSelect(item) else onOpen(index) },
            onLongClick = { onSelect(item) },
        ),
    ) {
        Thumbnail(item, Modifier.fillMaxSize(), sizePx = sizePx)
        if (selected) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
        if (selecting) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.25f))
                    .border(2.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Text("✓", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private const val MIN_RATIO = 0.5f // very tall photos are cropped to this (w/h) in the layout
private const val MAX_RATIO = 2.5f // very wide ones (panoramas) to this

private fun MediaItem.layoutRatio(): Float = aspectRatio.coerceIn(MIN_RATIO, MAX_RATIO)

/** One line of the dynamic layout. A [full] row is stretched to the whole width; a day's last row keeps its natural height. */
private class JustifiedRow(val entries: List<IndexedValue<MediaItem>>, val heightDp: Float, val full: Boolean)

/** Fills rows left to right until they reach [widthDp] at [targetHeightDp], then scales each full row to fit exactly. */
private fun justify(
    entries: List<IndexedValue<MediaItem>>,
    widthDp: Float,
    targetHeightDp: Float,
    gapDp: Float,
): List<JustifiedRow> {
    val rows = ArrayList<JustifiedRow>()
    var current = ArrayList<IndexedValue<MediaItem>>()
    var ratioSum = 0f
    for (entry in entries) {
        current.add(entry)
        ratioSum += entry.value.layoutRatio()
        val gaps = gapDp * (current.size - 1)
        if (ratioSum * targetHeightDp + gaps >= widthDp) {
            rows += JustifiedRow(current, (widthDp - gaps) / ratioSum, full = true)
            current = ArrayList()
            ratioSum = 0f
        }
    }
    if (current.isNotEmpty()) rows += JustifiedRow(current, targetHeightDp, full = false)
    return rows
}

@Composable
private fun DynamicPhotosList(
    groups: Map<String, List<IndexedValue<MediaItem>>>,
    columns: Int,
    onOpen: (Int) -> Unit,
    selection: Set<String>,
    onSelect: (MediaItem) -> Unit,
    onSelectDay: (List<MediaItem>) -> Unit,
    modifier: Modifier,
    scrollKey: String?,
) {
    BoxWithConstraints(modifier) {
        val gapDp = LocalAppearance.current.galleryGap.toFloat()
        val widthDp = maxWidth.value - 2 * gapDp // the list's content padding
        val targetHeightDp = widthDp / columns.coerceAtLeast(1)
        val days = remember(groups, widthDp, targetHeightDp, gapDp) {
            groups.map { (title, entries) -> title to justify(entries, widthDp, targetHeightDp, gapDp) }
        }

        LazyColumn(
            state = rememberKeptListState(scrollKey?.let { "$it:dynamic" }),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(gapDp.dp),
            verticalArrangement = Arrangement.spacedBy(gapDp.dp),
        ) {
            days.forEach { (title, rows) ->
                item(key = "header:$title") {
                    val dayItems = groups[title].orEmpty()
                    DayHeader(title, selection.isNotEmpty(), dayItems.all { it.value.path in selection }) {
                        onSelectDay(dayItems.map { it.value })
                    }
                }
                rowItems(rows, key = { it.entries.first().value.path }) { row ->
                    Row(
                        Modifier.fillMaxWidth().height(row.heightDp.dp),
                        horizontalArrangement = Arrangement.spacedBy(gapDp.dp),
                    ) {
                        row.entries.forEach { (index, item) ->
                            val ratio = item.layoutRatio()
                            // Full rows share the width by ratio (no rounding gap at the edge); the last row is left-aligned.
                            val size = if (row.full) Modifier.weight(ratio) else Modifier.width((ratio * row.heightDp).dp)
                            PhotoCell(item, index, selection, onOpen, onSelect, size.fillMaxHeight(), ThumbCache.DYNAMIC_SIZE)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AlbumsGrid(albums: List<Album>, onOpen: (Album) -> Unit, modifier: Modifier = Modifier) {
    LazyVerticalGrid(
        state = rememberKeptGridState("gallery:albums"),
        columns = GridCells.Fixed(2),
        modifier = modifier,
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(albums, key = { it.id }) { album ->
            Box(
                Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onOpen(album) },
            ) {
                Thumbnail(album.cover, Modifier.fillMaxSize())
                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
                        .padding(10.dp),
                ) {
                    Text(
                        text = album.name,
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${album.items.size}",
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
