package com.github.kr328.clash.service.exitip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v3 store migration, enabled hosts, home-screen derivations (pure JVM tests). */
class ExitIpHomeSettingsTest {
    // ------------------------------------------------------------------ mode

    @Test
    fun normalizeModeFallsBackToManual() {
        assertEquals(EXIT_IP_MODE_AUTO, normalizeExitIpMode("auto"))
        assertEquals(EXIT_IP_MODE_AUTO, normalizeExitIpMode(" AUTO "))
        assertEquals(EXIT_IP_MODE_MANUAL, normalizeExitIpMode("manual"))
        assertEquals(EXIT_IP_MODE_OFF, normalizeExitIpMode("off"))
        assertEquals(EXIT_IP_MODE_MANUAL, normalizeExitIpMode("bogus"))
        assertEquals(EXIT_IP_MODE_MANUAL, normalizeExitIpMode(""))
        assertEquals(EXIT_IP_MODE_MANUAL, normalizeExitIpMode(null))
    }

    @Test
    fun legacyMigrationMapsAutoEnabledAndPinsToModes() {
        // explicit stored mode always wins
        assertEquals(EXIT_IP_MODE_AUTO, migrateExitIpMode("auto", false))
        assertEquals(EXIT_IP_MODE_OFF, migrateExitIpMode("off", true))
        assertEquals(EXIT_IP_MODE_MANUAL, migrateExitIpMode("manual", true))
        // legacy (no stored mode): auto.enabled=true -> auto; otherwise manual (pins or not)
        assertEquals(EXIT_IP_MODE_AUTO, migrateExitIpMode(null, true))
        assertEquals(EXIT_IP_MODE_MANUAL, migrateExitIpMode(null, false))
        // invalid stored mode falls back to the legacy auto.enabled flag
        assertEquals(EXIT_IP_MODE_AUTO, migrateExitIpMode("bogus", true))
        assertEquals(EXIT_IP_MODE_MANUAL, migrateExitIpMode("bogus", false))
        assertEquals(EXIT_IP_MODE_MANUAL, migrateExitIpMode("", false))
    }

    // ------------------------------------------------------------------ v2 -> v3 store

    @Test
    fun legacyV2WithAutoEnabledMigratesToAutoAndEnablesPinnedHosts() {
        val raw = """
            { "version": 2, "auto": { "enabled": true, "intervalMinutes": 7 },
              "pins": { "A.example.com.": "1.2.3.4", "b.example.com": "5.6.7.8" }, "items": {} }
        """.trimIndent()
        val store = parseExitIpPinStore(raw)
        assertEquals(EXIT_IP_MODE_AUTO, store.mode)
        assertTrue(store.auto.enabled)
        assertEquals(7, store.auto.intervalMinutes)
        assertEquals(listOf("a.example.com", "b.example.com"), store.enabledHosts)
        assertEquals(null, store.target)
    }

    @Test
    fun legacyV2WithPinsAndAutoDisabledMigratesToManualWithPinnedHostsEnabled() {
        val raw = """
            { "version": 2, "auto": { "enabled": false },
              "pins": { "a.example.com": "1.2.3.4" }, "items": {} }
        """.trimIndent()
        val store = parseExitIpPinStore(raw)
        assertEquals(EXIT_IP_MODE_MANUAL, store.mode)
        assertFalse(store.auto.enabled)
        assertEquals(listOf("a.example.com"), store.enabledHosts)
    }

    @Test
    fun legacyV2WithoutPinsMigratesToManualAndNoEnabledHosts() {
        val store = parseExitIpPinStore("""{"version":2,"auto":{"enabled":false},"pins":{},"items":{}}""")
        assertEquals(EXIT_IP_MODE_MANUAL, store.mode)
        assertEquals(emptyList<String>(), store.enabledHosts)
        // same as a fresh file / missing file
        assertEquals(ExitIpPinStore(), store)
        assertEquals(ExitIpPinStore(), parseExitIpPinStore(null))
        assertEquals(EXIT_IP_MODE_MANUAL, ExitIpPinStore().mode)
    }

    @Test
    fun v3EmptyEnabledHostsIsKeptNotDerivedFromPins() {
        val raw = """
            { "version": 3, "mode": "manual", "enabledHosts": [],
              "pins": { "a.example.com": "1.2.3.4" }, "items": {} }
        """.trimIndent()
        val store = parseExitIpPinStore(raw)
        assertEquals(EXIT_IP_MODE_MANUAL, store.mode)
        assertEquals(emptyList<String>(), store.enabledHosts)
        assertEquals(mapOf("a.example.com" to "1.2.3.4"), store.pins)
    }

    @Test
    fun corruptEnabledHostsFallsBackToPinnedHosts() {
        val store = parseExitIpPinStore(
            """{"version":3,"mode":"auto","enabledHosts":"oops","pins":{"a.example.com":"1.2.3.4"},"items":{}}"""
        )
        assertEquals(EXIT_IP_MODE_AUTO, store.mode)
        assertEquals(listOf("a.example.com"), store.enabledHosts)
    }

    @Test
    fun v3StoreRoundTripsModeEnabledHostsAndTarget() {
        val target = EXIT_IP_GENERIC_TARGET.copy(name = "ipify", url = "https://api.ipify.org?format=json", okStatuses = listOf(200))
        val store = ExitIpPinStore(
            pins = linkedMapOf("a.example.com" to "1.2.3.4"),
            items = linkedMapOf("a.example.com" to ExitIpPinMeta(source = "auto", status = "ok", delayMs = 321)),
            auto = ExitIpAutoSettings(enabled = true, intervalMinutes = 9, lastRunAt = 55, lastResult = "keep 1"),
            mode = EXIT_IP_MODE_AUTO,
            enabledHosts = listOf("a.example.com", "b.example.com"),
            target = target,
        )
        val text = saveExitIpPinStoreToJson(store)
        assertTrue(text.contains("\"version\": 3"))
        val parsed = parseExitIpPinStore(text)
        assertEquals(store, parsed)
        assertEquals(target, parsed.target)
        assertEquals(EXIT_IP_MODE_AUTO, parsed.mode)
        assertEquals(listOf("a.example.com", "b.example.com"), parsed.enabledHosts)

        // off mode keeps pins but mirrors auto.enabled=false
        val off = store.copy(mode = EXIT_IP_MODE_OFF)
        val parsedOff = parseExitIpPinStore(saveExitIpPinStoreToJson(off))
        assertEquals(EXIT_IP_MODE_OFF, parsedOff.mode)
        assertFalse(parsedOff.auto.enabled)
        assertEquals(store.pins, parsedOff.pins)
        assertEquals(store.enabledHosts, parsedOff.enabledHosts)
    }

    @Test
    fun sanitizeEnabledHostsNormalizesDedupesAndCaps() {
        val cleaned = sanitizeExitIpEnabledHosts(
            listOf("A.Example.com.", " a.example.com ", "not a host", "1.2.3.4", "b.example.org", "", "b.example.org")
        )
        assertEquals(listOf("a.example.com", "b.example.org"), cleaned)
        assertEquals(emptyList<String>(), sanitizeExitIpEnabledHosts(null))
        assertEquals(emptyList<String>(), sanitizeExitIpEnabledHosts(emptyList()))

        val many = (0 until EXIT_IP_MAX_ENABLED_HOSTS + 20).map { "h$it.example.com" }
        assertEquals(EXIT_IP_MAX_ENABLED_HOSTS, sanitizeExitIpEnabledHosts(many).size)
    }

    // ------------------------------------------------------------------ effective pins

    @Test
    fun effectivePinsRespectModeAndEnabledHosts() {
        val store = ExitIpPinStore(
            pins = linkedMapOf("a.example.com" to "1.2.3.4", "b.example.com" to "5.6.7.8"),
            mode = EXIT_IP_MODE_MANUAL,
            enabledHosts = listOf("a.example.com"),
        )
        assertEquals(mapOf("a.example.com" to "1.2.3.4"), effectiveExitIpPins(store))
        // disabled host keeps its pin in the store, it is just not applied
        assertEquals("5.6.7.8", store.pins["b.example.com"])

        assertEquals(emptyMap<String, String>(), effectiveExitIpPins(store.copy(mode = EXIT_IP_MODE_OFF)))
        assertEquals(emptyMap<String, String>(), effectiveExitIpPins(store.copy(enabledHosts = emptyList())))
        assertEquals(
            mapOf("a.example.com" to "1.2.3.4", "b.example.com" to "5.6.7.8"),
            effectiveExitIpPins(store.copy(mode = EXIT_IP_MODE_AUTO, enabledHosts = listOf("a.example.com", "b.example.com")))
        )
        // legacy blank mode behaves like manual
        assertEquals(mapOf("a.example.com" to "1.2.3.4"), effectiveExitIpPins(store.copy(mode = "")))
    }

    // ------------------------------------------------------------------ target helpers

    @Test
    fun targetInputRoundTripsBuiltinsGenericAndCustom() {
        for (builtin in listOf(EXIT_IP_EHENTAI_TARGET, EXIT_IP_HANIME1_TARGET, EXIT_IP_GENERIC_TARGET)) {
            assertEquals(builtin, normalizeExitIpTarget(exitIpTargetToInput(builtin)))
        }
        val generic = EXIT_IP_GENERIC_TARGET.copy(name = "ipify", url = "https://api.ipify.org?format=json", okStatuses = listOf(200))
        assertEquals(generic, normalizeExitIpTarget(exitIpTargetToInput(generic)))

        val custom = ExitIpProbeTarget(
            id = "custom", name = "my target", url = "https://example.com/check",
            bannedKeywords = listOf("banned"), okKeywords = listOf("ok"), blockedKeywords = listOf("blocked"),
            okStatuses = listOf(200, 204), followRedirects = false, cfChallengeDetection = false,
        )
        assertEquals(custom, normalizeExitIpTarget(exitIpTargetToInput(custom)))
    }

    @Test
    fun presetTargetInputKeepsPresetFields() {
        val preset = ExitIpCustomPreset(
            id = "p-1", name = "ipify JSON", url = "https://api.ipify.org?format=json",
            bannedKeywords = listOf("limit"), okKeywords = listOf("ip"), blockedKeywords = listOf("just a moment"),
            okStatuses = listOf(200), followRedirects = false, cfChallengeDetection = false,
            createdAt = 1, updatedAt = 2,
        )
        val target = normalizeExitIpTarget(exitIpPresetToTargetInput(preset))
        assertEquals("ipify JSON", target.name)
        assertEquals("https://api.ipify.org?format=json", target.url)
        assertEquals(listOf("limit"), target.bannedKeywords)
        assertEquals(listOf("ip"), target.okKeywords)
        assertEquals(listOf("just a moment"), target.blockedKeywords)
        assertEquals(listOf(200), target.okStatuses)
        assertFalse(target.followRedirects)
        assertFalse(target.cfChallengeDetection)
        assertEquals("custom", target.id)
    }

    @Test
    fun globalTargetDefaultsToGeneric() {
        assertEquals(EXIT_IP_GENERIC_TARGET, globalExitIpTarget(ExitIpPinStore()))
        val custom = EXIT_IP_GENERIC_TARGET.copy(name = "mine")
        assertEquals(custom, globalExitIpTarget(ExitIpPinStore(target = custom)))
    }

    // ------------------------------------------------------------------ home: current node

    private val nodes = listOf(
        ExitIpNodeView(name = "🇲🇾马来-A", type = "Shadowsocks", server = "hkv6c.example.com", host = "hkv6c.example.com"),
        ExitIpNodeView(name = "🇯🇵日本-A", type = "Shadowsocks", server = "jp.example.com", host = "jp.example.com"),
        ExitIpNodeView(name = "DirectIP", type = "Shadowsocks", server = "1.2.3.4", host = ""),
    )

    private fun group(name: String, type: String, now: String) =
        ExitIpGroupView(name = name, type = type, now = now, members = nodes.map { it.name })

    @Test
    fun homeNodePrefersMainGroup() {
        val groups = listOf(
            group("🐟 漏网之鱼", "select", "🇯🇵日本-A"),
            group("🚀 节点选择", "select", "🇲🇾马来-A"),
        )
        val home = resolveExitIpHomeNode(nodes, groups)
        assertEquals("🚀 节点选择", home.group)
        assertEquals("🇲🇾马来-A", home.node)
        assertEquals("hkv6c.example.com", home.host)
        assertFalse(home.autoSelected)
    }

    @Test
    fun homeNodeFollowsNestedSelectionAndMarksAutoSelected() {
        val groups = listOf(
            group("🚀 节点选择", "select", "♻️ 自动选择"),
            group("♻️ 自动选择", "url-test", "🇯🇵日本-A"),
        )
        val home = resolveExitIpHomeNode(nodes, groups)
        assertEquals("🚀 节点选择", home.group)
        assertEquals("🇯🇵日本-A", home.node)
        assertEquals("jp.example.com", home.host)
        assertTrue(home.autoSelected)

        // main group itself is an automatic group
        val onlyAuto = listOf(group("自动", "url-test", "🇲🇾马来-A"))
        val home2 = resolveExitIpHomeNode(nodes, onlyAuto)
        assertEquals("自动", home2.group)
        assertEquals("🇲🇾马来-A", home2.node)
        assertTrue(home2.autoSelected)
    }

    @Test
    fun homeNodeFallsBackToFirstResolvableGroupOrEmpty() {
        val groups = listOf(
            group("empty", "select", ""),
            group("proxy", "select", "🇲🇾马来-A"),
        )
        val home = resolveExitIpHomeNode(nodes, groups)
        assertEquals("proxy", home.group)
        assertEquals("🇲🇾马来-A", home.node)

        val ipNode = resolveExitIpHomeNode(nodes, listOf(group("proxy", "select", "DirectIP")))
        assertEquals("DirectIP", ipNode.node)
        assertEquals("", ipNode.host)

        assertEquals(ExitIpHomeNode(), resolveExitIpHomeNode(emptyList(), emptyList()))
        assertEquals(ExitIpHomeNode(), resolveExitIpHomeNode(nodes, emptyList()))
    }

    // ------------------------------------------------------------------ home: egress / item states

    @Test
    fun homeEgressStateCoversAllBadges() {
        assertEquals(
            EXIT_IP_HOME_STATE_KERNEL_STOPPED,
            deriveExitIpHomeState(kernelLoaded = false, pinIp = "1.2.3.4", pinApplied = true, pinStatus = "ok", egressIp = "1.2.3.4")
        )
        // no pin for the current host -> unpinned (even with an egress IP)
        assertEquals(
            EXIT_IP_HOME_STATE_UNPINNED,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "", pinApplied = false, pinStatus = "", egressIp = "9.9.9.9")
        )
        // pin exists but the host is not enabled / mode off -> not applied -> unpinned
        assertEquals(
            EXIT_IP_HOME_STATE_UNPINNED,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "1.2.3.4", pinApplied = false, pinStatus = "ok", egressIp = "9.9.9.9")
        )
        assertEquals(
            EXIT_IP_HOME_STATE_NO_USABLE,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "", pinApplied = false, pinStatus = "no-usable", egressIp = "")
        )
        assertEquals(
            EXIT_IP_HOME_STATE_NO_USABLE,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "1.2.3.4", pinApplied = true, pinStatus = "no-usable", egressIp = "1.2.3.4")
        )
        assertEquals(
            EXIT_IP_HOME_STATE_ACTIVE,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "1.2.3.4", pinApplied = true, pinStatus = "ok", egressIp = "1.2.3.4")
        )
        assertEquals(
            EXIT_IP_HOME_STATE_INACTIVE,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "1.2.3.4", pinApplied = true, pinStatus = "ok", egressIp = "9.9.9.9")
        )
        assertEquals(
            EXIT_IP_HOME_STATE_UNVERIFIED,
            deriveExitIpHomeState(kernelLoaded = true, pinIp = "1.2.3.4", pinApplied = true, pinStatus = "error", egressIp = "")
        )
    }

    @Test
    fun homeItemStateCoversAllBadges() {
        assertEquals(EXIT_IP_HOME_STATE_UNPINNED, deriveExitIpHomeItemState(true, "", "", null))
        assertEquals(EXIT_IP_HOME_STATE_NO_USABLE, deriveExitIpHomeItemState(true, "", "no-usable", null))
        assertEquals(EXIT_IP_HOME_STATE_NO_USABLE, deriveExitIpHomeItemState(true, "1.2.3.4", "no-usable", null))
        assertEquals(EXIT_IP_HOME_STATE_ACTIVE, deriveExitIpHomeItemState(true, "1.2.3.4", "ok", true))
        assertEquals(EXIT_IP_HOME_STATE_INACTIVE, deriveExitIpHomeItemState(true, "1.2.3.4", "ok", false))
        assertEquals(EXIT_IP_HOME_STATE_UNVERIFIED, deriveExitIpHomeItemState(true, "1.2.3.4", "ok", null))
        assertEquals(EXIT_IP_HOME_STATE_KERNEL_STOPPED, deriveExitIpHomeItemState(false, "1.2.3.4", "ok", null))
        // kernel not loaded: never report active/inactive from a stale selection / empty egress
        assertEquals(EXIT_IP_HOME_STATE_KERNEL_STOPPED, deriveExitIpHomeItemState(false, "1.2.3.4", "ok", false))
        assertEquals(EXIT_IP_HOME_STATE_KERNEL_STOPPED, deriveExitIpHomeItemState(false, "1.2.3.4", "ok", true))
        // unpinned rows stay "unpinned" even when the core is not running
        assertEquals(EXIT_IP_HOME_STATE_UNPINNED, deriveExitIpHomeItemState(false, "", "", null))
        assertEquals(EXIT_IP_HOME_STATE_NO_USABLE, deriveExitIpHomeItemState(false, "", "no-usable", null))
        // pinned in storage but not applied (mode off / host disabled) -> verified only via `active`
        assertEquals(EXIT_IP_HOME_STATE_UNPINNED, deriveExitIpHomeItemState(true, "", "ok", null))
    }

    // ------------------------------------------------------------------ node picker (home dialog)

    @Test
    fun nodePickerListsMainGroupNodesAndResolvedCurrent() {
        val groups = listOf(
            group("🐟 漏网之鱼", "select", "🇯🇵日本-A"),
            group("🚀 节点选择", "select", "🇲🇾马来-A"),
        )
        val picker = buildExitIpNodePicker(nodes, groups)
        assertEquals("🚀 节点选择", picker.group)
        assertEquals("🇲🇾马来-A", picker.current)
        assertEquals(listOf("🇲🇾马来-A", "🇯🇵日本-A", "DirectIP"), picker.nodes)
    }

    @Test
    fun nodePickerFollowsNestedSelectionAndFallsBack() {
        val nested = listOf(
            group("🚀 节点选择", "select", "♻️ 自动选择"),
            group("♻️ 自动选择", "url-test", "🇯🇵日本-A"),
        )
        val picker = buildExitIpNodePicker(nodes, nested)
        assertEquals("🚀 节点选择", picker.group)
        assertEquals("🇯🇵日本-A", picker.current)
        assertEquals(3, picker.nodes.size)

        val fallback = listOf(group("proxy", "select", "🇲🇾马来-A"))
        val picker2 = buildExitIpNodePicker(nodes, fallback)
        assertEquals("proxy", picker2.group)
        assertEquals("🇲🇾马来-A", picker2.current)

        assertEquals(ExitIpNodePicker(), buildExitIpNodePicker(emptyList(), emptyList()))
        assertEquals(ExitIpNodePicker(), buildExitIpNodePicker(nodes, listOf(group("empty", "select", "🇲🇾马来-A").copy(members = emptyList()))))
    }

    // ------------------------------------------------------------------ switch sheet candidates

    private fun okResult(delay: Long, egressOk: Boolean = true) = ExitIpProbeResult(
        state = ExitIpProbeState.Ok, ok = true, status = 200, delayMs = delay,
        egressIp = if (egressOk) "2.2.2.2" else "9.9.9.9", egressOk = egressOk,
    )

    @Test
    fun candidatesSortUsableFirstThenPinnedThenOthers() {
        val job = ExitIpJob(
            state = "done",
            node = "🇲🇾马来-A",
            host = "hkv6c.example.com",
            pool = listOf("1.1.1.1", "2.2.2.2", "3.3.3.3", "4.4.4.4"),
            results = mapOf(
                "1.1.1.1" to ExitIpProbeResult(state = ExitIpProbeState.Timeout, delayMs = 8000),
                "2.2.2.2" to okResult(300),
                "3.3.3.3" to ExitIpProbeResult(state = ExitIpProbeState.Banned, delayMs = 120),
                "4.4.4.4" to ExitIpProbeResult(state = ExitIpProbeState.Ok, delayMs = 200, egressOk = false),
            ),
            total = 4,
            done = 4,
        )
        val rows = buildExitIpCandidates(job, pinnedIp = "2.2.2.2")
        assertEquals(listOf("2.2.2.2", "3.3.3.3", "4.4.4.4", "1.1.1.1"), rows.map { it.ip })
        assertEquals("ok", rows[0].state)
        assertEquals(300L, rows[0].delayMs)
        assertTrue(rows[0].usable)
        assertTrue(rows[0].pinned)
        assertEquals("banned", rows[1].state)
        assertEquals("ok", rows[2].state)
        assertFalse(rows[2].usable) // egress mismatch -> not usable
        assertEquals("timeout", rows[3].state)
    }

    @Test
    fun candidatesIncludePinnedEvenWhenNotInPool() {
        val job = ExitIpJob(
            state = "done", node = "n", host = "h.example.com",
            pool = listOf("1.1.1.1"), results = mapOf("1.1.1.1" to okResult(500)), total = 1, done = 1,
        )
        val rows = buildExitIpCandidates(job, pinnedIp = "9.9.9.9")
        assertEquals(listOf("1.1.1.1", "9.9.9.9"), rows.map { it.ip })
        assertTrue(rows[1].pinned)
        assertFalse(rows[1].usable)
        assertEquals("", rows[1].state)
    }

    @Test
    fun candidatesHandleNullJobAndMissingResults() {
        assertEquals(emptyList<ExitIpCandidateView>(), buildExitIpCandidates(null, "1.2.3.4"))
        val pending = ExitIpJob(state = "running", node = "n", host = "h", pool = listOf("1.1.1.1"), total = 1)
        val rows = buildExitIpCandidates(pending, "")
        assertEquals(1, rows.size)
        assertEquals("pending", rows[0].state)
        assertFalse(rows[0].usable)
        assertFalse(rows[0].pinned)
    }

    @Test
    fun cancelledJobOffersOnlyPinnedRow() {
        // Cancelled scans keep a partial pool/results; unprobed candidates must not be offered as pinnable.
        val cancelled = ExitIpJob(
            state = "done", cancelled = true, node = "n", host = "h.example.com",
            pool = listOf("1.1.1.1", "2.2.2.2"), results = mapOf("1.1.1.1" to okResult(100)), total = 2, done = 1,
        )
        val rows = buildExitIpCandidates(cancelled, pinnedIp = "9.9.9.9")
        assertEquals(listOf("9.9.9.9"), rows.map { it.ip })
        assertTrue(rows[0].pinned)
        assertFalse(rows[0].usable)
        assertEquals(emptyList<ExitIpCandidateView>(), buildExitIpCandidates(cancelled, pinnedIp = ""))
    }

    @Test
    fun nodePickerUsesResolvedNodeGroupWhenMainGroupOnlyHasNestedGroups() {
        // Main group holds no direct proxy members (only nested groups), so its filtered members are empty.
        val nested = listOf(
            ExitIpGroupView(name = "🚀 节点选择", type = "select", now = "♻️ 自动选择", members = emptyList()),
            ExitIpGroupView(name = "♻️ 自动选择", type = "url-test", now = "🇯🇵日本-A", members = nodes.map { it.name }),
        )
        val picker = buildExitIpNodePicker(nodes, nested)
        assertEquals("♻️ 自动选择", picker.group)
        assertEquals("🇯🇵日本-A", picker.current)
        assertEquals(nodes.map { it.name }, picker.nodes)
    }
}
