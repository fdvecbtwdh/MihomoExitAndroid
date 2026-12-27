package com.github.kr328.clash.service.exitip

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process-wide ExitIpManager + scheduler scope. Lives in the :background process and is created
 * lazily when either the UI binds (ClashManager) or the clash runtime starts (TunService /
 * ClashService). Its coroutines are not tied to a single Activity/service binding, so scans and
 * patrol rounds continue while the UI is in the background; the scheduler restarts with the
 * process and resumes from the persisted auto settings in exit-ip-pins.json.
 */
object ExitIpRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var manager: ExitIpManager? = null

    fun manager(context: Context): ExitIpManager {
        manager?.let { return it }
        synchronized(this) {
            manager?.let { return it }
            val created = ExitIpManager(context.applicationContext, scope)
            manager = created
            created.ensureScheduler()
            return created
        }
    }

    /** Called from the clash services so the patrol scheduler runs while VPN/proxy is active. */
    fun ensureScheduler(context: Context): ExitIpManager = manager(context)
}
