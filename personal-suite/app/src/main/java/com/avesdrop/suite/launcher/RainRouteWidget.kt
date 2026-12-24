package com.avesdrop.suite.launcher

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avesdrop.suite.core.prefs.LocalAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val MALAYSIA = ZoneOffset.ofHours(8)
private const val DAY = 86_400L
private const val REFRESH_EVERY_MS = 30 * 60_000L

private fun clock(epoch: Long): String =
    DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(Instant.ofEpochSecond(epoch).atOffset(MALAYSIA))

private fun dayStart(epoch: Long): Long = Math.floorDiv(epoch + MALAYSIA.totalSeconds, DAY) * DAY - MALAYSIA.totalSeconds

private fun dayName(start: Long, todayStart: Long): String = when (((start - todayStart) / DAY).toInt()) {
    -1 -> "Yesterday"
    0 -> "Today"
    1 -> "Tomorrow"
    else -> DateTimeFormatter.ofPattern("EEE", Locale.US).format(Instant.ofEpochSecond(start + 3600).atOffset(MALAYSIA))
}

private enum class RrGraph(val title: String) { TEMPERATURE("Temperature"), RAIN("Rain chance"), WIND("Wind"), UV("UV"), AIR("Air quality") }

private class GraphData(val title: String, val unit: String, val times: List<Long>, val values: List<Double?>, val second: List<Double?>?, val fixedMin: Double?, val fixedMax: Double?)

private fun graphFor(kind: RrGraph, hours: List<RrHour>, aqi: List<Pair<Long, Int>>): GraphData? {
    val times = hours.map { it.time }
    val g = when (kind) {
        RrGraph.TEMPERATURE -> GraphData("Temperature", "°", times, hours.map { it.temp.toDouble() }, hours.map { it.feels?.toDouble() }.takeIf { l -> l.any { it != null } }, null, null)
        RrGraph.RAIN -> GraphData("Chance of rain", "%", times, hours.map { it.rain.toDouble() }, null, 0.0, 100.0)
        RrGraph.WIND -> GraphData("Wind and gusts", " km/h", times, hours.map { it.wind?.toDouble() }, hours.map { it.gust?.toDouble() }.takeIf { l -> l.any { it != null } }, 0.0, null)
        RrGraph.UV -> GraphData("UV index", "", times, hours.map { it.uv }, null, 0.0, null)
        RrGraph.AIR -> {
            val inDay = aqi.filter { p -> hours.isNotEmpty() && p.first >= hours.first().time && p.first <= hours.last().time }
            GraphData("Air quality (US AQI)", "", inDay.map { it.first }, inDay.map { it.second.toDouble() }, null, 0.0, null)
        }
    }
    return g.takeIf { it.values.count { v -> v != null } >= 2 }
}

/**
 * RainRoute's weather, drawn by the launcher itself: a widget on the home grid that is not an Android app widget.
 * The data arrives from the RainRoute app through its content provider (see [RainRouteLink]); tapping the top opens RainRoute.
 */
@Composable
internal fun RainRouteWidget(height: Dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<RrState>(RrState.Loading) }
    var refreshing by remember { mutableStateOf(false) }
    var changes by remember { mutableIntStateOf(0) }
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }

    // RainRoute saves a newer forecast: read it straight away.
    DisposableEffect(Unit) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                changes++
            }
        }
        val registered = runCatching { context.contentResolver.registerContentObserver(RainRouteLink.URI, true, observer) }.isSuccess
        onDispose { if (registered) context.contentResolver.unregisterContentObserver(observer) }
    }
    LaunchedEffect(changes) {
        val read = withContext(Dispatchers.IO) { RainRouteLink.read(context, refresh = false) }
        // A failed read must not wipe a forecast that is already showing.
        if (read is RrState.Ready || state !is RrState.Ready) state = read
    }
    // Ask RainRoute to go online now and then. It keeps its own cache time, so this costs no data when it is fresh.
    LaunchedEffect(Unit) {
        while (true) {
            refreshing = true
            val read = withContext(Dispatchers.IO) { RainRouteLink.read(context, refresh = true) }
            refreshing = false
            if (read is RrState.Ready || state !is RrState.Ready) state = read
            delay(REFRESH_EVERY_MS)
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis() / 1000
            delay(60_000 - (System.currentTimeMillis() % 60_000))
        }
    }

    val card = MaterialTheme.colorScheme.surface.copy(alpha = LocalAppearance.current.cardOpacity)
    Box(modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)).background(card)) {
        when (val s = state) {
            RrState.Loading -> Message("RainRoute weather", "Loading…")
            RrState.NotInstalled -> Message("RainRoute is not installed", "Install RainRoute to see its weather here.")
            RrState.NoData -> Message("No weather yet", "Open RainRoute once to load the forecast.") { RainRouteLink.open(context) }
            is RrState.Ready -> WeatherBody(
                s.weather, now, height, refreshing,
                onOpen = { RainRouteLink.open(context) },
                onRefresh = {
                    if (!refreshing) scope.launch {
                        refreshing = true
                        val read = withContext(Dispatchers.IO) { RainRouteLink.read(context, refresh = true) }
                        refreshing = false
                        if (read is RrState.Ready) state = read
                    }
                },
            )
        }
    }
}

@Composable
private fun Message(title: String, detail: String, onClick: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun WeatherBody(w: RrWeather, now: Long, height: Dp, refreshing: Boolean, onOpen: () -> Unit, onRefresh: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    val c = w.current
    val h = height.value

    val today = dayStart(now)
    val dayStarts = remember(w.hours) { w.hours.map { dayStart(it.time) }.distinct().sorted() }
    var picked by remember { mutableStateOf<Long?>(null) }
    val selected = picked?.takeIf { it in dayStarts } ?: today.takeIf { it in dayStarts } ?: dayStarts.firstOrNull() ?: today
    val dayHours = remember(w.hours, selected) { w.hours.filter { it.time >= selected && it.time < selected + DAY } }

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(c.icon, fontSize = 30.sp)
                    Text("${c.temp}°", fontSize = if (h < 200) 34.sp else 44.sp, color = ink)
                    Column {
                        Text(c.label, style = MaterialTheme.typography.titleSmall, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Feels ${c.feels}°", style = MaterialTheme.typography.bodySmall, color = soft)
                    }
                }
                Text(
                    "${w.area} · ${clock(w.fetchedAt)}" + if (w.stale) " · offline copy" else "",
                    style = MaterialTheme.typography.labelSmall, color = soft, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (refreshing) "…" else "⟳", fontSize = 22.sp, color = soft,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onRefresh).padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        w.warning?.let {
            Text(
                "Warning: $it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onErrorContainer, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        if (h >= 190) {
            val wind = "Wind ${c.wind} km/h" + (c.windDir?.let { " from $it" } ?: "") + (c.gust?.let { ", gusts $it" } ?: "")
            Text(
                listOfNotNull(wind, w.aqi?.let { "AQI $it" + (w.aqiLabel?.let { l -> " ($l)" } ?: "") }, c.uv?.let { "UV ${it.roundToInt()}" }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = soft, maxLines = 2,
            )
        }
        if (h >= 260) {
            val vis = c.visibility?.let { "Visibility ${if (it >= 10) it.toInt().toString() else "%.1f".format(Locale.US, it)} km" }
            Text(
                listOfNotNull("Humidity ${c.humidity}%", c.pressure?.let { "$it hPa" }, vis, c.cloud?.let { "Cloud $it%" }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = soft, maxLines = 2,
            )
        }
        if (h >= 330 && dayStarts.size > 1) {
            DayTabs(dayStarts, selected, today) { picked = it }
        }
        if (h >= 330 && dayHours.isNotEmpty()) {
            HourStrip(dayHours, now, isToday = selected == today)
        }
        if (h >= 440) {
            GraphPanel(dayHours, w.aqiHours, selected, Modifier.weight(1f).fillMaxWidth())
        } else {
            Box(Modifier.weight(1f))
        }
        if (h >= 150 && w.days.isNotEmpty()) {
            DaysRow(w.days, if (h >= 300) 5 else 4)
        }
    }
}

@Composable
private fun DayTabs(starts: List<Long>, selected: Long, today: Long, onPick: (Long) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        itemsIndexed(starts, key = { _, s -> s }) { _, start ->
            val on = start == selected
            Text(
                dayName(start, today), style = MaterialTheme.typography.labelMedium,
                color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onPick(start) }.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun HourStrip(hours: List<RrHour>, now: Long, isToday: Boolean) {
    val state = rememberLazyListState()
    val current = if (isToday) hours.indexOfLast { it.time <= now } else -1
    // Start with the current hour in view, and bring it back when the day or the hour changes.
    LaunchedEffect(hours.firstOrNull()?.time, current) {
        state.scrollToItem((if (current >= 0) current - 1 else 0).coerceAtLeast(0))
    }
    LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        itemsIndexed(hours, key = { _, hr -> hr.time }) { i, hr ->
            Column(
                Modifier.width(54.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (i == current) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent)
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(clock(hr.time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(hr.icon, fontSize = 18.sp)
                Text("${hr.temp}°", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                Text("${hr.rain}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun DaysRow(days: List<RrDay>, count: Int) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        days.take(count).forEach { d ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(d.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(d.icon, fontSize = 18.sp)
                Text("${d.max}°/${d.min}°", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                Text("${d.rain}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun GraphPanel(dayHours: List<RrHour>, aqi: List<Pair<Long, Int>>, day: Long, modifier: Modifier) {
    val available = remember(dayHours, aqi) { RrGraph.entries.filter { graphFor(it, dayHours, aqi) != null } }
    var kind by remember { mutableStateOf(RrGraph.TEMPERATURE) }
    val shown = kind.takeIf { it in available } ?: available.firstOrNull()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (shown == null) {
            Text("No graph data for this day.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(available) { _, k ->
                val on = k == shown
                Text(
                    k.title, style = MaterialTheme.typography.labelSmall,
                    color = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .clickable { kind = k }.padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        val data = remember(shown, dayHours, aqi) { graphFor(shown, dayHours, aqi) }
        if (data != null) LineGraph(data, key = "$day/${shown.name}", modifier = Modifier.fillMaxWidth().weight(1f))
    }
}

/** A line graph with a value axis and a time axis. Tap or drag to read one point. */
@Composable
private fun LineGraph(data: GraphData, key: String, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.primary
    val lineTwo = MaterialTheme.colorScheme.tertiary
    val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val label = MaterialTheme.colorScheme.onSurfaceVariant
    val measurer = rememberTextMeasurer()
    val labelStyle = remember(label) { TextStyle(color = label, fontSize = 10.sp) }
    var selection by remember(key) { mutableIntStateOf(-1) }

    val all = data.values.filterNotNull() + (data.second?.filterNotNull() ?: emptyList())
    val lo = data.fixedMin ?: ((all.minOrNull() ?: 0.0) - 1)
    var hi = data.fixedMax ?: ((all.maxOrNull() ?: 1.0) + 1)
    if (hi - lo < 1e-6) hi = lo + 1

    Column(modifier) {
        val sel = selection.takeIf { it in data.times.indices }
        Text(
            sel?.let { i ->
                val a = data.values[i]?.let { "%.0f%s".format(Locale.US, it, data.unit) } ?: "–"
                val b = data.second?.getOrNull(i)?.let { " / %.0f%s".format(Locale.US, it, data.unit) } ?: ""
                "${clock(data.times[i])}  $a$b"
            } ?: data.title,
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
        )
        Box(
            Modifier.fillMaxWidth().weight(1f)
                .pointerInput(key) {
                    detectTapGestures { p -> selection = nearest(p.x, 34.dp.toPx(), size.width - 38.dp.toPx(), data.times.size) }
                }
                .pointerInput(key) {
                    detectHorizontalDragGestures(
                        onDragStart = { p -> selection = nearest(p.x, 34.dp.toPx(), size.width - 38.dp.toPx(), data.times.size) },
                        onHorizontalDrag = { change, _ -> selection = nearest(change.position.x, 34.dp.toPx(), size.width - 38.dp.toPx(), data.times.size) },
                    )
                },
        ) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val left = 34.dp.toPx()
                val bottom = 14.dp.toPx()
                val top = 4.dp.toPx()
                val plotW = size.width - left - 4.dp.toPx()
                val plotH = size.height - top - bottom
                if (plotW <= 0f || plotH <= 0f) return@Canvas
                val n = data.times.size
                fun x(i: Int) = left + if (n <= 1) 0f else plotW * i / (n - 1)
                fun y(v: Double) = top + plotH * (1f - ((v - lo) / (hi - lo)).toFloat())

                for (step in 0..2) {
                    val v = lo + (hi - lo) * step / 2
                    val yy = y(v)
                    drawLine(grid, Offset(left, yy), Offset(left + plotW, yy), 1.dp.toPx())
                    val text = "%.0f".format(Locale.US, v)
                    val m = measurer.measure(text, labelStyle)
                    drawText(m, topLeft = Offset(left - 4.dp.toPx() - m.size.width, yy - m.size.height / 2f))
                }
                var i = 0
                while (i < n) {
                    val m = measurer.measure(clock(data.times[i]), labelStyle)
                    drawText(m, topLeft = Offset((x(i) - m.size.width / 2f).coerceIn(left, size.width - m.size.width), size.height - bottom + 2.dp.toPx()))
                    i += (n / 4).coerceAtLeast(1)
                }
                fun path(series: List<Double?>): Path {
                    val p = Path()
                    var open = false
                    series.forEachIndexed { idx, v ->
                        if (v == null) { open = false; return@forEachIndexed }
                        if (open) p.lineTo(x(idx), y(v)) else { p.moveTo(x(idx), y(v)); open = true }
                    }
                    return p
                }
                data.second?.let { drawPath(path(it), lineTwo, style = Stroke(2.dp.toPx())) }
                drawPath(path(data.values), line, style = Stroke(2.5.dp.toPx()))
                sel?.let { idx ->
                    drawLine(label.copy(alpha = 0.5f), Offset(x(idx), top), Offset(x(idx), top + plotH), 1.dp.toPx())
                    data.values[idx]?.let { drawCircle(line, 4.dp.toPx(), Offset(x(idx), y(it))) }
                    data.second?.getOrNull(idx)?.let { drawCircle(lineTwo, 3.dp.toPx(), Offset(x(idx), y(it))) }
                }
            }
        }
    }
}

/** Which point is under [px], for a plot that starts [left] px in and is [plotWidth] px wide (the same margins the drawing uses). */
private fun nearest(px: Float, left: Float, plotWidth: Float, count: Int): Int {
    if (count <= 0 || plotWidth <= 0f) return -1
    return (((px - left) / plotWidth).coerceIn(0f, 1f) * (count - 1)).roundToInt().coerceIn(0, count - 1)
}
