package com.github.kr328.clash

import com.github.kr328.clash.design.ExitIpTargetsDesign
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.exitip.ExitIpInspectRequest
import com.github.kr328.clash.service.exitip.ExitIpPresetDeleteRequest
import com.github.kr328.clash.service.exitip.ExitIpPresetInput
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

/** Sub page of "Exit IP": probe target presets + quick "fetch & inspect" draft. */
class ExitIpTargetsActivity : BaseActivity<ExitIpTargetsDesign>() {
    private suspend fun refresh(design: ExitIpTargetsDesign) {
        try {
            design.applyResult(withClash { exitIpSnapshot() })
        } catch (e: Exception) {
            design.showExceptionToast(e)
        }
    }

    override suspend fun main() {
        val design = ExitIpTargetsDesign(this)

        setContentDesign(design)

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
                design.requests.onReceive { request ->
                    try {
                        val json = when (request) {
                            is ExitIpTargetsDesign.Request.SavePreset -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpPresetInput.serializer(),
                                    request.input
                                )
                                withClash { exitIpSavePreset(payload) }
                            }
                            is ExitIpTargetsDesign.Request.DeletePreset -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpPresetDeleteRequest.serializer(),
                                    ExitIpPresetDeleteRequest(id = request.id)
                                )
                                withClash { exitIpDeletePreset(payload) }
                            }
                            is ExitIpTargetsDesign.Request.Inspect -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpInspectRequest.serializer(),
                                    ExitIpInspectRequest(url = request.url)
                                )
                                withClash { exitIpInspectTarget(payload) }
                            }
                        }
                        design.applyResult(json)
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
            }
        }
    }
}
