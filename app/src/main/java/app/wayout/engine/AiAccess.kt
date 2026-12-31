// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Berim item 26, engine half: does this exit reach the AI
 * services, or does the service refuse the exit's country?
 *
 * Each probe is one light HTTPS request from inside the
 * tunnel: SOCKS CONNECT through the serving core
 * (CoreManager.SOCKS_PORT, ConfigTester's handshake), TLS
 * with SNI and HTTPS endpoint identification, then GET / and
 * at most about 64 KiB of the body, read for the country
 * refusal signs these services print ("unsupported_country",
 * "not available in your country", "access denied" and
 * kin). No phone DNS and no direct road: a probe that cannot
 * ride the tunnel answers UNKNOWN, never a verdict measured
 * beside the exit it claims to judge.
 *
 * The verdict is deliberately three-valued. ACCESSIBLE means
 * the service answered as it answers a supported country.
 * BLOCKED means a country-refusal sign stood in the answer,
 * or the status itself says so (451). Everything else, a
 * timeout, a TLS failure, a bare 403 that may be a bot wall
 * rather than a country wall, a 5xx, is UNKNOWN: this probe
 * must never tell the user a service is blocked on evidence
 * that only says the road hiccuped.
 *
 * Nothing from an answer is logged: no body, no headers, no
 * status per service. One LivingLog line carries counts
 * only, the house rule for untrusted provider data.
 */
object AiAccess {

    enum class Status { ACCESSIBLE, BLOCKED, UNKNOWN }

    /** One probed service: stable [id] for the UI, display [name], dialed [host]. */
    data class Service(val id: String, val name: String, val host: String)

    /** One service's verdict; [httpStatus] stands only when an answer head arrived. */
    data class Result(
        val service: Service,
        val status: Status,
        val httpStatus: Int? = null,
    )

    val SERVICES: List<Service> = listOf(
        Service("chatgpt", "ChatGPT", "chatgpt.com"),
        Service("claude", "Claude", "claude.ai"),
        Service("gemini", "Gemini", "gemini.google.com"),
        Service("copilot", "Copilot", "copilot.microsoft.com"),
        Service("perplexity", "Perplexity", "www.perplexity.ai"),
        Service("grok", "Grok", "grok.com"),
        Service("deepseek", "DeepSeek", "chat.deepseek.com"),
        Service("meta-ai", "Meta AI", "www.meta.ai"),
    )

    const val DEFAULT_TIMEOUT_MS = 6_000

    // The body sign-reading cap: enough for the refusal page
    // or the app shell's first data blob, light on metered
    // data beside the connection it judges.
    private const val BODY_CAP_BYTES = 64 * 1024
    private const val MAX_HEAD_LINES = 100
    private const val MAX_HEAD_BYTES = 64 * 1024

    /**
     * Country-refusal signs, matched case-insensitively
     * against the body snippet. The first entries are the
     * spellings the services themselves use (ChatGPT's
     * unsupported_country, Gemini's isn't available, the
     * plain not-available-in-your-country of Claude and
     * kin); the rest are the same refusal in other words.
     * A sign decides BLOCKED whatever the status, because
     * several services serve the refusal page as a 200.
     */
    private val BLOCKED_MARKERS = listOf(
        "unsupported_country",
        "unsupported country",
        "country not supported",
        "not supported in your country",
        "your country is not supported",
        "not available in your country",
        "not available in your region",
        "isn't available",
        "isn’t available",
        "is not available in your country",
        "is not available in your region",
        "service is not available",
        "unavailable in your country",
        "unavailable in your region",
        "blocked in your country",
        "access denied",
        "access to this site is restricted",
        "not available in iran",
    )

    /**
     * Pure verdict arithmetic, unit-tested: a refusal sign in
     * the body is BLOCKED at any status; 451 is BLOCKED by
     * its own meaning; 2xx and 3xx are the service answering
     * a supported country, and so are 401 (sign in first) and
     * 429 (slow down), which a country refusal never says.
     * A bare 403 stays UNKNOWN, because a bot wall and a
     * country wall wear the same status and only the body
     * tells them apart; no answer at all is UNKNOWN too.
     */
    fun classify(status: Int?, bodySnippet: String?): Status {
        val body = bodySnippet?.lowercase().orEmpty()
        if (body.isNotEmpty() && BLOCKED_MARKERS.any { it in body }) {
            return Status.BLOCKED
        }
        return when {
            status == null -> Status.UNKNOWN
            status == 451 -> Status.BLOCKED
            status in 200..399 -> Status.ACCESSIBLE
            status == 401 || status == 429 -> Status.ACCESSIBLE
            else -> Status.UNKNOWN
        }
    }

    /**
     * Probe every service in parallel through the tunnel and
     * return one [Result] per service, in [SERVICES] order.
     * Blocking: each probe carries its own [timeoutMs]
     * deadline (about six seconds by default) and the whole
     * call waits for the slowest of them, so never call this
     * from the UI thread. A service that times out or fails
     * answers UNKNOWN; this function does not throw for a
     * refused or unreachable service.
     */
    fun probeAll(timeoutMs: Int = DEFAULT_TIMEOUT_MS): List<Result> {
        val timeout = timeoutMs.coerceIn(1_000, 15_000)
        val pool = Executors.newFixedThreadPool(SERVICES.size)
        try {
            val futures = SERVICES.map { service ->
                pool.submit<Result> { probe(service, timeout) }
            }
            // One overall wait beside the per-probe deadlines:
            // a probe thread stuck past its own deadline (a
            // native stall the socket timeout cannot cut)
            // answers UNKNOWN instead of holding the sheet.
            val deadlineMs = System.currentTimeMillis() + timeout + 1_000L
            val results = futures.mapIndexed { index, future ->
                val remaining = deadlineMs - System.currentTimeMillis()
                val result = if (remaining > 0) {
                    runCatching { future.get(remaining, TimeUnit.MILLISECONDS) }
                        .getOrNull()
                } else {
                    null
                }
                if (result == null) future.cancel(true)
                result ?: Result(SERVICES[index], Status.UNKNOWN)
            }
            LivingLog.log(
                "AI", "ai access probed",
                mapOf(
                    "accessible" to
                        results.count { it.status == Status.ACCESSIBLE }.toString(),
                    "blocked" to
                        results.count { it.status == Status.BLOCKED }.toString(),
                    "unknown" to
                        results.count { it.status == Status.UNKNOWN }.toString(),
                ),
            )
            return results
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Probe one service through the tunnel. Blocking, with
     * the same [timeoutMs] whole-probe deadline as
     * [probeAll]; never call from the UI thread.
     */
    fun probe(service: Service, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Result {
        val timeout = timeoutMs.coerceIn(1_000, 15_000)
        val deadlineNanos = System.nanoTime() + timeout * 1_000_000L
        fun remainingMs(): Int {
            val remaining = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remaining <= 0) throw IOException("ai probe timed out")
            return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        var httpStatus: Int? = null
        var snippet = ""
        try {
            Socket().use { raw ->
                raw.connect(
                    InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT),
                    remainingMs(),
                )
                raw.soTimeout = remainingMs()
                val ok = ConfigTester.socksConnectHandshake(
                    raw.getInputStream(), raw.getOutputStream(), service.host, 443,
                )
                if (!ok) throw IOException("SOCKS connect refused")
                raw.soTimeout = remainingMs()
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, service.host, 443, true) as SSLSocket
                val params: SSLParameters = ssl.sslParameters
                params.serverNames = listOf(SNIHostName(service.host))
                params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
                ssl.soTimeout = remainingMs()
                ssl.startHandshake()
                val input = BufferedInputStream(ssl.getInputStream())
                val request = buildString {
                    append("GET / HTTP/1.1\r\n")
                    append("Host: ${service.host}\r\n")
                    append("User-Agent: Berim\r\n")
                    append("Accept: text/html,*/*\r\n")
                    append("Accept-Encoding: identity\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }
                ssl.getOutputStream().write(request.toByteArray(Charsets.UTF_8))
                ssl.getOutputStream().flush()
                val head = readHead(input) { ssl.soTimeout = remainingMs() }
                httpStatus = head.status
                // A redirect into a refusal road is the
                // refusal: its Location is read for the same
                // signs as a body, and for nothing else.
                val location = head.headers["location"].orEmpty()
                snippet = if (location.isNotEmpty() &&
                    classify(null, location) == Status.BLOCKED
                ) {
                    location
                } else {
                    readBodySnippet(input, head) { ssl.soTimeout = remainingMs() }
                }
            }
        } catch (e: Exception) {
            // Timeout, refused SOCKS, TLS failure, cut body:
            // whatever head and snippet already stand decide,
            // and with neither the verdict is UNKNOWN. The
            // exception itself, which may carry the host, is
            // never logged.
        }
        return Result(service, classify(httpStatus, snippet), httpStatus)
    }

    private class Head(val status: Int, val headers: Map<String, String>)

    /**
     * Response head, interim 1xx skipped, lines and bytes
     * capped: the answer is untrusted input and a hostile or
     * broken road must not hold the probe past its deadline
     * or its memory. [armTimeout] re-arms the socket timeout
     * to the probe's remaining budget before each read.
     */
    private fun readHead(input: InputStream, armTimeout: () -> Unit): Head {
        var interim = 0
        while (true) {
            armTimeout()
            val statusLine = readLine(input, armTimeout) ?: throw IOException("empty response")
            if (!statusLine.startsWith("HTTP/")) throw IOException("bad status line")
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 100..599 } ?: throw IOException("bad status line")
            val headers = HashMap<String, String>()
            var lines = 0
            var headBytes = statusLine.length
            while (true) {
                if (++lines > MAX_HEAD_LINES) throw IOException("too many headers")
                armTimeout()
                val line = readLine(input, armTimeout) ?: throw IOException("head cut short")
                headBytes += line.length + 2
                if (headBytes > MAX_HEAD_BYTES) throw IOException("head too large")
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            if (status in 100..199) {
                if (status == 101 || ++interim > 4) throw IOException("bad status line")
                continue
            }
            return Head(status, headers)
        }
    }

    /**
     * At most [BODY_CAP_BYTES] of body text: chunked and
     * content-length framing honoured, a gzip body the server
     * sent despite identity decoded under the same cap, and
     * the rest of the body simply never read (the connection
     * closes behind the probe). A cut or broken body returns
     * what arrived; the head's status still decides beside it.
     */
    private fun readBodySnippet(
        input: InputStream,
        head: Head,
        armTimeout: () -> Unit,
    ): String {
        if (head.status == 204 || head.status == 205 || head.status == 304) return ""
        val raw = ByteArrayOutputStream()
        val scratch = ByteArray(16 * 1024)
        fun take(max: Int): Int {
            if (max <= 0) return -1
            armTimeout()
            val n = input.read(scratch, 0, minOf(scratch.size, max))
            if (n > 0) raw.write(scratch, 0, n)
            return n
        }
        runCatching {
            val chunked = head.headers["transfer-encoding"]
                ?.lowercase()?.contains("chunked") == true
            if (chunked) {
                while (raw.size() < BODY_CAP_BYTES) {
                    armTimeout()
                    val sizeLine = readLine(input, armTimeout) ?: break
                    val size = sizeLine.trim().substringBefore(';')
                        .toIntOrNull(16) ?: break
                    if (size <= 0) break
                    var remaining = size
                    while (remaining > 0 && raw.size() < BODY_CAP_BYTES) {
                        val n = take(minOf(remaining, BODY_CAP_BYTES - raw.size()))
                        if (n < 0) break
                        remaining -= n
                    }
                    if (remaining > 0) break
                    // Chunk trailer line; past the cap the
                    // connection closes unread instead.
                    if (raw.size() < BODY_CAP_BYTES) {
                        readLine(input, armTimeout)
                    }
                }
            } else {
                val length = head.headers["content-length"]?.toLongOrNull()
                var remaining = minOf(length ?: BODY_CAP_BYTES.toLong(), BODY_CAP_BYTES.toLong())
                while (remaining > 0) {
                    val n = take(remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    if (n < 0) break
                    remaining -= n
                }
            }
        }
        val bytes = raw.toByteArray()
        val gzip = head.headers["content-encoding"]
            ?.lowercase()?.contains("gzip") == true
        val textBytes = if (gzip) {
            runCatching {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { gz ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < BODY_CAP_BYTES) {
                        val n = gz.read(buf, 0, minOf(buf.size, BODY_CAP_BYTES - out.size()))
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }.getOrDefault(bytes)
        } else {
            bytes
        }
        return textBytes.toString(Charsets.UTF_8)
    }

    /**
     * One CRLF line, capped, or null at a clean end of
     * stream. The timeout re-arms before every byte, so a
     * trickling head cannot stretch the probe past its
     * deadline one slow byte at a time.
     */
    private fun readLine(input: InputStream, armTimeout: () -> Unit): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            armTimeout()
            val b = input.read()
            if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            bytes.write(b)
            if (bytes.size() > MAX_HEAD_BYTES) throw IOException("header line too long")
        }
        return bytes.toString(Charsets.UTF_8.name()).trimEnd('\r')
    }
}
