package com.avesdrop.suite.core.prefs

import androidx.compose.runtime.compositionLocalOf

/** User-adjustable look of the suite. The defaults are the current design. Edited in Settings. */
data class Appearance(
    val dynamicColor: Boolean = true,
    // Home clock
    val clockMonospace: Boolean = true, // every digit sits in its own fixed-width cell, so no digit ever shifts its neighbour
    val clockSize: Float = 90f, // sp, hours and minutes
    val clockDigitWidth: Float = 0.45f, // cell width as a fraction of the font size
    val clockLineGap: Float = 0f, // dp between hours, minutes and seconds
    val clockSecondsScale: Float = 0.45f, // seconds size relative to hours and minutes
    val clockShowSeconds: Boolean = true,
    val clockShowDate: Boolean = true,
    val clockVerticalBias: Float = 0.77f, // -1 = top, 1 = bottom
    // Dock
    val dockIconSize: Float = 44f, // dp
    // Drawer
    val drawerColumns: Int = 2,
    val drawerIconSize: Float = 30f, // dp
    val cardOpacity: Float = 0.75f,
    val cardCornerRadius: Float = 16f, // dp
    val iconCorner: Float = 25f, // app icon rounding, percent of the side; 50 = circle
    val drawerScrim: Float = 0.45f,
    // Gallery
    val galleryColumns: Int = 4, // square grid: columns; dynamic layout: roughly how many photos fit in a row
    val galleryGap: Int = 2, // dp between photos in the Photos timeline and search results
    val viewerImmersive: Boolean = true, // photo viewer and video player hide the status/navigation bars together with their controls
    val videoAutoRotate: Boolean = true, // a video turns the screen to landscape or portrait to fit itself
    val videoAutoplay: Boolean = true, // go on to the next video of the queue when one ends
    val seekSeconds: Int = 10, // video player rewind / fast-forward step
    val subtitlesDefaultOn: Boolean = true, // switch on the subtitles that sit next to a video
    val musicStripY: Int = 0, // percent from the top: where the Music player sits on the home screen
    val lyricsScale: Int = 100, // percent, size of the lyrics in the Music player
    val galleryDynamic: Boolean = false, // Photos timeline: each photo keeps its own aspect ratio (justified rows)
    // Home widgets
    val widgetColumns: Int = 1, // 1..4; several widgets can share a row
    val widgetGap: Float = 12f, // dp
    // Snapped home (swipe up): the clock becomes a top bar and the widgets scroll below it
    val snapShowSeconds: Boolean = true,
    val snapShowDate: Boolean = true, // day and date at the right end of the bar
    val snapBarHeight: Float = 56f, // dp
)

val LocalAppearance = compositionLocalOf { Appearance() }

/**
 * A widget on the home screen. [span] = columns it occupies (0 = the smallest the widget allows),
 * [heightDp] = 0 means the widget's own default height. Both are clamped to the widget's declared limits.
 */
data class WidgetPlacement(val id: Int, val span: Int = 0, val heightDp: Int = 0) {
    /** True for a widget the launcher draws itself (see [RAINROUTE_WIDGET_ID]) rather than an Android app widget. */
    val isBuiltin: Boolean get() = id <= BUILTIN_ID_LIMIT
}

/** Android's app widget ids are positive, so ids at or below this value are free for the launcher's own widgets. */
const val BUILTIN_ID_LIMIT = -1000

/** The RainRoute weather widget, drawn by the launcher from data RainRoute sends over its content provider. */
const val RAINROUTE_WIDGET_ID = -1001

internal fun encodePlacements(list: List<WidgetPlacement>): String =
    list.joinToString(";") { "${it.id},${it.span},${it.heightDp}" }

internal fun decodePlacements(raw: String?): List<WidgetPlacement> =
    raw?.split(';')?.mapNotNull { part ->
        val fields = part.split(',')
        val id = fields.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
        WidgetPlacement(id, fields.getOrNull(1)?.toIntOrNull() ?: 0, fields.getOrNull(2)?.toIntOrNull() ?: 0)
    } ?: emptyList()
