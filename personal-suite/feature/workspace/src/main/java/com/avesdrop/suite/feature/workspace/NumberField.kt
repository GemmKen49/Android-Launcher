package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A number that can be typed, or counted up and down with the buttons beside it (hold one to keep counting).
 * With [wraps], counting past one end of [range] carries on from the other.
 */
@Composable
internal fun NumberField(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    step: Float = 1f,
    decimals: Int = 0,
    unit: String = "",
    wraps: Boolean = false,
    signed: Boolean = false, // numbers below zero can be typed
) {
    fun show(number: Float) = String.format(Locale.US, "%.${decimals}f", number)
    var text by remember { mutableStateOf(show(value)) }
    // A change from elsewhere (a button, a drag) replaces what is in the box; typing the same number doesn't.
    LaunchedEffect(value) {
        val typed = text.replace(',', '.').toFloatOrNull()
        if (typed == null || show(typed) != show(value)) text = show(value)
    }

    fun count(direction: Int) {
        val factor = 10f.pow(decimals)
        var next = ((value + direction * step) * factor).roundToInt() / factor
        if (wraps) {
            if (next > range.endInclusive) next = range.start
            if (next < range.start) next = range.endInclusive
        }
        next = next.coerceIn(range.start, range.endInclusive)
        text = show(next)
        onChange(next)
    }

    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        StepButton("−") { count(-1) }
        OutlinedTextField(
            value = text,
            onValueChange = { typed ->
                text = typed.filter { it.isDigit() || it == '.' || it == ',' || signed && it == '-' }.take(6)
                val number = text.replace(',', '.').toFloatOrNull()
                // Below the lowest value it may still be half typed, so it waits.
                if (number != null && number >= range.start) onChange(minOf(number, range.endInclusive))
            },
            singleLine = true,
            suffix = if (unit.isEmpty()) null else ({ Text(unit) }),
            // The number pads have no minus sign.
            keyboardOptions = KeyboardOptions(keyboardType = if (signed) KeyboardType.Text else KeyboardType.Decimal),
            textStyle = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center),
            modifier = Modifier.padding(horizontal = 6.dp).width(100.dp).onFocusChanged { if (!it.isFocused) text = show(value) },
        )
        StepButton("+") { count(1) }
    }
}

@Composable
private fun StepButton(symbol: String, onStep: () -> Unit) {
    val step by rememberUpdatedState(onStep)
    Box(
        Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        coroutineScope {
                            var repeated = false
                            val repeat = launch {
                                delay(400)
                                while (true) {
                                    repeated = true
                                    step()
                                    delay(80)
                                }
                            }
                            val released = tryAwaitRelease()
                            repeat.cancel()
                            if (released && !repeated) step()
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, style = MaterialTheme.typography.titleLarge)
    }
}
