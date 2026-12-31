// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.safeString
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * The app language: English, Persian, Simplified Chinese or
 * Russian, chosen at the very top of the settings menu and
 * persisted in the same preferences store as every other
 * setting. On the very first launch, before any manual choice
 * exists, the primary system locale decides: Persian opens
 * Persian, Russian opens Russian, Simplified Chinese opens
 * Chinese, anything else (Traditional Chinese included, this
 * app does not claim it) opens English. That first-launch
 * result is persisted, and a manual choice in settings
 * overwrites it and wins on every later launch, in every
 * direction. Persian brings the Vazirmatn font and
 * right-to-left layout; Chinese and Russian are left-to-right
 * and wear the platform sans, whose CJK and Cyrillic faces
 * read natively where Rajdhani has no glyphs. Every language
 * is written the way its own proxy software writes it, never
 * word-swapped: Persian formal شما implied with ZWNJ
 * compounds, Chinese short verb-first labels with 出口, 配置
 * and 订阅 as everyday words, Russian plain sentences with
 * конфиг and подписка as users say them. English-origin
 * jargon (SOCKS, VPN, QR, IP, DNS, MASQUE, WARP, GitHub)
 * stays in English script in all four.
 *
 * The UI is programmatic with hardcoded English literals, so the
 * translation table is keyed by the English source string and
 * applied where text is displayed: the shared helpers in
 * MainActivity, direct text assignments, the notification, the
 * tile and the scanner. Dynamic sentences (counts, names, ports)
 * are matched by pattern below and rebuilt in Persian word
 * order, never word-swapped. Anything unmapped (config remarks,
 * subscription names, app labels, scraped values) shows as-is:
 * it is user data, not app text. The exported living log stays
 * English on purpose; it is a diagnostic file, not UI.
 */
object L10n {
    const val ENGLISH = "en"
    const val PERSIAN = "fa"

    /** Every language the picker offers, in picker order. */
    val SUPPORTED = listOf(PERSIAN, ENGLISH)
    private const val PREFS = "wayout_prefs"
    private const val KEY_LANGUAGE = "app_language"

    @Volatile
    var language: String = ENGLISH
        private set

    // load and save race in real life: the activity wraps its
    // base context while the VPN service loads for its
    // notification, and a first-launch load persisting its
    // system result must never overwrite a manual save that
    // landed between its read and its write. One lock makes
    // read, resolve, persist and the standing value atomic.
    private val languageLock = Any()

    val isFa: Boolean get() = language == PERSIAN

    /** Display font road: Persian Vazirmatn, Chinese and Russian platform sans. */
    val usesPlatformSans: Boolean get() = false

    // ---------------------------------------------------------- language resolution and context
    // Saved manual choice wins both directions; first launch
    // follows the system locale once and persists. wrap sets
    // locale and layout direction so Persian is RTL with
    // Vazirmatn on every window, scanner and tile included.
    /**
     * Pure resolution, unit-tested: a saved manual choice always
     * wins; with none saved, the primary system locale decides.
     * Tags are read the way platforms actually hand them over:
     * any case, underscore or hyphen separators, a region or
     * extension after the language, and the ISO 639-2/3 codes
     * (fas and per, rus, zho and chi, eng) beside the two
     * letter forms, so a saved "FA", "fa_IR" or "fas" is the
     * Persian choice it plainly is instead of English.
     * Persian in any variant opens Persian, Russian opens
     * Russian. For Chinese the script subtag decides first:
     * zh-Hans opens Chinese even in a Traditional region, and
     * zh-Hant opens English even in a Simplified one, because
     * the app ships Simplified only and never claims a script
     * it does not carry. With no script subtag, zh in TW, HK
     * or MO is Traditional and opens English; zh anywhere
     * else, and a bare zh, the common Android default for
     * that tag, open Chinese. A blank saved value is no
     * choice at all and falls through to the system tag; a
     * saved choice this app does not carry opens English and
     * still wins over the system.
     */
    fun resolveLanguage(saved: String?, systemLanguage: String?): String {
        val savedTag = normalizeTag(saved)
        if (savedTag.isNotEmpty()) {
            return languageOfTag(savedTag) ?: ENGLISH
        }
        return languageOfTag(normalizeTag(systemLanguage)) ?: ENGLISH
    }

    private fun normalizeTag(raw: String?): String =
        raw?.trim()?.lowercase(Locale.ROOT)
            ?.replace('_', '-')?.replace(" ", "").orEmpty()

    /** The app language one normalized tag names, or null. */
    private fun languageOfTag(tag: String): String? {
        val parts = tag.split('-').filter { it.isNotEmpty() }
        return when (parts.firstOrNull()) {
            PERSIAN, "fas", "per" -> PERSIAN
            ENGLISH, "eng" -> ENGLISH
            else -> null
        }
    }

    /** The platform locale one app language wears. */
    fun localeFor(lang: String): Locale = when (resolveLanguage(lang, null)) {
        PERSIAN -> Locale(PERSIAN)
        else -> Locale(ENGLISH)
    }

    fun load(context: Context): String = synchronized(languageLock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.safeString(KEY_LANGUAGE, null)
        if (!saved.isNullOrBlank()) {
            language = resolveLanguage(saved, null)
            return@synchronized language
        }
        // First launch, no manual choice yet: the standard
        // platform road is the primary locale of the system
        // configuration locale list (Configuration.getLocales,
        // API 24 and up; the app floor is API 29). The result is
        // persisted so the first-launch language is stable, and
        // save() overwrites it the moment the user chooses.
        // The whole read, resolve and persist runs under the
        // lock above, so a concurrent save cannot be undone
        // by a first-launch result resolved from a stale read.
        val locales = context.resources.configuration.locales
        val systemLanguage = if (locales.isEmpty) null else locales[0].toLanguageTag()
        language = resolveLanguage(null, systemLanguage)
        prefs.edit().putString(KEY_LANGUAGE, language).apply()
        language
    }

    fun save(context: Context, lang: String) {
        synchronized(languageLock) {
            language = resolveLanguage(lang, null)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LANGUAGE, language).apply()
        }
    }

    /**
     * Wrap a base context in the chosen locale, so layout
     * direction, resource qualifiers (values-fa theme with the
     * Vazirmatn font family) and platform country names follow
     * the in-app choice instead of the phone's language. The
     * process default locale is deliberately not mutated:
     * that global belongs to the phone, every WayOut road
     * that needs the app language names it explicitly
     * (localeFor, the tables below), and a silent setDefault
     * here changed formatting and casing in code that never
     * asked for the app language.
     */
    fun wrap(base: Context): Context {
        load(base)
        val locale = localeFor(language)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    /**
     * Country name in the app language from platform locale
     * data, complete for every ISO code. English keeps the
     * bundled English name; Persian, Chinese and Russian ask
     * the platform, so no country table can rot here.
     */
    fun countryName(code: String, english: String): String {
        if (language == ENGLISH) return english
        return countryNameIn(code, language, english)
    }

    /**
     * Country name in a named language, for pattern builders:
     * the named language decides, never the standing one, so
     * a Persian sentence built while another language stands
     * still names its countries in Persian. The code is
     * trimmed, case-folded in the root locale and the UK
     * alias reads as GB, the code the platform data carries.
     * An unknown code falls back to [fallback], by default
     * the normalized code itself.
     */
    internal fun countryNameIn(
        code: String,
        lang: String,
        fallback: String = code.trim().uppercase(Locale.ROOT),
    ): String {
        val normalized = code.trim().uppercase(Locale.ROOT)
            .let { if (it == "UK") "GB" else it }
        if (normalized.length != 2 || !normalized.all { it in 'A'..'Z' }) {
            return fallback
        }
        val name = Locale("", normalized)
            .getDisplayCountry(localeFor(lang))
        return if (name.isNullOrBlank() ||
            name.equals(normalized, ignoreCase = true)
        ) fallback else name
    }

    /** Persian digits for counts in prose; technical values keep Latin digits. */
    private fun faNum(text: String): String =
        text.map { c -> if (c in '0'..'9') '۰' + (c - '0') else c }.joinToString("")

    /**
     * Traffic counter in Persian: Persian digits and decimal
     * mark, unit stays English (user order 2026-12-13:
     * sign, then Persian number, then English unit). The
     * LTR isolate keeps that visual order inside the RTL
     * paragraph; without it bidi puts the unit before the
     * number. A Unicode minus is read as the sign it is and
     * a thousands comma between digits takes the Persian
     * separator, so a signed or grouped value localizes the
     * same way a plain one does. Other languages pass the
     * string through.
     */
    fun counter(text: String): String = counter(text, language)

    internal fun counter(text: String, lang: String): String {
        if (resolveLanguage(lang, null) != PERSIAN) return text
        val grouped = text.replace('\u2212', '-')
            .replace(Regex("""(?<=\d),(?=\d)"""), "\u066c")
        return "\u2066" + faNum(grouped).replace('.', '\u066b') + "\u2069"
    }

    /** A count in prose digits: Persian digits in Persian. */
    fun count(n: Int): String = count(n, language)

    internal fun count(n: Int, lang: String): String =
        if (resolveLanguage(lang, null) == PERSIAN) {
            faNum(n.toString())
        } else {
            n.toString()
        }

    /**
     * A gauge percent as one localized unit. Persian
     * reads the percent sign first with Persian digits;
     * the raw Latin form stood unlocalized on line 3 in
     * every language and its sign jumped sides in RTL.
     * A negative percent keeps its sign at the very front,
     * before the percent sign, instead of stranding it
     * between the sign and the digits.
     */
    fun percent(n: Int): String = percent(n, language)

    internal fun percent(n: Int, lang: String): String =
        if (resolveLanguage(lang, null) == PERSIAN) {
            // Logical order digits then sign (CLDR fa):
            // sign-first logical rendered the sign at the
            // far side of the digits in an RTL paragraph.
            if (n < 0) {
                "-" + faNum(n.toString().drop(1)) + "\u066a"
            } else {
                faNum(n.toString()) + "\u066a"
            }
        } else {
            "$n%"
        }

    /** A canvas gauge number: localized digits, no isolate. */
    fun gaugeNumber(text: String): String = gaugeNumber(text, language)

    internal fun gaugeNumber(text: String, lang: String): String =
        if (resolveLanguage(lang, null) == PERSIAN) {
            val grouped = text.replace('\u2212', '-')
                .replace(Regex("""(?<=\d),(?=\d)"""), "\u066c")
            faNum(grouped).replace('.', '\u066b')
        } else {
            text
        }

    /**
     * A short age in the standing language: 5s, 3m, 2h, then
     * whole days, so a three day old stamp never reads as
     * 72h. A negative age is clock skew, not a duration, and
     * reads as just now like any age under five seconds.
     */
    fun ago(seconds: Long): String = ago(seconds, language)

    internal fun ago(seconds: Long, lang: String): String {
        val standing = resolveLanguage(lang, null)
        return when {
            seconds < 5 -> translate("Just now", standing)
            seconds < 60 -> when (standing) {
                PERSIAN -> faNum(seconds.toString()) + " \u062b\u0627\u0646\u06cc\u0647"
                else -> "${seconds}s"
            }
            seconds < 3600 -> when (standing) {
                PERSIAN -> faNum((seconds / 60).toString()) + " \u062f\u0642\u06cc\u0642\u0647"
                else -> "${seconds / 60}m"
            }
            seconds < 86_400 -> when (standing) {
                PERSIAN -> faNum((seconds / 3600).toString()) + " \u0633\u0627\u0639\u062a"
                else -> "${seconds / 3600}h"
            }
            else -> when (standing) {
                PERSIAN -> faNum((seconds / 86_400).toString()) + " \u0631\u0648\u0632"
                else -> "${seconds / 86_400}d"
            }
        }
    }

    /** Translate one displayed string; English and unknown strings pass through. */
    fun t(text: String): String = translate(text, language)

    /**
     * One dynamic value (name, URL, IP, version, count
     * list) as its own bidi unit inside a Persian
     * sentence built by concatenation. Other languages
     * pass through: their paragraphs are left to right
     * and need no isolate. See BidiPolicy.
     */
    fun isolate(value: String): String =
        if (isFa) BidiPolicy.isolate(value) else value

    /** A Persian label-and-value pair as one RTL unit. */
    fun isolateRtl(value: String): String =
        if (isFa) BidiPolicy.isolateRtl(value) else value

    /**
     * The fixed table of one language, for the completeness
     * test: every language must carry exactly the Persian
     * table's keys, so a new string cannot ship translated
     * in one language and English in another.
     */
    internal fun tableKeys(lang: String): Set<String> = table(lang).keys

    /** The fixed table itself, for the completeness test. */
    internal fun table(lang: String): Map<String, String> =
        when (resolveLanguage(lang, null)) {
            PERSIAN -> FA
            else -> emptyMap()
        }

    internal fun translate(text: String, rawLang: String): String {
        val lang = resolveLanguage(rawLang, null)
        if (lang == ENGLISH || text.isEmpty()) return text
        val table = when (lang) {
            PERSIAN -> FA
            else -> return text
        }
        // Persian paragraphs carry English technical
        // tokens (DNS, GPS, domain:, *.example.com,
        // versions, ports). Every Latin or digit run
        // rides an LRI isolate so punctuation stays
        // attached and reading order is logical, in
        // explanations, labels, announcements and
        // dynamic pattern sentences alike (BidiPolicy).
        // Unknown strings are user data or unmapped
        // narration; their Latin runs isolate the same
        // way instead of reversing inside the sentence.
        fun finish(result: String): String =
            if (lang == PERSIAN) {
                BidiPolicy.isolateLatinRuns(result)
            } else {
                result
            }
        table[text]?.let { return finish(it) }
        val patterns = PATTERNS
        for ((pattern, build) in patterns) {
            val match = pattern.matchEntire(text) ?: continue
            return finish(build(match))
        }
        return finish(text)
    }

    /**
     * The update dialogue subtitle, its two sentences
     * translated separately: each pattern below matches one
     * whole sentence, so the joined string matched neither
     * and the Persian dialogue read the subtitle in English.
     */
    fun updateSubtitle(newVersion: String, currentVersion: String): String =
        updateSubtitle(newVersion, currentVersion, language)

    /** The subtitle in a named language, so tests can pin each. */
    internal fun updateSubtitle(
        newVersion: String,
        currentVersion: String,
        lang: String,
    ): String =
        translate("Berim $newVersion is on GitHub. ", lang) +
            translate("You have $currentVersion.", lang)

    // ---------------------------------------------------------- dynamic sentence patterns
    // Whole-sentence patterns rebuilt in Persian word order,
    // never word-swapped. Values inside (counts, names,
    // ports, versions) ride through; technical digits and
    // Latin jargon keep their script inside the RTL line.
    private val PATTERNS: MutableList<Pair<Regex, (MatchResult) -> String>> = mutableListOf(
        Regex("""Invalid lines: (.+) and (\d+) more""") to { m ->
            "خط‌های نامعتبر: ${m.groupValues[1]} و ${faNum(m.groupValues[2])} تای دیگر"
        },
        Regex("""Invalid lines: (.+)""") to { m -> "خط‌های نامعتبر: ${m.groupValues[1]}" },
        Regex("""Warning lines: (.+) and (\d+) more""") to { m ->
            "خط‌های دارای هشدار: ${m.groupValues[1]} و ${faNum(m.groupValues[2])} تای دیگر"
        },
        Regex("""Warning lines: (.+)""") to { m -> "خط‌های دارای هشدار: ${m.groupValues[1]}" },
        Regex("""\+(\d+) more""") to { m -> "+${faNum(m.groupValues[1])} مورد دیگر" },
        Regex("""1 valid entry""") to { "۱ مورد معتبر" },
        Regex("""(\d+) valid entries""") to { m -> "${faNum(m.groupValues[1])} مورد معتبر" },
        Regex("""(\d+) selected""") to { m -> "${faNum(m.groupValues[1])} برنامه انتخاب شده" },
        Regex("""(\d+) configs in list""") to { m -> "${faNum(m.groupValues[1])} کانفیگ در فهرست" },
        Regex("""(\d+) configs""") to { m -> "${faNum(m.groupValues[1])} کانفیگ" },
        Regex("""1 config""") to { "۱ کانفیگ" },
        Regex("""Show more apps \((\d+) more\)""") to { m -> "نمایش برنامه‌های بیشتر (${faNum(m.groupValues[1])} تای دیگر)" },
        Regex("""Show more countries \((\d+) more\)""") to { m -> "نمایش کشورهای بیشتر (${faNum(m.groupValues[1])} تای دیگر)" },
        Regex("""Fraud score (\d+)""") to { m -> "امتیاز تقلب ${faNum(m.groupValues[1])}" },
        Regex("""(\d+) flagged""") to { m -> "${faNum(m.groupValues[1])} مورد علامت خورده" },
        Regex("""Port must be 1 to 65535, not (\d+) or (\d+)""") to { m ->
            "پورت باید بین 1 تا 65535 باشد، به‌جز ${m.groupValues[1]} و ${m.groupValues[2]}"
        },
        Regex("""Version (.+) is available""") to { m -> "نسخهٔ ${m.groupValues[1]} آمده است" },
        Regex("""You have (.+)\.""") to { m -> "نسخهٔ شما ${m.groupValues[1]} است." },
        Regex("""Berim (.+) is on GitHub\. ?""") to { m -> "Berim ${m.groupValues[1]} روی GitHub منتشر شده است. " },
        Regex("""Bundled with the app, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "همراه برنامه است و در پس‌زمینه به‌روز می‌شود. منبع ذخیره‌شده: ${m.groupValues[1]}، آخرین نسخه."
        },
        Regex("""Update failed\. Bundled data stands, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "به‌روزرسانی نشد. دادهٔ همراه برنامه سر جایش است و در پس‌زمینه به‌روز می‌شود. منبع ذخیره‌شده: ${m.groupValues[1]}، آخرین نسخه."
        },
        Regex("""Update failed\. Last update (.+)\. Saved source: (.+), latest release\.""") to { m ->
            "به‌روزرسانی نشد. آخرین به‌روزرسانی ${m.groupValues[1]} بود. منبع ذخیره‌شده: ${m.groupValues[2]}، آخرین نسخه."
        },
        Regex("""Updated (.+)\. Saved source: (.+), latest release\. Files refresh in background\.""") to { m ->
            "${m.groupValues[1]} به‌روز شد. منبع ذخیره‌شده: ${m.groupValues[2]}، آخرین نسخه. فایل‌ها در پس‌زمینه به‌روز می‌شوند."
        },
        Regex("""Confirm removing (.+)""") to { m -> "«${m.groupValues[1]}» حذف شود؟" },
        Regex("""Remove (.+)""") to { m -> "حذف «${m.groupValues[1]}»" },
        Regex("""(.+), selected test provider""") to { m -> "${m.groupValues[1]}، سرور تست انتخاب‌شده" },
        Regex("""(.+), test provider""") to { m -> "${m.groupValues[1]}، سرور تست" },
        Regex("""(.+), selected test size""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، اندازهٔ تست انتخاب‌شده" },
        Regex("""(.+), test size""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، اندازهٔ تست" },
        Regex(
            """This size uses up to (\d+) MB download and (\d+) MB upload, (\d+) MB in total\. It runs only when you tap Start\.""",
        ) to { m ->
            "این اندازه حداکثر ${m.groupValues[1]} MB دانلود و " +
                "${m.groupValues[2]} MB آپلود مصرف می‌کند، در مجموع " +
                "${m.groupValues[3]} MB. فقط با زدن شروع اجرا می‌شود."
        },
        Regex("""(.+), expanded""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، باز شده" },
        Regex("""(.+), collapsed""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، بسته شده" },
        Regex("""(.+), selected""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، انتخاب‌شده" },
        Regex("""(.+), not selected""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، انتخاب‌نشده" },
        Regex("""Download (.+), upload (.+)\.""") to { m ->
            "دانلود ${m.groupValues[1]}، آپلود ${m.groupValues[2]}."
        },
        Regex("""Done\. Download (.+), upload (.+)\.""") to { m ->
            "تمام شد. دانلود ${m.groupValues[1]}، آپلود ${m.groupValues[2]}."
        },
        Regex("""Download (.+)\.""") to { m -> "دانلود ${m.groupValues[1]}." },
        Regex("""Upload (.+)\.""") to { m -> "آپلود ${m.groupValues[1]}." },
        Regex("""Speed gauge\. (.+)""") to { m -> "نشانگر سرعت. ${translate(m.groupValues[1], PERSIAN)}" },
        Regex("""Traffic graph, last 60 seconds\. (.+)""") to { m ->
            "نمودار ترافیک، ۶۰ ثانیهٔ گذشته. ${translate(m.groupValues[1], PERSIAN)}"
        },
        // Engine narration and status lines with values inside.
        Regex("""Downloading routing data: (.+)""") to { m -> "در حال دانلود داده‌های مسیریابی: ${m.groupValues[1]}" },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2})""") to { m ->
            "خروجی در ${countryNameIn(m.groupValues[1], PERSIAN)} است، نه ${countryNameIn(m.groupValues[2], PERSIAN)}"
        },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2}), checking next""") to { m ->
            "خروجی در ${countryNameIn(m.groupValues[1], PERSIAN)} است، نه ${countryNameIn(m.groupValues[2], PERSIAN)}؛ بعدی بررسی می‌شود"
        },
        Regex("""Config named ([A-Z]{2}), exit is in ([A-Z]{2})""") to { m ->
            "اسم کانفیگ ${countryNameIn(m.groupValues[1], PERSIAN)} است، ولی خروجی در ${countryNameIn(m.groupValues[2], PERSIAN)} است"
        },
        // Subscription add/update results.
        Regex("""Already added: (.+) \((\d+) configs\)""") to { m ->
            "«${m.groupValues[1]}» از قبل هست (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Already added: (.+)""") to { m -> "«${m.groupValues[1]}» از قبل هست" },
        Regex("""Config added: (.+)""") to { m -> "کانفیگ اضافه شد: ${m.groupValues[1]}" },
        Regex("""List added: (\d+) configs""") to { m -> "فهرست اضافه شد: ${faNum(m.groupValues[1])} کانفیگ" },
        Regex("""Subscription added: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» اضافه شد (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Subscription updated: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» به‌روز شد (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Update failed, cache kept: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» به‌روز نشد، نسخه ذخیره‌شده ماند (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Could not fetch subscription: (.+)""") to { m -> "اشتراک گرفته نشد: ${m.groupValues[1]}" },
        Regex("""One link failed: (.+)""") to { m -> "یک لینک نشد: ${m.groupValues[1]}" },
        Regex("""Only the first (\d+) links were added""") to { m ->
            "فقط ${faNum(m.groupValues[1])} لینک اول اضافه شد"
        },
    )

    // Chinese dynamic sentences: counts take 个, no plural
    // machinery, values ride through in Latin digits.


    // ---------------------------------------------------------- fixed string table
    // Keyed by the English source literal the programmatic UI
    // displays. Unmapped text is user data (remarks, names,
    // labels) and shows as-is. New UI text lands in every
    // table in the same change, written naturally in each
    // language, or the completeness test fails the build.
    private val FA: Map<String, String> = mapOf(
        // Main screen
        "FREE INTERNET" to "اینترنت آزاد",
        "Connect" to "اتصال",
        "Disconnect" to "قطع اتصال",
        "Let's go?" to "بریم؟",
        "On our way" to "راه افتادیم",
        "Let's head back" to "برگردیم",
        "Connecting" to "در حال اتصال",
        "Connecting. Tap to disconnect." to "در حال اتصال. برای قطع کردن بزنید.",
        "Connected" to "متصل شد",
        "Connected · country unknown" to "متصل · کشور نامشخص",
        "Not connected" to "متصل نیست",
        "Failed" to "نشد",
        "Failed." to "نشد.",
        "Ready" to "آماده",
        "Ready." to "آماده.",
        "Off" to "خاموش",
        "Next exit" to "خروجی بعدی",
        "Next exit. Switch to another checked exit." to "خروجی بعدی. رفتن به یک خروجی بررسی‌شدهٔ دیگر.",
        "EXIT COUNTRY" to "کشور خروجی",
        "Exit country" to "کشور خروجی",
        "Exit country. Tap to choose." to "کشور خروجی. برای انتخاب بزنید.",
        "Settings" to "تنظیمات",
        "About" to "درباره",
        "Share proxy" to "اشتراک‌گذاری پروکسی",
        "Status. Tap for this session's steps." to "وضعیت. برای دیدن مراحل این اتصال بزنید.",
        "Connection status. Tap for full IP information." to "وضعیت اتصال. برای اطلاعات کامل IP بزنید.",
        "Notifications are off, so the persistent notification cannot show. Tap to allow." to
            "اعلان‌ها خاموش‌اند و اعلان ثابت نشان داده نمی‌شود. برای اجازه دادن بزنید.",
        "Notifications are off. Tap to allow the persistent notification." to
            "اعلان‌ها خاموش‌اند. برای اجازهٔ اعلان ثابت بزنید.",
        "SPEED" to "سرعت",
        "TOTAL" to "مجموع",
        "Speed" to "سرعت",
        "Total" to "مجموع",
        "Traffic. Tap for speed test." to "ترافیک. برای تست سرعت بزنید.",
        "Traffic graph, last 60 seconds" to "نمودار ترافیک، ۶۰ ثانیهٔ گذشته",
        "Pin this exit" to "سنجاق کردن این خروجی",
        "Pinned exit. Tap to unpin." to "خروجی سنجاق شده. برای برداشتن سنجاق بزنید.",
        "Save this exit" to "ذخیرهٔ این خروجی",
        "Saved exit. Tap to unsave." to "خروجی ذخیره شده. برای حذف از ذخیره‌ها بزنید.",
        "Current exit" to "خروجی فعلی",
        "Close" to "بستن",
        "Close sheet" to "بستن منو",
        "Clear" to "پاک",
        "Add" to "افزودن",
        "Remove?" to "حذف شود؟",
        "Undo" to "برگردان",
        "Later" to "بعداً",
        "First connection" to "اتصال اول",
        "The first tries can take longer. Berim tests every way to find a way out, then downloads the config list and routing rules through the tunnel. One or two slow or failed first tries are normal." to
            "تلاش‌های اول ممکن است بیشتر طول بکشند. Berim همهٔ راه‌ها را امتحان می‌کند تا راه خروج را پیدا کند؛ بعد فهرست کانفیگ‌ها و قوانین مسیریابی را از داخل تونل دانلود می‌کند. یک یا دو تلاش اول کند یا ناموفق، طبیعی است.",
        "Got it" to "فهمیدم",
        "Please wait a few seconds" to "لطفاً چند ثانیه صبر کنید",
        "Announcement" to "اطلاعیه",
        "Open link" to "باز کردن پیوند",
        "Download" to "دانلود",
        "Upload" to "آپلود",
        "↓ Download" to "↓ دانلود",
        "↑ Upload" to "↑ آپلود",
        "Checking..." to "در حال بررسی…",
        "Updating..." to "در حال به‌روزرسانی…",
        ", selected" to "، انتخاب‌شده",
        ", not selected" to "، انتخاب‌نشده",
        "Sharing is off.\nTurn on Share on local network in Settings, then reconnect." to
            "اشتراک‌گذاری خاموش است.\n«اشتراک‌گذاری در شبکهٔ محلی» را در تنظیمات روشن کنید و دوباره وصل شوید.",
        "No local network found.\nJoin Wi-Fi or start your hotspot." to
            "شبکهٔ محلی پیدا نشد.\nبه Wi-Fi وصل شوید یا هات‌اسپات را روشن کنید.",
        "1. Join this phone's hotspot.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to
            "۱. به هات‌اسپات این گوشی وصل شوید.\n۲. کد QR را با یک برنامهٔ پروکسی اسکن کنید.\n۳. در همان برنامه وصل شوید.",
        "1. Join the same Wi-Fi as this phone.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to
            "۱. به همان Wi-Fi این گوشی وصل شوید.\n۲. کد QR را با یک برنامهٔ پروکسی اسکن کنید.\n۳. در همان برنامه وصل شوید.",
        ", expanded" to "، باز شده",
        ", collapsed" to "، بسته شده",
        "Disable battery optimization" to "بهینه‌سازی باتری را خاموش کنید",
        "Android can pause Berim with the screen off, and the local network proxy stops. Set battery use to unrestricted (no restrictions)." to
            "اندروید می‌تواند وقتی صفحه خاموش است Berim را متوقف کند و پروکسی شبکهٔ محلی هم از کار می‌افتد. مصرف باتری را روی بدون محدودیت بگذارید.",
        "Language" to "زبان",
        "Language of the app. Applies when you save." to "زبان برنامه. با ذخیره کردن اعمال می‌شود.",
        " theme" to "، حالت ظاهر",
        "English" to "English",
        "Persian" to "پارسی",

        // Country, saved exits, subscriptions
        "WARP only" to "فقط WARP",
        "No exit config. Straight through WARP." to
            "بدون کانفیگ خروجی. مستقیم از WARP.",
        "Traffic leaves through WARP alone, with no chained exit config. WARP replaces your IP with a Cloudflare IP that represents your approximate location, so the exit country cannot be chosen. Your preferred protocol is tried first, and the others follow if it cannot carry the traffic." to
            "ترافیک فقط از WARP بیرون می‌رود و هیچ کانفیگ خروجی‌ای به آن زنجیر نمی‌شود. WARP آی‌پی شما را با یک آی‌پی Cloudflare جایگزین می‌کند که موقعیت تقریبی شما را نشان می‌دهد، بنابراین کشور خروجی قابل انتخاب نیست. پروتکل ترجیحی شما اول امتحان می‌شود و اگر نتواند ترافیک را ببرد، بقیه به ترتیب دنبالش می‌آیند.",
        "Preferred protocol" to "پروتکل ترجیحی",
        "MASQUE h2" to "MASQUE h2",
        "MASQUE h3" to "MASQUE h3",
        "WireGuard" to "WireGuard",
        "Show WARP only options" to "نمایش گزینه‌های فقط WARP",
        "Hide WARP only options" to "پنهان کردن گزینه‌های فقط WARP",
        "🌐 Automatic" to "🌐 خودکار",
        "Automatic" to "خودکار",
        "Automatic · checked first" to "خودکار · اول بررسی می‌شود",
        "Any country. Random order, first that answers serves." to
            "هر کشوری. ترتیب تصادفی است و اولین کانفیگی که جواب بدهد وصل می‌شود.",
        "Exits are tried in random order. The first that answers serves." to
            "خروجی‌ها به ترتیب تصادفی امتحان می‌شوند و اولین خروجی‌ای که جواب بدهد وصل می‌شود.",
        "⭐ Saved exits" to "⭐ خروجی‌های ذخیره‌شده",
        "Saved exits" to "خروجی‌های ذخیره‌شده",
        "Starred exits only, checked first" to "فقط خروجی‌های ستاره‌دار، اول بررسی می‌شوند",
        "Show saved exits" to "نمایش خروجی‌های ذخیره‌شده",
        "Hide saved exits" to "پنهان کردن خروجی‌های ذخیره‌شده",
        "No saved exits yet. Tap the star on a connected exit to save it." to
            "هنوز خروجی ذخیره‌شده‌ای ندارید. وقتی وصل شدید، ستارهٔ خروجی را بزنید تا ذخیره شود.",
        "Use this saved exit" to "استفاده از این خروجی ذخیره‌شده",
        "Remove from saved exits" to "حذف از خروجی‌های ذخیره‌شده",
        "Removed saved exit. Undo" to "خروجی ذخیره‌شده حذف شد. برگردان",
        "Undo removing saved exit" to "برگرداندن خروجی حذف‌شده",
        "📚 Subscriptions" to "📚 اشتراک‌ها",
        "Subscriptions" to "اشتراک‌ها",
        "Your links and single configs, checked first" to "لینک‌ها و کانفیگ‌های خودتان، اول بررسی می‌شوند",
        "Show subscriptions" to "نمایش اشتراک‌ها",
        "Hide subscriptions" to "پنهان کردن اشتراک‌ها",
        "Nothing here yet. Tap + to add a subscription link, a list of configs, or a single config." to
            "هنوز چیزی اینجا نیست. + را بزنید و لینک اشتراک، فهرستی از کانفیگ‌ها یا یک کانفیگ اضافه کنید.",
        "Use this subscription" to "استفاده از این اشتراک",
        "Update subscription" to "به‌روزرسانی اشتراک",
        "Auto update every 12 hours" to "به‌روزرسانی خودکار هر ۱۲ ساعت",
        "Refresh" to "به‌روزرسانی",
        "Auto update" to "به‌روزرسانی خودکار",
        "Remove" to "حذف",
        "On" to "روشن",
        ", on" to "، روشن",
        ", off" to "، خاموش",
        "Auto update could not be saved" to "تنظیم به‌روزرسانی خودکار ذخیره نشد",
        "Update failed, cache kept" to "به‌روزرسانی نشد، نسخه ذخیره‌شده ماند",
        "That subscription has no link to update" to "این اشتراک لینکی برای به‌روزرسانی ندارد",
        "Use this config" to "استفاده از این کانفیگ",
        "Show configs" to "نمایش کانفیگ‌ها",
        "Hide configs" to "پنهان کردن کانفیگ‌ها",
        "Use whole subscription" to "استفاده از همهٔ این اشتراک",
        "Use only this config" to "استفاده فقط از همین کانفیگ",
        "Link kept. Auto update every 12 hours when on. Tap a config to use only that config." to
            "لینک نگه داشته شده است. اگر به‌روزرسانی خودکار روشن باشد، هر ۱۲ ساعت به‌روز می‌شود. روی یک کانفیگ بزنید تا فقط همان استفاده شود.",
        "Pasted list. No link to update. Tap a config to use only that config." to
            "فهرست چسبانده‌شده است و لینکی برای به‌روزرسانی ندارد. روی یک کانفیگ بزنید تا فقط همان استفاده شود.",
        "No configs in this subscription." to "در این اشتراک کانفیگی نیست.",
        "Show more configs" to "کانفیگ‌های بیشتر",
        "Removed subscription" to "اشتراک حذف شد",
        "Removed config" to "کانفیگ حذف شد",
        "Add subscription" to "افزودن اشتراک",
        "Add subscription or config" to "افزودن اشتراک یا کانفیگ",
        "Subscription link or config link" to "لینک اشتراک یا لینک کانفیگ",
        "Paste or scan a subscription link, a list of configs, or a single config." to
            "لینک اشتراک، فهرستی از کانفیگ‌ها یا یک کانفیگ را بچسبانید یا اسکن کنید.",
        "Paste" to "چسباندن",
        "Scan" to "اسکن",
        "Paste or scan a link first." to "اول یک لینک بچسبانید یا اسکن کنید.",
        "Clipboard is empty." to "کلیپ‌بورد خالی است.",
        "That link could not be added." to "این لینک اضافه نشد.",
        "Show more countries" to "نمایش کشورهای بیشتر",
        "Country" to "کشور",
        "Pasted list" to "فهرست چسبانده‌شده",
        "Subscription" to "اشتراک",
        "Config" to "کانفیگ",
        "Nothing was added" to "چیزی اضافه نشد",
        "Paste a config or subscription link first" to "اول لینک کانفیگ یا اشتراک را بچسبانید",
        "That config link is not readable" to "این لینک کانفیگ خوانا نیست",
        "That link returned no supported configs" to "از این لینک کانفیگ پشتیبانی‌شده‌ای درنیامد",
        "That paste is too large" to "این متن چسبانده‌شده خیلی بزرگ است",
        "Too many configs stored, remove a subscription first" to
            "کانفیگ ذخیره‌شده زیاد شده است؛ اول یک اشتراک را حذف کنید",
        "Too many subscriptions and configs stored" to "اشتراک و کانفیگ ذخیره‌شده زیاد شده است",
        "Config could not be saved, storage write failed" to "کانفیگ ذخیره نشد؛ نوشتن در حافظه نشد",
        "List could not be saved, storage write failed" to "فهرست ذخیره نشد؛ نوشتن در حافظه نشد",
        "Subscription could not be saved, storage write failed" to "اشتراک ذخیره نشد؛ نوشتن در حافظه نشد",
        "Subscription removed while updating" to "اشتراک وسط به‌روزرسانی حذف شد",
        "No supported config found. Paste a vless, vmess, trojan, ss or hy2 link, " to
            "کانفیگ پشتیبانی‌شده‌ای پیدا نشد. لینک vless یا vmess یا trojan یا ss یا hy2 بچسبانید، ",

        // Settings
        "Discard changes and close" to "صرف‌نظر از تغییرات و بستن",
        "Save settings" to "ذخیرهٔ تنظیمات",
        "Back to settings" to "برگشت به تنظیمات",
        "Connection mode" to "حالت اتصال",
        "VPN covers the whole phone. Proxy only serves the SOCKS proxy, no VPN. Both can share the SOCKS proxy on your local network while connected, set below. Applies on the next connection." to
            "VPN همهٔ گوشی را پوشش می‌دهد. در حالت «فقط پروکسی» فقط پروکسی SOCKS کار می‌کند و VPNی در کار نیست. در هر دو حالت، وقتی وصل هستید می‌توانید پروکسی SOCKS را در شبکهٔ محلی به اشتراک بگذارید؛ تنظیمش پایین‌تر است. از اتصال بعدی اعمال می‌شود.",
        "VPN" to "VPN",
        "Proxy only" to "فقط پروکسی",
        "Kill switch" to "قطع‌کنندهٔ اضطراری",
        "Blocks other apps' traffic while Berim searches or has failed, until you retry or disconnect. Apps split tunneling leaves out stay direct. Bypass LAN is off while this is on. Captive portal sign-in is blocked too. VPN mode only." to
            "وقتی Berim در حال جستجوست یا وصل نشده، ترافیک بقیهٔ برنامه‌ها را نگه می‌دارد تا دوباره تلاش کنید یا قطع کنید. برنامه‌هایی که «پروکسی به تفکیک برنامه» بیرون می‌گذارد مستقیم می‌مانند. وقتی این روشن است، «شبکهٔ محلی مستقیم» خاموش می‌شود. ورود به صفحهٔ ورود شبکه هم بسته می‌شود. فقط در حالت VPN.",
        "Always-on VPN" to "VPN همیشه روشن",
        "Android keeps Berim connected and restarts it after reboot. Turn on Always-on VPN and Block connections without VPN for Berim in Android VPN settings." to
            "اندروید Berim را وصل نگه می‌دارد و بعد از راه‌اندازی دوباره هم وصلش می‌کند. در تنظیمات VPN اندروید، «VPN همیشه روشن» و «مسدود کردن اتصال‌ها بدون VPN» را برای Berim روشن کنید.",
        "Android keeps Berim connected and will restart it. Turn off Always-on VPN for Berim in Android VPN settings to disconnect." to
            "اندروید Berim را وصل نگه می‌دارد و دوباره وصلش می‌کند. برای قطع کردن، در تنظیمات VPN اندروید «VPN همیشه روشن» را برای Berim خاموش کنید.",
        "VPN settings" to "تنظیمات VPN",
        "Traffic blocked" to "ترافیک نگه داشته شده",
        "Retry" to "تلاش دوباره",
        "Appearance" to "پوسته",
        "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline. Under them, pick a color theme: the current look stays the default, seven accents and Material You recolor every element." to
            "حالت تیره همان سرمه‌ای عمیق Obsidian است و حالت روشن، Daylight مرواریدی. «مشکی مطلق» حالت تیره را مشکی واقعی می‌کند و دور کارت‌ها خط باریکی می‌کشد. پایین آن‌ها تم رنگی را انتخاب کنید: ظاهر فعلی پیش‌فرض می‌ماند و هفت رنگ و Material You همهٔ بخش‌ها را رنگ می‌کنند.",
        "System" to "سیستمی",
        "Light" to "روشن",
        "Dark" to "تیره",
        "Pure black" to "مشکی مطلق",
        "Color theme" to "تم رنگی",
        " color theme" to "، تم رنگی",
        "Default" to "پیش‌فرض",
        "Ocean teal" to "فیروزه‌ای اقیانوسی",
        "Violet nebula" to "بنفش سحابی",
        "Sunset copper" to "مسی غروب",
        "Forest emerald" to "زمردی جنگل",
        "Rose quartz" to "صورتی کوارتز",
        "Arctic blue" to "آبی قطبی",
        "Amber gold" to "طلایی کهربایی",
        "Local network proxy" to "پروکسی شبکهٔ محلی",
        "Other devices on this network, or on your hotspot, can use Berim as their SOCKS proxy while connected. Tap the share button at the top for the QR. Applies on the next connection." to
            "دستگاه‌های دیگر این شبکه، یا آن‌هایی که به هات‌اسپات شما وصل‌اند، وقتی وصل هستید می‌توانند از Berim به‌عنوان پروکسی SOCKS استفاده کنند. برای QR دکمهٔ اشتراک‌گذاری بالای صفحه را بزنید. از اتصال بعدی اعمال می‌شود.",
        "Share on local network" to "اشتراک‌گذاری در شبکهٔ محلی",
        "Require username and password" to "نام کاربری و رمز دلخواه",
        "Username" to "نام کاربری",
        "Password" to "رمز عبور",
        "Port" to "پورت",
        "Routing" to "مسیریابی",
        "Bypass LAN" to "شبکهٔ محلی مستقیم",
        "Local network goes direct. Applies on the next connection." to
            "شبکهٔ محلی مستقیم می‌رود. از اتصال بعدی اعمال می‌شود.",
        "ROUTING DATA" to "داده‌های مسیریابی",
        "Update routing data" to "به‌روزرسانی داده‌های مسیریابی",
        "Save settings first, then update routing data." to
            "اول تنظیمات را ذخیره کنید، بعد داده‌های مسیریابی را به‌روز کنید.",
        "Iran (FDeghy)" to "ایران (FDeghy)",
        "Global (Loyalsoldier)" to "جهانی (Loyalsoldier)",
        "Russia (runetfreedom)" to "روسیه (runetfreedom)",
        "Manual bypass" to "دور زدن دستی",
        "One per line: an IP, a CIDR range, a domain or an SNI name. Prefixes:" to "هر خط یکی: IP، بازهٔ CIDR، دامنه یا نام SNI. پیشوندها:",
        "A pasted URL or host:port is read as its host, and *.example.com covers subdomains. For an international domain, use its punycode form (xn--...). Blank lines, # comments and duplicates are fine." to
            "اگر URL یا host:port بچسبانید، فقط هاستش خوانده می‌شود و *.example.com زیردامنه‌ها را هم می‌گیرد. برای دامنهٔ بین‌المللی، شکل punycode آن را بنویسید (xn--...). خط خالی، کامنت با # و تکراری‌ها اشکالی ندارند.",
        "These go direct, outside the tunnel, including any private or reserved address you add. Applies on the next connection or exit switch. Guests on your local network never use this list, and apps split tunneling leaves out already go direct. The kill switch still blocks traffic while Berim searches or has failed." to
            "این‌ها مستقیم و بیرون از تونل می‌روند، حتی نشانی خصوصی یا رزروشده‌ای که خودتان اضافه کنید. از اتصال بعدی یا تعویض بعدی خروجی اعمال می‌شود. مهمان‌های شبکهٔ محلی هیچ‌وقت از این فهرست استفاده نمی‌کنند و برنامه‌هایی که «پروکسی به تفکیک برنامه» بیرون می‌گذارد از قبل مستقیم‌اند. وقتی Berim در حال جستجوست یا وصل نشده، قطع‌کنندهٔ اضطراری باز هم ترافیک را نگه می‌دارد.",
        "No manual bypass entries" to "موردی برای دور زدن دستی نیست",
        "Fix the invalid manual bypass lines first." to "اول خط‌های نامعتبر دور زدن دستی را درست کنید.",
        "Your entries stay on this phone and are not written to the shared log." to
            "موردهایی که نوشته‌اید روی همین گوشی می‌مانند و در گزارش اشتراکی نوشته نمی‌شوند.",
        "Location" to "موقعیت",
        "Open Developer options" to "باز کردن گزینه‌های توسعه‌دهنده",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location while you are connected." to "VPN جایی را که اتصال شما از آن دیده می‌شود عوض می‌کند. جعل GPS هم می‌تواند وقتی وصل هستید موقعیت GPS گوشی را جابه‌جا کند.",
        "While connected, Berim can report a GPS location in your exit country, or a point you pick. It works only while connected: disconnecting restores your real location. Berim never reads your real GPS position." to "وقتی وصل هستید، Berim می‌تواند موقعیت GPS را در کشور خروجی شما یا نقطه‌ای که خودتان انتخاب می‌کنید نشان دهد. فقط هنگام اتصال کار می‌کند: با قطع اتصال، موقعیت واقعی شما برمی‌گردد. Berim هیچ‌وقت موقعیت واقعی GPS شما را نمی‌خواند.",
        "GPS spoofing" to "جعل GPS",
        "Spoofed location" to "موقعیت جعلی",
        "Follow exit country" to "پیروی از کشور خروجی",
        "Picked point" to "نقطهٔ انتخابی",
        "Latitude -90 to 90, longitude -180 to 180. A country preset fills the capital city point." to "عرض جغرافیایی از ‎-90‎ تا ‎90‎ و طول جغرافیایی از ‎-180‎ تا ‎180‎. پیش‌تنظیم کشور، نقطهٔ پایتخت را پر می‌کند.",
        "Latitude" to "عرض جغرافیایی",
        "Longitude" to "طول جغرافیایی",
        "Latitude must be a number from -90 to 90." to "عرض جغرافیایی باید عددی بین ‎-90‎ تا ‎90‎ باشد.",
        "Longitude must be a number from -180 to 180." to "طول جغرافیایی باید عددی بین ‎-180‎ تا ‎180‎ باشد.",
        "Choose a country preset" to "انتخاب پیش‌تنظیم کشور",
        "Use current exit country" to "استفاده از کشور خروجی فعلی",
        "Search countries" to "جستجوی کشورها",
        "A preset fills the capital city point of that country. You can edit the numbers after picking." to "پیش‌تنظیم، نقطهٔ پایتخت آن کشور را پر می‌کند. بعد از انتخاب می‌توانید عددها را ویرایش کنید.",
        "Now: GPS spoofing is off." to "اکنون: جعل GPS خاموش است.",
        "Now: spoofing to your picked point." to "اکنون: موقعیت نقطهٔ انتخابی شما جعل می‌شود.",
        "Now: spoofing follows the exit country:" to "اکنون: جعل از کشور خروجی پیروی می‌کند:",
        "Now: on, but Berim is not the mock location app. Pick Berim in Developer options." to "اکنون: روشن است، ولی Berim برنامهٔ موقعیت ساختگی نیست. در گزینه‌های توسعه‌دهنده Berim را انتخاب کنید.",
        "Now: on, waiting for a connection." to "اکنون: روشن است و منتظر اتصال است.",
        "Now: on, but the picked point is not valid." to "اکنون: روشن است، ولی نقطهٔ انتخابی معتبر نیست.",
        "Now: on, waiting for the exit country to be proven." to "اکنون: روشن است و منتظر اثبات کشور خروجی است.",
        "Now: on, but no point is known for the proven exit country." to "اکنون: روشن است، ولی برای کشور خروجی اثبات‌شده نقطه‌ای شناخته‌شده نیست.",
        "Now: the mock location role was taken away. Pick Berim again in Developer options." to "اکنون: نقش موقعیت ساختگی گرفته شده است. در گزینه‌های توسعه‌دهنده دوباره Berim را انتخاب کنید.",
        "Now: GPS spoofing failed on this phone. Your real location stands." to "اکنون: جعل GPS روی این گوشی انجام نشد. موقعیت واقعی شما سر جایش است.",
        "Now: on, applying." to "اکنون: روشن است و در حال اعمال است.",
        "Unsaved change: the tick applies it at once while connected. Closing without saving keeps the state above." to "تغییر ذخیره‌نشده: تیک آن را هنگام اتصال همان لحظه اعمال می‌کند. بستن بدون ذخیره، وضعیت بالا را نگه می‌دارد.",
        "Setup" to "راه‌اندازی",
        "Android needs Developer options on and Berim picked as the mock location app there. On Xiaomi: Settings, Additional settings, Developer options. The picker can sit under Debugging or near the bottom, under Location." to "اندروید به روشن بودن گزینه‌های توسعه‌دهنده و انتخاب Berim به‌عنوان برنامهٔ موقعیت ساختگی در همان‌جا نیاز دارد. در شیائومی: تنظیمات، تنظیمات بیشتر، گزینه‌های توسعه‌دهنده. انتخابگر ممکن است زیر «اشکال‌زدایی» یا نزدیک پایین صفحه، زیر «موقعیت» باشد.",
        "Berim is the mock location app. Setup is done." to "Berim برنامهٔ موقعیت ساختگی است. راه‌اندازی تمام شد.",
        "Developer options are on. Pick Berim as the mock location app." to "گزینه‌های توسعه‌دهنده روشن است. Berim را به‌عنوان برنامهٔ موقعیت ساختگی انتخاب کنید.",
        "Developer options are off. Open About phone and tap Build number 7 times." to "گزینه‌های توسعه‌دهنده خاموش است. «دربارهٔ گوشی» را باز کنید و ۷ بار روی شمارهٔ ساخت بزنید.",
        "Open About phone" to "باز کردن دربارهٔ گوشی",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. That cannot be bypassed. Wi-Fi and mobile scanning can still place this phone: turn scanning off in system Location settings for the closest match. Some apps cache the last position." to "محدودیت‌ها: هر موقعیت جعلی به‌عنوان ساختگی علامت می‌خورد و بعضی برنامه‌ها موقعیت ساختگی را قبول نمی‌کنند. این را نمی‌شود دور زد. اسکن Wi-Fi و شبکهٔ همراه هنوز می‌تواند جای گوشی را نشان دهد: برای نزدیک‌ترین نتیجه، اسکن را در تنظیمات موقعیت سیستم خاموش کنید. بعضی برنامه‌ها آخرین موقعیت را نگه می‌دارند.",
        "GPS spoofing saved, applies while connected" to "جعل GPS ذخیره شد و هنگام اتصال اعمال می‌شود",
        "GPS spoofing turned off, real location restored" to "جعل GPS خاموش شد و موقعیت واقعی برگشت",
        "While connected, Berim can report a GPS location in your exit country. It works only while connected: disconnecting restores your real location. Berim never reads your real GPS position." to "هنگام اتصال، Berim می‌تواند موقعیت GPS را در کشور خروجی شما نشان دهد. فقط هنگام اتصال کار می‌کند: با قطع اتصال، موقعیت واقعی شما برمی‌گردد. Berim هرگز موقعیت واقعی GPS شما را نمی‌خواند.",
        "Now: location is off in system settings." to "اکنون: موقعیت در تنظیمات سیستم خاموش است.",
        "Now: GPS spoofing stands down in proxy or split tunneling mode." to "اکنون: جعل GPS در حالت پروکسی یا تونل‌بندی جداگانه کنار می‌ایستد.",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. Wi-Fi and mobile scanning and fused location can still place this phone. Force-stopping Berim can leave the mock standing until the next open restores it; in an emergency, turn location off in system settings." to "محدودیت‌ها: هر موقعیت جعلی به‌عنوان ساختگی علامت می‌خورد و بعضی برنامه‌ها موقعیت ساختگی را نمی‌پذیرند. اسکن Wi-Fi و شبکهٔ موبایل و موقعیت ترکیبی هنوز می‌توانند جای گوشی را نشان دهند. توقف اجباری Berim ممکن است موقعیت ساختگی را تا باز کردن بعدی نگه دارد؛ در وضعیت اضطراری، موقعیت را در تنظیمات سیستم خاموش کنید.",
        "No connections match this filter" to "هیچ اتصالی با این فیلتر نمی‌خواند",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location to your exit country while you are connected. Android needs Berim picked as the mock location app in Developer options." to "VPN جایی را که اتصال شما از آن دیده می‌شود عوض می‌کند. جعل GPS هم می‌تواند وقتی وصل هستید موقعیت GPS گوشی را به کشور خروجی شما ببرد. اندروید نیاز دارد Berim در گزینه‌های توسعه‌دهنده به‌عنوان برنامهٔ موقعیت ساختگی انتخاب شود.",
        "Open mock location app selection" to "باز کردن انتخاب برنامهٔ موقعیت ساختگی",
        "Developer options are not available on this phone." to
            "گزینه‌های توسعه‌دهنده روی این گوشی در دسترس نیست.",
        "Split tunneling" to "پروکسی به تفکیک برنامه",
        "Bypass mode" to "حالت دور زدن",
        "Only selected apps use Berim. Others use your network directly." to
            "فقط برنامه‌های انتخاب‌شده از Berim استفاده می‌کنند و بقیه مستقیم با شبکهٔ خودتان می‌روند.",
        "Selected apps skip Berim and use your network directly." to
            "برنامه‌های انتخاب‌شده از Berim رد نمی‌شوند و مستقیم با شبکهٔ خودتان می‌روند.",
        "Apps" to "برنامه‌ها",
        "No apps selected" to "برنامه‌ای انتخاب نشده",
        "Search apps" to "جستجوی برنامه‌ها",
        "Loading apps" to "در حال آوردن برنامه‌ها",
        "No apps match" to "برنامه‌ای پیدا نشد",
        "Show more apps" to "نمایش برنامه‌های بیشتر",
        "Share log" to "اشتراک‌گذاری گزارش",
        "Share log. Addresses and destinations redacted." to
            "اشتراک‌گذاری گزارش. نشانی‌ها و مقصدها پنهان شده‌اند.",
        "IPs, destinations and network name are redacted. It still holds config names, countries, timing and error text." to
            "IPها، مقصدها و اسم شبکه پنهان شده‌اند. اسم کانفیگ‌ها، کشورها، زمان‌بندی و متن خطاها هنوز در گزارش هست.",
        "Unsaved settings will be discarded. Tap Share log again to continue." to
            "تغییرات ذخیره‌نشده از بین می‌روند. برای ادامه دوباره «اشتراک‌گذاری گزارش» را بزنید.",

        // About and updates
        "ABOUT BERIM" to "دربارهٔ Berim",
        "PROJECT AND UPDATES" to "پروژه و به‌روزرسانی‌ها",
        "PROVENANCE" to "منشأ و اصالت",
        "Upstream" to "پروژهٔ اصلی",
        "Tools" to "ابزارها",
        "Network test, clean IP, DNS finder and exit check." to "تست شبکه، آی‌پی تمیز، دی‌ان‌اس‌یاب و بررسی خروجی.",
        "Berim source" to "سورس Berim",
        "Berim, AGPL-3.0-only, source on GitHub" to "Berim، مجوز AGPL-3.0-only، سورس در GitHub",
        "Copy" to "کپی",
        "Save log" to "ذخیرهٔ گزارش",
        "Saved to Downloads" to "در دانلودها ذخیره شد",
        "Could not save the file" to "فایل ذخیره نشد",
        "Copy all healthy" to "کپی همه سالم‌ها",
        "Save to file" to "ذخیره در فایل",
        "Use" to "استفاده",
        "DNS set inside the tunnel" to "دی‌ان‌اس داخل تونل تنظیم شد",
        "Reset DNS to default" to "ریست دی‌ان‌اس به حالت اولیه",
        "DNS reset to default" to "دی‌ان‌اس به حالت اولیه برگشت",
        "Ranks public DNS servers by real answers on this network. Choose one to use inside the Berim tunnel, or reset to the default." to "سرورهای دی‌ان‌اس عمومی را با پاسخ واقعی روی همین شبکه رتبه‌بندی می‌کند. یکی را برای استفاده داخل تونل بریم انتخاب کنید، یا به حالت اولیه برگردانید.",
        "Berim core" to "هسته بریم",
        "Connection time" to "زمان اتصال",
        "Android Coffee channel" to "کانال کافه اندروید",
        "t.me/androidcoffe — news of new changes" to "t.me/androidcoffe — اطلاع از تغییرات جدید",
        "More information" to "اطلاعات بیشتر",
        "Home-screen widget" to "ویجت صفحه هوم",
        "Enabled" to "فعال",
        "Disabled" to "غیرفعال",
        "Use this subscription" to "استفاده از این اشتراک",
        "Test configs" to "تست کانفیگ‌ها",
        "Ping and real data are tested. Only configs proven dead can be deleted; unsure ones stay. Connect first for the data test." to "پینگ و تبادل واقعی دیتا تست می‌شود. فقط کانفیگ‌هایی که مرده بودنشان ثابت شود قابل حذف‌اند؛ نامطمئن‌ها می‌مانند. برای تست دیتا اول وصل شوید.",
        "Edit config" to "ویرایش کانفیگ",
        "Edit" to "ویرایش",
        "Config name" to "نام کانفیگ",
        "Address (host:port)" to "آدرس (میزبان:پورت)",
        "Save" to "ذخیره",
        "Cancel" to "لغو",
        "Config saved" to "کانفیگ ذخیره شد",
        "That name or address is not valid" to "آن نام یا آدرس معتبر نیست",
        "Delete inactive" to "حذف غیرفعال‌ها",
        "Delete inactive?" to "غیرفعال‌ها حذف شوند؟",
        "Inactive configs deleted" to "کانفیگ‌های غیرفعال حذف شدند",
        "Could not delete" to "حذف نشد",
        "Testing…" to "در حال تست…",
        "Alive" to "سالم",
        "Inactive" to "غیرفعال",
        "Unsure" to "نامطمئن",
        "Ping" to "پینگ",
        "Ping failed" to "پینگ ناموفق",
        "Data" to "دیتا",
        "No data" to "بدون دیتا",
        "Could not save" to "ذخیره نشد",
        "Disconnect first, then try again" to "ابتدا اتصال را قطع کنید، سپس دوباره امتحان کنید",
        "Selected inside the tunnel" to "انتخاب‌شده داخل تونل",
        "A subscription link, one config, or several configs are recognised automatically." to "لینک اشتراک، یک کانفیگ، یا چند کانفیگ به‌صورت خودکار تشخیص داده می‌شود.",
        "Clipboard" to "کلیپ‌بورد",
        "Import the link or configs you copied" to "لینک یا کانفیگ‌هایی را که کپی کرده‌اید وارد کنید",
        "QR code" to "کد QR",
        "Scan a config or subscription QR code" to "کد QR کانفیگ یا اشتراک را اسکن کنید",
        "File" to "فایل",
        "Import configs from a text file" to "کانفیگ‌ها را از یک فایل متنی وارد کنید",
        "Adding…" to "در حال افزودن…",
        "AI services" to "هوش مصنوعی‌ها",
        "Checking which AI services work on this exit…" to "در حال بررسی اینکه کدام هوش مصنوعی‌ها روی این خروجی کار می‌کنند…",
        "Coloured works on this exit; grey is blocked or did not answer." to "رنگی روی این خروجی کار می‌کند؛ خاکستری بسته است یا جواب نداده است.",
        "Bypass domestic sites" to "دور زدن سایت‌های داخلی",
        "Iranian sites go direct, so banks keep working. Applies on the next connection." to "سایت‌های ایرانی مستقیم می‌روند تا بانک‌ها کار کنند. از اتصال بعدی اعمال می‌شود.",
        "Config backup" to "پشتیبان کانفیگ‌ها",
        "Save your subscriptions and configs to a file, or bring them back from one. The file holds your links; keep it private." to "اشتراک‌ها و کانفیگ‌ها را در یک فایل ذخیره کن یا از فایل برگردان. فایل لینک‌های تو را دارد؛ خصوصی نگهش دار.",
        "Save backup to Downloads" to "ذخیره پشتیبان در دانلودها",
        "Restore from a backup file" to "بازیابی از فایل پشتیبان",
        "Restoring merges into what you have; nothing is deleted." to "بازیابی با داشته‌هایت ادغام می‌شود؛ چیزی حذف نمی‌شود.",
        "Restoring backup..." to "در حال بازیابی پشتیبان…",
        "That backup file could not be read." to "آن فایل پشتیبان خوانده نشد.",
        "Backup restored" to "پشتیبان برگشت",
        "added" to "افزوده شد",
        "skipped" to "رد شد",
        "Internet outage check" to "بررسی قطعی اینترنت",
        "When the international internet is cut, see which layer still answers: DNS, direct connection, or HTTPS." to "وقتی اینترنت بین‌الملل قطع است ببین کدام لایه هنوز جواب می‌دهد: DNS، اتصال مستقیم یا HTTPS.",
        "Check the layers" to "بررسی لایه‌ها",
        "Checking..." to "در حال بررسی…",
        "answers" to "جواب می‌دهد",
        "Direct connection" to "اتصال مستقیم",
        "The international internet answers. Berim should connect normally." to "اینترنت بین‌الملل جواب می‌دهد؛ بریم باید عادی وصل شود.",
        "Only DNS answers. A DNS tunnel could work here, but it needs its own server and domain, which Berim does not have yet." to "فقط DNS جواب می‌دهد. تونل DNS اینجا می‌تواند کار کند، اما سرور و دامنهٔ خودش را می‌خواهد که بریم هنوز ندارد.",
        "DNS and direct connections answer, but HTTPS does not. Try connecting with Berim." to "DNS و اتصال مستقیم جواب می‌دهند ولی HTTPS نه؛ با بریم وصل شو.",
        "Nothing answers. This looks like a full cut; no app can pass until a layer returns." to "هیچ لایه‌ای جواب نمی‌دهد؛ قطعی کامل به نظر می‌رسد و تا برگشتن یک لایه هیچ برنامه‌ای رد نمی‌شود.",
        "Psiphon" to "سایفون",
        "Built-in Psiphon needs IDs issued by Psiphon to Berim. Until then, open the official Psiphon app from here." to "سایفون داخلی به شناسه‌هایی نیاز دارد که خود سایفون برای بریم صادر کند. تا آن وقت، برنامهٔ رسمی سایفون را از اینجا باز کن.",
        "Open Psiphon" to "باز کردن سایفون",
        "If Psiphon is not installed, the official download page opens." to "اگر سایفون نصب نباشد، صفحهٔ دانلود رسمی‌اش باز می‌شود.",
        "works on this exit" to "روی این خروجی کار می‌کند",
        "does not work on this exit" to "روی این خروجی کار نمی‌کند",
        "Copied" to "کپی شد",
        "Copy log" to "کپی لاگ",
        "Log copied" to "لاگ کپی شد",
        "Exit and leak check" to "بررسی خروجی و نشت",
        "Not connected. The exit IP and country appear here after connecting." to "وصل نیستید. آی‌پی و کشور خروجی بعد از اتصال اینجا می‌آید.",
        "Direct public IP" to "آی‌پی عمومی مستقیم",
        "Check direct IP" to "بررسی آی‌پی مستقیم",
        "Could not read the direct public IP." to "آی‌پی عمومی مستقیم خوانده نشد.",
        "Direct IP matches the tunnel exit. Traffic may be leaking beside the tunnel." to "آی‌پی مستقیم با خروجی تونل یکی است. ممکن است ترافیک از کنار تونل نشت کند.",
        "Direct IP differs from the tunnel exit. No leak on this check." to "آی‌پی مستقیم با خروجی تونل فرق دارد. در این بررسی نشتی دیده نشد.",
        "Connect first. Then compare the direct IP with the tunnel exit." to "اول وصل شوید؛ بعد آی‌پی مستقیم را با خروجی تونل مقایسه کنید.",
        "Network test" to "تست شبکه",
        "Run network test" to "اجرای تست شبکه",
        "Run this while disconnected: while the VPN is on, the measurements describe the tunnel, not your network." to "این تست را وقتی قطع هستید اجرا کنید: وقتی VPN روشن است، اندازه‌گیری‌ها مال تونل‌اند، نه شبکهٔ شما.",
        "System DNS" to "دی‌ان‌اس سیستم",
        "Public DNS over UDP" to "دی‌ان‌اس عمومی با UDP",
        "Forged-answer check" to "بررسی پاسخ جعلی",
        "TCP to HTTPS ports" to "اتصال TCP به پورت‌های HTTPS",
        "TLS handshake and certificate" to "دست‌دادن TLS و گواهی",
        "HTTPS end to end" to "HTTPS سرتاسری",
        "Passed" to "قبول",
        "Warning" to "هشدار",
        "Failed" to "ناموفق",
        "Recommendations" to "پیشنهادها",
        "Your network looks healthy. Connect normally; Automatic should find an exit." to "شبکه‌تان سالم به نظر می‌رسد. عادی وصل شوید؛ حالت خودکار باید خروجی پیدا کند.",
        "UDP looks blocked on this network. The WARP entry can ride its TCP (MASQUE HTTP/2) road; give the first connect more time." to "UDP روی این شبکه بسته به نظر می‌رسد. ورودی WARP می‌تواند از مسیر TCP (MASQUE HTTP/2) برود؛ به اتصال اول وقت بیشتری بدهید.",
        "Your network's own DNS is broken, but public DNS answers. Inside the connection, names are resolved through the chain, so this should not stop you." to "دی‌ان‌اس خود شبکه خراب است، ولی دی‌ان‌اس عمومی جواب می‌دهد. داخل اتصال، نام‌ها از زنجیره حل می‌شوند، پس این نباید جلوتان را بگیرد.",
        "DNS answers on this network look forged. Do not trust direct answers; Berim resolves names inside the connection." to "پاسخ‌های دی‌ان‌اس روی این شبکه جعلی به نظر می‌رسند. به پاسخ مستقیم اعتماد نکنید؛ Berim نام‌ها را داخل اتصال حل می‌کند.",
        "TCP connects but TLS is cut, a sign of SNI filtering. The WARP entry chain hides the exit handshake; try connecting, and try another network if it stalls." to "TCP وصل می‌شود ولی TLS قطع می‌شود؛ نشانهٔ فیلتر SNI است. زنجیرهٔ ورودی WARP دست‌دادن خروجی را پنهان می‌کند؛ وصل شوید و اگر گیر کرد شبکهٔ دیگری را امتحان کنید.",
        "Even plain TCP does not get through. This network looks heavily filtered; try another network or another time of day." to "حتی TCP ساده هم رد نمی‌شود. این شبکه به‌شدت فیلتر به نظر می‌رسد؛ شبکهٔ دیگری یا ساعت دیگری از روز را امتحان کنید.",
        "No working connection was found on this network. Check the network itself first." to "هیچ اتصال کارآمدی روی این شبکه پیدا نشد. اول خود شبکه را بررسی کنید.",
        "No IPv6 route here. That is normal on many networks and does not block Berim." to "اینجا مسیر IPv6 نیست. روی خیلی از شبکه‌ها عادی است و جلوی Berim را نمی‌گیرد.",
        "Clean IP (Cloudflare)" to "آی‌پی تمیز (کلودفلر)",
        "Finds fast Cloudflare edge addresses on this network. Copy one for a CDN-fronted config; the built-in configs are direct-to-server, so a clean IP cannot be applied to them inside the app." to "آدرس‌های سریع لبهٔ کلودفلر را روی همین شبکه پیدا می‌کند. برای کانفیگ پشت CDN کپی‌اش کنید؛ کانفیگ‌های داخلی مستقیم به سرور وصل می‌شوند، پس آی‌پی تمیز داخل برنامه روی آن‌ها اعمال نمی‌شود.",
        "Scan clean IPs" to "اسکن آی‌پی تمیز",
        "Scanning..." to "در حال اسکن...",
        "No clean IP answered on this network." to "هیچ آی‌پی تمیزی روی این شبکه جواب نداد.",
        "DNS finder" to "دی‌ان‌اس‌یاب",
        "Ranks public DNS servers by real answers on this network. Berim has no DNS choice by design: the exit resolves names. Copy an address for use elsewhere." to "سرورهای دی‌ان‌اس عمومی را با پاسخ واقعی روی همین شبکه رتبه‌بندی می‌کند. Berim عمداً انتخاب دی‌ان‌اس ندارد: نام‌ها را خروجی حل می‌کند. نشانی را برای استفادهٔ جای دیگر کپی کنید.",
        "Scan DNS servers" to "اسکن سرورهای دی‌ان‌اس",
        "No public DNS server answered correctly." to "هیچ سرور دی‌ان‌اس عمومی درستی جواب نداد.",
        "no answer" to "بی‌جواب",
        "wrong answer" to "پاسخ نادرست",
        "bad answer" to "پاسخ خراب",
        "network error" to "خطای شبکه",
        "WayOut, AGPL-3.0-only, source on GitHub" to "WayOut، مجوز AGPL-3.0-only، سورس در GitHub",
        "Signing identity" to "هویت امضا",
        "Official Berim signing key" to "کلید امضای رسمی Berim",
        "Different signing identity" to "هویت امضای متفاوت",
        "Build" to "بیلد",
        "Flag artwork" to "طرح پرچم‌ها",
        "yammadev/flag-icons, MIT license" to "yammadev/flag-icons، مجوز MIT",
        "Berim chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel." to
            "Berim کانفیگ‌های شما را از ورودی Aether WARP MASQUE زنجیر می‌کند تا ترافیک از داخل تونل به کانفیگ خروجی برسد، نه از کنار آن. یک کشور انتخاب کنید، یا خروجی ذخیره‌شده، یا اشتراک خودتان؛ یا بگذارید حالت خودکار انتخاب کند. اولین کانفیگی که جواب بدهد و خروجی‌اش ثابت شود وصل می‌شود، خروجی‌های یدک آماده می‌مانند و اگر خروجی‌ای گیر کند، بدون قطع شدن تونل عوض می‌شود.",
        "GitHub" to "GitHub",
        "Source code, issues and the project page" to "کد منبع، گزارش اشکال و صفحهٔ پروژه",
        "Releases" to "نسخه‌ها",
        "Download the latest APKs" to "دانلود آخرین APKها",
        "Telegram channel" to "کانال تلگرام",
        "Discuss the app, report issues, request features" to
            "گفتگو دربارهٔ برنامه، گزارش اشکال و درخواست قابلیت تازه",
        "Support Me" to "از من حمایت کنید",
        "Support" to "حمایت می‌کنم",
        "Not now" to "الان نه",
        "WayOut needs your love" to "WayOut به محبت شما نیاز دارد",
        "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation." to
            "WayOut رایگان و مستقل است و یک توسعه‌دهنده آن را می‌سازد. زنده نگه داشتنش وقت و تلاش زیادی می‌خواهد. اگر به کارتان آمده، لطفاً کمک مالی را در نظر بگیرید.",
        "Donation addresses are coming soon." to
            "نشانی‌های کمک مالی به‌زودی اینجا می‌آیند.",
        "Copy address" to "کپی نشانی",
        "Address copied" to "نشانی کپی شد",
        "Check the network before sending. Crypto sent on the wrong network can be lost for good." to
            "پیش از ارسال، شبکه را بررسی کنید. رمزارزی که روی شبکهٔ اشتباه فرستاده شود ممکن است برای همیشه از دست برود.",
        "Check for updates" to "بررسی به‌روزرسانی",
        "Check GitHub for a newer version" to "بررسی نسخهٔ تازه‌تر در GitHub",
        "Check now" to "همین حالا بررسی کن",
        "Automatic update check" to "بررسی خودکار به‌روزرسانی",
        "Check on launch for a newer version" to "هنگام باز شدن برنامه، نسخهٔ تازه‌تر بررسی شود",
        "Off. GitHub could not be reached." to "خاموش است. به GitHub نرسیدیم.",
        "Update checks talk only to GitHub. While connected they ride the tunnel, never beside it." to
            "بررسی به‌روزرسانی فقط با GitHub حرف می‌زند. وقتی وصل هستید از داخل تونل می‌رود، نه از کنار آن.",
        "Update available" to "به‌روزرسانی آمده است",
        "You have the latest version" to "آخرین نسخه را دارید",
        "Open release" to "باز کردن صفحهٔ نسخه",
        "Update check failed." to "بررسی به‌روزرسانی نشد.",
        "GitHub could not be reached." to "به GitHub نرسیدیم.",
        "Connect first, then check again." to "اول وصل شوید، بعد دوباره بررسی کنید.",
        "No tunnel running for the update" to "برای به‌روزرسانی تونلی در کار نیست",
        "Tunnel not ready, try again in a moment" to "تونل هنوز آماده نیست؛ کمی بعد دوباره امتحان کنید",

        // Share proxy panel
        "Sharing is off.\n" to "اشتراک‌گذاری خاموش است.\n",
        "Turn on Share on local network in Settings, then reconnect." to
            "«اشتراک‌گذاری در شبکهٔ محلی» را در تنظیمات روشن کنید و دوباره وصل شوید.",
        "Berim is not connected. Connect first, then scan." to
            "Berim وصل نیست. اول وصل شوید، بعد اسکن کنید.",
        "Berim is connecting. Wait for Connected, then scan." to
            "Berim در حال وصل شدن است. صبر کنید تا وصل شود، بعد اسکن کنید.",
        "Berim is connected." to "Berim وصل است.",
        "Berim is not connected. Connect first." to
            "Berim وصل نیست. اول وصل شوید.",
        "Berim is connecting." to "Berim در حال وصل شدن است.",
        "No local network found.\n" to "شبکهٔ محلی پیدا نشد.\n",
        "Join Wi-Fi or start your hotspot." to
            "به Wi-Fi وصل شوید یا هات‌اسپات را روشن کنید.",
        "1. Join the same Wi-Fi as this phone.\n" to "۱. به همان Wi-Fi این گوشی وصل شوید.\n",
        "1. Join this phone's hotspot.\n" to "۱. به هات‌اسپات این گوشی وصل شوید.\n",
        "2. Scan the QR with a proxy app.\n" to "۲. کد QR را با یک برنامهٔ پروکسی اسکن کنید.\n",
        "3. Connect in that app." to "۳. در همان برنامه وصل شوید.",
        "Hotspot gateway " to "دروازهٔ هات‌اسپات ",
        "Making QR code" to "در حال ساختن کد QR",
        "QR code could not be made. Use the address below." to
            "کد QR ساخته نشد. از نشانی پایین استفاده کنید.",
        "QR code for the local network proxy" to "کد QR پروکسی شبکهٔ محلی",
        "Scan QR code" to "اسکن کد QR",
        "Scan QR code. Point the camera at the code." to "اسکن کد QR. دوربین را رو به کد بگیرید.",
        "Ready to scan." to "آمادهٔ اسکن.",
        "Camera permission is needed to scan." to "برای اسکن، اجازهٔ دوربین لازم است.",
        "Camera could not start." to "دوربین راه نیفتاد.",

        // Speed test
        "Speed Test" to "تست سرعت",
        "Connections" to "اتصال‌ها",
        "Active" to "فعال",
        "Closed" to "بسته‌شده",
        "All" to "همه",
        "Just now" to "همین حالا",
        "No connections" to "اتصالی نیست",
        "Connections stay in memory only." to "اتصال‌ها فقط در حافظه می‌مانند.",
        "Totals count traffic since connect. Connections stay in memory only." to
            "مجموع‌ها ترافیک از زمان اتصال را حساب می‌کنند. اتصال‌ها فقط در حافظه می‌مانند.",
        "Unknown app" to "برنامهٔ ناشناس",
        "Sent" to "ارسال‌شده",
        "Received" to "دریافت‌شده",
        "Light test" to "تست سبک",
        "Light test uses up to 12 MB download and 6 MB upload, 18 MB in total." to
            "تست سبک حداکثر 12 MB دانلود و 6 MB آپلود مصرف می‌کند، در مجموع 18 MB.",
        "Start speed test" to "شروع تست سرعت",
        "Stop speed test" to "توقف تست سرعت",
        "Run speed test again" to "دوباره تست سرعت بگیر",
        "▶  Start Test" to "▶  شروع تست",
        "▶  Test Again" to "▶  تست دوباره",
        "■  Stop" to "■  توقف",
        "Exit Node" to "گره خروجی",
        "Route" to "مسیر",
        "Chained via Aether" to "زنجیرشده از طریق Aether",
        "Test Server" to "سرور تست",
        "Delay" to "تأخیر",
        "Jitter" to "جیتر",
        "Measuring delay." to "در حال سنجش تأخیر.",
        "Speed test failed. Check the connection and try again." to
            "تست سرعت نشد. اتصال را بررسی کنید و دوباره امتحان کنید.",
        "Test server refused the test." to "سرور تست، تست را قبول نکرد.",
        "Connect first. The test runs through the chained exit." to
            "اول وصل شوید. تست از خروجی زنجیرشده انجام می‌شود.",
        "Speed gauge. Ready." to "نشانگر سرعت. آماده.",
        "Special thanks to Apple, Cloudflare and Speedtest by Ookla." to
            "با تشکر از Apple و Cloudflare و Speedtest از Ookla.",
        "Speed test servers are provided by public third parties. Special thanks to Apple, Cloudflare and Speedtest by Ookla." to
            "سرورهای تست سرعت را طرف‌های سوم عمومی می‌دهند. با تشکر از Apple و Cloudflare و Speedtest از Ookla.",

        // Cleanness and IP information
        "IP information" to "اطلاعات IP",
        "IP ADDRESS" to "نشانی IP",
        "SAFETY SCORE" to "امتیاز سلامت",
        "Low risk" to "ریسک پایین",
        "Medium risk" to "ریسک متوسط",
        "High risk" to "ریسک بالا",
        "Very high risk" to "ریسک خیلی بالا",
        "LOW" to "پایین",
        "MEDIUM" to "متوسط",
        "HIGH" to "بالا",
        "VERY_HIGH" to "خیلی بالا",
        "Not scored yet" to "هنوز امتیازی نگرفته",
        "Checking this exit through the connection." to "این خروجی از داخل اتصال بررسی می‌شود.",
        "Connect first. The exit's IP information appears here." to
            "اول وصل شوید. اطلاعات IP خروجی اینجا می‌آید.",
        "No score came back. This exit has not been scored yet." to
            "امتیازی برنگشت. این خروجی هنوز امتیاز نگرفته است.",
        "This exit has not been scored yet." to "این خروجی هنوز امتیاز نگرفته است.",
        "Province / City" to "استان / شهر",
        "Organization / ASN" to "سازمان / ASN",
        "ISP" to "ISP",
        "Hostname" to "نام میزبان",
        "Proxy type" to "نوع پروکسی",
        "Source: Scamalytics" to "منبع: Scamalytics",
        "Datacenter" to "مرکز داده",
        "Server" to "سرور",
        "Residential" to "مسکونی",
        "Residential Proxy" to "پروکسی مسکونی",
        "Premium Residential IP" to "IP مسکونی ویژه",
        "Anonymizing VPN" to "VPN ناشناس‌کننده",
        "Tor Exit Node" to "گره خروجی Tor",
        "Public Proxy" to "پروکسی عمومی",
        "Web Proxy" to "پروکسی وب",
        "Search Engine Robot" to "ربات موتور جستجو",
        "Hosting or proxy" to "هاستینگ یا پروکسی",
        "blacklist" to "لیست سیاه",
        "Blacklist flags" to "پرچم‌های لیست سیاه",
        "proxy" to "پروکسی",
        "City" to "شهر",
        "Country Code" to "کد کشور",
        "Country Name" to "نام کشور",
        "State / Province" to "ایالت / استان",
        "Organization Name" to "نام سازمان",
        "ISP Name" to "نام ISP",

        // Session steps
        "Session steps" to "مراحل اتصال",
        "Nothing yet this session." to "در این اتصال هنوز چیزی نیست.",
        "ENTRY" to "ورودی",
        "LIST" to "فهرست",
        "TEST" to "تست",
        "POOL" to "مخزن",
        "PROOF" to "اثبات",
        "CHAIN" to "زنجیره",
        "CLEAN" to "سلامت",
        "NET" to "شبکه",
        "STATE" to "وضعیت",
        "WARN" to "هشدار",

        // Engine status and narration
        "Already on this config" to "همین کانفیگ وصل است",
        "Already on this saved exit" to "همین خروجی ذخیره‌شده وصل است",
        "Bridge stalled, switching bridge" to "پل گیر کرد؛ پل عوض می‌شود",
        "Bypass LAN on, local traffic direct" to "شبکهٔ محلی مستقیم است",
        "Captive portal, waiting for login" to "صفحهٔ ورود شبکه؛ منتظر وارد شدن",
        "Checking busy, staying" to "بررسی شلوغ است؛ همین‌جا می‌مانیم",
        "Checking configs" to "در حال بررسی کانفیگ‌ها",
        "Checking spare exits" to "در حال بررسی خروجی‌های یدک",
        "Config not found" to "کانفیگ پیدا نشد",
        "Config picked for next connection" to "کانفیگ برای اتصال بعدی انتخاب شد",
        "Connect failed" to "اتصال نشد",
        "Connecting entry" to "در حال وصل کردن ورودی",
        "Core failed" to "هسته از کار افتاد",
        "Exit already in this pool, staying" to "خروجی فعلی در همین فهرست است؛ همین‌جا می‌مانیم",
        "Entry died in sleep, reconnecting" to "ورودی در خواب قطع شد؛ دوباره وصل می‌شود",
        "Entry died, reconnecting" to "ورودی قطع شد؛ دوباره وصل می‌شود",
        "Entry down" to "ورودی قطع است",
        "Entry down, reconnecting" to "ورودی قطع است؛ دوباره وصل می‌شود",
        "Entry reconnected" to "ورودی دوباره وصل شد",
        "Exit pinned" to "خروجی سنجاق شد",
        "Exit pinned, staying" to "خروجی سنجاق شده؛ همین‌جا می‌مانیم",
        "Exit removed from saved" to "خروجی از ذخیره‌ها حذف شد",
        "Exit saved" to "خروجی ذخیره شد",
        "Exit stalled" to "خروجی گیر کرد",
        "Exit stalled, giving up" to "خروجی گیر کرد؛ دست می‌کشیم",
        "Exit stalled, pinned" to "خروجی گیر کرد، ولی سنجاق شده است",
        "Exit stalled, switched" to "خروجی گیر کرد و عوض شد",
        "Exit stalled, switching" to "خروجی گیر کرد؛ عوض می‌شود",
        "Exit switched" to "خروجی عوض شد",
        "Exit unpinned" to "سنجاق خروجی برداشته شد",
        "Exit unproven, watcher checking" to "خروجی ثابت نشده؛ نگهبان بررسی می‌کند",
        "Fetching list" to "در حال گرفتن فهرست",
        "Finding next exit" to "در حال پیدا کردن خروجی بعدی",
        "Finding picked config" to "در حال پیدا کردن کانفیگ انتخاب‌شده",
        "Finding saved exit" to "در حال پیدا کردن خروجی ذخیره‌شده",
        "List unavailable, using cached configs" to "فهرست در دسترس نیست؛ از کانفیگ‌های ذخیره‌شده استفاده می‌شود",
        "List download failed, using built-in list" to "گرفتن فهرست نشد؛ از فهرست داخلی برنامه استفاده می‌شود",
        "List fetch failed, trying the other entry road" to "گرفتن فهرست نشد؛ راه دیگر ورودی را امتحان می‌کنم",
        "Entry road dead, trying the other entry road" to "راه ورودی جواب نمی‌دهد؛ راه دیگر را امتحان می‌کنم",
        "Entry road not carrying data" to "راه ورودی داده رد نمی‌کند",
        "Road to Cloudflare jammed" to "راه رسیدن به Cloudflare بسته است",
        "Road to Cloudflare jammed, not your network" to
            "راه رسیدن به Cloudflare بسته است، شبکه شما نیست",
        "Road to Cloudflare jammed, waiting" to
            "راه رسیدن به Cloudflare بسته است؛ صبر می‌کنیم",
        "Entry road not carrying data, trying another gateway" to
            "راه ورودی داده رد نمی‌کند؛ دروازهٔ دیگری را امتحان می‌کنم",
        "Entry road not carrying data, trying another name" to
            "راه ورودی داده رد نمی‌کند؛ نام دیگری را امتحان می‌کنم",
        "Local network proxy open without authentication" to "پروکسی شبکهٔ محلی بدون رمز باز است",
        "Network back" to "شبکه برگشت",
        "Network back, reconnecting entry" to "شبکه برگشت؛ ورودی دوباره وصل می‌شود",
        "Network change not applied, watcher checking" to "تغییر شبکه اعمال نشد؛ نگهبان بررسی می‌کند",
        "Network changed again, reconnecting soon" to "شبکه دوباره عوض شد؛ به‌زودی دوباره وصل می‌شویم",
        "Network changed, reconnected" to "شبکه عوض شد و دوباره وصل شدیم",
        "Network changed, reconnecting" to "شبکه عوض شد؛ دوباره وصل می‌شویم",
        "Network down, waiting" to "شبکه قطع است؛ منتظریم",
        "Checking network outside tunnel" to "شبکه بیرون از تونل بررسی می‌شود",
        "Network unreachable outside tunnel, waiting" to
            "شبکه بیرون از تونل هم جواب نمی‌دهد؛ منتظریم",
        "International network unreachable, waiting" to
            "شبکهٔ بین‌المللی جواب نمی‌دهد؛ منتظریم",
        "Network slow outside tunnel too" to "شبکه بیرون از تونل هم کند است",
        "No answering config" to "کانفیگی جواب نداد",
        "No answering config, staying" to "کانفیگی جواب نداد؛ همین‌جا می‌مانیم",
        "No configs for chosen country, checking all" to "برای کشور انتخاب‌شده کانفیگی نیست؛ همه بررسی می‌شوند",
        "No list" to "فهرستی نیست",
        "No saved exits" to "خروجی ذخیره‌شده‌ای نیست",
        "Parsing list" to "در حال خواندن فهرست",
        "Picked config not answering" to "کانفیگ انتخاب‌شده جواب نمی‌دهد",
        "Picked config not answering, staying" to "کانفیگ انتخاب‌شده جواب نمی‌دهد؛ همین‌جا می‌مانیم",
        "Picked config not proven, staying" to "کانفیگ انتخاب‌شده ثابت نشد؛ همین‌جا می‌مانیم",
        "Picked config unreadable" to "کانفیگ انتخاب‌شده خوانا نیست",
        "Pin kept for next connection" to "سنجاق برای اتصال بعدی نگه داشته شد",
        "Pinned exit not answering" to "خروجی سنجاق‌شده جواب نمی‌دهد",
        "Pinned exit outside pool, using it" to "خروجی سنجاق‌شده بیرون از مخزن است؛ همان استفاده می‌شود",
        "Pinned exit unreadable" to "خروجی سنجاق‌شده خوانا نیست",
        "Pool changed, checking new pool" to "مخزن عوض شد؛ مخزن تازه بررسی می‌شود",
        "Previous connection still stopping" to "اتصال قبلی هنوز در حال قطع شدن است",
        "Proving exit" to "در حال ثابت کردن خروجی",
        "Raising tunnel" to "در حال بالا آوردن تونل",
        "Reading cached list" to "در حال خواندن فهرست ذخیره‌شده",
        "Reconnect timed out" to "اتصال دوباره به سرانجام نرسید",
        "Routing data unavailable, routing off" to "داده‌های مسیریابی در دسترس نیست؛ مسیریابی خاموش است",
        "Routing data downloading in background, routing off for now" to "داده‌های مسیریابی در پس‌زمینه دانلود می‌شود؛ فعلا مسیریابی خاموش است",
        "Routing data ready, applies on next exit switch" to "داده‌های مسیریابی آماده است؛ از تعویض بعدی خروجی اعمال می‌شود",
        "Saved exit not answering" to "خروجی ذخیره‌شده جواب نمی‌دهد",
        "Saved exit not answering, staying" to "خروجی ذخیره‌شده جواب نمی‌دهد؛ همین‌جا می‌مانیم",
        "Saved exit not proven, staying" to "خروجی ذخیره‌شده ثابت نشد؛ همین‌جا می‌مانیم",
        "Saved exit picked for next connection" to "خروجی ذخیره‌شده برای اتصال بعدی انتخاب شد",
        "Saved exit unreadable" to "خروجی ذخیره‌شده خوانا نیست",
        "Settings saved, network changes apply on next connection" to
            "تنظیمات ذخیره شد؛ تغییرات شبکه از اتصال بعدی اعمال می‌شوند",
        "Subscription has no configs" to "اشتراک کانفیگی ندارد",
        "Subscription not found" to "اشتراک پیدا نشد",
        "Switch failed, staying" to "تعویض نشد؛ همین‌جا می‌مانیم",
        "Switch unproven, staying" to "تعویض ثابت نشد؛ همین‌جا می‌مانیم",
        "Provisioning WARP identity" to "در حال ساخت هویت WARP",
        "Enrolling MASQUE key" to "در حال ثبت کلید MASQUE",
        "Registering with Cloudflare" to "در حال ثبت‌نام نزد Cloudflare",
        "Enabling WARP" to "در حال روشن کردن WARP",
        "Identity ready" to "هویت آماده است",
        "Hunting for a working gateway" to "در حال پیدا کردن یک درگاه سالم",
        "Opening the tunnel" to "در حال باز کردن تونل",
        "Validating tunnel" to "در حال آزمودن تونل",
        "Connecting to gateway" to "در حال وصل شدن به درگاه",
        "Trying a different name" to "با یک اسم دیگر امتحان می‌شود",
        "Trying WireGuard" to "WireGuard امتحان می‌شود",
        "Trying IPv6" to "IPv6 امتحان می‌شود",
        "Testing" to "در حال تست",
        "Proving" to "در حال اثبات",
        "Entry" to "ورودی",
        "List" to "فهرست",
        "Tunnel failed" to "تونل از کار افتاد",
        "Bridge failed" to "پل از کار افتاد",
        "Engine error" to "خطای موتور",
        "Split tunneling apps missing" to "برنامه‌های تفکیک‌شده پیدا نشدند",
        "Stop" to "توقف",
        "Connection status and live speeds" to "وضعیت اتصال و سرعت لحظه‌ای",
        "Cached list may be stale, fetching fresh list" to "فهرست ذخیره‌شده ممکن است کهنه باشد؛ فهرست تازه گرفته می‌شود",
        "Checking configs from fresh list" to "در حال بررسی کانفیگ‌های فهرست تازه",
        "Entry gateway rejected, reconnecting" to "درگاه ورودی رد شد؛ دوباره وصل می‌شویم",
        "Fetching fresh list" to "در حال گرفتن فهرست تازه",
        "Fresh list unavailable, using built-in list" to "فهرست تازه در دسترس نیست؛ از فهرست داخلی استفاده می‌شود",
        "List fetch failed, retrying" to "گرفتن فهرست نشد؛ دوباره تلاش می‌کنیم",
    )

    // Long explanations with interpolated ports, matched
    // whole and exact, ports captured. The old prefix shape
    // matched any text starting with these sentences, then
    // silently dropped whatever followed and printed blank
    // ports when the port sentence was absent. Anchored
    // whole, a wording change, an added sentence or a
    // missing port makes the pattern not match at all, and
    // the English source stands complete instead of a stale
    // translation with pieces missing.
    // Persian long explanations, exact shape above.
    private val LONG_PATTERNS: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex(
            """Iranian and local sites and addresses open directly, and so does BitTorrent traffic\. Ads are blocked, and UDP to port 443 is blocked\. Names for the direct sites are resolved by this phone's own DNS, directly; other names are resolved through your connection\. The rest goes through your connection\. Changes apply on the next connection or exit switch\. Limit: Berim listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can dial it directly and skip routing, and the entry port also skips your exit config\.""",
        ) to { m ->
            "سایت‌ها و نشانی‌های ایرانی و محلی مستقیم باز می‌شوند و ترافیک BitTorrent هم همین‌طور. تبلیغات بسته‌اند و UDP روی پورت 443 هم بسته است. اسم سایت‌های مستقیم را DNS خود گوشی مستقیم حل می‌کند و اسم‌های دیگر از داخل اتصال حل می‌شوند. بقیه از اتصال شما می‌رود. تغییرات از اتصال بعدی یا تعویض خروجی بعدی اعمال می‌شوند. محدودیت: Berim روی این گوشی دو پورت SOCKS محلی دارد، ${m.groupValues[1]} برای اتصال کامل و ${m.groupValues[2]} فقط برای ورودی، هر دو بدون رمز. برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم به آن وصل شود و از مسیریابی رد شود؛ پورت ورودی از کانفیگ خروجی شما هم رد می‌شود."
        },
        Regex(
            """Choose which apps use Berim\. Changes apply on the next connection\. Limit: Berim listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can use it directly and skip these choices, and the entry port also skips your exit config\.""",
        ) to { m ->
            "انتخاب کنید کدام برنامه‌ها از Berim استفاده کنند. تغییرات از اتصال بعدی اعمال می‌شوند. محدودیت: Berim روی این گوشی دو پورت SOCKS محلی دارد، ${m.groupValues[1]} برای اتصال کامل و ${m.groupValues[2]} فقط برای ورودی، هر دو بدون رمز. برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم از آن استفاده کند و از این انتخاب‌ها رد شود؛ پورت ورودی از کانفیگ خروجی شما هم رد می‌شود."
        },
    )

    init {
        // Long patterns join the same lookup, after the short ones.
        PATTERNS.addAll(LONG_PATTERNS)
    }
}
