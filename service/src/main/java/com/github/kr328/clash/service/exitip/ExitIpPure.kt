package com.github.kr328.clash.service.exitip

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

// Pure logic of the exit IP picker (ported from the Windows client's src/main/exitIp and
// src/shared/exitIp.ts). No Android dependencies so everything here is JVM unit-testable.

const val EXIT_IP_DEFAULT_TIMEOUT_S = 8
const val EXIT_IP_MIN_TIMEOUT_S = 3
const val EXIT_IP_MAX_TIMEOUT_S = 30
const val EXIT_IP_DEFAULT_WORKERS = 8
const val EXIT_IP_MAX_WORKERS = 16
const val EXIT_IP_DEFAULT_INTERVAL_MINUTES = 5
const val EXIT_IP_MIN_INTERVAL_MINUTES = 1
const val EXIT_IP_MAX_INTERVAL_MINUTES = 60
const val EXIT_IP_MAX_PRESETS = 50
const val EXIT_IP_MAX_CANDIDATES_STORED = 64
const val EXIT_IP_MAX_ENABLED_HOSTS = 512

/** Feature mode: auto = auto scan + timed patrol / manual = manual scan & pin only / off = disabled. */
const val EXIT_IP_MODE_AUTO = "auto"
const val EXIT_IP_MODE_MANUAL = "manual"
const val EXIT_IP_MODE_OFF = "off"

/** Preferred main policy group for the home screen's "current node" (falls back to any group). */
const val EXIT_IP_PREFERRED_GROUP = "🚀 节点选择"

/** Home screen display states (derived by deriveExitIpHomeState / deriveExitIpHomeItemState). */
const val EXIT_IP_HOME_STATE_ACTIVE = "active"
const val EXIT_IP_HOME_STATE_INACTIVE = "inactive"
const val EXIT_IP_HOME_STATE_UNVERIFIED = "unverified"
const val EXIT_IP_HOME_STATE_KERNEL_STOPPED = "kernel-stopped"
const val EXIT_IP_HOME_STATE_NO_USABLE = "no-usable"
const val EXIT_IP_HOME_STATE_UNPINNED = "unpinned"

/**
 * Cloudflare challenge / block page body markers (case-insensitive). Deliberately does NOT use
 * `cf-ray` / `server: cloudflare`: normal sites behind Cloudflare carry those too.
 */
val EXIT_IP_CF_CHALLENGE_KEYWORDS: List<String> = listOf(
    "just a moment",
    "attention required",
    "checking your browser",
    "verify you are human",
    "cf-chl",
    "challenge-platform",
    "__cf_chl",
)

val EXIT_IP_EHENTAI_TARGET = ExitIpProbeTarget(
    id = "e-hentai",
    name = "E-Hentai",
    url = "https://e-hentai.org/",
    bannedKeywords = listOf("temporarily banned", "excessive request rate", "excessive pageloads"),
    okKeywords = listOf("e-hentai"),
    blockedKeywords = EXIT_IP_CF_CHALLENGE_KEYWORDS,
    okStatuses = emptyList(),
    followRedirects = true,
    cfChallengeDetection = true,
)

/**
 * hanime1.me: measured on 2026-12-27 (Windows client): blocked exit IPs get HTTP 403 with
 * `cf-mitigated: challenge` and the title `Just a moment...` (body still contains "hanime1"), so
 * the Cloudflare check has to run before the ok-keyword check. Normal page: 200 + "hanime1".
 */
val EXIT_IP_HANIME1_TARGET = ExitIpProbeTarget(
    id = "hanime1",
    name = "hanime1.me",
    url = "https://hanime1.me/",
    bannedKeywords = emptyList(),
    okKeywords = listOf("hanime1"),
    blockedKeywords = emptyList(),
    okStatuses = emptyList(),
    followRedirects = true,
    cfChallengeDetection = true,
)

/** Generic target: acceptable status codes (default 200..399) + Cloudflare detection + optional keywords. */
val EXIT_IP_GENERIC_TARGET = ExitIpProbeTarget(
    id = "generic",
    name = "Generic",
    url = "https://api.ipify.org?format=json",
    bannedKeywords = emptyList(),
    okKeywords = emptyList(),
    blockedKeywords = emptyList(),
    okStatuses = emptyList(),
    followRedirects = true,
    cfChallengeDetection = true,
)

val EXIT_IP_BUILTIN_TARGETS: List<ExitIpProbeTarget> = listOf(
    EXIT_IP_EHENTAI_TARGET,
    EXIT_IP_HANIME1_TARGET,
    EXIT_IP_GENERIC_TARGET,
)

private val IPV4_REGEX =
    Regex("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$")
private val DOMAIN_LABEL_REGEX = Regex("^[A-Za-z0-9-]+$")
private val TLD_REGEX = Regex("^[A-Za-z]{2,63}$")
private val IPV6_REGEX = Regex("^[0-9a-fA-F:]{2,39}$")
private val HTTP_URL_REGEX = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)

fun isIpv4(value: String): Boolean = IPV4_REGEX.matches(value)

fun isIpAddress(value: String): Boolean {
    if (isIpv4(value)) return true
    if (!value.contains(':')) return false
    if (!IPV6_REGEX.matches(value)) return false
    return !value.contains(":::")
}

fun isDomainName(value: String?): Boolean {
    if (value == null) return false
    val host = value.trim().trimEnd('.')
    if (host.isEmpty() || host.length > 253 || !host.contains('.')) return false
    if (isIpv4(host)) return false
    val labels = host.split('.')
    if (labels.size < 2) return false
    for (label in labels) {
        if (label.isEmpty() || label.length > 63) return false
        if (label.startsWith('-') || label.endsWith('-')) return false
        if (!DOMAIN_LABEL_REGEX.matches(label)) return false
    }
    return TLD_REGEX.matches(labels.last())
}

fun normalizeHost(value: String): String {
    val host = value.trim().trimEnd('.').lowercase()
    if (!isDomainName(host)) throw IllegalArgumentException("Invalid host: $value")
    return host
}

fun normalizeIpv4(value: String): String {
    val text = value.trim()
    if (!isIpv4(text)) throw IllegalArgumentException("Invalid IPv4 address: $value")
    return text
}

/** Node domain when the server is a domain name, otherwise empty (IP nodes have no pool). */
fun nodeHost(server: String): String {
    if (!isDomainName(server)) return ""
    return server.trim().trimEnd('.').lowercase()
}

fun cleanExitIpKeywords(value: List<String>?): List<String> {
    if (value == null) return emptyList()
    val out = ArrayList<String>()
    for (item in value) {
        val text = item.trim().lowercase()
        if (text.isEmpty() || out.contains(text)) continue
        if (text.length > 80) continue
        out.add(text)
        if (out.size >= 20) break
    }
    return out
}

fun normalizeExitIpOkStatuses(value: List<Int>?): List<Int> {
    if (value == null) return emptyList()
    val out = ArrayList<Int>()
    for (item in value) {
        if (item < 100 || item > 599) continue
        if (out.contains(item)) continue
        out.add(item)
        if (out.size >= 20) break
    }
    return out
}

fun isValidHttpUrl(value: String?): Boolean {
    val text = value?.trim() ?: return false
    if (!HTTP_URL_REGEX.matches(text)) return false
    return try {
        val uri = URI(text)
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.host.isNullOrEmpty()
    } catch (e: Exception) {
        false
    }
}

fun cloneExitIpTarget(target: ExitIpProbeTarget): ExitIpProbeTarget = target.copy(
    bannedKeywords = target.bannedKeywords.toList(),
    okKeywords = target.okKeywords.toList(),
    blockedKeywords = target.blockedKeywords.toList(),
    okStatuses = target.okStatuses.toList(),
)

private fun hostnameOf(url: String): String {
    return try {
        URI(url).host ?: url
    } catch (e: Exception) {
        url
    }
}

private fun hasExplicitTargetOverrides(input: ExitIpTargetInput): Boolean =
    input.bannedKeywords != null ||
        input.okKeywords != null ||
        input.blockedKeywords != null ||
        !input.okStatuses.isNullOrEmpty() ||
        input.followRedirects != null ||
        input.cfChallengeDetection != null

/**
 * Normalizes a probe target request exactly like the Windows client (`normalizeExitIpTarget`):
 * builtin presets by id (or exact URL) when no explicit overrides are given; the generic target
 * keeps its id and takes the form fields; any other URL becomes a `custom` target whose omitted
 * keyword fields fall back to the E-Hentai defaults.
 */
fun normalizeExitIpTarget(input: ExitIpTargetInput?): ExitIpProbeTarget {
    val id = input?.id?.trim()?.lowercase().orEmpty()
    if (input != null && id == EXIT_IP_EHENTAI_TARGET.id && !hasExplicitTargetOverrides(input)) {
        return cloneExitIpTarget(EXIT_IP_EHENTAI_TARGET)
    }
    if (input != null && id == EXIT_IP_HANIME1_TARGET.id && !hasExplicitTargetOverrides(input)) {
        return cloneExitIpTarget(EXIT_IP_HANIME1_TARGET)
    }
    if (input != null && id == EXIT_IP_GENERIC_TARGET.id) {
        val url = if (isValidHttpUrl(input.url)) input.url.trim() else EXIT_IP_GENERIC_TARGET.url
        val name = (input.name ?: EXIT_IP_GENERIC_TARGET.name).trim().take(60)
        return ExitIpProbeTarget(
            id = EXIT_IP_GENERIC_TARGET.id,
            name = name.ifEmpty { EXIT_IP_GENERIC_TARGET.name },
            url = url,
            bannedKeywords = cleanExitIpKeywords(input.bannedKeywords),
            okKeywords = cleanExitIpKeywords(input.okKeywords),
            blockedKeywords = cleanExitIpKeywords(input.blockedKeywords),
            okStatuses = normalizeExitIpOkStatuses(input.okStatuses),
            followRedirects = input.followRedirects != false,
            cfChallengeDetection = input.cfChallengeDetection != false,
        )
    }
    if (input == null || !isValidHttpUrl(input.url)) return cloneExitIpTarget(EXIT_IP_EHENTAI_TARGET)
    val url = input.url.trim()
    if (!hasExplicitTargetOverrides(input)) {
        if (url == EXIT_IP_EHENTAI_TARGET.url) return cloneExitIpTarget(EXIT_IP_EHENTAI_TARGET)
        if (url == EXIT_IP_HANIME1_TARGET.url) return cloneExitIpTarget(EXIT_IP_HANIME1_TARGET)
    }
    val hostname = hostnameOf(url).ifEmpty { url }
    val bannedKeywords =
        if (input.bannedKeywords == null) EXIT_IP_EHENTAI_TARGET.bannedKeywords
        else cleanExitIpKeywords(input.bannedKeywords)
    val labels = hostname.split('.')
    val defaultOk = if (labels.size >= 2) labels[labels.size - 2] else hostname
    val okKeywords =
        if (input.okKeywords == null) listOf(defaultOk) else cleanExitIpKeywords(input.okKeywords)
    val blockedKeywords =
        if (input.blockedKeywords == null) EXIT_IP_EHENTAI_TARGET.blockedKeywords
        else cleanExitIpKeywords(input.blockedKeywords)
    return ExitIpProbeTarget(
        id = "custom",
        name = (input.name ?: hostname).trim().take(60).ifEmpty { hostname },
        url = url,
        bannedKeywords = bannedKeywords,
        okKeywords = okKeywords,
        blockedKeywords = blockedKeywords,
        okStatuses = normalizeExitIpOkStatuses(input.okStatuses),
        followRedirects = input.followRedirects != false,
        cfChallengeDetection = input.cfChallengeDetection != false,
    )
}

/** Deserializes a stored probe target (pins metadata); returns null when invalid. */
fun parseExitIpProbeTarget(element: JsonElement?): ExitIpProbeTarget? {
    if (element == null || element !is JsonObject) return null
    val raw = try {
        exitIpJson.decodeFromJsonElement(ExitIpProbeTarget.serializer(), element)
    } catch (e: Exception) {
        return null
    }
    if (!isValidHttpUrl(raw.url)) return null
    val url = raw.url.trim()
    val id = raw.id.trim().lowercase()
    if (id == EXIT_IP_EHENTAI_TARGET.id && url == EXIT_IP_EHENTAI_TARGET.url) {
        return cloneExitIpTarget(EXIT_IP_EHENTAI_TARGET)
    }
    if (id == EXIT_IP_HANIME1_TARGET.id && url == EXIT_IP_HANIME1_TARGET.url) {
        return cloneExitIpTarget(EXIT_IP_HANIME1_TARGET)
    }
    return normalizeExitIpTarget(
        ExitIpTargetInput(
            id = if (id == EXIT_IP_GENERIC_TARGET.id) id else "custom",
            name = raw.name.ifBlank { null },
            url = url,
            bannedKeywords = raw.bannedKeywords,
            okKeywords = raw.okKeywords,
            blockedKeywords = raw.blockedKeywords,
            okStatuses = raw.okStatuses,
            followRedirects = raw.followRedirects,
            cfChallengeDetection = raw.cfChallengeDetection,
        )
    )
}

fun clampExitIpTimeout(value: Int?): Int {
    if (value == null) return EXIT_IP_DEFAULT_TIMEOUT_S
    return value.coerceIn(EXIT_IP_MIN_TIMEOUT_S, EXIT_IP_MAX_TIMEOUT_S)
}

fun clampExitIpWorkers(value: Int?): Int {
    if (value == null) return EXIT_IP_DEFAULT_WORKERS
    return value.coerceIn(1, EXIT_IP_MAX_WORKERS)
}

fun clampExitIpIntervalMinutes(value: Int?): Int {
    if (value == null) return EXIT_IP_DEFAULT_INTERVAL_MINUTES
    return value.coerceIn(EXIT_IP_MIN_INTERVAL_MINUTES, EXIT_IP_MAX_INTERVAL_MINUTES)
}

data class CloudflareChallengeInfo(
    val detected: Boolean,
    val reason: String = "",
    val marker: String = "",
)

/**
 * Generic Cloudflare challenge/block detection (status, `cf-mitigated` header and challenge page
 * body markers only — never `cf-ray` / `server: cloudflare` alone).
 */
fun detectExitIpCloudflareChallenge(
    status: Int?,
    server: String = "",
    cfMitigated: String = "",
    body: String = "",
    enabled: Boolean = true,
): CloudflareChallengeInfo {
    if (!enabled) return CloudflareChallengeInfo(false)
    val code = status ?: 0
    val mitigated = cfMitigated.trim().lowercase()
    if (mitigated.contains("challenge")) {
        return CloudflareChallengeInfo(true, "cf-mitigated: challenge", "cf-mitigated")
    }
    if (code == 503 && server.lowercase().contains("cloudflare")) {
        return CloudflareChallengeInfo(true, "HTTP 503 from Cloudflare", "503")
    }
    val lower = body.lowercase()
    for (keyword in EXIT_IP_CF_CHALLENGE_KEYWORDS) {
        if (lower.contains(keyword)) {
            return CloudflareChallengeInfo(true, "Cloudflare challenge page ($keyword)", keyword)
        }
    }
    return CloudflareChallengeInfo(false)
}

private fun exitIpStatusOkForTarget(target: ExitIpProbeTarget, code: Int): Boolean {
    if (code < 200 || code >= 400) return false
    if (target.okStatuses.isNotEmpty()) return target.okStatuses.contains(code)
    // Without redirects, 3xx is only a redirect instruction (may lead to a login / challenge page).
    if (!target.followRedirects && code >= 300) return false
    return true
}

fun isSelectorGroupType(type: String): Boolean =
    type.equals("select", ignoreCase = true) || type.equals("selector", ignoreCase = true)

fun collectExitIpNodes(proxies: List<ExitIpMetaProxy>): List<ExitIpNodeView> {
    val out = ArrayList<ExitIpNodeView>()
    val seen = HashSet<String>()
    for (item in proxies) {
        val name = item.name
        if (name.isEmpty() || !seen.add(name)) continue
        val server = item.server.trim()
        out.add(
            ExitIpNodeView(
                name = name,
                type = item.type,
                server = server,
                host = nodeHost(server),
            )
        )
    }
    return out
}

fun collectExitIpGroups(groups: List<ExitIpMetaGroup>, nodes: List<ExitIpNodeView>): List<ExitIpGroupView> {
    val nodeNames = nodes.map { it.name }.toSet()
    val out = ArrayList<ExitIpGroupView>()
    for (group in groups) {
        if (group.name.isEmpty()) continue
        out.add(
            ExitIpGroupView(
                name = group.name,
                type = group.type,
                now = "",
                members = group.members.filter { it in nodeNames },
            )
        )
    }
    return out
}

/** Default node: start from the first group's selected entry and follow nested group selections. */
fun resolveDefaultNode(nodes: List<ExitIpNodeView>, groups: List<ExitIpGroupView>): String {
    val nodeNames = nodes.map { it.name }.toSet()
    val groupByName = groups.associateBy { it.name }
    var defaultNode = ""
    outer@ for (group in groups) {
        var cursor = group.now
        val visited = HashSet<String>()
        for (depth in 0 until 8) {
            if (cursor.isEmpty() || !visited.add(cursor)) break
            if (cursor in nodeNames) {
                defaultNode = cursor
                break@outer
            }
            cursor = groupByName[cursor]?.now ?: ""
        }
    }
    if (defaultNode.isEmpty()) {
        defaultNode = nodes.firstOrNull { it.host.isNotEmpty() }?.name ?: nodes.firstOrNull()?.name ?: ""
    }
    return defaultNode
}

/**
 * Which proxy groups currently resolve to a node whose server domain equals the given pin hosts.
 * Nested group selections (selector -> url-test -> node) are followed like in resolveDefaultNode.
 */
fun findPinUsers(
    hosts: Collection<String>,
    nodes: List<ExitIpNodeView>,
    groups: List<ExitIpGroupView>
): Map<String, List<String>> {
    if (hosts.isEmpty()) return emptyMap()
    val hostSet = hosts.toSet()
    val nodeByName = nodes.associateBy { it.name }
    val groupByName = groups.associateBy { it.name }
    val result = LinkedHashMap<String, MutableList<String>>()
    for (group in groups) {
        if (group.now.isEmpty()) continue
        var cursor = group.now
        val visited = HashSet<String>()
        var nodeName: String? = null
        for (depth in 0 until 8) {
            if (cursor.isEmpty() || !visited.add(cursor)) break
            if (nodeByName.containsKey(cursor)) {
                nodeName = cursor
                break
            }
            cursor = groupByName[cursor]?.now ?: ""
        }
        val node = nodeName?.let { nodeByName[it] } ?: continue
        if (node.host.isEmpty() || node.host !in hostSet) continue
        result.getOrPut(node.host) { ArrayList() }.add(group.name)
    }
    return result
}

/**
 * Effective state of a pin:
 * null = not currently used by any group (unverified), true = egress matches, false = mismatch/failed.
 */
fun evaluatePinActive(usedBy: List<String>, egressIp: String, pinIp: String): Boolean? {
    if (usedBy.isEmpty()) return null
    return egressIp.isNotEmpty() && egressIp == pinIp
}

enum class ExitIpPinDisplayState {
    Active,
    Inactive,
    /** Kernel has a config loaded but no group currently resolves to the pinned node domain. */
    Unverified,
    /** Kernel has no config loaded (service stopped / cold start), so group selections are unknown. */
    UnverifiedKernelStopped,
}

fun exitIpPinDisplay(active: Boolean?, kernelLoaded: Boolean): ExitIpPinDisplayState = when (active) {
    true -> ExitIpPinDisplayState.Active
    false -> ExitIpPinDisplayState.Inactive
    null -> if (kernelLoaded) ExitIpPinDisplayState.Unverified else ExitIpPinDisplayState.UnverifiedKernelStopped
}

/**
 * Scan results and progress belong to the node that was scanned. When the user selects another
 * node in the picker, the stale results must not be shown (nor pinned) as if they were the selected
 * node's results.
 */
fun exitIpJobMatchesNode(job: ExitIpJob, selectedNode: String): Boolean =
    job.node.isNotEmpty() && job.node == selectedNode

/**
 * Whether the running core actually has the profile config loaded. The default (empty) core
 * config still exposes a built-in GLOBAL group, so simply checking "any group exists" is not
 * enough; when the profile defines groups, at least one of them must be present in the runtime.
 */
fun isExitIpKernelLoaded(profileGroupNames: Collection<String>, runtimeGroupNames: Set<String>): Boolean {
    if (runtimeGroupNames.isEmpty()) return false
    if (profileGroupNames.isEmpty()) return true
    return profileGroupNames.any { it in runtimeGroupNames }
}

fun mergeExitIpHosts(existing: Map<String, JsonElement>, pins: Map<String, String>): Map<String, JsonElement> {
    val validPins = LinkedHashMap<String, String>()
    for ((host, ip) in pins) {
        if (!isDomainName(host)) continue
        val normalizedIp = ip.trim()
        if (!isIpv4(normalizedIp)) continue
        validPins[normalizeHost(host)] = normalizedIp
    }
    if (validPins.isEmpty()) return existing
    val out = LinkedHashMap<String, JsonElement>()
    for ((key, value) in existing) {
        val normalized = if (isDomainName(key)) normalizeHost(key) else key
        if (normalized in validPins) continue
        out[key] = value
    }
    for ((host, ip) in validPins) {
        out[host] = JsonPrimitive(ip)
    }
    return out
}

fun uniqueClonePrefix(existingNames: Set<String>, count: Int): String {
    var prefix = "__exit_ip_"
    for (attempt in 0 until 10) {
        val collides = (0 until count).any { existingNames.contains("$prefix$it") }
        if (!collides) return prefix
        prefix += "_"
    }
    return "${prefix}${System.currentTimeMillis()}_"
}

/**
 * Builds the temporary probe additions: one cloned proxy per candidate IP (only name/server change,
 * Go copies the remaining fields from the source node) plus a mixed listener per clone.
 */
fun buildExitIpProbePlan(
    existingNames: Set<String>,
    nodeName: String,
    ips: List<String>,
    ports: List<Int>
): ExitIpProbeSpec {
    require(ips.size == ports.size) { "Candidate IP count does not match port count" }
    if (nodeName.isEmpty()) throw IllegalArgumentException("nodeName is empty")
    if (ips.isEmpty()) throw IllegalArgumentException("No candidate IPs")
    val prefix = uniqueClonePrefix(existingNames, ips.size)
    val clones = ips.mapIndexed { index, ip -> ExitIpCloneSpec(name = "$prefix$index", server = ip) }
    val listeners = ports.mapIndexed { index, port ->
        ExitIpListenerSpec(name = "${prefix}listener_$index", port = port, proxy = "$prefix$index")
    }
    return ExitIpProbeSpec(node = nodeName, clones = clones, listeners = listeners)
}

// ---------------------------------------------------------------------------
// feature mode / enabled hosts / global target (v3 settings)
// ---------------------------------------------------------------------------

fun normalizeExitIpMode(value: String?): String =
    when (value?.trim()?.lowercase()) {
        EXIT_IP_MODE_AUTO -> EXIT_IP_MODE_AUTO
        EXIT_IP_MODE_OFF -> EXIT_IP_MODE_OFF
        else -> EXIT_IP_MODE_MANUAL
    }

/**
 * Legacy migration: an explicit valid stored mode wins; otherwise `auto.enabled == true` means
 * auto mode and everything else (pins present or not) becomes manual mode.
 */
fun migrateExitIpMode(storedMode: String?, legacyAutoEnabled: Boolean): String {
    val explicit = storedMode?.trim()?.lowercase()
    if (explicit == EXIT_IP_MODE_AUTO || explicit == EXIT_IP_MODE_MANUAL || explicit == EXIT_IP_MODE_OFF) {
        return explicit
    }
    return if (legacyAutoEnabled) EXIT_IP_MODE_AUTO else EXIT_IP_MODE_MANUAL
}

/** Normalizes / dedupes / caps the enabled host domains; invalid entries are dropped. */
fun sanitizeExitIpEnabledHosts(values: Collection<String>?): List<String> {
    if (values == null) return emptyList()
    val out = LinkedHashSet<String>()
    for (raw in values) {
        val host = raw.trim().trimEnd('.').lowercase()
        if (!isDomainName(host)) continue
        out.add(host)
        if (out.size >= EXIT_IP_MAX_ENABLED_HOSTS) break
    }
    return out.toList()
}

/**
 * Pins that are actually applied to the runtime `hosts` map: off mode -> none; otherwise only
 * hosts that are enabled. Stored pins of disabled hosts are preserved (not applied, not cancelled).
 */
fun effectiveExitIpPins(store: ExitIpPinStore): Map<String, String> {
    if (normalizeExitIpMode(store.mode) == EXIT_IP_MODE_OFF) return emptyMap()
    if (store.enabledHosts.isEmpty()) return emptyMap()
    val enabled = store.enabledHosts.toSet()
    return store.pins.filterKeys { it in enabled }
}

/** Global probe target to use when a request does not carry an explicit target. */
fun globalExitIpTarget(store: ExitIpPinStore): ExitIpProbeTarget =
    store.target?.let { cloneExitIpTarget(it) } ?: cloneExitIpTarget(EXIT_IP_GENERIC_TARGET)

/** Converts a stored probe target back to a request input (keeps builtin ids / generic fields). */
fun exitIpTargetToInput(target: ExitIpProbeTarget): ExitIpTargetInput {
    val id = target.id.trim().lowercase()
    if (id == EXIT_IP_EHENTAI_TARGET.id && target.url == EXIT_IP_EHENTAI_TARGET.url) {
        return ExitIpTargetInput(id = EXIT_IP_EHENTAI_TARGET.id, url = EXIT_IP_EHENTAI_TARGET.url)
    }
    if (id == EXIT_IP_HANIME1_TARGET.id && target.url == EXIT_IP_HANIME1_TARGET.url) {
        return ExitIpTargetInput(id = EXIT_IP_HANIME1_TARGET.id, url = EXIT_IP_HANIME1_TARGET.url)
    }
    val inputId = if (id == EXIT_IP_GENERIC_TARGET.id) EXIT_IP_GENERIC_TARGET.id else "custom"
    return ExitIpTargetInput(
        id = inputId,
        name = target.name,
        url = target.url,
        bannedKeywords = target.bannedKeywords,
        okKeywords = target.okKeywords,
        blockedKeywords = target.blockedKeywords,
        okStatuses = target.okStatuses,
        followRedirects = target.followRedirects,
        cfChallengeDetection = target.cfChallengeDetection,
    )
}

/** A saved custom preset as a probe target input (roundtrips through normalizeExitIpTarget). */
fun exitIpPresetToTargetInput(preset: ExitIpCustomPreset): ExitIpTargetInput = ExitIpTargetInput(
    id = "custom",
    name = preset.name,
    url = preset.url,
    bannedKeywords = preset.bannedKeywords,
    okKeywords = preset.okKeywords,
    blockedKeywords = preset.blockedKeywords,
    okStatuses = preset.okStatuses,
    followRedirects = preset.followRedirects,
    cfChallengeDetection = preset.cfChallengeDetection,
)

// ---------------------------------------------------------------------------
// home screen derivations (pure)
// ---------------------------------------------------------------------------

/** Main policy group + node selected through it (nested group selections followed). */
data class ExitIpHomeNode(
    val group: String = "",
    val node: String = "",
    val host: String = "",
    /** true when a non-selector group (url-test / fallback / load-balance …) picked the node. */
    val autoSelected: Boolean = false,
)

fun resolveExitIpHomeNode(
    nodes: List<ExitIpNodeView>,
    groups: List<ExitIpGroupView>,
    preferredGroup: String = EXIT_IP_PREFERRED_GROUP,
): ExitIpHomeNode {
    val nodeByName = nodes.associateBy { it.name }
    val groupByName = groups.associateBy { it.name }

    fun follow(start: ExitIpGroupView): ExitIpHomeNode? {
        var cursor = start.now
        if (cursor.isEmpty()) return null
        val visited = HashSet<String>()
        var auto = !isSelectorGroupType(start.type)
        for (depth in 0 until 8) {
            if (cursor.isEmpty() || !visited.add(cursor)) return null
            val node = nodeByName[cursor]
            if (node != null) {
                return ExitIpHomeNode(group = start.name, node = node.name, host = node.host, autoSelected = auto)
            }
            val next = groupByName[cursor] ?: return null
            auto = auto || !isSelectorGroupType(next.type)
            cursor = next.now
        }
        return null
    }

    if (preferredGroup.isNotEmpty()) {
        val preferred = groupByName[preferredGroup]
        if (preferred != null) {
            follow(preferred)?.let { return it }
        }
    }
    for (group in groups) {
        follow(group)?.let { return it }
    }
    return ExitIpHomeNode()
}

/**
 * Home screen "current egress IP" badge: kernel stopped -> kernel-stopped; no applied pin for the
 * current host (or a no-usable last check) -> unpinned / no-usable; pin applied -> active when the
 * measured egress equals the pinned IP, inactive when it differs, unverified when egress is unknown.
 */
fun deriveExitIpHomeState(
    kernelLoaded: Boolean,
    pinIp: String,
    pinApplied: Boolean,
    pinStatus: String,
    egressIp: String,
): String {
    if (!kernelLoaded) return EXIT_IP_HOME_STATE_KERNEL_STOPPED
    if (pinIp.isEmpty() || !pinApplied) {
        return if (pinStatus == "no-usable") EXIT_IP_HOME_STATE_NO_USABLE else EXIT_IP_HOME_STATE_UNPINNED
    }
    if (pinStatus == "no-usable") return EXIT_IP_HOME_STATE_NO_USABLE
    return when {
        egressIp.isNotEmpty() && egressIp == pinIp -> EXIT_IP_HOME_STATE_ACTIVE
        egressIp.isNotEmpty() -> EXIT_IP_HOME_STATE_INACTIVE
        else -> EXIT_IP_HOME_STATE_UNVERIFIED
    }
}

/** Node list of the main selector group for the home node picker dialog. */
data class ExitIpNodePicker(
    val group: String = "",
    val current: String = "",
    val nodes: List<String> = emptyList(),
)

fun buildExitIpNodePicker(
    nodes: List<ExitIpNodeView>,
    groups: List<ExitIpGroupView>,
    preferredGroup: String = EXIT_IP_PREFERRED_GROUP,
): ExitIpNodePicker {
    val home = resolveExitIpHomeNode(nodes, groups, preferredGroup)
    val preferred = groups.firstOrNull { it.name == preferredGroup && it.members.isNotEmpty() }
    // When the main group only holds nested groups (no direct node members) the resolved current
    // node lives in another group; pick that group so the dialog can check `current` and patch it.
    val group = preferred?.takeIf { home.node.isEmpty() || home.node in it.members }
        ?: groups.firstOrNull { home.node.isNotEmpty() && home.node in it.members }
        ?: preferred
        ?: groups.firstOrNull { isSelectorGroupType(it.type) && it.members.isNotEmpty() }
        ?: groups.firstOrNull { it.members.isNotEmpty() }
        ?: return ExitIpNodePicker()
    val nodeByName = nodes.associateBy { it.name }
    val groupByName = groups.associateBy { it.name }
    var cursor = group.now
    var current = ""
    val visited = HashSet<String>()
    for (depth in 0 until 8) {
        if (cursor.isEmpty() || !visited.add(cursor)) break
        if (nodeByName.containsKey(cursor)) {
            current = cursor
            break
        }
        cursor = groupByName[cursor]?.now ?: ""
    }
    return ExitIpNodePicker(group = group.name, current = current, nodes = group.members)
}

/**
 * Candidate rows for the home "switch exit IP" sheet: usable first (lowest latency), then the
 * pinned IP, then the rest. The pinned IP is included even when it is not part of the pool.
 */
fun buildExitIpCandidates(job: ExitIpJob?, pinnedIp: String): List<ExitIpCandidateView> {
    if (job == null) return emptyList()
    if (job.cancelled) {
        // A cancelled scan keeps a partial pool / results; only the already-pinned IP stays offered
        // (unprobed candidates must never be presented as pinnable).
        return if (pinnedIp.isEmpty()) emptyList()
        else listOf(ExitIpCandidateView(ip = pinnedIp, state = "", pinned = true, usable = false))
    }
    val out = ArrayList<ExitIpCandidateView>()
    val seen = HashSet<String>()
    for (ip in job.pool) {
        if (!seen.add(ip)) continue
        val result = job.results[ip]
        val state = (result?.state ?: ExitIpProbeState.Pending).name.lowercase()
        out.add(
            ExitIpCandidateView(
                ip = ip,
                state = state,
                delayMs = result?.delayMs,
                pinned = ip == pinnedIp,
                usable = isExitIpResultUsable(result),
            )
        )
    }
    if (pinnedIp.isNotEmpty() && seen.add(pinnedIp)) {
        out.add(ExitIpCandidateView(ip = pinnedIp, state = "", pinned = true, usable = false))
    }
    out.sortWith(
        compareBy<ExitIpCandidateView> { if (it.usable) 0 else if (it.pinned) 1 else 2 }
            .thenBy { it.delayMs ?: Long.MAX_VALUE }
            .thenBy { it.ip }
    )
    return out
}

/**
 * Home screen "enabled config" row state. Unpinned rows are always `unpinned` (or `no-usable` when
 * the last check found no usable IP); a pinned row cannot be verified while the core is not
 * loaded, so it is `kernel-stopped` regardless of any stale selection record.
 */
fun deriveExitIpHomeItemState(
    kernelLoaded: Boolean,
    ip: String,
    status: String,
    active: Boolean?,
): String {
    if (ip.isEmpty()) {
        return if (status == "no-usable") EXIT_IP_HOME_STATE_NO_USABLE else EXIT_IP_HOME_STATE_UNPINNED
    }
    if (status == "no-usable") return EXIT_IP_HOME_STATE_NO_USABLE
    if (!kernelLoaded) return EXIT_IP_HOME_STATE_KERNEL_STOPPED
    return when (exitIpPinDisplay(active, kernelLoaded)) {
        ExitIpPinDisplayState.Active -> EXIT_IP_HOME_STATE_ACTIVE
        ExitIpPinDisplayState.Inactive -> EXIT_IP_HOME_STATE_INACTIVE
        ExitIpPinDisplayState.Unverified -> EXIT_IP_HOME_STATE_UNVERIFIED
        ExitIpPinDisplayState.UnverifiedKernelStopped -> EXIT_IP_HOME_STATE_KERNEL_STOPPED
    }
}

// ---------------------------------------------------------------------------
// exit-ip-pins.json (v3)
//   { version: 3, mode, enabledHosts: [], target, auto: {...}, pins: { host: ip }, items: { host: meta } }
// v2 ({ version: 2, auto, pins, items }) and v1 ({ pins }) are still accepted: `auto.enabled == true`
// -> mode=auto else manual; missing `enabledHosts` defaults to the pinned hosts; corrupt data falls
// back to safe values.
// ---------------------------------------------------------------------------

private val STORE_JSON = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
}

private val EXIT_IP_PROBE_STATES = setOf("pending", "ok", "banned", "blocked", "timeout", "failed")
private val EXIT_IP_PIN_STATUSES = setOf("ok", "no-usable", "error")

private fun JsonObject.stringOrNull(key: String): String? {
    val element = this[key] as? JsonPrimitive ?: return null
    return if (element.isString) element.content else null
}

private fun JsonObject.longOrNull(key: String): Long? {
    val element = this[key] as? JsonPrimitive ?: return null
    return element.content.trim().toLongOrNull()
}

private fun JsonObject.intOrNull(key: String): Int? {
    val element = this[key] as? JsonPrimitive ?: return null
    return element.content.trim().toIntOrNull()
}

private fun JsonObject.boolOrNull(key: String): Boolean? {
    val element = this[key] as? JsonPrimitive ?: return null
    return when (element.content.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

private fun cleanMetaText(value: String?, limit: Int = 240): String {
    if (value == null) return ""
    return value.replace(Regex("\\s+"), " ").trim().take(limit)
}

private fun cleanMetaTime(value: Long?): Long = if (value == null || value <= 0) 0 else value

private fun cleanMetaDelay(value: Long?): Long? {
    if (value == null || value < 0) return null
    return value.coerceAtMost(3_600_000L)
}

private fun sanitizeExitIpPinMeta(element: JsonElement?): ExitIpPinMeta {
    val obj = element as? JsonObject ?: return ExitIpPinMeta()
    val source = if (obj.stringOrNull("source") == "auto") "auto" else "manual"
    val target = parseExitIpProbeTarget(obj["target"])
    val node = cleanMetaText(obj.stringOrNull("node"), 120)
    val delayMs = cleanMetaDelay(obj.longOrNull("delayMs"))
    val timeoutSeconds = when {
        obj["timeoutSeconds"] == null -> null
        else -> clampExitIpTimeout(obj.intOrNull("timeoutSeconds"))
    }
    val lastCheckState = obj.stringOrNull("lastCheckState")?.trim()?.lowercase().orEmpty()
        .takeIf { it in EXIT_IP_PROBE_STATES }.orEmpty()
    val status = obj.stringOrNull("status")?.trim()?.lowercase().orEmpty()
        .takeIf { it in EXIT_IP_PIN_STATUSES }.orEmpty()
    val candidates = ArrayList<String>()
    val rawCandidates = obj["candidates"] as? JsonArray
    if (rawCandidates != null) {
        for (item in rawCandidates) {
            val ip = (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: continue
            if (!isIpv4(ip) || candidates.contains(ip)) continue
            candidates.add(ip)
            if (candidates.size >= EXIT_IP_MAX_CANDIDATES_STORED) break
        }
    }
    return ExitIpPinMeta(
        source = source,
        target = target,
        node = node,
        delayMs = delayMs,
        timeoutSeconds = timeoutSeconds,
        pinnedAt = cleanMetaTime(obj.longOrNull("pinnedAt")),
        lastCheckAt = cleanMetaTime(obj.longOrNull("lastCheckAt")),
        lastCheckState = lastCheckState,
        lastCheckDetail = cleanMetaText(obj.stringOrNull("lastCheckDetail")),
        lastSwitchAt = cleanMetaTime(obj.longOrNull("lastSwitchAt")),
        lastSwitchFrom = cleanMetaText(obj.stringOrNull("lastSwitchFrom"), 64),
        lastSwitchReason = cleanMetaText(obj.stringOrNull("lastSwitchReason")),
        lastError = cleanMetaText(obj.stringOrNull("lastError")),
        status = status,
        candidates = candidates,
    )
}

private fun sanitizeExitIpPinsMap(element: JsonElement?): Map<String, String> {
    val obj = element as? JsonObject ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for ((host, value) in obj) {
        val ip = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        if (!isDomainName(host)) continue
        val normalizedIp = ip.trim()
        if (!isIpv4(normalizedIp)) continue
        result[normalizeHost(host)] = normalizedIp
    }
    return result
}

private fun parseExitIpAutoSettings(element: JsonElement?): ExitIpAutoSettings {
    val obj = element as? JsonObject ?: return ExitIpAutoSettings()
    return ExitIpAutoSettings(
        enabled = obj.boolOrNull("enabled") == true,
        intervalMinutes = clampExitIpIntervalMinutes(
            if (obj["intervalMinutes"] == null) null else obj.intOrNull("intervalMinutes")
        ),
        lastRunAt = cleanMetaTime(obj.longOrNull("lastRunAt")),
        lastResult = cleanMetaText(obj.stringOrNull("lastResult")),
    )
}

private fun parseExitIpEnabledHostsField(element: JsonElement?, pins: Map<String, String>): List<String> {
    // Legacy v1/v2 files have no enabledHosts field: hosts that already have a pin default to enabled.
    if (element == null) return pins.keys.toList()
    val array = element as? JsonArray ?: return pins.keys.toList()
    val raw = ArrayList<String>()
    for (item in array) {
        val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        raw.add(text)
    }
    return sanitizeExitIpEnabledHosts(raw)
}

fun parseExitIpPinStore(raw: String?): ExitIpPinStore {
    val empty = ExitIpPinStore()
    if (raw.isNullOrBlank()) return empty
    return try {
        val root = Json.parseToJsonElement(raw) as? JsonObject ?: return empty
        val pins = sanitizeExitIpPinsMap(root["pins"])
        val rawItems = root["items"] as? JsonObject ?: JsonObject(emptyMap())
        val items = LinkedHashMap<String, ExitIpPinMeta>()
        for (host in pins.keys) {
            items[host] = sanitizeExitIpPinMeta(rawItems[host])
        }
        val parsedAuto = parseExitIpAutoSettings(root["auto"])
        val mode = migrateExitIpMode(root.stringOrNull("mode"), parsedAuto.enabled)
        ExitIpPinStore(
            pins = pins,
            items = items,
            auto = parsedAuto.copy(enabled = mode == EXIT_IP_MODE_AUTO),
            mode = mode,
            enabledHosts = parseExitIpEnabledHostsField(root["enabledHosts"], pins),
            target = parseExitIpProbeTarget(root["target"]),
        )
    } catch (e: Exception) {
        empty
    }
}

fun saveExitIpPinStoreToJson(store: ExitIpPinStore): String {
    val mode = normalizeExitIpMode(store.mode)
    val enabledHosts = sanitizeExitIpEnabledHosts(store.enabledHosts)
    val clean = parseExitIpPinStore(
        exitIpJson.encodeToString(
            ExitIpPinStore.serializer(),
            store.copy(
                mode = mode,
                auto = store.auto.copy(enabled = mode == EXIT_IP_MODE_AUTO),
                enabledHosts = enabledHosts,
            ),
        )
    )
    val file = ExitIpPinFile(
        version = 3,
        mode = mode,
        enabledHosts = enabledHosts,
        target = clean.target,
        auto = clean.auto.copy(enabled = mode == EXIT_IP_MODE_AUTO),
        pins = clean.pins,
        items = clean.items,
    )
    return STORE_JSON.encodeToString(ExitIpPinFile.serializer(), file) + "\n"
}

/** v1 compatibility helpers (pins map only). */
fun loadExitIpPinsFromJson(raw: String?): Map<String, String> = parseExitIpPinStore(raw).pins

fun saveExitIpPinsToJson(pins: Map<String, String>): String =
    saveExitIpPinStoreToJson(ExitIpPinStore(pins = pins))

// ---------------------------------------------------------------------------
// exit-ip-presets.json (custom probe presets)
//   { version: 1, presets: [ { id, name, url, ... } ] }
// ---------------------------------------------------------------------------

private val EXIT_IP_PRESET_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

data class NormalizedExitIpPresetFields(
    val name: String,
    val url: String,
    val bannedKeywords: List<String>,
    val okKeywords: List<String>,
    val blockedKeywords: List<String>,
    val okStatuses: List<Int>,
    val followRedirects: Boolean,
    val cfChallengeDetection: Boolean,
)

/** Validates and cleans the user-editable fields of a custom preset. */
fun normalizeExitIpPresetInput(input: ExitIpPresetInput): NormalizedExitIpPresetFields {
    val name = input.name.trim().take(60)
    require(name.isNotEmpty()) { "Preset name is required" }
    require(isValidHttpUrl(input.url)) { "Preset URL must be an http(s) URL" }
    return NormalizedExitIpPresetFields(
        name = name,
        url = input.url.trim(),
        bannedKeywords = cleanExitIpKeywords(input.bannedKeywords),
        okKeywords = cleanExitIpKeywords(input.okKeywords),
        blockedKeywords = cleanExitIpKeywords(input.blockedKeywords),
        okStatuses = normalizeExitIpOkStatuses(input.okStatuses),
        followRedirects = input.followRedirects != false,
        cfChallengeDetection = input.cfChallengeDetection != false,
    )
}

fun createExitIpPresetId(now: Long = System.currentTimeMillis()): String {
    val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
    val random = (1..6).map { alphabet.random() }.joinToString("")
    return "p-${now.toString(36)}-$random"
}

fun parseExitIpPreset(element: JsonElement?): ExitIpCustomPreset? {
    val obj = element as? JsonObject ?: return null
    val id = obj.stringOrNull("id")?.trim().orEmpty()
    if (!EXIT_IP_PRESET_ID_REGEX.matches(id)) return null
    val fields = try {
        normalizeExitIpPresetInput(
            ExitIpPresetInput(
                name = obj.stringOrNull("name").orEmpty(),
                url = obj.stringOrNull("url").orEmpty(),
                bannedKeywords = (obj["bannedKeywords"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content },
                okKeywords = (obj["okKeywords"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content },
                blockedKeywords = (obj["blockedKeywords"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content },
                okStatuses = (obj["okStatuses"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.toIntOrNull() },
                followRedirects = obj.boolOrNull("followRedirects") != false,
                cfChallengeDetection = obj.boolOrNull("cfChallengeDetection") != false,
            )
        )
    } catch (e: Exception) {
        return null
    }
    val createdAt = cleanMetaTime(obj.longOrNull("createdAt"))
    val updatedAt = cleanMetaTime(obj.longOrNull("updatedAt")).let { if (it == 0L) createdAt else it }
    return ExitIpCustomPreset(
        id = id,
        name = fields.name,
        url = fields.url,
        bannedKeywords = fields.bannedKeywords,
        okKeywords = fields.okKeywords,
        blockedKeywords = fields.blockedKeywords,
        okStatuses = fields.okStatuses,
        followRedirects = fields.followRedirects,
        cfChallengeDetection = fields.cfChallengeDetection,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}

fun parseExitIpPresets(raw: String?): List<ExitIpCustomPreset> {
    if (raw.isNullOrBlank()) return emptyList()
    return try {
        val root = Json.parseToJsonElement(raw)
        val list = when (root) {
            is JsonArray -> root
            is JsonObject -> root["presets"] as? JsonArray ?: JsonArray(emptyList())
            else -> return emptyList()
        }
        val out = ArrayList<ExitIpCustomPreset>()
        val seen = HashSet<String>()
        for (item in list) {
            val preset = parseExitIpPreset(item) ?: continue
            if (!seen.add(preset.id)) continue
            out.add(preset)
            if (out.size >= EXIT_IP_MAX_PRESETS) break
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

fun saveExitIpPresetsToJson(presets: List<ExitIpCustomPreset>): String {
    val clean = presets.filter { EXIT_IP_PRESET_ID_REGEX.matches(it.id) }
        .filter { runCatching { normalizeExitIpPresetInput(it.toPresetInput()) }.isSuccess }
        .distinctBy { it.id }
        .take(EXIT_IP_MAX_PRESETS)
    val file = ExitIpPresetFile(version = 1, presets = clean)
    return STORE_JSON.encodeToString(ExitIpPresetFile.serializer(), file) + "\n"
}

fun ExitIpCustomPreset.toPresetInput(): ExitIpPresetInput = ExitIpPresetInput(
    id = id,
    name = name,
    url = url,
    bannedKeywords = bannedKeywords,
    okKeywords = okKeywords,
    blockedKeywords = blockedKeywords,
    okStatuses = okStatuses,
    followRedirects = followRedirects,
    cfChallengeDetection = cfChallengeDetection,
)

/** Inserts or updates a preset in the list (pure; persistence is the caller's job). */
fun upsertExitIpPresetList(
    presets: List<ExitIpCustomPreset>,
    input: ExitIpPresetInput,
    now: Long = System.currentTimeMillis(),
): Pair<List<ExitIpCustomPreset>, ExitIpCustomPreset> {
    val fields = normalizeExitIpPresetInput(input)
    val requestedId = input.id?.trim().orEmpty()
    val existingIndex = if (requestedId.isNotEmpty()) presets.indexOfFirst { it.id == requestedId } else -1
    if (existingIndex >= 0) {
        val existing = presets[existingIndex]
        val updated = existing.copy(
            name = fields.name,
            url = fields.url,
            bannedKeywords = fields.bannedKeywords,
            okKeywords = fields.okKeywords,
            blockedKeywords = fields.blockedKeywords,
            okStatuses = fields.okStatuses,
            followRedirects = fields.followRedirects,
            cfChallengeDetection = fields.cfChallengeDetection,
            updatedAt = now,
        )
        val next = presets.toMutableList().also { it[existingIndex] = updated }
        return next.toList() to updated
    }
    val id = if (EXIT_IP_PRESET_ID_REGEX.matches(requestedId)) requestedId else createExitIpPresetId(now)
    val created = ExitIpCustomPreset(
        id = id,
        name = fields.name,
        url = fields.url,
        bannedKeywords = fields.bannedKeywords,
        okKeywords = fields.okKeywords,
        blockedKeywords = fields.blockedKeywords,
        okStatuses = fields.okStatuses,
        followRedirects = fields.followRedirects,
        cfChallengeDetection = fields.cfChallengeDetection,
        createdAt = now,
        updatedAt = now,
    )
    return (presets + created) to created
}

fun deleteExitIpPresetFromList(presets: List<ExitIpCustomPreset>, id: String): List<ExitIpCustomPreset> =
    presets.filterNot { it.id == id }

data class ExitIpClassifyResult(
    val state: ExitIpProbeState,
    val ok: Boolean,
    val status: Int?,
    val error: String,
    val detail: String,
)

private fun snippet(text: String, limit: Int = 120): String =
    text.replace(Regex("\\s+"), " ").trim().take(limit)

fun classifyExitIpResponse(
    target: ExitIpProbeTarget,
    statusCode: Int?,
    headers: Map<String, String>,
    body: String
): ExitIpClassifyResult {
    val lowerHeaders = HashMap<String, String>()
    for ((key, value) in headers) lowerHeaders[key.lowercase()] = value
    return classifyExitIpResponse(target, statusCode, { lowerHeaders[it] ?: "" }, body)
}

/**
 * Maps one HTTP response to ok / banned / blocked / failed.
 * Order matters: banned first (a ban page is also HTTP 200), then blocked, then ok.
 */
fun classifyExitIpResponse(
    target: ExitIpProbeTarget,
    statusCode: Int?,
    header: (String) -> String,
    body: String
): ExitIpClassifyResult {
    val code = statusCode ?: 0
    val text = body
    val lower = text.lowercase()
    val status = if (code != 0) code else null

    // 1) IP rate limited page: usually HTTP 200, so it has to be checked before ok
    val bannedMarker = target.bannedKeywords.firstOrNull { it.isNotEmpty() && lower.contains(it) }
    if (bannedMarker != null) {
        val expires = Regex("the ban expires in[^.<]*", RegexOption.IGNORE_CASE).find(text)?.value
        return ExitIpClassifyResult(
            ExitIpProbeState.Banned,
            false,
            status,
            "IP rate-limited",
            snippet(expires ?: text)
        )
    }

    // 2) blocked: 403 / 429, Cloudflare challenge (cf-mitigated / 503+cloudflare / challenge page
    //    keywords) or custom blocked keywords. Checked before ok because a challenge page can be
    //    HTTP 200 and still contain the ok keyword (e.g. hanime1's "Just a moment..." page).
    val server = header("server").lowercase()
    val mitigated = header("cf-mitigated").trim().lowercase()
    val cf = detectExitIpCloudflareChallenge(
        status = code,
        server = server,
        cfMitigated = mitigated,
        body = text,
        enabled = target.cfChallengeDetection,
    )
    val blockedKeyword = target.blockedKeywords.firstOrNull { it.isNotEmpty() && lower.contains(it) }
    val blocked = code == 403 || code == 429 || cf.detected || blockedKeyword != null
    if (blocked) {
        // Only used for the error label (not for detection): cf-ray appears on normal CF sites too.
        val cfLike = cf.detected ||
            mitigated.contains("challenge") ||
            server.contains("cloudflare") ||
            header("cf-ray").isNotEmpty()
        return ExitIpClassifyResult(
            ExitIpProbeState.Blocked,
            false,
            status,
            if (cfLike) "Cloudflare challenge" else if (code != 0) "HTTP $code" else "Blocked",
            if (cf.detected) snippet("${cf.reason} · $text") else snippet(text)
        )
    }

    // 3) normal page: acceptable status + ok keywords (empty okKeywords = status only)
    val keywordOk = target.okKeywords.isEmpty() ||
        target.okKeywords.any { it.isNotEmpty() && lower.contains(it) }
    if (exitIpStatusOkForTarget(target, code) && keywordOk) {
        return ExitIpClassifyResult(ExitIpProbeState.Ok, true, status, "", "")
    }

    // 4) anything else
    return ExitIpClassifyResult(
        ExitIpProbeState.Failed,
        false,
        status,
        if (code != 0) "HTTP $code" else "Unexpected response",
        ""
    )
}

fun classifyExitIpError(errorName: String, message: String, timeoutHint: Boolean = false): Pair<ExitIpProbeState, String> {
    val signature = "$errorName $message"
    if (timeoutHint || Regex("timeout|timed out|UND_ERR_.*TIMEOUT|ETIMEDOUT", RegexOption.IGNORE_CASE).containsMatchIn(signature)) {
        return ExitIpProbeState.Timeout to "Timeout"
    }
    val name = errorName.ifEmpty { "Error" }
    return ExitIpProbeState.Failed to "$name: $message".take(160)
}

fun parseIpifyIp(body: String): String {
    val trimmed = body.trim()
    var value = trimmed
    try {
        val element = Json.parseToJsonElement(trimmed)
        if (element is JsonObject) {
            val ipElement = element["ip"]
            if (ipElement is JsonPrimitive && ipElement.isString) value = ipElement.content.trim()
        }
    } catch (e: Exception) {
        // plain text IP
    }
    return if (isIpAddress(value)) value else ""
}

fun pendingExitIpResult(): ExitIpProbeResult = ExitIpProbeResult(state = ExitIpProbeState.Pending)

fun summarizeExitIpJob(job: ExitIpJob): ExitIpJobSummary {
    var pending = 0
    var ok = 0
    var banned = 0
    var blocked = 0
    var timeout = 0
    var failed = 0
    for (result in job.results.values) {
        when (result.state) {
            ExitIpProbeState.Pending -> pending++
            ExitIpProbeState.Ok -> ok++
            ExitIpProbeState.Banned -> banned++
            ExitIpProbeState.Blocked -> blocked++
            ExitIpProbeState.Timeout -> timeout++
            ExitIpProbeState.Failed -> failed++
        }
    }
    return ExitIpJobSummary(pending, ok, banned, blocked, timeout, failed)
}
