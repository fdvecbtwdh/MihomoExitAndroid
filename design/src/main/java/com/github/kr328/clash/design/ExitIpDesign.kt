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
import com.github.kr328.clash.service.exitip.EXIT_IP_GENERIC_TARGET
import com.github.kr328.clash.service.exitip.EXIT_IP_HANIME1_TARGET
import com.github.kr328.clash.service.exitip.EXIT_IP_MAX_TIMEOUT_S
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_AUTO
import com.github.kr328.clash.service.exitip.EXIT_IP_MODE_OFF
import com.github.kr328.clash.service.exitip.EXIT_IP_MAX_WORKERS
import com.github.kr328.clash.service.exitip.EXIT_IP_MIN_TIMEOUT_S
import com.github.kr328.clash.service.exitip.ExitIpAutoDomainResult
import com.github.kr328.clash.service.exitip.ExitIpCustomPreset
import com.github.kr328.clash.service.exitip.ExitIpNodeView
import com.github.kr328.clash.service.exitip.ExitIpPinDisplayState
import com.github.kr328.clash.service.exitip.ExitIpPinView
import com.github.kr328.clash.service.exitip.ExitIpPresetInput
import com.github.kr328.clash.service.exitip.ExitIpProbeResult
import com.github.kr328.clash.service.exitip.ExitIpProbeState
import com.github.kr328.clash.service.exitip.ExitIpProbeTarget
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.ExitIpTargetInput
import com.github.kr328.clash.service.exitip.ExitIpTargetInspectResult
import com.github.kr328.clash.service.exitip.exitIpJobMatchesNode
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.service.exitip.exitIpPinDisplay
import com.github.kr328.clash.service.exitip.exitIpPresetToTargetInput
import com.github.kr328.clash.service.exitip.isExitIpResultUsable
import com.github.kr328.clash.service.exitip.isValidHttpUrl
import com.github.kr328.clash.service.exitip.summarizeExitIpJob
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ExitIpDesign(context: Context) : Design<ExitIpDesign.Request>(context) {
    sealed class Request {
        data class Scan(
            val node: String,
            val target: ExitIpTargetInput?,
            val timeoutSeconds: Int,
            val workers: Int
        ) : Request()

        object CancelScan : Request()
        data class Pin(
            val host: String,
            val ip: String,
            val target: ExitIpTargetInput?,
            val delayMs: Long?
        ) : Request()
        data class Unpin(val host: String) : Request()
        object UnpinAll : Request()
        object Refresh : Request()

        data class ScanAll(
            val target: ExitIpTargetInput?,
            val timeoutSeconds: Int,
            val workers: Int
        ) : Request()
        object CancelAutoScan : Request()
        data class SetAuto(val enabled: Boolean?, val intervalMinutes: Int?) : Request()
        object PatrolNow : Request()
        data class SavePreset(val input: ExitIpPresetInput) : Request()
        data class DeletePreset(val id: String) : Request()
        data class Inspect(val url: String, val timeoutSeconds: Int) : Request()
        data class SetTarget(val target: ExitIpTargetInput) : Request()
    }

    private val binding = DesignExitIpBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var snapshot: ExitIpSnapshot = ExitIpSnapshot()
    private var renderedNodeNames: List<String> = emptyList()
    private var selectedNode: String = ""
    private var updatingNodeSpinner = false

    private var renderedTargetKeys: List<String> = emptyList()
    private var renderedTargetLabels: List<String> = emptyList()
    private var selectedTargetKey: String = TARGET_EHENTAI
    private var updatingTargetSpinner = false
    private var pendingSelectPresetName: String? = null
    private var targetInitializedFromSnapshot = false
    private var pendingDeleteToast = false

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.targetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingTargetSpinner) return
                val key = renderedTargetKeys.getOrNull(position) ?: return
                if (key == selectedTargetKey) return
                selectedTargetKey = key
                applyTargetSelection(key)
                persistTargetSelection(key)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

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
        binding.inspectButton.setOnClickListener { requestInspect() }
        binding.savePresetButton.setOnClickListener { requestSavePreset() }
        binding.deletePresetButton.setOnClickListener { requestDeletePreset() }
        binding.autoCancelButton.setOnClickListener { requests.trySend(Request.CancelAutoScan) }
        binding.autoScanButton.setOnClickListener { requestScanAll() }
        binding.patrolNowButton.setOnClickListener {
            if (snapshot.auto.mode != EXIT_IP_MODE_AUTO) {
                launch { showToast(R.string.exit_ip_auto_need_enabled, ToastDuration.Short) }
            } else {
                requests.trySend(Request.PatrolNow)
            }
        }

        binding.timeoutInput.setText(EXIT_IP_DEFAULT_TIMEOUT_S.toString())
        binding.workersInput.setText(EXIT_IP_DEFAULT_WORKERS.toString())
        applyTargetSelection(selectedTargetKey)
    }

    // ---------------------------------------------------------------- target selection / form

    private fun targetKeys(snapshot: ExitIpSnapshot): List<String> =
        listOf(TARGET_EHENTAI, TARGET_HANIME1, TARGET_GENERIC) +
            snapshot.presets.map { "p:${it.id}" } +
            listOf(TARGET_CUSTOM)

    private fun targetLabel(key: String): String = when {
        key == TARGET_EHENTAI -> context.getString(R.string.exit_ip_target_ehentai)
        key == TARGET_HANIME1 -> context.getString(R.string.exit_ip_target_hanime1)
        key == TARGET_GENERIC -> context.getString(R.string.exit_ip_target_generic)
        key == TARGET_CUSTOM -> context.getString(R.string.exit_ip_target_custom_new)
        key.startsWith("p:") -> snapshot.presets.firstOrNull { it.id == key.removePrefix("p:") }?.name ?: key
        else -> key
    }

    private fun selectedPreset(): ExitIpCustomPreset? {
        if (!selectedTargetKey.startsWith("p:")) return null
        val id = selectedTargetKey.removePrefix("p:")
        return snapshot.presets.firstOrNull { it.id == id }
    }

    private fun showForm(visible: Boolean) {
        binding.customTargetContainer.isVisible = visible
    }

    private fun fillForm(
        name: String,
        url: String,
        ok: String,
        banned: String,
        blocked: String,
        statuses: String,
        followRedirects: Boolean,
        cfDetection: Boolean,
    ) {
        binding.customNameInput.setText(name)
        binding.customUrlInput.setText(url)
        binding.customOkInput.setText(ok)
        binding.customBannedInput.setText(banned)
        binding.customBlockedInput.setText(blocked)
        binding.customStatusesInput.setText(statuses)
        binding.followRedirectsSwitch.isChecked = followRedirects
        binding.cfDetectionSwitch.isChecked = cfDetection
    }

    private fun fillFormFromTarget(target: ExitIpProbeTarget) {
        fillForm(
            name = target.name,
            url = target.url,
            ok = target.okKeywords.joinToString(", "),
            banned = target.bannedKeywords.joinToString(", "),
            blocked = target.blockedKeywords.joinToString(", "),
            statuses = target.okStatuses.joinToString(", "),
            followRedirects = target.followRedirects,
            cfDetection = target.cfChallengeDetection,
        )
    }

    private fun fillFormFromPreset(preset: ExitIpCustomPreset) {
        fillForm(
            name = preset.name,
            url = preset.url,
            ok = preset.okKeywords.joinToString(", "),
            banned = preset.bannedKeywords.joinToString(", "),
            blocked = preset.blockedKeywords.joinToString(", "),
            statuses = preset.okStatuses.joinToString(", "),
            followRedirects = preset.followRedirects,
            cfDetection = preset.cfChallengeDetection,
        )
    }

    private fun applyTargetSelection(key: String) {
        binding.deletePresetButton.isVisible = key.startsWith("p:")
        when {
            key == TARGET_EHENTAI || key == TARGET_HANIME1 -> {
                showForm(false)
            }
            key == TARGET_GENERIC -> {
                showForm(true)
                fillFormFromTarget(EXIT_IP_GENERIC_TARGET)
            }
            key.startsWith("p:") -> {
                val preset = selectedPreset()
                showForm(true)
                if (preset != null) fillFormFromPreset(preset)
            }
            key == TARGET_CUSTOM -> {
                showForm(true)
                fillForm("", "", "", "", "", "", followRedirects = true, cfDetection = true)
            }
        }
        updateTargetHint(key)
        updateButtons()
    }

    private fun updateTargetHint(key: String) {
        val text = when {
            key == TARGET_EHENTAI -> context.getString(R.string.exit_ip_target_hint_ehentai)
            key == TARGET_HANIME1 -> context.getString(R.string.exit_ip_target_hint_hanime1)
            key == TARGET_GENERIC -> context.getString(
                R.string.exit_ip_target_hint_generic,
                textOf(binding.customUrlInput).ifEmpty { EXIT_IP_GENERIC_TARGET.url }
            )
            key.startsWith("p:") -> {
                val preset = selectedPreset()
                if (preset != null) context.getString(R.string.exit_ip_target_hint_preset, preset.name, preset.url)
                else context.getString(R.string.exit_ip_target_hint_custom, textOf(binding.customUrlInput))
            }
            else -> context.getString(R.string.exit_ip_target_hint_custom, textOf(binding.customUrlInput))
        }
        binding.targetHint.text = text
    }

    private fun selectTargetKey(key: String) {
        val index = renderedTargetKeys.indexOf(key)
        if (index < 0) return
        selectedTargetKey = key
        updatingTargetSpinner = true
        binding.targetSpinner.setSelection(index)
        updatingTargetSpinner = false
    }

    /** Maps the persisted global target back to a spinner key (builtin / preset / custom). */
    private fun keyForTarget(target: ExitIpProbeTarget): String {
        val id = target.id.trim().lowercase()
        if (id == EXIT_IP_EHENTAI_TARGET.id && target.url == EXIT_IP_EHENTAI_TARGET.url) return TARGET_EHENTAI
        if (id == EXIT_IP_HANIME1_TARGET.id && target.url == EXIT_IP_HANIME1_TARGET.url) return TARGET_HANIME1
        if (id == EXIT_IP_GENERIC_TARGET.id) return TARGET_GENERIC
        val preset = snapshot.presets.firstOrNull { it.url == target.url && it.name == target.name }
            ?: snapshot.presets.firstOrNull { it.url == target.url }
        if (preset != null) return "p:${preset.id}"
        return TARGET_CUSTOM
    }

    /** First snapshot render: pick the persisted global target in the spinner (and form). */
    private fun initTargetFromSnapshot() {
        val target = snapshot.target ?: return
        val key = keyForTarget(target)
        selectedTargetKey = key
        applyTargetSelection(key)
        when (key) {
            TARGET_GENERIC -> {
                // keep the persisted generic values (url / keywords / switches) in the form
                fillFormFromTarget(target)
                updateTargetHint(key)
            }
            TARGET_CUSTOM -> {
                fillFormFromTarget(target)
                binding.deletePresetButton.isVisible = false
                updateTargetHint(key)
            }
            else -> Unit
        }
    }

    /** Persist the globally selected target (builtin / saved preset) for the home & settings pages. */
    private fun persistTargetSelection(key: String) {
        val input = when (key) {
            TARGET_EHENTAI -> ExitIpTargetInput(id = EXIT_IP_EHENTAI_TARGET.id, url = EXIT_IP_EHENTAI_TARGET.url)
            TARGET_HANIME1 -> ExitIpTargetInput(id = EXIT_IP_HANIME1_TARGET.id, url = EXIT_IP_HANIME1_TARGET.url)
            TARGET_GENERIC -> {
                // Persist the (possibly edited) generic form values so home/settings agree with the scan target.
                val url = textOf(binding.customUrlInput).ifEmpty { EXIT_IP_GENERIC_TARGET.url }
                if (!isValidHttpUrl(url)) {
                    ExitIpTargetInput(id = EXIT_IP_GENERIC_TARGET.id, url = EXIT_IP_GENERIC_TARGET.url)
                } else {
                    ExitIpTargetInput(
                        id = EXIT_IP_GENERIC_TARGET.id,
                        name = textOf(binding.customNameInput).ifEmpty { EXIT_IP_GENERIC_TARGET.name },
                        url = url,
                        bannedKeywords = splitKeywords(binding.customBannedInput.text?.toString()),
                        okKeywords = splitKeywords(binding.customOkInput.text?.toString()),
                        blockedKeywords = splitKeywords(binding.customBlockedInput.text?.toString()),
                        okStatuses = parseStatuses(binding.customStatusesInput.text?.toString()),
                        followRedirects = binding.followRedirectsSwitch.isChecked,
                        cfChallengeDetection = binding.cfDetectionSwitch.isChecked,
                    )
                }
            }
            else -> selectedPreset()?.let { exitIpPresetToTargetInput(it) } ?: return
        }
        requests.trySend(Request.SetTarget(input))
    }

    /**
     * Builds the probe target for the current spinner/form state. Returns null (after showing a
     * toast) when the custom URL is invalid.
     */
    private suspend fun buildTargetInput(): ExitIpTargetInput? {
        return when (selectedTargetKey) {
            TARGET_EHENTAI -> ExitIpTargetInput(id = EXIT_IP_EHENTAI_TARGET.id, url = EXIT_IP_EHENTAI_TARGET.url)
            TARGET_HANIME1 -> ExitIpTargetInput(id = EXIT_IP_HANIME1_TARGET.id, url = EXIT_IP_HANIME1_TARGET.url)
            TARGET_GENERIC -> {
                val url = textOf(binding.customUrlInput).ifEmpty { EXIT_IP_GENERIC_TARGET.url }
                if (!isValidHttpUrl(url)) {
                    showToast(R.string.exit_ip_invalid_url, ToastDuration.Long)
                    return null
                }
                ExitIpTargetInput(
                    id = EXIT_IP_GENERIC_TARGET.id,
                    name = textOf(binding.customNameInput).ifEmpty { EXIT_IP_GENERIC_TARGET.name },
                    url = url,
                    bannedKeywords = splitKeywords(binding.customBannedInput.text?.toString()),
                    okKeywords = splitKeywords(binding.customOkInput.text?.toString()),
                    blockedKeywords = splitKeywords(binding.customBlockedInput.text?.toString()),
                    okStatuses = parseStatuses(binding.customStatusesInput.text?.toString()),
                    followRedirects = binding.followRedirectsSwitch.isChecked,
                    cfChallengeDetection = binding.cfDetectionSwitch.isChecked,
                )
            }
            else -> {
                val url = textOf(binding.customUrlInput)
                if (!isValidHttpUrl(url)) {
                    showToast(R.string.exit_ip_invalid_url, ToastDuration.Long)
                    return null
                }
                val name = textOf(binding.customNameInput).ifEmpty { null }
                ExitIpTargetInput(
                    id = "custom",
                    name = name,
                    url = url,
                    bannedKeywords = splitKeywords(binding.customBannedInput.text?.toString()),
                    okKeywords = splitKeywords(binding.customOkInput.text?.toString()),
                    blockedKeywords = splitKeywords(binding.customBlockedInput.text?.toString()),
                    okStatuses = parseStatuses(binding.customStatusesInput.text?.toString()),
                    followRedirects = binding.followRedirectsSwitch.isChecked,
                    cfChallengeDetection = binding.cfDetectionSwitch.isChecked,
                )
            }
        }
    }

    private fun textOf(edit: TextInputEditText): String = edit.text?.toString()?.trim().orEmpty()

    // ---------------------------------------------------------------- node helpers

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
            resetInspectButton()
            showToast(e.message ?: "Invalid response", ToastDuration.Long)
            return null
        }
        resetInspectButton()
        result.inspect?.let { applyInspect(it) }
        result.snapshot?.let { render(it) }
        if (!result.ok) {
            showToast(
                result.error.ifBlank { context.getString(R.string.exit_ip_request_failed) },
                ToastDuration.Long
            )
        }
        return result.snapshot
    }

    private fun resetInspectButton() {
        binding.inspectButton.text = context.getString(R.string.exit_ip_inspect)
        binding.inspectButton.isEnabled = true
    }

    // ---------------------------------------------------------------- inspect (quick generate)

    private fun requestInspect() {
        val url = textOf(binding.quickUrlInput).ifEmpty { textOf(binding.customUrlInput) }
        if (!isValidHttpUrl(url)) {
            launch { showToast(R.string.exit_ip_invalid_url, ToastDuration.Long) }
            return
        }
        val timeout = readTimeout()
        binding.inspectButton.text = context.getString(R.string.exit_ip_inspecting)
        binding.inspectButton.isEnabled = false
        requests.trySend(Request.Inspect(url, timeout))
    }

    private fun applyInspect(result: ExitIpTargetInspectResult) {
        val lines = ArrayList<String>()
        if (result.error.isNotBlank()) {
            lines.add(context.getString(R.string.exit_ip_inspect_failed, result.error))
        } else {
            lines.add(
                context.getString(
                    R.string.exit_ip_inspect_summary,
                    result.status?.toString() ?: "-",
                    result.title.ifBlank { "-" },
                    result.delayMs ?: 0L,
                    result.via,
                )
            )
            if (result.title.isNotBlank()) {
                lines.add(context.getString(R.string.exit_ip_inspect_title_line, result.title))
            }
            lines.add(
                if (result.blocked) context.getString(R.string.exit_ip_inspect_blocked, result.blockedReason)
                else context.getString(R.string.exit_ip_inspect_not_blocked)
            )
            if (result.keywords.isNotEmpty()) {
                lines.add(context.getString(R.string.exit_ip_inspect_keywords, result.keywords.joinToString(", ")))
            }
        }
        binding.inspectResult.text = lines.joinToString("\n")
        binding.inspectResult.isVisible = true

        val suggested = result.suggested ?: return
        // Fill the editable form with the suggestion and switch to "custom target" so the user can
        // review / tweak it before saving it as a preset.
        selectTargetKey(TARGET_CUSTOM)
        fillForm(
            name = suggested.name.orEmpty(),
            url = suggested.url,
            ok = suggested.okKeywords.orEmpty().joinToString(", "),
            banned = suggested.bannedKeywords.orEmpty().joinToString(", "),
            blocked = suggested.blockedKeywords.orEmpty().joinToString(", "),
            statuses = suggested.okStatuses.orEmpty().joinToString(", "),
            followRedirects = suggested.followRedirects != false,
            cfDetection = suggested.cfChallengeDetection != false,
        )
        showForm(true)
        binding.deletePresetButton.isVisible = false
        binding.quickUrlInput.setText(suggested.url)
        updateTargetHint(TARGET_CUSTOM)
        updateButtons()
        if (result.error.isBlank()) {
            launch { showToast(R.string.exit_ip_inspect_filled, ToastDuration.Long) }
        }
    }

    // ---------------------------------------------------------------- presets

    private fun requestSavePreset() {
        val name = textOf(binding.customNameInput)
        if (name.isEmpty()) {
            launch { showToast(R.string.exit_ip_preset_invalid_name, ToastDuration.Long) }
            return
        }
        val url = textOf(binding.customUrlInput)
        if (!isValidHttpUrl(url)) {
            launch { showToast(R.string.exit_ip_invalid_url, ToastDuration.Long) }
            return
        }
        val existing = selectedPreset()
        pendingSelectPresetName = name
        requests.trySend(
            Request.SavePreset(
                ExitIpPresetInput(
                    id = existing?.id,
                    name = name,
                    url = url,
                    bannedKeywords = splitKeywords(binding.customBannedInput.text?.toString()),
                    okKeywords = splitKeywords(binding.customOkInput.text?.toString()),
                    blockedKeywords = splitKeywords(binding.customBlockedInput.text?.toString()),
                    okStatuses = parseStatuses(binding.customStatusesInput.text?.toString()),
                    followRedirects = binding.followRedirectsSwitch.isChecked,
                    cfChallengeDetection = binding.cfDetectionSwitch.isChecked,
                )
            )
        )
    }

    private fun requestDeletePreset() {
        val preset = selectedPreset() ?: return
        pendingDeleteToast = true
        requests.trySend(Request.DeletePreset(preset.id))
    }

    // ---------------------------------------------------------------- rendering

    fun render(next: ExitIpSnapshot) {
        snapshot = next

        renderTargets()
        renderNodes()
        renderJob()
        renderResults()
        renderAuto()
        renderPins()
    }

    private fun renderTargets() {
        if (!targetInitializedFromSnapshot) {
            targetInitializedFromSnapshot = true
            initTargetFromSnapshot()
        }
        val keys = targetKeys(snapshot)
        val labels = keys.map { targetLabel(it) }
        if (keys != renderedTargetKeys || labels != renderedTargetLabels) {
            renderedTargetKeys = keys
            renderedTargetLabels = labels
            updatingTargetSpinner = true
            binding.targetSpinner.adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                labels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            if (!keys.contains(selectedTargetKey)) {
                selectedTargetKey = TARGET_EHENTAI
                applyTargetSelection(selectedTargetKey)
            }
            val index = keys.indexOf(selectedTargetKey).coerceAtLeast(0)
            binding.targetSpinner.setSelection(index)
            updatingTargetSpinner = false
        }
        if (pendingDeleteToast) {
            pendingDeleteToast = false
            if (selectedPreset() == null && selectedTargetKey.startsWith("p:")) {
                launch { showToast(R.string.exit_ip_preset_deleted, ToastDuration.Short) }
            }
        }
        val wantedName = pendingSelectPresetName
        if (wantedName != null) {
            val match = snapshot.presets
                .filter { it.name == wantedName }
                .maxByOrNull { it.updatedAt }
                ?: snapshot.presets.maxByOrNull { it.updatedAt }
            if (match != null) {
                pendingSelectPresetName = null
                selectTargetKey("p:${match.id}")
                fillFormFromPreset(match)
                showForm(true)
                binding.deletePresetButton.isVisible = true
                updateTargetHint(selectedTargetKey)
                updateButtons()
                launch { showToast(R.string.exit_ip_preset_saved, ToastDuration.Short) }
            }
        }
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

    private fun scanning(): Boolean = snapshot.job.state == "running"

    private fun autoScanning(): Boolean = snapshot.autoJob.state == "running"

    private fun updatingButtons() {
        val scanning = scanning()
        val autoScanning = autoScanning()
        val patrol = snapshot.patrol.running
        binding.scanButton.isEnabled = !scanning && !autoScanning && !patrol && selectedNode.isNotEmpty()
        binding.cancelButton.isVisible = scanning
        binding.cancelButton.isEnabled = scanning
        binding.unpinAllButton.isEnabled = !scanning && !autoScanning && !patrol && snapshot.pins.isNotEmpty()
        val mode = snapshot.auto.mode
        binding.autoScanButton.isEnabled = mode != EXIT_IP_MODE_OFF && !scanning && !autoScanning && !patrol &&
            snapshot.nodes.any { it.host.isNotEmpty() }
        binding.autoCancelButton.isVisible = autoScanning
        binding.autoCancelButton.isEnabled = autoScanning
        binding.patrolNowButton.isEnabled = mode == EXIT_IP_MODE_AUTO && !scanning && !autoScanning && !patrol
    }

    private fun updateButtons() = updatingButtons()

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
                        if (job.host.isNotEmpty()) {
                            requests.trySend(Request.Pin(job.host, ip, job.target.toTargetInput(), result.delayMs))
                        }
                    }
                }
            }
            binding.resultsContainer.addView(row)
        }
    }

    private fun renderAuto() {
        val auto = snapshot.auto
        val patrol = snapshot.patrol
        val job = snapshot.autoJob
        val running = job.state == "running"
        val mode = auto.mode

        binding.autoModeInfo.text = context.getString(R.string.exit_ip_auto_mode_info, modeLabel(mode))

        binding.autoStatus.text = when {
            running -> context.getString(
                R.string.exit_ip_auto_status_running,
                job.done,
                job.total,
                job.currentHost.ifBlank { "" }
            ).trim()
            job.state == "done" && job.cancelled -> context.getString(
                R.string.exit_ip_auto_status_cancelled, job.done, job.total
            )
            job.state == "done" -> context.getString(
                R.string.exit_ip_auto_status_done, job.done, job.total, job.pinnedCount
            )
            job.state == "error" -> context.getString(R.string.exit_ip_auto_status_error, job.error)
            else -> ""
        }

        binding.patrolStatus.text = when {
            mode == EXIT_IP_MODE_OFF -> context.getString(R.string.exit_ip_mode_hint_off)
            mode != EXIT_IP_MODE_AUTO -> context.getString(R.string.exit_ip_auto_idle)
            else -> {
                val parts = ArrayList<String>()
                if (patrol.running) parts.add(context.getString(R.string.exit_ip_patrol_running))
                val last = auto.lastRunAt
                val lastTime = if (last > 0) timeFormat.format(Date(last)) else context.getString(R.string.exit_ip_patrol_never)
                parts.add(context.getString(R.string.exit_ip_patrol_last, lastTime, auto.lastResult.ifBlank { "-" }))
                parts.add(
                    context.getString(
                        R.string.exit_ip_patrol_next,
                        if (patrol.nextRunAt > 0) timeFormat.format(Date(patrol.nextRunAt))
                        else context.getString(R.string.exit_ip_patrol_waiting)
                    )
                )
                parts.joinToString("\n")
            }
        }

        binding.autoResultsContainer.removeAllViews()
        binding.autoResultsEmpty.isVisible = job.domains.isEmpty()
        for (domain in job.domains) {
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_auto_domain, binding.autoResultsContainer, false)
            row.findViewById<TextView>(R.id.auto_domain_host).text = domain.host
            row.findViewById<TextView>(R.id.auto_domain_nodes).text =
                context.getString(R.string.exit_ip_auto_domain_nodes, domain.nodes.joinToString(", "))
            row.findViewById<TextView>(R.id.auto_domain_state).text = autoDomainStateText(domain)
            val summary = autoDomainSummaryText(domain)
            val bestView = row.findViewById<TextView>(R.id.auto_domain_best)
            bestView.text = summary
            bestView.isVisible = summary.isNotBlank()
            binding.autoResultsContainer.addView(row)
        }
        updateButtons()
    }

    private fun autoDomainStateText(domain: ExitIpAutoDomainResult): String = when (domain.state) {
        "pending" -> context.getString(R.string.exit_ip_auto_domain_pending)
        "scanning" -> context.getString(R.string.exit_ip_auto_domain_scanning)
        "probing" -> context.getString(R.string.exit_ip_auto_domain_probing, domain.done, domain.total)
        "skipped" -> context.getString(R.string.exit_ip_auto_domain_manual_skipped, domain.bestIp.ifBlank { "-" })
        "error" -> context.getString(R.string.exit_ip_auto_domain_error, domain.error)
        "done" -> when {
            domain.source == "manual" -> context.getString(R.string.exit_ip_auto_domain_manual, domain.bestIp)
            domain.pinned -> context.getString(
                R.string.exit_ip_auto_domain_pinned, domain.bestIp, domain.bestDelayMs ?: 0L
            )
            domain.error.isNotBlank() -> context.getString(R.string.exit_ip_auto_domain_error, domain.error)
            else -> context.getString(R.string.exit_ip_auto_domain_no_usable)
        }
        else -> domain.message
    }

    private fun autoDomainSummaryText(domain: ExitIpAutoDomainResult): String {
        if (domain.results.isEmpty()) return ""
        var ok = 0
        var banned = 0
        var blocked = 0
        var timeout = 0
        var failed = 0
        var usable = 0
        for (r in domain.results.values) {
            when (r.state) {
                ExitIpProbeState.Ok -> ok++
                ExitIpProbeState.Banned -> banned++
                ExitIpProbeState.Blocked -> blocked++
                ExitIpProbeState.Timeout -> timeout++
                ExitIpProbeState.Failed -> failed++
                ExitIpProbeState.Pending -> Unit
            }
            if (isExitIpResultUsable(r)) usable++
        }
        return context.getString(R.string.exit_ip_auto_domain_summary, ok, usable, banned, blocked, timeout, failed)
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

    private fun modeLabel(mode: String): String = context.getString(
        when (mode) {
            EXIT_IP_MODE_AUTO -> R.string.exit_ip_mode_auto
            EXIT_IP_MODE_OFF -> R.string.exit_ip_mode_off
            else -> R.string.exit_ip_mode_manual
        }
    )

    private fun pinMetaText(pin: ExitIpPinView): String {
        val parts = ArrayList<String>()
        if (!pin.enabled) parts.add(context.getString(R.string.exit_ip_pin_meta_disabled))
        parts.add(
            context.getString(
                R.string.exit_ip_pin_meta_source,
                context.getString(if (pin.source == "auto") R.string.exit_ip_pin_source_auto else R.string.exit_ip_pin_source_manual)
            )
        )
        if (pin.targetName.isNotBlank()) {
            parts.add(context.getString(R.string.exit_ip_pin_meta_target, pin.targetName))
        }
        pin.delayMs?.let { parts.add(context.getString(R.string.exit_ip_pin_meta_delay, it)) }
        if (pin.lastCheckAt > 0) {
            val detail = if (pin.lastCheckDetail.isNotBlank()) " (${pin.lastCheckDetail})" else ""
            parts.add(
                context.getString(
                    R.string.exit_ip_pin_meta_last_check,
                    timeFormat.format(Date(pin.lastCheckAt)),
                    detail
                )
            )
        }
        if (pin.status == "no-usable") {
            parts.add(context.getString(R.string.exit_ip_pin_meta_no_usable))
        }
        if (pin.status == "error" && pin.lastError.isNotBlank()) {
            parts.add(context.getString(R.string.exit_ip_pin_meta_error, pin.lastError))
        }
        if (pin.lastSwitchAt > 0 && pin.lastSwitchFrom.isNotBlank()) {
            parts.add(
                context.getString(
                    R.string.exit_ip_pin_meta_switched,
                    pin.lastSwitchFrom,
                    pin.ip,
                    pin.lastSwitchReason.ifBlank { "-" }
                )
            )
        }
        if (pin.candidateCount > 0) {
            parts.add(context.getString(R.string.exit_ip_pin_meta_candidates, pin.candidateCount))
        }
        return parts.joinToString(" · ")
    }

    private fun renderPins() {
        val pins = snapshot.pins
        val busy = scanning() || autoScanning() || snapshot.patrol.running
        binding.pinsEmpty.isVisible = pins.isEmpty()
        binding.unpinAllButton.isVisible = pins.isNotEmpty()
        binding.unpinAllButton.isEnabled = !busy && pins.isNotEmpty()
        binding.pinsContainer.removeAllViews()

        for (pin in pins) {
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_pin, binding.pinsContainer, false)
            row.findViewById<TextView>(R.id.pin_host).text = pin.host
            row.findViewById<TextView>(R.id.pin_ip).text = pin.ip
            row.findViewById<TextView>(R.id.pin_status).text = pinStatusText(pin)
            row.findViewById<TextView>(R.id.pin_meta).text = pinMetaText(pin)
            val unpinButton = row.findViewById<MaterialButton>(R.id.pin_unpin_button)
            unpinButton.isEnabled = !busy
            unpinButton.setOnClickListener { requests.trySend(Request.Unpin(pin.host)) }
            binding.pinsContainer.addView(row)
        }
    }

    // ---------------------------------------------------------------- request builders

    private fun readTimeout(): Int =
        binding.timeoutInput.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(EXIT_IP_MIN_TIMEOUT_S, EXIT_IP_MAX_TIMEOUT_S) ?: EXIT_IP_DEFAULT_TIMEOUT_S

    private fun readWorkers(): Int =
        binding.workersInput.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(1, EXIT_IP_MAX_WORKERS) ?: EXIT_IP_DEFAULT_WORKERS

    private fun requestScan() {
        val node = selectedNode
        if (node.isEmpty()) return
        val timeout = readTimeout()
        val workers = readWorkers()
        binding.timeoutInput.setText(timeout.toString())
        binding.workersInput.setText(workers.toString())
        launch {
            val target = buildTargetInput() ?: return@launch
            updateTargetHint(selectedTargetKey)
            // The generic target form is editable: persist the values actually used for the scan.
            if (selectedTargetKey == TARGET_GENERIC) requests.trySend(Request.SetTarget(target))
            requests.trySend(Request.Scan(node, target, timeout, workers))
        }
    }

    private fun requestScanAll() {
        val timeout = readTimeout()
        val workers = readWorkers()
        binding.timeoutInput.setText(timeout.toString())
        binding.workersInput.setText(workers.toString())
        launch {
            val target = buildTargetInput() ?: return@launch
            updateTargetHint(selectedTargetKey)
            if (selectedTargetKey == TARGET_GENERIC) requests.trySend(Request.SetTarget(target))
            requests.trySend(Request.ScanAll(target, timeout, workers))
        }
    }

    private fun splitKeywords(text: String?): List<String> {
        return text.orEmpty()
            .split(',', '，', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun parseStatuses(text: String?): List<Int> {
        return text.orEmpty()
            .split(',', '，', ' ', '\n', ';')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 100..599 }
            .distinct()
    }

    private fun ExitIpProbeTarget.toTargetInput(): ExitIpTargetInput = ExitIpTargetInput(
        id = if (id == EXIT_IP_EHENTAI_TARGET.id || id == EXIT_IP_HANIME1_TARGET.id || id == EXIT_IP_GENERIC_TARGET.id) id else "custom",
        name = name,
        url = url,
        bannedKeywords = bannedKeywords,
        okKeywords = okKeywords,
        blockedKeywords = blockedKeywords,
        okStatuses = okStatuses,
        followRedirects = followRedirects,
        cfChallengeDetection = cfChallengeDetection,
    )

    companion object {
        private const val TARGET_EHENTAI = "b:e-hentai"
        private const val TARGET_HANIME1 = "b:hanime1"
        private const val TARGET_GENERIC = "b:generic"
        private const val TARGET_CUSTOM = "c:new"
    }
}
