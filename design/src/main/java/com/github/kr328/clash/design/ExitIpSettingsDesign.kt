package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.github.kr328.clash.design.databinding.DesignExitIpSettingsBinding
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
import com.github.kr328.clash.service.exitip.ExitIpProbeTarget
import com.github.kr328.clash.service.exitip.ExitIpResult
import com.github.kr328.clash.service.exitip.ExitIpSnapshot
import com.github.kr328.clash.service.exitip.ExitIpTargetInput
import com.github.kr328.clash.service.exitip.exitIpJson
import com.github.kr328.clash.service.exitip.exitIpPresetToTargetInput
import com.github.kr328.clash.service.exitip.groupExitIpNodesByHost
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Settings -> Exit IP": configuration only (mode, enabled configs, global target, interval,
 * patrol / scan actions + an entry to the details page). Scan results and pins live on the
 * details page (ExitIpDesign) and the home screen card.
 */
class ExitIpSettingsDesign(context: Context) : Design<ExitIpSettingsDesign.Request>(context) {
    sealed class Request {
        data class SetMode(val mode: String) : Request()
        data class SetInterval(val minutes: Int) : Request()
        data class SetEnabledHosts(val hosts: List<String>) : Request()
        data class SetTarget(val target: ExitIpTargetInput) : Request()
        object ScanEnabled : Request()
        object PatrolNow : Request()
        object OpenDetails : Request()
    }

    private val binding = DesignExitIpSettingsBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var snapshot: ExitIpSnapshot = ExitIpSnapshot()

    private var searchText: String = ""
    private var updatingModeGroup = false
    private var updatingTargetSpinner = false
    private var renderedTargetKeys: List<String> = emptyList()
    private var renderedTargetLabels: List<String> = emptyList()
    private var selectedTargetKey: String = KEY_GENERIC

    /**
     * Optimistic enabled-host list while a SetEnabledHosts request is in flight: rapid checkbox /
     * select-all / clear taps build on the previous local choice instead of the last snapshot.
     */
    private var pendingEnabledHosts: List<String>? = null

    /** Rendered host rows (host -> checkbox) + a signature of their text content for in-place updates. */
    private var renderedHostKeys: List<String> = emptyList()
    private var renderedHostContent: List<String> = emptyList()
    private var renderedHostRows: List<Pair<String, CheckBox>> = emptyList()
    private var updatingHostChecks = false

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.modeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (updatingModeGroup) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.mode_auto -> EXIT_IP_MODE_AUTO
                R.id.mode_off -> EXIT_IP_MODE_OFF
                else -> EXIT_IP_MODE_MANUAL
            }
            requests.trySend(Request.SetMode(mode))
        }

        binding.applyIntervalButton.setOnClickListener {
            val raw = binding.intervalInput.text?.toString()?.trim()?.toIntOrNull()
            val minutes = (raw ?: snapshot.auto.intervalMinutes).coerceIn(1, 60)
            binding.intervalInput.setText(minutes.toString())
            requests.trySend(Request.SetInterval(minutes))
        }

        binding.patrolNowButton.setOnClickListener {
            if (snapshot.mode != EXIT_IP_MODE_AUTO) {
                launch { showToast(R.string.exit_ip_auto_need_enabled, ToastDuration.Short) }
            } else {
                requests.trySend(Request.PatrolNow)
            }
        }

        binding.scanEnabledButton.setOnClickListener { requests.trySend(Request.ScanEnabled) }

        binding.selectAllButton.setOnClickListener { setFilteredEnabled(true) }
        binding.clearAllButton.setOnClickListener { setFilteredEnabled(false) }

        binding.hostSearchInput.doAfterTextChanged {
            val next = it?.toString().orEmpty()
            if (next != searchText) {
                searchText = next
                rebuildHosts()
            }
        }

        binding.targetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingTargetSpinner) return
                val key = renderedTargetKeys.getOrNull(position) ?: return
                // Spinner selection callbacks are posted asynchronously after setSelection(); ignore
                // the callback for the already persisted selection.
                if (key == selectedTargetKey) return
                val input = targetInputForKey(key) ?: return
                requests.trySend(Request.SetTarget(input))
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // keep previous selection
            }
        }

        binding.manageTargetsButton.setOnClickListener { requests.trySend(Request.OpenDetails) }
        binding.openDetailsButton.setOnClickListener { requests.trySend(Request.OpenDetails) }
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
            showToast(result.error.ifBlank { context.getString(R.string.exit_ip_request_failed) }, ToastDuration.Long)
        }
        return result.snapshot
    }

    fun render(next: ExitIpSnapshot) {
        snapshot = next
        if (pendingEnabledHosts != null && next.enabledHosts == pendingEnabledHosts) {
            pendingEnabledHosts = null
        }
        renderMode()
        renderPatrol()
        renderTargets()
        rebuildHosts()
    }

    // ---------------------------------------------------------------- mode / interval / patrol

    private fun renderMode() {
        val mode = snapshot.mode
        val wantedId = when (mode) {
            EXIT_IP_MODE_AUTO -> R.id.mode_auto
            EXIT_IP_MODE_OFF -> R.id.mode_off
            else -> R.id.mode_manual
        }
        if (binding.modeGroup.checkedRadioButtonId != wantedId) {
            updatingModeGroup = true
            binding.modeGroup.check(wantedId)
            updatingModeGroup = false
        }
        val interval = snapshot.auto.intervalMinutes.coerceIn(1, 60)
        if (!binding.intervalInput.hasFocus() && binding.intervalInput.text?.toString() != interval.toString()) {
            binding.intervalInput.setText(interval.toString())
        }
        binding.modeHint.text = when (mode) {
            EXIT_IP_MODE_AUTO -> context.getString(R.string.exit_ip_mode_hint_auto, interval)
            EXIT_IP_MODE_OFF -> context.getString(R.string.exit_ip_mode_hint_off)
            else -> context.getString(R.string.exit_ip_mode_hint_manual)
        }
    }

    private fun renderPatrol() {
        val mode = snapshot.mode
        val job = snapshot.autoJob
        val busy = snapshot.autoJob.state == "running" || snapshot.patrol.running
        val enabledInConfig = configHosts().count { it.first in currentEnabledHosts().toSet() }

        binding.intervalInput.isEnabled = mode != EXIT_IP_MODE_OFF
        binding.applyIntervalButton.isEnabled = mode != EXIT_IP_MODE_OFF && job.state != "running"
        binding.patrolNowButton.isEnabled = mode == EXIT_IP_MODE_AUTO && !busy
        binding.scanEnabledButton.isEnabled = mode != EXIT_IP_MODE_OFF && enabledInConfig > 0 && !busy

        binding.patrolSummary.text = when {
            mode == EXIT_IP_MODE_OFF -> context.getString(R.string.exit_ip_settings_patrol_off)
            job.state == "running" -> context.getString(
                R.string.exit_ip_auto_status_running, job.done, job.total, job.currentHost.ifBlank { "" }
            ).trim()
            job.state == "error" -> context.getString(R.string.exit_ip_auto_status_error, job.error)
            else -> {
                val lines = ArrayList<String>()
                if (mode == EXIT_IP_MODE_AUTO) {
                    if (snapshot.patrol.running) lines.add(context.getString(R.string.exit_ip_patrol_running))
                    val last = snapshot.auto.lastRunAt
                    val lastTime = if (last > 0) timeFormat.format(Date(last)) else context.getString(R.string.exit_ip_patrol_never)
                    lines.add(context.getString(R.string.exit_ip_patrol_last, lastTime, snapshot.auto.lastResult.ifBlank { "-" }))
                    lines.add(
                        context.getString(
                            R.string.exit_ip_patrol_next,
                            if (snapshot.patrol.nextRunAt > 0) timeFormat.format(Date(snapshot.patrol.nextRunAt))
                            else context.getString(R.string.exit_ip_patrol_waiting)
                        )
                    )
                    if (job.state == "done") {
                        lines.add(context.getString(R.string.exit_ip_auto_status_done, job.done, job.total, job.pinnedCount))
                    }
                } else {
                    lines.add(context.getString(R.string.exit_ip_settings_patrol_manual))
                    if (job.state == "done") {
                        lines.add(context.getString(R.string.exit_ip_auto_status_done, job.done, job.total, job.pinnedCount))
                    }
                }
                lines.joinToString("\n")
            }
        }
    }

    // ---------------------------------------------------------------- enabled configs

    private fun configHosts(): List<Pair<String, List<String>>> = groupExitIpNodesByHost(snapshot.nodes)

    /** Enabled hosts as currently shown (includes a pending local toggle that has not returned yet). */
    private fun currentEnabledHosts(): List<String> = pendingEnabledHosts ?: snapshot.enabledHosts

    private fun filteredHosts(): List<Pair<String, List<String>>> {
        val all = configHosts()
        val q = searchText.trim().lowercase()
        if (q.isEmpty()) return all
        return all.filter { (host, names) ->
            host.lowercase().contains(q) || names.any { it.lowercase().contains(q) }
        }
    }

    private fun rebuildHosts() {
        val all = configHosts()
        val enabledSet = currentEnabledHosts().toSet()
        val enabledInConfig = all.count { it.first in enabledSet }
        val filtered = filteredHosts()

        binding.hostsTitle.text = context.getString(R.string.exit_ip_settings_enabled_title, enabledInConfig, all.size)
        binding.hostsEmpty.isVisible = filtered.isEmpty()
        binding.hostsEmpty.setText(
            if (all.isEmpty()) R.string.exit_ip_settings_no_hosts else R.string.exit_ip_settings_no_hosts_match
        )
        binding.selectAllButton.isEnabled = filtered.isNotEmpty()
        binding.clearAllButton.isEnabled = filtered.isNotEmpty()

        // Row text depends on the node names and the pinned IP only.
        val content = filtered.map { (host, names) ->
            val title = if (names.size > 1) {
                context.getString(R.string.exit_ip_settings_host_nodes, names.joinToString(", "))
            } else {
                names.firstOrNull().orEmpty().ifEmpty { host }
            }
            val pin = snapshot.pins.firstOrNull { it.host == host }
            val pinText = if (pin != null) {
                context.getString(R.string.exit_ip_settings_host_pinned, pin.ip)
            } else {
                context.getString(R.string.exit_ip_settings_host_unpinned)
            }
            "$title\u0000$host · $pinText"
        }
        val keys = filtered.map { it.first }
        if (keys == renderedHostKeys && content == renderedHostContent) {
            // Only the enabled state changed: flip the checkboxes in place, so a tap never races a
            // full list rebuild (rapid consecutive taps keep working).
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
        binding.hostsContainer.removeAllViews()
        val rows = ArrayList<Pair<String, CheckBox>>()
        for (index in filtered.indices) {
            val host = filtered[index].first
            val text = content[index]
            val row = context.layoutInflater.inflate(R.layout.item_exit_ip_setting_host, binding.hostsContainer, false)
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
            binding.hostsContainer.addView(row)
            rows.add(host to check)
        }
        renderedHostRows = rows
    }

    private fun submitEnabledHosts(next: List<String>) {
        if (next == currentEnabledHosts()) return
        pendingEnabledHosts = next
        renderPatrol()
        rebuildHosts()
        requests.trySend(Request.SetEnabledHosts(next))
    }

    private fun onHostToggled(host: String, checked: Boolean) {
        val next = LinkedHashSet(currentEnabledHosts())
        if (checked) next.add(host) else next.remove(host)
        submitEnabledHosts(next.toList())
    }

    private fun setFilteredEnabled(enabled: Boolean) {
        val hosts = filteredHosts().map { it.first }
        if (hosts.isEmpty()) return
        val next = LinkedHashSet(currentEnabledHosts())
        if (enabled) next.addAll(hosts) else next.removeAll(hosts.toSet())
        submitEnabledHosts(next.toList())
    }

    // ---------------------------------------------------------------- global probe target

    private fun keyForTarget(target: ExitIpProbeTarget): String {
        val id = target.id.trim().lowercase()
        if (id == EXIT_IP_EHENTAI_TARGET.id && target.url == EXIT_IP_EHENTAI_TARGET.url) return KEY_EHENTAI
        if (id == EXIT_IP_HANIME1_TARGET.id && target.url == EXIT_IP_HANIME1_TARGET.url) return KEY_HANIME1
        if (id == EXIT_IP_GENERIC_TARGET.id) return KEY_GENERIC
        val preset = snapshot.presets.firstOrNull { it.url == target.url && it.name == target.name }
            ?: snapshot.presets.firstOrNull { it.url == target.url }
        if (preset != null) return "p:${preset.id}"
        return KEY_CUSTOM
    }

    private fun targetInputForKey(key: String): ExitIpTargetInput? = when (key) {
        KEY_EHENTAI -> ExitIpTargetInput(id = EXIT_IP_EHENTAI_TARGET.id, url = EXIT_IP_EHENTAI_TARGET.url)
        KEY_HANIME1 -> ExitIpTargetInput(id = EXIT_IP_HANIME1_TARGET.id, url = EXIT_IP_HANIME1_TARGET.url)
        KEY_GENERIC -> ExitIpTargetInput(id = EXIT_IP_GENERIC_TARGET.id, url = EXIT_IP_GENERIC_TARGET.url)
        KEY_CUSTOM -> null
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
            labels.add(context.getString(R.string.exit_ip_settings_target_custom, effective.name.ifBlank { effective.url }))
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
        } else if (renderedTargetKeys.getOrNull(binding.targetSpinner.selectedItemPosition) != selectedKey) {
            updatingTargetSpinner = true
            binding.targetSpinner.setSelection(keys.indexOf(selectedKey).coerceAtLeast(0))
            updatingTargetSpinner = false
        }

        binding.targetSummary.text = context.getString(R.string.exit_ip_home_target, effective.name.ifBlank { effective.url })
        binding.targetHint.text = when (selectedKey) {
            KEY_EHENTAI -> context.getString(R.string.exit_ip_target_hint_ehentai)
            KEY_HANIME1 -> context.getString(R.string.exit_ip_target_hint_hanime1)
            KEY_GENERIC -> context.getString(R.string.exit_ip_target_hint_generic, effective.url)
            KEY_CUSTOM -> context.getString(R.string.exit_ip_target_hint_custom, effective.url)
            else -> context.getString(R.string.exit_ip_target_hint_preset, effective.name, effective.url)
        }
    }

    companion object {
        private const val KEY_EHENTAI = "b:e-hentai"
        private const val KEY_HANIME1 = "b:hanime1"
        private const val KEY_GENERIC = "b:generic"
        private const val KEY_CUSTOM = "c:current"
    }
}
