package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.github.kr328.clash.core.bridge.*
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_AUTO
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_MANUAL
import com.github.kr328.clash.service.exitip.ExitIpCandidatesRequest
import com.github.kr328.clash.service.exitip.ExitIpPinRequest
import com.github.kr328.clash.service.exitip.ExitIpSetModeRequest
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.update.UpdateCenter
import com.github.kr328.clash.update.UpdateManifest
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private var autoUpdateChecked = false

    private suspend fun autoCheckForUpdates() {
        val manifest = try {
            UpdateCenter.autoCheckIfDue(applicationContext)
        } catch (e: Exception) {
            null
        } ?: return
        withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            val notes = manifest.changelog.trim()
                .ifBlank { getString(DesignR.string.update_notes_empty) }
                .take(1200)
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(getString(DesignR.string.update_available_title, manifest.versionName))
                .setMessage(notes)
                .setPositiveButton(DesignR.string.update_go) { _, _ ->
                    startActivity(UpdateActivity::class.intent)
                }
                .setNegativeButton(DesignR.string.update_later, null)
                .show()
        }
    }

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.fetch()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))
        var tickCount = 0L

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            design.fetch()
                            if (!autoUpdateChecked) {
                                autoUpdateChecked = true
                                launch { autoCheckForUpdates() }
                            }
                        }
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> design.fetch()
                        else -> Unit
                    }
                }
                design.requests.onReceive { req ->
                    try {
                        when (req) {
                            MainDesign.Request.ToggleStatus -> {
                                if (clashRunning)
                                    stopClashService()
                                else
                                    design.startClash()
                            }
                            MainDesign.Request.OpenProxy ->
                                startActivity(ProxyActivity::class.intent)
                            MainDesign.Request.OpenProfiles ->
                                startActivity(ProfilesActivity::class.intent)
                            MainDesign.Request.OpenProviders ->
                                startActivity(ProvidersActivity::class.intent)
                            MainDesign.Request.OpenLogs -> {
                                if (LogcatService.running) {
                                    startActivity(LogcatActivity::class.intent)
                                } else {
                                    startActivity(LogsActivity::class.intent)
                                }
                            }
                            MainDesign.Request.OpenSettings ->
                                startActivity(SettingsActivity::class.intent)
                            MainDesign.Request.OpenHelp ->
                                startActivity(HelpActivity::class.intent)
                            MainDesign.Request.OpenAbout ->
                                design.showAbout(queryAppVersionName())
                            MainDesign.Request.OpenExitIpPage ->
                                startActivity(ExitIpActivity::class.intent)
                            MainDesign.Request.ExitIpPickNode ->
                                design.renderExitIpNodePicker(withClash { exitIpNodePicker() })
                            is MainDesign.Request.ExitIpSelectNode -> {
                                val ok = withClash { patchSelector(req.group, req.name) }
                                if (!ok) design.showToast(DesignR.string.exit_ip_request_failed, ToastDuration.Short)
                                refreshExitIpHome(design)
                            }
                            MainDesign.Request.ExitIpOpenSwitch ->
                                design.showExitIpSwitchSheet()
                            is MainDesign.Request.ExitIpCandidates ->
                                refreshExitIpCandidates(design, req.rescan)
                            MainDesign.Request.ExitIpCancelScan -> {
                                withClash { exitIpCancelScan() }
                                refreshExitIpCandidates(design, false)
                            }
                            is MainDesign.Request.ExitIpPinCandidate -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpPinRequest.serializer(),
                                    ExitIpPinRequest(host = req.host, ip = req.ip, delayMs = req.delayMs)
                                )
                                val ok = design.applyExitIpResult(withClash { exitIpPin(payload) })
                                if (ok) {
                                    design.dismissExitIpSwitchSheet()
                                    refreshExitIpHome(design)
                                }
                            }
                            is MainDesign.Request.ExitIpSetAuto -> {
                                val payload = exitIpJson.encodeToString(
                                    ExitIpSetModeRequest.serializer(),
                                    ExitIpSetModeRequest(
                                        mode = if (req.enabled) EXIT_IP_MODE_AUTO else EXIT_IP_MODE_MANUAL
                                    )
                                )
                                design.applyExitIpResult(withClash { exitIpSetMode(payload) })
                                refreshExitIpCandidates(design, false)
                                refreshExitIpHome(design)
                            }
                        }
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                    }
                }
                ticker.onReceive {
                    tickCount++
                    if (clashRunning) design.fetchTraffic()
                    // Exit IP quick area: refresh every 3 s while visible (10 s egress cache in the
                    // service keeps the network probe cheap); also refreshed on lifecycle events.
                    if (tickCount % 3 == 0L) refreshExitIpHome(design)
                    // "Switch exit IP" sheet: poll the running candidate scan once a second.
                    if (design.exitIpSheetScanning) refreshExitIpCandidates(design, false)
                }
            }
        }
    }

    private suspend fun refreshExitIpHome(design: MainDesign) {
        try {
            design.applyExitIpResult(withClash { exitIpHome() })
        } catch (e: Exception) {
            // Keep the last rendered card; the main screen must stay usable without the service.
        }
    }

    private suspend fun refreshExitIpCandidates(design: MainDesign, rescan: Boolean) {
        try {
            val payload = exitIpJson.encodeToString(
                ExitIpCandidatesRequest.serializer(),
                ExitIpCandidatesRequest(rescan = rescan)
            )
            design.applyExitIpResult(withClash { exitIpCandidates(payload) })
        } catch (e: Exception) {
            // Keep the sheet state; a failed request simply leaves the last rendered list.
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)

        val state = withClash {
            queryTunnelState()
        }
        val providers = withClash {
            queryProviders()
        }

        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())

        withProfile {
            setProfileName(queryActive()?.name)
        }

        refreshExitIpHome(this)
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash() {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: Exception) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName + "\n" + Bridge.nativeCoreVersion().replace("_", "-")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { isGranted: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        // Skip dynamic shortcut setup when the app icon is hidden.
        if (uiStore.hideAppIcon) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }
}
