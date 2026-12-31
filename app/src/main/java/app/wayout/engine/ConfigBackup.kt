// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Berim item 32: backup and restore of the user's own
 * subscriptions and manual configs as one versioned JSON
 * file the user carries between phones.
 *
 * SECURITY: a backup file is a credential file. It holds
 * subscription URLs whole (panel tokens ride in their path
 * and query) and every manual config raw, exactly the
 * secrets [Subscriptions] keeps out of logs. The exported
 * text must never reach a log line, an analytics payload
 * or a crash report, whole or in part; this module logs
 * counts only, and callers must do the same. The UI should
 * tell the user to keep the file private, like a password.
 *
 * Shape (version 1):
 * {"app":"berim","kind":"config-backup","version":1,
 *  "exportedAt":<epoch ms>,"entries":[
 *   {"kind":"subscription","name":..,"url":..,"enabled":..,
 *    "autoUpdate":..,"updateIntervalMinutes":..,
 *    "cachedConfigs":[..]},
 *   {"kind":"list","name":..,"enabled":..,"configs":[..]},
 *   {"kind":"single","name":..,"enabled":..,"config":..}]}
 *
 * A subscription carries its cached configs beside its URL
 * so a restore still lands the configs when the panel is
 * unreachable from the new phone (the plain network in Iran
 * often cannot reach it): the URL road is tried first, the
 * cache is the fallback, restored as a pasted list under
 * the subscription's name. When the URL road succeeds the
 * cache in the file is ignored and the fresh fetch stands.
 *
 * Import is a merge, never a replace: nothing already
 * stored is removed or overwritten, an entry that already
 * exists (same URL, same single raw, same pasted-list set,
 * the [Subscriptions.add] dedupe identities) is skipped
 * untouched, and every genuinely new entry rides
 * [Subscriptions.add] itself, so link/config detection,
 * validation, caps and dedupe are the add road's own. The
 * backup's name, enable switch and auto-update settings
 * are applied to a newly added entry only. [importJson]
 * blocks on the network once per new subscription URL,
 * exactly like [Subscriptions.add]; call it off the main
 * thread. The JSON build/parse half is pure and unit
 * tested; only export/import touch Context.
 */
object ConfigBackup {

    const val FORMAT_VERSION = 1

    /**
     * Outcome of [importJson], counts only. A subscription
     * counts added when its URL entry was created; when the
     * URL fetch failed but its cached configs landed as a
     * list it counts in [subscriptionsRestoredFromCache] and
     * its configs in [configsAdded], not as an added
     * subscription. Manual configs count per config: a
     * single is one, a pasted list counts its configs.
     * Skipped means already present, refused by the add
     * road (dead panel with no cache, store full, unreadable
     * config) or, for [invalidSkipped], an entry in the
     * file too damaged to attempt. Counts only, so the
     * generated toString is safe to log.
     */
    data class ImportResult(
        val subscriptionsAdded: Int,
        val subscriptionsSkipped: Int,
        val subscriptionsRestoredFromCache: Int,
        val configsAdded: Int,
        val configsSkipped: Int,
        val invalidSkipped: Int,
    ) {
        val totalAdded: Int get() = subscriptionsAdded + configsAdded
        val totalSkipped: Int
            get() = subscriptionsSkipped + configsSkipped + invalidSkipped
    }

    // The store itself caps at 64 MB written; a backup of a
    // full store stays under that, so a larger file is not
    // one of ours and is refused before parsing holds it.
    private const val MAX_BACKUP_CHARS = 64 * 1024 * 1024
    // Store caps are 256 entries and 5,000 configs per
    // subscription; the parse caps sit above them so a
    // legitimate backup always reads whole, and the add
    // road enforces the real store caps per entry.
    private const val MAX_ENTRIES = 1_024
    private const val MAX_CONFIGS_PER_ENTRY = 5_000
    private const val MAX_NAME_CHARS = 100

    /**
     * Every stored subscription and manual config, disabled
     * ones included, as backup JSON text. Sensitive: see
     * the module note. Serialization of a large cache can
     * take a moment; call off the main thread.
     */
    fun exportJson(context: Context): String {
        LivingLog.init(context)
        val snapshot = Subscriptions.backupSnapshot(context)
        val entries = snapshot.map { entry ->
            when (entry.kind) {
                Subscriptions.Kind.SINGLE -> BackupEntry(
                    kind = BackupEntry.Kind.SINGLE,
                    name = entry.name,
                    enabled = entry.enabled,
                    config = entry.raw,
                )
                Subscriptions.Kind.SUB -> if (entry.url != null) {
                    BackupEntry(
                        kind = BackupEntry.Kind.SUBSCRIPTION,
                        name = entry.name,
                        enabled = entry.enabled,
                        url = entry.url,
                        autoUpdate = entry.autoUpdate,
                        updateIntervalMinutes = entry.updateIntervalMinutes,
                        configs = entry.configs,
                    )
                } else {
                    BackupEntry(
                        kind = BackupEntry.Kind.LIST,
                        name = entry.name,
                        enabled = entry.enabled,
                        configs = entry.configs,
                    )
                }
            }
        }
        val text = buildJson(BackupData(System.currentTimeMillis(), entries, 0))
        LivingLog.log(
            "BACKUP", "config backup exported",
            mapOf(
                "entries" to entries.size.toString(),
                "chars" to text.length.toString(),
            ),
        )
        return text
    }

    /**
     * Merge a backup file into the store. Throws
     * IllegalArgumentException with a plain reason when the
     * file is empty, oversized, damaged, not a Berim config
     * backup, or from a newer format version; in those
     * cases nothing is touched. Otherwise returns the
     * counts; existing data is never removed or changed.
     * Blocks on the network per new subscription URL.
     */
    fun importJson(context: Context, text: String): ImportResult {
        LivingLog.init(context)
        val data = parseJson(text)
        var subscriptionsAdded = 0
        var subscriptionsSkipped = 0
        var restoredFromCache = 0
        var configsAdded = 0
        var configsSkipped = 0

        for (entry in data.entries) {
            when (entry.kind) {
                BackupEntry.Kind.SUBSCRIPTION -> {
                    val url = entry.url.orEmpty()
                    if (Subscriptions.entryIdForBackup(context, url = url) != null) {
                        subscriptionsSkipped++
                        continue
                    }
                    val newId = addAndFindNewId(context, url)
                    if (newId != null) {
                        applyMeta(context, newId, entry)
                        subscriptionsAdded++
                    } else if (entry.configs.isNotEmpty()) {
                        // Panel unreachable from here: the
                        // cache in the file still restores
                        // the configs, as a named list.
                        val cached = entry.configs.distinct()
                        if (Subscriptions.entryIdForBackup(
                                context, listConfigs = cached,
                            ) != null
                        ) {
                            subscriptionsSkipped++
                            configsSkipped += cached.size
                        } else {
                            val listId = addAndFindNewId(
                                context, cached.joinToString("\n"),
                            )
                            if (listId != null) {
                                applyMeta(context, listId, entry)
                                restoredFromCache++
                                configsAdded += cached.size
                            } else {
                                subscriptionsSkipped++
                                configsSkipped += cached.size
                            }
                        }
                    } else {
                        subscriptionsSkipped++
                    }
                }
                BackupEntry.Kind.SINGLE -> {
                    val raw = entry.config.orEmpty()
                    if (Subscriptions.entryIdForBackup(
                            context, singleRaw = raw,
                        ) != null
                    ) {
                        configsSkipped++
                        continue
                    }
                    val newId = addAndFindNewId(context, raw)
                    if (newId != null) {
                        applyMeta(context, newId, entry)
                        configsAdded++
                    } else {
                        configsSkipped++
                    }
                }
                BackupEntry.Kind.LIST -> {
                    val configs = entry.configs.distinct()
                    if (Subscriptions.entryIdForBackup(
                            context, listConfigs = configs,
                        ) != null
                    ) {
                        configsSkipped += configs.size
                        continue
                    }
                    val newId = addAndFindNewId(
                        context, configs.joinToString("\n"),
                    )
                    if (newId != null) {
                        applyMeta(context, newId, entry)
                        configsAdded += configs.size
                    } else {
                        configsSkipped += configs.size
                    }
                }
            }
        }

        val result = ImportResult(
            subscriptionsAdded = subscriptionsAdded,
            subscriptionsSkipped = subscriptionsSkipped,
            subscriptionsRestoredFromCache = restoredFromCache,
            configsAdded = configsAdded,
            configsSkipped = configsSkipped,
            invalidSkipped = data.invalidEntries,
        )
        LivingLog.log(
            "BACKUP", "config backup imported",
            mapOf(
                "subscriptionsAdded" to result.subscriptionsAdded.toString(),
                "subscriptionsSkipped" to result.subscriptionsSkipped.toString(),
                "restoredFromCache" to result.subscriptionsRestoredFromCache.toString(),
                "configsAdded" to result.configsAdded.toString(),
                "configsSkipped" to result.configsSkipped.toString(),
                "invalidSkipped" to result.invalidSkipped.toString(),
            ),
        )
        return result
    }

    /**
     * One [Subscriptions.add] call, answering the id of the
     * entry it created, or null when it refused (its
     * IllegalArgumentException is the skip verdict) or the
     * entry vanished meanwhile. The before/after id diff
     * is the identity, never the returned message text.
     */
    private fun addAndFindNewId(context: Context, input: String): String? {
        val before = Subscriptions.all(context).mapTo(HashSet()) { it.id }
        try {
            Subscriptions.add(context, input)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return Subscriptions.all(context).firstOrNull { it.id !in before }?.id
    }

    /**
     * The backup's name and switches onto a just-added
     * entry. Add creates entries enabled, so only a
     * disabled backup entry needs the switch flipped, on
     * the same setEnabled road the UI uses. A failed meta
     * write leaves the add road's own name and switches;
     * the entry itself stands either way.
     */
    private fun applyMeta(context: Context, id: String, entry: BackupEntry) {
        Subscriptions.applyBackupMeta(
            context, id,
            name = entry.name,
            autoUpdate = if (entry.kind == BackupEntry.Kind.SUBSCRIPTION) {
                entry.autoUpdate
            } else {
                null
            },
            updateIntervalMinutes = if (
                entry.kind == BackupEntry.Kind.SUBSCRIPTION
            ) {
                entry.updateIntervalMinutes
            } else {
                null
            },
        )
        if (!entry.enabled) Subscriptions.setEnabled(context, id, false)
    }

    // ------------------------------------------------- pure JSON half

    /**
     * One backup entry. [configs] is a list's configs or a
     * subscription's cached configs; [config] a single's
     * raw; [url] a subscription's link. Plain class with
     * no generated toString: it carries credentials.
     */
    internal class BackupEntry(
        val kind: Kind,
        val name: String?,
        val enabled: Boolean,
        val url: String? = null,
        val config: String? = null,
        val configs: List<String> = emptyList(),
        val autoUpdate: Boolean = false,
        val updateIntervalMinutes: Long =
            Subscriptions.DEFAULT_UPDATE_INTERVAL_MINUTES,
    ) {
        enum class Kind { SUBSCRIPTION, LIST, SINGLE }
    }

    /** Parsed backup: entries plus how many file entries were too damaged to attempt. */
    internal class BackupData(
        val exportedAt: Long,
        val entries: List<BackupEntry>,
        val invalidEntries: Int,
    )

    internal fun buildJson(data: BackupData): String {
        val entries = JSONArray()
        for (entry in data.entries) {
            val item = JSONObject()
            item.put(
                "kind",
                when (entry.kind) {
                    BackupEntry.Kind.SUBSCRIPTION -> "subscription"
                    BackupEntry.Kind.LIST -> "list"
                    BackupEntry.Kind.SINGLE -> "single"
                },
            )
            entry.name?.takeIf { it.isNotBlank() }?.let { item.put("name", it) }
            item.put("enabled", entry.enabled)
            when (entry.kind) {
                BackupEntry.Kind.SUBSCRIPTION -> {
                    item.put("url", entry.url.orEmpty())
                    item.put("autoUpdate", entry.autoUpdate)
                    item.put("updateIntervalMinutes", entry.updateIntervalMinutes)
                    item.put("cachedConfigs", JSONArray(entry.configs))
                }
                BackupEntry.Kind.LIST ->
                    item.put("configs", JSONArray(entry.configs))
                BackupEntry.Kind.SINGLE ->
                    item.put("config", entry.config.orEmpty())
            }
            entries.put(item)
        }
        val root = JSONObject()
        root.put("app", "berim")
        root.put("kind", "config-backup")
        root.put("version", FORMAT_VERSION)
        root.put("exportedAt", data.exportedAt)
        root.put("entries", entries)
        return root.toString(2)
    }

    /**
     * Parse and validate a backup file whole, before any
     * entry is attempted, so a damaged or foreign file
     * changes nothing. A file that is ours but holds a few
     * damaged entries still restores the sound ones; the
     * damaged count rides in [BackupData.invalidEntries].
     */
    internal fun parseJson(text: String): BackupData {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Backup file is empty")
        }
        if (trimmed.length > MAX_BACKUP_CHARS) {
            throw IllegalArgumentException("Backup file is too large")
        }
        val root = try {
            JSONObject(trimmed)
        } catch (e: JSONException) {
            throw IllegalArgumentException(
                "This file is not a Berim config backup",
            )
        }
        if (root.optString("app") != "berim" ||
            root.optString("kind") != "config-backup"
        ) {
            throw IllegalArgumentException(
                "This file is not a Berim config backup",
            )
        }
        if (!root.has("version") || root.opt("version") !is Number) {
            throw IllegalArgumentException(
                "Backup file is damaged or incomplete",
            )
        }
        val version = root.optInt("version")
        if (version > FORMAT_VERSION) {
            throw IllegalArgumentException(
                "This backup was made by a newer version of Berim",
            )
        }
        if (version < 1) {
            throw IllegalArgumentException(
                "Backup file is damaged or incomplete",
            )
        }
        val rawEntries = root.optJSONArray("entries")
            ?: throw IllegalArgumentException(
                "Backup file is damaged or incomplete",
            )
        if (rawEntries.length() > MAX_ENTRIES) {
            throw IllegalArgumentException("Backup file is too large")
        }
        val entries = ArrayList<BackupEntry>()
        var invalid = 0
        for (i in 0 until rawEntries.length()) {
            val parsed = rawEntries.optJSONObject(i)?.let { parseEntry(it) }
            if (parsed == null) invalid++ else entries.add(parsed)
        }
        return BackupData(
            exportedAt = root.optLong("exportedAt", 0L),
            entries = entries,
            invalidEntries = invalid,
        )
    }

    /** One entry, or null when it is too damaged to attempt. */
    private fun parseEntry(item: JSONObject): BackupEntry? {
        val name = item.optString("name").trim()
            .take(MAX_NAME_CHARS).takeIf { it.isNotEmpty() }
        // Absent switch reads enabled, the store's own
        // migration rule for a field a writer did not know.
        val enabled = if (item.has("enabled")) {
            item.optBoolean("enabled", true)
        } else {
            true
        }
        return when (item.optString("kind")) {
            "subscription" -> {
                val url = item.optString("url").trim()
                // The add road validates the URL whole; here
                // only the scheme gate keeps a config raw or
                // free text from counting as a subscription.
                if (!url.startsWith("https://", ignoreCase = true) &&
                    !url.startsWith("http://", ignoreCase = true)
                ) {
                    return null
                }
                val cached = parseConfigs(item.optJSONArray("cachedConfigs"))
                    ?: return null
                BackupEntry(
                    kind = BackupEntry.Kind.SUBSCRIPTION,
                    name = name,
                    enabled = enabled,
                    url = url,
                    configs = cached,
                    autoUpdate = item.optBoolean("autoUpdate", false),
                    updateIntervalMinutes = item
                        .optLong(
                            "updateIntervalMinutes",
                            Subscriptions.DEFAULT_UPDATE_INTERVAL_MINUTES,
                        )
                        .coerceIn(15L, 30L * 24 * 60),
                )
            }
            "list" -> {
                val configs = parseConfigs(item.optJSONArray("configs"))
                    ?: return null
                if (configs.isEmpty()) return null
                BackupEntry(
                    kind = BackupEntry.Kind.LIST,
                    name = name,
                    enabled = enabled,
                    configs = configs,
                )
            }
            "single" -> {
                val config = item.optString("config").trim()
                if (config.isEmpty() || config.any { it.isWhitespace() }) {
                    return null
                }
                BackupEntry(
                    kind = BackupEntry.Kind.SINGLE,
                    name = name,
                    enabled = enabled,
                    config = config,
                )
            }
            else -> null
        }
    }

    /**
     * A configs array of raw strings, distinct, or null
     * when the array itself is damaged (not an array, a
     * non-string member, past the per-entry cap). Blank
     * members drop; an absent array reads empty, which a
     * subscription may legitimately carry and a list may
     * not (the caller refuses an empty list).
     */
    private fun parseConfigs(array: JSONArray?): List<String>? {
        if (array == null) return emptyList()
        if (array.length() > MAX_CONFIGS_PER_ENTRY) return null
        val configs = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val raw = array.opt(i) as? String ?: return null
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) configs.add(trimmed)
        }
        return ArrayList(configs)
    }
}
