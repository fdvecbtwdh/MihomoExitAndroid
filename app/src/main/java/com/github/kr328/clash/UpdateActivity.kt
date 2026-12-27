package com.github.kr328.clash

import com.github.kr328.clash.design.UpdateDesign
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.update.UpdateCenter
import com.github.kr328.clash.update.UpdateError
import com.github.kr328.clash.update.UpdateInstaller
import com.github.kr328.clash.update.UpdatePhase
import com.github.kr328.clash.update.UpdateState
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import com.github.kr328.clash.design.R as DesignR

class UpdateActivity : BaseActivity<UpdateDesign>() {
    override suspend fun main() {
        UpdateCenter.init(applicationContext)

        val design = UpdateDesign(this)
        val uiStore = UiStore(this)

        setContentDesign(design)

        design.render(toViewModel(UpdateCenter.state.value, uiStore.autoCheckUpdate))

        launch {
            UpdateCenter.state.collect { state ->
                design.render(toViewModel(state, uiStore.autoCheckUpdate))
            }
        }

        // Opening the page triggers a check unless an update is already waiting / being downloaded.
        val initialPhase = UpdateCenter.state.value.phase
        if (initialPhase == UpdatePhase.Idle || initialPhase == UpdatePhase.UpToDate) {
            UpdateCenter.triggerCheck(applicationContext)
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            UpdateCenter.onForegroundResumed(applicationContext)
                            design.render(toViewModel(UpdateCenter.state.value, uiStore.autoCheckUpdate))
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive { request ->
                    when (request) {
                        UpdateDesign.Request.Check ->
                            UpdateCenter.triggerCheck(applicationContext)
                        UpdateDesign.Request.Download ->
                            UpdateCenter.triggerDownload(applicationContext)
                        UpdateDesign.Request.Retry -> {
                            val state = UpdateCenter.state.value
                            val retryDownload = state.manifest != null && state.phase == UpdatePhase.Failed &&
                                state.error != null && state.error != UpdateError.Network &&
                                state.error != UpdateError.Parse && state.error != UpdateError.Unsupported
                            if (retryDownload) {
                                UpdateCenter.triggerDownload(applicationContext)
                            } else {
                                UpdateCenter.triggerCheck(applicationContext)
                            }
                        }
                        UpdateDesign.Request.Install ->
                            UpdateCenter.triggerInstall(applicationContext)
                        UpdateDesign.Request.OpenUnknownSources -> {
                            if (!UpdateInstaller.launchUnknownSourcesSettings(this@UpdateActivity)) {
                                // Permission page unavailable; let the user read the hint and retry.
                                design.showToast(
                                    DesignR.string.update_status_needs_permission,
                                    com.github.kr328.clash.design.ui.ToastDuration.Long
                                )
                            }
                        }
                        UpdateDesign.Request.CancelDownload ->
                            UpdateCenter.cancelDownload()
                        is UpdateDesign.Request.SetAutoCheck -> {
                            uiStore.autoCheckUpdate = request.enabled
                            design.render(toViewModel(UpdateCenter.state.value, uiStore.autoCheckUpdate))
                        }
                    }
                }
            }
        }
    }

    private fun toViewModel(state: UpdateState, autoCheck: Boolean): UpdateDesign.ViewModel {
        val manifest = state.manifest
        val busy = state.phase == UpdatePhase.Checking ||
            state.phase == UpdatePhase.Downloading ||
            state.phase == UpdatePhase.Verifying

        val status = when {
            state.phase == UpdatePhase.Failed -> errorText(state)
            state.error == UpdateError.Cancelled -> getString(DesignR.string.update_status_cancelled)
            state.phase == UpdatePhase.Idle -> getString(DesignR.string.update_status_idle)
            state.phase == UpdatePhase.Checking -> getString(DesignR.string.update_status_checking)
            state.phase == UpdatePhase.UpToDate -> getString(DesignR.string.update_status_up_to_date)
            state.phase == UpdatePhase.Available -> manifest?.let {
                getString(DesignR.string.update_status_available, it.versionName)
            } ?: getString(DesignR.string.update_status_idle)
            state.phase == UpdatePhase.Downloading -> state.progress?.let {
                getString(DesignR.string.update_status_downloading, it)
            } ?: getString(DesignR.string.update_status_downloading_unknown)
            state.phase == UpdatePhase.Verifying -> getString(DesignR.string.update_status_verifying)
            state.phase == UpdatePhase.NeedsPermission -> getString(DesignR.string.update_status_needs_permission)
            state.phase == UpdatePhase.ReadyToInstall -> getString(DesignR.string.update_status_ready)
            else -> ""
        }

        val progress = when (state.phase) {
            UpdatePhase.Downloading -> state.progress ?: 0
            else -> null
        }

        val action = when (state.phase) {
            UpdatePhase.Available -> UpdateDesign.Action.Download
            UpdatePhase.ReadyToInstall -> UpdateDesign.Action.Install
            UpdatePhase.NeedsPermission -> UpdateDesign.Action.Permission
            UpdatePhase.Failed -> UpdateDesign.Action.Retry
            else -> null
        }

        return UpdateDesign.ViewModel(
            currentVersion = "${state.currentVersionName} (${state.currentVersionCode})",
            latestVersion = manifest?.let { "${it.versionName} (${it.versionCode})" },
            changelog = manifest?.changelog?.takeIf { it.isNotBlank() },
            status = status,
            progress = progress,
            action = action,
            busy = busy,
            showCancel = state.phase == UpdatePhase.Downloading || state.phase == UpdatePhase.Verifying,
            autoCheck = autoCheck,
        )
    }

    private fun errorText(state: UpdateState): String {
        val detail = state.errorDetail.ifBlank { "-" }
        return when (state.error) {
            UpdateError.Network -> getString(DesignR.string.update_status_failed_network, detail)
            UpdateError.Parse -> getString(DesignR.string.update_status_failed_parse, detail)
            UpdateError.Unsupported -> getString(DesignR.string.update_status_failed_unsupported, detail)
            UpdateError.Download -> getString(DesignR.string.update_status_failed_download, detail)
            UpdateError.SizeMismatch -> getString(DesignR.string.update_status_failed_size)
            UpdateError.ChecksumMismatch -> getString(DesignR.string.update_status_failed_checksum)
            UpdateError.SignatureMismatch -> getString(DesignR.string.update_status_failed_signature)
            UpdateError.InstallLaunch -> getString(DesignR.string.update_status_failed_launch, detail)
            UpdateError.Storage -> getString(DesignR.string.update_status_failed_storage, detail)
            UpdateError.Cancelled -> getString(DesignR.string.update_status_cancelled)
            null -> getString(DesignR.string.update_status_idle)
        }
    }
}
