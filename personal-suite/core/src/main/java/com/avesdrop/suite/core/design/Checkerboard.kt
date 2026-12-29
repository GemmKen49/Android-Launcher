package com.avesdrop.suite.core.design

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.min

/**
 * A checkerboard behind [picture], so that what is see-through in it can be told from black. Nothing is drawn for a
 * picture without transparency. [fitted] is for a picture shown whole in the middle of this box (ContentScale.Fit),
 * where the board must not reach past it; otherwise the picture fills the box.
 */
fun Modifier.checkerboard(picture: ImageBitmap?, fitted: Boolean = false, square: Dp = 8.dp): Modifier =
    if (picture == null || !picture.hasAlpha) {
        this
    } else {
        drawBehind {
            val scale = if (fitted) min(size.width / picture.width, size.height / picture.height) else 0f
            val width = if (fitted) picture.width * scale else size.width
            val height = if (fitted) picture.height * scale else size.height
            val left = (size.width - width) / 2f
            val top = (size.height - height) / 2f
            val side = square.toPx()
            clipRect(left, top, left + width, top + height) {
                drawRect(Color(0xFF2B2B2B), Offset(left, top), Size(width, height))
                for (row in 0 until ceil(height / side).toInt()) {
                    for (column in row % 2 until ceil(width / side).toInt() step 2) {
                        drawRect(Color(0xFF3D3D3D), Offset(left + column * side, top + row * side), Size(side, side))
                    }
                }
            }
        }
    }
