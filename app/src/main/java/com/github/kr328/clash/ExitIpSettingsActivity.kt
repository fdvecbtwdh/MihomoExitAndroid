package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ExitIpSettingsDesign
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_AUTO
import com.github.kr328.clash.service.exitip.ExitIpAutoScanRequest
import com.github.kr328.clash.service.exitip.ExitIpSetEnabledHostsRequest
import com.github.kr328.clash.service.exitip.ExitIpSetModeRequest
import com.github.kr328.clash.service.exitip.ExitIpSetTargetRequest
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

/**
 * Settings -> Exit IP: configuration only (mode, enabled configs, global target, interval,
 * patrol/scan actions). Everything else (scan results, pins, preset editing) is on the details
 * page or the home screen card.
 */
class ExitIpSettingsActivity : BaseActivity<ExitIpSettingsDesign>() {
    private var busy: Boolean = false
    private var autoMode: Boolean = false

    private fun isBusySnapshot(snapshot: ExitIpSnapshot): Boolean =
        snapshot.job.state == "running" ||
            snapshot.autoJob.state == "running" ||
            snapshot.patrol.running

    private fun trackSnapshot(snapshot: ExitIpSnapshot?) {
        if (snapshot == null) return
        busy = isBusySnapshot(snapshot)
        autoMode = snapshot.mode == EXIT_IP_MODE_AUTO
    }

    private suspend fun refresh(design: ExitIpSettingsDesign) {
        try {
            trackSnapshot(design.applyResult(withClash { exitIpSnapshot() }))
        } catch (e: Exception) {
            design.showExceptionToast(e)
        }
    }

    override suspend fun main() {
        val design = ExitIpSettingsDesign(this)

        setContentDesign(design)

        val tick = ticker(1000)
        var tickCount = 0L

        refresh(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart,
                        Event.ServiceRecreated,
                        Event.ProfileLoaded,
                        Event.ProfileChanged,
                        Event.ClashStart,
                        Event.ClashStop -> refresh(design)
                        else -> Unit
                    }
                }
                tick.onReceive {
                    tickCount++
                    // While a scan / patrol is running poll twice a second so progress shows up;
                    // in Auto mode also poll every 3 s so timer-driven patrol results appear.
                    if (busy && tickCount % 2 == 0L) {
                        refresh(design)
                    } else if (autoMode && tickCount % 3 == 0L) {
                        refresh(design)
                    }
                }
                design.requests.onReceive { request ->
                    try {
                        val json: String? = when (request) {
                            is ExitIpSettingsDesign.Request.SetMode -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetModeRequest.serializer(),
                                    ExitIpSetModeRequest(mode = request.mode)
                                )
                                withClash { exitIpSetMode(payload) }
                            }
                            is ExitIpSettingsDesign.Request.SetInterval -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetModeRequest.serializer(),
                                    ExitIpSetModeRequest(intervalMinutes = request.minutes)
                                )
                                withClash { exitIpSetMode(payload) }
                            }
                            is ExitIpSettingsDesign.Request.SetEnabledHosts -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetEnabledHostsRequest.serializer(),
                                    ExitIpSetEnabledHostsRequest(hosts = request.hosts)
                                )
                                withClash { exitIpSetEnabledHosts(payload) }
                            }
                            is ExitIpSettingsDesign.Request.SetTarget -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetTargetRequest.serializer(),
                                    ExitIpSetTargetRequest(target = request.target)
                                )
                                withClash { exitIpSetTarget(payload) }
                            }
                            ExitIpSettingsDesign.Request.ScanEnabled -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpAutoScanRequest.serializer(),
                                    ExitIpAutoScanRequest()
                                )
                                withClash { exitIpScanAll(payload) }
                            }
                            ExitIpSettingsDesign.Request.PatrolNow ->
                                withClash { exitIpPatrolNow() }
                            ExitIpSettingsDesign.Request.OpenDetails -> {
                                startActivity(ExitIpActivity::class.intent)
                                null
                            }
                        }
                        if (json != null) {
                            trackSnapshot(design.applyResult(json))
                        }
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
            }
        }
    }
}
