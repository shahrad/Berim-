// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.NetworkMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-network exit memory, pure part: key building without
 * a location permission, the manual-selection rule, cap,
 * expiry, dedupe, storage round-trip and the capped
 * preferred-first batch order. The Android reads
 * (LinkProperties, TelephonyManager) feed these same pure
 * functions and need a device, not a unit test.
 */
class NetworkMemoryTest {

    private val dayMs = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun entry(key: String, country: String, atMs: Long, count: Int = 1) =
        NetworkMemory.Entry(key, country, atMs, count)

    @Test
    fun manualSelectionNeverApplies() {
        assertTrue(NetworkMemory.appliesTo(null))
        // Country, Saved, subscription, exact pick, WARP:
        // every manual pool is a non-null selection.
        for (selected in listOf("DE", "SAVED", "SUB:abc", "ONE:abc", "WARP")) {
            assertEquals(selected, false, NetworkMemory.appliesTo(selected))
        }
    }

    @Test
    fun countryNormalization() {
        assertEquals("DE", NetworkMemory.normalizeCountry("de"))
        assertEquals("NL", NetworkMemory.normalizeCountry(" NL "))
        assertNull(NetworkMemory.normalizeCountry(""))
        assertNull(NetworkMemory.normalizeCountry(null))
        assertNull(NetworkMemory.normalizeCountry("DEU"))
        assertNull(NetworkMemory.normalizeCountry("D1"))
        assertNull(NetworkMemory.normalizeCountry("SAVED"))
    }

    @Test
    fun cellularKeyPrefersPlmnAndFallsBack() {
        val byPlmn = NetworkMemory.cellularKey("43211", "IR-MCI", "43235", "Irancell")
        assertTrue(byPlmn!!.startsWith("cell:"))
        // Same PLMN, any name spelling: same key.
        assertEquals(byPlmn, NetworkMemory.cellularKey("43211", "Hamrah Aval", null, null))
        // Different operator: different key.
        assertNotEquals(byPlmn, NetworkMemory.cellularKey("43235", "Irancell", null, null))
        // No PLMN: operator name, normalized.
        assertEquals(
            NetworkMemory.cellularKey(null, "IR-MCI", null, null),
            NetworkMemory.cellularKey("", "  ir-mci ", null, null),
        )
        // SIM fallback when the modem reports no serving operator.
        assertEquals(
            byPlmn,
            NetworkMemory.cellularKey(null, null, "43211", null),
        )
        // Nothing reported: no memory, not a shared bucket.
        assertNull(NetworkMemory.cellularKey(null, null, null, null))
        assertNull(NetworkMemory.cellularKey("", " ", "12", ""))
    }

    @Test
    fun wifiKeyFromGatewayDnsDomainsSubnet() {
        val home = NetworkMemory.wifiKey(
            transport = "wifi",
            gateways = listOf("192.168.1.1"),
            dnsServers = listOf("192.168.1.1"),
            domains = listOf("home"),
            ipv4Subnets = listOf("192.168.1.0/24"),
        )
        assertTrue(home!!.startsWith("wifi:"))
        // DHCP answer order and case never split one network.
        assertEquals(
            home,
            NetworkMemory.wifiKey(
                "wifi",
                listOf("192.168.1.1"),
                listOf("192.168.1.1"),
                listOf("HOME"),
                listOf("192.168.1.0/24"),
            ),
        )
        // A different router/DNS setup is a different key.
        assertNotEquals(
            home,
            NetworkMemory.wifiKey(
                "wifi",
                listOf("192.168.0.1"),
                listOf("8.8.8.8"),
                emptyList(),
                listOf("192.168.0.0/24"),
            ),
        )
        // Ethernet keys apart from Wi-Fi on identical facts.
        assertNotEquals(
            home,
            NetworkMemory.wifiKey(
                "eth",
                listOf("192.168.1.1"),
                listOf("192.168.1.1"),
                listOf("home"),
                listOf("192.168.1.0/24"),
            ),
        )
        // Too weak to name: no gateway and no DNS, or a
        // transport this memory does not cover.
        assertNull(
            NetworkMemory.wifiKey("wifi", emptyList(), emptyList(), listOf("home"), emptyList()),
        )
        assertNull(
            NetworkMemory.wifiKey("cell", listOf("10.0.0.1"), emptyList(), emptyList(), emptyList()),
        )
        // DNS alone still names a network.
        assertTrue(
            NetworkMemory.wifiKey(
                "wifi", emptyList(), listOf("1.1.1.1"), emptyList(), emptyList(),
            ) != null,
        )
    }

    @Test
    fun ipv4SubnetMasking() {
        assertEquals("192.168.1.0/24", NetworkMemory.ipv4Subnet("192.168.1.37", 24))
        assertEquals("192.168.1.0/24", NetworkMemory.ipv4Subnet("192.168.1.200", 24))
        assertEquals("10.0.0.0/8", NetworkMemory.ipv4Subnet("10.20.30.40", 8))
        assertEquals("192.168.1.37/32", NetworkMemory.ipv4Subnet("192.168.1.37", 32))
        assertEquals("0.0.0.0/0", NetworkMemory.ipv4Subnet("192.168.1.37", 0))
        assertNull(NetworkMemory.ipv4Subnet("192.168.1", 24))
        assertNull(NetworkMemory.ipv4Subnet("192.168.1.999", 24))
        assertNull(NetworkMemory.ipv4Subnet("fe80::1", 64))
        assertNull(NetworkMemory.ipv4Subnet("192.168.1.37", 33))
    }

    @Test
    fun recordPreferredAndCountryChange() {
        var entries = NetworkMemory.record(emptyList(), "cell:aaaa", "de", now)
        assertEquals("DE", NetworkMemory.preferred(entries, "cell:aaaa", now))
        assertNull(NetworkMemory.preferred(entries, "cell:bbbb", now))
        assertNull(NetworkMemory.preferred(entries, null, now))
        // A later success in another country replaces it
        // and restarts the streak.
        entries = NetworkMemory.record(entries, "cell:aaaa", "NL", now + dayMs)
        assertEquals("NL", NetworkMemory.preferred(entries, "cell:aaaa", now + dayMs))
        assertEquals(1, entries.single().successCount)
        // An invalid country records nothing.
        val unchanged = NetworkMemory.record(entries, "cell:aaaa", "", now + 2 * dayMs)
        assertEquals("NL", NetworkMemory.preferred(unchanged, "cell:aaaa", now + 2 * dayMs))
    }

    @Test
    fun dedupeWindowCountsOneSessionOnce() {
        var entries = NetworkMemory.record(emptyList(), "wifi:aaaa", "DE", now)
        entries = NetworkMemory.record(entries, "wifi:aaaa", "DE", now + 60_000)
        assertEquals(1, entries.single().successCount)
        assertEquals(now + 60_000, entries.single().lastSuccessMs)
        entries = NetworkMemory.record(
            entries, "wifi:aaaa", "DE", now + NetworkMemory.DEDUPE_WINDOW_MS + 120_000,
        )
        assertEquals(2, entries.single().successCount)
    }

    @Test
    fun expiryAfterThirtyDays() {
        val entries = listOf(entry("cell:aaaa", "DE", now))
        assertEquals(
            "DE",
            NetworkMemory.preferred(entries, "cell:aaaa", now + 29 * dayMs),
        )
        assertNull(
            NetworkMemory.preferred(
                entries, "cell:aaaa", now + NetworkMemory.TTL_MS + 1,
            ),
        )
        // Clock moved backwards: fresh, never negative-age expired.
        assertEquals(
            "DE",
            NetworkMemory.preferred(entries, "cell:aaaa", now - dayMs),
        )
    }

    @Test
    fun capKeepsTwentyNewest() {
        var entries = emptyList<NetworkMemory.Entry>()
        for (i in 0 until 25) {
            entries = NetworkMemory.record(entries, "wifi:key%02d".format(i), "DE", now + i * 1000)
        }
        assertEquals(NetworkMemory.MAX_NETWORKS, entries.size)
        // The five oldest fell off; the newest stands first.
        assertNull(NetworkMemory.preferred(entries, "wifi:key00", now + 25_000))
        assertNull(NetworkMemory.preferred(entries, "wifi:key04", now + 25_000))
        assertEquals("DE", NetworkMemory.preferred(entries, "wifi:key24", now + 25_000))
        assertEquals("wifi:key24", entries.first().key)
        // Re-recording an old network refreshes it instead
        // of evicting a newer one twice.
        entries = NetworkMemory.record(entries, "wifi:key05", "NL", now + 30_000)
        assertEquals(NetworkMemory.MAX_NETWORKS, entries.size)
        assertEquals("NL", NetworkMemory.preferred(entries, "wifi:key05", now + 30_000))
    }

    @Test
    fun encodeDecodeRoundTripAndCorruption() {
        val entries = listOf(
            entry("cell:0123456789abcdef", "DE", now, 3),
            entry("wifi:fedcba9876543210", "NL", now - dayMs, 1),
        )
        assertEquals(entries, NetworkMemory.decode(NetworkMemory.encode(entries)))
        assertEquals(emptyList<NetworkMemory.Entry>(), NetworkMemory.decode(null))
        assertEquals(emptyList<NetworkMemory.Entry>(), NetworkMemory.decode(""))
        // Torn and foreign lines are skipped, good lines stand.
        val mixed = listOf(
            "cell:0123456789abcdef|DE|$now|3",
            "garbage",
            "wifi:short|NL|$now|1",
            "eth:0123456789abcdef|XX|notanumber|1",
            "eth:0123456789abcdef|FR|$now|0",
        ).joinToString("\n")
        assertEquals(listOf(entries[0]), NetworkMemory.decode(mixed))
    }

    @Test
    fun composePreferredFirstIsCapped() {
        val preferred = (1..40).map { "pref$it" }
        val general = (1..40).map { "gen$it" }
        val ordered = NetworkMemory.composePreferredFirst(preferred, general, 48) { it }
        assertEquals(48, ordered.size)
        // A third of the batch leads with the remembered
        // country; the general sample follows in the same
        // batch, so a dead remembered country cannot own
        // the whole scan budget.
        assertEquals((1..16).map { "pref$it" }, ordered.take(16))
        assertEquals((1..32).map { "gen$it" }, ordered.drop(16))
    }

    @Test
    fun composePreferredFirstFillsAndDedupes() {
        // Small preferred set: all of it leads.
        assertEquals(
            listOf("p1", "p2", "g1", "g2"),
            NetworkMemory.composePreferredFirst(
                listOf("p1", "p2"), listOf("g1", "g2"), 48,
            ) { it },
        )
        // General sample short: preferred overflow fills.
        val filled = NetworkMemory.composePreferredFirst(
            (1..20).map { "p$it" }, listOf("g1"), 12,
        ) { it }
        assertEquals(12, filled.size)
        assertEquals(listOf("p1", "p2", "p3", "p4", "g1"), filled.take(5))
        // Duplicates keep their first, highest place.
        assertEquals(
            listOf("p1", "g1", "g2"),
            NetworkMemory.composePreferredFirst(
                listOf("p1"), listOf("p1", "g1", "g2"), 48,
            ) { it },
        )
        assertEquals(
            emptyList<String>(),
            NetworkMemory.composePreferredFirst(listOf("p1"), listOf("g1"), 0) { it },
        )
    }
}
