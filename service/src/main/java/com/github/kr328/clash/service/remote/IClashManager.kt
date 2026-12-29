package com.github.kr328.clash.service.remote

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
interface IClashManager {
    fun queryTunnelState(): TunnelState
    fun queryTrafficTotal(): Long
    fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup
    fun queryConfiguration(): UiConfiguration
    fun queryProviders(): ProviderList

    fun patchSelector(group: String, name: String): Boolean

    suspend fun healthCheck(group: String)
    suspend fun updateProvider(type: Provider.Type, name: String)

    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)
    fun clearOverride(slot: Clash.OverrideSlot)

    fun setLogObserver(observer: ILogObserver?)

    // Exit IP picker (MihomoExit fork). Requests/results are JSON (see service.exitip.ExitIpModels).
    suspend fun exitIpSnapshot(): String
    suspend fun exitIpScan(request: String): String
    suspend fun exitIpCancelScan(): String
    suspend fun exitIpPin(request: String): String
    suspend fun exitIpUnpin(request: String): String
    suspend fun exitIpScanAll(request: String): String
    suspend fun exitIpCancelAutoScan(): String
    suspend fun exitIpSetAuto(request: String): String
    suspend fun exitIpPatrolNow(): String
    suspend fun exitIpSavePreset(request: String): String
    suspend fun exitIpDeletePreset(request: String): String
    suspend fun exitIpInspectTarget(request: String): String

    // Home screen card + v3 settings (mode / enabled hosts / global target).
    suspend fun exitIpHome(): String
    suspend fun exitIpSetMode(request: String): String
    suspend fun exitIpSetEnabledHosts(request: String): String
    suspend fun exitIpSetTarget(request: String): String

    // Home quick area: node picker dialog + "switch exit IP" sheet candidates.
    suspend fun exitIpNodePicker(): String
    suspend fun exitIpCandidates(request: String): String
}