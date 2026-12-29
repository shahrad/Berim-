// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.LogExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Date
import java.util.TimeZone

/**
 * Redaction tests for log export. Every secret below is fabricated
 * (dummy bytes / example domains); no real key, token or URL appears here.
 */
class LogExportTest {

    // Fake WireGuard-shaped keys: base64 of 32 dummy bytes each.
    private fun fakeKey(firstByte: Int): String =
        Base64.getEncoder().encodeToString(ByteArray(32) { (firstByte + it).toByte() })

    private val privateKey = fakeKey(0)
    private val publicKey = fakeKey(32)
    private val presharedKey = fakeKey(64)
    private val fakeUuid = "123e4567-e89b-12d3-a456-426614174000"

    private fun assertGone(secret: String, redacted: String) {
        assertFalse("secret leaked: $redacted", redacted.contains(secret))
        assertTrue("no redaction marker: $redacted", redacted.contains(LogExport.REDACTED))
    }

    @Test
    fun wireGuardConfigKeysAreRedactedEndpointStays() {
        val conf = """
            [Interface]
            PrivateKey = $privateKey
            Address = 10.7.0.2/32
            [Peer]
            PublicKey = $publicKey
            PresharedKey = $presharedKey
            Endpoint = wg.example.com:51820
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()
        val out = LogExport.redact(conf)
        assertGone(privateKey, out)
        assertGone(publicKey, out)
        assertGone(presharedKey, out)
        assertTrue(out.contains("Endpoint = wg.example.com:51820"))
        assertTrue(out.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
    }

    @Test
    fun standaloneWireGuardShapedKeyIsRedacted() {
        val out = LogExport.redact("leaked key $privateKey in a line")
        assertGone(privateKey, out)
    }

    @Test
    fun xrayJsonSecretsAreRedacted() {
        val json = """{"settings":{"secretKey":"$privateKey","preSharedKey":"$presharedKey",""" +
            """"address":"203.0.113.7","port":443,"id":"$fakeUuid","pass":"fake-pass-123"}}"""
        val out = LogExport.redact(json)
        assertGone(privateKey, out)
        assertGone(presharedKey, out)
        assertGone(fakeUuid, out)
        assertGone("fake-pass-123", out)
        assertTrue(out.contains("203.0.113.7"))
        assertTrue(out.contains("\"port\":443"))
    }

    @Test
    fun vlessLinkIsRedactedWhole() {
        val link = "vless://$fakeUuid@203.0.113.7:443?security=reality" +
            "&pbk=fakePublicKeyValue1234567890&sid=abcd1234#DE-fake"
        val out = LogExport.redact("trying $link now")
        assertGone(fakeUuid, out)
        assertGone("fakePublicKeyValue1234567890", out)
        assertGone("203.0.113.7", out)
        assertTrue(out.contains("vless://${LogExport.REDACTED} now"))
    }

    @Test
    fun labeledSubscriptionUrlsAreRedactedWhole() {
        // The exact shapes ConnectionManager logs today.
        val lines = listOf(
            "Subscription https://sub.example.com/abc: 12 configs",
            "Subscription unavailable (https://sub.example.com/abc): timeout",
            "Subscription rejected (https only): http://sub.example.com/abc",
            "subscription_url = https://sub.example.com/abc?x=1&y=2",
        )
        for (line in lines) {
            val out = LogExport.redact(line)
            assertGone("sub.example.com", out)
        }
        assertTrue(
            LogExport.redact(lines[0]).endsWith(": 12 configs")
        )
    }

    @Test
    fun unlabeledPersonalUrlsAreRedactedPublicUrlsStay() {
        val personal = listOf(
            "fetch https://panel.example.com/sub/fakeToken1234567890abcd failed",
            "fetch https://example.com/feed?token=fakeToken123 failed",
            "fetch https://example.com/$fakeUuid/list failed",
            "fetch https://user:fake-pass-123@example.com/feed failed",
        )
        for (line in personal) {
            val out = LogExport.redact(line)
            assertFalse("personal URL leaked: $out", out.contains("example.com"))
        }
        val public = listOf(
            "source https://raw.githubusercontent.com/example/berim/main/configs.txt ok",
            "mirror https://www.vpngate.net/en/ failed: timeout",
            "mirror http://www.vpngate.net/en/ blocked",
        )
        for (line in public) {
            assertEquals(line, LogExport.redact(line))
        }
    }

    @Test
    fun lanSharingCredentialsAreRedacted() {
        val lanInfo = "SOCKS5: 192.168.1.5:1080\nHTTP: 192.168.1.5:8080\n" +
            "user: azad-fake12\npass: fakepass123456"
        val out = LogExport.redact(lanInfo)
        assertGone("azad-fake12", out)
        assertGone("fakepass123456", out)
        assertTrue(out.contains("192.168.1.5:1080"))

        val uri = LogExport.redact("proxy socks5://azad-fake12:fakepass123456@192.168.1.5:1080")
        assertGone("fakepass123456", uri)
        assertTrue(uri.contains("socks5://${LogExport.REDACTED}@192.168.1.5:1080"))

        // The real status line keeps its address: it is not a password.
        val status = "LAN sharing on with password: 192.168.1.5"
        assertEquals(status, LogExport.redact(status))
    }

    @Test
    fun warpAndAetherIdentityMaterialIsRedacted() {
        val toml = """
            private_key = "$privateKey"
            endpoint_public_key = "$publicKey"
            device_id = "$fakeUuid"
            account_id: fakeAccount123456
            token = fakeWarpToken123456789
            warp_token=fakeWarpToken987654321
        """.trimIndent()
        val out = LogExport.redact(toml)
        assertGone(privateKey, out)
        assertGone(publicKey, out)
        assertGone(fakeUuid, out)
        assertGone("fakeAccount123456", out)
        assertGone("fakeWarpToken123456789", out)
        assertGone("fakeWarpToken987654321", out)
    }

    @Test
    fun authHeadersJwtAndCookiesAreRedacted() {
        val bearer = LogExport.redact("Authorization: Bearer fakeTokenValue1234567890")
        assertGone("fakeTokenValue1234567890", bearer)
        assertTrue(bearer.contains("Bearer ${LogExport.REDACTED}"))

        val basic = LogExport.redact("Authorization: Basic ZmFrZTpmYWtlcGFzcw==")
        assertGone("ZmFrZTpmYWtlcGFzcw==", basic)

        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJmYWtlLXVzZXIifQ.fakeSignature123"
        assertGone(jwt, LogExport.redact("jwt $jwt expired"))

        val cookie = LogExport.redact("Cookie: session=fakeSession123; theme=dark")
        assertGone("fakeSession123", cookie)
        assertTrue(cookie.contains("theme=dark"))
    }

    @Test
    fun persianLabelsAreRedacted() {
        val out = LogExport.redact("رمز اشتراک محلی: fakepass123456 و توکن = fakeToken123456")
        assertGone("fakepass123456", out)
        assertGone("fakeToken123456", out)
    }

    @Test
    fun pemPrivateKeyBlockIsRedacted() {
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(ByteArray(48) { it.toByte() }) +
            "\n-----END PRIVATE KEY-----"
        val out = LogExport.redact("key:\n$pem\ndone")
        assertFalse(out.contains("BEGIN PRIVATE KEY"))
        assertTrue(out.contains(LogExport.REDACTED))
        assertTrue(out.contains("done"))
    }

    @Test
    fun longOpaqueBlobsAreRedacted() {
        val blob = Base64.getEncoder()
            .encodeToString(ByteArray(48) { (it * 7 + 3).toByte() })
        assertGone(blob, LogExport.redact("identity blob $blob stored"))

        val hex = "0123456789abcdef".repeat(4) // 64 hex chars, fabricated
        assertGone(hex, LogExport.redact("hash $hex"))
    }

    @Test
    fun ordinaryDiagnosticLinesSurviveUnchanged() {
        val lines = listOf(
            "REALITY attempt 1/5 failed: The feature VLESS outbound " +
                "settings.vnext has been removed and migrated to flat settings",
            "Tor bootstrap 85%: connection to 203.0.113.7:9001 established",
            "generate_204 via tunnel ok in 1234ms, exit 198.51.100.9 · DE",
            "configs: 50 (37 + 31), selected DE-fake example.com:443",
            "WARP identity deleted; a fresh one will be created on next connect",
            "Aether: ساخت هویت رایگان WARP (فقط بار اول)",
            "identity file /data/user/0/ir.azadnet.app/files/aether/aether-masque.toml",
            "version 0.2.0-berim, DNS 1.1.1.1, socks 127.0.0.1:10808",
        )
        for (line in lines) {
            assertEquals(line, LogExport.redact(line))
        }
    }

    @Test
    fun assignmentTrailingPunctuationSurvives() {
        val out = LogExport.redact("password: fakepass123456, retrying")
        assertEquals("password: ${LogExport.REDACTED}, retrying", out)
    }

    @Test
    fun redactionIsIdempotent() {
        val dirty = "PrivateKey = $privateKey\n" +
            "Subscription https://sub.example.com/abc: 3 configs\n" +
            "Authorization: Bearer fakeTokenValue1234567890\n" +
            "vless://$fakeUuid@example.com:443?pbk=fake123#x"
        val once = LogExport.redact(dirty)
        assertEquals(once, LogExport.redact(once))
    }

    @Test
    fun exportTextHasSafeHeaderAndRedactedBody() {
        val text = LogExport.buildExportText(
            logs = listOf(
                "connecting to example.com:443",
                "PrivateKey = $privateKey",
            ),
            appName = "Berim",
            versionName = "0.2.0-berim",
            exportedAt = Date(0),
            timeZone = TimeZone.getTimeZone("UTC"),
        )
        assertTrue(text.startsWith("Berim log\n"))
        assertTrue(text.contains("App: Berim 0.2.0-berim"))
        assertTrue(text.contains("Exported: 1970-01-01 00:00:00"))
        assertTrue(text.contains("connecting to example.com:443"))
        assertGone(privateKey, text)
    }

    @Test
    fun exportTextHandlesEmptyLogAndMissingVersion() {
        val text = LogExport.buildExportText(
            logs = emptyList(),
            exportedAt = Date(0),
            timeZone = TimeZone.getTimeZone("UTC"),
        )
        assertTrue(text.contains("App: Berim\n"))
        assertTrue(text.contains("(no log lines)"))
    }

    @Test
    fun suggestedFileNameContainsDateAndTime() {
        assertEquals(
            "berim-log-19700101-000000.txt",
            LogExport.suggestedFileName(Date(0), TimeZone.getTimeZone("UTC")),
        )
    }
}
