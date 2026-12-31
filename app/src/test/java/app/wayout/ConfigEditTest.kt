// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Subscriptions
import app.wayout.proxy.ProxyLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Berim item 36: editing a config's name and address rewrites
 * only those two parts of the link; credential, transport and
 * parameters stand, and a malformed edit yields null so no
 * broken config can be stored.
 */
class ConfigEditTest {

    private val vless =
        "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443" +
            "?security=reality&sni=example.com#Old%20Name"

    @Test
    fun nameAndAddressChangeAndTheRestStands() {
        val edited = Subscriptions.editedRaw(
            vless, "New Name", "other.example.org:8443",
        )!!
        val parsed = ProxyLink.parse(edited)!!
        assertEquals("other.example.org", parsed.server)
        assertEquals(8443, parsed.port)
        assertEquals("New Name", parsed.name)
        assertTrue(edited.contains("security=reality"))
        assertTrue(edited.contains("123e4567-e89b-12d3-a456-426614174000"))
    }

    @Test
    fun addressWithoutPortKeepsTheOldPort() {
        val edited = Subscriptions.editedRaw(
            vless, "Name", "other.example.org",
        )!!
        assertEquals(443, ProxyLink.parse(edited)!!.port)
    }

    @Test
    fun bracketedIpv6AddressParses() {
        val edited = Subscriptions.editedRaw(
            vless, "Name", "[2001:db8::1]:8443",
        )!!
        val parsed = ProxyLink.parse(edited)!!
        assertEquals(8443, parsed.port)
        assertTrue(parsed.server.contains(':'))
    }

    @Test
    fun malformedEditsYieldNull() {
        assertNull(Subscriptions.editedRaw(vless, "", "example.org:443"))
        assertNull(Subscriptions.editedRaw(vless, "Name", ""))
        assertNull(Subscriptions.editedRaw(vless, "Name", "exa mple.org:443"))
        assertNull(Subscriptions.editedRaw(vless, "Name", "example.org:99999"))
        assertNull(Subscriptions.editedRaw(vless, "Name", "example.org:abc"))
        assertNull(Subscriptions.editedRaw("not a link", "Name", "example.org"))
    }

    @Test
    fun endpointTextBracketsIpv6() {
        assertEquals("example.org:443", Subscriptions.endpointText("example.org", 443))
        assertEquals("[2001:db8::1]:443", Subscriptions.endpointText("2001:db8::1", 443))
    }
}
