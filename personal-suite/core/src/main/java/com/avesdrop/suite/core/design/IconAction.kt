package com.avesdrop.suite.core.design

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource

/** A button that is just an icon. [label] is what a screen reader says for it. */
@Composable
fun IconAction(
    @DrawableRes icon: Int,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = Color.Unspecified,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, modifier = modifier, enabled = enabled) {
        val color = when {
            tint == Color.Unspecified -> LocalContentColor.current
            enabled -> tint
            else -> tint.copy(alpha = 0.38f)
        }
        Icon(painterResource(icon), contentDescription = label, tint = color)
    }
}
