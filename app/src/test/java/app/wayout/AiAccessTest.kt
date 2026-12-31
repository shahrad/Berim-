// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.AiAccess
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Berim item 26, engine half: the AI-access verdict is
 * three-valued and never guesses. A country-refusal sign in
 * the body is blocked at any status, an answering service is
 * accessible, and a bare 403, a 5xx or no answer at all is
 * unknown, not a blocked claim on hiccup evidence.
 */
class AiAccessTest {

    @Test
    fun servicesStandInProbeOrder() {
        assertEquals(
            listOf(
                "chatgpt.com",
                "claude.ai",
                "gemini.google.com",
                "copilot.microsoft.com",
                "www.perplexity.ai",
                "grok.com",
                "chat.deepseek.com",
                "www.meta.ai",
            ),
            AiAccess.SERVICES.map { it.host },
        )
    }

    @Test
    fun refusalSignsAreBlockedAtAnyStatus() {
        assertEquals(
            AiAccess.Status.BLOCKED,
            AiAccess.classify(403, """{"error":"unsupported_country"}"""),
        )
        // Several services serve the refusal page as a 200.
        assertEquals(
            AiAccess.Status.BLOCKED,
            AiAccess.classify(200, "Claude is not available in your country."),
        )
        assertEquals(
            AiAccess.Status.BLOCKED,
            AiAccess.classify(200, "Gemini isn't available in your country yet"),
        )
        assertEquals(
            AiAccess.Status.BLOCKED,
            AiAccess.classify(403, "<title>Access Denied</title>"),
        )
        assertEquals(
            AiAccess.Status.BLOCKED,
            AiAccess.classify(null, "This service is not available in your region."),
        )
    }

    @Test
    fun answeringServiceIsAccessible() {
        assertEquals(AiAccess.Status.ACCESSIBLE, AiAccess.classify(200, "<html>app</html>"))
        assertEquals(AiAccess.Status.ACCESSIBLE, AiAccess.classify(302, ""))
        assertEquals(AiAccess.Status.ACCESSIBLE, AiAccess.classify(401, ""))
        assertEquals(AiAccess.Status.ACCESSIBLE, AiAccess.classify(429, ""))
    }

    @Test
    fun legalRefusalStatusIsBlocked() {
        assertEquals(AiAccess.Status.BLOCKED, AiAccess.classify(451, ""))
    }

    @Test
    fun ambiguousAnswersAreUnknownNeverBlocked() {
        // A bare 403 may be a bot wall, not a country wall.
        assertEquals(AiAccess.Status.UNKNOWN, AiAccess.classify(403, "Attention Required"))
        assertEquals(AiAccess.Status.UNKNOWN, AiAccess.classify(500, ""))
        assertEquals(AiAccess.Status.UNKNOWN, AiAccess.classify(404, ""))
        assertEquals(AiAccess.Status.UNKNOWN, AiAccess.classify(null, null))
        assertEquals(AiAccess.Status.UNKNOWN, AiAccess.classify(null, ""))
    }
}
