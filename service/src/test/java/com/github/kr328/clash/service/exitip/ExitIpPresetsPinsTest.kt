package com.github.kr328.clash.service.exitip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitIpPresetsPinsTest {
    // ------------------------------------------------------------------ pins store (v2)

    @Test
    fun readsLegacyV1PinsFileAsManualPinsWithDefaultAuto() {
        val store = parseExitIpPinStore("""{"pins":{"Good.Example.com.":" 1.2.3.4 ","bad host":"5.6.7.8","x.example.com":123}}""")
        assertEquals(mapOf("good.example.com" to "1.2.3.4"), store.pins)
        assertEquals("manual", store.items["good.example.com"]?.source)
        assertFalse(store.auto.enabled)
        assertEquals(EXIT_IP_DEFAULT_INTERVAL_MINUTES, store.auto.intervalMinutes)
        assertEquals(0L, store.auto.lastRunAt)
        assertEquals("", store.auto.lastResult)
    }

    @Test
    fun parsesV2StoreWithItemsAndAuto() {
        val raw = """
            {
              "version": 2,
              "auto": { "enabled": true, "intervalMinutes": 999, "lastRunAt": 1700000000000, "lastResult": "checked 3 auto pin(s)" },
              "pins": { "Hkv6c.Example.com.": "48.198.72.124", "jp.example.com": "20.1.2.3" },
              "items": {
                "hkv6c.example.com": {
                  "source": "auto",
                  "target": { "id": "generic", "name": "ipify", "url": "https://api.ipify.org?format=json", "okStatuses": [200] },
                  "node": "US-A",
                  "delayMs": 477,
                  "timeoutSeconds": 99,
                  "pinnedAt": 1700000000000,
                  "lastCheckAt": 1700000001000,
                  "lastCheckState": "failed",
                  "lastCheckDetail": "failed · HTTP 403",
                  "lastSwitchAt": 1700000001000,
                  "lastSwitchFrom": "1.1.1.1",
                  "lastSwitchReason": "pinned IP 1.1.1.1 is failed; switching to cached candidate",
                  "lastError": "",
                  "status": "ok",
                  "candidates": ["48.198.72.124", "not-an-ip", "48.198.72.124", "20.1.2.3"]
                },
                "jp.example.com": { "source": "bogus", "status": "weird", "candidates": "nope" }
              }
            }
        """.trimIndent()
        val store = parseExitIpPinStore(raw)
        assertEquals(listOf("hkv6c.example.com", "jp.example.com"), store.pins.keys.toList())
        // interval clamped to 1..60
        assertTrue(store.auto.enabled)
        assertEquals(60, store.auto.intervalMinutes)
        assertEquals(1700000000000L, store.auto.lastRunAt)
        assertEquals("checked 3 auto pin(s)", store.auto.lastResult)

        val meta = store.items["hkv6c.example.com"]!!
        assertEquals("auto", meta.source)
        assertEquals("ipify", meta.target?.name)
        assertEquals(listOf(200), meta.target?.okStatuses)
        assertEquals("US-A", meta.node)
        assertEquals(477L, meta.delayMs)
        // timeoutSeconds is clamped to 3..30
        assertEquals(30, meta.timeoutSeconds)
        assertEquals("failed", meta.lastCheckState)
        assertEquals("1.1.1.1", meta.lastSwitchFrom)
        assertEquals("ok", meta.status)
        assertEquals(listOf("48.198.72.124", "20.1.2.3"), meta.candidates)

        val other = store.items["jp.example.com"]!!
        assertEquals("manual", other.source)
        assertEquals("", other.status)
        assertEquals(emptyList<String>(), other.candidates)
    }

    @Test
    fun corruptOrEmptyStoreFallsBackToDefaults() {
        assertEquals(ExitIpPinStore(), parseExitIpPinStore(null))
        assertEquals(ExitIpPinStore(), parseExitIpPinStore(""))
        assertEquals(ExitIpPinStore(), parseExitIpPinStore("not json"))
        assertEquals(ExitIpPinStore(), parseExitIpPinStore("[]"))
        assertEquals(ExitIpPinStore(), parseExitIpPinStore("""{"pins":"oops"}"""))
    }

    @Test
    fun savesV2StoreAndRoundTrips() {
        val store = ExitIpPinStore(
            pins = linkedMapOf("hkv6c.example.com" to "48.198.72.124", "jp.example.com" to "20.1.2.3"),
            items = linkedMapOf(
                "hkv6c.example.com" to ExitIpPinMeta(
                    source = "auto",
                    target = EXIT_IP_GENERIC_TARGET.copy(name = "ipify", okStatuses = listOf(200)),
                    node = "US-A",
                    delayMs = 477,
                    timeoutSeconds = 8,
                    pinnedAt = 100,
                    lastCheckAt = 200,
                    lastCheckState = "ok",
                    lastCheckDetail = "ok · HTTP 200 · 477 ms · egress 48.198.72.124",
                    status = "ok",
                    candidates = listOf("48.198.72.124", "20.1.2.3"),
                ),
                "jp.example.com" to ExitIpPinMeta(source = "manual", delayMs = 12),
            ),
            auto = ExitIpAutoSettings(enabled = true, intervalMinutes = 5, lastRunAt = 300, lastResult = "keep 2"),
            mode = EXIT_IP_MODE_AUTO,
            enabledHosts = listOf("hkv6c.example.com", "jp.example.com"),
        )
        val text = saveExitIpPinStoreToJson(store)
        assertTrue(text.contains("\"version\": 3"))
        assertTrue(text.contains("\"mode\": \"auto\""))
        assertTrue(text.contains("\"enabledHosts\""))
        assertTrue(text.contains("\"auto\""))
        assertTrue(text.contains("\"pins\""))
        assertTrue(text.contains("\"items\""))
        assertTrue(text.contains("\"source\": \"auto\""))
        assertTrue(text.contains("\"candidates\""))

        val parsed = parseExitIpPinStore(text)
        assertEquals(store, parsed)
    }

    @Test
    fun legacyPinsHelpersStillWorkAndKeepV2Shape() {
        val pins = linkedMapOf("node.example.com" to "9.9.9.9", "other.example.com" to "1.2.3.4")
        val text = saveExitIpPinsToJson(pins)
        assertEquals(pins, loadExitIpPinsFromJson(text))
        val store = parseExitIpPinStore(text)
        assertEquals("manual", store.items["node.example.com"]?.source)
    }

    // ------------------------------------------------------------------ custom presets

    @Test
    fun parsesPresetsSkippingInvalidAndDuplicateIds() {
        val longKeyword = "x".repeat(200)
        val raw = """
            {
              "version": 1,
              "presets": [
                { "id": "p-1", "name": "ipify JSON", "url": "https://api.ipify.org?format=json", "okKeywords": ["ip"], "okStatuses": [200], "followRedirects": false, "createdAt": 10, "updatedAt": 20 },
                { "id": "p-1", "name": "duplicate id", "url": "https://example.com/" },
                { "id": "bad id!", "name": "bad id", "url": "https://example.com/" },
                { "id": "p-2", "name": "", "url": "https://example.com/" },
                { "id": "p-3", "name": "bad url", "url": "ftp://example.com/" },
                { "id": "p-4", "name": "  hanime1  ", "url": "https://hanime1.me/", "okKeywords": [" Hanime1 ", "hanime1", "$longKeyword"] }
              ]
            }
        """.trimIndent()
        val presets = parseExitIpPresets(raw)
        assertEquals(listOf("p-1", "p-4"), presets.map { it.id })
        val first = presets[0]
        assertEquals("ipify JSON", first.name)
        assertEquals(listOf("ip"), first.okKeywords)
        assertEquals(listOf(200), first.okStatuses)
        assertFalse(first.followRedirects)
        assertTrue(first.cfChallengeDetection)
        assertEquals(10L, first.createdAt)
        assertEquals(20L, first.updatedAt)
        val second = presets[1]
        assertEquals("hanime1", second.name)
        assertEquals(listOf("hanime1"), second.okKeywords)
        assertEquals(second.createdAt, second.updatedAt)
    }

    @Test
    fun acceptsBareArrayAndFallsBackOnCorruptPresets() {
        val list = parseExitIpPresets(
            """[{"id":"p-1","name":"a","url":"https://example.com/"},{"id":"p-2","name":"b","url":"http://example.org/x"}]"""
        )
        assertEquals(listOf("p-1", "p-2"), list.map { it.id })
        assertEquals(emptyList<ExitIpCustomPreset>(), parseExitIpPresets(null))
        assertEquals(emptyList<ExitIpCustomPreset>(), parseExitIpPresets("not json"))
        assertEquals(emptyList<ExitIpCustomPreset>(), parseExitIpPresets("""{"presets": "oops"}"""))
        assertEquals(emptyList<ExitIpCustomPreset>(), parseExitIpPresets("""{"version":1}"""))
    }

    @Test
    fun savesPresetsAndRoundTrips() {
        val presets = listOf(
            ExitIpCustomPreset(
                id = "p-1", name = "ipify JSON", url = "https://api.ipify.org?format=json",
                bannedKeywords = emptyList(), okKeywords = listOf("ip"), blockedKeywords = listOf("just a moment"),
                okStatuses = listOf(200), followRedirects = false, cfChallengeDetection = true,
                createdAt = 100, updatedAt = 200,
            ),
        )
        val text = saveExitIpPresetsToJson(presets)
        assertTrue(text.contains("\"version\": 1"))
        assertEquals(presets, parseExitIpPresets(text))
    }

    @Test
    fun upsertCreatesAndUpdatesPresetKeepingCreatedAt() {
        val created = upsertExitIpPresetList(
            emptyList(),
            ExitIpPresetInput(
                name = " ipify ", url = " https://api.ipify.org?format=json ",
                okKeywords = listOf("IP"), okStatuses = listOf(200, 999), followRedirects = false,
            ),
            now = 1000,
        )
        val list = created.first
        val preset = created.second
        assertEquals(1, list.size)
        assertEquals("ipify", preset.name)
        assertEquals("https://api.ipify.org?format=json", preset.url)
        assertEquals(listOf("ip"), preset.okKeywords)
        assertEquals(listOf(200), preset.okStatuses)
        assertFalse(preset.followRedirects)
        assertTrue(preset.id.startsWith("p-"))
        assertEquals(1000L, preset.createdAt)
        assertEquals(1000L, preset.updatedAt)

        // Update by id keeps createdAt, bumps updatedAt, replaces fields.
        val updated = upsertExitIpPresetList(
            list,
            ExitIpPresetInput(
                id = preset.id, name = "ipify v2", url = "https://api.ipify.org?format=json",
                okKeywords = listOf("ip"), okStatuses = listOf(200), followRedirects = false,
            ),
            now = 2000,
        )
        assertEquals(1, updated.first.size)
        assertEquals(preset.id, updated.second.id)
        assertEquals("ipify v2", updated.second.name)
        assertEquals(1000L, updated.second.createdAt)
        assertEquals(2000L, updated.second.updatedAt)

        // Requested valid id is honored for a new preset.
        val withId = upsertExitIpPresetList(
            emptyList(),
            ExitIpPresetInput(id = "my-preset", name = "x", url = "https://example.com/"),
            now = 3000,
        )
        assertEquals("my-preset", withId.second.id)

        // Invalid id for a new preset is replaced by a generated one.
        val withBadId = upsertExitIpPresetList(
            emptyList(),
            ExitIpPresetInput(id = "bad id!", name = "x", url = "https://example.com/"),
            now = 3000,
        )
        assertTrue(withBadId.second.id.startsWith("p-"))
    }

    @Test
    fun rejectsInvalidPresetInput() {
        try {
            upsertExitIpPresetList(emptyList(), ExitIpPresetInput(name = " ", url = "https://example.com/"))
            throw AssertionError("expected failure for empty name")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
        }
        try {
            upsertExitIpPresetList(emptyList(), ExitIpPresetInput(name = "x", url = "javascript:alert(1)"))
            throw AssertionError("expected failure for invalid url")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun deletesPresetFromListById() {
        val list = listOf(
            ExitIpCustomPreset(id = "p-1", name = "a", url = "https://example.com/"),
            ExitIpCustomPreset(id = "p-2", name = "b", url = "https://example.org/"),
        )
        assertEquals(listOf("p-2"), deleteExitIpPresetFromList(list, "p-1").map { it.id })
        assertEquals(2, deleteExitIpPresetFromList(list, "missing").size)
        assertNull(parseExitIpPreset(kotlinx.serialization.json.Json.parseToJsonElement("{\"id\":\"p-9\"}")))
    }
}
