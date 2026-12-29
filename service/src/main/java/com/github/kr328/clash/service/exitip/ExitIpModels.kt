package com.github.kr328.clash.service.exitip

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Shared JSON codec for the exit IP picker (service <-> UI, and extras to the Go core). */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
val exitIpJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    explicitNulls = false
}

@Serializable
enum class ExitIpProbeState {
    @SerialName("pending")
    Pending,

    @SerialName("ok")
    Ok,

    @SerialName("banned")
    Banned,

    @SerialName("blocked")
    Blocked,

    @SerialName("timeout")
    Timeout,

    @SerialName("failed")
    Failed,
}

/**
 * A probe target (builtin preset or custom). Mirrors the Windows client's ExitIpProbeTarget.
 * `okStatuses` empty = accept 200..399; `followRedirects` / `cfChallengeDetection` default to true.
 */
@Serializable
data class ExitIpProbeTarget(
    val id: String = "",
    val name: String = "",
    val url: String,
    val bannedKeywords: List<String> = emptyList(),
    val okKeywords: List<String> = emptyList(),
    val blockedKeywords: List<String> = emptyList(),
    val okStatuses: List<Int> = emptyList(),
    val followRedirects: Boolean = true,
    val cfChallengeDetection: Boolean = true,
)

@Serializable
data class ExitIpTargetInput(
    val id: String? = null,
    val name: String? = null,
    val url: String,
    val bannedKeywords: List<String>? = null,
    val okKeywords: List<String>? = null,
    val blockedKeywords: List<String>? = null,
    val okStatuses: List<Int>? = null,
    val followRedirects: Boolean? = null,
    val cfChallengeDetection: Boolean? = null,
)

@Serializable
data class ExitIpProbeResult(
    val state: ExitIpProbeState,
    val ok: Boolean = false,
    val status: Int? = null,
    val delayMs: Long? = null,
    val error: String = "",
    val detail: String = "",
    val egressIp: String = "",
    val egressOk: Boolean = false,
)

@Serializable
data class ExitIpJob(
    val state: String = "idle",
    val node: String = "",
    val host: String = "",
    val pool: List<String> = emptyList(),
    val results: Map<String, ExitIpProbeResult> = emptyMap(),
    val total: Int = 0,
    val done: Int = 0,
    val error: String = "",
    val startedAt: Long = 0,
    val finishedAt: Long? = null,
    val cancelled: Boolean = false,
    val target: ExitIpProbeTarget = EXIT_IP_EHENTAI_TARGET,
)

/** Per-domain progress of the "scan all nodes and auto-pin" job. */
@Serializable
data class ExitIpAutoDomainResult(
    val host: String,
    val nodes: List<String> = emptyList(),
    /** pending | scanning | probing | done | skipped | error */
    val state: String = "pending",
    val pool: List<String> = emptyList(),
    val results: Map<String, ExitIpProbeResult> = emptyMap(),
    val total: Int = 0,
    val done: Int = 0,
    val error: String = "",
    val message: String = "",
    val bestIp: String = "",
    val bestDelayMs: Long? = null,
    val pinned: Boolean = false,
    /** auto | manual | "" */
    val source: String = "",
)

@Serializable
data class ExitIpAutoJob(
    val state: String = "idle",
    val target: ExitIpProbeTarget = EXIT_IP_GENERIC_TARGET,
    val domains: List<ExitIpAutoDomainResult> = emptyList(),
    val total: Int = 0,
    val done: Int = 0,
    val currentHost: String = "",
    val error: String = "",
    val startedAt: Long = 0,
    val finishedAt: Long? = null,
    val cancelled: Boolean = false,
    val pinnedCount: Int = 0,
)

@Serializable
data class ExitIpPinMeta(
    val source: String = "manual",
    val target: ExitIpProbeTarget? = null,
    val node: String = "",
    val delayMs: Long? = null,
    val timeoutSeconds: Int? = null,
    val pinnedAt: Long = 0,
    val lastCheckAt: Long = 0,
    val lastCheckState: String = "",
    val lastCheckDetail: String = "",
    val lastSwitchAt: Long = 0,
    val lastSwitchFrom: String = "",
    val lastSwitchReason: String = "",
    val lastError: String = "",
    /** ok | no-usable | error | "" */
    val status: String = "",
    val candidates: List<String> = emptyList(),
)

@Serializable
data class ExitIpAutoSettings(
    val enabled: Boolean = false,
    val intervalMinutes: Int = EXIT_IP_DEFAULT_INTERVAL_MINUTES,
    val lastRunAt: Long = 0,
    val lastResult: String = "",
)

/**
 * v3 exit-ip-pins.json: { version: 3, mode, enabledHosts, target, auto, pins, items }.
 * v2 ({ version: 2, auto, pins, items }) and v1 ({ pins }) are still accepted: `auto.enabled == true`
 * migrates to mode=auto, otherwise manual mode; hosts with a pin default to enabled.
 */
@Serializable
data class ExitIpPinStore(
    val pins: Map<String, String> = emptyMap(),
    val items: Map<String, ExitIpPinMeta> = emptyMap(),
    val auto: ExitIpAutoSettings = ExitIpAutoSettings(),
    /** auto | manual | off (EXIT_IP_MODE_*). `auto.enabled` mirrors mode == auto on save/parse. */
    val mode: String = EXIT_IP_MODE_MANUAL,
    /** Node domains that take part in auto scan / patrol / the home screen (in the current profile). */
    val enabledHosts: List<String> = emptyList(),
    /** Global probe target; null = built-in Generic target. */
    val target: ExitIpProbeTarget? = null,
)

@Serializable
data class ExitIpPinView(
    val host: String,
    val ip: String,
    /** true = egress matches pin, false = mismatch / could not verify, null = no selector currently uses this domain */
    val active: Boolean? = null,
    /** false = the host is not enabled (or mode is off), so this pin is stored but not applied to hosts. */
    val enabled: Boolean = true,
    val egressIp: String = "",
    val usedBy: List<String> = emptyList(),
    val source: String = "manual",
    val targetName: String = "",
    val node: String = "",
    val delayMs: Long? = null,
    val pinnedAt: Long = 0,
    val lastCheckAt: Long = 0,
    val lastCheckState: String = "",
    val lastCheckDetail: String = "",
    val lastSwitchAt: Long = 0,
    val lastSwitchFrom: String = "",
    val lastSwitchReason: String = "",
    val lastError: String = "",
    val status: String = "",
    val candidateCount: Int = 0,
)

@Serializable
data class ExitIpCustomPreset(
    val id: String,
    val name: String,
    val url: String,
    val bannedKeywords: List<String> = emptyList(),
    val okKeywords: List<String> = emptyList(),
    val blockedKeywords: List<String> = emptyList(),
    val okStatuses: List<Int> = emptyList(),
    val followRedirects: Boolean = true,
    val cfChallengeDetection: Boolean = true,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

@Serializable
data class ExitIpPresetInput(
    val id: String? = null,
    val name: String,
    val url: String,
    val bannedKeywords: List<String>? = null,
    val okKeywords: List<String>? = null,
    val blockedKeywords: List<String>? = null,
    val okStatuses: List<Int>? = null,
    val followRedirects: Boolean? = null,
    val cfChallengeDetection: Boolean? = null,
)

@Serializable
data class ExitIpPresetDeleteRequest(
    val id: String = "",
)

@Serializable
data class ExitIpAutoView(
    val enabled: Boolean = false,
    val intervalMinutes: Int = EXIT_IP_DEFAULT_INTERVAL_MINUTES,
    val lastRunAt: Long = 0,
    val lastResult: String = "",
    val mode: String = EXIT_IP_MODE_MANUAL,
)

@Serializable
data class ExitIpPatrolView(
    val running: Boolean = false,
    val lastRunAt: Long = 0,
    val lastResult: String = "",
    val nextRunAt: Long = 0,
)

@Serializable
data class ExitIpNodeView(
    val name: String,
    val type: String = "",
    val server: String = "",
    /** node domain when server is a domain, else empty (IP nodes have no exit IP pool) */
    val host: String = "",
)

@Serializable
data class ExitIpGroupView(
    val name: String,
    val type: String = "",
    val now: String = "",
    val members: List<String> = emptyList(),
)

@Serializable
data class ExitIpTargetInspectResult(
    val url: String,
    val status: Int? = null,
    val title: String = "",
    val server: String = "",
    val cfMitigated: String = "",
    val blocked: Boolean = false,
    val blockedReason: String = "",
    /** proxy | direct */
    val via: String = "direct",
    val delayMs: Long? = null,
    val keywords: List<String> = emptyList(),
    val suggested: ExitIpPresetInput? = null,
    val error: String = "",
)

@Serializable
data class ExitIpSnapshot(
    val job: ExitIpJob = ExitIpJob(),
    val autoJob: ExitIpAutoJob = ExitIpAutoJob(),
    val pins: List<ExitIpPinView> = emptyList(),
    val nodes: List<ExitIpNodeView> = emptyList(),
    val groups: List<ExitIpGroupView> = emptyList(),
    val defaultNode: String = "",
    /** true when a config is loaded in the in-process core (proxy groups / selections are known). */
    val kernelLoaded: Boolean = false,
    val presets: List<ExitIpCustomPreset> = emptyList(),
    val auto: ExitIpAutoView = ExitIpAutoView(),
    val patrol: ExitIpPatrolView = ExitIpPatrolView(),
    /** auto | manual | off */
    val mode: String = EXIT_IP_MODE_MANUAL,
    val enabledHosts: List<String> = emptyList(),
    /** Global probe target (null = built-in Generic target). */
    val target: ExitIpProbeTarget? = null,
)

/** One row of the home screen's "enabled configs" list. `state` comes from deriveExitIpHomeItemState(). */
@Serializable
data class ExitIpHomeItem(
    val host: String = "",
    val node: String = "",
    val nodes: List<String> = emptyList(),
    val ip: String = "",
    /** auto | manual | "" */
    val source: String = "",
    /** ok | no-usable | error | "" */
    val status: String = "",
    val active: Boolean? = null,
    val delayMs: Long? = null,
    val targetName: String = "",
    val pinnedAt: Long = 0,
    val lastCheckAt: Long = 0,
    val lastCheckDetail: String = "",
    val lastError: String = "",
    val lastSwitchAt: Long = 0,
    val lastSwitchFrom: String = "",
    val lastSwitchReason: String = "",
    val candidateCount: Int = 0,
    /** active | inactive | unverified | kernel-stopped | no-usable | unpinned */
    val state: String = EXIT_IP_HOME_STATE_UNPINNED,
)

/** Home screen card view (see ExitIpManager.home()). */
@Serializable
data class ExitIpHomeView(
    /** auto | manual | off (off = card hidden) */
    val mode: String = EXIT_IP_MODE_MANUAL,
    val intervalMinutes: Int = EXIT_IP_DEFAULT_INTERVAL_MINUTES,
    val lastRunAt: Long = 0,
    val lastResult: String = "",
    val nextRunAt: Long = 0,
    val patrolRunning: Boolean = false,
    val scanning: Boolean = false,
    val scanDone: Int = 0,
    val scanTotal: Int = 0,
    val scanPinned: Int = 0,
    /** Main policy group name (e.g. "🚀 节点选择"). */
    val currentGroup: String = "",
    /** Node selected by the main policy group (nested groups followed). */
    val currentNode: String = "",
    val currentNodeHost: String = "",
    /** true when the selection is made by an automatic group (url-test / fallback / …). */
    val currentAutoSelected: Boolean = false,
    val kernelLoaded: Boolean = false,
    /** Actual egress IP through the running tunnel ("" when unavailable). */
    val egressIp: String = "",
    /** active | inactive | unverified | kernel-stopped | no-usable | unpinned */
    val egressState: String = EXIT_IP_HOME_STATE_UNPINNED,
    /** manual | auto | "" (no pin applied to the current node) */
    val egressSource: String = "",
    val egressPinnedIp: String = "",
    val egressDelayMs: Long? = null,
    val egressLastCheckAt: Long = 0,
    val egressLastCheckDetail: String = "",
    val egressLastError: String = "",
    val items: List<ExitIpHomeItem> = emptyList(),
    /** Number of domain-served hosts in the current profile (for guidance text). */
    val configHostCount: Int = 0,
    val autoTargetName: String = "",
)

@Serializable
data class ExitIpScanRequest(
    val node: String,
    val target: ExitIpTargetInput? = null,
    val timeoutSeconds: Int? = null,
    val workers: Int? = null,
)

@Serializable
data class ExitIpAutoScanRequest(
    val target: ExitIpTargetInput? = null,
    val timeoutSeconds: Int? = null,
    val workers: Int? = null,
)

@Serializable
data class ExitIpSetAutoRequest(
    val enabled: Boolean? = null,
    val intervalMinutes: Int? = null,
)

/** Set the feature mode (auto | manual | off) and/or the patrol interval. */
@Serializable
data class ExitIpSetModeRequest(
    val mode: String? = null,
    val intervalMinutes: Int? = null,
)

/** Replace the set of enabled node domains (only these are auto-scanned / patrolled / shown at home). */
@Serializable
data class ExitIpSetEnabledHostsRequest(
    val hosts: List<String> = emptyList(),
)

/** Set the global probe target used by "scan enabled configs and pin the lowest latency IP". */
@Serializable
data class ExitIpSetTargetRequest(
    val target: ExitIpTargetInput? = null,
)

@Serializable
data class ExitIpInspectRequest(
    val url: String,
    val timeoutSeconds: Int? = null,
)

@Serializable
data class ExitIpPinRequest(
    val host: String,
    val ip: String,
    val target: ExitIpTargetInput? = null,
    val delayMs: Long? = null,
)

@Serializable
data class ExitIpUnpinRequest(
    val host: String? = null,
    val all: Boolean = false,
)

@Serializable
data class ExitIpResult(
    val ok: Boolean = true,
    val error: String = "",
    val snapshot: ExitIpSnapshot? = null,
    val inspect: ExitIpTargetInspectResult? = null,
    val home: ExitIpHomeView? = null,
    val candidates: ExitIpCandidatesView? = null,
    val nodePicker: ExitIpNodePickerView? = null,
)

/** Node list of the main selector group for the home screen's node picker dialog. */
@Serializable
data class ExitIpNodePickerView(
    val group: String = "",
    /** Node currently selected through [group]'s selection chain ("" when unresolved). */
    val current: String = "",
    val nodes: List<String> = emptyList(),
)

/** One candidate row of the home "switch exit IP" sheet. */
@Serializable
data class ExitIpCandidateView(
    val ip: String = "",
    /** ok | banned | blocked | timeout | failed | pending */
    val state: String = "pending",
    val delayMs: Long? = null,
    val pinned: Boolean = false,
    /** state == ok and the api.ipify.org egress check matched the candidate IP */
    val usable: Boolean = false,
)

/** Candidates of the current node's domain for the home "switch exit IP" sheet (exitIpCandidates()). */
@Serializable
data class ExitIpCandidatesView(
    val host: String = "",
    val node: String = "",
    val mode: String = EXIT_IP_MODE_MANUAL,
    val pinnedIp: String = "",
    /** true while a scan is running for this node */
    val scanning: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    /** true when candidates come from a finished scan (cached or fresh) */
    val ready: Boolean = false,
    val error: String = "",
    val candidates: List<ExitIpCandidateView> = emptyList(),
)

@Serializable
data class ExitIpCandidatesRequest(
    /** true = start a fresh scan even when a finished scan for this node is cached */
    val rescan: Boolean = false,
)

@Serializable
data class ExitIpMetaProxy(
    val name: String = "",
    val type: String = "",
    val server: String = "",
)

@Serializable
data class ExitIpMetaGroup(
    val name: String = "",
    val type: String = "",
    val members: List<String> = emptyList(),
)

/** Effective raw config summary returned by the Go core (no credentials). */
@Serializable
data class ExitIpConfigMeta(
    val hosts: JsonObject = JsonObject(emptyMap()),
    val proxies: List<ExitIpMetaProxy> = emptyList(),
    val groups: List<ExitIpMetaGroup> = emptyList(),
)

@Serializable
data class ExitIpCloneSpec(
    val name: String,
    val server: String,
)

@Serializable
data class ExitIpListenerSpec(
    val name: String,
    val port: Int,
    val proxy: String,
)

/** Temporary probe additions handed to the Go core (see native/config/exit_ip.go). */
@Serializable
data class ExitIpProbeSpec(
    val node: String,
    val clones: List<ExitIpCloneSpec>,
    val listeners: List<ExitIpListenerSpec>,
)

@Serializable
data class ExitIpExtras(
    val hosts: JsonObject? = null,
    val mergeHosts: JsonObject? = null,
    val probe: ExitIpProbeSpec? = null,
)

/** On-disk exit-ip-pins.json (v3). Kept as a separate type so `version` is always written. */
@Serializable
data class ExitIpPinFile(
    val version: Int = 3,
    val mode: String = EXIT_IP_MODE_MANUAL,
    val enabledHosts: List<String> = emptyList(),
    val target: ExitIpProbeTarget? = null,
    val auto: ExitIpAutoSettings = ExitIpAutoSettings(),
    val pins: Map<String, String> = emptyMap(),
    val items: Map<String, ExitIpPinMeta> = emptyMap(),
)

/** On-disk exit-ip-presets.json. */
@Serializable
data class ExitIpPresetFile(
    val version: Int = 1,
    val presets: List<ExitIpCustomPreset> = emptyList(),
)

data class ExitIpJobSummary(
    val pending: Int = 0,
    val ok: Int = 0,
    val banned: Int = 0,
    val blocked: Int = 0,
    val timeout: Int = 0,
    val failed: Int = 0,
)
