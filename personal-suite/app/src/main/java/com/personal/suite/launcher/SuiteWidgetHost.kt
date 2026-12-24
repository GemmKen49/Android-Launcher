package com.personal.suite.launcher

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.widget.RemoteViews
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs

/** Hosts regular Android app widgets (any installed widget, e.g. Breezy Weather's). */
class SuiteWidgetHost(context: Context) : AppWidgetHost(context, HOST_ID) {

    override fun onCreateView(
        context: Context,
        appWidgetId: Int,
        appWidget: AppWidgetProviderInfo?,
    ): AppWidgetHostView = SuiteWidgetHostView(context)

    companion object {
        const val HOST_ID = 1024
    }
}

/**
 * Host view for one widget. A widget that updates itself (a clock, weather, a playing track) fades its new content in
 * instead of snapping to it.
 */
class SuiteWidgetHostView(context: Context) : AppWidgetHostView(context) {

    private var shown = false

    override fun updateAppWidget(remoteViews: RemoteViews?) {
        super.updateAppWidget(remoteViews)
        if (shown) {
            animate().cancel()
            alpha = 0.45f
            animate().alpha(1f).setDuration(260).start()
        } else {
            shown = true
        }
    }
}
