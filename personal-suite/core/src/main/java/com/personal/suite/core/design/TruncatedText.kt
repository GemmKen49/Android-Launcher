package com.personal.suite.core.design

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import com.personal.suite.core.prefs.NameTruncation

/**
 * Text that may use up to [maxLines] lines and, when it is still too long, loses its end ("long na…"),
 * its middle ("long…me.mp4") or its start ("…name.mp4"), as chosen by [mode].
 */
@Composable
fun TruncatedText(
    text: String,
    mode: NameTruncation,
    maxLines: Int,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
) {
    if (mode == NameTruncation.End) {
        Text(text = text, modifier = modifier, color = color, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        return
    }
    val measurer = rememberTextMeasurer()
    val measureStyle = LocalTextStyle.current.merge(style)
    BoxWithConstraints(modifier) {
        val widthPx = constraints.maxWidth
        val shown = remember(text, mode, maxLines, widthPx, measureStyle) {
            fitText(measurer, text, mode, maxLines, widthPx, measureStyle)
        }
        Text(text = shown, color = color, style = style, maxLines = maxLines, overflow = TextOverflow.Clip)
    }
}

private fun candidate(text: String, mode: NameTruncation, keep: Int): String = when (mode) {
    NameTruncation.Start -> "…" + text.takeLast(keep)
    NameTruncation.Middle -> {
        val head = keep / 2
        text.take(head) + "…" + text.takeLast(keep - head)
    }
    NameTruncation.End -> text.take(keep) + "…"
}

/** The longest version of [text] that fits [maxLines] lines in [widthPx], found by halving the search range. */
private fun fitText(
    measurer: TextMeasurer,
    text: String,
    mode: NameTruncation,
    maxLines: Int,
    widthPx: Int,
    style: TextStyle,
): String {
    if (widthPx <= 0 || widthPx == Constraints.Infinity) return text
    val constraints = Constraints(maxWidth = widthPx)
    fun fits(value: String): Boolean =
        !measurer.measure(value, style = style, overflow = TextOverflow.Clip, maxLines = maxLines, constraints = constraints).hasVisualOverflow
    if (fits(text)) return text
    var low = 0
    var high = text.length - 1
    while (low < high) {
        val mid = (low + high + 1) / 2
        if (fits(candidate(text, mode, mid))) low = mid else high = mid - 1
    }
    return candidate(text, mode, low)
}
