package com.avesdrop.suite.feature.music

import com.avesdrop.suite.core.media.WaveformCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.avesdrop.suite.core.media.AddToPlaylistDialog
import com.avesdrop.suite.core.media.PlaylistStore
import com.avesdrop.suite.core.media.PropertiesScreen
import com.avesdrop.suite.core.prefs.LocalAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import com.avesdrop.suite.core.R as CoreR
import com.avesdrop.suite.core.design.IconAction
import androidx.compose.ui.platform.LocalView
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton

private val NpBackground = Color(0xFF14141A)
private val NpPanel = Color(0xFF24242D)
private val NpText = Color(0xFFD4D4E0)
private val NpDim = Color(0xFF9A9AAD)
private val NpAccent = Color(0xFF51518F)
private val NpBarPlayed = Color(0xFF9B9BD6)
private val NpBarRest = Color(0xFF4B4B57)

private fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60)
}

private enum class Transport { Prev, Next, Play, Pause }

/**
 * Full-screen player: cover (or the lyrics, switched by the button at the bottom right), title with a favorite heart, a waveform you can tap or drag to
 * seek, and the controls. The look follows the reference screenshots and is always dark.
 */
@Composable
internal fun NowPlayingScreen(
    controller: MediaController?,
    snapshot: PlayerSnapshot,
    byPath: Map<String, Song>,
    store: PlaylistStore,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val item = snapshot.items.getOrNull(snapshot.index)
    val path = item?.mediaId
    val song = path?.let { byPath[it] }
    val artwork = rememberArtwork(path, song?.uri, 1024)
    val lyrics by produceState<Lyrics?>(null, path) {
        value = null
        value = if (path == null) null else withContext(Dispatchers.IO) { loadLyrics(File(path)) }
    }
    val peaks by produceState<FloatArray?>(null, path) {
        value = null
        value = if (path == null) null else WaveformCache.peaks(context, path)
    }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    // Reading along shouldn't need touching the screen to keep it lit.
    val view = LocalView.current
    DisposableEffect(view, showLyrics) {
        view.keepScreenOn = showLyrics
        onDispose { view.keepScreenOn = false }
    }
    var menu by remember { mutableStateOf(false) }
    var addTo by remember { mutableStateOf<List<String>?>(null) }
    var properties by remember { mutableStateOf<List<File>?>(null) }

    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    LaunchedEffect(controller) {
        while (isActive) {
            position = controller?.currentPosition ?: 0L
            duration = controller?.duration?.takeIf { it > 0 } ?: 0L
            delay(250)
        }
    }

    val title = item?.mediaMetadata?.title?.toString() ?: path?.let { File(it).nameWithoutExtension } ?: ""
    val artist = item?.mediaMetadata?.artist?.toString().orEmpty()
    val isFavorite = path != null && store.isFavorite(path)
    val latestDuration by rememberUpdatedState(duration)

    Surface(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, color = NpBackground) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(44.dp).clickable { onClose() }) {
                    val path = Path().apply {
                        moveTo(size.width * 0.28f, size.height * 0.4f)
                        lineTo(size.width * 0.5f, size.height * 0.6f)
                        lineTo(size.width * 0.72f, size.height * 0.4f)
                    }
                    drawPath(path, NpText, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                Text(
                    text = "${snapshot.index + 1}/${snapshot.items.size}",
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    color = NpDim,
                    style = MaterialTheme.typography.labelLarge,
                )
                Box {
                    IconAction(
                        CoreR.drawable.ic_s_more_horiz,
                        "More",
                        modifier = Modifier.size(44.dp).clip(CircleShape).background(Color(0xFF2E2E38)),
                        tint = NpText,
                    ) { menu = true }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Add to playlist") },
                            onClick = {
                                menu = false
                                if (path != null) addTo = listOf(path)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Properties") },
                            onClick = {
                                menu = false
                                if (path != null) properties = listOf(File(path))
                            },
                        )
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    if (artwork != null) {
                        // A blurred copy behind the cover makes the glow around it, and the backdrop of the lyrics.
                        Image(
                            artwork.image,
                            contentDescription = null,
                            modifier = Modifier
                                .matchParentSize()
                                .graphicsLayer {
                                    scaleX = 0.94f
                                    scaleY = 0.94f
                                }
                                .blur(if (showLyrics) 22.dp else 36.dp, BlurredEdgeTreatment.Unbounded)
                                .alpha(if (showLyrics) 0.55f else 0.8f),
                            contentScale = ContentScale.Crop,
                        )
                    }
                    if (!showLyrics) {
                        Box(
                            Modifier.matchParentSize().clip(RoundedCornerShape(28.dp)).background(Color(0xFF1B1B22)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (artwork != null) {
                                Image(artwork.image, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            } else {
                                Icon(
                                    painterResource(R.drawable.ic_nav_songs),
                                    contentDescription = null,
                                    modifier = Modifier.size(96.dp),
                                    tint = Color(0xFFB8B8C8),
                                )
                            }
                        }
                    } else {
                        LyricsView(
                            lyrics = lyrics,
                            position = position,
                            onSeek = { controller?.seekTo(it) },
                            scale = LocalAppearance.current.lyricsScale / 100f,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp))
                    .background(NpPanel)
                    .padding(horizontal = 24.dp)
                    .padding(top = 20.dp, bottom = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title, color = NpText, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (artist.isNotEmpty()) Text(artist, color = NpDim, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { if (path != null) store.toggleFavorite(path) }, modifier = Modifier.size(52.dp)) {
                        Icon(
                            painterResource(if (isFavorite) CoreR.drawable.ic_s_heart else CoreR.drawable.ic_s_heart_outline),
                            contentDescription = if (isFavorite) "Remove from favorites" else "Add to favorites",
                            modifier = Modifier.size(34.dp),
                            tint = if (isFavorite) NpBarPlayed else NpDim,
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                WaveformSeek(
                    peaks = peaks,
                    progress = if (duration > 0) position.toFloat() / duration else 0f,
                    onSeek = { fraction -> controller?.seekTo((fraction * latestDuration).toLong()) },
                )
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        Text(clock(position), color = NpDim, style = MaterialTheme.typography.bodySmall)
                    }
                    TransportIcon(Transport.Prev, 44.dp) { controller?.seekToPrevious() }
                    Spacer(Modifier.width(16.dp))
                    Box(Modifier.size(72.dp).clip(CircleShape).background(NpAccent), contentAlignment = Alignment.Center) {
                        TransportIcon(if (snapshot.playing) Transport.Pause else Transport.Play, 72.dp) {
                            togglePlay(controller, snapshot.playing)
                        }
                    }
                    Spacer(Modifier.width(16.dp))
                    TransportIcon(Transport.Next, 44.dp) { controller?.seekToNext() }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        Text(clock(duration), color = NpDim, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                        IconAction(
                            CoreR.drawable.ic_s_shuffle,
                            if (snapshot.shuffle) "Shuffle is on" else "Shuffle is off",
                            tint = if (snapshot.shuffle) NpBarPlayed else NpDim,
                        ) { controller?.shuffleModeEnabled = !snapshot.shuffle }
                        IconAction(
                            if (snapshot.repeat == Player.REPEAT_MODE_ONE) CoreR.drawable.ic_s_repeat_one else CoreR.drawable.ic_s_repeat,
                            when (snapshot.repeat) {
                                Player.REPEAT_MODE_ONE -> "Repeat one"
                                Player.REPEAT_MODE_ALL -> "Repeat all"
                                else -> "Repeat is off"
                            },
                            tint = if (snapshot.repeat != Player.REPEAT_MODE_OFF) NpBarPlayed else NpDim,
                        ) { controller?.repeatMode = nextRepeat(snapshot.repeat) }
                    }
                    IconAction(
                        CoreR.drawable.ic_s_lyrics,
                        if (showLyrics) "Hide lyrics" else "Show lyrics",
                        modifier = Modifier.align(Alignment.CenterEnd),
                        tint = if (showLyrics) NpBarPlayed else NpDim,
                    ) { showLyrics = !showLyrics }
                }
            }
        }
    }

    addTo?.let { paths -> AddToPlaylistDialog(store, paths) { addTo = null } }
    properties?.let { files ->
        PropertiesScreen(files, onChanged = { old, now -> musicFileChanged(context, old, now) }) { properties = null }
    }
}

private fun nextRepeat(mode: Int): Int = when (mode) {
    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
    else -> Player.REPEAT_MODE_OFF
}

/** Outlined previous / next / play / pause icons, drawn by hand to match the reference. */
@Composable
private fun TransportIcon(kind: Transport, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    Canvas(Modifier.size(size).clip(CircleShape).clickable { onClick() }) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path()
        when (kind) {
            Transport.Prev -> {
                path.moveTo(w * 0.24f, h * 0.28f)
                path.lineTo(w * 0.24f, h * 0.72f)
                path.moveTo(w * 0.74f, h * 0.28f)
                path.lineTo(w * 0.38f, h * 0.5f)
                path.lineTo(w * 0.74f, h * 0.72f)
                path.close()
            }
            Transport.Next -> {
                path.moveTo(w * 0.76f, h * 0.28f)
                path.lineTo(w * 0.76f, h * 0.72f)
                path.moveTo(w * 0.26f, h * 0.28f)
                path.lineTo(w * 0.62f, h * 0.5f)
                path.lineTo(w * 0.26f, h * 0.72f)
                path.close()
            }
            Transport.Play -> {
                path.moveTo(w * 0.38f, h * 0.27f)
                path.lineTo(w * 0.72f, h * 0.5f)
                path.lineTo(w * 0.38f, h * 0.73f)
                path.close()
            }
            Transport.Pause -> {
                path.addRoundRect(androidx.compose.ui.geometry.RoundRect(w * 0.32f, h * 0.29f, w * 0.45f, h * 0.71f, CornerRadius(w * 0.04f)))
                path.addRoundRect(androidx.compose.ui.geometry.RoundRect(w * 0.55f, h * 0.29f, w * 0.68f, h * 0.71f, CornerRadius(w * 0.04f)))
            }
        }
        drawPath(path, NpText, style = stroke)
    }
}

/** Bars from the real loudness of the song; tap or drag to seek. Bars before the playhead are lighter. */
@Composable
private fun WaveformSeek(peaks: FloatArray?, progress: Float, onSeek: (Float) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val latestSeek by rememberUpdatedState(onSeek)
    val shown = dragging ?: progress
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset -> latestSeek((offset.x / size.width).coerceIn(0f, 1f)) }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { start -> dragging = (start.x / size.width).coerceIn(0f, 1f) },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        dragging = (change.position.x / size.width).coerceIn(0f, 1f)
                    },
                    onDragEnd = {
                        dragging?.let { latestSeek(it) }
                        dragging = null
                    },
                    onDragCancel = { dragging = null },
                )
            },
    ) {
        val bars = peaks?.size ?: WaveformCache.BARS
        val gap = 2.dp.toPx()
        val barWidth = ((size.width - gap * (bars - 1)) / bars).coerceAtLeast(1f)
        for (i in 0 until bars) {
            // Calmer than the raw loudness: the quietest bar is low and the loudest only about half the height.
            val level = (peaks?.get(i) ?: 0.1f).coerceIn(0f, 1f)
            val barHeight = (0.14f + 0.40f * level) * size.height
            drawRoundRect(
                color = if ((i + 0.5f) / bars <= shown) NpBarPlayed else NpBarRest,
                topLeft = Offset(i * (barWidth + gap), (size.height - barHeight) / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f),
            )
        }
    }
}

@Composable
private fun LyricsView(lyrics: Lyrics?, position: Long, onSeek: (Long) -> Unit, scale: Float, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(28.dp)).background(Color.Black.copy(alpha = 0.35f))) {
        if (lyrics == null) {
            Text(
                "No lyrics. Put a .lrc file with the same name next to the song.",
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                color = NpText.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
            )
        } else {
            val listState = rememberLazyListState()
            val current = if (lyrics.synced) lyrics.lines.indexOfLast { it.timeMs <= position } else -1
            LaunchedEffect(current) {
                if (current >= 0) listState.animateScrollToItem((current - 3).coerceAtLeast(0))
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(vertical = 40.dp, horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                itemsIndexed(lyrics.lines) { index, line ->
                    val isCurrent = index == current
                    val distance = if (current >= 0) kotlin.math.abs(index - current) else 1
                    Text(
                        text = line.text,
                        color = NpText.copy(alpha = if (isCurrent) 1f else (0.8f - 0.15f * distance).coerceAtLeast(0.25f)),
                        fontSize = (16f * scale).sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isCurrent) Color.White.copy(alpha = 0.12f) else Color.Transparent)
                            .clickable(enabled = lyrics.synced) { onSeek(line.timeMs) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}
