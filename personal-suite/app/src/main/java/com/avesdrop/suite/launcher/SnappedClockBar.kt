package com.avesdrop.suite.launcher

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avesdrop.suite.core.prefs.LocalAppearance
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val barShadow = Shadow(Color.Black.copy(alpha = 0.45f), Offset(0f, 2f), 8f)

/**
 * The clock of the snapped home screen: hours, minutes and seconds left to right, and the day and date at the
 * right end, like a top bar. Size follows the bar height; seconds and date follow the settings. Ticks only while [active].
 */
@Composable
fun SnappedClockBar(active: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val a = LocalAppearance.current
    val is24Hour = remember { DateFormat.is24HourFormat(context) }
    val dateFormatter = remember { DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault()) }
    var now by remember { mutableStateOf(LocalDateTime.now()) }

    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (true) {
            now = LocalDateTime.now()
            delay(1000 - System.currentTimeMillis() % 1000)
        }
    }

    val hour = if (is24Hour) now.hour else (now.hour % 12).let { if (it == 0) 12 else it }
    val timeSize = (a.snapBarHeight * 0.45f).sp
    val style = TextStyle(
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = timeSize,
        shadow = barShadow,
    )
    // Every digit sits in a fixed cell (same idea as the big clock), so the bar never jiggles as digits change.
    val cellWidth = with(density) { (timeSize.value * 0.62f).sp.toDp() }
    val cellHeight = with(density) { (timeSize.value * 0.9f).sp.toDp() }
    val separatorWidth = cellWidth * 0.5f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(a.snapBarHeight.dp)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarDigits("%02d".format(hour), style, cellWidth, cellHeight)
        BarSeparator(separatorWidth, cellHeight, style)
        BarDigits("%02d".format(now.minute), style, cellWidth, cellHeight)
        if (a.snapShowSeconds) {
            BarSeparator(separatorWidth, cellHeight, style)
            BarDigits("%02d".format(now.second), style, cellWidth, cellHeight)
        }
        if (a.snapShowDate) {
            Spacer(Modifier.weight(1f))
            FadingText(
                text = now.format(dateFormatter),
                style = TextStyle(
                    color = Color.White,
                    fontSize = (timeSize.value * 0.6f).sp,
                    fontWeight = FontWeight.Medium,
                    shadow = barShadow,
                ),
                durationMs = 400,
                centred = false,
            )
        }
    }
}

@Composable
private fun BarDigits(text: String, style: TextStyle, cellWidth: androidx.compose.ui.unit.Dp, cellHeight: androidx.compose.ui.unit.Dp) {
    Row {
        text.forEach { digit ->
            FadingText(text = digit.toString(), style = style, modifier = Modifier.size(cellWidth, cellHeight))
        }
    }
}

@Composable
private fun BarSeparator(width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp, style: TextStyle) {
    Box(Modifier.width(width).height(height), contentAlignment = Alignment.Center) {
        Text(
            text = ":",
            style = style.copy(color = Color.White.copy(alpha = 0.7f)),
            softWrap = false,
            maxLines = 1,
            modifier = Modifier.wrapContentSize(Alignment.Center, unbounded = true),
        )
    }
}
