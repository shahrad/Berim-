// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.NetworkTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkToolsTest {

    // ---- DNS wire format ----

    /** Hand-built response: question example.com A, one answer via pointer. */
    private fun dnsResponse(
        id: Int = 0x1234,
        rcode: Int = 0,
        answerIp: String? = "93.184.216.34",
    ): ByteArray {
        val out = mutableListOf<Byte>()
        fun u16(v: Int) {
            out += ((v shr 8) and 0xFF).toByte(); out += (v and 0xFF).toByte()
        }
        u16(id)
        u16(0x8180 or rcode) // QR + RD + RA + rcode
        u16(1) // qd
        u16(if (answerIp == null) 0 else 1) // an
        u16(0); u16(0)
        // question: example.com A IN
        out += 7; out += "example".toByteArray().toList()
        out += 3; out += "com".toByteArray().toList()
        out += 0
        u16(1); u16(1)
        if (answerIp != null) {
            out += 0xC0.toByte(); out += 0x0C // pointer to question name
            u16(1); u16(1) // A IN
            u16(0); u16(300) // TTL
            u16(4)
            answerIp.split('.').forEach { out += it.toInt().toByte() }
        }
        return out.toByteArray()
    }

    @Test
    fun buildsDnsQuery() {
        val q = NetworkTools.buildDnsQuery(0x00AB, "example.com")
        assertEquals(0x00, q[0].toInt())
        assertEquals(0xAB, q[1].toInt() and 0xFF)
        assertEquals(0x01, q[2].toInt()) // RD
        assertEquals(1, q[5].toInt()) // qdcount
        // labels
        assertEquals(7, q[12].toInt())
        assertEquals("example", String(q, 13, 7, Charsets.US_ASCII))
        assertEquals(0, q[12 + 8 + 4].toInt()) // root label
    }

    @Test
    fun parsesDnsAnswerWithCompression() {
        val r = NetworkTools.parseDnsResponse(dnsResponse(), expectedId = 0x1234)
        assertNotNull(r)
        assertEquals(0, r!!.rcode)
        assertEquals(listOf("93.184.216.34"), r.addresses)
        assertTrue(NetworkTools.isCorrectPublicAnswer(r))
        assertFalse(NetworkTools.looksTampered(r))
    }

    @Test
    fun rejectsMismatchedIdAndGarbage() {
        assertNull(NetworkTools.parseDnsResponse(dnsResponse(), expectedId = 0x9999))
        assertNull(NetworkTools.parseDnsResponse(byteArrayOf(1, 2, 3)))
        assertNull(NetworkTools.parseDnsResponse(ByteArray(64))) // QR=0
        // Truncated answer must not parse as success.
        val full = dnsResponse()
        assertNull(NetworkTools.parseDnsResponse(full.copyOf(full.size - 2)))
    }

    @Test
    fun nxdomainAndTamperedAnswersAreDetected() {
        val nx = NetworkTools.parseDnsResponse(
            dnsResponse(rcode = NetworkTools.DNS_RCODE_NXDOMAIN, answerIp = null),
        )
        assertNotNull(nx)
        assertEquals(NetworkTools.DNS_RCODE_NXDOMAIN, nx!!.rcode)
        assertFalse(NetworkTools.isCorrectPublicAnswer(nx))

        // Filtering middleboxes famously answer with 10.10.34.x.
        val forged = NetworkTools.parseDnsResponse(dnsResponse(answerIp = "10.10.34.36"))!!
        assertTrue(NetworkTools.looksTampered(forged))
        assertFalse(NetworkTools.isCorrectPublicAnswer(forged))
    }

    // ---- IP helpers ----

    @Test
    fun ipv4ParsingAndPublicCheck() {
        assertNotNull(NetworkTools.parseIpv4("104.16.0.1"))
        assertNull(NetworkTools.parseIpv4("104.16.0.256"))
        assertNull(NetworkTools.parseIpv4("104.16.1"))
        assertNull(NetworkTools.parseIpv4("example.com"))
        assertNull(NetworkTools.parseIpv4("010.0.0.1"))
        assertTrue(NetworkTools.isPublicIpv4("1.1.1.1"))
        assertFalse(NetworkTools.isPublicIpv4("192.168.1.1"))
        assertFalse(NetworkTools.isPublicIpv4("10.10.34.36"))
        assertFalse(NetworkTools.isPublicIpv4("100.64.0.1"))
        assertEquals("104.16.0.1", NetworkTools.ipv4ToString(NetworkTools.parseIpv4("104.16.0.1")!!))
    }

    @Test
    fun cloudflareRanges() {
        assertTrue(NetworkTools.isCloudflareIp("104.16.5.5"))
        assertTrue(NetworkTools.isCloudflareIp("172.64.1.1"))
        assertTrue(NetworkTools.isCloudflareIp("162.159.1.1"))
        assertFalse(NetworkTools.isCloudflareIp("8.8.8.8"))
        assertFalse(NetworkTools.isCloudflareIp("104.32.0.1")) // just outside 104.16.0.0/13+104.24.0.0/14
        assertFalse(NetworkTools.isCloudflareIp("not-an-ip"))
    }

    @Test
    fun cleanIpSamplingIsBoundedDistinctAndInRange() {
        val a = NetworkTools.sampleCleanIpCandidates(count = 96, seed = 42)
        val b = NetworkTools.sampleCleanIpCandidates(count = 96, seed = 42)
        assertEquals(a, b) // deterministic per seed
        assertEquals(96, a.size)
        assertEquals(96, a.toSet().size)
        assertTrue(a.all { NetworkTools.isCloudflareIp(it) })
        // Spread across ranges, not one block.
        assertTrue(a.map { it.substringBefore('.') }.toSet().size >= 8)
        // Hard cap regardless of what the caller asks.
        assertEquals(
            NetworkTools.CLEAN_IP_MAX_CANDIDATES,
            NetworkTools.sampleCleanIpCandidates(count = 100_000, seed = 1).size,
        )
        assertTrue(NetworkTools.sampleCleanIpCandidates(count = 0, seed = 1).isEmpty())
    }

    // ---- Ranking (pure) ----

    @Test
    fun ranksDnsHealthyFirstByLatency() {
        fun result(ip: String, ok: Boolean, ms: Long?) = NetworkTools.DnsProbeResult(
            NetworkTools.PublicDns(ip, "X"), ok, ms, emptyList(),
            if (ok) NetworkTools.DnsProbeError.NONE else NetworkTools.DnsProbeError.TIMEOUT,
        )
        val ranked = NetworkTools.rankDnsResults(
            listOf(
                result("8.8.8.8", true, 120),
                result("9.9.9.9", false, null),
                result("1.1.1.1", true, 40),
            )
        )
        assertEquals(listOf("1.1.1.1", "8.8.8.8", "9.9.9.9"), ranked.map { it.server.address })
    }

    @Test
    fun ranksCleanIpsFastestTop10() {
        val results = (1..25).map { NetworkTools.CleanIpResult("104.16.0.$it", it * 10L, it * 20L) }
            .reversed()
        val top = NetworkTools.rankCleanIps(results)
        assertEquals(10, top.size)
        assertEquals(20L, top.first().tlsMs)
        assertTrue(top.zipWithNext().all { (a, b) -> a.tlsMs <= b.tlsMs })
    }

    @Test
    fun certSanMatching() {
        assertTrue(NetworkTools.certMatchesHost(listOf("www.cloudflare.com"), "www.cloudflare.com"))
        assertTrue(NetworkTools.certMatchesHost(listOf("*.cloudflare.com"), "www.cloudflare.com"))
        assertFalse(NetworkTools.certMatchesHost(listOf("*.cloudflare.com"), "a.b.cloudflare.com"))
        assertFalse(NetworkTools.certMatchesHost(listOf("*.cloudflare.com"), "cloudflare.com"))
        assertFalse(NetworkTools.certMatchesHost(listOf("evil.example"), "www.cloudflare.com"))
        assertFalse(NetworkTools.certMatchesHost(emptyList(), "www.cloudflare.com"))
    }

    // ---- Applying a clean IP ----

    private val cleanIp = "104.16.5.5" // inside 104.16.0.0/13
    private val uuid = "123e4567-e89b-12d3-a456-426614174000"

    @Test
    fun appliesCleanIpPreservingSniHostAndParams() {
        val link = "vless://$uuid@cdn.example.com:443" +
            "?encryption=none&security=tls&type=ws&sni=cdn.example.com" +
            "&host=cdn.example.com&path=%2Fws%3Fed%3D2048&fp=chrome#My%20Server"
        val result = NetworkTools.applyCleanIp(link, cleanIp)
        assertTrue(result is NetworkTools.CleanIpApplyResult.Applied)
        val applied = result as NetworkTools.CleanIpApplyResult.Applied
        assertEquals("cdn.example.com", applied.sni)
        assertEquals("cdn.example.com", applied.hostHeader)
        assertTrue(applied.newLink.startsWith("vless://$uuid@$cleanIp:443?"))
        // Every original parameter and the remark survive verbatim.
        assertTrue(applied.newLink.contains("sni=cdn.example.com"))
        assertTrue(applied.newLink.contains("host=cdn.example.com"))
        assertTrue(applied.newLink.contains("path=%2Fws%3Fed%3D2048"))
        assertTrue(applied.newLink.contains("fp=chrome"))
        assertTrue(applied.newLink.endsWith("#My%20Server"))
        assertFalse(applied.newLink.contains("@cdn.example.com"))
    }

    @Test
    fun fillsSniAndHostFromOriginalHostname() {
        val link = "vless://$uuid@cdn.example.com:8443?security=tls&type=grpc&serviceName=gun"
        val applied = NetworkTools.applyCleanIp(link, cleanIp)
            as NetworkTools.CleanIpApplyResult.Applied
        assertEquals("cdn.example.com", applied.sni)
        assertEquals("cdn.example.com", applied.hostHeader)
        assertTrue(applied.newLink.contains("sni=cdn.example.com"))
        assertTrue(applied.newLink.contains("host=cdn.example.com"))
        assertTrue(applied.newLink.contains("serviceName=gun"))
        assertTrue(applied.newLink.contains("@$cleanIp:8443"))
    }

    @Test
    fun appliesToTrojanWsConfig() {
        val link = "trojan://secretpass@cdn.example.com:443?security=tls&type=ws&sni=cdn.example.com&path=%2Ft"
        val applied = NetworkTools.applyCleanIp(link, cleanIp)
            as NetworkTools.CleanIpApplyResult.Applied
        assertTrue(applied.newLink.startsWith("trojan://secretpass@$cleanIp:443?"))
        assertTrue(applied.newLink.contains("sni=cdn.example.com"))
    }

    @Test
    fun rejectsRealityDirectConfigs() {
        // The exact shape Berim stores today: REALITY must never be
        // rewritten to a CDN edge address.
        val link = "vless://$uuid@example.com:443?encryption=none&security=reality" +
            "&sni=www.microsoft.com&fp=chrome" +
            "&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=0123abcd" +
            "&type=tcp&flow=xtls-rprx-vision#Test"
        val result = NetworkTools.applyCleanIp(link, cleanIp)
        assertEquals(
            NetworkTools.CleanIpApplyResult.Rejected(NetworkTools.CleanIpReject.REALITY_DIRECT),
            result,
        )

    }

    @Test
    fun rejectsUnsuitableConfigs() {
        fun reason(link: String, ip: String = cleanIp): NetworkTools.CleanIpReject =
            (NetworkTools.applyCleanIp(link, ip) as NetworkTools.CleanIpApplyResult.Rejected).reason

        // Raw TCP over TLS is not proxied by the CDN.
        assertEquals(
            NetworkTools.CleanIpReject.RAW_TCP_NOT_CDN,
            reason("vless://$uuid@cdn.example.com:443?security=tls&type=tcp&sni=cdn.example.com"),
        )
        // No TLS at all.
        assertEquals(
            NetworkTools.CleanIpReject.NO_TLS,
            reason("vless://$uuid@cdn.example.com:80?security=none&type=ws&host=cdn.example.com"),
        )
        // Port the CDN does not proxy.
        assertEquals(
            NetworkTools.CleanIpReject.PORT_NOT_CDN,
            reason("vless://$uuid@cdn.example.com:12345?security=tls&type=ws&sni=cdn.example.com"),
        )
        // Certificate verification disabled.
        assertEquals(
            NetworkTools.CleanIpReject.INSECURE,
            reason("vless://$uuid@cdn.example.com:443?security=tls&type=ws&sni=cdn.example.com&allowInsecure=1"),
        )
        // Already an IP and no SNI to route by.
        assertEquals(
            NetworkTools.CleanIpReject.MISSING_SNI,
            reason("vless://$uuid@104.20.1.1:443?security=tls&type=ws"),
        )
        // Chosen IP is not Cloudflare / not public.
        assertEquals(
            NetworkTools.CleanIpReject.NOT_CLOUDFLARE_IP,
            reason("vless://$uuid@cdn.example.com:443?security=tls&type=ws&sni=cdn.example.com", "8.8.8.8"),
        )
        assertEquals(
            NetworkTools.CleanIpReject.NOT_CLOUDFLARE_IP,
            reason("vless://$uuid@cdn.example.com:443?security=tls&type=ws&sni=cdn.example.com", "192.168.1.1"),
        )
        // Unknown scheme.
        assertEquals(
            NetworkTools.CleanIpReject.UNSUPPORTED_LINK,
            reason("vmess://whatever"),
        )
    }

    // ---- Recommendations (pure) ----

    private fun checks(vararg overrides: Pair<NetworkTools.CheckId, NetworkTools.CheckStatus>):
        List<NetworkTools.CheckResult> {
        val map = NetworkTools.CheckId.entries.associateWith { NetworkTools.CheckStatus.PASS }
            .toMutableMap()
        overrides.forEach { (id, status) -> map[id] = status }
        return map.map { (id, status) -> NetworkTools.CheckResult(id, status) }
    }

    @Test
    fun recommendationsFollowCheckOutcomes() {
        assertEquals(
            listOf(NetworkTools.Recommendation.ALL_GOOD),
            NetworkTools.recommend(checks()),
        )
        // IPv6 missing alone is informational, still "all good".
        assertEquals(
            listOf(
                NetworkTools.Recommendation.ALL_GOOD,
                NetworkTools.Recommendation.IPV6_UNAVAILABLE,
            ),
            NetworkTools.recommend(
                checks(NetworkTools.CheckId.IPV6 to NetworkTools.CheckStatus.WARN)
            ),
        )
        // UDP/53 dead but TCP fine -> TCP paths, not WireGuard.
        assertTrue(
            NetworkTools.Recommendation.UDP_BLOCKED_USE_TCP in NetworkTools.recommend(
                checks(NetworkTools.CheckId.DNS_UDP_PUBLIC to NetworkTools.CheckStatus.FAIL)
            )
        )
        // Forged NXDOMAIN -> tampered DNS warning.
        assertTrue(
            NetworkTools.Recommendation.DNS_TAMPERED in NetworkTools.recommend(
                checks(NetworkTools.CheckId.DNS_NXDOMAIN to NetworkTools.CheckStatus.FAIL)
            )
        )
        // System DNS broken, public DNS fine -> public-DNS verdict.
        assertTrue(
            NetworkTools.Recommendation.DNS_BROKEN_USE_PUBLIC in NetworkTools.recommend(
                checks(NetworkTools.CheckId.DNS_SYSTEM to NetworkTools.CheckStatus.FAIL)
            )
        )
        // TCP open, TLS cut -> SNI filtering suspected.
        assertTrue(
            NetworkTools.Recommendation.TLS_FILTERED in NetworkTools.recommend(
                checks(NetworkTools.CheckId.TLS_SNI to NetworkTools.CheckStatus.FAIL)
            )
        )
        // Nothing works -> no connectivity + heavy-filter verdict.
        val dead = NetworkTools.recommend(
            checks(
                NetworkTools.CheckId.TCP_HTTPS to NetworkTools.CheckStatus.FAIL,
                NetworkTools.CheckId.HTTPS_E2E to NetworkTools.CheckStatus.FAIL,
                NetworkTools.CheckId.TLS_SNI to NetworkTools.CheckStatus.FAIL,
            )
        )
        assertTrue(NetworkTools.Recommendation.NO_CONNECTIVITY in dead)
        assertTrue(NetworkTools.Recommendation.TCP_BLOCKED_HEAVY_FILTER in dead)
        assertFalse(NetworkTools.Recommendation.ALL_GOOD in dead)
    }
}
