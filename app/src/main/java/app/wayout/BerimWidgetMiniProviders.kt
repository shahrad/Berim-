// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.widget.RemoteViews

/**
 * The two minimal home-screen widgets (item 23), beside
 * item 13's full widget in [BerimWidgetProvider]:
 *
 * - [BerimWidgetMiniProvider]: a 1x1 all-purpose switch.
 *   Only the app icon on a rounded background whose color
 *   is the state: grey while off, the in-between tone
 *   while connecting, the final bright tone once
 *   connected (the main screen connect button's rule,
 *   item 22), amber while traffic is held, red on
 *   failure. One tap connects or disconnects.
 * - [BerimWidgetCountryProvider]: a 2x1 switch that also
 *   names the proven exit country beside the icon ("—"
 *   whenever not connected, never a stale country).
 *
 * Both are paint-only shells over the shared logic in
 * [BerimWidgetProvider]: the same apparent-state read
 * ([BerimWidgetProvider.readDisplay]), the same settings
 * gate ([BerimWidgetProvider.isEnabled]; disabled paints
 * grey and a tap only opens the app), the same tap road
 * ([BerimWidgetProvider.tapPendingIntent], an activity
 * PendingIntent into MainActivity), and the same repaint
 * road ([BerimWidgetProvider.refreshAll] repaints all
 * three widget kinds from one read). No periodic update,
 * exactly like the full widget. Receivers are
 * exported=false in the manifest; the system widget
 * service and this app's own PendingIntents still reach
 * them, and no other app can forge a tap.
 *
 * API floor minSdk 26, RemoteViews-safe layouts only: no
 * vector drawable and no bundled font in the launcher
 * process, so the icon is the launcher PNG and the
 * country text wears the platform sans.
 */
class BerimWidgetMiniProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        BerimWidgetProvider.refreshAll(context, force = true)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        BerimWidgetProvider.refreshAll(context, force = true)
    }
}

class BerimWidgetCountryProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        BerimWidgetProvider.refreshAll(context, force = true)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        BerimWidgetProvider.refreshAll(context, force = true)
    }
}

private const val REQUEST_MINI_TAP = 1311
private const val REQUEST_COUNTRY_TAP = 1312

/** Rounded background drawable for one apparent state. */
private fun miniBackgroundRes(
    visual: BerimWidgetProvider.Companion.PowerVisual,
): Int = when (visual) {
    // Disabled in settings paints the same grey as off;
    // the tap road is what differs (open app only).
    BerimWidgetProvider.Companion.PowerVisual.DISABLED,
    BerimWidgetProvider.Companion.PowerVisual.OFF ->
        R.drawable.widget_berim_mini_off
    BerimWidgetProvider.Companion.PowerVisual.CONNECTING ->
        R.drawable.widget_berim_mini_connecting
    BerimWidgetProvider.Companion.PowerVisual.CONNECTED ->
        R.drawable.widget_berim_mini_connected
    BerimWidgetProvider.Companion.PowerVisual.HELD ->
        R.drawable.widget_berim_mini_held
    BerimWidgetProvider.Companion.PowerVisual.FAILED ->
        R.drawable.widget_berim_mini_failed
}

/** Text color that stays readable on [miniBackgroundRes]. */
private fun miniOnColorRes(
    visual: BerimWidgetProvider.Companion.PowerVisual,
): Int = when (visual) {
    BerimWidgetProvider.Companion.PowerVisual.DISABLED,
    BerimWidgetProvider.Companion.PowerVisual.OFF ->
        R.color.widget_berim_mini_on_off
    BerimWidgetProvider.Companion.PowerVisual.CONNECTING ->
        R.color.widget_berim_mini_on_connecting
    BerimWidgetProvider.Companion.PowerVisual.CONNECTED ->
        R.color.widget_berim_mini_on_connected
    BerimWidgetProvider.Companion.PowerVisual.HELD ->
        R.color.widget_berim_mini_on_held
    BerimWidgetProvider.Companion.PowerVisual.FAILED ->
        R.color.widget_berim_mini_on_failed
}

/** The 1x1 switch: icon only, the whole widget is the tap. */
internal fun buildMiniRemoteViews(
    context: Context,
    display: BerimWidgetProvider.Companion.Display,
): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.widget_berim_mini)
    views.setInt(
        R.id.widget_mini_root,
        "setBackgroundResource",
        miniBackgroundRes(display.visual),
    )
    // No visible words on a 1x1 switch, so the status text
    // rides as the content description for accessibility.
    views.setContentDescription(R.id.widget_mini_root, display.statusText)
    views.setOnClickPendingIntent(
        R.id.widget_mini_root,
        BerimWidgetProvider.tapPendingIntent(
            context, display, REQUEST_MINI_TAP,
        ),
    )
    return views
}

/** The 2x1 switch: icon plus the proven exit country. */
internal fun buildCountryRemoteViews(
    context: Context,
    display: BerimWidgetProvider.Companion.Display,
): RemoteViews {
    val views = RemoteViews(
        context.packageName, R.layout.widget_berim_country,
    )
    views.setInt(
        R.id.widget_country_root,
        "setBackgroundResource",
        miniBackgroundRes(display.visual),
    )
    views.setTextViewText(R.id.widget_country_text, display.countryText)
    views.setTextColor(
        R.id.widget_country_text,
        context.getColor(miniOnColorRes(display.visual)),
    )
    views.setContentDescription(
        R.id.widget_country_root,
        "${display.statusText} · ${display.countryText}",
    )
    views.setOnClickPendingIntent(
        R.id.widget_country_root,
        BerimWidgetProvider.tapPendingIntent(
            context, display, REQUEST_COUNTRY_TAP,
        ),
    )
    return views
}
