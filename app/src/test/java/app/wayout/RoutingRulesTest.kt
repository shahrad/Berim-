// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.RoutingRules
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Domestic (Iran) bypass switch in the routing preset:
 * on keeps the two Iran direct rules, off drops exactly
 * those two while the rest of the preset and the
 * rebinding guard stand in the same order.
 */
class RoutingRulesTest {

    private fun domains(rule: JsonObject): List<String> =
        rule["domain"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    private fun ips(rule: JsonObject): List<String> =
        rule["ip"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    private fun outbound(rule: JsonObject): String =
        rule["outboundTag"]!!.jsonPrimitive.content

    @Test
    fun domesticBypassOnKeepsIranRules() {
        val rules = RoutingRules.buildRules(bypassDomestic = true)
            .map { it.jsonObject }
        // The default is the old preset whole.
        assertEquals(
            RoutingRules.buildRules().toString(),
            RoutingRules.buildRules(bypassDomestic = true).toString(),
        )
        val iranDomain = rules.single { "domain:ir" in domains(it) }
        assertEquals(
            listOf("domain:ir", "geosite:category-ir"),
            domains(iranDomain),
        )
        assertEquals("direct", outbound(iranDomain))
        val iranIp = rules.single { "geoip:ir" in ips(it) }
        assertEquals(listOf("geoip:ir"), ips(iranIp))
        assertEquals("direct", outbound(iranIp))
        assertTrue("domain:ir" in RoutingRules.directDomains())
        assertTrue(
            "geosite:category-ir" in RoutingRules.directDomains(),
        )
    }

    @Test
    fun domesticBypassOffDropsOnlyIranRules() {
        val on = RoutingRules.buildRules(bypassDomestic = true)
            .map { it.jsonObject }
        val off = RoutingRules.buildRules(bypassDomestic = false)
            .map { it.jsonObject }
        assertEquals(on.size - 2, off.size)
        for (rule in off) {
            assertFalse("domain:ir" in domains(rule))
            assertFalse("geosite:category-ir" in domains(rule))
            assertFalse("geoip:ir" in ips(rule))
        }
        // Everything else stands: the blocks, the private
        // direct roads and BitTorrent.
        assertTrue(
            off.any {
                outbound(it) == "block" &&
                    it["port"]?.jsonPrimitive?.content == "443" &&
                    it["network"]?.jsonPrimitive?.content == "udp"
            },
        )
        assertTrue(
            off.any {
                outbound(it) == "block" &&
                    "geosite:category-ads-all" in domains(it)
            },
        )
        assertTrue(
            off.any {
                outbound(it) == "direct" &&
                    "geosite:private" in domains(it)
            },
        )
        assertTrue(
            off.any {
                outbound(it) == "direct" &&
                    "ext:geoip-only-cn-private.dat:private" in ips(it)
            },
        )
        assertTrue(
            off.any {
                outbound(it) == "direct" &&
                    it["protocol"]?.jsonArray
                        ?.map { p -> p.jsonPrimitive.content } ==
                        listOf("bittorrent")
            },
        )
        // DNS scope follows the same switch.
        val scopes = RoutingRules.directDomains(bypassDomestic = false)
        assertFalse("domain:ir" in scopes)
        assertFalse("geosite:category-ir" in scopes)
        assertTrue("geosite:private" in scopes)
        assertFalse("domain:local" in scopes)
    }

    @Test
    fun domesticBypassOffKeepsRebindingGuard() {
        val off = RoutingRules.buildRules(bypassDomestic = false)
            .map { it.jsonObject }
        val guardIndex = off.indexOfFirst {
            outbound(it) == "block" && domains(it) == listOf("regexp:.+")
        }
        assertTrue(guardIndex >= 0)
        val guardIps = ips(off[guardIndex])
        // An Iran name dialing private or reserved space
        // meets this guard now that its direct exemption
        // is gone: blocked, never direct.
        for (cidr in listOf(
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
            "127.0.0.0/8", "fc00::/7",
        )) {
            assertTrue(cidr, cidr in guardIps)
        }
        assertEquals(
            listOf("socks"),
            off[guardIndex]["inboundTag"]!!.jsonArray
                .map { it.jsonPrimitive.content },
        )
        // Order holds: private-scope exemption ahead of
        // the guard, LAN-IP and BitTorrent direct behind.
        val privateScope = off.indexOfFirst {
            "domain:local" in domains(it)
        }
        val lanIp = off.indexOfFirst {
            "ext:geoip-only-cn-private.dat:private" in ips(it)
        }
        val bittorrent = off.indexOfFirst {
            it["protocol"]?.jsonArray
                ?.map { p -> p.jsonPrimitive.content } ==
                listOf("bittorrent")
        }
        assertTrue(privateScope in 0 until guardIndex)
        assertTrue(lanIp > guardIndex)
        assertTrue(bittorrent > guardIndex)
    }
}
