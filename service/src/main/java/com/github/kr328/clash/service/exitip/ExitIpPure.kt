package com.github.kr328.clash.service.exitip

import kotlinx.serialization.json.Json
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

val EXIT_IP_EHENTAI_TARGET = ExitIpProbeTarget(
    id = "e-hentai",
    name = "E-Hentai",
    url = "https://e-hentai.org/",
    bannedKeywords = listOf("temporarily banned", "excessive request rate", "excessive pageloads"),
    okKeywords = listOf("e-hentai"),
    blockedKeywords = listOf("just a moment", "attention required", "cf-chl", "challenge-platform"),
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

private fun cleanKeywords(value: List<String>?): List<String> {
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

fun normalizeExitIpTarget(input: ExitIpTargetInput?): ExitIpProbeTarget {
    if (input == null || !isValidHttpUrl(input.url)) return EXIT_IP_EHENTAI_TARGET
    val url = input.url.trim()
    if (url == EXIT_IP_EHENTAI_TARGET.url && input.bannedKeywords == null && input.okKeywords == null && input.blockedKeywords == null) {
        return EXIT_IP_EHENTAI_TARGET
    }
    val hostname = try {
        URI(url).host ?: url
    } catch (e: Exception) {
        url
    }
    val banned = cleanKeywords(input.bannedKeywords)
    val okKeywords = cleanKeywords(input.okKeywords)
    val blocked = cleanKeywords(input.blockedKeywords)
    val labels = hostname.split('.')
    val defaultOk = if (labels.size >= 2) labels[labels.size - 2] else hostname
    val name = input.name?.trim()?.take(60)?.ifEmpty { null } ?: hostname
    return ExitIpProbeTarget(
        id = "custom",
        name = name,
        url = url,
        bannedKeywords = banned.ifEmpty { EXIT_IP_EHENTAI_TARGET.bannedKeywords },
        okKeywords = okKeywords.ifEmpty { listOf(defaultOk) },
        blockedKeywords = blocked.ifEmpty { EXIT_IP_EHENTAI_TARGET.blockedKeywords },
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

fun loadExitIpPinsFromJson(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return try {
        val root = Json.parseToJsonElement(raw) as? JsonObject ?: return emptyMap()
        val pinsObj = root["pins"] as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        for ((host, element) in pinsObj) {
            val ip = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if (!isDomainName(host)) continue
            val normalizedIp = ip.trim()
            if (!isIpv4(normalizedIp)) continue
            result[normalizeHost(host)] = normalizedIp
        }
        result
    } catch (e: Exception) {
        emptyMap()
    }
}

fun saveExitIpPinsToJson(pins: Map<String, String>): String {
    val clean = LinkedHashMap<String, String>()
    for ((host, ip) in pins) {
        if (!isDomainName(host)) continue
        val normalizedIp = ip.trim()
        if (!isIpv4(normalizedIp)) continue
        clean[normalizeHost(host)] = normalizedIp
    }
    val obj = buildJsonObject {
        put("pins", buildJsonObject {
            for ((host, ip) in clean) put(host, JsonPrimitive(ip))
        })
    }
    return PRETTY_JSON.encodeToString(JsonObject.serializer(), obj) + "\n"
}

private val PRETTY_JSON = Json { prettyPrint = true }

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

    // 2) blocked: 403 / 429, cf-mitigated: challenge, 503 + cloudflare, challenge page keywords
    val server = header("server").lowercase()
    val mitigated = header("cf-mitigated").trim().lowercase()
    val challengeBody = target.blockedKeywords.any { it.isNotEmpty() && lower.contains(it) }
    val blocked = code == 403 ||
        code == 429 ||
        mitigated == "challenge" ||
        (code == 503 && server.contains("cloudflare")) ||
        challengeBody
    if (blocked) {
        val cfLike = server.contains("cloudflare") ||
            mitigated == "challenge" ||
            challengeBody ||
            header("cf-ray").isNotEmpty()
        return ExitIpClassifyResult(
            ExitIpProbeState.Blocked,
            false,
            status,
            if (cfLike) "Cloudflare challenge" else "HTTP $code",
            snippet(text)
        )
    }

    // 3) normal page
    if (code in 200..399 && target.okKeywords.any { it.isNotEmpty() && lower.contains(it) }) {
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
