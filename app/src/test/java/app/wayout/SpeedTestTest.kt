// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.ConfigTester
import app.wayout.engine.SpeedTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Berim item 25: the speed test must run on an IPv6 landing.
 * A provider host may stand as a bracketed or bare IPv6
 * literal, an IP literal rides the SOCKS CONNECT with its
 * own address type instead of as a domain name, a private
 * address still refuses in every spelling, and the provider
 * fallback order tries the chosen road first, then the
 * others once each.
 */
class SpeedTestTest {

    @Test
    fun providerHostAcceptsIpv6BracketedAndBare() {
        assertTrue(SpeedTest.isValidProviderHost("[2606:4700:4700::1111]:8080"))
        assertTrue(SpeedTest.isValidProviderHost("[2606:4700:4700::1111]"))
        assertTrue(SpeedTest.isValidProviderHost("2606:4700:4700::1111"))
        assertTrue(SpeedTest.isValidProviderHost("2001:4860:4860:0:0:0:0:8888"))
    }

    @Test
    fun providerHostAcceptsHostnameAndIpv4WithOptionalPort() {
        assertTrue(SpeedTest.isValidProviderHost("speedtest.example.com"))
        assertTrue(SpeedTest.isValidProviderHost("speedtest.example.com:8080"))
        assertTrue(SpeedTest.isValidProviderHost("203.0.113.7"))
        assertTrue(SpeedTest.isValidProviderHost("203.0.113.7:443"))
    }

    @Test
    fun providerHostRefusesPrivateAddressesInEverySpelling() {
        assertFalse(SpeedTest.isValidProviderHost("[::1]:443"))
        assertFalse(SpeedTest.isValidProviderHost("::1"))
        assertFalse(SpeedTest.isValidProviderHost("fe80::1"))
        assertFalse(SpeedTest.isValidProviderHost("[fd00::1]:8080"))
        assertFalse(SpeedTest.isValidProviderHost("::ffff:192.168.0.1"))
        assertFalse(SpeedTest.isValidProviderHost("192.168.1.1:8080"))
        assertFalse(SpeedTest.isValidProviderHost("10.0.0.1"))
        assertFalse(SpeedTest.isValidProviderHost("localhost:8080"))
        assertFalse(SpeedTest.isValidProviderHost("printer.local"))
    }

    @Test
    fun providerHostRefusesBadShape() {
        assertFalse(SpeedTest.isValidProviderHost(""))
        assertFalse(SpeedTest.isValidProviderHost("[2606:4700::1111"))
        assertFalse(SpeedTest.isValidProviderHost("2606:4700::1111]:443"))
        assertFalse(SpeedTest.isValidProviderHost("[example.com]:443"))
        assertFalse(SpeedTest.isValidProviderHost("[203.0.113.7]:443"))
        assertFalse(SpeedTest.isValidProviderHost("example.com:0"))
        assertFalse(SpeedTest.isValidProviderHost("example.com:65536"))
        assertFalse(SpeedTest.isValidProviderHost("example.com:abc"))
        assertFalse(SpeedTest.isValidProviderHost("example.com:"))
        assertFalse(SpeedTest.isValidProviderHost("user@example.com"))
        assertFalse(SpeedTest.isValidProviderHost("example.com/path"))
        assertFalse(SpeedTest.isValidProviderHost("fe80::1%eth0"))
    }

    @Test
    fun providerHostForUrlBracketsBareIpv6Only() {
        assertEquals(
            "[2606:4700:4700::1111]",
            SpeedTest.providerHostForUrl("2606:4700:4700::1111"),
        )
        assertEquals(
            "[2606:4700:4700::1111]:8080",
            SpeedTest.providerHostForUrl("[2606:4700:4700::1111]:8080"),
        )
        assertEquals(
            "speedtest.example.com:8080",
            SpeedTest.providerHostForUrl("speedtest.example.com:8080"),
        )
        assertEquals("203.0.113.7", SpeedTest.providerHostForUrl("203.0.113.7"))
    }

    @Test
    fun socksRequestCarriesIpv6LiteralAsAddressType04() {
        // The builder SpeedTest.Conn dials with: an unbracketed
        // IPv6 literal, the shape URI.host hands it, must not
        // ride as a domain name (0x03) the exit would resolve.
        val v6 = ConfigTester.socksConnectRequest("2606:4700:4700::1111", 443)
        assertEquals(0x04, v6[3].toInt())
        assertEquals(4 + 16 + 2, v6.size)
        val v4 = ConfigTester.socksConnectRequest("203.0.113.7", 443)
        assertEquals(0x01, v4[3].toInt())
        val domain = ConfigTester.socksConnectRequest("speedtest.example.com", 443)
        assertEquals(0x03, domain[3].toInt())
    }

    @Test
    fun fallbackOrderIsChosenFirstThenOthersOnce() {
        assertEquals(
            listOf(
                SpeedTest.Provider.APPLE,
                SpeedTest.Provider.CLOUDFLARE,
                SpeedTest.Provider.SPEEDTEST,
            ),
            SpeedTest.providerFallbackOrder(SpeedTest.Provider.APPLE),
        )
        assertEquals(
            listOf(
                SpeedTest.Provider.CLOUDFLARE,
                SpeedTest.Provider.APPLE,
                SpeedTest.Provider.SPEEDTEST,
            ),
            SpeedTest.providerFallbackOrder(SpeedTest.Provider.CLOUDFLARE),
        )
        assertEquals(
            listOf(
                SpeedTest.Provider.SPEEDTEST,
                SpeedTest.Provider.APPLE,
                SpeedTest.Provider.CLOUDFLARE,
            ),
            SpeedTest.providerFallbackOrder(SpeedTest.Provider.SPEEDTEST),
        )
    }
}
