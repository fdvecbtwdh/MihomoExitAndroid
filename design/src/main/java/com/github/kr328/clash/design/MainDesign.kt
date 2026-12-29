package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignAboutBinding
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.dialog.AppBottomSheetDialog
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
import com.github.kr328.clash.service.exitip.ExitIpCandidatesView
import com.github.kr328.clash.service.exitip.ExitIpHomeView
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.exitIpJson
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    sealed class Request {
        object ToggleStatus : Request()
        object OpenProxy : Request()
        object OpenProfiles : Request()
        object OpenProviders : Request()
        object OpenLogs : Request()
        object OpenSettings : Request()
        object OpenHelp : Request()
        object OpenAbout : Request()

        /** Open the Exit IP page ("Details" / "Turn on"). */
        object OpenExitIpPage : Request()

        /** Fetch the main selector group's node list for the node picker dialog. */
        object ExitIpPickNode : Request()
        data class ExitIpSelectNode(val group: String, val name: String) : Request()

        /** Show the "switch exit IP" bottom sheet. */
        object ExitIpOpenSwitch : Request()
        /** Fetch candidates of the current node's domain; rescan = start a fresh scan. */
        data class ExitIpCandidates(val rescan: Boolean) : Request()
        object ExitIpCancelScan : Request()
        data class ExitIpPinCandidate(val host: String, val ip: String, val delayMs: Long?) : Request()
        data class ExitIpSetAuto(val enabled: Boolean) : Request()
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var lastExitIpHome: ExitIpHomeView? = null

    private var switchSheet: AppBottomSheetDialog? = null
    private var switchRoot: View? = null
    private var switchScanning: Boolean = false
    private var switchUpdatingAuto: Boolean = false
    private var nodeDialog: AlertDialog? = null

    /** True while the "switch exit IP" sheet is open and its candidate scan is running. */
    val exitIpSheetScanning: Boolean
        get() = switchSheet?.isShowing == true && switchScanning

    private fun decodeResult(json: String): ExitIpResult? =
        try {
            exitIpJson.decodeFromString<ExitIpResult>(json)
        } catch (e: Exception) {
            null
        }

    private fun shortHost(host: String): String = host.substringBefore('.')

    // ---------------------------------------------------------------- exit IP quick area

    suspend fun setExitIpHome(home: ExitIpHomeView?) {
        withContext(Dispatchers.Main) {
            renderExitIpHome(home)
        }
    }

    /** Decodes any ExitIpResult: shows the short error toast and renders home / candidates when present. */
    suspend fun applyExitIpResult(json: String): Boolean {
        val result = decodeResult(json) ?: return false
        result.home?.let { setExitIpHome(it) }
        result.candidates?.let { renderExitIpCandidates(it) }
        if (!result.ok) {
            val error = result.error
            if (error.isNotBlank()) {
                showToast(error, ToastDuration.Short)
                val root = switchRoot
                if (root != null) {
                    val status = root.findViewById<TextView>(R.id.switch_status)
                    status.text = error
                    status.isVisible = true
                }
            }
            switchScanning = false
            return false
        }
        return true
    }

    private fun homeStateColor(state: String): Int = when (state) {
        EXIT_IP_HOME_STATE_ACTIVE -> 0xFF4CAF50.toInt()
        EXIT_IP_HOME_STATE_INACTIVE -> 0xFFE53935.toInt()
        EXIT_IP_HOME_STATE_NO_USABLE -> 0xFFFB8C00.toInt()
        else -> 0xFF9E9E9E.toInt()
    }

    private fun homeStateLabel(state: String): String = context.getString(
        when (state) {
            EXIT_IP_HOME_STATE_ACTIVE -> R.string.exit_ip_home_state_active
            EXIT_IP_HOME_STATE_INACTIVE -> R.string.exit_ip_home_state_inactive
            EXIT_IP_HOME_STATE_NO_USABLE -> R.string.exit_ip_home_state_no_usable
            EXIT_IP_HOME_STATE_KERNEL_STOPPED -> R.string.exit_ip_home_state_kernel_stopped
            EXIT_IP_HOME_STATE_UNPINNED -> R.string.exit_ip_home_state_unpinned
            else -> R.string.exit_ip_home_state_unverified
        }
    )

    private fun probeStateLabel(state: String): String = context.getString(
        when (state) {
            "ok" -> R.string.exit_ip_state_ok
            "banned" -> R.string.exit_ip_state_banned
            "blocked" -> R.string.exit_ip_state_blocked
            "timeout" -> R.string.exit_ip_state_timeout
            "failed" -> R.string.exit_ip_state_failed
            else -> R.string.exit_ip_state_pending
        }
    )

    private fun renderExitIpHome(home: ExitIpHomeView?) {
        lastExitIpHome = home
        binding.exitIpCard.isVisible = home != null
        if (home == null) return
        val off = home.mode == EXIT_IP_MODE_OFF
        binding.exitIpBody.isVisible = !off
        binding.exitIpOffRow.isVisible = off
        if (off) return

        binding.exitIpMode.text = context.getString(
            if (home.mode == EXIT_IP_MODE_AUTO) R.string.exit_ip_mode_auto else R.string.exit_ip_mode_manual
        )
        binding.exitIpNode.text = home.currentNode.ifEmpty { "—" }
        binding.exitIpEgress.text = home.egressIp.ifEmpty { "—" }
        binding.exitIpState.text = homeStateLabel(home.egressState)
        binding.exitIpDot.setTextColor(homeStateColor(home.egressState))
        binding.exitIpSwitchButton.setOnClickListener { request(Request.ExitIpOpenSwitch) }
    }

    // ---------------------------------------------------------------- node picker dialog

    suspend fun renderExitIpNodePicker(json: String) {
        val result = decodeResult(json) ?: return
        if (!result.ok) {
            if (result.error.isNotBlank()) showToast(result.error, ToastDuration.Short)
            return
        }
        val picker = result.nodePicker ?: return
        if (picker.nodes.isEmpty()) return
        withContext(Dispatchers.Main) {
            try {
                nodeDialog?.dismiss()
            } catch (e: Exception) {
                // ignore
            }
            val checked = picker.nodes.indexOf(picker.current)
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.exit_ip_pick_node)
                .setSingleChoiceItems(picker.nodes.toTypedArray(), checked) { d, which ->
                    d.dismiss()
                    request(Request.ExitIpSelectNode(picker.group, picker.nodes[which]))
                }
                .setNegativeButton(R.string.exit_ip_cancel, null)
                .show()
            nodeDialog = dialog
            dialog.setOnDismissListener { if (nodeDialog === dialog) nodeDialog = null }
        }
    }

    // ---------------------------------------------------------------- "switch exit IP" sheet

    suspend fun showExitIpSwitchSheet() {
        withContext(Dispatchers.Main) {
            dismissExitIpSwitchSheet()
            val dialog = AppBottomSheetDialog(context)
            val view = context.layoutInflater.inflate(R.layout.dialog_exit_ip_switch, null)
            dialog.setContentView(view)
            switchSheet = dialog
            switchRoot = view
            switchScanning = false
            view.findViewById<View>(R.id.switch_rescan).setOnClickListener {
                request(Request.ExitIpCandidates(rescan = true))
            }
            view.findViewById<View>(R.id.switch_cancel).setOnClickListener {
                request(Request.ExitIpCancelScan)
            }
            view.findViewById<SwitchMaterial>(R.id.switch_auto).setOnCheckedChangeListener { _, checked ->
                if (!switchUpdatingAuto) request(Request.ExitIpSetAuto(checked))
            }
            dialog.setOnDismissListener {
                switchSheet = null
                switchRoot = null
                switchScanning = false
            }
            // Show immediately with a short "scanning" placeholder; the candidates request fills it.
            view.findViewById<TextView>(R.id.switch_status).apply {
                text = context.getString(R.string.exit_ip_switch_scanning, 0, 0)
                isVisible = true
            }
            view.findViewById<TextView>(R.id.switch_host).text = shortHost(lastExitIpHome?.currentNodeHost.orEmpty())
            dialog.show()
        }
        request(Request.ExitIpCandidates(rescan = false))
    }

    fun dismissExitIpSwitchSheet() {
        val dialog = switchSheet
        switchSheet = null
        switchRoot = null
        switchScanning = false
        try {
            dialog?.dismiss()
        } catch (e: Exception) {
            // ignore
        }
    }

    suspend fun renderExitIpCandidates(view: ExitIpCandidatesView) {
        withContext(Dispatchers.Main) {
            val root = switchRoot ?: return@withContext
            switchScanning = view.scanning
            root.findViewById<TextView>(R.id.switch_host).text = shortHost(view.host)
            val status = root.findViewById<TextView>(R.id.switch_status)
            val list = root.findViewById<ViewGroup>(R.id.switch_list)
            val cancel = root.findViewById<View>(R.id.switch_cancel)
            val rescan = root.findViewById<View>(R.id.switch_rescan)
            rescan.isEnabled = !view.scanning
            cancel.isVisible = view.scanning
            val auto = root.findViewById<SwitchMaterial>(R.id.switch_auto)
            switchUpdatingAuto = true
            auto.isChecked = view.mode == EXIT_IP_MODE_AUTO
            switchUpdatingAuto = false

            list.removeAllViews()
            if (!view.scanning && view.ready) {
                for (item in view.candidates) {
                    val row = context.layoutInflater.inflate(R.layout.item_exit_ip_candidate, list, false)
                    row.findViewById<TextView>(R.id.candidate_ip).text = item.ip
                    val meta = ArrayList<String>()
                    item.delayMs?.let { meta.add(context.getString(R.string.exit_ip_delay_ms, it)) }
                    if (item.state.isNotEmpty()) meta.add(probeStateLabel(item.state))
                    row.findViewById<TextView>(R.id.candidate_meta).text = meta.joinToString(" · ")
                    row.findViewById<TextView>(R.id.candidate_check).text = if (item.pinned) "✓" else ""
                    // Only usable (verified ok + matching egress) unpinned candidates are selectable.
                    val selectable = !item.pinned && item.usable
                    row.alpha = if (item.pinned || item.usable) 1f else 0.5f
                    row.setOnClickListener {
                        if (selectable) {
                            request(Request.ExitIpPinCandidate(view.host, item.ip, item.delayMs))
                        }
                    }
                    list.addView(row)
                }
            }
            val statusText = when {
                view.scanning -> context.getString(R.string.exit_ip_switch_scanning, view.done, view.total)
                view.error.isNotBlank() -> view.error
                view.ready && view.candidates.isEmpty() -> context.getString(R.string.exit_ip_switch_no_candidates)
                else -> ""
            }
            status.text = statusText
            status.isVisible = statusText.isNotEmpty()
        }
    }

    // ---------------------------------------------------------------- main screen cards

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

    // ---------------------------------------------------------------- layout onClick helpers

    fun toggleStatus() = request(Request.ToggleStatus)
    fun openProxy() = request(Request.OpenProxy)
    fun openProfiles() = request(Request.OpenProfiles)
    fun openProviders() = request(Request.OpenProviders)
    fun openLogs() = request(Request.OpenLogs)
    fun openSettings() = request(Request.OpenSettings)
    fun openHelp() = request(Request.OpenHelp)
    fun openAbout() = request(Request.OpenAbout)

    init {
        binding.self = this

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)

        binding.exitIpNodeRow.setOnClickListener { request(Request.ExitIpPickNode) }
        binding.exitIpDetails.setOnClickListener { request(Request.OpenExitIpPage) }
        binding.exitIpTurnOn.setOnClickListener { request(Request.OpenExitIpPage) }
    }

    fun request(request: Request) {
        requests.trySend(request)
    }

    override fun onDestroy() {
        dismissExitIpSwitchSheet()
        val dialog = nodeDialog
        nodeDialog = null
        try {
            dialog?.dismiss()
        } catch (e: Exception) {
            // ignore
        }
    }
}
