package com.github.kr328.clash.service.exitip

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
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
import kotlinx.coroutines.delay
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

private class ExitIpScanCancelled : Exception("Scan cancelled")

/**
 * Exit IP picker service running in the :background process (same process as libclash).
 *
 * All methods are exposed to the UI through IClashManager as JSON envelopes (ExitIpResult).
 * The kernel side is the in-process mihomo tunnel: probing temporarily reloads the running
 * config with cloned proxies + local mixed listeners, then always restores the pinned config
 * (also on cancel / timeout / error).
 */
class ExitIpManager(private val context: Context, private val scope: CoroutineScope) {
    private val pinsStore = ExitIpPinsStore(ExitIpCoreLoader.pinsFile(File(context.filesDir, "clash")))
    private val transport = ExitIpAndroidTransport(context)
    private val stateLock = Any()

    @Volatile
    private var job: ExitIpJob = ExitIpJob()

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var scanJob: Job? = null

    @Volatile
    private var egressCache: EgressCache = EgressCache("", 0L)

    private data class EgressCache(val ip: String, val at: Long)

    private fun currentJob(): ExitIpJob = synchronized(stateLock) { job }

    private fun updateJobIfCurrent(startedAt: Long, block: (ExitIpJob) -> ExitIpJob) {
        synchronized(stateLock) {
            val current = job
            if (current.state == "running" && current.startedAt == startedAt) {
                job = block(current)
            }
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
        val pins = pinsStore.load()
        val pinViews = buildPinViews(pins, nodes, groups, allowNetwork && active != null)
        return ExitIpSnapshot(
            job = currentJob(),
            pins = pinViews,
            nodes = nodes,
            groups = groups,
            defaultNode = defaultNode,
            kernelLoaded = kernelLoaded,
        )
    }

    private suspend fun buildPinViews(
        pins: Map<String, String>,
        nodes: List<ExitIpNodeView>,
        groups: List<ExitIpGroupView>,
        allowNetwork: Boolean
    ): List<ExitIpPinView> {
        if (pins.isEmpty()) return emptyList()
        val used = findPinUsers(pins.keys, nodes, groups)
        val anyUsed = pins.keys.any { (used[it]?.isNotEmpty() ?: false) }
        var egressIp = ""
        if (allowNetwork && anyUsed) {
            egressIp = currentEgressIp()
        }
        return pins.entries.map { (host, ip) ->
            val users = used[host] ?: emptyList()
            ExitIpPinView(
                host = host,
                ip = ip,
                active = evaluatePinActive(users, egressIp, ip),
                egressIp = if (users.isNotEmpty()) egressIp else "",
                usedBy = users,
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
                        ExitIpCoreLoader.loadProfileWithPinsLocked(active.second, pinsStore.load(), meta)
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

    private suspend fun reloadForPinsLocked(
        profileDir: File,
        uuid: UUID?,
        newPins: Map<String, String>,
        rollbackPins: Map<String, String>
    ) {
        val before = selectorSnapshot()
        try {
            val meta = ExitIpCoreLoader.configMeta(profileDir)
            ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, newPins, meta)
        } catch (e: Exception) {
            val originalError = errorMessage(e)
            try {
                pinsStore.save(rollbackPins)
                val meta = ExitIpCoreLoader.configMeta(profileDir)
                ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, rollbackPins, meta)
                restoreSelectors(before, uuid)
                egressCache = EgressCache("", 0L)
            } catch (rollbackError: Exception) {
                Log.w("exit-ip: rollback reload failed: ${rollbackError.message}", rollbackError)
            }
            throw IllegalStateException("重载内核失败：$originalError")
        }
        restoreSelectors(before, uuid)
        egressCache = EgressCache("", 0L)
    }

    // ---------------------------------------------------------------- scan

    suspend fun scan(requestJson: String): String = envelope(allowNetwork = false) {
        val request = exitIpJson.decodeFromString<ExitIpScanRequest>(requestJson)
        if (currentJob().state == "running") {
            throw IllegalStateException("已有扫描任务在进行中，请等待完成或先取消")
        }
        val nodeName = request.node.trim()
        if (nodeName.isEmpty()) throw IllegalArgumentException("未选择节点")
        val active = activeProfile() ?: throw IllegalStateException("没有可用的订阅配置")
        val meta = ExitIpCoreLoader.configMeta(active.second) ?: throw IllegalStateException("读取配置失败")
        val node = collectExitIpNodes(meta.proxies).firstOrNull { it.name == nodeName }
            ?: throw IllegalArgumentException("配置里找不到节点：$nodeName")
        if (node.host.isEmpty()) {
            throw IllegalArgumentException("节点「$nodeName」的 server 不是域名（${node.server.ifEmpty { "未知" }}），没有出口 IP 池")
        }
        val target = normalizeExitIpTarget(request.target)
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
            if (pool.isEmpty()) throw IllegalStateException("没有发现该节点域名的出口 IP（DNS 查询无结果）")
            updateJobIfCurrent(startJob.startedAt) {
                it.copy(
                    pool = pool,
                    total = pool.size,
                    results = pool.associateWith { pendingExitIpResult() },
                )
            }
            val ports = withContext(Dispatchers.IO) { freeTcpPorts(pool.size) }
            if (cancelRequested) throw ExitIpScanCancelled()

            ExitIpLoadLock.mutex.withLock {
                if (cancelRequested) throw ExitIpScanCancelled()
                val before = selectorSnapshot()
                val meta = ExitIpCoreLoader.configMeta(profileDir)
                val existingNames = (meta?.proxies ?: emptyList()).map { it.name }.toSet()
                val plan = buildExitIpProbePlan(existingNames, startJob.node, pool, ports)
                ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, pinsStore.load(), meta, plan)
                try {
                    restoreSelectors(before, uuid)
                    waitPortsReady(ports, 10_000)
                    if (cancelRequested) throw ExitIpScanCancelled()
                    runProbes(ports.zip(pool), startJob, timeoutMs, workers)
                    if (cancelRequested) throw ExitIpScanCancelled()
                } finally {
                    withContext(NonCancellable) {
                        restoreAfterScanLocked(profileDir, uuid, before)
                    }
                }
            }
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

    private suspend fun restoreAfterScanLocked(profileDir: File, uuid: UUID?, before: Map<String, String>) {
        try {
            val meta = ExitIpCoreLoader.configMeta(profileDir)
            ExitIpCoreLoader.loadProfileWithPinsLocked(profileDir, pinsStore.load(), meta)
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

    private suspend fun waitPortsReady(ports: List<Int>, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cancelRequested) throw ExitIpScanCancelled()
            val ready = withContext(Dispatchers.IO) { ports.all { isPortOpen(it) } }
            if (ready) return
            delay(100)
        }
        throw IllegalStateException("临时探测端口未就绪（可能有本地端口被占用）")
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
        startJob: ExitIpJob,
        timeoutMs: Int,
        workers: Int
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
                    if (cancelRequested) break
                    val port = portByIp[ip] ?: continue
                    val result = try {
                        ExitIpProber.probeCandidate(port, ip, startJob.target, timeoutMs)
                    } catch (e: Exception) {
                        val (state, error) = classifyExitIpError(e.javaClass.simpleName ?: "Error", e.message ?: "")
                        ExitIpProbeResult(state = state, error = error)
                    }
                    updateJobIfCurrent(startJob.startedAt) { current ->
                        val results = current.results.toMutableMap()
                        results[ip] = result
                        current.copy(
                            results = results,
                            done = (current.done + 1).coerceAtMost(current.total),
                        )
                    }
                    if (cancelRequested) break
                }
            }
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

    // ---------------------------------------------------------------- pins

    suspend fun pin(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpPinRequest>(requestJson)
        if (currentJob().state == "running") {
            throw IllegalStateException("扫描进行中，请等待扫描结束后再固定")
        }
        val host = normalizeHost(request.host)
        val ip = normalizeIpv4(request.ip)
        val before = pinsStore.load()
        if (before[host] == ip) return@envelope
        val active = activeProfile() ?: throw IllegalStateException("没有可用的订阅配置")
        val after = LinkedHashMap(before).apply { put(host, ip) }
        pinsStore.save(after)
        ExitIpLoadLock.mutex.withLock {
            reloadForPinsLocked(active.second, active.first, after, before)
        }
    }

    suspend fun unpin(requestJson: String): String = envelope(allowNetwork = true) {
        val request = exitIpJson.decodeFromString<ExitIpUnpinRequest>(requestJson)
        if (currentJob().state == "running") {
            throw IllegalStateException("扫描进行中，请等待扫描结束")
        }
        val before = pinsStore.load()
        val after: Map<String, String> = if (request.all) {
            emptyMap()
        } else {
            val host = normalizeHost(request.host ?: throw IllegalArgumentException("缺少 host"))
            if (!before.containsKey(host)) return@envelope
            before - host
        }
        if (after == before) return@envelope
        val active = activeProfile()
        if (active == null) {
            pinsStore.save(after)
            // No active profile means no service should be running; still clear any stale
            // in-memory kernel config so its hosts do not keep a removed pin.
            try {
                Clash.reset()
            } catch (e: Exception) {
                Log.w("exit-ip: reset after unpin without active profile failed: ${e.message}", e)
            }
            return@envelope
        }
        pinsStore.save(after)
        ExitIpLoadLock.mutex.withLock {
            reloadForPinsLocked(active.second, active.first, after, before)
        }
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun envelope(allowNetwork: Boolean, block: suspend () -> Unit): String {
        return try {
            block()
            encodeResult(ok = true, error = "", allowNetwork = allowNetwork)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("exit-ip: ${e.message}", e)
            try {
                encodeResult(ok = false, error = errorMessage(e), allowNetwork = false)
            } catch (e2: Exception) {
                exitIpJson.encodeToString(
                    ExitIpResult.serializer(),
                    ExitIpResult(ok = false, error = errorMessage(e))
                )
            }
        }
    }

    private suspend fun encodeResult(ok: Boolean, error: String, allowNetwork: Boolean): String {
        val snapshot = try {
            buildSnapshot(allowNetwork)
        } catch (e: Exception) {
            ExitIpSnapshot(job = currentJob())
        }
        return exitIpJson.encodeToString(ExitIpResult.serializer(), ExitIpResult(ok = ok, error = error, snapshot = snapshot))
    }

    private fun errorMessage(error: Throwable): String {
        return (error.message ?: error.javaClass.simpleName ?: "Unknown").take(300)
    }

    companion object {
        private const val EGRESS_CACHE_TTL_MS = 10_000L
    }
}
