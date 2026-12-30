// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Berim fork addition: network tools carried over from the
// first Berim app, adapted to this codebase (blocking calls
// on caller-owned threads, no coroutines, recommendations
// worded for the WARP-entry-plus-exit chain).
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Settings network tools: diagnostics with recommendations, a polite
 * clean-IP (Cloudflare edge) scan, and a public-DNS scanner/ranker.
 *
 * Rules kept here:
 * - Everything runs on the phone's current network, no root, and no
 *   personal data is sent anywhere: probes only ask well-known public
 *   endpoints about well-known public names.
 * - Scans are bounded (hard caps on candidates and concurrency, short
 *   socket timeouts) so the user's network is never saturated.
 * - Nothing is reported as working without a real, validated reply
 *   (DNS answers are parsed and checked, TLS handshakes complete and
 *   the certificate is matched against the SNI we sent).
 * - The pure logic (DNS wire format, IP/CIDR math, clean-IP config
 *   rewriting, ranking, recommendations) has no Android dependencies
 *   and is covered by unit tests. Every scan here is blocking and
 *   bounded; callers run it on a background thread, the same road
 *   the rest of this app takes (no coroutines). Progress callbacks
 *   fire on worker threads; the UI posts them to the main thread.
 */
object NetworkTools {

    // ------------------------------------------------------------------
    // IPv4 helpers (pure)
    // ------------------------------------------------------------------

    /** Parse a dotted-quad IPv4 literal, or null. No DNS lookup is done. */
    fun parseIpv4(text: String): Long? {
        val parts = text.trim().split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            if (part.length > 1 && part[0] == '0') return null // no octal-looking forms
            val n = part.toInt()
            if (n > 255) return null
            value = (value shl 8) or n.toLong()
        }
        return value
    }

    fun ipv4ToString(value: Long): String =
        "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}." +
            "${(value shr 8) and 0xFF}.${value and 0xFF}"

    fun isIpv4Literal(text: String): Boolean = parseIpv4(text) != null

    /**
     * Private / reserved / otherwise non-routable IPv4. A public name
     * resolving to one of these means the answer was tampered with
     * (filtering middleboxes in Iran famously answer with 10.10.34.x).
     */
    fun isPrivateOrReservedIpv4(value: Long): Boolean {
        val a = (value shr 24) and 0xFF
        val b = (value shr 16) and 0xFF
        return a == 0L || a == 10L || a == 127L ||
            (a == 100L && b in 64..127) ||          // CGNAT shared space
            (a == 169L && b == 254L) ||             // link-local
            (a == 172L && b in 16..31) ||
            (a == 192L && b == 0L) ||               // 192.0.0.0/24 + TEST-NET-1-ish
            (a == 192L && b == 88L) ||              // 6to4 relay anycast (deprecated)
            (a == 192L && b == 168L) ||
            (a == 198L && (b == 18L || b == 19L)) || // benchmarking
            (a == 198L && b == 51L) ||              // TEST-NET-2
            (a == 203L && b == 0L) ||               // TEST-NET-3
            a >= 224L                               // multicast + reserved
    }

    fun isPublicIpv4(text: String): Boolean {
        val v = parseIpv4(text) ?: return false
        return !isPrivateOrReservedIpv4(v)
    }

    data class Cidr(val base: Long, val prefix: Int) {
        val size: Long get() = 1L shl (32 - prefix)
        fun contains(value: Long): Boolean {
            val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
            return (value and mask) == (base and mask)
        }
        override fun toString(): String = "${ipv4ToString(base)}/$prefix"

        companion object {
            fun parse(text: String): Cidr? {
                val slash = text.indexOf('/')
                if (slash < 0) return null
                val base = parseIpv4(text.substring(0, slash)) ?: return null
                val prefix = text.substring(slash + 1).toIntOrNull() ?: return null
                if (prefix !in 0..32) return null
                return Cidr(base, prefix)
            }
        }
    }

    // ------------------------------------------------------------------
    // DNS wire format (pure build/parse, no library)
    // ------------------------------------------------------------------

    const val DNS_TYPE_A = 1
    const val DNS_TYPE_CNAME = 5
    const val DNS_TYPE_AAAA = 28
    const val DNS_RCODE_NOERROR = 0
    const val DNS_RCODE_NXDOMAIN = 3

    data class DnsResponse(
        val id: Int,
        val rcode: Int,
        val truncated: Boolean,
        /** A answers as dotted quads, AAAA answers as IPv6 text. */
        val addresses: List<String>,
        val cnames: List<String>,
    )

    /** Build a one-question RD query. [hostname] must be a plain DNS name. */
    fun buildDnsQuery(id: Int, hostname: String, qtype: Int = DNS_TYPE_A): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write((v shr 8) and 0xFF); out.write(v and 0xFF)
        }
        u16(id and 0xFFFF)
        u16(0x0100) // RD
        u16(1); u16(0); u16(0); u16(0)
        for (label in hostname.trim().trimEnd('.').split('.')) {
            require(label.isNotEmpty() && label.length <= 63) { "bad DNS label" }
            out.write(label.length)
            out.write(label.toByteArray(StandardCharsets.US_ASCII))
        }
        out.write(0)
        u16(qtype)
        u16(1) // IN
        return out.toByteArray()
    }

    /**
     * Parse a DNS response. Returns null for anything malformed, not a
     * response (QR=0), or with a mismatched id when [expectedId] >= 0.
     * Compression pointers are followed with a jump cap so a hostile or
     * broken packet cannot loop forever.
     */
    fun parseDnsResponse(bytes: ByteArray, length: Int = bytes.size, expectedId: Int = -1): DnsResponse? {
        if (length < 12 || length > bytes.size) return null
        fun u16(off: Int): Int = ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
        val id = u16(0)
        if (expectedId >= 0 && id != (expectedId and 0xFFFF)) return null
        val flags = u16(2)
        if (flags and 0x8000 == 0) return null // not a response
        val rcode = flags and 0x000F
        val truncated = flags and 0x0200 != 0
        val qd = u16(4); val an = u16(6)
        var pos = 12

        // Skip the question section.
        repeat(qd) {
            pos = skipName(bytes, length, pos) ?: return null
            if (pos + 4 > length) return null
            pos += 4
        }

        val addresses = mutableListOf<String>()
        val cnames = mutableListOf<String>()
        repeat(an) {
            pos = skipName(bytes, length, pos) ?: return null
            if (pos + 10 > length) return null
            val type = u16(pos)
            val rdLength = u16(pos + 8)
            val rdata = pos + 10
            if (rdata + rdLength > length) return null
            when (type) {
                DNS_TYPE_A -> if (rdLength == 4) {
                    addresses += (0..3).joinToString(".") { (bytes[rdata + it].toInt() and 0xFF).toString() }
                }
                DNS_TYPE_AAAA -> if (rdLength == 16) {
                    val raw = bytes.copyOfRange(rdata, rdata + 16)
                    addresses += try {
                        InetAddress.getByAddress(raw).hostAddress ?: ""
                    } catch (e: Exception) {
                        ""
                    }
                }
                DNS_TYPE_CNAME -> readName(bytes, length, rdata)?.let { cnames += it }
            }
            pos = rdata + rdLength
        }
        return DnsResponse(id, rcode, truncated, addresses.filter { it.isNotEmpty() }, cnames)
    }

    /** Offset just past the name at [pos] (pointer counts as 2 bytes), or null if malformed. */
    private fun skipName(bytes: ByteArray, length: Int, pos: Int): Int? {
        var p = pos
        var jumps = 0
        while (true) {
            if (p >= length) return null
            val len = bytes[p].toInt() and 0xFF
            when {
                len == 0 -> return p + 1
                len and 0xC0 == 0xC0 -> {
                    if (p + 1 >= length) return null
                    if (jumps == 0) {
                        // First pointer: the name ends after these 2 bytes,
                        // but validate the target chain terminates.
                        var target = ((len and 0x3F) shl 8) or (bytes[p + 1].toInt() and 0xFF)
                        var guard = 0
                        while (true) {
                            if (target >= length || guard++ > 32) return null
                            val l = bytes[target].toInt() and 0xFF
                            if (l == 0) break
                            if (l and 0xC0 == 0xC0) {
                                if (target + 1 >= length) return null
                                target = ((l and 0x3F) shl 8) or (bytes[target + 1].toInt() and 0xFF)
                            } else if (l and 0xC0 == 0) {
                                target += 1 + l
                            } else return null
                        }
                        return p + 2
                    }
                    return p + 2
                }
                len and 0xC0 == 0 -> {
                    p += 1 + len
                    if (p > length) return null
                }
                else -> return null
            }
            if (++jumps > 64) return null
        }
    }

    private fun readName(bytes: ByteArray, length: Int, pos: Int): String? {
        val labels = mutableListOf<String>()
        var p = pos
        var guard = 0
        while (true) {
            if (p >= length || guard++ > 64) return null
            val len = bytes[p].toInt() and 0xFF
            when {
                len == 0 -> return labels.joinToString(".")
                len and 0xC0 == 0xC0 -> {
                    if (p + 1 >= length) return null
                    p = ((len and 0x3F) shl 8) or (bytes[p + 1].toInt() and 0xFF)
                }
                len and 0xC0 == 0 -> {
                    if (p + 1 + len > length) return null
                    labels += String(bytes, p + 1, len, StandardCharsets.US_ASCII)
                    p += 1 + len
                }
                else -> return null
            }
        }
    }

    /**
     * Is this answer believable for a public name? NOERROR, at least one
     * address, and every IPv4 answer public (a private/filter address
     * means the reply was forged or the resolver is lying).
     */
    fun isCorrectPublicAnswer(response: DnsResponse): Boolean {
        if (response.rcode != DNS_RCODE_NOERROR || response.truncated) return false
        val v4 = response.addresses.filter { isIpv4Literal(it) }
        if (v4.isEmpty()) return false
        return v4.all { isPublicIpv4(it) }
    }

    /** True when an answer contains a private/filter IPv4 (tamper sign). */
    fun looksTampered(response: DnsResponse): Boolean =
        response.addresses.any { isIpv4Literal(it) && !isPublicIpv4(it) }

    // ------------------------------------------------------------------
    // Public DNS scanning
    // ------------------------------------------------------------------

    data class PublicDns(val address: String, val name: String)

    /** Well-known public resolvers. Reachability is tested, never assumed. */
    val PUBLIC_DNS_SERVERS: List<PublicDns> = listOf(
        PublicDns("1.1.1.1", "Cloudflare"),
        PublicDns("1.0.0.1", "Cloudflare"),
        PublicDns("8.8.8.8", "Google"),
        PublicDns("8.8.4.4", "Google"),
        PublicDns("9.9.9.9", "Quad9"),
        PublicDns("149.112.112.112", "Quad9"),
        PublicDns("208.67.222.222", "OpenDNS"),
        PublicDns("208.67.220.220", "OpenDNS"),
        PublicDns("94.140.14.14", "AdGuard"),
        PublicDns("94.140.15.15", "AdGuard"),
        PublicDns("76.76.2.2", "Control D"),
        PublicDns("185.228.168.9", "CleanBrowsing"),
    )

    enum class DnsProbeError { NONE, TIMEOUT, NETWORK, BAD_RESPONSE, WRONG_ANSWER }

    data class DnsProbeResult(
        val server: PublicDns,
        val ok: Boolean,
        /** Best (minimum) round-trip of the successful queries, null if none. */
        val latencyMs: Long?,
        val answers: List<String>,
        val error: DnsProbeError,
    )

    /** Healthy first by latency; failures keep list order after them. Pure. */
    fun rankDnsResults(results: List<DnsProbeResult>): List<DnsProbeResult> =
        results.sortedWith(
            compareByDescending<DnsProbeResult> { it.ok }
                .thenBy { it.latencyMs ?: Long.MAX_VALUE }
        )

    private const val DNS_PROBE_NAME = "example.com"
    private const val DNS_TIMEOUT_MS = 2_000
    private const val DNS_ATTEMPTS = 2
    private const val DNS_CONCURRENCY = 6

    /** One real UDP/53 query. Returns (response, latencyMs) or throws. */
    private fun udpDnsQuery(serverIp: String, hostname: String, qtype: Int, timeoutMs: Int): Pair<DnsResponse, Long> {
        val id = Random().nextInt(0x10000)
        val query = buildDnsQuery(id, hostname, qtype)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val target = InetSocketAddress(InetAddress.getByName(serverIp), 53)
            socket.connect(target)
            val start = System.nanoTime()
            socket.send(DatagramPacket(query, query.size, target))
            val buffer = ByteArray(2048)
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet) // connected socket: only this server can reply
            val latency = (System.nanoTime() - start) / 1_000_000
            val response = parseDnsResponse(buffer, packet.length, expectedId = id)
                ?: throw IllegalStateException("unparsable DNS reply from $serverIp")
            return response to latency
        }
    }

    private fun probeDnsServer(server: PublicDns): DnsProbeResult {
        var best: Long? = null
        var answers: List<String> = emptyList()
        var error = DnsProbeError.NETWORK
        repeat(DNS_ATTEMPTS) {
            try {
                val (response, latency) = udpDnsQuery(server.address, DNS_PROBE_NAME, DNS_TYPE_A, DNS_TIMEOUT_MS)
                when {
                    isCorrectPublicAnswer(response) -> {
                        if (best == null || latency < best!!) best = latency
                        answers = response.addresses
                        error = DnsProbeError.NONE
                    }
                    looksTampered(response) || response.rcode == DNS_RCODE_NOERROR ->
                        if (error != DnsProbeError.NONE) error = DnsProbeError.WRONG_ANSWER
                    else -> if (error != DnsProbeError.NONE) error = DnsProbeError.BAD_RESPONSE
                }
            } catch (e: SocketTimeoutException) {
                if (error != DnsProbeError.NONE) error = DnsProbeError.TIMEOUT
            } catch (e: Exception) {
                if (error != DnsProbeError.NONE) error = DnsProbeError.NETWORK
            }
        }
        return DnsProbeResult(server, best != null, best, answers, if (best != null) DnsProbeError.NONE else error)
    }

    /**
     * Test every known public resolver with real UDP/53 queries and rank
     * the healthy ones by latency. Blocking; [onProgress] is called on
     * worker threads as (done, total). Ranking only: Berim deliberately
     * has no user-chosen DNS (the exit resolves foreign names), so this
     * finder never applies a resolver, it only shows and copies.
     */
    fun scanDnsServers(
        servers: List<PublicDns> = PUBLIC_DNS_SERVERS,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<DnsProbeResult> {
        val pool = Executors.newFixedThreadPool(DNS_CONCURRENCY)
        var done = 0
        try {
            val futures = servers.map { server ->
                pool.submit(Callable {
                    probeDnsServer(server).also {
                        val snapshot = synchronized(this@NetworkTools) { ++done }
                        onProgress(snapshot, servers.size)
                    }
                })
            }
            return rankDnsResults(futures.map { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }

    // ------------------------------------------------------------------
    // Clean IP (Cloudflare edge) scanning
    // ------------------------------------------------------------------

    /** Cloudflare's published IPv4 ranges (cloudflare.com/ips). */
    val CLOUDFLARE_IPV4_RANGES: List<Cidr> = listOf(
        "173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22",
        "103.31.4.0/22", "141.101.64.0/18", "108.162.192.0/18",
        "190.93.240.0/20", "188.114.96.0/20", "197.234.240.0/22",
        "198.41.128.0/17", "162.158.0.0/15", "104.16.0.0/13",
        "104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22",
    ).mapNotNull { Cidr.parse(it) }

    fun isCloudflareIp(ip: String): Boolean {
        val v = parseIpv4(ip) ?: return false
        return CLOUDFLARE_IPV4_RANGES.any { it.contains(v) }
    }

    const val CLEAN_IP_DEFAULT_CANDIDATES = 96
    const val CLEAN_IP_MAX_CANDIDATES = 192
    const val CLEAN_IP_TOP_N = 10
    private const val CLEAN_IP_CONCURRENCY = 12
    private const val CLEAN_IP_TCP_TIMEOUT_MS = 1_500
    private const val CLEAN_IP_TLS_TIMEOUT_MS = 2_500

    /** SNI used to prove a candidate really is a live Cloudflare edge. */
    const val CLEAN_IP_PROBE_SNI = "www.cloudflare.com"

    /**
     * Spread [count] candidate IPs across all Cloudflare ranges
     * (round-robin, random host part). Pure given [seed]; count is
     * hard-capped so a scan can never flood the network.
     */
    fun sampleCleanIpCandidates(
        count: Int = CLEAN_IP_DEFAULT_CANDIDATES,
        seed: Long = System.nanoTime(),
    ): List<String> {
        val wanted = count.coerceIn(0, CLEAN_IP_MAX_CANDIDATES)
        if (wanted == 0) return emptyList()
        val rng = Random(seed)
        val ranges = CLOUDFLARE_IPV4_RANGES.shuffled(kotlin.random.Random(seed))
        val picked = LinkedHashSet<Long>()
        var guard = 0
        while (picked.size < wanted && guard++ < wanted * 50) {
            val range = ranges[picked.size % ranges.size]
            // Avoid the network/broadcast-looking ends of each range.
            val offset = 1 + (rng.nextLong() and Long.MAX_VALUE) % (range.size - 2)
            picked += range.base + offset
        }
        return picked.map { ipv4ToString(it) }
    }

    data class CleanIpResult(
        val ip: String,
        val tcpMs: Long,
        /** Full TLS handshake time (connect + handshake), the ranking key. */
        val tlsMs: Long,
    )

    /** Fastest first, top [CLEAN_IP_TOP_N]. Pure. */
    fun rankCleanIps(results: List<CleanIpResult>, topN: Int = CLEAN_IP_TOP_N): List<CleanIpResult> =
        results.sortedBy { it.tlsMs }.take(topN.coerceAtLeast(0))

    /** Wildcard-aware match of certificate SAN dNSNames against [host]. Pure. */
    fun certMatchesHost(sanDnsNames: List<String>, host: String): Boolean {
        val h = host.lowercase()
        return sanDnsNames.any { san ->
            val s = san.lowercase()
            s == h || (s.startsWith("*.") && h.endsWith(s.substring(1)) &&
                h.count { it == '.' } == s.count { it == '.' })
        }
    }

    private fun certSanDnsNames(socket: SSLSocket): List<String> = try {
        val cert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
        cert?.subjectAlternativeNames
            ?.filter { it.size >= 2 && it[0] == 2 }
            ?.mapNotNull { it[1] as? String }
            ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * TCP connect + real TLS handshake with SNI [sni] to [ip]:443.
     * Returns (tcpMs, totalMs) only when the handshake completes AND the
     * certificate actually covers [sni] — a filtering middlebox answering
     * with its own certificate does not count as reachable.
     */
    private fun tlsProbe(ip: String, sni: String, tcpTimeoutMs: Int, tlsTimeoutMs: Int): Pair<Long, Long>? {
        val start = System.nanoTime()
        var tcpMs = -1L
        return try {
            val raw = Socket()
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), 443), tcpTimeoutMs)
            tcpMs = (System.nanoTime() - start) / 1_000_000
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(raw, ip, 443, true) as SSLSocket
            tls.soTimeout = tlsTimeoutMs
            tls.sslParameters = tls.sslParameters.apply {
                serverNames = listOf(SNIHostName(sni))
            }
            tls.use {
                it.startHandshake()
                if (!certMatchesHost(certSanDnsNames(it), sni)) return null
            }
            tcpMs to (System.nanoTime() - start) / 1_000_000
        } catch (e: Exception) {
            null
        }
    }

    private fun probeCleanIp(ip: String): CleanIpResult? {
        val (tcpMs, tlsMs) = tlsProbe(
            ip, CLEAN_IP_PROBE_SNI, CLEAN_IP_TCP_TIMEOUT_MS, CLEAN_IP_TLS_TIMEOUT_MS,
        ) ?: return null
        return CleanIpResult(ip, tcpMs, tlsMs)
    }

    /**
     * Scan a bounded sample of Cloudflare edge IPs on the current
     * network and return the [CLEAN_IP_TOP_N] fastest that completed a
     * verified TLS handshake. Blocking; progress via [onProgress] on
     * worker threads.
     */
    fun scanCleanIps(
        candidateCount: Int = CLEAN_IP_DEFAULT_CANDIDATES,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<CleanIpResult> {
        val candidates = sampleCleanIpCandidates(candidateCount)
        val pool = Executors.newFixedThreadPool(CLEAN_IP_CONCURRENCY)
        var done = 0
        try {
            val futures = candidates.map { ip ->
                pool.submit(Callable {
                    probeCleanIp(ip).also {
                        val snapshot = synchronized(this@NetworkTools) { ++done }
                        onProgress(snapshot, candidates.size)
                    }
                })
            }
            return rankCleanIps(futures.mapNotNull { it.get() })
        } finally {
            pool.shutdownNow()
        }
    }

    // ------------------------------------------------------------------
    // Applying a clean IP to a config (pure)
    // ------------------------------------------------------------------

    enum class CleanIpReject {
        /** Not a vless:// or trojan:// link we understand. */
        UNSUPPORTED_LINK,
        /** The chosen IP is not a public Cloudflare edge address. */
        NOT_CLOUDFLARE_IP,
        /** REALITY is a direct-to-server protocol; a CDN edge cannot forward it. */
        REALITY_DIRECT,
        /** No TLS: a CDN edge speaks TLS, and plaintext would leak everything. */
        NO_TLS,
        /** Raw TCP transport is not proxied by the CDN (needs ws/grpc/...). */
        RAW_TCP_NOT_CDN,
        /** Port is not one the CDN proxies for HTTPS. */
        PORT_NOT_CDN,
        /** No SNI and the host is already an IP, so routing info would be lost. */
        MISSING_SNI,
        /** Config disables certificate verification; refuse to bless that. */
        INSECURE,
    }

    sealed interface CleanIpApplyResult {
        data class Applied(val newLink: String, val sni: String, val hostHeader: String?) : CleanIpApplyResult
        data class Rejected(val reason: CleanIpReject) : CleanIpApplyResult
    }

    /** Transports Cloudflare's HTTP proxy can carry. */
    private val CDN_TRANSPORTS = setOf("ws", "grpc", "httpupgrade", "xhttp", "splithttp")

    /** HTTPS ports Cloudflare proxies. */
    private val CDN_HTTPS_PORTS = setOf(443, 2053, 2083, 2087, 2096, 8443)

    /**
     * Rewrite a CDN-fronted config link to dial [cleanIp] instead of its
     * (possibly filtered) hostname, preserving SNI, Host header, path,
     * credentials and every other parameter verbatim. When SNI/Host are
     * absent they are filled from the original hostname before it is
     * replaced — that is what lets the edge route to the right site.
     *
     * Anything that is not technically CDN-frontable is rejected with a
     * reason instead of being silently broken: REALITY configs (the
     * built-in list's shape) are direct-to-server and a Cloudflare
     * IP cannot stand in for their server.
     */
    fun applyCleanIp(link: String, cleanIp: String): CleanIpApplyResult {
        if (!isPublicIpv4(cleanIp) || !isCloudflareIp(cleanIp)) {
            return CleanIpApplyResult.Rejected(CleanIpReject.NOT_CLOUDFLARE_IP)
        }
        val trimmed = link.trim()
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return CleanIpApplyResult.Rejected(CleanIpReject.UNSUPPORTED_LINK)
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (scheme != "vless" && scheme != "trojan") {
            return CleanIpApplyResult.Rejected(CleanIpReject.UNSUPPORTED_LINK)
        }
        val rest = trimmed.substring(schemeEnd + 3)
        val hashIdx = rest.indexOf('#')
        val fragment = if (hashIdx >= 0) rest.substring(hashIdx) else ""
        val main = if (hashIdx >= 0) rest.substring(0, hashIdx) else rest
        val qIdx = main.indexOf('?')
        val authority = if (qIdx >= 0) main.substring(0, qIdx) else main
        val rawQuery = if (qIdx >= 0) main.substring(qIdx + 1) else ""

        val atIdx = authority.lastIndexOf('@')
        if (atIdx <= 0) return CleanIpApplyResult.Rejected(CleanIpReject.UNSUPPORTED_LINK)
        val userInfo = authority.substring(0, atIdx)
        val hostPort = authority.substring(atIdx + 1)
        val (host, port) = splitHostPort(hostPort)
            ?: return CleanIpApplyResult.Rejected(CleanIpReject.UNSUPPORTED_LINK)
        if (port !in 1..65535) return CleanIpApplyResult.Rejected(CleanIpReject.UNSUPPORTED_LINK)

        // Ordered query pairs, kept verbatim unless we must add sni/host.
        val pairs = rawQuery.split('&').filter { it.isNotEmpty() }.map { pair ->
            val eq = pair.indexOf('=')
            if (eq < 0) pair to "" else pair.substring(0, eq) to pair.substring(eq + 1)
        }.toMutableList()
        fun param(name: String): String? =
            pairs.firstOrNull { it.first.equals(name, ignoreCase = true) }
                ?.second?.let { urlDecode(it) }?.takeIf { it.isNotBlank() }

        if (param("insecure") == "1" || param("allowInsecure") == "1") {
            return CleanIpApplyResult.Rejected(CleanIpReject.INSECURE)
        }
        when (param("security")?.lowercase()) {
            "reality" -> return CleanIpApplyResult.Rejected(CleanIpReject.REALITY_DIRECT)
            "tls" -> Unit
            else -> return CleanIpApplyResult.Rejected(CleanIpReject.NO_TLS)
        }
        val transport = (param("type") ?: param("network") ?: "tcp").lowercase()
        if (transport !in CDN_TRANSPORTS) {
            return CleanIpApplyResult.Rejected(CleanIpReject.RAW_TCP_NOT_CDN)
        }
        if (port !in CDN_HTTPS_PORTS) {
            return CleanIpApplyResult.Rejected(CleanIpReject.PORT_NOT_CDN)
        }

        val hostIsIp = isIpv4Literal(host) || host.contains(':')
        var sni = param("sni") ?: param("peer")
        if (sni == null) {
            if (hostIsIp) return CleanIpApplyResult.Rejected(CleanIpReject.MISSING_SNI)
            sni = host.lowercase()
            pairs += "sni" to urlEncode(sni)
        }
        var hostHeader = param("host")
        if (hostHeader == null && !hostIsIp) {
            hostHeader = host.lowercase()
            pairs += "host" to urlEncode(hostHeader)
        }

        val query = pairs.joinToString("&") { "${it.first}=${it.second}" }
        val newLink = buildString {
            append(scheme).append("://").append(userInfo).append('@')
            append(cleanIp).append(':').append(port)
            if (query.isNotEmpty()) append('?').append(query)
            append(fragment)
        }
        return CleanIpApplyResult.Applied(newLink, sni.lowercase(), hostHeader?.lowercase())
    }

    /**
     * Why a clean IP cannot simply be applied inside Berim: the
     * built-in list and most saved exits are direct-to-server
     * configs (REALITY and friends) chained behind the WARP entry,
     * and a Cloudflare edge cannot stand in for their server. The
     * tools panel therefore offers scan, ranking and copy only;
     * [applyCleanIp] stays for the one shape it can honestly
     * rewrite (a CDN-fronted TLS config link the user pastes
     * elsewhere), and its rejection reasons are the explanation.
     */

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val hp = urlDecode(hostPort)
        return if (hp.startsWith("[")) {
            val end = hp.indexOf(']')
            if (end < 0 || end + 1 >= hp.length || hp[end + 1] != ':') return null
            val port = hp.substring(end + 2).toIntOrNull() ?: return null
            hp.substring(1, end) to port
        } else {
            val idx = hp.lastIndexOf(':')
            if (idx <= 0) return null
            val port = hp.substring(idx + 1).toIntOrNull() ?: return null
            hp.substring(0, idx) to port
        }
    }

    private fun urlDecode(s: String): String =
        try { URLDecoder.decode(s, StandardCharsets.UTF_8.name()) } catch (e: Exception) { s }

    private fun urlEncode(s: String): String =
        URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")

    // ------------------------------------------------------------------
    // Network diagnostics
    // ------------------------------------------------------------------

    enum class CheckId {
        /** System resolver answers a public name with a believable address. */
        DNS_SYSTEM,
        /** Direct UDP/53 to public resolvers answers correctly. */
        DNS_UDP_PUBLIC,
        /** A name that must not exist really gets NXDOMAIN (no wildcard forgery). */
        DNS_NXDOMAIN,
        /** Plain TCP to well-known HTTPS endpoints (by IP, no DNS needed). */
        TCP_HTTPS,
        /** TLS handshake + certificate matches the SNI (no MITM/filter cert). */
        TLS_SNI,
        /** Real HTTPS request end-to-end (generate_204). */
        HTTPS_E2E,
        /** IPv6 reachability (informational). */
        IPV6,
    }

    enum class CheckStatus { PASS, WARN, FAIL }

    data class CheckResult(
        val id: CheckId,
        val status: CheckStatus,
        val latencyMs: Long? = null,
        /** Technical LTR detail (host/IP/error), safe to show in both languages. */
        val detail: String = "",
    )

    enum class Recommendation {
        ALL_GOOD,
        /** UDP/53 unreachable: the MASQUE HTTP/2 (TCP) entry road matters. */
        UDP_BLOCKED_USE_TCP,
        /** System DNS broken but public DNS works: in-tunnel resolution saves you. */
        DNS_BROKEN_USE_PUBLIC,
        /** Answers look forged: never trust direct answers; the chain resolves. */
        DNS_TAMPERED,
        /** TCP connects but TLS fails: SNI filtering suspected; the entry chain hides it. */
        TLS_FILTERED,
        /** Even plain TCP fails: the network may be heavily filtered. */
        TCP_BLOCKED_HEAVY_FILTER,
        NO_CONNECTIVITY,
        IPV6_UNAVAILABLE,
    }

    data class DiagnosticsReport(
        val checks: List<CheckResult>,
        val recommendations: List<Recommendation>,
    )

    /** Pure recommendation logic over check outcomes. */
    fun recommend(checks: List<CheckResult>): List<Recommendation> {
        fun status(id: CheckId): CheckStatus? = checks.firstOrNull { it.id == id }?.status
        val out = mutableListOf<Recommendation>()
        val tcp = status(CheckId.TCP_HTTPS)
        val tls = status(CheckId.TLS_SNI)
        val https = status(CheckId.HTTPS_E2E)
        val dnsSystem = status(CheckId.DNS_SYSTEM)
        val dnsUdp = status(CheckId.DNS_UDP_PUBLIC)
        val nx = status(CheckId.DNS_NXDOMAIN)

        if (tcp == CheckStatus.FAIL && https == CheckStatus.FAIL) {
            out += Recommendation.NO_CONNECTIVITY
            out += Recommendation.TCP_BLOCKED_HEAVY_FILTER
        } else if (tcp == CheckStatus.FAIL) {
            out += Recommendation.TCP_BLOCKED_HEAVY_FILTER
        }
        if (tcp == CheckStatus.PASS && (tls == CheckStatus.FAIL)) {
            out += Recommendation.TLS_FILTERED
        }
        if (nx == CheckStatus.FAIL) {
            // Wildcard/forged answers for names that must not exist.
            out += Recommendation.DNS_TAMPERED
        }
        if (dnsSystem != CheckStatus.PASS && dnsUdp == CheckStatus.PASS &&
            Recommendation.DNS_TAMPERED !in out
        ) {
            out += Recommendation.DNS_BROKEN_USE_PUBLIC
        }
        if (dnsUdp == CheckStatus.FAIL && tcp == CheckStatus.PASS) {
            out += Recommendation.UDP_BLOCKED_USE_TCP
        }
        if (status(CheckId.IPV6) == CheckStatus.WARN) {
            out += Recommendation.IPV6_UNAVAILABLE
        }
        if (out.isEmpty() || out == listOf(Recommendation.IPV6_UNAVAILABLE)) {
            out.add(0, Recommendation.ALL_GOOD)
        }
        return out
    }

    private const val DIAG_TIMEOUT_MS = 3_000

    private fun checkSystemDns(): CheckResult {
        val start = System.nanoTime()
        return try {
            val addresses = InetAddress.getAllByName(DNS_PROBE_NAME)
                .mapNotNull { it.hostAddress }
            val ms = (System.nanoTime() - start) / 1_000_000
            val v4 = addresses.filter { isIpv4Literal(it) }
            when {
                v4.isEmpty() -> CheckResult(CheckId.DNS_SYSTEM, CheckStatus.FAIL, ms, "no A answer")
                v4.all { isPublicIpv4(it) } ->
                    CheckResult(CheckId.DNS_SYSTEM, CheckStatus.PASS, ms, v4.first())
                else -> CheckResult(CheckId.DNS_SYSTEM, CheckStatus.FAIL, ms, "suspicious: ${v4.first()}")
            }
        } catch (e: Exception) {
            CheckResult(CheckId.DNS_SYSTEM, CheckStatus.FAIL, null, e.javaClass.simpleName)
        }
    }

    private fun checkUdpPublicDns(): CheckResult {
        var lastError = "no reply"
        for (server in listOf("1.1.1.1", "8.8.8.8")) {
            try {
                val (response, latency) = udpDnsQuery(server, DNS_PROBE_NAME, DNS_TYPE_A, DIAG_TIMEOUT_MS)
                if (isCorrectPublicAnswer(response)) {
                    return CheckResult(CheckId.DNS_UDP_PUBLIC, CheckStatus.PASS, latency, server)
                }
                lastError = if (looksTampered(response)) "tampered answer from $server"
                else "bad answer from $server (rcode=${response.rcode})"
            } catch (e: Exception) {
                lastError = "$server: ${e.javaClass.simpleName}"
            }
        }
        return CheckResult(CheckId.DNS_UDP_PUBLIC, CheckStatus.FAIL, null, lastError)
    }

    private fun checkNxdomain(): CheckResult {
        // A random label under example.com must not exist; an A answer
        // here means wildcard forgery (common filtering behaviour).
        val label = "nx" + (Random().nextLong() and Long.MAX_VALUE).toString(36)
        val name = "$label.example.com"
        for (server in listOf("1.1.1.1", "8.8.8.8")) {
            try {
                val (response, latency) = udpDnsQuery(server, name, DNS_TYPE_A, DIAG_TIMEOUT_MS)
                return when {
                    response.rcode == DNS_RCODE_NXDOMAIN ->
                        CheckResult(CheckId.DNS_NXDOMAIN, CheckStatus.PASS, latency, server)
                    response.addresses.isNotEmpty() ->
                        CheckResult(
                            CheckId.DNS_NXDOMAIN, CheckStatus.FAIL, latency,
                            "wildcard answer ${response.addresses.first()}",
                        )
                    else -> CheckResult(
                        CheckId.DNS_NXDOMAIN, CheckStatus.WARN, latency,
                        "rcode=${response.rcode}",
                    )
                }
            } catch (e: Exception) {
                // Try the next resolver; if UDP is blocked entirely the
                // UDP check already reports that, so this stays WARN.
            }
        }
        return CheckResult(CheckId.DNS_NXDOMAIN, CheckStatus.WARN, null, "no UDP reply")
    }

    private fun tcpConnectMs(ip: String, port: Int, timeoutMs: Int): Long? {
        val start = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(ip), port), timeoutMs) }
            (System.nanoTime() - start) / 1_000_000
        } catch (e: Exception) {
            null
        }
    }

    private fun checkTcpHttps(): CheckResult {
        var best: Long? = null
        var reachable = ""
        for (ip in listOf("1.1.1.1", "8.8.8.8")) {
            val ms = tcpConnectMs(ip, 443, DIAG_TIMEOUT_MS)
            if (ms != null && (best == null || ms < best!!)) {
                best = ms; reachable = ip
            }
        }
        return if (best != null) {
            CheckResult(CheckId.TCP_HTTPS, CheckStatus.PASS, best, "$reachable:443")
        } else {
            CheckResult(CheckId.TCP_HTTPS, CheckStatus.FAIL, null, "1.1.1.1:443, 8.8.8.8:443")
        }
    }

    private fun checkTlsSni(): CheckResult {
        // IP-literal endpoints with stable certificates: no DNS needed,
        // and a filter/MITM certificate will not match the SNI.
        val targets = listOf("1.1.1.1" to "one.one.one.one", "8.8.8.8" to "dns.google")
        var lastError = "handshake failed"
        for ((ip, sni) in targets) {
            val probe = tlsProbe(ip, sni, DIAG_TIMEOUT_MS, DIAG_TIMEOUT_MS)
            if (probe != null) {
                return CheckResult(CheckId.TLS_SNI, CheckStatus.PASS, probe.second, sni)
            }
            lastError = "$sni ($ip)"
        }
        return CheckResult(CheckId.TLS_SNI, CheckStatus.FAIL, null, lastError)
    }

    private fun checkHttpsE2e(): CheckResult {
        // Resolve via public UDP DNS first (system DNS may be the broken
        // part); fall back to the system resolver.
        val host = "www.gstatic.com"
        var ip: String? = null
        for (server in listOf("8.8.8.8", "1.1.1.1")) {
            try {
                val (response, _) = udpDnsQuery(server, host, DNS_TYPE_A, DIAG_TIMEOUT_MS)
                ip = response.addresses.firstOrNull { isPublicIpv4(it) }
                if (ip != null) break
            } catch (e: Exception) {
                // try next
            }
        }
        if (ip == null) {
            ip = try {
                InetAddress.getAllByName(host).mapNotNull { it.hostAddress }
                    .firstOrNull { isPublicIpv4(it) }
            } catch (e: Exception) {
                null
            }
        }
        if (ip == null) {
            return CheckResult(CheckId.HTTPS_E2E, CheckStatus.FAIL, null, "cannot resolve $host")
        }
        val start = System.nanoTime()
        return try {
            val raw = Socket()
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), 443), DIAG_TIMEOUT_MS)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(raw, ip, 443, true) as SSLSocket
            tls.soTimeout = DIAG_TIMEOUT_MS
            tls.sslParameters = tls.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
            }
            tls.use { socket ->
                socket.startHandshake()
                if (!certMatchesHost(certSanDnsNames(socket), host)) {
                    return CheckResult(CheckId.HTTPS_E2E, CheckStatus.FAIL, null, "certificate mismatch")
                }
                socket.outputStream.write(
                    "GET /generate_204 HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
                        .toByteArray(StandardCharsets.US_ASCII)
                )
                socket.outputStream.flush()
                val buffer = ByteArray(512)
                val n = socket.inputStream.read(buffer)
                val head = if (n > 0) String(buffer, 0, n, StandardCharsets.US_ASCII) else ""
                val ms = (System.nanoTime() - start) / 1_000_000
                if (head.startsWith("HTTP/") && (head.contains(" 204") || head.contains(" 200"))) {
                    CheckResult(CheckId.HTTPS_E2E, CheckStatus.PASS, ms, host)
                } else {
                    CheckResult(
                        CheckId.HTTPS_E2E, CheckStatus.FAIL, ms,
                        head.lineSequence().firstOrNull()?.take(60) ?: "empty reply",
                    )
                }
            }
        } catch (e: Exception) {
            CheckResult(CheckId.HTTPS_E2E, CheckStatus.FAIL, null, e.javaClass.simpleName)
        }
    }

    private fun checkIpv6(): CheckResult {
        val ms = tcpConnectMs("2606:4700:4700::1111", 443, DIAG_TIMEOUT_MS)
        return if (ms != null) {
            CheckResult(CheckId.IPV6, CheckStatus.PASS, ms, "2606:4700:4700::1111")
        } else {
            // Many Iranian networks are IPv4-only; informational, not a failure.
            CheckResult(CheckId.IPV6, CheckStatus.WARN, null, "no IPv6 route")
        }
    }

    /**
     * Run all diagnostics on the current network (bounded, parallel)
     * and return the structured report for the tools panel.
     * Blocking; [onProgress] fires on worker threads.
     */
    fun runDiagnostics(
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): DiagnosticsReport {
        val jobs: List<() -> CheckResult> = listOf(
            { checkSystemDns() },
            { checkUdpPublicDns() },
            { checkNxdomain() },
            { checkTcpHttps() },
            { checkTlsSni() },
            { checkHttpsE2e() },
            { checkIpv6() },
        )
        val pool = Executors.newFixedThreadPool(jobs.size)
        var done = 0
        try {
            val futures = jobs.map { job ->
                pool.submit(Callable {
                    job().also {
                        val snapshot = synchronized(this@NetworkTools) { ++done }
                        onProgress(snapshot, jobs.size)
                    }
                })
            }
            val checks = futures.map { it.get() }
            return DiagnosticsReport(checks, recommend(checks))
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * The public IP this phone presents on a direct connection.
     * The socket is bound to the underlying non-VPN network, so
     * while Berim is connected this measures the road beside the
     * tunnel instead of asking through the tunnel itself (the old
     * unbound socket rode the TUN and the check failed or, worse,
     * could only ever echo the exit). Two literal Cloudflare edge
     * addresses are tried over verified TLS; no DNS is involved.
     */
    fun directPublicIp(context: Context? = null): String? {
        val network = context?.let { underlyingNetwork(it) }
        for (edge in listOf("1.1.1.1", "1.0.0.1")) {
            directIpVia(edge, network)?.let { return it }
        }
        return null
    }

    private fun underlyingNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return null
        fun usable(network: Network?): Boolean {
            if (network == null) return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val active = cm.activeNetwork
        if (usable(active)) return active
        return cm.allNetworks.firstOrNull { usable(it) }
    }

    private fun directIpVia(edge: String, network: Network?): String? {
        val host = "one.one.one.one"
        return try {
            val raw = Socket()
            network?.bindSocket(raw)
            raw.connect(
                InetSocketAddress(InetAddress.getByName(edge), 443),
                DIAG_TIMEOUT_MS,
            )
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(raw, edge, 443, true) as SSLSocket
            tls.soTimeout = DIAG_TIMEOUT_MS
            tls.sslParameters = tls.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
            }
            tls.use { socket ->
                socket.startHandshake()
                if (!certMatchesHost(certSanDnsNames(socket), host)) return null
                socket.outputStream.write(
                    ("GET /cdn-cgi/trace HTTP/1.1\r\nHost: $host\r\n" +
                        "Connection: close\r\n\r\n")
                        .toByteArray(StandardCharsets.US_ASCII),
                )
                socket.outputStream.flush()
                val buffer = ByteArray(8192)
                var total = 0
                while (total < buffer.size) {
                    val n = socket.inputStream.read(buffer, total, buffer.size - total)
                    if (n < 0) break
                    total += n
                }
                val body = String(buffer, 0, total, StandardCharsets.US_ASCII)
                if (!body.startsWith("HTTP/")) return null
                body.lineSequence()
                    .firstOrNull { it.startsWith("ip=") }
                    ?.removePrefix("ip=")?.trim()
                    ?.takeIf { isPublicIpv4(it) || ':' in it }
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Plain-text diagnostics report meant to be pasted to an AI
     * assistant (or a human) for analysis: every check with its
     * status, latency and technical detail, the recommendations,
     * and an explicit request for a diagnosis and next steps.
     * Contains no personal data beyond the probe answers already
     * shown on screen.
     */
    fun diagnosticsReportText(
        report: DiagnosticsReport,
        generatedAt: String,
        appVersion: String,
        connected: Boolean,
    ): String = buildString {
        appendLine("Berim network test report")
        appendLine("Generated: $generatedAt")
        appendLine("App version: $appVersion")
        appendLine("VPN connected during test: ${if (connected) "yes" else "no"}")
        appendLine()
        appendLine("Checks:")
        for (check in report.checks) {
            append("- ").append(check.id.name).append(": ").append(check.status.name)
            check.latencyMs?.let { append(" (").append(it).append(" ms)") }
            if (check.detail.isNotEmpty()) append(" — ").append(check.detail)
            appendLine()
        }
        appendLine()
        appendLine("Recommendations: " +
            report.recommendations.joinToString(", ") { it.name })
        appendLine()
        appendLine(
            "Please analyse this network's condition from the checks " +
                "above, explain what is filtered or broken, and suggest " +
                "concrete next steps for connecting from this network.",
        )
    }

    /** Healthy clean IPs as copyable text, one per line with timings. */
    fun cleanIpListText(results: List<CleanIpResult>, generatedAt: String): String =
        buildString {
            appendLine("Berim clean IPs — $generatedAt")
            results.forEachIndexed { index, result ->
                appendLine(
                    "${index + 1}. ${result.ip}  TLS ${result.tlsMs} ms · TCP ${result.tcpMs} ms",
                )
            }
        }

}
