// SPDX-License-Identifier: AGPL-3.0-only
package app.berim

import android.app.Application
import android.content.Context
import java.io.File

/**
 * Process entry point. Its one job today is the preference-store
 * rename migration: earlier builds kept settings in stores whose
 * names ended in "_prefs" / "_service" under the old internal
 * project name; the stores are now "berim_prefs" / "berim_service".
 * Before any component reads a preference, copy every entry from a
 * legacy store into its renamed successor (existing new entries
 * win), so an upgrade keeps language, configs, subscriptions and
 * service state instead of silently resetting them. The legacy
 * files are left in place; the copy is idempotent and cheap.
 */
class BerimApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        migrateLegacyPrefs()
    }

    private fun migrateLegacyPrefs() {
        try {
            val dir = File(filesDir.parentFile, "shared_prefs")
            val files = dir.listFiles { f -> f.name.endsWith(".xml") } ?: return
            for (file in files) {
                val legacyName = file.name.removeSuffix(".xml")
                val targetName = when {
                    legacyName.endsWith("_prefs") && legacyName != "berim_prefs" ->
                        "berim_prefs"
                    legacyName.endsWith("_service") && legacyName != "berim_service" ->
                        "berim_service"
                    else -> continue
                }
                val legacy = getSharedPreferences(legacyName, Context.MODE_PRIVATE)
                val target = getSharedPreferences(targetName, Context.MODE_PRIVATE)
                val editor = target.edit()
                var copied = false
                for ((key, value) in legacy.all) {
                    if (target.contains(key)) continue
                    when (value) {
                        is String -> editor.putString(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                        is Set<*> -> @Suppress("UNCHECKED_CAST")
                            editor.putStringSet(key, value as Set<String>)
                        else -> continue
                    }
                    copied = true
                }
                if (copied) editor.commit()
            }
        } catch (_: Exception) {
            // Migration must never block startup; worst case the
            // app starts with fresh settings, as it would have
            // without the migration.
        }
    }
}
