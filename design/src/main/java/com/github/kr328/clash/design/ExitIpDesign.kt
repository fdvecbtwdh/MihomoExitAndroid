package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.TextView
import androidx.core.view.isVisible
import com.github.kr328.clash.design.databinding.DesignExitIpBinding
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.exitip.EXIT_IP_EHENTAI_TARGET
import com.github.kr328.clash.service.exitip.EXIT_IP_GENERIC_TARGET
import com.github.kr328.clash.service.exitip.EXIT_IP_HANIME1_TARGET
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_AUTO
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_MANUAL
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_OFF
import com.github.kr328.clash.service.exitip.ExitIpNodeView
import com.github.kr328.clash.service.exitip.ExitIpPinDisplayState
import com.github.kr328.clash.service.exitip.ExitIpPinView
import com.github.kr328.clash.service.exitip.ExitIpProbeResult
import com.github.kr328.clash.service.exitip.ExitIpProbeState
import com.github.kr328.clash.service.exitip.ExitIpProbeTarget
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.ExitIpTargetInput
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.service.exitip.exitIpJobMatchesNode
import com.github.kr328.clash.service.exitip.exitIpPinDisplay
import com.github.kr328.clash.service.exitip.exitIpPresetToTargetInput
import com.github.kr328.clash.service.exitip.exitIpTargetToInput
import com.github.kr328.clash.service.exitip.groupExitIpNodesByHost
import com.github.kr328.clash.service.exitip.isExitIpResultUsable
import com.github.kr328.clash.service.exitip.summarizeExitIpJob
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Exit IP" page (Settings -> Exit IP): the single, compact page modelled after the Windows client:
 * node / target pickers, scan, results table, pinned list, auto mode (interval / patrol / scan all),
 * plus a collapsible enabled-domains list. Target / preset editing lives in ExitIpTargetsActivity.
 */
class ExitIpDesign(context: Context) : Design<ExitIpDesign.Request>(context) {
    sealed class Request {
        /** node == null -> scan all enabled domains and auto-pin the lowest-latency IP. */
        data class Scan(val node: String?) : Request()
        object CancelScan : Request()
        data class Pin(
            val host: String,
            val ip: String,
            val target: ExitIpTargetInput?,
            val delayMs: Long?,
        ) : Request()
        data class Unpin(val host: String) : Request()
        object UnpinAll : Request()
        object Refresh : Request()
        object CancelAutoScan : Request()
        data class SetMode(val mode: String?, val intervalMinutes: Int?) : Request()
        data class SetTarget(val target: ExitIpTargetInput) : Request()
        data class SetEnabledHosts(val hosts: List<String>) : Request()
        object PatrolNow : Request()
        object OpenTargets : Request()
    }

    private val binding = DesignExitIpBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var snapshot: ExitIpSnapshot = ExitIpSnapshot()

    private var updatingModeSpinner = false
    private var updatingNodeSpinner = false
    private var updatingTargetSpinner = false
    private var updatingAutoSwitch = false

    private var renderedNodeKeys: List<String> = emptyList()
    private var renderedNodeLabels: List<String> = emptyList()
    private var selectedNode: String = ""
    private var nodeInitialized = false

    private var renderedTargetKeys: List<String> = emptyList()
    private var renderedTargetLabels: List<String> = emptyList()
    private var selectedTargetKey: String = KEY_GENERIC

    private var enabledExpanded = false
    private var pendingEnabledHosts: List<String>? = null
    private var renderedHostKeys: List<String> = emptyList()
    private var renderedHostContent: List<String> = emptyList()
    private var renderedHostRows: List<Pair<String, CheckBox>> = emptyList()
    private var updatingHostChecks = false

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        // Mode
        binding.modeSpinner.adapter = ArrayAdapter(
            context, android.R.layout.simple_spinner_item,
            listOf(
                context.getString(R.string.exit_ip_mode_manual),
                context.getString(R.string.exit_ip_mode_auto),
                context.getString(R.string.exit_ip_mode_off),
            )
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        binding.modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingModeSpinner) return
                val mode = MODE_KEYS.getOrNull(position) ?: return
                if (mode == snapshot.mode) return
                requests.trySend(Request.SetMode(mode = mode, intervalMinutes = null))
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

        // Node
        binding.nodeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingNodeSpinner) return
                selectedNode = renderedNodeKeys.getOrNull(position) ?: ""
                renderJob()
                renderResults()
                updateButtons()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

        // Target
        binding.targetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingTargetSpinner) return
                val key = renderedTargetKeys.getOrNull(position) ?: return
                if (key == selectedTargetKey) return
                selectedTargetKey = key
                targetInputForKey(key)?.let { requests.trySend(Request.SetTarget(it)) }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

        binding.targetManageButton.setOnClickListener { requests.trySend(Request.OpenTargets) }
        binding.scanButton.setOnClickListener { requestScan() }
        binding.cancelButton.setOnClickListener { requests.trySend(Request.CancelScan) }
        binding.cancelButton.isVisible = false
        binding.unpinAllButton.setOnClickListener { requests.trySend(Request.UnpinAll) }
        binding.autoScanButton.setOnClickListener { requests.trySend(Request.Scan(node = null)) }
        binding.autoCancelButton.setOnClickListener { requests.trySend(Request.CancelAutoScan) }
        binding.patrolNowButton.setOnClickListener {
            if (snapshot.mode == EXIT_IP_MODE_AUTO) requests.trySend(Request.PatrolNow)
        }
        binding.autoEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (!updatingAutoSwitch) {
                requests.trySend(Request.SetMode(mode = if (checked) EXIT_IP_MODE_AUTO else EXIT_IP_MODE_MANUAL, intervalMinutes = null))
            }
        }
        binding.intervalSaveButton.setOnClickListener {
            val raw = binding.intervalInput.text?.toString()?.trim()?.toIntOrNull()
            val minutes = (raw ?: snapshot.auto.intervalMinutes).coerceIn(1, 60)
            binding.intervalInput.setText(minutes.toString())
            requests.trySend(Request.SetMode(mode = null, intervalMinutes = minutes))
        }
        binding.intervalInput.setText(snapshot.auto.intervalMinutes.toString())

        // Enabled domains (collapsible)
        binding.enabledHeader.setOnClickListener {
            enabledExpanded = !enabledExpanded
            renderEnabled()
        }
        binding.enabledSelectAll.setOnClickListener { setEnabledForAll(true) }
        binding.enabledSelectNone.setOnClickListener { setEnabledForAll(false) }
    }

    suspend fun applyResult(json: String): ExitIpSnapshot? {
        val result = try {
            exitIpJson.decodeFromString<ExitIpResult>(json)
        } catch (e: Exception) {
            pendingEnabledHosts = null
            showToast(e.message ?: "Invalid response", ToastDuration.Long)
            return null
        }
        if (!result.ok) pendingEnabledHosts = null
        result.snapshot?.let { render(it) }
        if (!result.ok) {
            showToast(result.error.ifBlank { context.getString(R.string.exit_ip_request_failed) }, ToastDuration.Short)
        }
        return result.snapshot
    }

    fun render(next: ExitIpSnapshot) {
        snapshot = next
        if (pendingEnabledHosts != null && next.enabledHosts == pendingEnabledHosts) {
            pendingEnabledHosts = null
        }
        renderMode()
        renderNodes()
        renderTargets()
        renderJob()
        renderResults()
        renderAuto()
        renderPins()
        renderEnabled()
        updateButtons()
    }

    // ---------------------------------------------------------------- mode

    private fun renderMode() {
        val mode = snapshot.mode
        val index = MODE_KEYS.indexOf(mode).coerceAtLeast(0)
        if (binding.modeSpinner.selectedItemPosition != index) {
            updatingModeSpinner = true
            binding.modeSpinner.setSelection(index)
            updatingModeSpinner = false
        }
        val wanted = snapshot.mode == EXIT_IP_MODE_AUTO
        if (binding.autoEnabledSwitch.isChecked != wanted) {
            updatingAutoSwitch = true
            binding.autoEnabledSwitch.isChecked = wanted
            updatingAutoSwitch = false
        }
        binding.autoEnabledSwitch.isEnabled = snapshot.mode != EXIT_IP_MODE_OFF
        if (!binding.intervalInput.hasFocus()) {
            val text = snapshot.auto.intervalMinutes.toString()
            if (binding.intervalInput.text?.toString() != text) binding.intervalInput.setText(text)
        }
    }

    // ---------------------------------------------------------------- node

    private fun orderedNodes(snapshot: ExitIpSnapshot): List<ExitIpNodeView> {
        val domain = snapshot.nodes.filter { it.host.isNotEmpty() }
        val plain = snapshot.nodes.filter { it.host.isEmpty() }
        return domain + plain
    }

    private fun renderNodes() {
        val nodes = orderedNodes(snapshot)
        val keys = listOf("") + nodes.map { it.name }
        val labels = listOf(context.getString(R.string.exit_ip_all)) + nodes.map { it.name }
        if (keys != renderedNodeKeys || labels != renderedNodeLabels) {
            renderedNodeKeys = keys
            renderedNodeLabels = labels
            updatingNodeSpinner = true
            binding.nodeSpinner.adapter = ArrayAdapter(
                context, android.R.layout.simple_spinner_item, labels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            // First render with nodes: default to the main selector group's node (not "All").
            val wanted = when {
                !nodeInitialized && keys.size > 1 && keys.contains(snapshot.defaultNode) -> snapshot.defaultNode
                keys.contains(selectedNode) -> selectedNode
                keys.contains(snapshot.defaultNode) -> snapshot.defaultNode
                else -> ""
            }
            if (keys.size > 1) nodeInitialized = true
            binding.nodeSpinner.setSelection(keys.indexOf(wanted).coerceAtLeast(0))
            selectedNode = wanted
            updatingNodeSpinner = false
        } else if (!keys.contains(selectedNode)) {
            selectedNode = ""
            updatingNodeSpinner = true
            binding.nodeSpinner.setSelection(0)
            updatingNodeSpinner = false
        }
    }

    // ---------------------------------------------------------------- target

    private fun keyForTarget(target: ExitIpProbeTarget): String {
        val id = target.id.trim().lowercase()
        if (id == EXIT_IP_EHENTAI_TARGET.id && target.url == EXIT_IP_EHENTAI_TARGET.url) return KEY_EHENTAI
        if (id == EXIT_IP_HANIME1_TARGET.id && target.url == EXIT_IP_HANIME1_TARGET.url) return KEY_HANIME1
        if (id == EXIT_IP_GENERIC_TARGET.id) return KEY_GENERIC
        snapshot.presets.firstOrNull { it.url == target.url && it.name == target.name }?.let { return "p:${it.id}" }
        snapshot.presets.firstOrNull { it.url == target.url }?.let { return "p:${it.id}" }
        return KEY_CUSTOM
    }

    private fun targetInputForKey(key: String): ExitIpTargetInput? = when (key) {
        KEY_EHENTAI -> ExitIpTargetInput(id = EXIT_IP_EHENTAI_TARGET.id, url = EXIT_IP_EHENTAI_TARGET.url)
        KEY_HANIME1 -> ExitIpTargetInput(id = EXIT_IP_HANIME1_TARGET.id, url = EXIT_IP_HANIME1_TARGET.url)
        KEY_GENERIC -> ExitIpTargetInput(id = EXIT_IP_GENERIC_TARGET.id, url = EXIT_IP_GENERIC_TARGET.url)
        else -> snapshot.presets.firstOrNull { key == "p:${it.id}" }?.let { exitIpPresetToTargetInput(it) }
    }

    private fun renderTargets() {
        val effective = snapshot.target ?: EXIT_IP_GENERIC_TARGET
        val selectedKey = keyForTarget(effective)
        selectedTargetKey = selectedKey
        val keys = ArrayList<String>()
        val labels = ArrayList<String>()
        keys.add(KEY_EHENTAI); labels.add(context.getString(R.string.exit_ip_target_ehentai))
        keys.add(KEY_HANIME1); labels.add(context.getString(R.string.exit_ip_target_hanime1))
        keys.add(KEY_GENERIC); labels.add(context.getString(R.string.exit_ip_target_generic))
        for (preset in snapshot.presets) {
            keys.add("p:${preset.id}")
            labels.add(preset.name)
        }
        if (selectedKey == KEY_CUSTOM) {
            keys.add(KEY_CUSTOM)
            labels.add(if (effective.name.isNotBlank()) effective.name else context.getString(R.string.exit_ip_target_custom))
        }
        if (keys != renderedTargetKeys || labels != renderedTargetLabels) {
            renderedTargetKeys = keys
            renderedTargetLabels = labels
            updatingTargetSpinner = true
            binding.targetSpinner.adapter = ArrayAdapter(
                context, android.R.layout.simple_spinner_item, labels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            binding.targetSpinner.setSelection(keys.indexOf(selectedKey).coerceAtLeast(0))
            updatingTargetSpinner = false
        } else {
            val at = binding.targetSpinner.selectedItemPosition
            if (renderedTargetKeys.getOrNull(at) != selectedKey) {
                updatingTargetSpinner = true
                binding.targetSpinner.setSelection(keys.indexOf(selectedKey).coerceAtLeast(0))
                updatingTargetSpinner = false
            }
        }
    }

    // ---------------------------------------------------------------- scan / results

    private fun scanning(): Boolean = snapshot.job.state == "running"

    private fun autoScanning(): Boolean = snapshot.autoJob.state == "running"

    private fun requestScan() {
        if (selectedNode.isEmpty()) {
            requests.trySend(Request.Scan(node = null))
        } else {
            requests.trySend(Request.Scan(node = selectedNode))
        }
    }

    private fun updateButtons() {
        val scanning = scanning()
        val autoScanning = autoScanning()
        val patrol = snapshot.patrol.running
        val busy = scanning || autoScanning || patrol
        binding.scanButton.isEnabled = !busy && snapshot.mode != EXIT_IP_MODE_OFF
        binding.cancelButton.isVisible = scanning
        binding.cancelButton.isEnabled = scanning
        binding.unpinAllButton.isVisible = snapshot.pins.isNotEmpty()
        binding.unpinAllButton.isEnabled = !busy && snapshot.pins.isNotEmpty()
        binding.autoScanButton.isEnabled = snapshot.mode != EXIT_IP_MODE_OFF && !busy
        binding.autoCancelButton.isVisible = autoScanning
        binding.autoCancelButton.isEnabled = autoScanning
        binding.patrolNowButton.isEnabled = snapshot.mode == EXIT_IP_MODE_AUTO && !busy
        binding.intervalSaveButton.isEnabled = !autoScanning
    }

    private fun renderJob() {
        val job = snapshot.job
        val scanning = job.state == "running"
        val matches = job.state != "idle" && exitIpJobMatchesNode(job, selectedNode)
        binding.jobStatus.text = when {
            scanning && job.total == 0 -> context.getString(R.string.exit_ip_scanning_pool)
            scanning -> context.getString(R.string.exit_ip_scanning, job.done, job.total)
            job.state == "error" && (matches || selectedNode.isEmpty()) ->
                context.getString(R.string.exit_ip_scan_error, job.error)
            job.state == "done" && job.cancelled && matches -> context.getString(R.string.exit_ip_cancelled)
            job.state == "done" && matches -> {
                val s = summarizeExitIpJob(job)
                context.getString(R.string.exit_ip_scan_done, s.ok, s.banned, s.blocked, s.timeout, s.failed)
            }
            else -> ""
        }
    }

    private fun stateLabel(state: ExitIpProbeState): String = context.getString(
        when (state) {
            ExitIpProbeState.Pending -> R.string.exit_ip_state_pending
            ExitIpProbeState.Ok -> R.string.exit_ip_state_ok
            ExitIpProbeState.Banned -> R.string.exit_ip_state_banned
            ExitIpProbeState.Blocked -> R.string.exit_ip_state_blocked
            ExitIpProbeState.Timeout -> R.string.exit_ip_state_timeout
            ExitIpProbeState.Failed -> R.string.exit_ip_state_failed
        }
    )

    private fun renderResults() {
        val job = snapshot.job
        val matches = job.state != "idle" && exitIpJobMatchesNode(job, selectedNode)
        binding.resultsContainer.removeAllViews()
        binding.resultsEmpty.isVisible = !matches || job.pool.isEmpty()
        if (!matches) return
        val pinned = snapshot.pins.map { it.host to it.ip }.toSet()
        for (ip in job.pool) {
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_result, binding.resultsContainer, false)
            val result = job.results[ip]
            row.findViewById<TextView>(R.id.result_ip).text = ip
            val egressView = row.findViewById<TextView>(R.id.result_egress)
            val stateView = row.findViewById<TextView>(R.id.result_state)
            val pinButton = row.findViewById<MaterialButton>(R.id.result_pin_button)

            if (result == null || result.state == ExitIpProbeState.Pending) {
                egressView.text = context.getString(R.string.exit_ip_state_pending)
                stateView.text = ""
                pinButton.isEnabled = false
            } else {
                egressView.text = when {
                    result.egressIp.isEmpty() -> context.getString(R.string.exit_ip_egress_failed)
                    result.egressOk -> context.getString(R.string.exit_ip_egress_ok)
                    else -> context.getString(R.string.exit_ip_egress_mismatch, result.egressIp)
                }
                val parts = ArrayList<String>()
                parts.add(stateLabel(result.state))
                result.delayMs?.let { parts.add(context.getString(R.string.exit_ip_delay_ms, it)) }
                stateView.text = parts.joinToString(" · ")

                val isPinned = job.host.isNotEmpty() && pinned.contains(job.host to ip)
                if (isPinned) {
                    pinButton.setText(R.string.exit_ip_pinned)
                    pinButton.isEnabled = false
                } else {
                    pinButton.setText(R.string.exit_ip_pin)
                    pinButton.isEnabled = !isIpJobRunning() && job.host.isNotEmpty() &&
                        snapshot.mode != EXIT_IP_MODE_OFF
                    pinButton.setOnClickListener {
                        if (job.host.isNotEmpty()) {
                            requests.trySend(Request.Pin(job.host, ip, job.target.toTargetInput(), result.delayMs))
                        }
                    }
                }
            }
            binding.resultsContainer.addView(row)
        }
    }

    private fun isIpJobRunning(): Boolean = scanning() || autoScanning() || snapshot.patrol.running

    // ---------------------------------------------------------------- auto

    private fun renderAuto() {
        val mode = snapshot.mode
        val job = snapshot.autoJob
        val scanningAuto = job.state == "running"
        val lines = ArrayList<String>()
        when {
            scanningAuto -> lines.add(context.getString(R.string.exit_ip_scanning, job.done, job.total))
            job.state == "done" && job.cancelled -> lines.add(context.getString(R.string.exit_ip_cancelled))
            job.state == "done" -> lines.add(
                context.getString(R.string.exit_ip_auto_done, job.done, job.total, job.pinnedCount)
            )
            job.state == "error" -> lines.add(context.getString(R.string.exit_ip_scan_error, job.error))
        }
        if (mode == EXIT_IP_MODE_AUTO) {
            val parts = ArrayList<String>()
            if (snapshot.patrol.running) parts.add(context.getString(R.string.exit_ip_patrol_running))
            if (snapshot.auto.lastRunAt > 0) {
                parts.add(context.getString(R.string.exit_ip_last, timeFormat.format(Date(snapshot.auto.lastRunAt))))
            }
            if (snapshot.patrol.nextRunAt > 0) {
                parts.add(context.getString(R.string.exit_ip_next, timeFormat.format(Date(snapshot.patrol.nextRunAt))))
            }
            if (parts.isNotEmpty()) lines.add(parts.joinToString(" · "))
        }
        binding.autoStatus.text = lines.joinToString("\n")
    }

    // ---------------------------------------------------------------- pins

    private fun shortHost(host: String): String = host.substringBefore('.')

    private fun pinStatusShort(pin: ExitIpPinView): String = context.getString(
        when {
            !pin.enabled -> R.string.exit_ip_pin_disabled
            pin.status == "no-usable" -> R.string.exit_ip_pin_no_usable
            else -> when (exitIpPinDisplay(pin.active, snapshot.kernelLoaded)) {
                ExitIpPinDisplayState.Active -> R.string.exit_ip_pin_active
                ExitIpPinDisplayState.Inactive -> R.string.exit_ip_pin_inactive
                ExitIpPinDisplayState.Unverified -> R.string.exit_ip_pin_unverified
                ExitIpPinDisplayState.UnverifiedKernelStopped -> R.string.exit_ip_pin_unverified_stopped
            }
        }
    )

    private fun pinMetaShort(pin: ExitIpPinView): String {
        val parts = ArrayList<String>()
        parts.add(
            context.getString(if (pin.source == "auto") R.string.exit_ip_source_auto else R.string.exit_ip_source_manual)
        )
        pin.delayMs?.let { parts.add(context.getString(R.string.exit_ip_delay_ms, it)) }
        if (pin.lastCheckAt > 0) parts.add(timeFormat.format(Date(pin.lastCheckAt)))
        return parts.joinToString(" · ")
    }

    private fun renderPins() {
        val pins = snapshot.pins
        val busy = isIpJobRunning()
        binding.pinsEmpty.isVisible = pins.isEmpty()
        binding.pinsContainer.removeAllViews()
        for (pin in pins) {
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_pin, binding.pinsContainer, false)
            row.findViewById<TextView>(R.id.pin_ip).text = pin.ip
            row.findViewById<TextView>(R.id.pin_host).text = shortHost(pin.host)
            row.findViewById<TextView>(R.id.pin_status).text = pinStatusShort(pin)
            row.findViewById<TextView>(R.id.pin_meta).text = pinMetaShort(pin)
            val unpinButton = row.findViewById<MaterialButton>(R.id.pin_unpin_button)
            unpinButton.isEnabled = !busy
            unpinButton.setOnClickListener { requests.trySend(Request.Unpin(pin.host)) }
            binding.pinsContainer.addView(row)
        }
    }

    // ---------------------------------------------------------------- enabled domains (collapsible)

    private fun configHosts(): List<Pair<String, List<String>>> = groupExitIpNodesByHost(snapshot.nodes)

    private fun currentEnabledHosts(): List<String> = pendingEnabledHosts ?: snapshot.enabledHosts

    private fun renderEnabled() {
        val all = configHosts()
        val enabledSet = currentEnabledHosts().toSet()
        val enabledInConfig = all.count { it.first in enabledSet }
        binding.enabledTitle.text = context.getString(R.string.exit_ip_enabled_hosts, enabledInConfig, all.size)
        binding.enabledArrow.text = if (enabledExpanded) "▾" else "▸"
        binding.enabledContainer.isVisible = enabledExpanded
        if (!enabledExpanded) return

        val content = all.map { (host, names) ->
            val title = if (names.size > 1) names.joinToString(", ") else names.firstOrNull().orEmpty().ifEmpty { host }
            val pin = snapshot.pins.firstOrNull { it.host == host }
            val subtitle = if (pin != null) "$host · ${pin.ip}" else host
            "$title\u0000$subtitle"
        }
        val keys = all.map { it.first }
        if (keys == renderedHostKeys && content == renderedHostContent) {
            updatingHostChecks = true
            for ((host, check) in renderedHostRows) {
                val wanted = host in enabledSet
                if (check.isChecked != wanted) check.isChecked = wanted
            }
            updatingHostChecks = false
            return
        }
        renderedHostKeys = keys
        renderedHostContent = content
        binding.enabledList.removeAllViews()
        binding.enabledEmpty.isVisible = all.isEmpty()
        val rows = ArrayList<Pair<String, CheckBox>>()
        for (index in all.indices) {
            val host = all[index].first
            val text = content[index]
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_setting_host, binding.enabledList, false)
            val check = row.findViewById<CheckBox>(R.id.host_check)
            row.findViewById<TextView>(R.id.host_title).text = text.substringBefore('\u0000')
            row.findViewById<TextView>(R.id.host_subtitle).text = text.substringAfter('\u0000')
            updatingHostChecks = true
            check.isChecked = host in enabledSet
            updatingHostChecks = false
            check.setOnCheckedChangeListener { _, checked ->
                if (!updatingHostChecks) onHostToggled(host, checked)
            }
            row.setOnClickListener { check.toggle() }
            binding.enabledList.addView(row)
            rows.add(host to check)
        }
        renderedHostRows = rows
    }

    private fun submitEnabledHosts(next: List<String>) {
        if (next == currentEnabledHosts()) return
        pendingEnabledHosts = next
        renderEnabled()
        requests.trySend(Request.SetEnabledHosts(next))
    }

    private fun onHostToggled(host: String, checked: Boolean) {
        val next = LinkedHashSet(currentEnabledHosts())
        if (checked) next.add(host) else next.remove(host)
        submitEnabledHosts(next.toList())
    }

    private fun setEnabledForAll(enabled: Boolean) {
        val hosts = configHosts().map { it.first }
        if (hosts.isEmpty()) return
        val next = LinkedHashSet(currentEnabledHosts())
        if (enabled) next.addAll(hosts) else next.removeAll(hosts.toSet())
        submitEnabledHosts(next.toList())
    }

    private fun ExitIpProbeTarget.toTargetInput(): ExitIpTargetInput = exitIpTargetToInput(this)

    companion object {
        private const val KEY_EHENTAI = "b:e-hentai"
        private const val KEY_HANIME1 = "b:hanime1"
        private const val KEY_GENERIC = "b:generic"
        private const val KEY_CUSTOM = "c:current"
        private val MODE_KEYS = listOf(EXIT_IP_MODE_MANUAL, EXIT_IP_MODE_AUTO, EXIT_IP_MODE_OFF)
    }
}
