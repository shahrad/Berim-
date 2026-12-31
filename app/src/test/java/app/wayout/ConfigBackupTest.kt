// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.ConfigBackup
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Berim item 32, pure half: the versioned backup JSON
 * builds and parses back whole, and a damaged or foreign
 * file is refused with a plain reason before any entry is
 * attempted. The Context roads (export snapshot, merge
 * through Subscriptions.add) are device work.
 */
class ConfigBackupTest {

    private fun sample(): ConfigBackup.BackupData = ConfigBackup.BackupData(
        exportedAt = 1_700_000_000_000L,
        entries = listOf(
            ConfigBackup.BackupEntry(
                kind = ConfigBackup.BackupEntry.Kind.SUBSCRIPTION,
                name = "اشتراک من",
                enabled = false,
                url = "https://panel.example/sub?token=secret123",
                configs = listOf("vless://a@example.com:443#one"),
                autoUpdate = true,
                updateIntervalMinutes = 360L,
            ),
            ConfigBackup.BackupEntry(
                kind = ConfigBackup.BackupEntry.Kind.LIST,
                name = "Pasted list",
                enabled = true,
                configs = listOf(
                    "trojan://pw@example.com:443#two",
                    "ss://abc@example.com:8388#three",
                ),
            ),
            ConfigBackup.BackupEntry(
                kind = ConfigBackup.BackupEntry.Kind.SINGLE,
                name = "تکی",
                enabled = true,
                config = "hy2://pw@example.com:443#four",
            ),
        ),
        invalidEntries = 0,
    )

    @Test
    fun roundTripKeepsEveryEntryWhole() {
        val parsed = ConfigBackup.parseJson(ConfigBackup.buildJson(sample()))
        assertEquals(1_700_000_000_000L, parsed.exportedAt)
        assertEquals(0, parsed.invalidEntries)
        assertEquals(3, parsed.entries.size)

        val sub = parsed.entries[0]
        assertEquals(ConfigBackup.BackupEntry.Kind.SUBSCRIPTION, sub.kind)
        assertEquals("اشتراک من", sub.name)
        assertFalse(sub.enabled)
        assertEquals("https://panel.example/sub?token=secret123", sub.url)
        assertEquals(listOf("vless://a@example.com:443#one"), sub.configs)
        assertTrue(sub.autoUpdate)
        assertEquals(360L, sub.updateIntervalMinutes)

        val list = parsed.entries[1]
        assertEquals(ConfigBackup.BackupEntry.Kind.LIST, list.kind)
        assertTrue(list.enabled)
        assertEquals(2, list.configs.size)

        val single = parsed.entries[2]
        assertEquals(ConfigBackup.BackupEntry.Kind.SINGLE, single.kind)
        assertEquals("hy2://pw@example.com:443#four", single.config)
    }

    @Test
    fun headerNamesAppKindAndVersion() {
        val root = JSONObject(ConfigBackup.buildJson(sample()))
        assertEquals("berim", root.getString("app"))
        assertEquals("config-backup", root.getString("kind"))
        assertEquals(1, root.getInt("version"))
        assertEquals(ConfigBackup.FORMAT_VERSION, root.getInt("version"))
    }

    @Test
    fun emptyBackupRoundTrips() {
        val text = ConfigBackup.buildJson(
            ConfigBackup.BackupData(0L, emptyList(), 0),
        )
        val parsed = ConfigBackup.parseJson(text)
        assertTrue(parsed.entries.isEmpty())
        assertEquals(0, parsed.invalidEntries)
    }

    private fun refused(text: String, reasonPart: String) {
        try {
            ConfigBackup.parseJson(text)
            fail("expected refusal for: $reasonPart")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "reason '${e.message}' should mention '$reasonPart'",
                e.message.orEmpty().contains(reasonPart),
            )
        }
    }

    @Test
    fun foreignAndDamagedFilesAreRefusedPlainly() {
        refused("", "empty")
        refused("   \n ", "empty")
        refused("not json at all", "not a Berim config backup")
        refused("[1,2,3]", "not a Berim config backup")
        refused(
            """{"app":"other","kind":"config-backup","version":1,"entries":[]}""",
            "not a Berim config backup",
        )
        refused(
            """{"app":"berim","kind":"something-else","version":1,"entries":[]}""",
            "not a Berim config backup",
        )
        refused(
            """{"app":"berim","kind":"config-backup","entries":[]}""",
            "damaged",
        )
        refused(
            """{"app":"berim","kind":"config-backup","version":1}""",
            "damaged",
        )
        refused(
            """{"app":"berim","kind":"config-backup","version":0,"entries":[]}""",
            "damaged",
        )
    }

    @Test
    fun newerFormatVersionIsRefusedByName() {
        refused(
            """{"app":"berim","kind":"config-backup","version":2,"entries":[]}""",
            "newer version",
        )
    }

    @Test
    fun damagedEntriesAreCountedAndSoundOnesKept() {
        val text = """
            {"app":"berim","kind":"config-backup","version":1,"entries":[
              {"kind":"single","config":"vless://a@example.com:443#ok"},
              {"kind":"mystery","config":"vless://a@example.com:443#x"},
              {"kind":"subscription","name":"no url"},
              {"kind":"subscription","url":"vless://not-a-url"},
              {"kind":"single","config":"  "},
              {"kind":"list","configs":[]},
              {"kind":"list","configs":["vless://a@example.com:443#y",42]},
              "not an object"
            ]}
        """.trimIndent()
        val parsed = ConfigBackup.parseJson(text)
        assertEquals(1, parsed.entries.size)
        assertEquals(7, parsed.invalidEntries)
        assertEquals(
            "vless://a@example.com:443#ok", parsed.entries[0].config,
        )
    }

    @Test
    fun absentSwitchesReadAsTheStoreDefaults() {
        val text = """
            {"app":"berim","kind":"config-backup","version":1,"entries":[
              {"kind":"subscription","url":"https://panel.example/sub"},
              {"kind":"single","config":"vless://a@example.com:443#x"}
            ]}
        """.trimIndent()
        val parsed = ConfigBackup.parseJson(text)
        assertEquals(2, parsed.entries.size)
        // No enabled field: enabled, the store migration rule.
        assertTrue(parsed.entries.all { it.enabled })
        assertFalse(parsed.entries[0].autoUpdate)
        assertNull(parsed.entries[0].name)
        assertTrue(parsed.entries[0].configs.isEmpty())
    }

    @Test
    fun listConfigsDedupeAndIntervalClamps() {
        val text = """
            {"app":"berim","kind":"config-backup","version":1,"entries":[
              {"kind":"list","configs":[
                "vless://a@example.com:443#x",
                "vless://a@example.com:443#x",
                " trojan://pw@example.com:443#y "
              ]},
              {"kind":"subscription","url":"https://panel.example/sub",
               "updateIntervalMinutes":1}
            ]}
        """.trimIndent()
        val parsed = ConfigBackup.parseJson(text)
        assertEquals(
            listOf(
                "vless://a@example.com:443#x",
                "trojan://pw@example.com:443#y",
            ),
            parsed.entries[0].configs,
        )
        assertEquals(15L, parsed.entries[1].updateIntervalMinutes)
    }
}
