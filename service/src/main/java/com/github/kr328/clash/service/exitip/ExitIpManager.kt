package com.github.kr328.clash.service.exitip

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.importedDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

internal class ExitIpScanCancelled : Exception("Scan cancelled")

/**
 * Exit IP picker service running in the :background process (same process as libclash).
 *
 * All methods are exposed to the UI through IClashManager as JSON envelopes (ExitIpResult).
 * The kernel side is the in-process mihomo tunnel: probing temporarily reloads the running
 * config with cloned proxies + local mixed listeners, then always restores the pinned config
 * (also on cancel / timeout / error).
 *
 * Second phase (ported from the Windows client): probe presets / Cloudflare detection, custom
 * presets + quick generate, "scan all nodes and auto-pin" and the timed patrol that switches an
 * auto-pinned IP when it stops being usable.
 */
class ExitIpManager(private val context: Context, private val scope: CoroutineScope) {
    private val pinsStore = ExitIpPinsStore(ExitIpCoreLoader.pinsFile(File(context.filesDir, "clash")))
    private val presetsStore = ExitIpPresetsStore(File(File(context.filesDir, "clash"), "exit-ip-presets.json"))
    private val transport = ExitIpAndroidTransport(context)
    private val stateLock = Any()
    private val schedulerLock = Any()

    @Volatile
    private var job: ExitIpJob = ExitIpJob()

    @Volatile
    private var autoJob: ExitIpAutoJob = ExitIpAutoJob()

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var autoCancelRequested = false

    @Volatile
    private var scanJob: Job? = null

    @Volatile
    private var autoScanJob: Job? = null

    @Volatile
    private var schedulerJob: Job? = null

    @Volatile
    private var nextPatrolAt = 0L

    @Volatile
    private var patrolRunning = false

    /** Last reason the timer round was skipped, so the skip is logged once per state change. */
    @Volatile
    private var lastSkipReason: String? = null

    @Volatile
    private var egressCache: EgressCache = EgressCache("", 0L)

    private data class EgressCache(val ip: String, val at: Long)

    private fun currentJob(): ExitIpJob = synchronized(stateLock) { job }

    private fun currentAutoJob(): ExitIpAutoJob = synchronized(stateLock) { autoJob }

    private fun isScanBusy(): Boolean = currentJob().state == "running" || currentAutoJob().state == "running"

    private fun updateJobIfCurrent(startedAt: Long, block: (ExitIpJob) -> ExitIpJob) {
        synchronized(stateLock) {
            val current = job
            if (current.state == "running" && current.startedAt == startedAt) {
                job = block(current)
            }
        }
    }

    private fun updateAutoJobIfCurrent(startedAt: Long, block: (ExitIpAutoJob) -> ExitIpAutoJob) {
        synchronized(stateLock) {
            val current = autoJob
            if (current.state == "running" && current.startedAt == startedAt) {
                autoJob = block(current)
            }
        }
    }

    private fun updateAutoDomainIfCurrent(startedAt: Long, host: String, block: (ExitIpAutoDomainResult) -> ExitIpAutoDomainResult) {
        updateAutoJobIfCurrent(startedAt) { current ->
            current.copy(domains = current.domains.map { if (it.host == host) block(it) else it })
        }
    }

    private fun bumpAutoDone(startedAt: Long) {
        updateAutoJobIfCurrent(startedAt) { current ->
            current.copy(done = (current.done + 1).coerceAtMost(current.total), currentHost = "")
        }
    }

    private fun activeProfile(): Pair<UUID, File>? {
        val uuid = try {
            ServiceStore(context).activeProfile
        } catch (e: Exception) {
            null
        } ?: return null
        val dir = context.importedDir.resolve(uuid.toString())
        if (!dir.isDirectory) return null
        return uuid to dir
    }

    private suspend fun dbSelections(uuid: UUID): Map<String, String> {
        return try {
            SelectionDao().querySelections(uuid).associate { it.proxy to it.selected }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun groupStates(): Map<String, Clash.GroupState> {
        return try {
            Clash.queryGroupStates()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** Snapshot of selectable Selector groups: group name -> currently selected proxy. */
    private fun selectorSnapshot(): Map<String, String> {
        return groupStates().filterValues { it.selectable }.mapValues { it.value.now }
    }

    // ---------------------------------------------------------------- snapshot

    suspend fun snapshot(): String = envelope(allowNetwork = true) { }

    private suspend fun buildSnapshot(allowNetwork: Boolean): ExitIpSnapshot {
        val active = activeProfile()
        val meta = active?.let { ExitIpCoreLoader.configMeta(it.second) }
        val nodes = collectExitIpNodes(meta?.proxies ?: emptyList())
        val baseGroups = collectExitIpGroups(meta?.groups ?: emptyList(), nodes)
        val runtimeStates = if (meta != null) groupStates() else emptyMap()
        val kernelLoaded = isExitIpKernelLoaded(
            (meta?.groups ?: emptyList()).map { it.name }.filter { it.isNotEmpty() },
            runtimeStates.keys,
        )
        val db = active?.let { dbSelections(it.first) } ?: emptyMap()
        val groups = baseGroups.map { group ->
            group.copy(now = runtimeStates[group.name]?.now ?: db[group.name] ?: "")
        }
        val defaultNode = resolveDefaultNode(nodes, groups)
        val store = pinsStore.loadStore()
        val mode = normalizeExitIpMode(store.mode)
        val pinViews = buildPinViews(store, nodes, groups, allowNetwork && active != null, mode, kernelLoaded)
        val auto = store.auto
        return ExitIpSnapshot(
            job = currentJob(),
            autoJob = currentAutoJob(),
            pins = pinViews,
            nodes = nodes,
            groups = groups,
            defaultNode = defaultNode,
            kernelLoaded = kernelLoaded,
            presets = presetsStore.load(),
            auto = ExitIpAutoView(
                enabled = mode == EXIT_IP_MODE_AUTO,
                intervalMinutes = auto.intervalMinutes,
                lastRunAt = auto.lastRunAt,
                lastResult = auto.lastResult,
                mode = mode,
            ),
            patrol = ExitIpPatrolView(
                running = patrolRunning,
                lastRunAt = auto.lastRunAt,
                lastResult = auto.lastResult,
                nextRunAt = nextPatrolAt,
            ),
            mode = mode,
            enabledHosts = store.enabledHosts,
            target = store.target,
        )
    }

    // ---------------------------------------------------------------- home screen

    // ---------------------------------------------------------------- home: node picker + switch sheet

    /** Node list of the main selector group for the home node picker dialog. Never throws. */
    suspend fun nodePicker(): String {
        return try {
            exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = true, nodePicker = buildNodePicker()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: node picker failed: ${errorMessage(e)}", e)
            try {
                exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = false, error = errorMessage(e)))
            } catch (e2: Exception) {
                """{"ok":false,"error":"node picker failed"}"""
            }
        }
    }

    private suspend fun buildNodePicker(): ExitIpNodePickerView {
        val active = activeProfile()
        val meta = active?.let { ExitIpCoreLoader.configMeta(it.second) }
        val nodes = collectExitIpNodes(meta?.proxies ?: emptyList())
        val baseGroups = collectExitIpGroups(meta?.groups ?: emptyList(), nodes)
        val runtimeStates = if (meta != null) groupStates() else emptyMap()
        val db = active?.let { dbSelections(it.first) } ?: emptyMap()
        val groups = baseGroups.map { g -> g.copy(now = runtimeStates[g.name]?.now ?: db[g.name] ?: "") }
        val picker = buildExitIpNodePicker(nodes, groups)
        return ExitIpNodePickerView(group = picker.group, current = picker.current, nodes = picker.nodes)
    }

    /**
     * Candidates of the current node's domain for the home "switch exit IP" sheet. Reuses the last
     * finished scan for this node when available, otherwise starts one (see [ExitIpCandidatesRequest.rescan]).
     * Never throws.
     */
    suspend fun candidates(requestJson: String): String {
        return try {
            val request = if (requestJson.isBlank()) {
                ExitIpCandidatesRequest()
            } else {
                exitIpJson.decodeFromString<ExitIpCandidatesRequest>(requestJson)
            }
            val view = buildCandidates(request.rescan)
            exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = true, candidates = view))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: candidates failed: ${errorMessage(e)}", e)
            try {
                exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = false, error = errorMessage(e)))
            } catch (e2: Exception) {
                """{"ok":false,"error":"candidates failed"}"""
            }
        }
    }

    private suspend fun buildCandidates(rescan: Boolean): ExitIpCandidatesView {
        val active = activeProfile()
        val store = pinsStore.loadStore()
        val mode = normalizeExitIpMode(store.mode)
        val meta = active?.let { ExitIpCoreLoader.configMeta(it.second) }
        val nodes = collectExitIpNodes(meta?.proxies ?: emptyList())
        val baseGroups = collectExitIpGroups(meta?.groups ?: emptyList(), nodes)
        val runtimeStates = if (meta != null) groupStates() else emptyMap()
        val db = active?.let { dbSelections(it.first) } ?: emptyMap()
        val groups = baseGroups.map { g -> g.copy(now = runtimeStates[g.name]?.now ?: db[g.name] ?: "") }
        val current = resolveExitIpHomeNode(nodes, groups)
        val nodeName = current.node
        val host = current.host
        val pinnedIp = if (host.isNotEmpty()) store.pins[host].orEmpty() else ""
        if (nodeName.isEmpty() || host.isEmpty()) {
            return ExitIpCandidatesView(mode = mode, node = nodeName, host = host, pinnedIp = pinnedIp)
        }
        var job0 = currentJob()
        var matches = job0.state != "idle" && exitIpJobMatchesNode(job0, nodeName)
        if (rescan || !matches) {
            val runningForNode = matches && job0.state == "running"
            var started = runningForNode
            if (!runningForNode) {
                // A scan for another node may still be running: cancel it first so the new scan can start.
                if (job0.state == "running") {
                    cancelRequested = true
                    val running = scanJob
                    if (running != null) {
                        withTimeoutOrNull(3500) { running.join() }
                    }
                }
                if (!isScanBusy() && !patrolRunning) {
                    try {
                        beginScan(
                            ExitIpScanRequest(
                                node = nodeName,
                                target = exitIpTargetToInput(globalExitIpTarget(store)),
                            )
                        )
                        started = true
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        return ExitIpCandidatesView(
                            mode = mode, node = nodeName, host = host, pinnedIp = pinnedIp,
                            error = errorMessage(e),
                        )
                    }
                }
            }
            job0 = currentJob()
            matches = job0.state != "idle" && exitIpJobMatchesNode(job0, nodeName)
            if (!started && !matches) {
                // Busy with a patrol / other scan: report "scanning" so the sheet keeps polling.
                return ExitIpCandidatesView(
                    mode = mode, node = nodeName, host = host, pinnedIp = pinnedIp,
                    scanning = true, done = job0.done, total = job0.total,
                )
            }
        }
        if (matches && job0.state == "running") {
            return ExitIpCandidatesView(
                mode = mode, node = nodeName, host = host, pinnedIp = pinnedIp,
                scanning = true, done = job0.done, total = job0.total,
            )
        }
        if (matches && job0.state == "error") {
            return ExitIpCandidatesView(
                mode = mode, node = nodeName, host = host, pinnedIp = pinnedIp,
                error = job0.error.ifBlank { "扫描失败" },
            )
        }
        val ready = matches && job0.state == "done"
        return ExitIpCandidatesView(
            mode = mode,
            node = nodeName,
            host = host,
            pinnedIp = pinnedIp,
            ready = ready,
            candidates = if (ready) buildExitIpCandidates(job0, pinnedIp) else emptyList(),
        )
    }

    /**
     * Lightweight home-screen card view: mode, current main-group node, actual egress IP +
     * derived badge, and one row per enabled config. Never throws.
     */
    suspend fun home(): String {
        return try {
            val view = buildHome()
            exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = true, home = view))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: home failed: ${errorMessage(e)}", e)
            try {
                exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = false, error = errorMessage(e)))
            } catch (e2: Exception) {
                """{"ok":false,"error":"home failed"}"""
            }
        }
    }

    private suspend fun buildHome(): ExitIpHomeView {
        val active = activeProfile()
        val store = pinsStore.loadStore()
        val mode = normalizeExitIpMode(store.mode)
        val meta = active?.let { ExitIpCoreLoader.configMeta(it.second) }
        val nodes = collectExitIpNodes(meta?.proxies ?: emptyList())
        val baseGroups = collectExitIpGroups(meta?.groups ?: emptyList(), nodes)
        val runtimeStates = if (meta != null) groupStates() else emptyMap()
        val kernelLoaded = isExitIpKernelLoaded(
            (meta?.groups ?: emptyList()).map { it.name }.filter { it.isNotEmpty() },
            runtimeStates.keys,
        )
        val db = active?.let { dbSelections(it.first) } ?: emptyMap()
        val groups = baseGroups.map { group -> group.copy(now = runtimeStates[group.name]?.now ?: db[group.name] ?: "") }
        val current = resolveExitIpHomeNode(nodes, groups)
        val grouped = groupExitIpNodesByHost(nodes)
        val configHosts = grouped.map { it.first }
        val enabledSet = store.enabledHosts.toSet()
        val modeOn = mode != EXIT_IP_MODE_OFF
        val egressIp = if (kernelLoaded && active != null && modeOn) currentEgressIp() else ""
        val used = findPinUsers(store.pins.keys, nodes, groups)
        val items = configHosts.filter { it in enabledSet }.map { host ->
            val names = grouped.first { it.first == host }.second
            val ip = store.pins[host].orEmpty()
            val pinMeta = store.items[host]
            val users = used[host] ?: emptyList()
            val pinActive = if (ip.isEmpty() || !modeOn || !kernelLoaded) null else evaluatePinActive(users, egressIp, ip)
            ExitIpHomeItem(
                host = host,
                node = names.firstOrNull().orEmpty(),
                nodes = names,
                ip = ip,
                source = if (ip.isEmpty()) "" else (if (pinMeta?.source == "auto") "auto" else "manual"),
                status = pinMeta?.status.orEmpty(),
                active = pinActive,
                delayMs = pinMeta?.delayMs,
                targetName = pinMeta?.target?.name.orEmpty(),
                pinnedAt = pinMeta?.pinnedAt ?: 0,
                lastCheckAt = pinMeta?.lastCheckAt ?: 0,
                lastCheckDetail = pinMeta?.lastCheckDetail.orEmpty(),
                lastError = pinMeta?.lastError.orEmpty(),
                lastSwitchAt = pinMeta?.lastSwitchAt ?: 0,
                lastSwitchFrom = pinMeta?.lastSwitchFrom.orEmpty(),
                lastSwitchReason = pinMeta?.lastSwitchReason.orEmpty(),
                candidateCount = pinMeta?.candidates?.size ?: 0,
                state = deriveExitIpHomeItemState(kernelLoaded, ip, pinMeta?.status.orEmpty(), pinActive),
            )
        }
        val currentHost = current.host
        val currentEnabled = currentHost.isNotEmpty() && currentHost in enabledSet
        val currentPinIp = if (modeOn && currentEnabled) store.pins[currentHost].orEmpty() else ""
        val currentMeta = store.items[currentHost]
        val currentPinApplied = currentPinIp.isNotEmpty() && modeOn && currentEnabled
        val egressState = deriveExitIpHomeState(
            kernelLoaded, currentPinIp, currentPinApplied, currentMeta?.status.orEmpty(), egressIp
        )
        val autoJob = currentAutoJob()
        return ExitIpHomeView(
            mode = mode,
            intervalMinutes = clampExitIpIntervalMinutes(store.auto.intervalMinutes),
            lastRunAt = store.auto.lastRunAt,
            lastResult = store.auto.lastResult,
            nextRunAt = nextPatrolAt,
            patrolRunning = patrolRunning,
            scanning = autoJob.state == "running",
            scanDone = autoJob.done,
            scanTotal = autoJob.total,
            scanPinned = autoJob.pinnedCount,
            currentGroup = current.group,
            currentNode = current.node,
            currentNodeHost = currentHost,
            currentAutoSelected = current.autoSelected,
            kernelLoaded = kernelLoaded,
            egressIp = egressIp,
            egressState = egressState,
            egressSource = if (currentPinApplied) (if (currentMeta?.source == "auto") "auto" else "manual") else "",
            egressPinnedIp = if (currentPinApplied) currentPinIp else "",
            egressDelayMs = if (currentPinApplied) currentMeta?.delayMs else null,
            egressLastCheckAt = if (currentPinApplied) currentMeta?.lastCheckAt ?: 0 else 0,
            egressLastCheckDetail = if (currentPinApplied) currentMeta?.lastCheckDetail.orEmpty() else "",
            egressLastError = if (currentPinApplied) currentMeta?.lastError.orEmpty() else "",
            items = items,
            configHostCount = configHosts.size,
            autoTargetName = globalExitIpTarget(store).name,
        )
    }

    private suspend fun buildPinViews(
        store: ExitIpPinStore,
        nodes: List<ExitIpNodeView>,
        groups: List<ExitIpGroupView>,
        allowNetwork: Boolean,
        mode: String,
        kernelLoaded: Boolean,
    ): List<ExitIpPinView> {
        val pins = store.pins
        if (pins.isEmpty()) return emptyList()
        val used = findPinUsers(pins.keys, nodes, groups)
        val applied = if (mode == EXIT_IP_MODE_OFF) emptySet() else store.enabledHosts.toSet()
        val anyUsed = pins.keys.any { host -> host in applied && (used[host]?.isNotEmpty() ?: false) }
        var egressIp = ""
        if (allowNetwork && anyUsed) {
            egressIp = currentEgressIp()
        }
        return pins.entries.map { (host, ip) ->
            val users = used[host] ?: emptyList()
            val meta = store.items[host] ?: ExitIpPinMeta(source = "manual")
            val hostApplied = host in applied
            ExitIpPinView(
                host = host,
                ip = ip,
                // Without a loaded core the real egress is unknown: leave the state "unverified".
                active = if (!hostApplied || !kernelLoaded) null else evaluatePinActive(users, egressIp, ip),
                enabled = hostApplied,
                egressIp = if (hostApplied && users.isNotEmpty()) egressIp else "",
                usedBy = users,
                source = if (meta.source == "auto") "auto" else "manual",
                targetName = meta.target?.name.orEmpty(),
                node = meta.node,
                delayMs = meta.delayMs,
                pinnedAt = meta.pinnedAt,
                lastCheckAt = meta.lastCheckAt,
                lastCheckState = meta.lastCheckState,
                lastCheckDetail = meta.lastCheckDetail,
                lastSwitchAt = meta.lastSwitchAt,
                lastSwitchFrom = meta.lastSwitchFrom,
                lastSwitchReason = meta.lastSwitchReason,
                lastError = meta.lastError,
                status = meta.status,
                candidateCount = meta.candidates.size,
            )
        }
    }

    private fun parsePort(address: String): Int? {
        val port = address.substringAfterLast(':').toIntOrNull() ?: return null
        return if (port in 1..65535) port else null
    }

    private fun parseHost(address: String): String {
        val host = address.substringBeforeLast(':').trim().removePrefix("[").removeSuffix("]")
        return host.ifEmpty { "127.0.0.1" }
    }

    /**
     * Actual egress IP through the running main tunnel: requests api.ipify.org through the core's
     * local HTTP listener (10s cache). Never waits for the reload lock (returns cached value when
     * a scan is in progress).
     */
    private suspend fun currentEgressIp(): String {
        val cached = egressCache
        if (cached.ip.isNotEmpty() && System.currentTimeMillis() - cached.at < EGRESS_CACHE_TTL_MS) {
            return cached.ip
        }
        if (!ExitIpLoadLock.mutex.tryLock()) return cached.ip
        try {
            var states = groupStates()
            if (states.isEmpty()) {
                val active = activeProfile()
                if (active != null) {
                    try {
                        val meta = ExitIpCoreLoader.configMeta(active.second)
                        ExitIpCoreLoader.loadProfileWithPinsLocked(active.second, pinsStore.loadEffective(), meta)
                        restoreSelectors(emptyMap(), active.first)
                    } catch (e: Exception) {
                        Log.w("exit-ip: cold load for egress check failed: ${e.message}", e)
                    }
                    states = groupStates()
                }
            }
            if (states.isEmpty()) return ""
            val listen = withContext(Dispatchers.IO) { Clash.startHttpEphemeral("127.0.0.1:0") } ?: return ""
            try {
                val port = parsePort(listen) ?: return ""
                val host = parseHost(listen)
                val ip = withContext(Dispatchers.IO) { ExitIpProber.fetchEgressViaProxy(port, 5000, proxyHost = host) }
                egressCache = EgressCache(ip, System.currentTimeMillis())
                return ip
            } finally {
                try {
                    Clash.stopHttpEphemeral()
                } catch (e: Exception) {
                    // ignore
                }
            }
        } catch (e: Exception) {
            Log.w("exit-ip: egress check failed: ${e.message}", e)
            return ""
        } finally {
            ExitIpLoadLock.mutex.unlock()
        }
    }

    /** Restores Selector groups after a reload: runtime snapshot first, SelectionDao as fallback. */
    private suspend fun restoreSelectors(before: Map<String, String>, uuid: UUID?) {
        val current = groupStates()
        if (current.isEmpty()) {
            if (before.isNotEmpty()) {
                Log.w("exit-ip: cannot restore selectors, no proxy group state available", null)
            }
            return
        }
        val desired = LinkedHashMap<String, String>()
        if (uuid != null) {
            for ((group, selected) in dbSelections(uuid)) {
                if (current[group]?.selectable == true) desired[group] = selected
            }
        }
        for ((group, selected) in before) {
            if (current[group]?.selectable == true) desired[group] = selected
        }
        for ((group, wanted) in desired) {
            if (current[group]?.now == wanted) continue
            try {
                Clash.patchSelector(group, wanted)
            } catch (e: Exception) {
                Log.w("exit-ip: restore selector $group -> $wanted failed: ${e.message}", e)
            }
        }
    }

    /**
     * Reloads the core with [newStore]'s pins (caller holds ExitIpLoadLock). On failure the
     * previous store is written back, the core reloaded with the old pins and selectors restored.
     */
    private suspend fun reloadStoreLocked(
        profileDir: File,
        uuid: UUID?,
        newStore: ExitIpPinStore,
        previousStore: ExitIpPinStore
    ) {
        val before = selectorSnapshot()
        try {
            val meta = ExitIpCoreLoader.configMeta(profileDir)
            ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, effectiveExitIpPins(newStore), meta)
        } catch (e: Exception) {
            val originalError = errorMessage(e)
            try {
                // Roll back pins/items only: settings (mode / enabled hosts / target / interval) may
                // have been changed by the user while this reload was in flight.
                val latest = pinsStore.loadStore()
                val rolled = latest.copy(pins = previousStore.pins, items = previousStore.items)
                pinsStore.saveStore(rolled)
                val meta = ExitIpCoreLoader.configMeta(profileDir)
                ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, effectiveExitIpPins(rolled), meta)
                restoreSelectors(before, uuid)
                egressCache = EgressCache("", 0L)
            } catch (rollbackError: Exception) {
                Log.w("exit-ip: rollback reload failed: ${rollbackError.message}", rollbackError)
            }
            throw IllegalStateException("重载失败")
        }
        restoreSelectors(before, uuid)
        egressCache = EgressCache("", 0L)
    }

    // ---------------------------------------------------------------- probing

    /**
     * Temporarily reloads the running config with cloned proxies for [ips] (all using [nodeName]
     * as the source proxy) + local mixed listeners, probes them in parallel and always restores
     * the pinned config + selectors afterwards.
     */
    private suspend fun probeHostIps(
        profileDir: File,
        uuid: UUID,
        nodeName: String,
        ips: List<String>,
        target: ExitIpProbeTarget,
        timeoutMs: Int,
        workers: Int,
        shouldStop: () -> Boolean,
        onResult: (String, ExitIpProbeResult) -> Unit = { _, _ -> },
    ): Map<String, ExitIpProbeResult> {
        val results = LinkedHashMap<String, ExitIpProbeResult>()
        if (ips.isEmpty()) return results
        val ports = withContext(Dispatchers.IO) { freeTcpPorts(ips.size) }
        if (shouldStop()) throw ExitIpScanCancelled()
        ExitIpLoadLock.mutex.withLock {
            if (shouldStop()) throw ExitIpScanCancelled()
            val before = selectorSnapshot()
            val meta = ExitIpCoreLoader.configMeta(profileDir)
            val existingNames = (meta?.proxies ?: emptyList()).map { it.name }.toSet()
            val plan = buildExitIpProbePlan(existingNames, nodeName, ips, ports)
            ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, pinsStore.loadEffective(), meta, plan)
            try {
                restoreSelectors(before, uuid)
                waitPortsReady(ports, 10_000, shouldStop)
                if (shouldStop()) throw ExitIpScanCancelled()
                runProbes(ports.zip(ips), target, timeoutMs, workers, shouldStop) { ip, result ->
                    results[ip] = result
                    onResult(ip, result)
                }
                if (shouldStop()) throw ExitIpScanCancelled()
            } finally {
                withContext(NonCancellable) {
                    restoreAfterScanLocked(profileDir, uuid, before)
                }
            }
        }
        return results
    }

    // ---------------------------------------------------------------- single scan

    suspend fun scan(requestJson: String): String = envelope(allowNetwork = false) {
        val request = exitIpJson.decodeFromString<ExitIpScanRequest>(requestJson)
        beginScan(request)
    }

    /** Starts a single-node scan (throws when busy / invalid); shared by scan() and the candidates sheet. */
    private suspend fun beginScan(request: ExitIpScanRequest) {
        if (isScanBusy() || patrolRunning) {
            throw IllegalStateException("正在扫描或巡检")
        }
        val nodeName = request.node.trim()
        if (nodeName.isEmpty()) throw IllegalArgumentException("未选择节点")
        val active = activeProfile() ?: throw IllegalStateException("没有可用配置")
        val meta = ExitIpCoreLoader.configMeta(active.second) ?: throw IllegalStateException("读取配置失败")
        val node = collectExitIpNodes(meta.proxies).firstOrNull { it.name == nodeName }
            ?: throw IllegalArgumentException("找不到节点：$nodeName")
        if (node.host.isEmpty()) {
            throw IllegalArgumentException("该节点无出口池")
        }
        val store = pinsStore.loadStore()
        if (normalizeExitIpMode(store.mode) == EXIT_IP_MODE_OFF) {
            throw IllegalStateException("出口 IP 已关闭")
        }
        // Explicit request target > global target (default Generic: status + CF rules).
        val target = normalizeExitIpTarget(
            request.target ?: exitIpTargetToInput(globalExitIpTarget(store))
        )
        val timeoutMs = clampExitIpTimeout(request.timeoutSeconds) * 1000
        val workers = clampExitIpWorkers(request.workers)
        val started = System.currentTimeMillis()
        val newJob = ExitIpJob(
            state = "running",
            node = nodeName,
            host = node.host,
            target = target,
            startedAt = started,
        )
        synchronized(stateLock) { job = newJob }
        cancelRequested = false
        scanJob = scope.launch { runScan(newJob, active.second, active.first, timeoutMs, workers) }
    }

    private suspend fun runScan(startJob: ExitIpJob, profileDir: File, uuid: UUID, timeoutMs: Int, workers: Int) {
        try {
            val pool = withContext(Dispatchers.IO) {
                discoverExitIpPool(transport, startJob.host, DiscoverExitIpPoolOptions(shouldStop = { cancelRequested }))
            }
            if (cancelRequested) throw ExitIpScanCancelled()
            if (pool.isEmpty()) throw IllegalStateException("无出口 IP")
            updateJobIfCurrent(startJob.startedAt) {
                it.copy(
                    pool = pool,
                    total = pool.size,
                    results = pool.associateWith { pendingExitIpResult() },
                )
            }
            probeHostIps(profileDir, uuid, startJob.node, pool, startJob.target, timeoutMs, workers, { cancelRequested }) { ip, result ->
                updateJobIfCurrent(startJob.startedAt) { current ->
                    val results = current.results.toMutableMap()
                    results[ip] = result
                    current.copy(
                        results = results,
                        done = (current.done + 1).coerceAtMost(current.total),
                    )
                }
            }
            if (cancelRequested) throw ExitIpScanCancelled()
            updateJobIfCurrent(startJob.startedAt) {
                it.copy(state = "done", cancelled = false, finishedAt = System.currentTimeMillis())
            }
        } catch (e: Throwable) {
            val cancelled = cancelRequested || e is ExitIpScanCancelled || e is CancellationException
            val message = errorMessage(e)
            updateJobIfCurrent(startJob.startedAt) {
                if (cancelled) {
                    it.copy(state = "done", cancelled = true, finishedAt = System.currentTimeMillis())
                } else {
                    it.copy(state = "error", error = message, finishedAt = System.currentTimeMillis())
                }
            }
            if (!cancelled) Log.w("exit-ip: scan failed: $message", e)
        } finally {
            scanJob = null
        }
    }

    suspend fun cancelScan(): String = envelope(allowNetwork = true) {
        if (currentJob().state == "running") {
            cancelRequested = true
            val running = scanJob
            if (running != null) {
                withTimeoutOrNull(3500) { running.join() }
            }
        }
    }

    private suspend fun restoreAfterScanLocked(profileDir: File, uuid: UUID?, before: Map<String, String>) {
        try {
            val meta = ExitIpCoreLoader.configMeta(profileDir)
            ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, pinsStore.loadEffective(), meta)
        } catch (e: Exception) {
            Log.e("exit-ip: restore after scan failed, falling back to plain load: ${e.message}", e)
            try {
                Clash.load(profileDir).await()
            } catch (e2: Exception) {
                Log.e("exit-ip: plain load after scan failed: ${e2.message}", e2)
            }
        }
        try {
            restoreSelectors(before, uuid)
        } catch (e: Exception) {
            Log.w("exit-ip: restore selectors after scan failed: ${e.message}", e)
        }
        egressCache = EgressCache("", 0L)
    }

    private suspend fun waitPortsReady(ports: List<Int>, timeoutMs: Long, shouldStop: () -> Boolean = { false }) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop()) throw ExitIpScanCancelled()
            val ready = withContext(Dispatchers.IO) { ports.all { isPortOpen(it) } }
            if (ready) return
            delay(100)
        }
        throw IllegalStateException("探测端口未就绪")
    }

    private fun isPortOpen(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 300)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun freeTcpPorts(count: Int): List<Int> {
        val servers = ArrayList<ServerSocket>()
        val ports = ArrayList<Int>()
        try {
            for (i in 0 until count) {
                val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
                ports.add(server.localPort)
                servers.add(server)
            }
        } finally {
            servers.forEach {
                try {
                    it.close()
                } catch (e: Exception) {
                    // ignore
                }
            }
        }
        return ports
    }

    private suspend fun runProbes(
        pairs: List<Pair<Int, String>>,
        target: ExitIpProbeTarget,
        timeoutMs: Int,
        workers: Int,
        shouldStop: () -> Boolean,
        onResult: (String, ExitIpProbeResult) -> Unit,
    ) = coroutineScope {
        val channel = Channel<String>(Channel.UNLIMITED)
        pairs.forEach { channel.trySend(it.second) }
        channel.close()
        val portByIp = pairs.associate { (port, ip) -> ip to port }
        val workerCount = workers.coerceIn(1, maxOf(1, pairs.size))
        repeat(workerCount) {
            launch(Dispatchers.IO) {
                while (true) {
                    val ip = channel.receiveCatching().getOrNull() ?: break
                    if (shouldStop()) break
                    val port = portByIp[ip] ?: continue
                    val result = try {
                        ExitIpProber.probeCandidate(port, ip, target, timeoutMs)
                    } catch (e: Exception) {
                        val (state, error) = classifyExitIpError(e.javaClass.simpleName ?: "Error", e.message ?: "")
                        ExitIpProbeResult(state = state, error = error)
                    }
                    onResult(ip, result)
                    if (shouldStop()) break
                }
            }
        }
    }

    // ---------------------------------------------------------------- scan all + auto pin

    suspend fun scanAll(requestJson: String): String = envelope(allowNetwork = false) {
        val request = exitIpJson.decodeFromString<ExitIpAutoScanRequest>(requestJson)
        if (isScanBusy() || patrolRunning) {
            throw IllegalStateException("正在扫描或巡检")
        }
        val store = pinsStore.loadStore()
        if (normalizeExitIpMode(store.mode) == EXIT_IP_MODE_OFF) {
            throw IllegalStateException("出口 IP 已关闭")
        }
        val active = activeProfile() ?: throw IllegalStateException("没有可用配置")
        val meta = ExitIpCoreLoader.configMeta(active.second) ?: throw IllegalStateException("读取配置失败")
        val nodes = collectExitIpNodes(meta.proxies)
        val allGrouped = groupExitIpNodesByHost(nodes)
        if (allGrouped.isEmpty()) throw IllegalStateException("没有域名节点")
        // Only enabled configs take part in auto scan / auto pin (the home screen shows them too).
        val enabled = store.enabledHosts.toSet()
        val grouped = allGrouped.filter { it.first in enabled }
        if (grouped.isEmpty()) {
            throw IllegalStateException("先启用域名")
        }
        // Explicit request target > global target (default Generic: status + CF rules).
        val target = normalizeExitIpTarget(request.target ?: exitIpTargetToInput(globalExitIpTarget(store)))
        val timeoutMs = clampExitIpTimeout(request.timeoutSeconds) * 1000
        val workers = clampExitIpWorkers(request.workers)
        val newJob = ExitIpAutoJob(
            state = "running",
            target = target,
            domains = grouped.map { (host, names) -> ExitIpAutoDomainResult(host = host, nodes = names) },
            total = grouped.size,
            startedAt = System.currentTimeMillis(),
        )
        synchronized(stateLock) { autoJob = newJob }
        autoCancelRequested = false
        autoScanJob = scope.launch { runAutoScan(newJob, active.second, active.first, timeoutMs, workers) }
    }

    private suspend fun runAutoScan(startJob: ExitIpAutoJob, profileDir: File, uuid: UUID, timeoutMs: Int, workers: Int) {
        val previousStore = pinsStore.loadStore()
        val newPins = LinkedHashMap(previousStore.pins)
        val newItems = LinkedHashMap(previousStore.items)
        try {
            for (domain in startJob.domains) {
                if (autoCancelRequested) break
                val existingMeta = newItems[domain.host]
                val existingIp = newPins[domain.host].orEmpty()
                if (existingMeta?.source == "manual" && existingIp.isNotEmpty()) {
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) {
                        it.copy(
                            state = "skipped",
                            source = "manual",
                            pinned = true,
                            bestIp = existingIp,
                            bestDelayMs = existingMeta.delayMs,
                            message = "manual pin kept (skipped)",
                        )
                    }
                    bumpAutoDone(startJob.startedAt)
                    Log.i("exit-ip: auto scan ${domain.host}: manual pin $existingIp kept; skipped")
                    continue
                }
                updateAutoDomainIfCurrent(startJob.startedAt, domain.host) { it.copy(state = "scanning") }
                updateAutoJobIfCurrent(startJob.startedAt) { it.copy(currentHost = domain.host) }
                val pool = try {
                    withContext(Dispatchers.IO) {
                        discoverExitIpPool(transport, domain.host, DiscoverExitIpPoolOptions(shouldStop = { autoCancelRequested }))
                    }
                } catch (e: Exception) {
                    if (autoCancelRequested) break
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) {
                        it.copy(state = "error", error = "DNS discovery failed: ${errorMessage(e)}")
                    }
                    bumpAutoDone(startJob.startedAt)
                    Log.w("exit-ip: auto scan ${domain.host}: DNS discovery failed: ${errorMessage(e)}", e)
                    continue
                }
                if (autoCancelRequested) break
                if (pool.isEmpty()) {
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) {
                        it.copy(state = "error", error = "No exit IP found for this domain (DNS queries returned nothing)")
                    }
                    bumpAutoDone(startJob.startedAt)
                    continue
                }
                updateAutoDomainIfCurrent(startJob.startedAt, domain.host) {
                    it.copy(
                        pool = pool,
                        total = pool.size,
                        done = 0,
                        results = pool.associateWith { pendingExitIpResult() },
                        state = "probing",
                    )
                }
                val nodeName = domain.nodes.firstOrNull().orEmpty()
                if (nodeName.isEmpty()) {
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) {
                        it.copy(state = "error", error = "No runtime node uses this domain")
                    }
                    bumpAutoDone(startJob.startedAt)
                    continue
                }
                val results = try {
                    probeHostIps(profileDir, uuid, nodeName, pool, startJob.target, timeoutMs, workers, { autoCancelRequested }) { ip, result ->
                        updateAutoDomainIfCurrent(startJob.startedAt, domain.host) { d ->
                            val map = d.results.toMutableMap()
                            map[ip] = result
                            d.copy(results = map, done = (d.done + 1).coerceAtMost(d.total))
                        }
                    }
                } catch (e: Exception) {
                    if (autoCancelRequested || e is ExitIpScanCancelled || e is CancellationException) break
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) {
                        it.copy(state = "error", error = errorMessage(e))
                    }
                    bumpAutoDone(startJob.startedAt)
                    Log.w("exit-ip: auto scan ${domain.host}: probing failed: ${errorMessage(e)}", e)
                    continue
                }
                if (autoCancelRequested) break
                val now = System.currentTimeMillis()
                val best = selectBestExitIp(results)
                if (best != null) {
                    val prevMeta = existingMeta ?: ExitIpPinMeta(source = "auto")
                    val changed = existingIp.isNotEmpty() && existingIp != best.ip
                    newPins[domain.host] = best.ip
                    newItems[domain.host] = prevMeta.copy(
                        source = "auto",
                        target = cloneExitIpTarget(startJob.target),
                        node = nodeName,
                        delayMs = best.delayMs,
                        timeoutSeconds = clampExitIpTimeout(timeoutMs / 1000),
                        pinnedAt = if (changed || prevMeta.pinnedAt == 0L) now else prevMeta.pinnedAt,
                        lastCheckAt = now,
                        lastCheckState = "ok",
                        lastCheckDetail = "${startJob.target.name}: ${best.ip} usable (${best.delayMs} ms)",
                        lastSwitchAt = if (changed) now else prevMeta.lastSwitchAt,
                        lastSwitchFrom = if (changed) existingIp else prevMeta.lastSwitchFrom,
                        lastSwitchReason = if (changed) {
                            "auto scan selected lowest-latency usable IP ${best.ip}"
                        } else {
                            prevMeta.lastSwitchReason
                        },
                        lastError = "",
                        status = "ok",
                        candidates = pool.take(EXIT_IP_MAX_CANDIDATES_STORED),
                    )
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) { d ->
                        d.copy(
                            state = "done",
                            done = d.total,
                            bestIp = best.ip,
                            bestDelayMs = best.delayMs,
                            pinned = true,
                            source = "auto",
                            message = "pinned ${best.ip} (${best.delayMs} ms)",
                            error = "",
                        )
                    }
                    Log.i("exit-ip: auto scan ${domain.host}: pinned ${best.ip} (${best.delayMs} ms) from ${pool.size} candidate(s)")
                } else {
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) { d ->
                        d.copy(
                            state = "done",
                            done = d.total,
                            pinned = false,
                            message = "no usable IP",
                            error = "No usable exit IP in pool (ok + egress verified)",
                        )
                    }
                    if (existingIp.isNotEmpty() && existingMeta?.source == "auto") {
                        newItems[domain.host] = existingMeta.copy(
                            lastCheckAt = now,
                            lastCheckState = "",
                            lastCheckDetail = "auto scan found no usable candidate in pool",
                            lastError = "No usable exit IP in pool (ok + egress verified)",
                            status = "no-usable",
                            candidates = pool.take(EXIT_IP_MAX_CANDIDATES_STORED),
                        )
                    }
                    Log.w(
                        "exit-ip: auto scan ${domain.host}: no usable exit IP in ${pool.size} candidate(s) (${summarizeExitIpResults(results)})",
                        null
                    )
                }
                bumpAutoDone(startJob.startedAt)
            }
            if (autoCancelRequested) {
                for (domain in startJob.domains) {
                    updateAutoDomainIfCurrent(startJob.startedAt, domain.host) { d ->
                        val cancelledState = when (d.state) {
                            "scanning", "probing" -> d.copy(state = "error", error = "Cancelled", message = "cancelled")
                            else -> d
                        }
                        if (cancelledState.source == "auto") {
                            cancelledState.copy(
                                pinned = false,
                                source = "",
                                bestIp = "",
                                bestDelayMs = null,
                                message = if (cancelledState.state == "done") "cancelled (pins not applied)" else cancelledState.message,
                            )
                        } else {
                            cancelledState
                        }
                    }
                }
                updateAutoJobIfCurrent(startJob.startedAt) {
                    it.copy(state = "done", cancelled = true, finishedAt = System.currentTimeMillis(), currentHost = "")
                }
                Log.i("exit-ip: auto scan cancelled (${startJob.done}/${startJob.total} domains processed; no pins applied)")
                return
            }
            val pinsChanged = previousStore.pins != newPins
            // Keep settings (mode / enabled hosts / target / interval) that may have changed while this scan ran.
            val latestStore = pinsStore.loadStore()
            val updatedStore = latestStore.copy(pins = newPins, items = newItems)
            pinsStore.saveStore(updatedStore)
            if (pinsChanged) {
                ExitIpLoadLock.mutex.withLock {
                    reloadStoreLocked(profileDir, uuid, updatedStore, previousStore)
                }
            }
            val pinnedCount = currentAutoJob().domains.count { it.pinned && it.source == "auto" }
            updateAutoJobIfCurrent(startJob.startedAt) {
                it.copy(
                    state = "done",
                    pinnedCount = pinnedCount,
                    finishedAt = System.currentTimeMillis(),
                    currentHost = "",
                )
            }
            val finished = currentAutoJob()
            Log.i("exit-ip: auto scan done: ${finished.done}/${finished.total} domains, $pinnedCount auto-pinned${if (pinsChanged) ", hosts hot-reloaded" else ""}")
        } catch (e: Throwable) {
            if (autoCancelRequested || e is ExitIpScanCancelled || e is CancellationException) {
                updateAutoJobIfCurrent(startJob.startedAt) {
                    it.copy(state = "done", cancelled = true, finishedAt = System.currentTimeMillis(), currentHost = "")
                }
                Log.i("exit-ip: auto scan cancelled")
            } else {
                val message = errorMessage(e)
                updateAutoJobIfCurrent(startJob.startedAt) {
                    it.copy(state = "error", error = message, finishedAt = System.currentTimeMillis(), currentHost = "")
                }
                Log.w("exit-ip: auto scan failed: $message", e)
            }
        } finally {
            autoScanJob = null
        }
    }

    suspend fun cancelAutoScan(): String = envelope(allowNetwork = true) {
        if (currentAutoJob().state == "running") {
            autoCancelRequested = true
            val running = autoScanJob
            if (running != null) {
                withTimeoutOrNull(3500) { running.join() }
            }
        }
    }

    // ---------------------------------------------------------------- auto settings + patrol

    /** Legacy switch API: enabled=true -> auto mode, false -> manual mode. */
    suspend fun setAuto(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpSetAutoRequest>(requestJson)
        val mode = when (request.enabled) {
            true -> EXIT_IP_MODE_AUTO
            false -> EXIT_IP_MODE_MANUAL
            null -> null
        }
        applyExitIpSettings(mode = mode, intervalMinutes = request.intervalMinutes, enabledHosts = null, target = null, targetProvided = false)
    }

    /** Mode (auto | manual | off) and/or patrol interval. */
    suspend fun setMode(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpSetModeRequest>(requestJson)
        applyExitIpSettings(
            mode = request.mode?.let { normalizeExitIpMode(it) },
            intervalMinutes = request.intervalMinutes,
            enabledHosts = null,
            target = null,
            targetProvided = false,
        )
    }

    /** Replaces the enabled host list (only these are auto-scanned / patrolled / shown at home). */
    suspend fun setEnabledHosts(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpSetEnabledHostsRequest>(requestJson)
        applyExitIpSettings(
            mode = null,
            intervalMinutes = null,
            enabledHosts = sanitizeExitIpEnabledHosts(request.hosts),
            target = null,
            targetProvided = false,
        )
    }

    /** Sets (or clears) the global probe target. */
    suspend fun setTarget(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpSetTargetRequest>(requestJson)
        val target = request.target?.let { normalizeExitIpTarget(it) }
        applyExitIpSettings(mode = null, intervalMinutes = null, enabledHosts = null, target = target, targetProvided = true)
    }

    /**
     * Single write path for settings: saves the store and, when the effective pins changed
     * (mode on/off, enabled hosts), hot-reloads the running profile so `hosts` follows at once.
     * The patrol scheduler is rescheduled whenever mode or interval changed.
     */
    private suspend fun applyExitIpSettings(
        mode: String?,
        intervalMinutes: Int?,
        enabledHosts: List<String>?,
        target: ExitIpProbeTarget?,
        targetProvided: Boolean,
    ) {
        ExitIpLoadLock.mutex.withLock {
            val before = pinsStore.loadStore()
            val newMode = mode?.let { normalizeExitIpMode(it) } ?: normalizeExitIpMode(before.mode)
            val newInterval = if (intervalMinutes == null) before.auto.intervalMinutes else clampExitIpIntervalMinutes(intervalMinutes)
            val newEnabled = enabledHosts?.let { sanitizeExitIpEnabledHosts(it) } ?: before.enabledHosts
            val newTarget = if (targetProvided) target else before.target
            val after = before.copy(
                mode = newMode,
                auto = before.auto.copy(enabled = newMode == EXIT_IP_MODE_AUTO, intervalMinutes = newInterval),
                enabledHosts = newEnabled,
                target = newTarget,
            )
            if (after == before) return@withLock
            pinsStore.saveStore(after)
            if (effectiveExitIpPins(before) != effectiveExitIpPins(after)) {
                val active = activeProfile()
                if (active != null) {
                    reloadStoreLocked(active.second, active.first, after, before)
                }
            }
            if (after.mode != before.mode || after.auto.intervalMinutes != before.auto.intervalMinutes) {
                // Never cancel the scheduler coroutine while a patrol round is in flight: the loop
                // re-reads mode / interval after the round and re-arms itself.
                if (!patrolRunning) rescheduleScheduler()
            }
            Log.i(
                "exit-ip: settings updated: mode=${after.mode} interval=${after.auto.intervalMinutes} " +
                    "enabled=${after.enabledHosts.size} target=${after.target?.name ?: "default"}"
            )
        }
    }

    suspend fun patrolNow(): String = envelope(allowNetwork = true) {
        val store = pinsStore.loadStore()
        if (normalizeExitIpMode(store.mode) != EXIT_IP_MODE_AUTO) throw IllegalStateException("自动未开启")
        if (patrolRunning) throw IllegalStateException("正在巡检")
        if (isScanBusy()) throw IllegalStateException("正在扫描")
        patrolRunning = true
        scope.launch { runPatrolSafely("manual") }
    }

    private suspend fun runPatrolSafely(trigger: String) {
        try {
            val summary = runPatrolRound()
            Log.i("exit-ip: patrol ($trigger) completed: $summary")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: patrol ($trigger) failed: ${errorMessage(e)}", e)
            try {
                val store = pinsStore.loadStore()
                pinsStore.saveStore(
                    store.copy(
                        auto = store.auto.copy(
                            lastRunAt = System.currentTimeMillis(),
                            lastResult = "error: ${errorMessage(e)}",
                        )
                    )
                )
            } catch (ignored: Exception) {
                // ignore
            }
        } finally {
            patrolRunning = false
        }
    }

    /**
     * One patrol round: re-probe every auto-pinned IP with its stored target/timeout; on failure
     * confirm once, then try cached candidates, then re-discover the pool; switch the pin (and
     * hot-reload with rollback) or keep it and mark `no-usable` until the next round.
     */
    private suspend fun runPatrolRound(): String {
        val store = pinsStore.loadStore()
        if (normalizeExitIpMode(store.mode) != EXIT_IP_MODE_AUTO) return "auto mode disabled"
        val previous = store
        // Only auto pins of enabled hosts are patrolled; disabled hosts are left untouched.
        val enabledHosts = store.enabledHosts.toSet()
        val autoHosts = store.pins.keys.filter { store.items[it]?.source == "auto" && it in enabledHosts }
        if (autoHosts.isEmpty()) {
            val now = System.currentTimeMillis()
            pinsStore.saveStore(store.copy(auto = store.auto.copy(lastRunAt = now, lastResult = "no auto pins")))
            return "no auto pins"
        }
        val active = activeProfile()
        val meta = active?.let { ExitIpCoreLoader.configMeta(it.second) }
        val nodes = collectExitIpNodes(meta?.proxies ?: emptyList())
        val newPins = LinkedHashMap(store.pins)
        val newItems = LinkedHashMap(store.items)
        var kept = 0
        var switched = 0
        var noUsable = 0
        var errors = 0
        val switchedHosts = ArrayList<String>()

        for (host in autoHosts) {
            val pinnedIp = newPins[host].orEmpty()
            if (pinnedIp.isEmpty()) continue
            var metaItem = newItems[host] ?: ExitIpPinMeta(source = "auto")
            val now = System.currentTimeMillis()
            if (active == null) {
                val msg = "No active profile"
                newItems[host] = metaItem.copy(
                    source = "auto", lastCheckAt = now, lastCheckState = "", lastCheckDetail = msg,
                    lastError = msg, status = "error",
                )
                errors++
                continue
            }
            val target = metaItem.target?.let { cloneExitIpTarget(it) } ?: cloneExitIpTarget(EXIT_IP_EHENTAI_TARGET)
            val timeoutSeconds = clampExitIpTimeout(metaItem.timeoutSeconds)
            val timeoutMs = timeoutSeconds * 1000
            val nodeName = pickNodeForHost(nodes, metaItem.node, host)
            if (nodeName.isEmpty()) {
                val msg = "No runtime node uses this domain"
                newItems[host] = metaItem.copy(
                    source = "auto", lastCheckAt = now, lastCheckState = "", lastCheckDetail = msg,
                    lastError = msg, status = "error",
                )
                errors++
                Log.w("exit-ip: patrol $host: $msg; keeping pin $pinnedIp", null)
                continue
            }
            try {
                Log.i("exit-ip: patrol $host: checking pinned $pinnedIp with target ${target.name}")
                val firstMap = probeHostIps(active.second, active.first, nodeName, listOf(pinnedIp), target, timeoutMs, 1, { false })
                val firstCheck = firstMap[pinnedIp] ?: pendingExitIpResult()
                var lastCheck = firstCheck
                var decision = decideExitIpPatrol(ExitIpPatrolDecisionInput(pinnedIp = pinnedIp, firstCheck = firstCheck))
                if (decision.action == ExitIpPatrolAction.Confirm) {
                    Log.i("exit-ip: patrol $host: pinned $pinnedIp is ${firstCheck.state.name.lowercase()}; confirming once")
                    val confirmMap = probeHostIps(active.second, active.first, nodeName, listOf(pinnedIp), target, timeoutMs, 1, { false })
                    val confirmCheck = confirmMap[pinnedIp] ?: pendingExitIpResult()
                    lastCheck = confirmCheck
                    decision = decideExitIpPatrol(
                        ExitIpPatrolDecisionInput(pinnedIp = pinnedIp, firstCheck = firstCheck, confirmCheck = confirmCheck)
                    )
                    Log.i("exit-ip: patrol $host: confirmation probe for $pinnedIp: ${describeExitIpProbeResult(confirmCheck)}")
                    if (decision.action == ExitIpPatrolAction.Rescan) {
                        val cached = metaItem.candidates.filter { it != pinnedIp }
                        var cachedResults: Map<String, ExitIpProbeResult> = emptyMap()
                        if (cached.isNotEmpty()) {
                            Log.i("exit-ip: patrol $host: probing ${cached.size} cached candidate(s)")
                            cachedResults = probeHostIps(
                                active.second, active.first, nodeName, cached, target, timeoutMs,
                                clampExitIpWorkers(null), { false }
                            )
                        }
                        decision = decideExitIpPatrol(
                            ExitIpPatrolDecisionInput(
                                pinnedIp = pinnedIp,
                                firstCheck = firstCheck,
                                confirmCheck = confirmCheck,
                                cachedResults = cachedResults,
                            )
                        )
                        if (decision.action == ExitIpPatrolAction.Rescan) {
                            Log.i("exit-ip: patrol $host: no usable cached candidate; re-discovering exit IP pool")
                            var freshPool: List<String> = emptyList()
                            try {
                                freshPool = withContext(Dispatchers.IO) { discoverExitIpPool(transport, host) }
                            } catch (e: Exception) {
                                Log.w("exit-ip: patrol $host: DNS re-discovery failed: ${errorMessage(e)}", e)
                            }
                            val freshIps = freshPool.filter { it != pinnedIp }
                            var refreshedResults: Map<String, ExitIpProbeResult> = emptyMap()
                            if (freshIps.isNotEmpty()) {
                                Log.i("exit-ip: patrol $host: probing ${freshIps.size} re-discovered candidate(s)")
                                refreshedResults = probeHostIps(
                                    active.second, active.first, nodeName, freshIps, target, timeoutMs,
                                    clampExitIpWorkers(null), { false }
                                )
                            }
                            decision = decideExitIpPatrol(
                                ExitIpPatrolDecisionInput(
                                    pinnedIp = pinnedIp,
                                    firstCheck = firstCheck,
                                    confirmCheck = confirmCheck,
                                    cachedResults = cachedResults,
                                    refreshedResults = refreshedResults,
                                )
                            )
                            if (freshPool.isNotEmpty()) {
                                metaItem = metaItem.copy(
                                    candidates = (freshPool + metaItem.candidates)
                                        .distinct()
                                        .take(EXIT_IP_MAX_CANDIDATES_STORED)
                                )
                            }
                        }
                    }
                }
                val checkTime = System.currentTimeMillis()
                when (decision.action) {
                    ExitIpPatrolAction.Keep -> {
                        newItems[host] = metaItem.copy(
                            source = "auto",
                            target = cloneExitIpTarget(target),
                            node = nodeName,
                            timeoutSeconds = timeoutSeconds,
                            delayMs = lastCheck.delayMs ?: metaItem.delayMs,
                            lastCheckAt = checkTime,
                            lastCheckState = lastCheck.state.name.lowercase(),
                            lastCheckDetail = describeExitIpProbeResult(lastCheck),
                            lastError = "",
                            status = "ok",
                        )
                        kept++
                        Log.i("exit-ip: patrol $host: pinned $pinnedIp still usable (${lastCheck.delayMs ?: "?"} ms)")
                    }
                    ExitIpPatrolAction.Switch -> {
                        val newIp = decision.ip
                        val candidates = LinkedHashSet<String>(metaItem.candidates)
                        candidates.add(newIp)
                        candidates.add(pinnedIp)
                        newPins[host] = newIp
                        newItems[host] = metaItem.copy(
                            source = "auto",
                            target = cloneExitIpTarget(target),
                            node = nodeName,
                            timeoutSeconds = timeoutSeconds,
                            delayMs = decision.delayMs,
                            pinnedAt = checkTime,
                            lastCheckAt = checkTime,
                            lastCheckState = lastCheck.state.name.lowercase(),
                            lastCheckDetail = "${describeExitIpProbeResult(lastCheck)} → switched to $newIp (verified ok)",
                            lastSwitchAt = checkTime,
                            lastSwitchFrom = pinnedIp,
                            lastSwitchReason = decision.reason,
                            lastError = "",
                            status = "ok",
                            candidates = candidates.take(EXIT_IP_MAX_CANDIDATES_STORED),
                        )
                        switched++
                        switchedHosts.add(host)
                        Log.w("exit-ip: patrol $host: switched $pinnedIp -> $newIp (${decision.reason})", null)
                    }
                    else -> {
                        noUsable++
                        newItems[host] = metaItem.copy(
                            source = "auto",
                            target = cloneExitIpTarget(target),
                            node = nodeName,
                            timeoutSeconds = timeoutSeconds,
                            lastCheckAt = checkTime,
                            lastCheckState = lastCheck.state.name.lowercase(),
                            lastCheckDetail = describeExitIpProbeResult(lastCheck),
                            lastError = decision.reason.ifEmpty { "No usable exit IP" },
                            status = "no-usable",
                        )
                        Log.w(
                            "exit-ip: patrol $host: no usable replacement for $pinnedIp; keeping pin and retrying next round (${decision.reason})",
                            null
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors++
                val msg = errorMessage(e)
                newItems[host] = metaItem.copy(
                    source = "auto",
                    lastCheckAt = System.currentTimeMillis(),
                    lastError = msg,
                    status = "error",
                )
                Log.w("exit-ip: patrol $host: check failed: $msg", e)
            }
        }

        val finishedAt = System.currentTimeMillis()
        val summary = "checked ${autoHosts.size} auto pin(s): keep $kept, switched $switched, no usable $noUsable, errors $errors"
        // Re-read the store: settings (mode / enabled hosts / interval / target) may have changed while this round ran.
        val latestStore = pinsStore.loadStore()
        val updatedStore = latestStore.copy(
            pins = newPins,
            items = newItems,
            auto = latestStore.auto.copy(lastRunAt = finishedAt, lastResult = summary),
        )
        pinsStore.saveStore(updatedStore)
        if (switched > 0 && active != null) {
            try {
                ExitIpLoadLock.mutex.withLock {
                    reloadStoreLocked(active.second, active.first, updatedStore, previous)
                }
                Log.i("exit-ip: patrol: hot-reloaded core after switching ${switchedHosts.joinToString(", ")}")
            } catch (e: Exception) {
                val text = "$summary; reload failed: ${errorMessage(e)}"
                // Roll back pins/items only and keep the latest settings (mode / enabled / target / interval).
                val latest = pinsStore.loadStore()
                val rolled = latest.copy(
                    pins = previous.pins,
                    items = previous.items,
                    auto = latest.auto.copy(lastRunAt = finishedAt, lastResult = text),
                )
                try {
                    pinsStore.saveStore(rolled)
                } catch (ignored: Exception) {
                    // ignore
                }
                Log.w("exit-ip: patrol: hot reload failed after switches; pins rolled back: ${errorMessage(e)}", e)
                return text
            }
        }
        Log.i("exit-ip: patrol finished: $summary")
        return summary
    }

    // ---------------------------------------------------------------- scheduler

    /** Starts the patrol scheduler loop (idempotent). Called from ExitIpRuntime / services. */
    fun ensureScheduler() {
        synchronized(schedulerLock) {
            if (schedulerJob?.isActive == true) return
            schedulerJob = scope.launch { schedulerLoop() }
        }
    }

    private fun rescheduleScheduler() {
        synchronized(schedulerLock) {
            schedulerJob?.cancel()
            schedulerJob = null
        }
        nextPatrolAt = 0L
        lastSkipReason = null
        ensureScheduler()
    }

    /**
     * Patrol scheduler. Auto mode settings live in exit-ip-pins.json (persisted) so they survive
     * process restarts; this loop only exists while the :background process is alive (it is
     * restarted by ExitIpRuntime as soon as the UI binds or the clash service starts). Rounds are
     * skipped while the VPN/proxy service is not running (no loaded core to probe with).
     */
    private suspend fun schedulerLoop() {
        while (currentCoroutineContext().isActive) {
            try {
                val store0 = pinsStore.loadStore()
                val auto = store0.auto
                if (normalizeExitIpMode(store0.mode) != EXIT_IP_MODE_AUTO || !auto.enabled) {
                    nextPatrolAt = 0L
                    lastSkipReason = null
                    delay(SCHEDULER_IDLE_POLL_MS)
                    continue
                }
                val intervalMs = clampExitIpIntervalMinutes(auto.intervalMinutes) * 60_000L
                val now = System.currentTimeMillis()
                if (nextPatrolAt <= now) nextPatrolAt = now + intervalMs
                val waitMs = nextPatrolAt - now
                if (waitMs > 0) delay(waitMs)
                val latestStore = pinsStore.loadStore()
                val latest = latestStore.auto
                if (normalizeExitIpMode(latestStore.mode) != EXIT_IP_MODE_AUTO || !latest.enabled) {
                    nextPatrolAt = 0L
                    lastSkipReason = null
                    continue
                }
                if (clampExitIpIntervalMinutes(latest.intervalMinutes) * 60_000L != intervalMs) {
                    nextPatrolAt = 0L
                    lastSkipReason = null
                    continue
                }
                if (patrolRunning || isScanBusy()) {
                    // Logged once per state change so a long scan does not spam every 15 s.
                    val reason = if (patrolRunning) "patrol already running" else "scan in progress"
                    if (reason != lastSkipReason) {
                        Log.i("exit-ip: timer patrol skipped: $reason")
                        lastSkipReason = reason
                    }
                    nextPatrolAt = System.currentTimeMillis() + 15_000L
                    continue
                }
                if (!StatusProvider.serviceRunning) {
                    // VPN / proxy service (and therefore the loaded core) is not running: skip.
                    if (lastSkipReason != "service not running") {
                        Log.i("exit-ip: timer patrol skipped: service not running")
                        lastSkipReason = "service not running"
                    }
                    nextPatrolAt = System.currentTimeMillis() + intervalMs
                    continue
                }
                lastSkipReason = null
                Log.i("exit-ip: timer patrol starting (interval=${auto.intervalMinutes} min)")
                patrolRunning = true
                try {
                    runPatrolSafely("timer")
                } finally {
                    // Re-read the interval: it may have been changed while the round was running.
                    nextPatrolAt = System.currentTimeMillis() +
                        clampExitIpIntervalMinutes(pinsStore.loadStore().auto.intervalMinutes) * 60_000L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("exit-ip: scheduler loop error: ${errorMessage(e)}", e)
                delay(15_000)
            }
        }
    }

    // ---------------------------------------------------------------- presets + inspect

    suspend fun savePreset(requestJson: String): String = envelope(allowNetwork = true) {
        val input = exitIpJson.decodeFromString<ExitIpPresetInput>(requestJson)
        val current = presetsStore.load()
        val (presets, preset) = upsertExitIpPresetList(current, input)
        if (presets.size > EXIT_IP_MAX_PRESETS) {
            throw IllegalStateException("预设数量已达上限（$EXIT_IP_MAX_PRESETS）")
        }
        presetsStore.save(presets)
        Log.i("exit-ip: saved custom preset \"${preset.name}\" (${preset.id})")
    }

    suspend fun deletePreset(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpPresetDeleteRequest>(requestJson)
        val id = request.id.trim()
        if (id.isEmpty()) return@envelope
        val current = presetsStore.load()
        val next = deleteExitIpPresetFromList(current, id)
        if (next.size != current.size) {
            presetsStore.save(next)
            Log.i("exit-ip: deleted custom preset $id")
        }
    }

    suspend fun inspect(requestJson: String): String {
        return try {
            val request = exitIpJson.decodeFromString<ExitIpInspectRequest>(requestJson)
            val url = request.url.trim()
            if (!isValidHttpUrl(url)) throw IllegalArgumentException("URL 无效")
            val timeoutMs = clampExitIpTimeout(request.timeoutSeconds) * 1000
            val result = doInspect(url, timeoutMs)
            encodeResult(ok = true, error = "", allowNetwork = true, inspect = result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: inspect failed: ${errorMessage(e)}", e)
            try {
                encodeResult(ok = false, error = errorMessage(e), allowNetwork = false, inspect = null)
            } catch (e2: Exception) {
                exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = false, error = errorMessage(e)))
            }
        }
    }

    /**
     * Fetches [url] once: through the kernel's temporary HTTP listener (current selected node)
     * when the core is loaded, otherwise a direct connection.
     */
    private suspend fun doInspect(url: String, timeoutMs: Int): ExitIpTargetInspectResult {
        var port = 0
        var host = "127.0.0.1"
        if (ExitIpLoadLock.mutex.tryLock()) {
            try {
                var states = groupStates()
                if (states.isEmpty()) {
                    val active = activeProfile()
                    if (active != null) {
                        try {
                            val meta = ExitIpCoreLoader.configMeta(active.second)
                            ExitIpCoreLoader.loadProfileWithPinsLocked(active.second, pinsStore.loadEffective(), meta)
                            restoreSelectors(emptyMap(), active.first)
                        } catch (e: Exception) {
                            Log.w("exit-ip: inspect cold load failed: ${e.message}", e)
                        }
                        states = groupStates()
                    }
                }
                if (states.isNotEmpty()) {
                    val listen = withContext(Dispatchers.IO) { Clash.startHttpEphemeral("127.0.0.1:0") }
                    if (listen != null) {
                        port = parsePort(listen) ?: 0
                        host = parseHost(listen)
                    }
                }
            } finally {
                ExitIpLoadLock.mutex.unlock()
            }
        }
        return try {
            withContext(Dispatchers.IO) { ExitIpProber.inspectUrl(port, url, timeoutMs, host) }
        } finally {
            if (port > 0) {
                try {
                    Clash.stopHttpEphemeral()
                } catch (ignored: Exception) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- pins (manual)

    suspend fun pin(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpPinRequest>(requestJson)
        if (isScanBusy() || patrolRunning) {
            throw IllegalStateException("正在扫描或巡检")
        }
        val host = normalizeHost(request.host)
        val ip = normalizeIpv4(request.ip)
        val before = pinsStore.loadStore()
        if (normalizeExitIpMode(before.mode) == EXIT_IP_MODE_OFF) {
            throw IllegalStateException("出口 IP 已关闭")
        }
        val existing = before.items[host]
        val target = request.target?.let { normalizeExitIpTarget(it) }
        val delayMs = request.delayMs?.takeIf { it >= 0 }?.coerceAtMost(3_600_000L) ?: existing?.delayMs
        val pinsChanged = before.pins[host] != ip
        val enabledChanged = host !in before.enabledHosts
        val alreadyManual = (existing?.source ?: "manual") == "manual"
        val targetChanged = request.target != null && target != existing?.target
        val delayChanged = request.delayMs != null && existing?.delayMs != delayMs
        if (!pinsChanged && !enabledChanged && alreadyManual && !targetChanged && !delayChanged) return@envelope
        val active = activeProfile() ?: throw IllegalStateException("没有可用配置")
        val previousIp = before.pins[host].orEmpty()
        val now = System.currentTimeMillis()
        val updatedMeta = ExitIpPinMeta(
            source = "manual",
            target = target ?: existing?.target,
            node = existing?.node.orEmpty(),
            delayMs = delayMs,
            timeoutSeconds = existing?.timeoutSeconds,
            pinnedAt = if (!pinsChanged && (existing?.pinnedAt ?: 0) > 0) existing!!.pinnedAt else now,
            lastCheckAt = if (pinsChanged) 0 else existing?.lastCheckAt ?: 0,
            lastCheckState = if (pinsChanged) "" else existing?.lastCheckState.orEmpty(),
            lastCheckDetail = if (pinsChanged) "manual pin" else existing?.lastCheckDetail.orEmpty(),
            lastSwitchAt = if (pinsChanged && previousIp.isNotEmpty()) now else existing?.lastSwitchAt ?: 0,
            lastSwitchFrom = if (pinsChanged && previousIp.isNotEmpty()) previousIp else existing?.lastSwitchFrom.orEmpty(),
            lastSwitchReason = if (pinsChanged && previousIp.isNotEmpty()) "manual pin" else existing?.lastSwitchReason.orEmpty(),
            lastError = "",
            status = "ok",
            candidates = existing?.candidates ?: emptyList(),
        )
        val after = before.copy(
            pins = before.pins + (host to ip),
            items = before.items + (host to updatedMeta),
            // Pinning a host explicitly enables it, so the pin is applied to the runtime hosts.
            enabledHosts = if (enabledChanged) before.enabledHosts + host else before.enabledHosts,
        )
        pinsStore.saveStore(after)
        if (pinsChanged || enabledChanged) {
            ExitIpLoadLock.mutex.withLock {
                reloadStoreLocked(active.second, active.first, after, before)
            }
        }
        Log.i("exit-ip: pinned $host -> $ip (manual)")
    }

    suspend fun unpin(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpUnpinRequest>(requestJson)
        if (isScanBusy() || patrolRunning) {
            throw IllegalStateException("正在扫描或巡检")
        }
        val before = pinsStore.loadStore()
        val afterPins: Map<String, String>
        val afterItems: Map<String, ExitIpPinMeta>
        if (request.all) {
            afterPins = emptyMap()
            afterItems = emptyMap()
        } else {
            val host = normalizeHost(request.host ?: throw IllegalArgumentException("缺少 host"))
            if (!before.pins.containsKey(host)) return@envelope
            afterPins = before.pins - host
            afterItems = before.items - host
        }
        if (afterPins == before.pins) return@envelope
        val after = before.copy(pins = afterPins, items = afterItems)
        val active = activeProfile()
        if (active == null) {
            pinsStore.saveStore(after)
            // No active profile means no service should be running; still clear any stale
            // in-memory kernel config so its hosts do not keep a removed pin.
            try {
                Clash.reset()
            } catch (e: Exception) {
                Log.w("exit-ip: reset after unpin without active profile failed: ${e.message}", e)
            }
            return@envelope
        }
        pinsStore.saveStore(after)
        ExitIpLoadLock.mutex.withLock {
            reloadStoreLocked(active.second, active.first, after, before)
        }
        Log.i("exit-ip: ${if (request.all) "cleared all exit IP pins" else "removed exit IP pin for ${request.host}"}")
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun envelope(allowNetwork: Boolean, block: suspend () -> Unit): String {
        return try {
            block()
            encodeResult(ok = true, error = "", allowNetwork = allowNetwork, inspect = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: ${e.message}", e)
            try {
                encodeResult(ok = false, error = errorMessage(e), allowNetwork = false, inspect = null)
            } catch (e2: Exception) {
                exitIpJson.encodeToString(
                    ExitIpResult.serializer(),
                    ExitIpResult(ok = false, error = errorMessage(e))
                )
            }
        }
    }

    private suspend fun encodeResult(
        ok: Boolean,
        error: String,
        allowNetwork: Boolean,
        inspect: ExitIpTargetInspectResult?,
    ): String {
        val snapshot = try {
            buildSnapshot(allowNetwork)
        } catch (e: Exception) {
            ExitIpSnapshot(job = currentJob(), autoJob = currentAutoJob())
        }
        return exitIpJson.encodeToString(
            ExitIpResult.serializer(),
            ExitIpResult(ok = ok, error = error, snapshot = snapshot, inspect = inspect)
        )
    }

    private fun errorMessage(error: Throwable): String {
        return (error.message ?: error.javaClass.simpleName ?: "Unknown").take(300)
    }

    companion object {
        private const val EGRESS_CACHE_TTL_MS = 10_000L
        private const val SCHEDULER_IDLE_POLL_MS = 60_000L
    }
}
