package com.github.kr328.clash.service.exitip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitIpAutoTest {
    private fun ok(delayMs: Long, egressOk: Boolean = true, ip: String = "1.1.1.1") = ExitIpProbeResult(
        state = ExitIpProbeState.Ok,
        ok = true,
        status = 200,
        delayMs = delayMs,
        egressIp = if (egressOk) ip else "9.9.9.9",
        egressOk = egressOk,
    )

    private fun state(state: ExitIpProbeState, delayMs: Long? = 500) = ExitIpProbeResult(
        state = state,
        ok = state == ExitIpProbeState.Ok,
        status = when (state) {
            ExitIpProbeState.Blocked -> 403
            ExitIpProbeState.Banned -> 200
            else -> null
        },
        delayMs = delayMs,
    )

    @Test
    fun usableRequiresOkAndMatchingEgress() {
        assertTrue(isExitIpResultUsable(ok(300)))
        assertFalse(isExitIpResultUsable(ok(300, egressOk = false)))
        assertFalse(isExitIpResultUsable(state(ExitIpProbeState.Blocked)))
        assertFalse(isExitIpResultUsable(state(ExitIpProbeState.Banned)))
        assertFalse(isExitIpResultUsable(state(ExitIpProbeState.Timeout)))
        assertFalse(isExitIpResultUsable(state(ExitIpProbeState.Failed)))
        assertFalse(isExitIpResultUsable(null))
    }

    @Test
    fun ranksUsableByLowestLatencyAndSkipsUnusable() {
        val results = mapOf(
            "1.1.1.1" to ok(900),
            "2.2.2.2" to ok(300),
            "3.3.3.3" to ok(300, egressOk = false), // egress mismatch -> not usable
            "4.4.4.4" to state(ExitIpProbeState.Blocked, 100),
            "5.5.5.5" to ok(450),
            "6.6.6.6" to ok(300), // tie with 2.2.2.2 -> IP order
        )
        val ranked = rankUsableExitIps(results)
        assertEquals(listOf("2.2.2.2", "6.6.6.6", "5.5.5.5", "1.1.1.1"), ranked.map { it.ip })
        assertEquals(300L, ranked[0].delayMs)

        val excluded = rankUsableExitIps(results, excludeIps = listOf("2.2.2.2"))
        assertEquals("6.6.6.6", excluded[0].ip)

        assertEquals("2.2.2.2", selectBestExitIp(results)?.ip)
        assertNull(selectBestExitIp(emptyMap()))
        assertNull(selectBestExitIp(mapOf("1.1.1.1" to ok(100, egressOk = false))))
        // No delay -> cannot be ranked.
        assertNull(selectBestExitIp(mapOf("1.1.1.1" to ok(100).copy(delayMs = null))))
    }

    @Test
    fun patrolKeepsUsablePin() {
        val d = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(pinnedIp = "1.1.1.1", firstCheck = ok(250, ip = "1.1.1.1"))
        )
        assertEquals(ExitIpPatrolAction.Keep, d.action)
        assertEquals("1.1.1.1", d.ip)
    }

    @Test
    fun patrolConfirmsBeforeSwitching() {
        val first = state(ExitIpProbeState.Failed, 900)
        val confirm = decideExitIpPatrol(ExitIpPatrolDecisionInput(pinnedIp = "1.1.1.1", firstCheck = first))
        assertEquals(ExitIpPatrolAction.Confirm, confirm.action)
        assertEquals("1.1.1.1", confirm.ip)

        // Recovered on the confirmation probe -> keep, never switch.
        val recovered = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(pinnedIp = "1.1.1.1", firstCheck = first, confirmCheck = ok(300, ip = "1.1.1.1"))
        )
        assertEquals(ExitIpPatrolAction.Keep, recovered.action)
        assertEquals("1.1.1.1", recovered.ip)
    }

    @Test
    fun patrolSwitchesToCachedCandidateFirst() {
        val first = state(ExitIpProbeState.Blocked)
        val confirm = state(ExitIpProbeState.Blocked)

        // Cache not probed yet (null) -> rescan stage (probe cached candidates next).
        val needsCacheProbe = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(pinnedIp = "1.1.1.1", firstCheck = first, confirmCheck = confirm)
        )
        assertEquals(ExitIpPatrolAction.Rescan, needsCacheProbe.action)

        // Cached candidates probed and usable -> switch to the lowest latency one (excluding pin).
        val cached = mapOf(
            "1.1.1.1" to ok(100), // excluded
            "2.2.2.2" to ok(800),
            "3.3.3.3" to ok(250),
        )
        val switched = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(
                pinnedIp = "1.1.1.1", firstCheck = first, confirmCheck = confirm, cachedResults = cached
            )
        )
        assertEquals(ExitIpPatrolAction.Switch, switched.action)
        assertEquals("3.3.3.3", switched.ip)
        assertEquals(250L, switched.delayMs)
        assertTrue(switched.reason.contains("cached candidate"))
    }

    @Test
    fun patrolRescansWhenCachedCandidatesUnusableThenSwitchesOrGivesUp() {
        val first = state(ExitIpProbeState.Timeout)
        val confirm = state(ExitIpProbeState.Timeout)
        val cached = mapOf(
            "2.2.2.2" to state(ExitIpProbeState.Failed),
            "3.3.3.3" to ok(300, egressOk = false),
        )
        // Cached candidates all unusable, pool not re-discovered yet -> rescan.
        val needsRediscover = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(
                pinnedIp = "1.1.1.1", firstCheck = first, confirmCheck = confirm, cachedResults = cached
            )
        )
        assertEquals(ExitIpPatrolAction.Rescan, needsRediscover.action)

        // Re-discovered candidates usable -> switch (lowest latency).
        val refreshed = mapOf("4.4.4.4" to ok(400), "5.5.5.5" to ok(150))
        val switched = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(
                pinnedIp = "1.1.1.1",
                firstCheck = first,
                confirmCheck = confirm,
                cachedResults = cached,
                refreshedResults = refreshed,
            )
        )
        assertEquals(ExitIpPatrolAction.Switch, switched.action)
        assertEquals("5.5.5.5", switched.ip)
        assertTrue(switched.reason.contains("re-discovered"))

        // Still nothing usable -> no-usable (old pin kept by the caller).
        val none = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(
                pinnedIp = "1.1.1.1",
                firstCheck = first,
                confirmCheck = confirm,
                cachedResults = cached,
                refreshedResults = mapOf("4.4.4.4" to state(ExitIpProbeState.Blocked)),
            )
        )
        assertEquals(ExitIpPatrolAction.NoUsable, none.action)
        assertEquals("1.1.1.1", none.ip)
    }

    @Test
    fun patrolEmptyCacheMapIsTreatedAsProbed() {
        // The manager always passes a (possibly empty) map after probing the cached candidates.
        val first = state(ExitIpProbeState.Failed)
        val confirm = state(ExitIpProbeState.Failed)
        val rescan = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(
                pinnedIp = "1.1.1.1", firstCheck = first, confirmCheck = confirm, cachedResults = emptyMap()
            )
        )
        assertEquals(ExitIpPatrolAction.Rescan, rescan.action)
        assertTrue(rescan.reason.contains("re-discovering"))

        val noUsable = decideExitIpPatrol(
            ExitIpPatrolDecisionInput(
                pinnedIp = "1.1.1.1",
                firstCheck = first,
                confirmCheck = confirm,
                cachedResults = emptyMap(),
                refreshedResults = emptyMap(),
            )
        )
        assertEquals(ExitIpPatrolAction.NoUsable, noUsable.action)
    }

    @Test
    fun picksNodeForHostAndGroupsDomains() {
        val nodes = listOf(
            ExitIpNodeView("US-A", "Tuic", "us-a.example.com", "us-a.example.com"),
            ExitIpNodeView("US-B", "Tuic", "us-a.example.com", "us-a.example.com"),
            ExitIpNodeView("JP-A", "Tuic", "jp.example.com", "jp.example.com"),
            ExitIpNodeView("IP-X", "Tuic", "1.2.3.4", ""),
        )
        assertEquals("US-A", pickNodeForHost(nodes, "US-A", "us-a.example.com"))
        assertEquals("US-B", pickNodeForHost(nodes, "US-B", "us-a.example.com"))
        // Preferred node no longer uses this host -> fall back to any node of the host.
        assertEquals("US-A", pickNodeForHost(nodes, "JP-A", "us-a.example.com"))
        assertEquals("", pickNodeForHost(nodes, null, "other.example.com"))

        val grouped = groupExitIpNodesByHost(nodes)
        assertEquals(listOf("us-a.example.com", "jp.example.com"), grouped.map { it.first })
        assertEquals(listOf("US-A", "US-B"), grouped[0].second)
        assertEquals(listOf("JP-A"), grouped[1].second)
    }

    @Test
    fun describesAndSummarizesResults() {
        val result = ExitIpProbeResult(
            state = ExitIpProbeState.Ok, ok = true, status = 200, delayMs = 471,
            egressIp = "2.2.2.2", egressOk = true,
        )
        assertEquals("ok · HTTP 200 · 471 ms · egress 2.2.2.2", describeExitIpProbeResult(result))
        val mismatch = result.copy(egressOk = false)
        assertTrue(describeExitIpProbeResult(mismatch).contains("egress mismatch/failed"))
        val pending = pendingExitIpResult()
        assertEquals("pending", describeExitIpProbeResult(pending))

        val summary = summarizeExitIpResults(
            mapOf(
                "1.1.1.1" to result,
                "2.2.2.2" to result.copy(egressOk = false),
                "3.3.3.3" to state(ExitIpProbeState.Banned),
                "4.4.4.4" to state(ExitIpProbeState.Timeout),
            )
        )
        assertEquals("ok 2 (usable 1) · banned 1 · blocked 0 · timeout 1 · failed 0", summary)
    }

    @Test
    fun clampsPatrolInterval() {
        assertEquals(5, clampExitIpIntervalMinutes(null))
        assertEquals(1, clampExitIpIntervalMinutes(0))
        assertEquals(1, clampExitIpIntervalMinutes(-3))
        assertEquals(60, clampExitIpIntervalMinutes(999))
        assertEquals(15, clampExitIpIntervalMinutes(15))
    }

    @Test
    fun parsesProbeTargetFromStoredJson() {
        val stored = parseExitIpProbeTarget(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"id":"generic","name":"ipify","url":"https://api.ipify.org?format=json","okStatuses":[200],"followRedirects":false}"""
            )
        )
        assertNotNull(stored)
        assertEquals("generic", stored!!.id)
        assertEquals(listOf(200), stored.okStatuses)
        assertFalse(stored.followRedirects)
        assertTrue(stored.cfChallengeDetection)

        // Builtin id + empty overrides decode as the builtin preset.
        val hanime = parseExitIpProbeTarget(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"id":"hanime1","url":"https://hanime1.me/"}""")
        )
        assertEquals(EXIT_IP_HANIME1_TARGET, hanime)

        assertNull(parseExitIpProbeTarget(kotlinx.serialization.json.Json.parseToJsonElement("""{"url":"ftp://x"}""")))
        assertNull(parseExitIpProbeTarget(kotlinx.serialization.json.Json.parseToJsonElement("\"text\"")))
    }
}
