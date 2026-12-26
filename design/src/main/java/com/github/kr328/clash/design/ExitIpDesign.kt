package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.core.view.isVisible
import com.github.kr328.clash.design.databinding.DesignExitIpBinding
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.exitip.EXIT_IP_DEFAULT_TIMEOUT_S
import com.github.kr328.clash.service.exitip.EXIT_IP_DEFAULT_WORKERS
import com.github.kr328.clash.service.exitip.EXIT_IP_EHENTAI_TARGET
import com.github.kr328.clash.service.exitip.EXIT_IP_MAX_TIMEOUT_S
import com.github.kr328.clash.service.exitip.EXIT_IP_MAX_WORKERS
import com.github.kr328.clash.service.exitip.EXIT_IP_MIN_TIMEOUT_S
import com.github.kr328.clash.service.exitip.ExitIpNodeView
import com.github.kr328.clash.service.exitip.ExitIpPinDisplayState
import com.github.kr328.clash.service.exitip.ExitIpPinView
import com.github.kr328.clash.service.exitip.ExitIpProbeState
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.ExitIpTargetInput
import com.github.kr328.clash.service.exitip.exitIpJobMatchesNode
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.service.exitip.exitIpPinDisplay
import com.github.kr328.clash.service.exitip.isValidHttpUrl
import com.github.kr328.clash.service.exitip.summarizeExitIpJob
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString

class ExitIpDesign(context: Context) : Design<ExitIpDesign.Request>(context) {
    sealed class Request {
        data class Scan(
            val node: String,
            val target: ExitIpTargetInput?,
            val timeoutSeconds: Int,
            val workers: Int
        ) : Request()

        object CancelScan : Request()
        data class Pin(val host: String, val ip: String) : Request()
        data class Unpin(val host: String) : Request()
        object UnpinAll : Request()
        object Refresh : Request()
    }

    private val binding = DesignExitIpBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var snapshot: ExitIpSnapshot = ExitIpSnapshot()
    private var renderedNodeNames: List<String> = emptyList()
    private var selectedNode: String = ""
    private var updatingNodeSpinner = false

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.targetSpinner.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_item,
            listOf(
                context.getString(R.string.exit_ip_target_ehentai),
                context.getString(R.string.exit_ip_target_custom),
            )
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        binding.targetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                binding.customTargetContainer.isVisible = position == 1
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                binding.customTargetContainer.isVisible = false
            }
        }
        binding.customTargetContainer.isVisible = false

        binding.nodeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingNodeSpinner) return
                val nodes = orderedNodes(snapshot)
                selectedNode = nodes.getOrNull(position)?.name ?: ""
                updateNodeHint()
                updateButtons()
                // Results/summary are per scanned node: refresh them immediately on node switch
                // so the previous node's results are not shown for the newly selected node.
                renderJob()
                renderResults()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

        binding.scanButton.setOnClickListener { requestScan() }
        binding.cancelButton.setOnClickListener { requests.trySend(Request.CancelScan) }
        binding.cancelButton.isEnabled = false
        binding.unpinAllButton.setOnClickListener { requests.trySend(Request.UnpinAll) }

        binding.timeoutInput.setText(EXIT_IP_DEFAULT_TIMEOUT_S.toString())
        binding.workersInput.setText(EXIT_IP_DEFAULT_WORKERS.toString())
    }

    private fun orderedNodes(snapshot: ExitIpSnapshot): List<ExitIpNodeView> {
        val domain = snapshot.nodes.filter { it.host.isNotEmpty() }
        val plain = snapshot.nodes.filter { it.host.isEmpty() }
        return domain + plain
    }

    private fun nodeLabel(node: ExitIpNodeView): String {
        return if (node.host.isEmpty()) {
            context.getString(R.string.exit_ip_node_item_ip, node.name)
        } else {
            node.name
        }
    }

    suspend fun applyResult(json: String): ExitIpSnapshot? {
        val result = try {
            exitIpJson.decodeFromString<ExitIpResult>(json)
        } catch (e: Exception) {
            showToast(e.message ?: "Invalid response", ToastDuration.Long)
            return null
        }
        result.snapshot?.let { render(it) }
        if (!result.ok) {
            showToast(
                result.error.ifBlank { context.getString(R.string.exit_ip_request_failed) },
                ToastDuration.Long
            )
        }
        return result.snapshot
    }

    fun render(next: ExitIpSnapshot) {
        snapshot = next

        renderNodes()
        renderJob()
        renderResults()
        renderPins()
    }

    private fun renderNodes() {
        val nodes = orderedNodes(snapshot)
        val names = nodes.map { it.name }
        if (names != renderedNodeNames) {
            renderedNodeNames = names
            updatingNodeSpinner = true
            binding.nodeSpinner.adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                nodes.map { nodeLabel(it) }
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            val wanted = when {
                names.contains(selectedNode) -> selectedNode
                names.contains(snapshot.defaultNode) -> snapshot.defaultNode
                else -> names.firstOrNull() ?: ""
            }
            val index = names.indexOf(wanted).coerceAtLeast(0)
            if (names.isNotEmpty()) binding.nodeSpinner.setSelection(index)
            selectedNode = names.getOrNull(index) ?: ""
            updatingNodeSpinner = false
        } else if (selectedNode.isEmpty() && nodes.isNotEmpty()) {
            val wanted = if (names.contains(snapshot.defaultNode)) snapshot.defaultNode else names.first()
            selectedNode = wanted
            updatingNodeSpinner = true
            binding.nodeSpinner.setSelection(names.indexOf(wanted).coerceAtLeast(0))
            updatingNodeSpinner = false
        }
        updateNodeHint()
        updateButtons()
    }

    private fun updateNodeHint() {
        val node = snapshot.nodes.firstOrNull { it.name == selectedNode }
        binding.nodeHint.text = when {
            node == null -> ""
            node.host.isEmpty() -> context.getString(R.string.exit_ip_node_hint_ip, node.server.ifEmpty { "?" })
            else -> context.getString(R.string.exit_ip_node_hint_domain, node.host)
        }
    }

    private fun updateButtons() {
        val scanning = snapshot.job.state == "running"
        binding.scanButton.isEnabled = !scanning && selectedNode.isNotEmpty()
        binding.cancelButton.isVisible = scanning
        binding.cancelButton.isEnabled = scanning
        binding.unpinAllButton.isEnabled = !scanning && snapshot.pins.isNotEmpty()
    }

    private fun renderJob() {
        val job = snapshot.job
        val scanning = job.state == "running"
        val matches = exitIpJobMatchesNode(job, selectedNode)
        binding.jobStatus.text = when {
            scanning && job.total == 0 -> context.getString(R.string.exit_ip_scanning_pool)
            scanning -> context.getString(R.string.exit_ip_scanning, job.done, job.total)
            // The last scan belongs to another node: hide its summary so switching nodes never
            // looks like the stale results/summary describe the newly selected node.
            !matches -> ""
            job.state == "error" -> context.getString(R.string.exit_ip_scan_error, job.error)
            job.state == "done" && job.cancelled -> {
                val s = summarizeExitIpJob(job)
                context.getString(R.string.exit_ip_cancelled, s.ok, s.banned, s.blocked, s.timeout, s.failed)
            }
            job.state == "done" -> {
                val s = summarizeExitIpJob(job)
                context.getString(R.string.exit_ip_done, s.ok, s.banned, s.blocked, s.timeout, s.failed)
            }
            else -> ""
        }
    }

    private fun stateLabel(state: ExitIpProbeState): String = when (state) {
        ExitIpProbeState.Pending -> context.getString(R.string.exit_ip_state_pending)
        ExitIpProbeState.Ok -> context.getString(R.string.exit_ip_state_ok)
        ExitIpProbeState.Banned -> context.getString(R.string.exit_ip_state_banned)
        ExitIpProbeState.Blocked -> context.getString(R.string.exit_ip_state_blocked)
        ExitIpProbeState.Timeout -> context.getString(R.string.exit_ip_state_timeout)
        ExitIpProbeState.Failed -> context.getString(R.string.exit_ip_state_failed)
    }

    private fun renderResults() {
        val job = snapshot.job
        val scanning = job.state == "running"
        val matches = exitIpJobMatchesNode(job, selectedNode)
        binding.resultsContainer.removeAllViews()
        if (!matches) {
            // Results are per scanned node: hide stale rows (and their PIN buttons) after the
            // node dropdown changes, until the selected node is scanned.
            binding.resultsEmpty.isVisible = true
            binding.resultsEmpty.setText(
                if (job.pool.isNotEmpty()) R.string.exit_ip_results_other_node else R.string.exit_ip_no_results
            )
            return
        }
        binding.resultsEmpty.isVisible = job.pool.isEmpty()
        binding.resultsEmpty.setText(R.string.exit_ip_no_results)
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
                if (result.error.isNotBlank()) parts.add(result.error)
                if (result.detail.isNotBlank()) parts.add(result.detail)
                stateView.text = parts.joinToString(" · ")

                val isPinned = job.host.isNotEmpty() && pinned.contains(job.host to ip)
                if (isPinned) {
                    pinButton.setText(R.string.exit_ip_pinned)
                    pinButton.isEnabled = false
                } else {
                    pinButton.setText(R.string.exit_ip_pin)
                    pinButton.isEnabled = !scanning && job.host.isNotEmpty()
                    pinButton.setOnClickListener {
                        if (job.host.isNotEmpty()) requests.trySend(Request.Pin(job.host, ip))
                    }
                }
            }
            binding.resultsContainer.addView(row)
        }
    }

    private fun pinStatusText(pin: ExitIpPinView): String {
        val status = when (exitIpPinDisplay(pin.active, snapshot.kernelLoaded)) {
            ExitIpPinDisplayState.Active -> context.getString(R.string.exit_ip_pin_active, pin.egressIp)
            ExitIpPinDisplayState.Inactive -> if (pin.egressIp.isNotEmpty()) {
                context.getString(R.string.exit_ip_pin_inactive, pin.egressIp)
            } else {
                context.getString(R.string.exit_ip_pin_inactive_failed)
            }
            ExitIpPinDisplayState.Unverified -> context.getString(R.string.exit_ip_pin_unverified)
            ExitIpPinDisplayState.UnverifiedKernelStopped ->
                context.getString(R.string.exit_ip_pin_unverified_stopped)
        }
        val usedBy = if (pin.usedBy.isNotEmpty()) {
            context.getString(R.string.exit_ip_pin_used_by, pin.usedBy.joinToString(", "))
        } else {
            null
        }
        return listOfNotNull(status, usedBy).joinToString(" · ")
    }

    private fun renderPins() {
        val pins = snapshot.pins
        val scanning = snapshot.job.state == "running"
        binding.pinsEmpty.isVisible = pins.isEmpty()
        binding.unpinAllButton.isVisible = pins.isNotEmpty()
        binding.unpinAllButton.isEnabled = !scanning && pins.isNotEmpty()
        binding.pinsContainer.removeAllViews()

        for (pin in pins) {
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_pin, binding.pinsContainer, false)
            row.findViewById<TextView>(R.id.pin_host).text = pin.host
            row.findViewById<TextView>(R.id.pin_ip).text = pin.ip
            row.findViewById<TextView>(R.id.pin_status).text = pinStatusText(pin)
            val unpinButton = row.findViewById<MaterialButton>(R.id.pin_unpin_button)
            unpinButton.isEnabled = !scanning
            unpinButton.setOnClickListener { requests.trySend(Request.Unpin(pin.host)) }
            binding.pinsContainer.addView(row)
        }
    }

    private fun requestScan() {
        val node = selectedNode
        if (node.isEmpty()) return
        val timeout = binding.timeoutInput.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(EXIT_IP_MIN_TIMEOUT_S, EXIT_IP_MAX_TIMEOUT_S) ?: EXIT_IP_DEFAULT_TIMEOUT_S
        val workers = binding.workersInput.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(1, EXIT_IP_MAX_WORKERS) ?: EXIT_IP_DEFAULT_WORKERS
        binding.timeoutInput.setText(timeout.toString())
        binding.workersInput.setText(workers.toString())
        val target = if (binding.targetSpinner.selectedItemPosition == 1) {
            val url = binding.customUrlInput.text?.toString()?.trim().orEmpty()
            if (!isValidHttpUrl(url)) {
                launch { showToast(R.string.exit_ip_invalid_url, ToastDuration.Long) }
                return
            }
            ExitIpTargetInput(
                url = url,
                bannedKeywords = splitKeywords(binding.customBannedInput.text?.toString()),
                okKeywords = splitKeywords(binding.customOkInput.text?.toString()),
            )
        } else {
            ExitIpTargetInput(url = EXIT_IP_EHENTAI_TARGET.url)
        }
        requests.trySend(Request.Scan(node, target, timeout, workers))
    }

    private fun splitKeywords(text: String?): List<String> {
        return text.orEmpty()
            .split(',', '，', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }
}
