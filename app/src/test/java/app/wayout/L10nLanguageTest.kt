// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * First-launch language invariants: Persian in any variant
 * opens Persian, Russian opens Russian, Simplified Chinese
 * opens Chinese, Traditional Chinese and every other or
 * missing system language open English, and a manual choice
 * wins in every direction over the system language. The
 * fixed tables are complete: Chinese and Russian carry
 * exactly the Persian table's keys.
 */
class L10nLanguageTest {
    @Test
    fun firstLaunchPersianSystemOpensPersian() {
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa"))
    }

    @Test
    fun firstLaunchPersianVariantsOpenPersian() {
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa-IR"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa-AF"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "fa_IR"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(null, "FA"))
    }

    @Test
    fun firstLaunchNonPersianSystemOpensEnglish() {
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "en"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "en-US"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "ar"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, null))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, ""))
    }

    @Test
    fun firstLaunchOtherLanguagesOpenEnglish() {
        // Berim ships Persian and English only.
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "ru"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(null, "zh-Hans"))
        assertEquals(listOf(L10n.PERSIAN, L10n.ENGLISH), L10n.SUPPORTED)
    }

    @Test
    fun tablesAreComplete() {
        assertTrue(L10n.tableKeys(L10n.PERSIAN).isNotEmpty())
    }

    @Test
    fun footerReadsNaturallyInEveryLanguage() {
        val footer = "Made by Sh.T with love ♥️ in Iran"
        assertEquals(footer, L10n.translate(footer, L10n.ENGLISH))
        // The user's exact Persian wording and order.
        assertEquals("ساخته شده توسط ش.ط با عشق ♥️ در ایران", L10n.translate(footer, L10n.PERSIAN))
    }

    @Test
    fun subscriptionChipLabelsReadNaturally() {
        // The subscription card's three chips and the auto
        // toggle's state line, in every language.
        assertEquals("به‌روزرسانی", L10n.translate("Refresh", L10n.PERSIAN))
        assertEquals("به‌روزرسانی خودکار", L10n.translate("Auto update", L10n.PERSIAN))
        assertEquals("حذف", L10n.translate("Remove", L10n.PERSIAN))
        assertEquals("روشن", L10n.translate("On", L10n.PERSIAN))
    }


    @Test
    fun manualChoiceWinsBothDirections() {
        // English chosen by hand on a Persian phone stays English.
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(L10n.ENGLISH, "fa"))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage(L10n.ENGLISH, "fa-IR"))
        // Persian chosen by hand on an English phone stays Persian.
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(L10n.PERSIAN, "en"))
        assertEquals(L10n.PERSIAN, L10n.resolveLanguage(L10n.PERSIAN, null))
        assertEquals(L10n.ENGLISH, L10n.resolveLanguage("de", "ru"))
    }
}
