package com.github.kr328.clash

import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ExitIpDesign
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.exitip.ExitIpAutoScanRequest
import com.github.kr328.clash.service.exitip.ExitIpInspectRequest
import com.github.kr328.clash.service.exitip.ExitIpPinRequest
import com.github.kr328.clash.service.exitip.ExitIpPresetDeleteRequest
import com.github.kr328.clash.service.exitip.ExitIpPresetInput
import com.github.kr328.clash.service.exitip.ExitIpScanRequest
import com.github.kr328.clash.service.exitip.ExitIpSetAutoRequest
import com.github.kr328.clash.service.exitip.ExitIpSetTargetRequest
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.ExitIpUnpinRequest
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class ExitIpActivity : BaseActivity<ExitIpDesign>() {
    private var busy: Boolean = false
    private var autoEnabled: Boolean = false

    private fun isBusySnapshot(snapshot: ExitIpSnapshot): Boolean =
        snapshot.job.state == "running" ||
            snapshot.autoJob.state == "running" ||
            snapshot.patrol.running

    private suspend fun refresh(design: ExitIpDesign) {
        try {
            val snapshot = design.applyResult(withClash { exitIpSnapshot() })
            if (snapshot != null) {
                busy = isBusySnapshot(snapshot)
                autoEnabled = snapshot.auto.enabled
            }
        } catch (e: Exception) {
            design.showExceptionToast(e)
        }
    }

    override suspend fun main() {
        val design = ExitIpDesign(this)

        setContentDesign(design)

        val tick = ticker(500)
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
                    // While busy refresh twice a second; with auto mode on also poll every 3 s so
                    // timer-driven patrol rounds and switches show up without any user action.
                    if (busy || (autoEnabled && tickCount % 6 == 0L)) refresh(design)
                }
                design.requests.onReceive { request ->
                    try {
                        val json: String = when (request) {
                            is ExitIpDesign.Request.Scan -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpScanRequest.serializer(),
                                    ExitIpScanRequest(
                                        node = request.node,
                                        target = request.target,
                                        timeoutSeconds = request.timeoutSeconds,
                                        workers = request.workers,
                                    )
                                )
                                withClash { exitIpScan(payload) }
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
                            is ExitIpDesign.Request.ScanAll -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpAutoScanRequest.serializer(),
                                    ExitIpAutoScanRequest(
                                        target = request.target,
                                        timeoutSeconds = request.timeoutSeconds,
                                        workers = request.workers,
                                    )
                                )
                                withClash { exitIpScanAll(payload) }
                            }
                            ExitIpDesign.Request.CancelAutoScan ->
                                withClash { exitIpCancelAutoScan() }
                            is ExitIpDesign.Request.SetAuto -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetAutoRequest.serializer(),
                                    ExitIpSetAutoRequest(
                                        enabled = request.enabled,
                                        intervalMinutes = request.intervalMinutes,
                                    )
                                )
                                withClash { exitIpSetAuto(payload) }
                            }
                            ExitIpDesign.Request.PatrolNow ->
                                withClash { exitIpPatrolNow() }
                            is ExitIpDesign.Request.SavePreset -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpPresetInput.serializer(),
                                    request.input
                                )
                                withClash { exitIpSavePreset(payload) }
                            }
                            is ExitIpDesign.Request.DeletePreset -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpPresetDeleteRequest.serializer(),
                                    ExitIpPresetDeleteRequest(id = request.id)
                                )
                                withClash { exitIpDeletePreset(payload) }
                            }
                            is ExitIpDesign.Request.Inspect -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpInspectRequest.serializer(),
                                    ExitIpInspectRequest(url = request.url, timeoutSeconds = request.timeoutSeconds)
                                )
                                withClash { exitIpInspectTarget(payload) }
                            }
                            is ExitIpDesign.Request.SetTarget -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetTargetRequest.serializer(),
                                    ExitIpSetTargetRequest(target = request.target)
                                )
                                withClash { exitIpSetTarget(payload) }
                            }
                        }
                        val snapshot = design.applyResult(json)
                        if (snapshot != null) busy = isBusySnapshot(snapshot)
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
            }
        }
    }
}
