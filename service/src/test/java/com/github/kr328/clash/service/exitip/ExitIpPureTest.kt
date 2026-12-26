package com.github.kr328.clash.service.exitip

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitIpPureTest {
    @Test
    fun validatesDomainsAndIpv4() {
        assertTrue(isDomainName("node.example.com"))
        assertTrue(isDomainName("Node.Example.COM."))
        assertFalse(isDomainName("1.2.3.4"))
        assertFalse(isDomainName("localhost"))
        assertFalse(isDomainName("-bad.example.com"))
        assertFalse(isDomainName("bad-.example.com"))
        assertFalse(isDomainName("bad_label.example.com"))
        assertFalse(isDomainName("node.example.123"))
        assertFalse(isDomainName(""))
        assertEquals("node.example.com", normalizeHost(" Node.Example.com. "))

        assertTrue(isIpv4("172.197.201.219"))
        assertTrue(isIpv4("0.0.0.0"))
        assertTrue(isIpv4("255.255.255.255"))
        assertFalse(isIpv4("256.1.1.1"))
        assertFalse(isIpv4("1.2.3"))
        assertFalse(isIpv4("01.2.3.4"))
        assertEquals("1.2.3.4", normalizeIpv4(" 1.2.3.4 "))
        assertTrue(isIpAddress("2001:db8::1"))
        assertFalse(isIpAddress("nope"))
    }

    @Test
    fun nodeHostOnlyForDomains() {
        assertEquals("node.example.com", nodeHost("Node.Example.com"))
        assertEquals("", nodeHost("1.2.3.4"))
        assertEquals("", nodeHost(""))
    }

    @Test
    fun normalizesTargetsAndClampsOptions() {
        val preset = normalizeExitIpTarget(null)
        assertEquals("e-hentai", preset.id)
        assertEquals("https://e-hentai.org/", preset.url)
        assertTrue(preset.bannedKeywords.contains("temporarily banned"))

        val presetByUrl = normalizeExitIpTarget(ExitIpTargetInput(url = "https://e-hentai.org/"))
        assertEquals("e-hentai", presetByUrl.id)

        val custom = normalizeExitIpTarget(
            ExitIpTargetInput(
                url = " https://api.ipify.org?format=json ",
                bannedKeywords = listOf(" Banned ", "banned", "TOO LONG ".repeat(20)),
                okKeywords = listOf("IP", "ip", "  "),
            )
        )
        assertEquals("custom", custom.id)
        assertEquals("https://api.ipify.org?format=json", custom.url)
        assertEquals("api.ipify.org", custom.name)
        assertEquals(listOf("banned"), custom.bannedKeywords)
        assertEquals(listOf("ip"), custom.okKeywords)
        assertTrue(custom.blockedKeywords.contains("just a moment"))

        // invalid url falls back to the preset
        assertEquals("e-hentai", normalizeExitIpTarget(ExitIpTargetInput(url = "ftp://x")).id)

        assertEquals(8, clampExitIpTimeout(null))
        assertEquals(3, clampExitIpTimeout(1))
        assertEquals(30, clampExitIpTimeout(99))
        assertEquals(11, clampExitIpTimeout(11))
        assertEquals(8, clampExitIpWorkers(null))
        assertEquals(1, clampExitIpWorkers(0))
        assertEquals(16, clampExitIpWorkers(100))
        assertEquals(4, clampExitIpWorkers(4))
    }

    @Test
    fun mergesHostsWithPinsTakingPriority() {
        val existing: Map<String, JsonElement> = linkedMapOf(
            "keep.example.com" to JsonPrimitive("10.0.0.1"),
            "Node.Example.com." to JsonPrimitive("2.2.2.2"),
            "+.wildcard.example.com" to JsonPrimitive("3.3.3.3"),
            "multi.example.com" to JsonArray(listOf(JsonPrimitive("4.4.4.4"))),
        )
        val pins = linkedMapOf(
            "node.example.com" to " 9.9.9.9 ",
            "bad host" to "1.2.3.4",
            "ip-invalid.example.com" to "999.1.1.1",
            "new.example.com" to "5.6.7.8",
        )
        val merged = mergeExitIpHosts(existing, pins)
        assertEquals(JsonPrimitive("10.0.0.1"), merged["keep.example.com"])
        assertEquals(JsonPrimitive("3.3.3.3"), merged["+.wildcard.example.com"])
        assertEquals(JsonArray(listOf(JsonPrimitive("4.4.4.4"))), merged["multi.example.com"])
        assertEquals(JsonPrimitive("9.9.9.9"), merged["node.example.com"])
        assertFalse(merged.containsKey("Node.Example.com."))
        assertEquals(JsonPrimitive("5.6.7.8"), merged["new.example.com"])
        assertFalse(merged.containsKey("bad host"))
        assertFalse(merged.containsKey("ip-invalid.example.com"))
        // existing map is untouched
        assertEquals(JsonPrimitive("2.2.2.2"), existing["Node.Example.com."])
    }

    @Test
    fun pinsJsonRoundTripAndValidation() {
        val pins = linkedMapOf("node.example.com" to "9.9.9.9", "other.example.com" to "1.2.3.4")
        val text = saveExitIpPinsToJson(pins)
        assertTrue(text.contains("\"pins\""))
        assertEquals(pins, loadExitIpPinsFromJson(text))

        val dirty = """{"pins":{"good.example.com":"1.2.3.4","bad host":"1.2.3.4","x.example.com":"not-ip","y.example.com":123}}"""
        assertEquals(mapOf("good.example.com" to "1.2.3.4"), loadExitIpPinsFromJson(dirty))
        assertEquals(emptyMap<String, String>(), loadExitIpPinsFromJson("not json"))
        assertEquals(emptyMap<String, String>(), loadExitIpPinsFromJson(null))
        assertEquals(emptyMap<String, String>(), loadExitIpPinsFromJson("{}"))

        val normalized = loadExitIpPinsFromJson("""{"pins":{"Node.Example.com.":" 5.5.5.5 "}}""")
        assertEquals(mapOf("node.example.com" to "5.5.5.5"), normalized)
    }

    @Test
    fun buildsProbePlanWithCollisionSafeNames() {
        val plan = buildExitIpProbePlan(
            existingNames = setOf("__exit_ip_0", "some-node"),
            nodeName = "🇲🇾马来-A(通用)",
            ips = listOf("1.1.1.1", "2.2.2.2"),
            ports = listOf(40001, 40002),
        )
        assertEquals("🇲🇾马来-A(通用)", plan.node)
        assertEquals(2, plan.clones.size)
        assertEquals("__exit_ip__0", plan.clones[0].name)
        assertEquals("1.1.1.1", plan.clones[0].server)
        assertEquals("__exit_ip__1", plan.clones[1].name)
        assertEquals(2, plan.listeners.size)
        assertEquals("__exit_ip__listener_0", plan.listeners[0].name)
        assertEquals(40001, plan.listeners[0].port)
        assertEquals("__exit_ip__0", plan.listeners[0].proxy)
        assertEquals("__exit_ip__1", plan.listeners[1].proxy)

        val clean = buildExitIpProbePlan(emptySet(), "node", listOf("3.3.3.3"), listOf(41000))
        assertEquals("__exit_ip_0", clean.clones[0].name)
        assertEquals("__exit_ip_listener_0", clean.listeners[0].name)

        try {
            buildExitIpProbePlan(emptySet(), "node", listOf("1.1.1.1"), listOf(1, 2))
            throw AssertionError("expected failure")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun resolvesDefaultNodeThroughNestedGroups() {
        val nodes = listOf(
            ExitIpNodeView("US-A", "Tuic", "us-a.example.com", "us-a.example.com"),
            ExitIpNodeView("US-X", "Tuic", "1.2.3.4", ""),
        )
        val groups = listOf(
            ExitIpGroupView("GLOBAL", "select", "Main", listOf("Main")),
            ExitIpGroupView("Main", "select", "Auto", listOf("US-A", "US-X")),
            ExitIpGroupView("Auto", "url-test", "US-X", listOf("US-A", "US-X")),
        )
        assertEquals("US-X", resolveDefaultNode(nodes, groups))

        val domainFirst = listOf(
            ExitIpGroupView("Main", "select", "", emptyList()),
        )
        assertEquals("US-A", resolveDefaultNode(nodes, domainFirst))

        // cycle protection
        val cyclic = listOf(
            ExitIpGroupView("A", "select", "B", emptyList()),
            ExitIpGroupView("B", "select", "A", emptyList()),
        )
        assertEquals("US-A", resolveDefaultNode(nodes, cyclic))
    }

    @Test
    fun evaluatesPinUsageAndActiveState() {
        val nodes = listOf(
            ExitIpNodeView("US-A", "Tuic", "hkv6c.example-airport.com", "hkv6c.example-airport.com"),
            ExitIpNodeView("JP-A", "Tuic", "jp.example-airport.com", "jp.example-airport.com"),
            ExitIpNodeView("US-X", "Tuic", "1.2.3.4", ""),
        )
        val groups = listOf(
            ExitIpGroupView("Main", "select", "US-A", listOf("US-A", "JP-A", "US-X")),
            ExitIpGroupView("Fallback", "fallback", "JP-A", listOf("JP-A")),
            ExitIpGroupView("Empty", "select", "", emptyList()),
        )
        val used = findPinUsers(listOf("hkv6c.example-airport.com", "other.example.com"), nodes, groups)
        assertEquals(mapOf("hkv6c.example-airport.com" to listOf("Main")), used)
        assertEquals(listOf("Main"), used["hkv6c.example-airport.com"])

        // nested selection: Main -> Auto (url-test) -> US-A
        val nested = listOf(
            ExitIpGroupView("Main", "select", "Auto", listOf("Auto")),
            ExitIpGroupView("Auto", "url-test", "US-A", listOf("US-A", "JP-A")),
        )
        val nestedUsed = findPinUsers(listOf("hkv6c.example-airport.com"), nodes, nested)
        assertEquals(listOf("Main", "Auto"), nestedUsed["hkv6c.example-airport.com"])

        assertEquals(true, evaluatePinActive(listOf("Main"), "85.211.240.74", "85.211.240.74"))
        assertEquals(false, evaluatePinActive(listOf("Main"), "48.198.74.45", "85.211.240.74"))
        assertEquals(false, evaluatePinActive(listOf("Main"), "", "85.211.240.74"))
        assertNull(evaluatePinActive(emptyList(), "85.211.240.74", "85.211.240.74"))
    }

    @Test
    fun collectsNodesAndGroupsFromMeta() {
        val proxies = listOf(
            ExitIpMetaProxy("US-A", "Tuic", "hkv6c.example-airport.com"),
            ExitIpMetaProxy("US-A", "Tuic", "dup"),
            ExitIpMetaProxy("US-X", "Tuic", "1.2.3.4"),
            ExitIpMetaProxy("", "Direct", ""),
        )
        val nodes = collectExitIpNodes(proxies)
        assertEquals(listOf("US-A", "US-X"), nodes.map { it.name })
        assertEquals("hkv6c.example-airport.com", nodes[0].host)
        assertEquals("", nodes[1].host)

        val groups = collectExitIpGroups(
            listOf(
                ExitIpMetaGroup("Main", "select", listOf("US-A", "US-X", "SUBGROUP", "Auto")),
                ExitIpMetaGroup("Auto", "url-test", listOf("US-X")),
            ),
            nodes
        )
        assertEquals(listOf("US-A", "US-X"), groups[0].members)
        assertEquals(listOf("US-X"), groups[1].members)
        assertTrue(isSelectorGroupType("select"))
        assertTrue(isSelectorGroupType("Selector"))
        assertFalse(isSelectorGroupType("url-test"))
    }

    @Test
    fun classifyChecksBannedBeforeOk() {
        val target = EXIT_IP_EHENTAI_TARGET
        val body = "<html>e-hentai This IP address has been temporarily banned due to an excessive request rate. " +
            "The ban expires in 1 hours and 20 minutes. e-hentai</html>"
        val result = classifyExitIpResponse(target, 200, emptyMap(), body)
        assertEquals(ExitIpProbeState.Banned, result.state)
        assertFalse(result.ok)
        assertEquals(200, result.status)
        assertEquals("IP rate-limited", result.error)
        assertTrue(result.detail.contains("The ban expires in 1 hours and 20 minutes"))

        // banned keyword wins even when the status code would be blocked
        val banned403 = classifyExitIpResponse(target, 403, emptyMap(), "temporarily banned")
        assertEquals(ExitIpProbeState.Banned, banned403.state)
    }

    @Test
    fun classifyBlockedResponses() {
        val target = EXIT_IP_EHENTAI_TARGET

        val forbidden = classifyExitIpResponse(target, 403, emptyMap(), "forbidden")
        assertEquals(ExitIpProbeState.Blocked, forbidden.state)
        assertEquals("HTTP 403", forbidden.error)

        val tooMany = classifyExitIpResponse(target, 429, emptyMap(), "slow down")
        assertEquals(ExitIpProbeState.Blocked, tooMany.state)

        val mitigated = classifyExitIpResponse(target, 200, mapOf("CF-Mitigated" to "challenge"), "e-hentai")
        assertEquals(ExitIpProbeState.Blocked, mitigated.state)
        assertEquals("Cloudflare challenge", mitigated.error)

        val cf503 = classifyExitIpResponse(target, 503, mapOf("Server" to "cloudflare"), "e-hentai")
        assertEquals(ExitIpProbeState.Blocked, cf503.state)

        val challengeBody = classifyExitIpResponse(target, 200, emptyMap(), "e-hentai Just a moment...")
        assertEquals(ExitIpProbeState.Blocked, challengeBody.state)
        assertEquals("Cloudflare challenge", challengeBody.error)

        val cfRay = classifyExitIpResponse(target, 403, mapOf("cf-ray" to "abc"), "nope")
        assertEquals("Cloudflare challenge", cfRay.error)
    }

    @Test
    fun classifyOkAndFailed() {
        val target = EXIT_IP_EHENTAI_TARGET

        val ok = classifyExitIpResponse(target, 200, mapOf("Server" to "nginx"), "<title>E-Hentai Galleries</title>")
        assertEquals(ExitIpProbeState.Ok, ok.state)
        assertTrue(ok.ok)
        assertEquals(200, ok.status)

        val noKeyword = classifyExitIpResponse(target, 200, emptyMap(), "<html>hello</html>")
        assertEquals(ExitIpProbeState.Failed, noKeyword.state)
        assertEquals("HTTP 200", noKeyword.error)

        val serverError = classifyExitIpResponse(target, 500, emptyMap(), "e-hentai")
        assertEquals(ExitIpProbeState.Failed, serverError.state)
        assertEquals("HTTP 500", serverError.error)
    }

    @Test
    fun classifiesErrors() {
        assertEquals(ExitIpProbeState.Timeout, classifyExitIpError("SocketTimeoutException", "timeout").first)
        assertEquals("Timeout", classifyExitIpError("SocketTimeoutException", "timeout").second)
        assertEquals(ExitIpProbeState.Timeout, classifyExitIpError("Error", "read timed out").first)
        assertEquals(ExitIpProbeState.Timeout, classifyExitIpError("Any", "whatever", timeoutHint = true).first)
        val failed = classifyExitIpError("ConnectException", "Connection refused")
        assertEquals(ExitIpProbeState.Failed, failed.first)
        assertTrue(failed.second.contains("ConnectException"))
    }

    @Test
    fun parsesIpifyBody() {
        assertEquals("85.211.240.74", parseIpifyIp("""{"ip":"85.211.240.74"}"""))
        assertEquals("85.211.240.74", parseIpifyIp("85.211.240.74\n"))
        assertEquals("", parseIpifyIp("""{"ip":"nope"}"""))
        assertEquals("", parseIpifyIp(""))
    }

    @Test
    fun summarizesJobStates() {
        val job = ExitIpJob(
            state = "done",
            pool = listOf("1.1.1.1", "2.2.2.2", "3.3.3.3", "4.4.4.4", "5.5.5.5"),
            results = mapOf(
                "1.1.1.1" to ExitIpProbeResult(ExitIpProbeState.Ok, ok = true, status = 200),
                "2.2.2.2" to ExitIpProbeResult(ExitIpProbeState.Banned, status = 200),
                "3.3.3.3" to ExitIpProbeResult(ExitIpProbeState.Blocked, status = 403),
                "4.4.4.4" to ExitIpProbeResult(ExitIpProbeState.Timeout),
                "5.5.5.5" to ExitIpProbeResult(ExitIpProbeState.Pending),
            ),
            total = 5,
            done = 5,
        )
        val summary = summarizeExitIpJob(job)
        assertEquals(1, summary.pending)
        assertEquals(1, summary.ok)
        assertEquals(1, summary.banned)
        assertEquals(1, summary.blocked)
        assertEquals(1, summary.timeout)
        assertEquals(0, summary.failed)
        assertEquals(JsonObject(emptyMap()), ExitIpConfigMeta().hosts)
    }

    @Test
    fun scanResultsBelongToTheScannedNodeOnly() {
        val doneJob = ExitIpJob(
            state = "done",
            node = "🇲🇾马来-A(通用)",
            host = "hkv6c.example-airport.com",
            pool = listOf("52.198.161.122"),
        )
        // Same node selected: results/summary are shown.
        assertTrue(exitIpJobMatchesNode(doneJob, "🇲🇾马来-A(通用)"))
        // Switching the node dropdown hides the stale results of the previously scanned node.
        assertFalse(exitIpJobMatchesNode(doneJob, "🇯🇵日本-A(通用)"))
        // Idle/never-scanned job never matches (even an empty selection).
        val idle = ExitIpJob()
        assertFalse(exitIpJobMatchesNode(idle, ""))
        assertFalse(exitIpJobMatchesNode(idle, "🇲🇾马来-A(通用)"))
        // A running job is still tied to the node it was started for.
        val running = doneJob.copy(state = "running", pool = emptyList(), results = emptyMap(), total = 0, done = 0)
        assertTrue(exitIpJobMatchesNode(running, "🇲🇾马来-A(通用)"))
        assertFalse(exitIpJobMatchesNode(running, "🇯🇵日本-A(通用)"))
    }

    @Test
    fun pinDisplayDistinguishesStoppedKernelFromUnusedDomain() {
        // Used domain: active / inactive regardless of kernelLoaded.
        assertEquals(ExitIpPinDisplayState.Active, exitIpPinDisplay(true, kernelLoaded = true))
        assertEquals(ExitIpPinDisplayState.Inactive, exitIpPinDisplay(false, kernelLoaded = true))
        // Kernel loaded but no selector resolves to the pinned domain -> plain unverified.
        assertEquals(ExitIpPinDisplayState.Unverified, exitIpPinDisplay(null, kernelLoaded = true))
        // Cold start with service stopped: group selections are unknown, not "unused".
        assertEquals(
            ExitIpPinDisplayState.UnverifiedKernelStopped,
            exitIpPinDisplay(null, kernelLoaded = false)
        )
    }

    @Test
    fun kernelLoadedRequiresProfileGroupsNotJustDefaultGlobal() {
        val profileGroups = listOf("🚀 节点选择", "♻️ 自动选择")
        // Freshly initialised core only has the built-in GLOBAL group -> profile is not loaded.
        assertFalse(isExitIpKernelLoaded(profileGroups, setOf("GLOBAL")))
        assertTrue(isExitIpKernelLoaded(profileGroups, setOf("GLOBAL", "🚀 节点选择", "♻️ 自动选择")))
        assertTrue(isExitIpKernelLoaded(profileGroups, setOf("🚀 节点选择")))
        assertFalse(isExitIpKernelLoaded(profileGroups, emptySet()))
        // Profile without groups: fall back to "any group present".
        assertFalse(isExitIpKernelLoaded(emptyList(), emptySet()))
        assertTrue(isExitIpKernelLoaded(emptyList(), setOf("GLOBAL")))
    }
}
