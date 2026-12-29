package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.exitip.ExitIpManager
import com.github.kr328.clash.service.exitip.ExitIpRuntime
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.ILogObserver
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendOverrideChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    private var logReceiver: ReceiveChannel<LogMessage>? = null
    // Process-wide (ExitIpRuntime): the exit IP scheduler must outlive a single UI binding.
    private val exitIp: ExitIpManager by lazy { ExitIpRuntime.manager(context) }

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    override fun patchSelector(group: String, name: String): Boolean {
        return Clash.patchSelector(group, name).also {
            val current = store.activeProfile ?: return@also

            if (it) {
                SelectionDao().setSelected(Selection(current, group, name))
            } else {
                SelectionDao().removeSelected(current, group)
            }
        }
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        Clash.patchOverride(slot, configuration)

        context.sendOverrideChanged()
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        Clash.clearOverride(slot)
    }

    override suspend fun healthCheck(group: String) {
        return Clash.healthCheck(group).await()
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override suspend fun exitIpSnapshot(): String {
        return exitIp.snapshot()
    }

    override suspend fun exitIpScan(request: String): String {
        return exitIp.scan(request)
    }

    override suspend fun exitIpCancelScan(): String {
        return exitIp.cancelScan()
    }

    override suspend fun exitIpPin(request: String): String {
        return exitIp.pin(request)
    }

    override suspend fun exitIpUnpin(request: String): String {
        return exitIp.unpin(request)
    }

    override suspend fun exitIpScanAll(request: String): String {
        return exitIp.scanAll(request)
    }

    override suspend fun exitIpCancelAutoScan(): String {
        return exitIp.cancelAutoScan()
    }

    override suspend fun exitIpSetAuto(request: String): String {
        return exitIp.setAuto(request)
    }

    override suspend fun exitIpPatrolNow(): String {
        return exitIp.patrolNow()
    }

    override suspend fun exitIpSavePreset(request: String): String {
        return exitIp.savePreset(request)
    }

    override suspend fun exitIpDeletePreset(request: String): String {
        return exitIp.deletePreset(request)
    }

    override suspend fun exitIpInspectTarget(request: String): String {
        return exitIp.inspect(request)
    }

    override suspend fun exitIpHome(): String {
        return exitIp.home()
    }

    override suspend fun exitIpSetMode(request: String): String {
        return exitIp.setMode(request)
    }

    override suspend fun exitIpSetEnabledHosts(request: String): String {
        return exitIp.setEnabledHosts(request)
    }

    override suspend fun exitIpSetTarget(request: String): String {
        return exitIp.setTarget(request)
    }

    override suspend fun exitIpNodePicker(): String {
        return exitIp.nodePicker()
    }

    override suspend fun exitIpCandidates(request: String): String {
        return exitIp.candidates(request)
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            logReceiver?.apply {
                cancel()

                Clash.forceGc()
            }

            if (observer != null) {
                logReceiver = Clash.subscribeLogcat().also { c ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(c.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                c.cancel()

                                Clash.forceGc()
                            }
                        }
                    }
                }
            }
        }
    }
}