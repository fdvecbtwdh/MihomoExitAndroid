package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.core.view.isVisible
import com.github.kr328.clash.design.databinding.DesignUpdateBinding
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root

class UpdateDesign(context: Context) : Design<UpdateDesign.Request>(context) {
    sealed class Request {
        object Check : Request()
        object Download : Request()
        object Retry : Request()
        object Install : Request()
        object OpenUnknownSources : Request()
        object CancelDownload : Request()
        data class SetAutoCheck(val enabled: Boolean) : Request()
    }

    enum class Action {
        Download,
        Retry,
        Install,
        Permission,
    }

    data class ViewModel(
        val currentVersion: String,
        val latestVersion: String?,
        val changelog: String?,
        val status: String,
        val progress: Int?,
        val action: Action?,
        val busy: Boolean,
        val showCancel: Boolean,
        val autoCheck: Boolean,
    )

    private val binding = DesignUpdateBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var currentAction: Action? = null
    private var updatingSwitch = false

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        binding.checkButton.setOnClickListener { requests.trySend(Request.Check) }
        binding.cancelButton.setOnClickListener { requests.trySend(Request.CancelDownload) }
        binding.actionButton.setOnClickListener {
            when (currentAction) {
                Action.Download -> requests.trySend(Request.Download)
                Action.Retry -> requests.trySend(Request.Retry)
                Action.Install -> requests.trySend(Request.Install)
                Action.Permission -> requests.trySend(Request.OpenUnknownSources)
                null -> Unit
            }
        }
        binding.autoCheckSwitch.setOnCheckedChangeListener { _, checked ->
            if (!updatingSwitch) requests.trySend(Request.SetAutoCheck(checked))
        }
    }

    fun render(model: ViewModel) {
        binding.currentVersion.text =
            context.getString(R.string.update_current_version, model.currentVersion)
        binding.latestVersion.text = model.latestVersion?.let {
            context.getString(R.string.update_latest_version, it)
        } ?: context.getString(R.string.update_latest_version_unknown)

        val changelogText = model.changelog?.trim().orEmpty()
        binding.changelogTitle.isVisible = changelogText.isNotEmpty()
        binding.changelog.isVisible = changelogText.isNotEmpty()
        binding.changelog.text = changelogText

        binding.status.text = model.status

        binding.progress.isVisible = model.progress != null
        model.progress?.let { binding.progress.progress = it.coerceIn(0, 100) }

        binding.checkButton.isEnabled = !model.busy
        currentAction = model.action
        binding.actionButton.isVisible = model.action != null
        binding.actionButton.isEnabled = model.action != null && !model.busy
        binding.actionButton.setText(
            when (model.action) {
                Action.Download -> R.string.update_download
                Action.Retry -> R.string.update_retry
                Action.Install -> R.string.update_install
                Action.Permission -> R.string.update_open_permission
                null -> R.string.update_download
            }
        )

        binding.cancelButton.isVisible = model.showCancel
        binding.cancelButton.isEnabled = model.showCancel

        if (binding.autoCheckSwitch.isChecked != model.autoCheck) {
            updatingSwitch = true
            binding.autoCheckSwitch.isChecked = model.autoCheck
            updatingSwitch = false
        }
    }
}
