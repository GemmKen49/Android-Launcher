package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable

/** The lettering of a text: its color, outline and box. The same for a text on a photo and on a video. */
@Composable
internal fun TextFaceFields(face: TextFace, onChange: (TextFace) -> Unit) {
    Column {
        ColorButton("Text color", face.color) { onChange(face.copy(color = it)) }
        SwitchRow("Outline", face.outline) { onChange(face.copy(outline = it)) }
        if (face.outline) {
            ColorButton("Outline color", face.outlineColor) { onChange(face.copy(outlineColor = it)) }
            SliderField("Thickness", face.outlineWidth, 0.01f..0.4f, { onChange(face.copy(outlineWidth = it)) })
        }
        SwitchRow("Text box", face.box) { onChange(face.copy(box = it)) }
        if (face.box) {
            ColorButton("Box color", face.boxColor) { onChange(face.copy(boxColor = it)) }
            SliderField("Box size", face.boxPad, 0f..1.5f, { onChange(face.copy(boxPad = it)) })
            SliderField("Box opacity", face.boxAlpha, 0f..1f, { onChange(face.copy(boxAlpha = it)) })
        }
    }
}
