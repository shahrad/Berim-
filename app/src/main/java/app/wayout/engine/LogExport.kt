// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Berim fork addition: redaction patterns carried over from
// the first Berim app. LivingLog is the primary redactor and
// stays untouched in its structural role; this pure scrub is
// the second pass on the copy-log road, and its Persian-label
// and labeled-subscription shapes also live in LivingLog.
package app.wayout.engine

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Builds the shareable copy of the in-app log (feedback item د: copy / save /
 * share the log instead of a long screenshot).
 *
 * Pure JVM on purpose (no Android types), so the
 * redaction rules are unit-testable and every export path (clipboard, file,
 * share intent) goes through the exact same sanitising step.
 *
 * Redaction is conservative but precise: anything that looks like a key,
 * token, password or personal subscription address is replaced with
 * [REDACTED], while ordinary diagnostic lines (endpoints, IPs, ports,
 * latencies, public source/mirror URLs, error messages) survive untouched.
 * The header adds no personal IP and no device identifier — only the app
 * name/version and the export date/time the caller passes in.
 */
object LogExport {

    /** Replacement marker for every redacted value. */
    const val REDACTED: String = "[REDACTED]"

    // --- redaction patterns, applied in declaration order in [redact] ---

    /** PEM private-key blocks (whole block, including the base64 body). */
    private val PEM_PRIVATE_KEY = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
        RegexOption.DOT_MATCHES_ALL,
    )

    /**
     * Whole proxy config links: the userinfo is a credential (VLESS UUID,
     * Trojan/SS password, REALITY public key + short id in the query, ...),
     * so the entire link goes, only the scheme stays for diagnosis.
     */
    private val CONFIG_URI = Regex(
        """(?i)\b(vless|vmess|trojan|ssr?|wireguard|wg|hysteria2?|hy2|tuic)://[^\s"'<>\[\]{}|\\^`]+"""
    )

    /**
     * A personal subscription address named as such in the log. The real log
     * lines are e.g. `Subscription <url>: 12 configs`,
     * `Subscription unavailable (<url>): ...` and
     * `Subscription rejected (https only): <url>`, so the label may sit a
     * few words before the URL on the same line. The whole URL (host too —
     * it can be a personal panel domain) is redacted.
     */
    private val LABELED_SUBSCRIPTION_URL = Regex(
        """(?i)(subscription|sub|سابسکریپشن|اشتراک)([^\n]{0,60}?)(https?://[^\s"'<>()\[\]{}]+)"""
    )

    /** Any http(s) URL; [isSensitiveUrl] decides whether it may stay. */
    private val HTTP_URL = Regex("""(?i)\bhttps?://[^\s"'<>()\[\]{}]+""")

    /** `scheme://user:pass@host` — credentials go, host:port stays. */
    private val USERINFO_URI = Regex(
        """(?i)\b((?:https?|socks5?|ftp)://)[^\s/@:"'<>]+(?::[^\s/@"'<>]*)?@"""
    )

    /** `Authorization: Bearer <token>` / `Basic <base64>` header values. */
    private val AUTH_SCHEME_VALUE = Regex(
        """(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}"""
    )

    /**
     * `key = value`, `key: value`, `"key": "value"`, `key = 'value'` for
     * every secret-shaped field name this app can produce: WireGuard
     * PrivateKey/PresharedKey (and PublicKey — it identifies the peer /
     * WARP device), Xray JSON (`secretKey`, `preSharedKey`, `pass`),
     * Aether/WARP identity fields (`private_key`, `device_id`,
     * `account_id`, token, ...), LAN sharing (`user:` / `pass:` lines from
     * lanInfo) and the Persian labels. The lookbehind keeps words like
     * "compass:" from matching `pass`, while still catching suffixed names
     * such as `warp_token=` or `x-api-key:`.
     */
    private val SECRET_ASSIGNMENT = Regex(
        """(?i)(?<![A-Za-z])(["']?(?:private[_-]?key|preshared[_-]?key|pre[_-]?shared[_-]?key|""" +
            """public[_-]?key|secret[_-]?key|client[_-]?secret|api[_-]?key|access[_-]?token|""" +
            """refresh[_-]?token|auth[_-]?token|id[_-]?token|token|secret|password|passwd|""" +
            """passphrase|pwd|pass|authorization|set-cookie|cookie|session[_-]?id|session|""" +
            """credentials?|device[_-]?id|account[_-]?id|registration[_-]?id|license[_-]?key|""" +
            """identity[_-]?key|pbk|username|user)""" +
            """["']?\s*[:=]\s*)("[^"\n]*"|'[^'\n]*'|[^\s,;)\]}&]+)"""
    )

    /**
     * Persian secret labels, which may carry a few words before the colon
     * (e.g. `رمز اشتراک محلی: ...`). A colon/equals is still required, so
     * plain mentions like `ساخت هویت رایگان WARP` are untouched.
     */
    private val PERSIAN_SECRET_ASSIGNMENT = Regex(
        """(کلید خصوصی|کلید عمومی|رمز عبور|گذرواژه|رمز|توکن|هویت)([^\n:=]{0,30}?[:=]\s*)""" +
            """("[^"\n]*"|'[^'\n]*'|[^\s,;)\]}&]+)"""
    )

    /** JSON Web Tokens (`eyJ... . ... . ...`). */
    private val JWT = Regex(
        """\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\b"""
    )

    /** UUIDs: VLESS user id, WARP device/account ids, subscription ids. */
    private val UUID = Regex(
        """(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b"""
    )

    /** Standalone WireGuard-shaped key: 43 base64 chars + `=` padding. */
    private val WIREGUARD_KEY = Regex(
        """(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{43}=(?![A-Za-z0-9+/=])"""
    )

    /** Long hex blobs (>= 48 chars = 192-bit+): hex keys / identity hashes. */
    private val LONG_HEX = Regex("""(?i)(?<![0-9a-f])[0-9a-f]{48,}(?![0-9a-f])""")

    /** Generated LAN-sharing username (`azad-` + 6 chars, see ProxyServer). */
    private val LAN_USERNAME = Regex("""\bazad-[a-z2-9]{6}\b""")

    /** Candidate opaque token; [looksLikeOpaqueToken] makes the final call. */
    private val LONG_TOKEN_CANDIDATE = Regex("""[A-Za-z0-9+/_=-]{32,}""")

    /** Assignment values that are a status, never a secret. */
    private val STATUS_WORDS = setOf(
        "true", "false", "yes", "no", "on", "off",
        "enabled", "disabled", "none", "null",
    )

    private val IPV4 = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")

    /** Query parameter names that make a URL personal/secret-bearing. */
    private val SENSITIVE_QUERY_KEYS = setOf(
        "token", "key", "api_key", "apikey", "auth", "password", "passwd",
        "pass", "secret", "sid", "session", "uuid", "id_token", "access_token",
    )

    /**
     * Strip every secret-shaped value from [text], replacing it with
     * [REDACTED]. Idempotent: redacting already-redacted text changes
     * nothing. Ordinary log lines are returned unchanged.
     */
    fun redact(text: String): String {
        var out = text
        out = PEM_PRIVATE_KEY.replace(out, REDACTED)
        out = CONFIG_URI.replace(out) { m ->
            val (core, tail) = splitTrailingPunctuation(m.value)
            core.substringBefore("://") + "://" + REDACTED + tail
        }
        out = LABELED_SUBSCRIPTION_URL.replace(out) { m ->
            val (_, tail) = splitTrailingPunctuation(m.groupValues[3])
            m.groupValues[1] + m.groupValues[2] + REDACTED + tail
        }
        out = HTTP_URL.replace(out) { m ->
            val (core, tail) = splitTrailingPunctuation(m.value)
            if (isSensitiveUrl(core)) REDACTED + tail else m.value
        }
        out = USERINFO_URI.replace(out) { m -> m.groupValues[1] + REDACTED + "@" }
        out = AUTH_SCHEME_VALUE.replace(out) { m -> m.groupValues[1] + " " + REDACTED }
        out = SECRET_ASSIGNMENT.replace(out) { m ->
            val prefix = m.groupValues[1]
            val value = m.groupValues[2]
            when {
                // Already redacted, or the auth scheme word whose token the
                // Bearer/Basic rule above has just removed.
                // (the value charset excludes ']', so an already-redacted
                // value arrives as "[REDACTED" with the bracket left over)
                value == REDACTED || value == REDACTED.dropLast(1) ||
                    value.equals("Bearer", ignoreCase = true) ||
                    value.equals("Basic", ignoreCase = true) ||
                    // Status words / an address, not a secret: the real log
                    // line is "LAN sharing on with password: 192.168.x.y".
                    value.lowercase(Locale.US) in STATUS_WORDS ||
                    IPV4.matches(value) -> m.value
                value.length >= 2 &&
                    ((value.first() == '"' && value.last() == '"') ||
                        (value.first() == '\'' && value.last() == '\'')) ->
                    prefix + value.first() + REDACTED + value.last()
                else -> {
                    val (_, tail) = splitTrailingPunctuation(value)
                    prefix + REDACTED + tail
                }
            }
        }
        out = PERSIAN_SECRET_ASSIGNMENT.replace(out) { m ->
            val value = m.groupValues[3]
            if (value == REDACTED || value == REDACTED.dropLast(1) ||
                value.lowercase(Locale.US) in STATUS_WORDS ||
                IPV4.matches(value)
            ) {
                m.value
            } else {
                val (_, tail) = splitTrailingPunctuation(value)
                m.groupValues[1] + m.groupValues[2] + REDACTED + tail
            }
        }
        out = JWT.replace(out, REDACTED)
        out = UUID.replace(out, REDACTED)
        out = WIREGUARD_KEY.replace(out, REDACTED)
        out = LONG_HEX.replace(out, REDACTED)
        out = LAN_USERNAME.replace(out, REDACTED)
        out = LONG_TOKEN_CANDIDATE.replace(out) { m ->
            if (looksLikeOpaqueToken(m.value)) REDACTED else m.value
        }
        return out
    }

    /**
     * The full export text: a small safe header (app name/version, export
     * date/time, redaction note) followed by the redacted log lines.
     * No IP address and no device identifier is added.
     */
    fun buildExportText(
        logs: List<String>,
        appName: String = "Berim",
        versionName: String? = null,
        exportedAt: Date = Date(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val safeApp = singleLine(appName).ifBlank { "Berim" }
        val safeVersion = versionName?.let { singleLine(it) }?.takeIf { it.isNotBlank() }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .apply { this.timeZone = timeZone }
            .format(exportedAt)
        val body = redact(logs.joinToString("\n")).trim()
        return buildString {
            append(safeApp).append(" log\n")
            append("App: ").append(safeApp)
            if (safeVersion != null) append(' ').append(safeVersion)
            append('\n')
            append("Exported: ").append(stamp).append('\n')
            append(
                "Note: sensitive values (keys, tokens, passwords, " +
                    "subscription URLs) were redacted before export.\n"
            )
            append("---\n")
            append(body.ifBlank { "(no log lines)" })
            append('\n')
        }
    }

    /**
     * Suggested file name for the save picker, e.g.
     * `berim-log-20261227-193045.txt` (Latin/digits only, safe everywhere).
     */
    fun suggestedFileName(
        exportedAt: Date = Date(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .apply { this.timeZone = timeZone }
            .format(exportedAt)
        return "berim-log-$stamp.txt"
    }

    /**
     * A URL is personal/secret-bearing when it carries userinfo, a
     * secret-named or long opaque query value, a UUID, or a long opaque
     * path segment (typical subscription/panel links). Public source and
     * mirror URLs (GitHub raw, VPN Gate, ...) have short word-like path
     * segments and stay, because they are useful diagnostics.
     */
    private fun isSensitiveUrl(url: String): Boolean {
        val afterScheme = url.substringAfter("://", "")
        val authority = afterScheme.substringBefore('/').substringBefore('?')
            .substringBefore('#')
        if ('@' in authority) return true
        if (UUID.containsMatchIn(url)) return true

        val path = afterScheme.removePrefix(authority)
            .substringBefore('?').substringBefore('#')
        for (segment in path.split('/')) {
            // A dot means a file name (configs-2026.txt), not an opaque
            // token segment; subscription tokens do not contain dots.
            if ('.' in segment) continue
            if (segment.length >= 20 && segment.any { it.isDigit() } &&
                segment.any { it.isLetter() }
            ) return true
            if (segment.length >= 32) return true
        }

        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                val key = pair.substringBefore('=').lowercase(Locale.US)
                val value = pair.substringAfter('=', "")
                if (key in SENSITIVE_QUERY_KEYS && value.isNotEmpty()) return true
                if (value.length >= 24 && value.any { it.isDigit() } &&
                    value.any { it.isLetter() }
                ) return true
            }
        }
        return false
    }

    /**
     * Long mixed-case alphanumeric/base64 runs are treated as tokens
     * (identity blobs, base64 subscription bodies, API keys). Path-like
     * runs (slashes, no base64 `+`/`=` markers, not very long) and plain
     * long words/identifiers without digits are left alone.
     */
    private fun looksLikeOpaqueToken(candidate: String): Boolean {
        val hasDigit = candidate.any { it.isDigit() }
        if (!hasDigit) return false
        val hasLower = candidate.any { it.isLowerCase() }
        val hasUpper = candidate.any { it.isUpperCase() }
        if ('/' in candidate && '+' !in candidate && !candidate.endsWith("=") &&
            candidate.length < 44
        ) return false // looks like a file path, not a token
        if ('=' in candidate.dropLast(2)) return false // assignment, not a blob
        if (hasLower && hasUpper) return true
        return candidate.length >= 48 && (hasLower || hasUpper)
    }

    /** Split off sentence punctuation that a greedy match may have eaten. */
    private fun splitTrailingPunctuation(value: String): Pair<String, String> {
        var end = value.length
        while (end > 0 && value[end - 1] in ".,;:") end--
        // A closing bracket belongs to the surrounding text, not the value,
        // unless the value itself opened one.
        while (end > 0 && value[end - 1] == ')' && '(' !in value.substring(0, end)) end--
        return value.substring(0, end) to value.substring(end)
    }

    /** Header fields: one line, redacted like everything else. */
    private fun singleLine(value: String): String =
        redact(value.replace('\n', ' ').replace('\r', ' ')).trim()
}
