package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignAboutBinding
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.exitip.EXIT_IP_HOME_STATE_ACTIVE
import com.github.kr328.clash.service.exitip.EXIT_IP_HOME_STATE_INACTIVE
import com.github.kr328.clash.service.exitip.EXIT_IP_HOME_STATE_KERNEL_STOPPED
import com.github.kr328.clash.service.exitip.EXIT_IP_HOME_STATE_NO_USABLE
import com.github.kr328.clash.service.exitip.EXIT_IP_HOME_STATE_UNPINNED
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_AUTO
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_OFF
import com.github.kr328.clash.service.exitip.ExitIpHomeView
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.exitIpJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    enum class Request {
        ToggleStatus,
        OpenProxy,
        OpenProfiles,
        OpenProviders,
        OpenLogs,
        OpenSettings,
        OpenHelp,
        OpenAbout,
        ExitIpQuickAction,
        OpenExitIpDetails,
        OpenExitIpSettings,
    }

    private val exitIpTimeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private var lastExitIpHome: ExitIpHomeView? = null

    /** Mode of the last rendered home-screen Exit IP card (auto -> quick action runs the patrol). */
    val exitIpAutoMode: Boolean
        get() = lastExitIpHome?.mode == EXIT_IP_MODE_AUTO

    /** Decodes an ExitIpResult JSON (from exitIpHome / exitIpPatrolNow / exitIpScanAll) and renders the card. */
    suspend fun applyExitIpHome(json: String): ExitIpHomeView? {
        val result = try {
            exitIpJson.decodeFromString<ExitIpResult>(json)
        } catch (e: Exception) {
            null
        }
        if (result == null) return lastExitIpHome
        result.home?.let { setExitIpHome(it) }
        if (!result.ok && result.error.isNotBlank()) {
            showToast(result.error, ToastDuration.Short)
        }
        return lastExitIpHome
    }

    suspend fun setExitIpHome(home: ExitIpHomeView?) {
        withContext(Dispatchers.Main) {
            renderExitIpHome(home)
        }
    }

    private fun exitIpStateLabel(state: String): String = context.getString(
        when (state) {
            EXIT_IP_HOME_STATE_ACTIVE -> R.string.exit_ip_home_state_active
            EXIT_IP_HOME_STATE_INACTIVE -> R.string.exit_ip_home_state_inactive
            EXIT_IP_HOME_STATE_NO_USABLE -> R.string.exit_ip_home_state_no_usable
            EXIT_IP_HOME_STATE_UNPINNED -> R.string.exit_ip_home_state_unpinned
            EXIT_IP_HOME_STATE_KERNEL_STOPPED -> R.string.exit_ip_home_state_kernel_stopped
            else -> R.string.exit_ip_home_state_unverified
        }
    )

    private fun renderExitIpHome(home: ExitIpHomeView?) {
        lastExitIpHome = home
        val visible = home != null && home.mode != EXIT_IP_MODE_OFF
        binding.exitIpCard.isVisible = visible
        if (!visible || home == null) return

        val mode = home.mode
        binding.exitIpMode.text = if (mode == EXIT_IP_MODE_AUTO) {
            context.getString(R.string.exit_ip_home_mode_auto, home.intervalMinutes)
        } else {
            context.getString(R.string.exit_ip_home_mode_manual)
        }

        // ---- current node (main policy group's selection)
        var nodeText = when {
            home.currentNode.isEmpty() -> context.getString(R.string.exit_ip_home_node_none)
            home.currentGroup.isNotEmpty() && home.currentGroup != home.currentNode ->
                context.getString(R.string.exit_ip_home_node_value, home.currentGroup, home.currentNode)
            else -> home.currentNode
        }
        if (home.currentAutoSelected) {
            nodeText = nodeText + " · " + context.getString(R.string.exit_ip_home_node_auto_tag)
        }
        binding.exitIpNode.text = nodeText

        // ---- current egress IP + badge + source / delay / last check
        binding.exitIpEgress.text = home.egressIp.ifEmpty { "—" }
        binding.exitIpEgressState.text = exitIpStateLabel(home.egressState)
        val metaParts = ArrayList<String>()
        if (home.egressState != EXIT_IP_HOME_STATE_KERNEL_STOPPED) {
            metaParts.add(
                context.getString(
                    when (home.egressSource) {
                        "auto" -> R.string.exit_ip_home_source_auto
                        "manual" -> R.string.exit_ip_home_source_manual
                        else -> R.string.exit_ip_home_source_none
                    }
                )
            )
            home.egressDelayMs?.let { metaParts.add(context.getString(R.string.exit_ip_home_meta_delay, it)) }
            if (home.egressLastCheckAt > 0) {
                metaParts.add(
                    context.getString(
                        R.string.exit_ip_home_meta_checked,
                        exitIpTimeFormat.format(Date(home.egressLastCheckAt))
                    )
                )
            }
            if (home.egressLastError.isNotBlank()) metaParts.add(home.egressLastError.take(80))
        }
        binding.exitIpEgressMeta.text = metaParts.joinToString(" · ")
        binding.exitIpEgressMeta.isVisible = metaParts.isNotEmpty()

        // ---- patrol / scan summary line
        val patrolParts = ArrayList<String>()
        when {
            home.scanning -> patrolParts.add(
                context.getString(R.string.exit_ip_home_scanning, home.scanDone, home.scanTotal)
            )
            mode == EXIT_IP_MODE_AUTO -> {
                if (home.patrolRunning) {
                    patrolParts.add(context.getString(R.string.exit_ip_home_patrol_running_short))
                }
                val lastTime = if (home.lastRunAt > 0) exitIpTimeFormat.format(Date(home.lastRunAt))
                else context.getString(R.string.exit_ip_patrol_never)
                patrolParts.add(
                    context.getString(R.string.exit_ip_patrol_last, lastTime, home.lastResult.take(80).ifBlank { "-" })
                )
                patrolParts.add(
                    context.getString(
                        R.string.exit_ip_patrol_next,
                        if (home.nextRunAt > 0) exitIpTimeFormat.format(Date(home.nextRunAt))
                        else context.getString(R.string.exit_ip_patrol_waiting)
                    )
                )
            }
            else -> patrolParts.add(
                context.getString(R.string.exit_ip_home_target, home.autoTargetName.ifBlank { "-" })
            )
        }
        binding.exitIpPatrol.text = patrolParts.joinToString("  ·  ")

        // ---- enabled configs list
        val items = home.items
        binding.exitIpItemsTitle.isVisible = items.isNotEmpty()
        binding.exitIpItemsTitle.text = context.getString(R.string.exit_ip_home_items_title, items.size)
        binding.exitIpNoItems.isVisible = items.isEmpty()
        binding.exitIpItemsContainer.removeAllViews()
        for (item in items) {
            val row = context.layoutInflater.inflate(R.layout.item_main_exit_ip_row, binding.exitIpItemsContainer, false)
            row.findViewById<TextView>(R.id.exit_ip_row_title).text = context.getString(
                R.string.exit_ip_home_item_title,
                item.node.ifEmpty { "—" },
                item.host.substringBefore('.')
            )
            val src = when (item.source) {
                "auto" -> context.getString(R.string.exit_ip_home_source_auto)
                "manual" -> context.getString(R.string.exit_ip_home_source_manual)
                else -> ""
            }
            row.findViewById<TextView>(R.id.exit_ip_row_subtitle).text =
                listOfNotNull(item.ip.ifEmpty { "—" }, src.ifEmpty { null }).joinToString(" · ")
            row.findViewById<TextView>(R.id.exit_ip_row_state).text = exitIpStateLabel(item.state)
            row.setOnClickListener { request(Request.OpenExitIpDetails) }
            binding.exitIpItemsContainer.addView(row)
        }

        // ---- quick actions
        val hasItems = items.isNotEmpty()
        val busy = home.scanning || home.patrolRunning
        binding.exitIpQuickButton.isVisible = hasItems
        binding.exitIpQuickButton.isEnabled = hasItems && !busy
        binding.exitIpQuickButton.text = context.getString(
            if (mode == EXIT_IP_MODE_AUTO) R.string.exit_ip_auto_patrol_now else R.string.exit_ip_home_quick_scan
        )
        binding.exitIpQuickButton.setOnClickListener { request(Request.ExitIpQuickAction) }
        binding.exitIpEnableButton.isVisible = !hasItems
        binding.exitIpEnableButton.setOnClickListener { request(Request.OpenExitIpSettings) }
        binding.exitIpConfigsButton.setOnClickListener { request(Request.OpenExitIpSettings) }
        binding.exitIpDetailsButton.setOnClickListener { request(Request.OpenExitIpDetails) }
        binding.exitIpCard.setOnClickListener { request(Request.OpenExitIpDetails) }
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            binding.forwarded = value.trafficTotal()
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }
        }
    }

    suspend fun setHasProviders(has: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasProviders = has
        }
    }

    suspend fun showAbout(versionName: String) {
        withContext(Dispatchers.Main) {
            val binding = DesignAboutBinding.inflate(context.layoutInflater).apply {
                this.versionName = versionName
            }

            AlertDialog.Builder(context)
                .setView(binding.root)
                .show()
        }
    }

    init {
        binding.self = this

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}