// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Subscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Berim items 11 and 10, storage half: the per-entry enable
 * switch migrates old stores to enabled, and dead-config
 * removal keeps a URL subscription's link while an emptied
 * pasted list goes whole.
 */
class SubscriptionsEnabledTest {

    @Test
    fun storeWrittenBeforeTheSwitchReadsEnabled() {
        // No enabled field: the only state an old entry had.
        assertTrue(Subscriptions.storedEnabled(hasField = false, value = false))
        assertTrue(Subscriptions.storedEnabled(hasField = false, value = true))
    }

    @Test
    fun storedSwitchValueStands() {
        assertTrue(Subscriptions.storedEnabled(hasField = true, value = true))
        assertFalse(Subscriptions.storedEnabled(hasField = true, value = false))
    }

    @Test
    fun removalKeepsStoredOrderAndOnlyNamedRawsGo() {
        val configs = listOf("a", "b", "c", "d")
        assertEquals(
            listOf("a", "c"),
            Subscriptions.configsAfterRemoval(configs, setOf("b", "d", "missing")),
        )
        assertEquals(configs, Subscriptions.configsAfterRemoval(configs, emptySet()))
        assertEquals(
            emptyList<String>(),
            Subscriptions.configsAfterRemoval(configs, configs.toSet()),
        )
    }

    @Test
    fun emptiedUrlSubscriptionKeepsItsLink() {
        assertFalse(
            Subscriptions.entryRemovedWhenEmptied(
                Subscriptions.Kind.SUB, hasUrl = true, remainingConfigs = 0,
            ),
        )
    }

    @Test
    fun emptiedPastedListAndSingleGoWhole() {
        assertTrue(
            Subscriptions.entryRemovedWhenEmptied(
                Subscriptions.Kind.SUB, hasUrl = false, remainingConfigs = 0,
            ),
        )
        assertTrue(
            Subscriptions.entryRemovedWhenEmptied(
                Subscriptions.Kind.SINGLE, hasUrl = false, remainingConfigs = 0,
            ),
        )
    }

    @Test
    fun entryWithConfigsLeftAlwaysStands() {
        for (kind in Subscriptions.Kind.values()) {
            for (hasUrl in listOf(true, false)) {
                assertFalse(
                    Subscriptions.entryRemovedWhenEmptied(kind, hasUrl, 1),
                )
            }
        }
    }
}
