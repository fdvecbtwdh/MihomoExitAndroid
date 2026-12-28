package com.github.kr328.clash.service.exitip

import com.github.kr328.clash.common.log.Log
import java.io.File

/**
 * exit-ip-pins.json lives in the core home directory (filesDir/clash), next to the kernel data.
 * v2 shape: { version: 2, auto: {...}, pins: { "<node domain>": "<ip>" }, items: { "<domain>": meta } };
 * the old v1 shape { "pins": { ... } } is still readable (items default to manual pins).
 */
class ExitIpPinsStore(val file: File) {
    /** All stored pins (regardless of mode / enabled hosts). */
    fun load(): Map<String, String> = loadStore().pins

    /** Pins that are actually applied to the runtime hosts (off mode -> none; only enabled hosts). */
    fun loadEffective(): Map<String, String> = effectiveExitIpPins(loadStore())

    fun loadStore(): ExitIpPinStore {
        val raw = try {
            if (!file.exists()) null else file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
        return parseExitIpPinStore(raw)
    }

    fun saveStore(store: ExitIpPinStore) {
        write(saveExitIpPinStoreToJson(store))
    }

    /** Replaces the pins map while keeping metadata (new pins become manual) and the settings. */
    fun save(pins: Map<String, String>) {
        val current = loadStore()
        val clean = parseExitIpPinStore(saveExitIpPinStoreToJson(ExitIpPinStore(pins = pins)))
        val items = LinkedHashMap<String, ExitIpPinMeta>()
        for (host in clean.pins.keys) {
            items[host] = current.items[host] ?: ExitIpPinMeta(source = "manual")
        }
        saveStore(current.copy(pins = clean.pins, items = items))
    }

    private fun write(text: String) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w("Failed to save exit ip pins: ${e.message}", e)
            throw IllegalStateException("无法保存固定记录：${e.message}")
        }
    }
}

/** exit-ip-presets.json: custom probe presets ({ version: 1, presets: [...] }). */
class ExitIpPresetsStore(val file: File) {
    fun load(): List<ExitIpCustomPreset> {
        val raw = try {
            if (!file.exists()) null else file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
        return parseExitIpPresets(raw)
    }

    fun save(presets: List<ExitIpCustomPreset>) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(saveExitIpPresetsToJson(presets), Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(saveExitIpPresetsToJson(presets), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w("Failed to save exit ip presets: ${e.message}", e)
            throw IllegalStateException("无法保存预设：${e.message}")
        }
    }
}
