package com.github.kr328.clash.service.exitip

import com.github.kr328.clash.common.log.Log
import java.io.File

/**
 * exit-ip-pins.json lives in the core home directory (filesDir/clash), next to the kernel data.
 * Shape: { "pins": { "<node domain>": "<ip>" } }
 */
class ExitIpPinsStore(val file: File) {
    fun load(): Map<String, String> {
        val raw = try {
            if (!file.exists()) null else file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
        return loadExitIpPinsFromJson(raw)
    }

    fun save(pins: Map<String, String>) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(saveExitIpPinsToJson(pins), Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(saveExitIpPinsToJson(pins), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w("Failed to save exit ip pins: ${e.message}", e)
            throw IllegalStateException("无法保存固定记录：${e.message}")
        }
    }
}
