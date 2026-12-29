package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import com.github.kr328.clash.design.databinding.DesignExitIpTargetsBinding
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.exitip.ExitIpCustomPreset
import com.github.kr328.clash.service.exitip.ExitIpPresetInput
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.ExitIpTargetInspectResult
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.service.exitip.isValidHttpUrl
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString

/**
 * Sub page of "Exit IP": probe target presets + quick "fetch & inspect" draft. Short labels only;
 * the Exit IP page itself only picks between the built-in targets and the presets saved here.
 */
class ExitIpTargetsDesign(context: Context) : Design<ExitIpTargetsDesign.Request>(context) {
    sealed class Request {
        data class SavePreset(val input: ExitIpPresetInput) : Request()
        data class DeletePreset(val id: String) : Request()
        data class Inspect(val url: String) : Request()
    }

    private val binding = DesignExitIpTargetsBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var presets: List<ExitIpCustomPreset> = emptyList()
    private var renderedPresetKeys: List<String> = emptyList()
    private var renderedPresetLabels: List<String> = emptyList()
    private var selectedPresetId: String = ""
    private var updatingPresetSpinner = false
    private var pendingSelectName: String? = null
    private var pendingDeleted = false

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingPresetSpinner) return
                val key = renderedPresetKeys.getOrNull(position) ?: return
                if (key == selectedPresetId) return
                selectedPresetId = key
                val preset = presets.firstOrNull { it.id == key }
                if (preset != null) fillFormFromPreset(preset) else clearForm()
                binding.deletePresetButton.isVisible = preset != null
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

        binding.inspectButton.setOnClickListener { requestInspect() }
        binding.savePresetButton.setOnClickListener { requestSave() }
        binding.deletePresetButton.setOnClickListener { requestDelete() }
        binding.deletePresetButton.isVisible = false
    }

    private fun resetInspectButton() {
        binding.inspectButton.text = context.getString(R.string.exit_ip_inspect)
        binding.inspectButton.isEnabled = true
    }

    suspend fun applyResult(json: String) {
        val result = try {
            exitIpJson.decodeFromString<ExitIpResult>(json)
        } catch (e: Exception) {
            resetInspectButton()
            showToast(e.message ?: "Invalid response", ToastDuration.Long)
            return
        }
        resetInspectButton()
        result.inspect?.let { applyInspect(it) }
        result.snapshot?.let { render(it.presets) }
        if (!result.ok) {
            showToast(result.error.ifBlank { context.getString(R.string.exit_ip_request_failed) }, ToastDuration.Short)
        }
    }

    fun render(next: List<ExitIpCustomPreset>) {
        presets = next
        val keys = listOf("") + next.map { it.id }
        val labels = listOf(context.getString(R.string.exit_ip_preset_new)) + next.map { it.name }
        if (keys != renderedPresetKeys || labels != renderedPresetLabels) {
            renderedPresetKeys = keys
            renderedPresetLabels = labels
            updatingPresetSpinner = true
            binding.presetSpinner.adapter = ArrayAdapter(
                context, android.R.layout.simple_spinner_item, labels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            if (!keys.contains(selectedPresetId)) selectedPresetId = ""
            binding.presetSpinner.setSelection(keys.indexOf(selectedPresetId).coerceAtLeast(0))
            updatingPresetSpinner = false
            binding.deletePresetButton.isVisible = selectedPresetId.isNotEmpty()
        }
        val wantedName = pendingSelectName
        if (wantedName != null) {
            val match = presets.filter { it.name == wantedName }.maxByOrNull { it.updatedAt }
                ?: presets.maxByOrNull { it.updatedAt }
            if (match != null) {
                pendingSelectName = null
                pendingDeleted = false
                selectedPresetId = match.id
                updatingPresetSpinner = true
                binding.presetSpinner.setSelection(renderedPresetKeys.indexOf(match.id).coerceAtLeast(0))
                updatingPresetSpinner = false
                fillFormFromPreset(match)
                binding.deletePresetButton.isVisible = true
                launch { showToast(R.string.exit_ip_preset_saved, ToastDuration.Short) }
            }
        }
        if (pendingDeleted) {
            pendingDeleted = false
            if (presets.none { it.id == selectedPresetId }) {
                selectedPresetId = ""
                updatingPresetSpinner = true
                binding.presetSpinner.setSelection(0)
                updatingPresetSpinner = false
                clearForm()
                binding.deletePresetButton.isVisible = false
                launch { showToast(R.string.exit_ip_preset_deleted, ToastDuration.Short) }
            }
        }
    }

    // ---------------------------------------------------------------- inspect

    private fun requestInspect() {
        val url = textOf(binding.quickUrlInput)
        if (!isValidHttpUrl(url)) {
            launch { showToast(R.string.exit_ip_invalid_url, ToastDuration.Short) }
            return
        }
        binding.inspectButton.text = context.getString(R.string.exit_ip_inspecting)
        binding.inspectButton.isEnabled = false
        requests.trySend(Request.Inspect(url))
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
            lines.add(
                if (result.blocked) context.getString(R.string.exit_ip_inspect_blocked, result.blockedReason)
                else context.getString(R.string.exit_ip_inspect_not_blocked)
            )
        }
        binding.inspectResult.text = lines.joinToString("\n")
        binding.inspectResult.isVisible = true

        val suggested = result.suggested ?: return
        // The draft becomes a new preset (or a new draft to save) rather than overwriting a saved one.
        selectedPresetId = ""
        updatingPresetSpinner = true
        binding.presetSpinner.setSelection(0)
        updatingPresetSpinner = false
        binding.deletePresetButton.isVisible = false
        binding.quickUrlInput.setText(suggested.url)
        binding.nameInput.setText(suggested.name.orEmpty())
        binding.urlInput.setText(suggested.url)
        binding.okInput.setText(suggested.okKeywords.orEmpty().joinToString(", "))
        binding.bannedInput.setText(suggested.bannedKeywords.orEmpty().joinToString(", "))
        binding.blockedInput.setText(suggested.blockedKeywords.orEmpty().joinToString(", "))
        binding.statusesInput.setText(suggested.okStatuses.orEmpty().joinToString(", "))
        binding.followRedirectsSwitch.isChecked = suggested.followRedirects != false
        binding.cfDetectionSwitch.isChecked = suggested.cfChallengeDetection != false
    }

    // ---------------------------------------------------------------- form

    private fun fillFormFromPreset(preset: ExitIpCustomPreset) {
        binding.nameInput.setText(preset.name)
        binding.urlInput.setText(preset.url)
        binding.okInput.setText(preset.okKeywords.joinToString(", "))
        binding.bannedInput.setText(preset.bannedKeywords.joinToString(", "))
        binding.blockedInput.setText(preset.blockedKeywords.joinToString(", "))
        binding.statusesInput.setText(preset.okStatuses.joinToString(", "))
        binding.followRedirectsSwitch.isChecked = preset.followRedirects
        binding.cfDetectionSwitch.isChecked = preset.cfChallengeDetection
    }

    private fun clearForm() {
        binding.nameInput.setText("")
        binding.urlInput.setText("")
        binding.okInput.setText("")
        binding.bannedInput.setText("")
        binding.blockedInput.setText("")
        binding.statusesInput.setText("")
        binding.followRedirectsSwitch.isChecked = true
        binding.cfDetectionSwitch.isChecked = true
    }

    private fun requestSave() {
        val name = textOf(binding.nameInput)
        if (name.isEmpty()) {
            launch { showToast(R.string.exit_ip_preset_invalid_name, ToastDuration.Short) }
            return
        }
        val url = textOf(binding.urlInput)
        if (!isValidHttpUrl(url)) {
            launch { showToast(R.string.exit_ip_invalid_url, ToastDuration.Short) }
            return
        }
        pendingSelectName = name
        requests.trySend(
            Request.SavePreset(
                ExitIpPresetInput(
                    id = selectedPresetId.ifEmpty { null },
                    name = name,
                    url = url,
                    bannedKeywords = splitKeywords(binding.bannedInput.text?.toString()),
                    okKeywords = splitKeywords(binding.okInput.text?.toString()),
                    blockedKeywords = splitKeywords(binding.blockedInput.text?.toString()),
                    okStatuses = parseStatuses(binding.statusesInput.text?.toString()),
                    followRedirects = binding.followRedirectsSwitch.isChecked,
                    cfChallengeDetection = binding.cfDetectionSwitch.isChecked,
                )
            )
        )
    }

    private fun requestDelete() {
        if (selectedPresetId.isEmpty()) return
        pendingDeleted = true
        requests.trySend(Request.DeletePreset(selectedPresetId))
    }

    private fun textOf(edit: android.widget.EditText): String = edit.text?.toString()?.trim().orEmpty()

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
}
