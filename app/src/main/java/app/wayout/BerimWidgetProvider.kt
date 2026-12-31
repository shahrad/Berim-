// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import app.wayout.engine.Engine
import app.wayout.proxy.Countries

/**
 * The Berim home-screen widget (item 13): connection status,
 * the proven exit country, a Next exit button and the one
 * power button (بریم؟ while off, برگردیم while on or
 * connecting, exactly the main screen's labels).
 *
 * This file is deliberately self-contained. It only READS
 * [Engine] (phase, power intent, blocking hold, exit
 * country); it never starts or stops the tunnel itself, and
 * MainActivity, L10n and Engine are untouched by it. The
 * coordinator wires the two remaining roads:
 *
 * 1. Settings enable/disable: call [setEnabled] from the
 *    settings toggle and read [isEnabled] to paint it. The
 *    flag lives in the shared "wayout_prefs" store under
 *    [KEY_WIDGET_ENABLED] (default true), so the settings UI
 *    may also read that key directly. While disabled the
 *    widget stays on the home screen, shows a disabled
 *    state, and every tap only opens the app; the component
 *    is not package-disabled, so placed widgets are not
 *    removed from under the user.
 *
 * 2. Tap actions: the power and Next exit buttons send
 *    explicit broadcast intents to this provider
 *    ([ACTION_CONNECT], [ACTION_DISCONNECT],
 *    [ACTION_NEXT_EXIT]; builders [connectIntent],
 *    [disconnectIntent], [nextExitIntent]). The receiver is
 *    exported=false, so only these PendingIntents (sent with
 *    this app's identity) can trigger them; no other app can
 *    forge a connect or disconnect tap. [handleWidgetAction]
 *    is the single seam: today it forwards the same action
 *    to MainActivity as an activity intent (see
 *    [activityIntent], carrying [EXTRA_WIDGET_ACTION] and
 *    [EXTRA_SOURCE]=[SOURCE_WIDGET]) for the coordinator to
 *    handle in onCreate/onNewIntent through the existing
 *    connect road (VPN consent, announcements, always-on).
 *    If the coordinator prefers the tile road instead, that
 *    one function is where WayOutVpnService ACTION_START /
 *    ACTION_STOP / ACTION_NEXT_EXIT get sent; nothing else
 *    in the widget changes. Note for that choice: starting
 *    an activity out of a widget broadcast can be refused
 *    by background-activity-launch rules on some Android
 *    versions, so if MainActivity handling is kept, verify
 *    the tap on device, or flip the two button
 *    PendingIntents in [buildRemoteViews] to
 *    PendingIntent.getActivity with [activityIntent] (the
 *    root/open tap already works that way). The service
 *    road has no such issue: a widget tap is a user
 *    interaction, which exempts the foreground-service
 *    start.
 *
 * Refresh: there is no periodic update
 * (updatePeriodMillis=0). The widget repaints on placement,
 * resize, tap and enable/disable, and whenever the
 * coordinator calls [refreshAll] (or sends [refreshIntent]).
 * Call it beside the existing phase-change roads (the
 * Engine state listener, the service's tile re-listen, or
 * MainActivity's render): with no widget placed it returns
 * at once, and an unchanged display is deduped, so calling
 * it on every state tick is cheap. Until that call is
 * wired, the widget shows the state as of its last repaint
 * (placement, resize or tap), never a guessed one: a fresh
 * process reads an off Engine, which is truthful, because
 * the tunnel died with the old process (same rule as the
 * Quick Settings tile).
 *
 * API floor: written for minSdk 26. No API above 26 is
 * called; the API 31 widget-info attributes (target cells,
 * description, preview layout) live in res/xml-v31 only.
 * No vector drawable and no bundled font inside the
 * RemoteViews: the launcher process inflates them, where
 * both are unreliable on older Android, so the logo is the
 * launcher PNG and text wears the platform sans (Persian
 * still renders, in the system face).
 */
class BerimWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        updateAll(context, force = true)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        // A resize may cross the compact threshold; repaint
        // this one widget even if the display text is the
        // same, because the layout choice may have changed.
        runCatching {
            val views = buildRemoteViews(
                context,
                appWidgetManager.getAppWidgetOptions(appWidgetId),
            )
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_CONNECT, ACTION_DISCONNECT, ACTION_NEXT_EXIT ->
                handleWidgetAction(context, intent.action!!)
            ACTION_REFRESH -> refreshAll(context, force = true)
            // APPWIDGET_UPDATE / DELETED / ENABLED / DISABLED /
            // OPTIONS_CHANGED keep the platform dispatch.
            else -> super.onReceive(context, intent)
        }
    }

    /**
     * The one action seam the coordinator wires. Today:
     * forward to MainActivity with the same action string.
     * A disabled widget swallows the action and repaints its
     * disabled state instead.
     */
    private fun handleWidgetAction(context: Context, action: String) {
        if (!isEnabled(context)) {
            refreshAll(context, force = true)
            return
        }
        runCatching {
            context.startActivity(
                activityIntent(context, action)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    ),
            )
        }
        // Repaint at once with the standing state; the phase
        // change that follows repaints again through the
        // coordinator's refreshAll call.
        refreshAll(context, force = true)
    }

    companion object {
        /** Power tap while off or failed: بریم؟ (connect). */
        const val ACTION_CONNECT = "app.wayout.widget.ACTION_CONNECT"

        /** Power tap while connecting or connected: برگردیم (disconnect). */
        const val ACTION_DISCONNECT = "app.wayout.widget.ACTION_DISCONNECT"

        /** Next exit tap (خروجی بعدی), live while connected or held. */
        const val ACTION_NEXT_EXIT = "app.wayout.widget.ACTION_NEXT_EXIT"

        /** Root tap: open the app, no power change. */
        const val ACTION_OPEN_APP = "app.wayout.widget.ACTION_OPEN_APP"

        /** Ask every placed widget to repaint now. */
        const val ACTION_REFRESH = "app.wayout.widget.ACTION_REFRESH"

        /** String extra on forwarded activity intents: the widget action above. */
        const val EXTRA_WIDGET_ACTION = "app.wayout.widget.EXTRA_WIDGET_ACTION"

        /** String extra naming the tap's origin; always [SOURCE_WIDGET]. */
        const val EXTRA_SOURCE = "app.wayout.widget.EXTRA_SOURCE"

        const val SOURCE_WIDGET = "widget"

        /** Shared preferences store, the same one every other setting uses. */
        const val PREFS_NAME = "wayout_prefs"

        /** Boolean enable/disable flag in [PREFS_NAME], default true. */
        const val KEY_WIDGET_ENABLED = "widget_enabled"

        private const val REQUEST_CONNECT = 1301
        private const val REQUEST_DISCONNECT = 1302
        private const val REQUEST_NEXT_EXIT = 1303
        private const val REQUEST_OPEN_APP = 1304

        /** Last display actually painted, for refresh dedupe. */
        @Volatile
        private var lastDisplayKey: String? = null

        // -------------------------------------------------- settings gate

        fun isEnabled(context: Context): Boolean = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WIDGET_ENABLED, true)
        }.getOrDefault(true)

        /**
         * The settings toggle's one call: persist the flag
         * and repaint placed widgets into or out of the
         * disabled state at once.
         */
        fun setEnabled(context: Context, enabled: Boolean) {
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_WIDGET_ENABLED, enabled)
                    .apply()
            }
            refreshAll(context, force = true)
        }

        // -------------------------------------------------- intent builders

        /**
         * Explicit broadcast intent to this provider for one
         * of the ACTION_* constants, tagged with
         * [EXTRA_SOURCE]. This is what the buttons send.
         */
        fun widgetActionIntent(context: Context, action: String): Intent =
            Intent(context, BerimWidgetProvider::class.java)
                .setAction(action)
                .putExtra(EXTRA_WIDGET_ACTION, action)
                .putExtra(EXTRA_SOURCE, SOURCE_WIDGET)

        fun connectIntent(context: Context): Intent =
            widgetActionIntent(context, ACTION_CONNECT)

        fun disconnectIntent(context: Context): Intent =
            widgetActionIntent(context, ACTION_DISCONNECT)

        fun nextExitIntent(context: Context): Intent =
            widgetActionIntent(context, ACTION_NEXT_EXIT)

        fun refreshIntent(context: Context): Intent =
            widgetActionIntent(context, ACTION_REFRESH)

        /**
         * The same action as an explicit MainActivity
         * intent: what [handleWidgetAction] forwards today,
         * and what the coordinator handles (onCreate /
         * onNewIntent) or swaps the buttons to directly.
         * The action is both the intent action and the
         * [EXTRA_WIDGET_ACTION] extra, so either read works.
         */
        fun activityIntent(context: Context, action: String): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(action)
                .putExtra(EXTRA_WIDGET_ACTION, action)
                .putExtra(EXTRA_SOURCE, SOURCE_WIDGET)

        fun openAppIntent(context: Context): Intent =
            activityIntent(context, ACTION_OPEN_APP)

        /**
         * The one-tap road the minimal widgets (item 23)
         * share with this widget's power button: an activity
         * PendingIntent carrying connect while off or failed
         * and disconnect while connecting, connected or held,
         * exactly [activityIntent]'s road into MainActivity.
         * While the widget is disabled in settings the tap
         * only opens the app. One [requestCode] per widget
         * kind is enough: the intent action is part of a
         * PendingIntent's identity, so connect, disconnect
         * and open stay three distinct PendingIntents.
         */
        internal fun tapPendingIntent(
            context: Context,
            display: Display,
            requestCode: Int,
        ): PendingIntent {
            val action = when {
                !display.enabled -> ACTION_OPEN_APP
                display.intentActive -> ACTION_DISCONNECT
                else -> ACTION_CONNECT
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                activityIntent(context, action).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE,
            )
        }

        // -------------------------------------------------- repaint

        /**
         * Repaint every placed widget of all three kinds
         * (this one plus item 23's minimal pair) from the
         * standing Engine state. No widget placed: returns
         * at once. Unchanged display: skipped unless
         * [force].
         */
        fun refreshAll(context: Context, force: Boolean = false) {
            updateAll(context, force)
        }

        private fun updateAll(context: Context, force: Boolean) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                // All three widget kinds (item 13's full
                // widget plus item 23's 1x1 switch and 2x1
                // exit-country widget) repaint from the one
                // display read, so they can never disagree
                // about the state or the exit country.
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, BerimWidgetProvider::class.java),
                )
                val miniIds = manager.getAppWidgetIds(
                    ComponentName(
                        context, BerimWidgetMiniProvider::class.java,
                    ),
                )
                val countryIds = manager.getAppWidgetIds(
                    ComponentName(
                        context, BerimWidgetCountryProvider::class.java,
                    ),
                )
                if (ids.isEmpty() && miniIds.isEmpty() &&
                    countryIds.isEmpty()
                ) {
                    return
                }
                val display = readDisplay(context)
                if (!force && display.key == lastDisplayKey) return
                lastDisplayKey = display.key
                for (id in ids) {
                    val views = buildRemoteViews(
                        context,
                        manager.getAppWidgetOptions(id),
                        display,
                    )
                    manager.updateAppWidget(id, views)
                }
                for (id in miniIds) {
                    manager.updateAppWidget(
                        id, buildMiniRemoteViews(context, display),
                    )
                }
                for (id in countryIds) {
                    manager.updateAppWidget(
                        id, buildCountryRemoteViews(context, display),
                    )
                }
            }
        }

        private fun buildRemoteViews(
            context: Context,
            options: Bundle?,
        ): RemoteViews = buildRemoteViews(context, options, readDisplay(context))

        private fun buildRemoteViews(
            context: Context,
            options: Bundle?,
            display: Display,
        ): RemoteViews {
            val minWidth = options?.getInt(
                AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0,
            ) ?: 0
            val minHeight = options?.getInt(
                AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0,
            ) ?: 0
            // Unknown size (0) paints the full layout; a
            // shrunk widget crosses into the compact one.
            val compact = (minWidth in 1 until 230) ||
                (minHeight in 1 until 135)
            val views = RemoteViews(
                context.packageName,
                if (compact) {
                    R.layout.widget_berim_compact
                } else {
                    R.layout.widget_berim
                },
            )

            views.setTextViewText(R.id.widget_status, display.statusText)
            views.setTextViewText(R.id.widget_exit, display.exitText)
            views.setTextViewText(R.id.widget_power_button, display.powerLabel)
            views.setTextViewText(
                R.id.widget_next_exit_button,
                L10n.t("Next exit"),
            )
            views.setImageViewResource(R.id.widget_status_dot, display.dotRes)

            // Power button: filled while it offers بریم؟,
            // tonal while it offers برگردیم, grey while the
            // widget is disabled in settings.
            val powerBackground: Int
            val powerTextColor: Int
            when {
                !display.enabled -> {
                    powerBackground = R.drawable.widget_berim_button_disabled
                    powerTextColor = R.color.widget_berim_on_disabled
                }
                display.intentActive -> {
                    powerBackground = R.drawable.widget_berim_button_secondary
                    powerTextColor = R.color.widget_berim_on_secondary
                }
                else -> {
                    powerBackground = R.drawable.widget_berim_button_primary
                    powerTextColor = R.color.widget_berim_on_primary
                }
            }
            views.setInt(
                R.id.widget_power_button,
                "setBackgroundResource",
                powerBackground,
            )
            views.setTextColor(
                R.id.widget_power_button,
                context.getColor(powerTextColor),
            )

            // Next exit: live while connected or traffic is
            // held, the same rule as the main screen pill.
            val nextLive = display.enabled && display.nextExitLive
            views.setBoolean(
                R.id.widget_next_exit_button, "setEnabled", nextLive,
            )
            views.setInt(
                R.id.widget_next_exit_button,
                "setBackgroundResource",
                if (nextLive) {
                    R.drawable.widget_berim_button_secondary
                } else {
                    R.drawable.widget_berim_button_disabled
                },
            )
            views.setTextColor(
                R.id.widget_next_exit_button,
                context.getColor(
                    if (nextLive) {
                        R.color.widget_berim_on_secondary
                    } else {
                        R.color.widget_berim_on_disabled
                    },
                ),
            )

            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
            // Root tap opens the app directly (activity
            // PendingIntent, no background-launch question).
            views.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(
                    context,
                    REQUEST_OPEN_APP,
                    openAppIntent(context)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP,
                        ),
                    flags,
                ),
            )
            if (display.enabled) {
                views.setOnClickPendingIntent(
                    R.id.widget_power_button,
                    PendingIntent.getActivity(
                        context,
                        if (display.intentActive) {
                            REQUEST_DISCONNECT
                        } else {
                            REQUEST_CONNECT
                        },
                        activityIntent(
                            context,
                            if (display.intentActive) ACTION_DISCONNECT
                            else ACTION_CONNECT,
                        ).addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP,
                        ),
                        flags,
                    ),
                )
                views.setOnClickPendingIntent(
                    R.id.widget_next_exit_button,
                    PendingIntent.getActivity(
                        context,
                        REQUEST_NEXT_EXIT,
                        activityIntent(context, ACTION_NEXT_EXIT)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
                            ),
                        flags,
                    ),
                )
            } else {
                // Disabled: both buttons only open the app,
                // where the settings toggle lives.
                val open = PendingIntent.getActivity(
                    context,
                    REQUEST_OPEN_APP,
                    openAppIntent(context)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP,
                        ),
                    flags,
                )
                views.setOnClickPendingIntent(R.id.widget_power_button, open)
                views.setOnClickPendingIntent(
                    R.id.widget_next_exit_button, open,
                )
            }
            return views
        }

        // -------------------------------------------------- display state

        /**
         * The one apparent state every widget paints, in
         * the order [readDisplay] judges it. The minimal
         * widgets (item 23) turn it into a background color:
         * grey off (and grey while disabled), the in-between
         * tone while connecting, the final bright tone once
         * connected, amber while traffic is held, red on
         * failure, matching the main screen's connect
         * button (item 22).
         */
        internal enum class PowerVisual {
            DISABLED, OFF, CONNECTING, CONNECTED, HELD, FAILED,
        }

        internal data class Display(
            val enabled: Boolean,
            val intentActive: Boolean,
            val nextExitLive: Boolean,
            val visual: PowerVisual,
            val statusText: String,
            val exitText: String,
            /** Proven exit country, flag plus name; "—" unless connected. */
            val countryText: String,
            val powerLabel: String,
            val dotRes: Int,
            val key: String,
        )

        /**
         * The apparent state, judged exactly as the tile
         * judges it: standing power intent paints at once,
         * startup and teardown settle behind it, a plain
         * failure stands as failed, and Connected is claimed
         * only in the CONNECTED phase (TUN up plus exit
         * proof, Engine's own rule). Engine is read, never
         * written. The exit line names the proven country
         * only, never the exit IP: the home screen is not
         * the place for it.
         */
        internal fun readDisplay(context: Context): Display {
            runCatching { L10n.load(context) }
            val fa = L10n.isFa
            val enabled = isEnabled(context)
            val phase = Engine.phase
            val held = Engine.blockingHold
            // A plain failure is truth: the power tap starts
            // again (بریم؟), it does not offer برگردیم.
            val intentActive = Engine.powerDesiredActive &&
                !(phase == Engine.Phase.FAILED && !held)
            val apparentOff = !Engine.powerDesiredActive &&
                phase != Engine.Phase.OFF
            val apparentConnecting = Engine.powerDesiredActive &&
                phase == Engine.Phase.OFF
            val connected = phase == Engine.Phase.CONNECTED && !apparentOff
            val connecting = !connected && !held &&
                (apparentConnecting ||
                    (intentActive &&
                        phase != Engine.Phase.OFF &&
                        phase != Engine.Phase.FAILED))
            val failed = phase == Engine.Phase.FAILED && !held

            // Same priority as the text branches below, so
            // the minimal widgets' color always matches the
            // words the full widget shows.
            val visual = when {
                !enabled -> PowerVisual.DISABLED
                held -> PowerVisual.HELD
                connected -> PowerVisual.CONNECTED
                connecting -> PowerVisual.CONNECTING
                failed -> PowerVisual.FAILED
                else -> PowerVisual.OFF
            }
            // The proven exit country only, and only while
            // connected: every other state shows the dash,
            // never a stale country from a dead tunnel.
            val country = Engine.exitCountry
            val countryText = when {
                connected && country.isNotEmpty() -> {
                    val flag = Countries.flagOf(country)
                    val name = Countries.nameOf(country)
                    if (flag.isEmpty()) name else "$flag $name"
                }
                connected -> "…"
                else -> "—"
            }

            val statusText: String
            val exitText: String
            val dotRes: Int
            when {
                !enabled -> {
                    statusText = if (fa) "ویجت غیرفعال است" else "Widget is off"
                    exitText = if (fa) {
                        "از تنظیمات بریم فعالش کن"
                    } else {
                        "Turn it on in Berim settings"
                    }
                    dotRes = R.drawable.widget_berim_dot_off
                }
                held -> {
                    statusText = L10n.t("Traffic blocked")
                    exitText = if (fa) {
                        "خروجی بعدی را بزن یا برگردیم"
                    } else {
                        "Tap Next exit, or head back"
                    }
                    dotRes = R.drawable.widget_berim_dot_warn
                }
                connected -> {
                    statusText = L10n.t("On our way")
                    exitText = if (country.isNotEmpty()) {
                        if (fa) {
                            "خروجی: $countryText"
                        } else {
                            "Exit: $countryText"
                        }
                    } else if (fa) {
                        "خروجی: در حال بررسی"
                    } else {
                        "Exit: checking"
                    }
                    dotRes = R.drawable.widget_berim_dot_on
                }
                connecting -> {
                    val line = Engine.statusLine
                    statusText = if (line.isNotBlank() && line != "Off") {
                        L10n.t(line)
                    } else {
                        L10n.t("Connecting")
                    }
                    exitText = L10n.t("Finding next exit")
                    dotRes = R.drawable.widget_berim_dot_warn
                }
                failed -> {
                    statusText = L10n.t("Failed")
                    val line = Engine.statusLine
                    exitText = if (line.isNotBlank() && line != "Off") {
                        L10n.t(line)
                    } else if (fa) {
                        "دوباره بریم؟"
                    } else {
                        "Try again?"
                    }
                    dotRes = R.drawable.widget_berim_dot_failed
                }
                else -> {
                    statusText = L10n.t("Off")
                    exitText = if (fa) {
                        "خروجی بعدی بعد از اتصال فعال می‌شود"
                    } else {
                        "Next exit unlocks once connected"
                    }
                    dotRes = R.drawable.widget_berim_dot_off
                }
            }

            val powerLabel = if (intentActive) {
                L10n.t("Let's head back")
            } else {
                L10n.t("Let's go?")
            }
            val nextExitLive = connected || held
            val key = listOf(
                enabled, intentActive, nextExitLive, fa, visual,
                statusText, exitText, countryText, powerLabel, dotRes,
            ).joinToString("|")
            return Display(
                enabled = enabled,
                intentActive = intentActive,
                nextExitLive = nextExitLive,
                visual = visual,
                statusText = statusText,
                exitText = exitText,
                countryText = countryText,
                powerLabel = powerLabel,
                dotRes = dotRes,
                key = key,
            )
        }
    }
}
