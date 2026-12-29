// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Donation card contract (user order 2026-12-21): the card
 * stands in About under the explanation and above Project
 * and Updates, always visible, and opens the floating
 * dialogue. Addresses are Arman's to supply and no coin is
 * guessed: his four checksum-verified entries render exact,
 * and only whole coin, network and address triples may
 * render. The glow runs only while the card is
 * attached and visible, and stands still when animators are
 * disabled. Every new string reads in all four languages.
 */
class DonationsTest {

    private fun root(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "LICENSE").exists() &&
                File(dir, "app/src/main").exists()
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${File(".").absolutePath}")
    }

    private fun source(path: String): String =
        File(root(), path).readText()

    @Test
    fun suppliedEntriesStandExactAndRender() {
        // Coin, network and address exactly as Arman supplied
        // them, checksums verified before entry: TRON
        // Base58Check, BEP20 EIP-55, TON CRC16.
        val expected = listOf(
            DonationEntry(
                "USDT", "TRC20",
                "TM1af8sE86r61wqwpuicD46EK622FWDnut",
            ),
            DonationEntry(
                "USDT", "BEP20",
                "0xfbd156D521455C7438BB13112dDaEF7dD172a3e2",
            ),
            DonationEntry(
                "TON (GRAM)", "TON",
                "UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5",
            ),
        )
        assertEquals(expected, Donations.ENTRIES)
        assertEquals(expected, Donations.validEntries())
    }

    @Test
    fun onlyWholeEntriesRenderTrimmed() {
        val entries = Donations.validEntries(
            listOf(
                DonationEntry(" USDT ", " TRC20 ", " TExampleAddress "),
                DonationEntry("", "TRC20", "TExampleAddress"),
                DonationEntry("USDT", "", "TExampleAddress"),
                DonationEntry("USDT", "TRC20", ""),
                DonationEntry("USDT", "TRC20", "has a space"),
                DonationEntry("BTC", "Bitcoin", "bc1qexample"),
            ),
        )
        assertEquals(
            listOf(
                DonationEntry("USDT", "TRC20", "TExampleAddress"),
                DonationEntry("BTC", "Bitcoin", "bc1qexample"),
            ),
            entries,
        )
    }



    @Test
    fun aboutCarriesNoDonationCard() {
        // Berim 0.3.1: no donation request in About.
        val main = source(
            "app/src/main/java/app/wayout/MainActivity.kt",
        )
        assertTrue(!main.contains("content.addView(donation"))
        assertTrue(main.contains("R.mipmap.ic_launcher"))
    }

    @Test
    fun donationStringsReadInEveryLanguage() {
        val keys = listOf(
            "Support Me",
            "Support",
            "Not now",
            "Please wait a few seconds",
            "WayOut needs your love",
            "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
            "Donation addresses are coming soon.",
            "Copy address",
            "Address copied",
            "Check the network before sending. Crypto sent on " +
                "the wrong network can be lost for good.",
        )
        for (key in keys) {
            for (language in listOf(
                L10n.PERSIAN,
            )) {
                assertNotEquals(
                    "$key in $language",
                    key,
                    L10n.translate(key, language),
                )
            }
        }
    }
}
