package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * A range bar with its value in a box that can be typed into. [value] and [range] are what is kept; the number shown
 * is [value] times [shownAs], so that a 1.0 can read as 100.
 */
@Composable
internal fun SliderField(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    shownAs: Float = 100f,
    onHeld: (Boolean) -> Unit = {}, // true while the bar is being dragged
) {
    fun show(number: Float) = (number * shownAs).roundToInt().toString()
    var text by remember { mutableStateOf(show(value)) }
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(value, typing) { if (!typing) text = show(value) }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(88.dp), style = MaterialTheme.typography.bodySmall)
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = {
                typing = false
                text = show(it)
                onHeld(true)
                onChange(it)
            },
            onValueChangeFinished = { onHeld(false) },
            valueRange = range,
            modifier = Modifier.weight(1f),
        )
        BasicTextField(
            value = text,
            onValueChange = { typed ->
                typing = true
                text = typed.filter { it.isDigit() || it == '-' }.take(5)
                text.toIntOrNull()?.let {
                    val number = it / shownAs
                    if (number in range) onChange(number)
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier
                .padding(start = 8.dp)
                .width(52.dp)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(6.dp))
                .padding(vertical = 6.dp)
                .onFocusChanged { if (!it.isFocused) typing = false },
        )
    }
}
