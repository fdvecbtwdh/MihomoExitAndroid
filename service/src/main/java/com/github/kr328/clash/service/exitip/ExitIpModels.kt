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

@Serializable
data class ExitIpProbeTarget(
    val id: String,
    val name: String,
    val url: String,
    val bannedKeywords: List<String>,
    val okKeywords: List<String>,
    val blockedKeywords: List<String>,
)

@Serializable
data class ExitIpTargetInput(
    val name: String? = null,
    val url: String,
    val bannedKeywords: List<String>? = null,
    val okKeywords: List<String>? = null,
    val blockedKeywords: List<String>? = null,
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

@Serializable
data class ExitIpPinView(
    val host: String,
    val ip: String,
    /** true = egress matches pin, false = mismatch / could not verify, null = no selector currently uses this domain */
    val active: Boolean? = null,
    val egressIp: String = "",
    val usedBy: List<String> = emptyList(),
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
data class ExitIpSnapshot(
    val job: ExitIpJob = ExitIpJob(),
    val pins: List<ExitIpPinView> = emptyList(),
    val nodes: List<ExitIpNodeView> = emptyList(),
    val groups: List<ExitIpGroupView> = emptyList(),
    val defaultNode: String = "",
    /** true when a config is loaded in the in-process core (proxy groups / selections are known). */
    val kernelLoaded: Boolean = false,
)

@Serializable
data class ExitIpScanRequest(
    val node: String,
    val target: ExitIpTargetInput? = null,
    val timeoutSeconds: Int? = null,
    val workers: Int? = null,
)

@Serializable
data class ExitIpPinRequest(
    val host: String,
    val ip: String,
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

@Serializable
data class ExitIpPinFile(
    val pins: Map<String, String> = emptyMap(),
)

data class ExitIpJobSummary(
    val pending: Int = 0,
    val ok: Int = 0,
    val banned: Int = 0,
    val blocked: Int = 0,
    val timeout: Int = 0,
    val failed: Int = 0,
)
