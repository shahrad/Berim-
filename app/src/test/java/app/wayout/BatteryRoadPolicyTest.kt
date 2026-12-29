// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Battery banner regressions (user report 2026-12-20): the
 * banner stayed after a vendor switch was approved, Samsung
 * opened an empty vendor screen before the working system
 * dialog, and the launcher ring corners were shaved by the
 * Samsung mask while a shrunk ring stranded inside a navy
 * gap on Xiaomi. The policy pins standard-dialog-first, the
 * Xiaomi readable-fact exception, banner visibility from
 * readable facts only, bounded OEM-lag rechecks, and the
 * edge-bleed icon frame that adapts to each launcher mask.
 */
class BatteryRoadPolicyTest {

    @Test
    fun samsungLeadsWithStandardDialog() {
        assertEquals(
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
            BatteryRoadPolicy.roadOrder("samsung", vendorRoadOpened = false),
        )
        assertEquals(
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
            BatteryRoadPolicy.roadOrder("samsung", vendorRoadOpened = true),
        )
    }

    @Test
    fun otherVendorsLeadWithStandardDialog() {
        for (family in listOf("huawei", "honor", "oppo", "vivo", "oneplus", "asus", "other")) {
            assertEquals(
                family,
                BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
                BatteryRoadPolicy.roadOrder(family, vendorRoadOpened = false),
            )
        }
    }

    @Test
    fun xiaomiVendorPageLeadsOnlyUntilItOpenedOnce() {
        assertEquals(
            BatteryRoadPolicy.RoadOrder.VENDOR_FIRST,
            BatteryRoadPolicy.roadOrder("xiaomi", vendorRoadOpened = false),
        )
        assertEquals(
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
            BatteryRoadPolicy.roadOrder("xiaomi", vendorRoadOpened = true),
        )
    }

    @Test
    fun bannerHidesOnEitherReadableExemption() {
        assertFalse(BatteryRoadPolicy.bannerVisible(aospExempt = true, xiaomiNoRestrict = false))
        assertFalse(BatteryRoadPolicy.bannerVisible(aospExempt = true, xiaomiNoRestrict = null))
        assertFalse(BatteryRoadPolicy.bannerVisible(aospExempt = false, xiaomiNoRestrict = true))
        assertTrue(BatteryRoadPolicy.bannerVisible(aospExempt = false, xiaomiNoRestrict = false))
        assertTrue(BatteryRoadPolicy.bannerVisible(aospExempt = false, xiaomiNoRestrict = null))
    }

    @Test
    fun rechecksAreBoundedAndCoverOemLag() {
        assertEquals(listOf(0L, 500L, 2_000L, 5_000L), BatteryRoadPolicy.recheckDelaysMs)
    }

    @Test
    fun launcherFrameBleedsToMaskEdge() {
        // Unit tests run from the app module directory in CI;
        // accept the repo root too so the check is honest in
        // both. Berim icon: the deep-teal background bleeds
        // to the 108dp canvas edge, cut by each launcher mask,
        // and the double chevron foreground carries its safe
        // zone inside its own PNG, so no extra inset and no
        // fixed-inset ring vector (what clipped on Samsung
        // and gapped on Xiaomi upstream).
        val drawableDirs = listOf(
            File("src/main/res/drawable"),
            File("app/src/main/res/drawable"),
        )
        val dir = drawableDirs.firstOrNull { it.exists() }
            ?: error("drawable dir not found from ${File(".").absolutePath}")
        assertFalse(File(dir, "ic_launcher_ring.xml").exists())
        val background = File(dir, "ic_launcher_background.xml").readText()
        assertTrue(background.contains("#0B2E2A"))
        val inset = File(dir, "ic_launcher_foreground_inset.xml").readText()
        assertTrue(inset.contains("android:inset=\"0%\""))
        val framed = File(dir, "ic_launcher_foreground_framed.xml").readText()
        assertFalse(framed.contains("ic_launcher_ring"))
        // Themed icons: every launcher that tints icons
        // (Pixel, Nothing, Samsung and the rest) needs the
        // monochrome silhouette, or the icon stays full color
        // among themed neighbors, and newer Android auto
        // themes the detailed artwork into mud instead.
        val mono = File(dir, "ic_launcher_monochrome_inset.xml").readText()
        assertTrue(mono.contains("@mipmap/ic_launcher_monochrome"))
        assertTrue(mono.contains("android:inset=\"0%\""))
        val anydpi = File(dir.parentFile, "mipmap-anydpi-v26")
        for (name in listOf("ic_launcher.xml", "ic_launcher_round.xml")) {
            assertTrue(File(anydpi, name).readText().contains("<monochrome"))
        }
    }
}
