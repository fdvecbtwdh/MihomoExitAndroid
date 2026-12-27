package com.github.kr328.clash.service.exitip

// Pure logic for auto mode (scan-all + auto-pin + patrol decisions), ported from the Windows
// client's src/shared/exitIpAuto.ts. No Android dependencies so it is JVM unit-testable.

data class ExitIpRankedResult(
    val ip: String,
    val delayMs: Long,
    val result: ExitIpProbeResult,
)

/** Usable = probe classified ok AND verified egress IP matches the candidate. */
fun isExitIpResultUsable(result: ExitIpProbeResult?): Boolean =
    result != null && result.state == ExitIpProbeState.Ok && result.ok && result.egressOk

/** All usable candidates sorted by latency (lowest first, ties broken by IP). */
fun rankUsableExitIps(
    results: Map<String, ExitIpProbeResult>?,
    excludeIps: Collection<String> = emptyList(),
): List<ExitIpRankedResult> {
    if (results == null) return emptyList()
    val excluded = excludeIps.toSet()
    val ranked = ArrayList<ExitIpRankedResult>()
    for ((ip, result) in results) {
        if (ip in excluded) continue
        if (!isExitIpResultUsable(result)) continue
        val delayMs = result.delayMs ?: continue
        ranked.add(ExitIpRankedResult(ip, delayMs, result))
    }
    ranked.sortWith(compareBy<ExitIpRankedResult> { it.delayMs }.thenBy { it.ip })
    return ranked
}

/** Lowest-latency usable IP, or null when none is usable. */
fun selectBestExitIp(
    results: Map<String, ExitIpProbeResult>?,
    excludeIps: Collection<String> = emptyList(),
): ExitIpRankedResult? = rankUsableExitIps(results, excludeIps).firstOrNull()

enum class ExitIpPatrolAction { Keep, Confirm, Switch, Rescan, NoUsable }

data class ExitIpPatrolDecision(
    val action: ExitIpPatrolAction,
    val ip: String,
    val reason: String,
    val state: ExitIpProbeState? = null,
    val delayMs: Long? = null,
)

data class ExitIpPatrolDecisionInput(
    val pinnedIp: String,
    val firstCheck: ExitIpProbeResult,
    /** Result of the confirmation re-probe; null when not probed yet. */
    val confirmCheck: ExitIpProbeResult? = null,
    /** Results of probing the cached candidates (excluding the pinned IP); null = not probed yet. */
    val cachedResults: Map<String, ExitIpProbeResult>? = null,
    /** Results after re-discovering the domain's exit pool and probing it; null = not done yet. */
    val refreshedResults: Map<String, ExitIpProbeResult>? = null,
)

/**
 * Patrol decision (pure), same order as the Windows client:
 * 1. pinned IP still usable -> keep;
 * 2. not usable -> confirm (re-probe once to avoid switching on a transient blip);
 * 3. still usable on confirm -> keep;
 * 4. cached candidates probed and usable -> switch (lowest latency);
 * 5. cache empty or no usable cached candidate -> rescan (re-discover pool);
 * 6. refreshed candidates usable -> switch; otherwise no-usable (keep old pin, retry next round).
 */
fun decideExitIpPatrol(input: ExitIpPatrolDecisionInput): ExitIpPatrolDecision {
    val pinnedIp = input.pinnedIp
    val firstCheck = input.firstCheck
    if (isExitIpResultUsable(firstCheck)) {
        return ExitIpPatrolDecision(
            ExitIpPatrolAction.Keep, pinnedIp, "still usable", firstCheck.state, firstCheck.delayMs
        )
    }
    val confirmCheck = input.confirmCheck
        ?: return ExitIpPatrolDecision(
            ExitIpPatrolAction.Confirm,
            pinnedIp,
            "pinned IP is ${firstCheck.state.name.lowercase()}; confirming once",
            firstCheck.state,
            firstCheck.delayMs,
        )
    if (isExitIpResultUsable(confirmCheck)) {
        return ExitIpPatrolDecision(
            ExitIpPatrolAction.Keep, pinnedIp, "recovered on confirmation probe", confirmCheck.state, confirmCheck.delayMs
        )
    }
    val confirmState = confirmCheck.state
    if (input.cachedResults == null) {
        return ExitIpPatrolDecision(
            ExitIpPatrolAction.Rescan,
            pinnedIp,
            "pinned IP is ${confirmState.name.lowercase()} on confirmation; checking cached candidates",
            confirmState,
            confirmCheck.delayMs,
        )
    }
    val cachedBest = selectBestExitIp(input.cachedResults, excludeIps = listOf(pinnedIp))
    if (cachedBest != null) {
        return ExitIpPatrolDecision(
            ExitIpPatrolAction.Switch,
            cachedBest.ip,
            "pinned IP $pinnedIp is ${confirmState.name.lowercase()}; switching to cached candidate",
            cachedBest.result.state,
            cachedBest.delayMs,
        )
    }
    val refreshedResults = input.refreshedResults
        ?: return ExitIpPatrolDecision(
            ExitIpPatrolAction.Rescan,
            pinnedIp,
            "no usable cached candidate; re-discovering exit pool",
            confirmState,
            confirmCheck.delayMs,
        )
    val refreshedBest = selectBestExitIp(refreshedResults, excludeIps = listOf(pinnedIp))
    if (refreshedBest != null) {
        return ExitIpPatrolDecision(
            ExitIpPatrolAction.Switch,
            refreshedBest.ip,
            "pinned IP $pinnedIp is ${confirmState.name.lowercase()}; switching to re-discovered candidate",
            refreshedBest.result.state,
            refreshedBest.delayMs,
        )
    }
    return ExitIpPatrolDecision(
        ExitIpPatrolAction.NoUsable,
        pinnedIp,
        "no usable exit IP found (pinned IP $pinnedIp is ${confirmState.name.lowercase()})",
        confirmState,
        confirmCheck.delayMs,
    )
}

/** Node used to probe a domain: the recorded node when it still uses this domain, else any node of it. */
fun pickNodeForHost(nodes: List<ExitIpNodeView>, preferredNode: String?, host: String): String {
    if (!preferredNode.isNullOrEmpty()) {
        if (nodes.any { it.name == preferredNode && it.host == host }) return preferredNode
    }
    return nodes.firstOrNull { it.host == host }?.name ?: ""
}

/** Groups domain-served nodes by their host (same order as the profile). */
fun groupExitIpNodesByHost(nodes: List<ExitIpNodeView>): List<Pair<String, List<String>>> {
    val grouped = LinkedHashMap<String, MutableList<String>>()
    for (node in nodes) {
        if (node.host.isEmpty()) continue
        grouped.getOrPut(node.host) { ArrayList() }.add(node.name)
    }
    return grouped.map { it.key to it.value.toList() }
}

/** Compact one-line description of a probe result, stored in `lastCheckDetail`. */
fun describeExitIpProbeResult(result: ExitIpProbeResult): String {
    val parts = ArrayList<String>()
    parts.add(result.state.name.lowercase())
    result.status?.let { parts.add("HTTP $it") }
    if (result.error.isNotBlank()) parts.add(result.error)
    result.delayMs?.let { parts.add("$it ms") }
    if (result.state != ExitIpProbeState.Pending) {
        parts.add(
            if (result.egressOk) "egress ${result.egressIp.ifEmpty { "ok" }}"
            else "egress mismatch/failed"
        )
    }
    val text = parts.joinToString(" · ")
    return if (text.length > 220) text.take(217) + "..." else text
}

/** e.g. `ok 3 (usable 2) · banned 0 · blocked 1 · timeout 0 · failed 0`. */
fun summarizeExitIpResults(results: Map<String, ExitIpProbeResult>): String {
    var ok = 0
    var banned = 0
    var blocked = 0
    var timeout = 0
    var failed = 0
    var usable = 0
    for (result in results.values) {
        when (result.state) {
            ExitIpProbeState.Ok -> ok++
            ExitIpProbeState.Banned -> banned++
            ExitIpProbeState.Blocked -> blocked++
            ExitIpProbeState.Timeout -> timeout++
            ExitIpProbeState.Failed -> failed++
            ExitIpProbeState.Pending -> Unit
        }
        if (isExitIpResultUsable(result)) usable++
    }
    return "ok $ok (usable $usable) · banned $banned · blocked $blocked · timeout $timeout · failed $failed"
}
