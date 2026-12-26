package com.github.kr328.clash

import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ExitIpDesign
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.exitip.ExitIpPinRequest
import com.github.kr328.clash.service.exitip.ExitIpScanRequest
import com.github.kr328.clash.service.exitip.ExitIpUnpinRequest
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class ExitIpActivity : BaseActivity<ExitIpDesign>() {
    private var scanning: Boolean = false

    private suspend fun refresh(design: ExitIpDesign) {
        try {
            val snapshot = design.applyResult(withClash { exitIpSnapshot() })
            if (snapshot != null) scanning = snapshot.job.state == "running"
        } catch (e: Exception) {
            design.showExceptionToast(e)
        }
    }

    override suspend fun main() {
        val design = ExitIpDesign(this)

        setContentDesign(design)

        val tick = ticker(500)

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
                    if (scanning) refresh(design)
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
                                    ExitIpPinRequest(request.host, request.ip)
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
                        }
                        val snapshot = design.applyResult(json)
                        if (snapshot != null) scanning = snapshot.job.state == "running"
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
            }
        }
    }
}
