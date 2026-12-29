package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ExitIpDesign
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_AUTO
import com.github.kr328.clash.service.exitip.ExitIpAutoScanRequest
import com.github.kr328.clash.service.exitip.ExitIpPinRequest
import com.github.kr328.clash.service.exitip.ExitIpScanRequest
import com.github.kr328.clash.service.exitip.ExitIpSetEnabledHostsRequest
import com.github.kr328.clash.service.exitip.ExitIpSetModeRequest
import com.github.kr328.clash.service.exitip.ExitIpSetTargetRequest
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.ExitIpUnpinRequest
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

/** Settings -> Exit IP: single compact page (scan / results / pins / auto / enabled domains). */
class ExitIpActivity : BaseActivity<ExitIpDesign>() {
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

    private suspend fun refresh(design: ExitIpDesign) {
        try {
            trackSnapshot(design.applyResult(withClash { exitIpSnapshot() }))
        } catch (e: Exception) {
            design.showExceptionToast(e)
        }
    }

    override suspend fun main() {
        val design = ExitIpDesign(this)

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
                    // Poll twice a second while scanning / patrolling, and every 3 s in Auto mode so
                    // timer-driven patrol results show up without any interaction.
                    if (busy && tickCount % 2 == 0L) {
                        refresh(design)
                    } else if (autoMode && tickCount % 3 == 0L) {
                        refresh(design)
                    }
                }
                design.requests.onReceive { request ->
                    try {
                        val json: String? = when (request) {
                            is ExitIpDesign.Request.Scan -> {
                                val node = request.node
                                if (node == null) {
                                    val payload = exitIpJson.encodeToString(
                                        ExitIpAutoScanRequest.serializer(),
                                        ExitIpAutoScanRequest()
                                    )
                                    withClash { exitIpScanAll(payload) }
                                } else {
                                    val payload = exitIpJson.encodeToString(
                                        ExitIpScanRequest.serializer(),
                                        ExitIpScanRequest(node = node)
                                    )
                                    withClash { exitIpScan(payload) }
                                }
                            }
                            ExitIpDesign.Request.CancelScan ->
                                withClash { exitIpCancelScan() }
                            is ExitIpDesign.Request.Pin -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpPinRequest.serializer(),
                                    ExitIpPinRequest(
                                        host = request.host,
                                        ip = request.ip,
                                        target = request.target,
                                        delayMs = request.delayMs,
                                    )
                                )
                                withClash { exitIpPin(payload) }
                            }
                            is ExitIpDesign.Request.Unpin -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpUnpinRequest.serializer(),
                                    ExitIpUnpinRequest(host = request.host)
                                )
                                withClash { exitIpUnpin(payload) }
                            }
                            ExitIpDesign.Request.UnpinAll -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpUnpinRequest.serializer(),
                                    ExitIpUnpinRequest(all = true)
                                )
                                withClash { exitIpUnpin(payload) }
                            }
                            ExitIpDesign.Request.Refresh ->
                                withClash { exitIpSnapshot() }
                            ExitIpDesign.Request.CancelAutoScan ->
                                withClash { exitIpCancelAutoScan() }
                            is ExitIpDesign.Request.SetMode -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetModeRequest.serializer(),
                                    ExitIpSetModeRequest(
                                        mode = request.mode,
                                        intervalMinutes = request.intervalMinutes,
                                    )
                                )
                                withClash { exitIpSetMode(payload) }
                            }
                            is ExitIpDesign.Request.SetTarget -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetTargetRequest.serializer(),
                                    ExitIpSetTargetRequest(target = request.target)
                                )
                                withClash { exitIpSetTarget(payload) }
                            }
                            is ExitIpDesign.Request.SetEnabledHosts -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetEnabledHostsRequest.serializer(),
                                    ExitIpSetEnabledHostsRequest(hosts = request.hosts)
                                )
                                withClash { exitIpSetEnabledHosts(payload) }
                            }
                            ExitIpDesign.Request.PatrolNow ->
                                withClash { exitIpPatrolNow() }
                            ExitIpDesign.Request.OpenTargets -> {
                                startActivity(ExitIpTargetsActivity::class.intent)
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
