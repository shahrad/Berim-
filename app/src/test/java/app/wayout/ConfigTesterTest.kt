// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.ConfigTester
import app.wayout.proxy.ProxyProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Berim item 10: a config is alive only when real traffic
 * crossed the chain, dead only when the data test ran behind
 * a live entry and failed its full count, and inconclusive
 * in every other shape, ping results included. Deletion
 * takes the dead and nothing else.
 */
class ConfigTesterTest {

    private fun verdict(
        tcpPingMs: Long? = null,
        tcpAttempted: Boolean = false,
        dataDelayMs: Long? = null,
        dataFailures: Int = 0,
        dataFailuresNeeded: Int = 2,
        dataNotTested: Boolean = false,
        noEntry: Boolean = false,
        cancelled: Boolean = false,
    ) = ConfigTester.verdictOf(
        tcpPingMs, tcpAttempted, dataDelayMs, dataFailures,
        dataFailuresNeeded, dataNotTested, noEntry, cancelled,
    )

    @Test
    fun dataSuccessIsAliveEvenWhenPingFailed() {
        // Direct reachability broken, chain working: the
        // exact case the chain exists for.
        assertEquals(
            ConfigTester.Verdict.ALIVE to ConfigTester.Reason.DATA_OK,
            verdict(tcpPingMs = null, tcpAttempted = true, dataDelayMs = 240),
        )
    }

    @Test
    fun fullCountOfDataFailuresIsDead() {
        assertEquals(
            ConfigTester.Verdict.DEAD to ConfigTester.Reason.DATA_FAILED,
            verdict(tcpPingMs = 90, tcpAttempted = true, dataFailures = 2),
        )
        assertEquals(
            ConfigTester.Verdict.DEAD to ConfigTester.Reason.DATA_FAILED,
            verdict(dataFailures = 1, dataFailuresNeeded = 1),
        )
    }

    @Test
    fun oneFailureShortOfTheCountIsInconclusive() {
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.NOT_TESTED,
            verdict(dataFailures = 1, dataFailuresNeeded = 2),
        )
    }

    @Test
    fun failureBesideNotTestedOrDeadEntryIsInconclusive() {
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.NOT_TESTED,
            verdict(dataFailures = 2, dataNotTested = true),
        )
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.NO_ENTRY,
            verdict(dataFailures = 2, noEntry = true),
        )
    }

    @Test
    fun noEntryIsInconclusiveWhateverThePingSaid() {
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.NO_ENTRY,
            verdict(tcpPingMs = 40, tcpAttempted = true, noEntry = true),
        )
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.NO_ENTRY,
            verdict(tcpPingMs = null, tcpAttempted = true, noEntry = true),
        )
    }

    @Test
    fun pingAloneNeverJudges() {
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.TCP_OK_ONLY,
            verdict(tcpPingMs = 40, tcpAttempted = true),
        )
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.TCP_FAILED_ONLY,
            verdict(tcpPingMs = null, tcpAttempted = true),
        )
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.NOT_TESTED,
            verdict(),
        )
    }

    @Test
    fun cancelledJudgesNothing() {
        assertEquals(
            ConfigTester.Verdict.INCONCLUSIVE to ConfigTester.Reason.CANCELLED,
            verdict(dataFailures = 2, cancelled = true),
        )
    }

    private fun result(
        entryId: String,
        raw: String,
        verdict: ConfigTester.Verdict,
    ) = ConfigTester.Result(
        entryId = entryId,
        raw = raw,
        name = "name",
        detail = "VLESS · example.*** : 443",
        protocol = ProxyProtocol.VLESS,
        tcpPingMs = null,
        tcpAttempted = false,
        dataDelayMs = null,
        verdict = verdict,
        reason = ConfigTester.Reason.DATA_FAILED,
    )

    @Test
    fun deadRemovalsTakeOnlyTheDeadGroupedByEntry() {
        val removals = ConfigTester.deadRemovals(
            listOf(
                result("sub1", "raw-a", ConfigTester.Verdict.DEAD),
                result("sub1", "raw-b", ConfigTester.Verdict.ALIVE),
                result("sub1", "raw-c", ConfigTester.Verdict.INCONCLUSIVE),
                result("sub2", "raw-a", ConfigTester.Verdict.DEAD),
                result("one1", "raw-d", ConfigTester.Verdict.DEAD),
            ),
        )
        assertEquals(
            mapOf(
                "sub1" to setOf("raw-a"),
                "sub2" to setOf("raw-a"),
                "one1" to setOf("raw-d"),
            ),
            removals,
        )
        assertTrue(ConfigTester.deadRemovals(emptyList()).isEmpty())
    }

    @Test
    fun resultToStringNeverPrintsTheRaw() {
        val raw = "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443"
        assertFalse(result("sub1", raw, ConfigTester.Verdict.DEAD).toString().contains(raw))
    }

    @Test
    fun socksRequestCarriesDomainWithoutResolving() {
        val request = ConfigTester.socksConnectRequest("example.com", 443)
        assertArrayEquals(
            byteArrayOf(0x05, 0x01, 0x00, 0x03, 11) +
                "example.com".toByteArray(Charsets.UTF_8) +
                byteArrayOf(0x01, 0xBB.toByte()),
            request,
        )
        assertNull(ConfigTester.ipLiteralBytes("example.com"))
    }

    @Test
    fun socksRequestCarriesIpLiterals() {
        assertArrayEquals(
            byteArrayOf(0x05, 0x01, 0x00, 0x01, 203.toByte(), 0, 113, 7, 0x20, 0xFB.toByte()),
            ConfigTester.socksConnectRequest("203.0.113.7", 8443),
        )
        val v6 = ConfigTester.socksConnectRequest("[2001:db8::1]", 443)
        assertEquals(0x04.toByte(), v6[3])
        assertEquals(4 + 16 + 2, v6.size)
    }

    @Test
    fun socksHandshakeAcceptsSuccessReplyOnly() {
        // Greeting reply, then CONNECT success with an IPv4
        // bound address.
        val success = byteArrayOf(
            0x05, 0x00,
            0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0x04, 0x38,
        )
        val sent = ByteArrayOutputStream()
        assertTrue(
            ConfigTester.socksConnectHandshake(
                ByteArrayInputStream(success), sent, "example.com", 443,
            ),
        )
        // Greeting plus the CONNECT request went out.
        assertEquals(3 + 5 + 11 + 2, sent.size())

        val refused = byteArrayOf(0x05, 0x00, 0x05, 0x05, 0x00, 0x01)
        assertFalse(
            ConfigTester.socksConnectHandshake(
                ByteArrayInputStream(refused), ByteArrayOutputStream(),
                "example.com", 443,
            ),
        )
        assertFalse(
            ConfigTester.socksConnectHandshake(
                ByteArrayInputStream(byteArrayOf(0x05)),
                ByteArrayOutputStream(), "example.com", 443,
            ),
        )
    }
}
