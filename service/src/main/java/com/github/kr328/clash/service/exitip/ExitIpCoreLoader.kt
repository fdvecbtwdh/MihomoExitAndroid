package com.github.kr328.clash.service.exitip

import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * One lock shared by every core reload in the :background process: ConfigurationModule's
 * profile/override reloads and the exit IP picker's temporary probe reload / pin reloads.
 */
object ExitIpLoadLock {
    val mutex = Mutex()
}

object ExitIpCoreLoader {
    fun pinsFile(dir: File): File = File(dir, "exit-ip-pins.json")

    fun configMeta(profileDir: File): ExitIpConfigMeta? {
        val raw = try {
            Clash.configMeta(profileDir)
        } catch (e: Exception) {
            Log.w("exit-ip: configMeta failed: ${e.message}", e)
            null
        } ?: return null
        return try {
            exitIpJson.decodeFromString<ExitIpConfigMeta>(raw)
        } catch (e: Exception) {
            Log.w("exit-ip: configMeta decode failed: ${e.message}", e)
            null
        }
    }

    private fun encodeExtras(
        hosts: Map<String, kotlinx.serialization.json.JsonElement>?,
        mergeHosts: Map<String, String>?,
        probe: ExitIpProbeSpec?,
    ): String {
        val extras = ExitIpExtras(
            hosts = hosts?.takeIf { it.isNotEmpty() }?.let { JsonObject(it) },
            mergeHosts = mergeHosts?.takeIf { it.isNotEmpty() }
                ?.let { map -> JsonObject(map.mapValues { JsonPrimitive(it.value) }) },
            probe = probe,
        )
        return exitIpJson.encodeToString(ExitIpExtras.serializer(), extras)
    }

    /**
     * Loads the profile like ConfigurationModule does, but merges the pinned hosts into the
     * effective runtime config (hosts entries from the profile/overrides are preserved, pins win).
     * The caller must hold ExitIpLoadLock.mutex.
     */
    suspend fun loadProfileWithPinsLocked(
        profileDir: File,
        pins: Map<String, String>,
        meta: ExitIpConfigMeta? = configMeta(profileDir),
        probe: ExitIpProbeSpec? = null,
    ) {
        val mergedHosts = if (meta != null) mergeExitIpHosts(meta.hosts, pins) else emptyMap()
        // When the existing hosts map could not be read, let the Go side merge the pins into
        // whatever hosts the profile/overrides define instead of silently dropping the pins.
        val mergeHosts = if (meta == null) pins else emptyMap()
        if (mergedHosts.isEmpty() && mergeHosts.isEmpty() && probe == null) {
            Clash.load(profileDir).await()
            return
        }
        Clash.loadWithExtras(profileDir, encodeExtras(mergedHosts, mergeHosts, probe)).await()
    }

    /**
     * Shared entry point for ConfigurationModule: acquires the reload lock, merges the effective
     * pins (off mode -> none; only enabled hosts) and reloads the profile. When there are no
     * effective pins it behaves exactly like Clash.load().
     */
    suspend fun loadProfileWithPins(profileDir: File, pinsStore: ExitIpPinsStore) {
        ExitIpLoadLock.mutex.withLock {
            val pins = pinsStore.loadEffective()
            if (pins.isEmpty()) {
                Clash.load(profileDir).await()
            } else {
                loadProfileWithPinsLocked(profileDir, pins)
            }
        }
    }
}
