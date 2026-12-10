package com.geecee.escapelauncher.feature.newwidgets

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView

/**
 * A modular Composable for rendering an Android App Widget.
 *
 * @param appWidgetId The ID of the widget to render.
 * @param widgetHostManager The manager providing the AppWidgetHost and AppWidgetManager.
 * @param modifier Modifier for sizing and positioning the widget.
 */
@Composable
fun WidgetRenderer(
    appWidgetId: Int,
    widgetHostManager: WidgetHostManager,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    // Widget IDs are always positive; 0 is INVALID_APPWIDGET_ID and -1 is the launcher's "no widget" default
    if (appWidgetId <= AppWidgetManager.INVALID_APPWIDGET_ID) return

    // Create or retrieve the host view
    val hostView = remember(appWidgetId) {
        try {
            val widgetInfo = widgetHostManager.manager.getAppWidgetInfo(appWidgetId)
            if (widgetInfo != null) {
                widgetHostManager.host.createView(context, appWidgetId, widgetInfo).apply {
                    setAppWidget(appWidgetId, widgetInfo)
                }
            } else {
                Log.e("WidgetRenderer", "Widget info not found for ID $appWidgetId")
                null
            }
        } catch (e: Exception) {
            Log.e("WidgetRenderer", "Error creating widget view: ${e.message}")
            null
        }
    }

    hostView?.let { view ->
        key(appWidgetId) {
            AndroidView(
                factory = { view },
                // Many widgets (e.g. Loop Habit Tracker) build their layout from the size the host reports and stay blank without it
                modifier = modifier.onSizeChanged { size ->
                    if (size.width > 0 && size.height > 0) {
                        with(density) {
                            view.reportSize(size.width.toDp().value, size.height.toDp().value)
                        }
                    }
                }
            )
        }
    }
}

private fun AppWidgetHostView.reportSize(widthDp: Float, heightDp: Float) {
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            updateAppWidgetSize(Bundle(), listOf(SizeF(widthDp, heightDp)))
        } else {
            val w = widthDp.toInt()
            val h = heightDp.toInt()
            @Suppress("DEPRECATION")
            updateAppWidgetSize(null, w, h, w, h)
        }
    } catch (e: Exception) {
        Log.e("WidgetRenderer", "Error updating widget size: ${e.message}")
    }
}
